package yzrilyzr.niuuu.ir;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.InterfaceSlotTable;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.ir.inst.*;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.semantic.SemanticUtil;
import yzrilyzr.niuuu.semantic.TypeTraits;
import yzrilyzr.niuuu.symbol.*;
import java.util.*;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.typeNameOf;
/** 静态过程函数集合（DOP）：所有状态经 ctx 显式传递，无实例字段。 */
public final class NiuUuIREmit{
	public static void emitFinally(NiuUuIRContext ctx,CodeBlock fb,NiuUuIRCodeBlock codeBlock){
		if(fb==null) return;
		emitToCodeBlock(ctx,fb,codeBlock);
	}

	public static void emitTryExit(NiuUuIRContext ctx,NiuUuIRCodeBlock codeBlock){
		while(!ctx.tryContext.isEmpty()){
			TryCtx tc=ctx.tryContext.remove(ctx.tryContext.size()-1);
			if(!tc.caught) codeBlock.emit(new IRExcPop());
			emitFinally(ctx,tc.finallyBlock,codeBlock);
		}
	}

	public static void emitTypeDeclsFromSymbols(NiuUuIRContext ctx){
		String source=ctx.root!=null?ctx.root.sourceName:null;
		for(TypeSymbol ts: ctx.symbolTable.getTopLevelDecls(source)){
			if(ts==null||ts.declaration==null) continue;
			if(ts.aliasTarget!=null||ts.declaration.getType()==ASTType.TYPE_ALIAS){
				// typealias：编译期透明展开，无运行期代码（与旧 TYPE_ALIAS 分支一致）
				continue;
			}
			if(ts.isEnum){
				emitEnumDecl(ctx,(EnumDecl)ts.declaration);
			}
			else if(ts.isInterface){
				NiuUuIRGen.emitInterfaceDecl(ctx,(InterfaceDecl)ts.declaration);
			}
			else if(ts.isStruct){
				emitStructDecl(ctx,(StructDecl)ts.declaration);
			}
			else if(ts.declaration instanceof ClassDecl c){
				emitClass(ctx,c);
			}
		}
	}

	public static void emitRetain(NiuUuIRContext ctx,String val,String type,NiuUuIRCodeBlock block){
		if(val==null||!NiuUuIRUtil.isRefType(ctx,type)) return;
		String body="L_ret_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_rete_"+NiuUuIRUtil.freshLabel(ctx);
		String c=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(c,IRBinaryOp.CNE,val,"#0",IRType.I64));
		block.emit(new IRConditionalJump(c,body,end));
		block.emit(new IRLabel(body));
		// old = atomic_fetch_add(mem[val], 1)；retain 不需要旧值
		block.emit(new IRAtomicAdd(NiuUuIRUtil.newTemp(ctx),val+"+0","#1"));
		block.emit(new IRLabel(end));
	}

	public static void emitReleaseBody(NiuUuIRContext ctx,String val,TypeSymbol ts,NiuUuIRCodeBlock block){
		if(ts==null||val==null) return;
		// 析构：按符号表找 <destroy>（模板实例没有 declaration，不能靠 AST 找）
		for(FunctionSymbol m: ts.methods.values()){
			if("<destroy>".equals(m.originalName)){
				// 模板实例析构：使用方生成实现（COMDAT）。已经有代码的（本地类由
				// emitClass 的 emitDestructorFuncDecl 生成过）**不要**再走一遍 ——
				// ensureTemplateInstanceCode 不检查 irObject.codes，重复生成会把已落地的
				// 析构函数覆盖成"在无函数上下文里重建"的版本，函数体积与代码布局都会变
				// （实测 std vmm −544 字节）。
				if(!ctx.emittedTemplateInstances.contains(m.name)&&!ctx.irObject.codes.containsKey(m.name)){
					NiuUuIRUtil.ensureTemplateInstanceCode(ctx,m);
				}
				// ★ ensureTemplateInstanceCode 可能因为 declaration.code 缺失而跳过生成
				//   （模板实例的析构在 IR 阶段物化，declaration 不稳定）。此时若照发调用，
				//   链接期报「未解析的同模块函数引用 c_dsty_<T>」（实测 12 个项目编译失败）。
				//   release stub 下面还有内联的引用型字段释放，跳过这次调用是安全的降级。
				if(!ctx.irObject.codes.containsKey(m.name)) break;
				List<String> dargs=new ArrayList<>();
				dargs.add(val);
				block.emit(new IRCall(ts.name,m.name,dargs,null,IRType.VOID));
				break;
			}
		}
		// 默认析构：释放对象里的引用型字段（否则字段引用的对象永远不回收）
		// 递归展开字段类型的释放代码；自引用类型（链表等）用栈集合截断，避免无限递归
		if(!ts.isInterface&&!ctx.arcReleaseStack.contains(ts.name)){
			ctx.arcReleaseStack.add(ts.name);
			for(FieldSymbol f: ts.fields.values()){
				if(f.isStatic||!NiuUuIRUtil.isRefType(ctx,f.typeName)) continue;
				String fv=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,val+"+"+f.offset,fv,IRType.I64));
				emitRelease(ctx,fv,f.typeName,block);
			}
			ctx.arcReleaseStack.remove(ts.name);
		}
	}

	public static void emitRelease(NiuUuIRContext ctx,String val,String type,NiuUuIRCodeBlock block){
		if(val==null||!NiuUuIRUtil.isRefType(ctx,type)) return;
		// C-146：整段固定流程（计数 -1 → 归零时按实际类型派发析构桩 → 无弱引用则 free）
		// 收在模块内的 `__rel$obj` 里。释放点有几万个，内联会把产物撑大 20KB。
		List<String> a=new ArrayList<>();
		a.add(val);
		String r=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCall("__rel$obj","__rel$obj",a,r,IRType.I64));
	}

	public static void emitAllocatorCall(NiuUuIRContext ctx,Symbol allocator,String sizeExpr,String dest,NiuUuIRCodeBlock block){
		if(!(allocator instanceof FunctionSymbol f)){
			block.emit(new IRAlloc(dest,sizeExpr,IRType.PTR));
			return;
		}
		List<String> a=new ArrayList<>();
		a.add(sizeExpr);
		emitStaticSymbolCall(ctx,f,a,dest,IRType.PTR,block);
	}

	public static void emitStaticSymbolCall(NiuUuIRContext ctx,FunctionSymbol f,List<String> args,String dest,IRType ret,NiuUuIRCodeBlock block){
		String owner=f.ownerType!=null?f.ownerType:"__global__";
		// AST 单态化实例（__mono_*）总在使用方模块发射代码，即便符号从依赖 export
		// 反序列化带回了 ownerModule，也不能当成跨模块调用（链接期找不到 import 槽）。
		boolean localMono=f.name!=null&&f.name.contains("__mono_");
		if(!localMono&&f.ownerModule!=null&&!f.ownerModule.equals(ctx.symbolTable.getModuleName())){
			String imp=f.ownerModule+"."+owner+"."+(f.originalName!=null?f.originalName:f.name)+NiuUuIRUtil.methodSig(ctx,f);
			block.emit(new IRCall(owner,imp,args,dest,ret,f.ownerModule));
		}
		else{
			block.emit(new IRCall(owner,f.name,args,dest,ret));
		}
	}

	public static void emitFreeGuarded(NiuUuIRContext ctx,String ptr,NiuUuIRCodeBlock block,Symbol deallocator){
		if(ptr==null) return;
		String body="L_fr_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_fre_"+NiuUuIRUtil.freshLabel(ctx);
		String c=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(c,IRBinaryOp.CNE,ptr,"#0",IRType.I64));
		block.emit(new IRConditionalJump(c,body,end));
		block.emit(new IRLabel(body));
		if(deallocator instanceof FunctionSymbol f){
			List<String> a=new ArrayList<>();
			a.add(ptr);
			emitStaticSymbolCall(ctx,f,a,null,IRType.VOID,block);
		}
		else{
			block.emit(new IRFree(ptr));
		}
		block.emit(new IRLabel(end));
	}

	public static void emitFreeGuarded(NiuUuIRContext ctx,String ptr,NiuUuIRCodeBlock block){
		emitFreeGuarded(ctx,ptr,block,null);
	}

	public static void emitStructCopy(NiuUuIRContext ctx,String dst,String src,String typeName,NiuUuIRCodeBlock block){
		// 基址必须折叠成纯寄存器：下面按 dst+off / src+off 拼地址，带 '+' 的基址会拼出
		// `@g+4+0` / `%l_x+4+0` 这种非法操作数（parseAddr 只支持一层 reg+imm）。
		dst=NiuUuIRUtil.flatAddr(ctx,dst,block);
		src=NiuUuIRUtil.flatAddr(ctx,src,block);
		int size=NiuUuIRUtil.structSizeOf(ctx,typeName);
		for(int off=0;off<size;off+=8){
			String t=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,src+"+"+off,t,IRType.I64));
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,dst+"+"+off,t,IRType.I64));
		}
		for(RefFieldSlot f: NiuUuIRUtil.structRefFields(ctx,typeName)){
			String v=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,dst+"+"+f.offset,v,IRType.I64));
			emitRetain(ctx,v,f.typeName,block);
		}
	}

	public static void emitStructAssign(NiuUuIRContext ctx,String dst,String src,String typeName,boolean releaseOld,NiuUuIRCodeBlock block){
		if(dst==null||src==null) return;
		if(dst.equals(src)) return;
		dst=NiuUuIRUtil.flatAddr(ctx,dst,block);
		src=NiuUuIRUtil.flatAddr(ctx,src,block);
		if(releaseOld){
			for(RefFieldSlot f: NiuUuIRUtil.structRefFields(ctx,typeName)){
				String ov=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,dst+"+"+f.offset,ov,IRType.I64));
				emitRelease(ctx,ov,f.typeName,block);
			}
		}
		emitStructCopy(ctx,dst,src,typeName,block);
	}

	public static void emitTopLevelGlobalVal(NiuUuIRContext ctx,ValueDeclStatement n){
		for(ValueDeclarator vd: n.values){
			String label=MangleUtil.mangleGlobalVariable(ctx.root,vd);
			emitGlobal(ctx,label,n.isConst,vd.initializer);
			emitGlobalAccessors(ctx,ctx.symbolTable.getGlobal(label));
		}
	}

	public static void emitGlobal(NiuUuIRContext ctx,String label,boolean isConst,ASTNode initializer){
		if(initializer!=null&&!NiuUuIRUtil.isLiteral(ctx,initializer)){
			throw new RuntimeException(
					"[IR] 顶层全局变量 "+label+" 的运行期初始化没有被 AST Lowering 拆进 "+yzrilyzr.niuuu.semantic.NiuUuModuleLoadLowering.FUNCTION_NAME+"："+initializer.toSource(
							new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
		}
		NiuUuIRGlobal global=new NiuUuIRGlobal();
		global.isConst=isConst;
		global.label=label;
		global.initializer=initializer;
		ctx.irObject.globals.put(label,global);
	}

	public static void emitGlobalAccessors(NiuUuIRContext ctx,VariableSymbol gv){
		if(gv==null||gv.name==null||gv.typeName==null) return;
		if(gv.fromModule!=null&&!gv.fromModule.equals(ctx.symbolTable.getModuleName())) return;
		if((!gv.isPublic&&!gv.isExported)||gv.isConst) return;
		if(gv.typeName.indexOf('<')>=0||NiuUuIRUtil.structTypeNameOrNull(ctx,gv.typeName)!=null) return;
		NiuUuIRGen.emitGlobalGetter(ctx,gv);
		emitGlobalSetter(ctx,gv);
	}

	public static void emitGlobalSetter(NiuUuIRContext ctx,VariableSymbol gv){
		String label=NiuUuIRUtil.globalAccessorLabel(ctx,gv,true);
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRUtil.registerSyntheticGlobalAccessor(ctx,gv,label,true);
		NiuUuIRCodeBlock blk=new NiuUuIRCodeBlock();
		blk.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		String savedRet=ctx.currentReturnTypeName;
		String savedStruct=ctx.currentReturnStructType;
		Map<String,String> savedParams=new HashMap<>(ctx.paramMap);
		Map<String,String> savedParamTypes=new HashMap<>(ctx.paramTypes);
		try{
			ctx.currentOwnerType=null;
			NiuUuIRUtil.beginFunction(ctx,"void");
			ctx.paramMap.put("v","%p0");
			ctx.paramTypes.put("v",gv.typeName);
			// C-158：setter 形参借用、写入槽不再 retain——调用点（AST）的
			// __niuuu_retain 已承担「复制进全局槽」的计数
			NiuUuIRUtil.storeFieldNoArc(ctx,blk,"@"+gv.name,gv.typeName,"%p0");
			blk.emit(new IRReturn(null));
			ctx.irObject.codes.put(label,blk);
		}finally{
			ctx.currentOwnerType=savedOwner;
			ctx.currentReturnTypeName=savedRet;
			ctx.currentReturnStructType=savedStruct;
			ctx.paramMap.clear();
			ctx.paramMap.putAll(savedParams);
			ctx.paramTypes.clear();
			ctx.paramTypes.putAll(savedParamTypes);
		}
	}

	public static void emitClass(NiuUuIRContext ctx,ClassDecl n){
		if(n.name==null||n.name.name==null) return;
		if(!n.name.templateTypeName.isEmpty()){
			// 模板类：AOT 单态化 ——?为每个已实例化的类型生成一份代码，模板本身不生?
			for(TypeSymbol inst: ctx.symbolTable.getTemplateInstancesOf(n.name.name.value)){
				emitClassInstance(ctx,inst);
			}
			return;
		}
		TypeSymbol clazz=ctx.symbolTable.getType(n.name.name.value);
		if(clazz==null) return;
		if(n.destructor!=null){
			yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(n.destructor,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,n.destructor,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(n.destructor,ctx.symbolTable);
			String label=MangleUtil.mangleClassDestructor(clazz.runtimeName());
			emitDestructorFuncDecl(ctx,label,n.destructor,clazz.name);
		}
		for(ConstructorFuncDecl fd: n.constructors){
			yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(fd,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,fd,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(fd,ctx.symbolTable);
			String label=MangleUtil.mangleClassConstructor(ctx.dict,clazz.runtimeName(),fd);
			emitConstructorFunction(ctx,label,fd,clazz.name);
		}
		for(Map.Entry<String,FunctionSymbol> fd: clazz.methods.entrySet()){
			FunctionSymbol m=fd.getValue();
			// 构?析构已经由上面的 n.constructors / n.destructor 生成过，
			// 这里再按普通方法生成会用空代码块覆盖掉（ConstructorFuncDecl 不是 FunctionDecl?
			if("<init>".equals(m.originalName)||"<destroy>".equals(m.originalName)) continue;
			// 模板方法（如 System.arraycopy<T>）：不生成模板本体，只按调用点实例生成
			if(!m.templateParams.isEmpty()) continue;
			if(m.declaration!=null){
				yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(m.declaration,ctx.symbolTable);
				yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,m.declaration,ctx.symbolTable);
				yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(m.declaration,ctx.symbolTable);
			}
			emitCodeBlock(ctx,fd.getKey(),m);
		}
		// 静态方法（和顶层函数一样，无隐?this?
		for(Map.Entry<String,FunctionSymbol> fd: clazz.staticMethods.entrySet()){
			FunctionSymbol m=fd.getValue();
			if(!m.templateParams.isEmpty()) continue;   // 模板方法同上
			// 合成的跨模块静态字段访问器（declaration==null）：代码由
			// emitStaticFieldAccessors 手写 IR 生成，这里不能再按 AST 走一遍（会覆盖成空块）
			if(m.declaration==null) continue;
			yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(m.declaration,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,m.declaration,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(m.declaration,ctx.symbolTable);
			emitCodeBlock(ctx,fd.getKey(),m);
		}
		// 跨模块静态字段访问器（必须在 staticMethods 遍历之后：先让真实方法落地）
		emitStaticFieldAccessors(ctx,clazz);
		// 释放桩：按对象实际类型释放字段（VTable 末尾隐藏槽指向它）
		emitReleaseStub(ctx,clazz);
	}

	public static void emitReleaseObjFunc(NiuUuIRContext ctx){
		String label="__rel$obj";
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRCodeBlock cb=new NiuUuIRCodeBlock();
		cb.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=null;
		NiuUuIRUtil.beginFunction(ctx,"void",1);
		String obj=NiuUuIRUtil.thisOperand(ctx);
		String body="L_robj_"+NiuUuIRUtil.freshLabel(ctx);
		String rele="L_robjf_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_robje_"+NiuUuIRUtil.freshLabel(ctx);
		String c=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(c,IRBinaryOp.CNE,obj,"#0",IRType.I64));
		cb.emit(new IRConditionalJump(c,body,end));
		cb.emit(new IRLabel(body));
		String old=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAtomicAdd(old,obj+"+0","#-1"));
		String c2=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(c2,IRBinaryOp.CEQ,old,"#1",IRType.I64));
		cb.emit(new IRConditionalJump(c2,rele,end));
		cb.emit(new IRLabel(rele));
		List<String> a=new ArrayList<>();
		a.add(obj);
		String r=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRCall("__rel$dispatch","__rel$dispatch",a,r,IRType.I64));
		// item 23：还有弱引用时**不能** free —— WeakRef.get() 要靠 strong_ref==0 判断
		// 对象已死并返回 null，而它读的是对象内存。留给最后一个 __niuuu_weak_release。
		String wr=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,obj+"+8",wr,IRType.I64));
		String cw=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(cw,IRBinaryOp.CEQ,wr,"#0",IRType.I64));
		String wf="L_robjw_"+NiuUuIRUtil.freshLabel(ctx);
		String we="L_robjwe_"+NiuUuIRUtil.freshLabel(ctx);
		cb.emit(new IRConditionalJump(cw,wf,we));
		cb.emit(new IRLabel(wf));
		// 自定义 std：对象释放必须走 interface.object.name 里定义的 operator_delete
		// （与 new 的 operator_new 配对），而不是硬编码 IRFree —— 否则用户分配器
		// 的释放逻辑（计数/日志/内存池归还）永远不执行。
		FunctionSymbol objDelete=null;
		String objectName=ctx.dict.req(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		if(objectName!=null){
			// operator_delete 定义在 interface.object.name 指定的 Object 接口里
			// （作为 static 成员方法），不在顶层函数表。
			TypeSymbol objectTs=ctx.symbolTable.getType(objectName);
			if(objectTs!=null){
				for(FunctionSymbol f: objectTs.staticMethods.values()){
					if("operator_delete".equals(f.originalName)){
						objDelete=f;
						break;
					}
				}
			}
		}
		if(objDelete!=null){
			List<String> da=new ArrayList<>();
			da.add(obj);
			emitStaticSymbolCall(ctx,objDelete,da,null,IRType.VOID,cb);
		}
		else{
			cb.emit(new IRFree(obj));
		}
		cb.emit(new IRLabel(we));
		cb.emit(new IRLabel(end));
		cb.emit(new IRReturn(null));
		ctx.currentOwnerType=savedOwner;
		ctx.irObject.codes.put(label,cb);
	}

	public static void emitReleaseDispatchFunc(NiuUuIRContext ctx){
		String label="__rel$dispatch";
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRCodeBlock cb=new NiuUuIRCodeBlock();
		cb.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=null;
		NiuUuIRUtil.beginFunction(ctx,"int64",1);
		String obj=NiuUuIRUtil.thisOperand(ctx);
		String meta=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,obj+"+16",meta,IRType.I64));
		String vt=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,meta+"+"+TypeMeta.META_VTABLE,vt,IRType.I64));
		String cnt=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,vt+"+"+TypeMeta.VT_SLOT_COUNT,cnt,IRType.I64));
		String off=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(off,IRBinaryOp.MUL,cnt,"#8",IRType.I64));
		String base=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(base,IRBinaryOp.ADD,vt,"#"+TypeMeta.VT_SLOTS,IRType.I64));
		String addr=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(addr,IRBinaryOp.ADD,base,off,IRType.I64));
		String dtor=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,addr+"+0",dtor,IRType.I64));
		String callL="L_disp_"+NiuUuIRUtil.freshLabel(ctx);
		String noL="L_dispn_"+NiuUuIRUtil.freshLabel(ctx);
		String has=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(has,IRBinaryOp.CNE,dtor,"#0",IRType.I64));
		cb.emit(new IRConditionalJump(has,callL,noL));
		cb.emit(new IRLabel(callL));
		List<String> a=new ArrayList<>();
		a.add(obj);
		String ret=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRCallIndirect("__releaseStub",dtor,a,ret,IRType.I64));
		String one=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(one,IRBinaryOp.ADD,"#1","#0",IRType.I64));
		cb.emit(new IRReturn(one));
		cb.emit(new IRLabel(noL));
		String zero=NiuUuIRUtil.newTemp(ctx);
		cb.emit(new IRAssign(zero,IRBinaryOp.ADD,"#0","#0",IRType.I64));
		cb.emit(new IRReturn(zero));
		ctx.currentOwnerType=savedOwner;
		ctx.irObject.codes.put(label,cb);
	}

	public static void emitReleaseStub(NiuUuIRContext ctx,TypeSymbol ts){
		if(ts==null||ts.name==null||ts.isInterface||ts.isEnum||ts.isStruct) return;
		String label=TypeMeta.releaseStubName(ts.runtimeName());
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRCodeBlock cb=new NiuUuIRCodeBlock();
		cb.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=ts.name;
		NiuUuIRUtil.beginFunction(ctx,"void",1);
		emitReleaseBody(ctx,NiuUuIRUtil.thisOperand(ctx),ts,cb);
		cb.emit(new IRReturn(null));
		ctx.currentOwnerType=savedOwner;
		ctx.irObject.codes.put(label,cb);
	}

	public static void emitAllReleaseStubs(NiuUuIRContext ctx){
		// 私有类型的字段解析要按「类型所属源文件」查符号表（`class Res` 这类文件私有类
		// 在别的 sourceName 下查不到 → 释放桩里解析字段 `id` 会报"找不到标识符"）。
		// visitRoot 期间 currentSource 是当前文件，这里已经是 generate() 末尾，必须按 t.sourceName 逐个切。
		String savedSource=ctx.symbolTable.currentSource;
		try{
			for(TypeSymbol t: TypeMeta.metaTypes(ctx.symbolTable,ctx.compiler.dependencyTypeNames())){
				ctx.symbolTable.currentSource=t.sourceName!=null?t.sourceName:savedSource;
				emitReleaseStub(ctx,t);
			}
		}finally{
			ctx.symbolTable.currentSource=savedSource;
		}
	}

	public static void emitStaticFieldAccessors(NiuUuIRContext ctx,TypeSymbol clazz){
		if(clazz==null||clazz.name==null) return;
		String mod=ctx.symbolTable.getModuleName();
		if(clazz.fromModule!=null&&!clazz.fromModule.equals(mod)) return;   // 外部类型：槽在定义模块
		if(!clazz.isExported) return;                                        // 不导出的类型跨模块不可见
		if(!clazz.templateParams.isEmpty()) return;                          // 模板类：按实例各自一份
		for(FieldSymbol f: clazz.staticFields.values()){
			if(f==null||f.name==null||f.typeName==null) continue;
			if(!f.isPublic) continue;
			if(f.isConst||f.hasConstValue||f.hasConstString) continue;      // 编译期常量 → rodata
			if(f.typeName.indexOf('<')>=0) continue;                        // 未替换的模板参数
			if(NiuUuIRUtil.structTypeNameOrNull(ctx,f.typeName)!=null) continue;            // 值语义 struct：sret 跨模块暂不支持
			NiuUuIRGen.emitStaticFieldGetter(ctx,clazz,f);
			emitStaticFieldSetter(ctx,clazz,f);
		}
	}

	public static void emitStaticFieldSetter(NiuUuIRContext ctx,TypeSymbol clazz,FieldSymbol f){
		String label=NiuUuIRUtil.staticFieldAccessorLabel(ctx,clazz.runtimeName(),f.name,true);
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRUtil.registerSyntheticStaticMethod(ctx,clazz,label,f,true);
		NiuUuIRCodeBlock blk=new NiuUuIRCodeBlock();
		blk.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		String savedRet=ctx.currentReturnTypeName;
		String savedStruct=ctx.currentReturnStructType;
		Map<String,String> savedParams=new HashMap<>(ctx.paramMap);
		Map<String,String> savedParamTypes=new HashMap<>(ctx.paramTypes);
		try{
			ctx.currentOwnerType=clazz.name;
			NiuUuIRUtil.beginFunction(ctx,"void");
			// 形参按**借用**语义：写入槽前 retain（owned=false），调用方保留自己的所有权
			ctx.paramMap.put("v","%p0");
			ctx.paramTypes.put("v",f.typeName);
			// C-158：写入槽不再 retain（调用点 AST 的 __niuuu_retain 承担计数）
			NiuUuIRUtil.storeFieldNoArc(ctx,blk,"@"+MangleUtil.mangleStaticField(clazz.runtimeName(),f.name),f.typeName,"%p0");
			blk.emit(new IRReturn(null));
			ctx.irObject.codes.put(label,blk);
		}finally{
			ctx.currentOwnerType=savedOwner;
			ctx.currentReturnTypeName=savedRet;
			ctx.currentReturnStructType=savedStruct;
			ctx.paramMap.clear();
			ctx.paramMap.putAll(savedParams);
			ctx.paramTypes.clear();
			ctx.paramTypes.putAll(savedParamTypes);
		}
	}

	public static void emitClassInstance(NiuUuIRContext ctx,TypeSymbol inst){
		String instName=inst.name;
		if("1".equals(System.getenv("MALA_IR_AUDIT"))) System.err.println("[AUDIT-IR-TPL] IR 仍在生成类模板实例: "+instName);
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=instName;
		// 实例的方?构?析构/静态方法（mangle 已含实例名，S3 复制?
		for(Map.Entry<String,FunctionSymbol> fd: inst.methods.entrySet()){
			emitInstanceMethod(ctx,fd,instName);
		}
		for(Map.Entry<String,FunctionSymbol> fd: inst.staticMethods.entrySet()){
			emitInstanceMethod(ctx,fd,instName);
		}
		ctx.currentOwnerType=savedOwner;
		// 模板实例也有自己的 VTable（各自 ClassMeta）→ 释放桩按实例生成
		emitReleaseStub(ctx,inst);
	}

	public static void emitInstanceMethod(NiuUuIRContext ctx,Map.Entry<String,FunctionSymbol> fd,String instName){
		FunctionSymbol m=fd.getValue();
		// 类实例里的泛型方法本体不直接生成；等实际调用点单态化出
		// templateParams 为空的具体 clone 再生成。否则会拿未替换的 U/T
		// 去生成函数体（例如 ident<T>(v) 在 IR 找不到全局函数）。
		if(!m.templateParams.isEmpty()) return;
		// 类模板实例的方法体由 S3 复制符号、代码仍可能带着源级 ARC 内建；
		// 生成前补跑 AST lowering（幂等），IR 不再解释任何 ARC 语义。
		yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(m.declaration,ctx.symbolTable);
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,m.declaration,ctx.symbolTable);
		yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(m.declaration,ctx.symbolTable);
		if("<init>".equals(m.originalName)){
			emitConstructorFunction(ctx,fd.getKey(),(ConstructorFuncDecl)m.declaration,instName);
		}
		else if("<destroy>".equals(m.originalName)){
			emitDestructorFuncDecl(ctx,fd.getKey(),(DestructorFuncDecl)m.declaration,instName);
		}
		else{
			emitCodeBlock(ctx,fd.getKey(),m);
		}
	}

	public static void emitInterfaceDeclFormal(NiuUuIRContext ctx,InterfaceDecl n){
		TypeSymbol owner=ctx.symbolTable.getType(n.name.name.value);
		String mangleOwner=owner!=null?owner.runtimeName():n.name.name.value;
		String ownerName=owner!=null?owner.name:n.name.name.value;
		for(FunctionDecl fd: n.methods){
			if(fd.code==null) continue;
			ctx.compiler.logger.i("[IR-IFACE] "+ctx.root.sourceName+"::"+n.name.name.value+"."+fd.name.value);
			String label=MangleUtil.mangleInterfaceMethod(ctx.dict,ctx.root,mangleOwner,fd);
			emitCodeBlock(ctx,label,fd.code,ownerName,fd);
		}
		// C-153：接口的 static fn 不进 VTable（S1 已分流到 staticMethods），
		// 但函数体仍要像 class.staticMethods 一样发射，否则 new/delete 默认
		// 分配器（Object.operator_*）在链接期解析不到。
		if(owner!=null){
			for(Map.Entry<String,FunctionSymbol> e: owner.staticMethods.entrySet()){
				FunctionSymbol m=e.getValue();
				if(m.templateParams.isEmpty()&&m.declaration!=null) emitCodeBlock(ctx,e.getKey(),m);
			}
		}
		// C-31：interface 的 public 可变静态字段访问器
		if(owner!=null) emitStaticFieldAccessors(ctx,owner);
	}

	public static void emitInterfaceInstance(NiuUuIRContext ctx,TypeSymbol inst){
		String instName=inst.name;
		if("1".equals(System.getenv("MALA_IR_AUDIT"))) System.err.println("[AUDIT-IR-TPL] IR 仍在生成接口模板实例: "+instName);
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=instName;
		for(Map.Entry<String,FunctionSymbol> fd: inst.methods.entrySet()){
			FunctionSymbol m=fd.getValue();
			// 方法级模板（fn m<T>(...)）：不生成模板本体，只按调用点实例生成
			if(!m.templateParams.isEmpty()) continue;
			// 纯虚方法（无方法体）：不生成（emitCodeBlock(FunctionSymbol) 会生成空函数）
			if(!(m.declaration instanceof FunctionDecl)||((FunctionDecl)m.declaration).code==null){
				continue;
			}
			emitCodeBlock(ctx,fd.getKey(),m);
		}
		ctx.currentOwnerType=savedOwner;
	}

	public static void emitStructDecl(NiuUuIRContext ctx,StructDecl n){
		if(n.name==null||n.name.name==null) return;
		// 泛型结构体（struct Vector<T>）：和模板类一样 AOT 单态化 —— 模板本体
		// 不生成（体内引用形式泛型 T 无法解析语义），按实例生成
		if(!n.name.templateTypeName.isEmpty()){
			for(TypeSymbol inst: ctx.symbolTable.getTemplateInstancesOf(n.name.name.value)){
				emitStructInstance(ctx,n,inst);
			}
			return;
		}
		TypeSymbol owner=ctx.symbolTable.getType(n.name.name.value);
		String mangleOwner=owner!=null?owner.runtimeName():n.name.name.value;
		// ownerType 参与类型推断（this 的类型名 / 静态分派），必须是源码里的名字；
		// 只有 mangle 需要带文件限定的运行期名
		String ownerName=owner!=null?owner.name:n.name.name.value;
		if(n.destructor!=null){
			String label=MangleUtil.mangleStructDestructor(mangleOwner);
			emitDestructorFuncDecl(ctx,label,n.destructor,ownerName);
		}
		for(ConstructorFuncDecl fd: n.constructors){
			String label=MangleUtil.mangleStructConstructor(ctx.dict,mangleOwner,fd);
			emitConstructorFunction(ctx,label,fd,ownerName);
		}
		for(FunctionDecl fd: n.methods){
			String label=MangleUtil.mangleStructMethod(ctx.dict,ctx.root,mangleOwner,fd);
			emitCodeBlock(ctx,label,fd.code,ownerName,fd);
		}
		// C-31：struct 的 public 可变静态字段也需要跨模块访问器（与 class 同口径）
		if(owner!=null) emitStaticFieldAccessors(ctx,owner);
	}

	public static void emitStructInstance(NiuUuIRContext ctx,StructDecl n,TypeSymbol inst){
		String instName=inst.name;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=instName;
		// 模板实例的构造/析构也必须生成：这些符号不属于 methods map，
		// 使用方 `Box<int32>(...)` 会直接调 s_init_Box<int32>_...；只生成方法会让
		// 链接器报「未找到同模块函数」（C-01/C-04 的最小复现）。
		if(n.destructor!=null){
			String label=MangleUtil.mangleStructDestructor(instName);
			emitDestructorFuncDecl(ctx,label,n.destructor,instName);
		}
		for(ConstructorFuncDecl c: n.constructors){
			String label=MangleUtil.mangleStructConstructor(ctx.dict,instName,c);
			emitConstructorFunction(ctx,label,c,instName);
		}
		for(Map.Entry<String,FunctionSymbol> fd: inst.methods.entrySet()){
			emitInstanceMethod(ctx,fd,instName);
		}
		for(Map.Entry<String,FunctionSymbol> fd: inst.staticMethods.entrySet()){
			emitInstanceMethod(ctx,fd,instName);
		}
		emitStaticFieldAccessors(ctx,inst);
		ctx.currentOwnerType=savedOwner;
	}

	public static void emitEnumDecl(NiuUuIRContext ctx,EnumDecl n){
		// 枚举成员在 S1 注册为类型的静态常量字段，IR 侧无需生成全局量；
		// 访问时（MyEnum.MEMBER）由 genMemberRead 直接内联常量值。
		// C-31：enum 上如果有 public 可变静态字段，同样生成跨模块访问器。
		if(n.name!=null&&n.name.value!=null){
			TypeSymbol owner=ctx.symbolTable.getType(n.name.value);
			if(owner!=null) emitStaticFieldAccessors(ctx,owner);
		}
	}

	public static void emitGlobalFunction(NiuUuIRContext ctx,FunctionDecl fd){
		if(fd.isNative()){
			emitNativeFunction(ctx,fd);
			return;
		}
		// 模板函数：AOT 单态化，仅按调用点实例生成代码（模板本身不生成）。
		// 必须在 lowerLateBeforeIR 之前 return：模板本体的 is_obj_ref(T) 等内建
		// 此刻 T 未具体化，若被 lower 就地替换成 false 会污染单态化实例（delete[]
		// 对 class 元素漏 release → 泄漏）。实例的 lower 由 ensureTemplateInstanceCode0
		// 在完成 T 替换后完成。
		FunctionSymbol tpl=ctx.symbolTable.getFunction(MangleUtil.mangleFunction(ctx.dict,ctx.root,fd));
		if(tpl!=null&&!tpl.templateParams.isEmpty()) return;
		NiuUuIRUtil.lowerLateBeforeIR(ctx,fd);
		String label=MangleUtil.mangleFunction(ctx.dict,ctx.root,fd);
		ctx.currentFnLabel=label;
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=null;
		NiuUuIRUtil.beginFunction(ctx,NiuUuIRUtil.returnTypeOfDecl(ctx,fd));
		int idx=0;
		for(Parameter p: fd.arguments.params){
			NiuUuIRUtil.putParam(ctx,p,idx++);
		}
		NiuUuIRUtil.startFunctionCleanup(ctx,codeBlock);
		if(fd.code!=null){
			NiuUuIRARC.arcPushScope(ctx);
			for(ASTNode nd: fd.code.nodes){
				emitToCodeBlock(ctx,nd,codeBlock);
			}
			NiuUuIRARC.arcPopScope(ctx,codeBlock);   // 函数退出：release 局部引用（RAII?
		}
		// 函数（含导出）一律以 RETURN 收尾：VM 的 dispatchLoop 对顶层调用会
		// PUSH_CALL 指向模块末尾 HALT 的返回地址，RETURN 对宿主顶层调用和
		// 跨模块/同模块嵌套调用都安全；旧设计让导出函数跳 __module_end__
		// （HALT）直接终止执行，会杀死嵌套调用方。
		// ★ 2026-11-04：函数体已以 return 语句结束时不再追加默认 return null，
		// 避免 return 后的不可达死代码（fib 递归每层省 2 条 leave/return）。
		boolean lastIsReturn=!codeBlock.irInstructions.isEmpty()&&codeBlock.irInstructions.get(codeBlock.irInstructions.size()-1) instanceof IRReturn;
		if(!lastIsReturn){
			codeBlock.emit(new IRReturn(null));
		}
		NiuUuIRUtil.endFunctionCleanup(ctx,codeBlock);
		ctx.irObject.codes.put(label,codeBlock);
		ctx.currentOwnerType=savedOwner;
	}

	public static void emitNativeFunction(NiuUuIRContext ctx,FunctionDecl fd){
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		NiuUuIRUtil.beginFunction(ctx,null);
		int idx=0;
		for(Parameter p: fd.arguments.params){
			NiuUuIRUtil.putParam(ctx,p,idx++);
		}
		// native 调用：参数已?%p0..（r1..），直接调用
		String callee=fd.name.value;
		int argCount=fd.arguments.params.size();
		List<String> args=new ArrayList<>();
		for(int i=0;i<argCount;i++) args.add("%p"+i);
		codeBlock.emit(new IRCallNative(callee,callee,args,null,IRType.VOID));
		// native 函数同样以 RETURN 收尾（见 emitGlobalFunction 的注释）
		codeBlock.emit(new IRReturn(null));
		ctx.irObject.codes.put(MangleUtil.mangleFunction(ctx.dict,ctx.root,fd),codeBlock);
	}

	public static void emitConstructorFunction(NiuUuIRContext ctx,String label,ConstructorFuncDecl fd,String ownerType){
		// IR 发射入口统一补跑：构造器 AST 可能来自模板实例/符号副本，
		// 与 S6 主 lowering 遍历到的不一定是同一个对象。
		NiuUuIRUtil.lowerLateBeforeIR(ctx,fd);
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=ownerType;
		NiuUuIRUtil.beginFunction(ctx,null);
		// 构造函数第一个参数是隐式 this?p0），显式参数?%p1 开?
		int idx=1;
		for(Parameter p: fd.arguments.params){
			if(p.name==null||p.name.value==null){
				idx++;
				continue;
			}
			NiuUuIRUtil.putParam(ctx,p,idx++);
		}
		// 构造初始值列?ctx.field = expr
		for(InitializerEntry ie: fd.initializers){
			if(ie==null||ie.name==null) continue;
			List<ASTNode> ieArgs=NiuUuIRUtil.initArgs(ctx,ie);
			if(ieArgs.isEmpty()) continue;
			// 构造委托 this(...)：可能多实参
			if("this".equals(ie.name.value)){
				TypeSymbol ts=ctx.symbolTable.getType(ownerType);
				List<String> cargs=new ArrayList<>();
				List<String> cargTypes=new ArrayList<>();
				for(ASTNode a: ieArgs) cargTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				FunctionSymbol ctor=ts!=null?NiuUuIRResolve.resolveStructCtor(ctx,ts,cargTypes,cargTypes.size()):null;
				ArgumentList av=new ArgumentList();
				av.args=new ArrayList<>(ieArgs);
				int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,cargTypes);
				cargs.add("%p0");
				if(packVa>=0){
					for(int k=0;k<packVa&&k<ieArgs.size();k++){
						cargs.add(NiuUuIRGen.genExpr(ctx,ieArgs.get(k),codeBlock));
					}
					List<String> ov=new ArrayList<>();
					List<String> ot=new ArrayList<>();
					cargs.add(NiuUuIRGen.genVarArgArray(ctx,ctor,av,packVa,ov,ot));
					if(ctor!=null){
						codeBlock.emit(new IRCall(ts.name,ctor.name,cargs,null,IRType.VOID));
						NiuUuIRARC.arcReleaseTemps(ctx,ov,ot,codeBlock);
					}
				}
				else{
					for(ASTNode a: ieArgs) cargs.add(NiuUuIRGen.genExpr(ctx,a,codeBlock));
					if(ctor!=null){
						codeBlock.emit(new IRCall(ts.name,ctor.name,cargs,null,IRType.VOID));
					}
				}
				if(ctor==null){
					throw new RuntimeException("[IR] 无法解析构造委托 this(...)，参数类型不匹配（"+(ts!=null?ts.name:ownerType)+"）");
				}
				continue;
			}
			ASTNode ieValue=ieArgs.get(0);
			int off=NiuUuIRUtil.requireCtorInitFieldOffset(ctx,ownerType,ie.name.value,ownerType+" 的构造函数");
			String v=NiuUuIRGen.genExpr(ctx,ieValue,codeBlock);
			boolean owned=NiuUuIRUtil.isOwnedExpr(ctx,ieValue);
			String ftype=NiuUuIRUtil.requireCtorInitFieldType(ctx,ownerType,ie.name.value,ownerType+" 的构造函数");
			if(NiuUuIRUtil.isRefType(ctx,ftype)){
				if(!owned) emitRetain(ctx,v,ftype,codeBlock);
			}
			codeBlock.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"%p0+"+off,v,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,ftype))));
		}
		if(fd.code!=null){
			NiuUuIRARC.arcPushScope(ctx);
			for(ASTNode nd: fd.code.nodes){
				emitToCodeBlock(ctx,nd,codeBlock);
			}
			NiuUuIRARC.arcPopScope(ctx,codeBlock);   // 构造函数退出：release 局部引?
		}
		codeBlock.emit(new IRReturn(null));
		ctx.irObject.codes.put(label,codeBlock);
		ctx.currentOwnerType=savedOwner;
	}

	public static void emitDestructorFuncDecl(NiuUuIRContext ctx,String label,DestructorFuncDecl destructor,String ownerType){
		// 同构造器：发射前按实际拿到的 AST 对象补跑，杜绝副本次级逃逸。
		NiuUuIRUtil.lowerLateBeforeIR(ctx,destructor);
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=ownerType;
		NiuUuIRUtil.beginFunction(ctx,null);
		if(destructor.code!=null){
			NiuUuIRARC.arcPushScope(ctx);
			for(ASTNode nd: destructor.code.nodes){
				emitToCodeBlock(ctx,nd,codeBlock);
			}
			NiuUuIRARC.arcPopScope(ctx,codeBlock);
		}
		codeBlock.emit(new IRReturn(null));
		ctx.irObject.codes.put(label,codeBlock);
		ctx.currentOwnerType=savedOwner;
	}

	public static void emitCodeBlock(NiuUuIRContext ctx,String label,FunctionSymbol cb){
		// 最终发射入口兜底：符号表里的 declaration 可能是 S3 复制出的另一份 AST，
		// 上游按 ClassDecl 补跑 lowering 时未必覆盖到这一份。
		NiuUuIRUtil.lowerLateBeforeIR(ctx,cb.declaration);
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		int savedImplicitThis=ctx.currentImplicitThis;
		ctx.currentOwnerType=cb.ownerType;
		if(cb.declaration instanceof FunctionDecl){
			FunctionDecl fd=(FunctionDecl)cb.declaration;
			ctx.currentFnSym=cb;
			NiuUuIRUtil.beginFunction(ctx,cb.returnType,(cb.ownerType!=null&&!cb.isStatic)?1:0);
			// ★ 与另两个 emitCodeBlock 重载一致：发射方法体前重置函数级 ARC 清理表。
			//   漏掉它 → functionCleanupLocals 跨方法累积，上一个方法的局部引用槽
			//   （如 `r: RippleState` → %l_r）泄漏进本方法 cleanup → 在本方法的
			//   同名帧内 struct 槽（如 getRippleBounds 的 `r: Rect`）上发 MOVE null /
			//   __rel$obj → codegen localSlots 无槽位崩溃。
			NiuUuIRUtil.startFunctionCleanup(ctx,codeBlock);
			// 实例方法第一个参数是隐式 this?p0），显式参数?%p1 开始；静态方法从 %p0 开?
			int idx=(cb.ownerType!=null&&!cb.isStatic)?1:0;
			for(Parameter p: fd.arguments.params){
				// 无参数名的形参（?operator==(null)）只占位，不做名字映?
				if(p.name==null||p.name.value==null){
					idx++;
					continue;
				}
				NiuUuIRUtil.putParam(ctx,p,idx++);
			}
			if(fd.code!=null){
				NiuUuIRARC.arcPushScope(ctx);
				for(ASTNode nd: fd.code.nodes){
					emitToCodeBlock(ctx,nd,codeBlock);
				}
				NiuUuIRARC.arcPopScope(ctx,codeBlock);   // 方法退出：release 局部引?
			}
		}
		// 导出方法同样以 RETURN 收尾（见 emitGlobalFunction 的注释）
		codeBlock.emit(new IRReturn(null));
		NiuUuIRUtil.endFunctionCleanup(ctx,codeBlock);
		ctx.irObject.codes.put(label,codeBlock);
		ctx.currentOwnerType=savedOwner;
		ctx.currentImplicitThis=savedImplicitThis;
	}

	public static void emitCodeBlock(NiuUuIRContext ctx,String label,CodeBlock cb,String ownerType,FunctionDecl paramSource){
		// 接口/struct 方法体走这个入口；同样按实际发射的 CodeBlock 补跑一次。
		NiuUuIRUtil.lowerLateBeforeIR(ctx,paramSource,cb);
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		int savedImplicitThis=ctx.currentImplicitThis;
		ctx.currentOwnerType=ownerType;
		boolean instance=paramSource!=null&&ownerType!=null&&!ASTUtil.hasModifierFlag(paramSource,"static");
		NiuUuIRUtil.beginFunction(ctx,NiuUuIRUtil.returnTypeOfDecl(ctx,paramSource),instance?1:0);
		if(paramSource!=null){
			// 实例方法（含接口虚方?struct 实例方法）第一个参数是隐式 this
			int idx=instance?1:0;
			for(Parameter p: paramSource.arguments.params){
				if(p.name==null||p.name.value==null){
					idx++;
					continue;
				}
				NiuUuIRUtil.putParam(ctx,p,idx++);
			}
		}
		NiuUuIRUtil.startFunctionCleanup(ctx,codeBlock);
		if(cb!=null){
			NiuUuIRARC.arcPushScope(ctx);
			for(ASTNode nd: cb.nodes){
				emitToCodeBlock(ctx,nd,codeBlock);
			}
			NiuUuIRARC.arcPopScope(ctx,codeBlock);   // 方法/接口方法退出：release 局部引?
		}
		// 导出方法同样以 RETURN 收尾（见 emitGlobalFunction 的注释）
		codeBlock.emit(new IRReturn(null));
		NiuUuIRUtil.endFunctionCleanup(ctx,codeBlock);
		ctx.irObject.codes.put(label,codeBlock);
		ctx.currentOwnerType=savedOwner;
		ctx.currentImplicitThis=savedImplicitThis;
	}

	public static void emitToCodeBlock(NiuUuIRContext ctx,ASTNode n,NiuUuIRCodeBlock codeBlock){
		if(n==null) return;
		// 调试信息：压入本语句的源码位置。该语句期间 new 出的所有 IRInstruction
		// 在基类构造时自动抓取此位置打标（见 IRInstruction 的 ThreadLocal 栈）。
		// sourceName 用 symbolTable.currentSource（按块切换过，最准确）；行号从
		// srcToken 取（LSP Position 为 0-based，源码行 +1）。
		int dbgLine=n.srcToken!=null&&n.srcToken.sourceStartLine>=0?n.srcToken.sourceStartLine+1:-1;
		String dbgSrc=ctx.symbolTable.currentSource!=null?ctx.symbolTable.currentSource:(ctx.root!=null?ctx.root.sourceName:null);
		// 源码位置存到 codeBlock 上（emit 时打标），替代原 IRInstruction 的 ThreadLocal。
		String[] oldSrc=ctx.srcPosCtx.set(dbgSrc,dbgLine);
		try{
			emitToCodeBlockInner(ctx,n,codeBlock);
		}finally{
			ctx.srcPosCtx.restore(oldSrc);
		}
	}

	public static void emitToCodeBlockInner(NiuUuIRContext ctx,ASTNode n,NiuUuIRCodeBlock codeBlock){
		switch(n.getType()){
			case RETURN_STMT -> {
				ReturnStatement ret=(ReturnStatement)n;
				if(ret.expr!=null){
					// 引用返回（`fn f(): T&`）：返回的是**地址**，不是值 ——
					// 调用方据此既可以当右值（load），也可以当左值（store）。
					if(ctx.currentReturnStructType==null&&ctx.currentReturnTypeName!=null&&ctx.currentReturnTypeName.endsWith("&")){
						String addr=NiuUuIRUtil.lvalueAddressOf(ctx,ret.expr,codeBlock);
						if(addr==null){
							throw new RuntimeException(
									"返回类型 "+ctx.currentReturnTypeName+" 是引用，但 return 的表达式不是可取地址的 lvalue"+"（目前只支持局部变量与成员访问）  [fn="+ctx.currentFnLabel+"]");
						}
						// ★ 借用必须绑定到有主对象：new / 调用结果等无持有者的表达式
						// 借用返回会悬空（对象随表达式生命周期释放）。成员访问/下标递归判定。
						if(!NiuUuIRUtil.hasOwner(ctx,ret.expr)){
							throw new RuntimeException(
									"返回类型 "+ctx.currentReturnTypeName+" 是引用（借用），但 return 的表达式没有持有者"+"（new / 函数调用结果等），借用会悬空。请先让变量持有对象，再返回其借用。");
						}
						// 借用返回（T&）：调用点无条件 emitRelease 抵消（见 genCall 调用点），
						// 这里必须 retain 配对，否则接收者计数被调用点 -1 打低 → 提前释放
						// （use-after-free：StringBuilder.append 链 → toString 用已 free 的
						// sb → String.<init> 的 d 参数垃圾 → C++ Dispatch fault）。
						// ★ 例外：`return arr[i];` 的引用返回（`T& operator[]`）返回的是**元素槽地址**，
						// 不是对象指针 —— 拿它去 retain 会把槽地址当对象，直接把引用计数写到
						// 元素的字节里（实测 Array<MyBox> 写完立刻 Fault Trap）。元素的所有权归
						// 容器，借用不加减计数；调用点（genSubscript）也不 release。
						boolean elemSlotRef=ret.expr.getType()==ASTType.SUBSCRIPT_EXPR||NiuUuIRUtil.isElementSlotRef(ctx,ret.expr);
						// 返回字段槽地址（`return val;` val 是 FieldSymbol）时 addr 是槽地址，
						// 槽里存的是对象指针。emitRetain(addr) 会把槽地址当对象做 atomicAdd，
						// 写坏槽内容（SRef 天文数字/提前释放）。调用点对 operator[] 也不 release，
						// 这里配对不 retain。
						boolean fieldSlotReturn=ret.expr instanceof yzrilyzr.niuuu.parser.nodes.Identifier rid&&rid.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.FieldSymbol;
						boolean thisBorrow=NiuUuIRUtil.isPureThisBorrow(ctx,ctx.currentFnSym);
						if(!thisBorrow&&!elemSlotRef&&!fieldSlotReturn&&!"#0".equals(addr)){
							emitRetain(ctx,addr,ctx.currentReturnTypeName.substring(0,ctx.currentReturnTypeName.length()-1),codeBlock);
						}
						emitTryExit(ctx,codeBlock);
						NiuUuIRARC.arcReleaseAllScopes(ctx,codeBlock);
						codeBlock.emit(new IRReturn(addr));
					}
					else if(ctx.currentReturnStructType!=null){
						// 结构体返回（sret）：整块拷进调用方提供的存储，不走 r0
						String sval=NiuUuIRGen.genExpr(ctx,ret.expr,codeBlock);
						emitStructCopy(ctx,NiuUuIRUtil.sretParamOperand(ctx),sval,ctx.currentReturnStructType,codeBlock);
						emitTryExit(ctx,codeBlock);
						NiuUuIRARC.arcReleaseAllScopes(ctx,codeBlock);
						codeBlock.emit(new IRReturn(null));
					}
					else{
						// 借用返回（T& 方法调用，如 StringBuilder.append 链）的结果不能直接
						// return 成 owned 引用：表达式求值里 new 的自有临时会在 return 前被
						// 释放（接收者生命周期=表达式），返回的是悬垂借用指针（use-after-free）。
						// fail-closed：引导用变量承接后转移所有权（var b=...; ...; return b;）。
						if(ctx.currentReturnTypeName!=null&&!ctx.currentReturnTypeName.endsWith("&")&&NiuUuIRUtil.isBorrowedMethodCall(ctx,ret.expr)){
							throw new RuntimeException(
									"不能把借用返回（T& 方法调用）的结果直接 return 成 owned 引用："+"返回类型 "+ctx.currentReturnTypeName+"。借用值随接收者生命周期走，"+"return 时接收者已被释放（悬垂）。请先用变量承接并转移所有权，"+"例如：var b: "+ctx.currentReturnTypeName+" = ...; ...; return b;");
						}
						String val=NiuUuIRGen.genExpr(ctx,ret.expr,codeBlock);
						// 规范「this 借用语义」：cast<T>(this) 把借用转为自身引用，发生一次
						// retain +1（新持有者接管）；struct 的 cast<T>(this) 是值复制，走
						// sret 分支不在这里。此处只处理 class/interface 的引用返回。
						if(NiuUuIRUtil.isCastThisReturn(ctx,ret.expr)&&NiuUuIRUtil.isRefType(ctx,ctx.currentReturnTypeName)){
							emitRetain(ctx,val,ctx.currentReturnTypeName,codeBlock);
						}
						// 函数指针统一表示：返回类型是 fnptr 且表达式是闭包临时量（sret 在
						// 本函数栈帧里）→ 堆装箱后再返回指针，否则调用方拿到悬垂栈地址
						// （makeAdder 返回 [a](...) 闭包实测会悬垂）
						val=NiuUuIRUtil.boxClosureForFnPtr(ctx,ctx.currentReturnTypeName,ret.expr,val,codeBlock);
						// 闭包 box 是 %tN 堆对象，所有权随返回值转移给调用方。记录函数级元信息，
						// 让调用点把它登记为 owned 堆 struct（出作用域析构 + free）。
						if(ctx.lastClosureBoxType!=null&&ctx.currentFnLabel!=null) ctx.closureBoxReturnTypes.put(ctx.currentFnLabel,ctx.lastClosureBoxType);
						// C-56：return 到浮点返回类型做**数值转换**（int → float32/float64）——
						// 以前整数位模式直接进 r0（`fn f(): double{return 5;}` 打出 0.000000，
						// `return 5 / 2` 的整数除法已被 S2 的 C-55 检查拦下，这里兜的是合法拓宽）
						if(ctx.currentReturnTypeName!=null&&ctx.currentReturnStructType==null&&NiuUuIRUtil.isFloatType(ctx,normalizeTypeName(ctx.currentReturnTypeName))){
							String vType=NiuUuIRUtil.inferArgType(ctx,ret.expr);
							if(vType!=null&&NiuUuIRUtil.isIntType(ctx,normalizeTypeName(vType))){
								val=NiuUuIRUtil.convertValue(ctx,val,vType,ctx.currentReturnTypeName,codeBlock);
							}
						}
						NiuUuIRUtil.inferArgType(ctx,ret.expr);
						// C-158：return 的 retain（借用 → 返回槽复制；出生 → +1 转交）
						// 已由 NiuUuASTArcOwnership 在 AST 插入 __niuuu_retain 语句。
						// T& 借用返回（上面分支）的配对 retain 属于 T& 类型语义，保留。
						emitTryExit(ctx,codeBlock);
						// struct/栈数组局部的 return 路径清理保留（AST 只管引用计数）
						NiuUuIRARC.arcReleaseAllScopes(ctx,codeBlock);
						codeBlock.emit(new IRReturn(val));
					}
				}
				else{
					emitTryExit(ctx,codeBlock);
					NiuUuIRARC.arcReleaseAllScopes(ctx,codeBlock);
					codeBlock.emit(new IRReturn(null));
				}
			}
			case VAR_STMT -> NiuUuIRGen.emitVarStmt(ctx,(ValueDeclStatement)n,codeBlock);
			case EXPR_BINARY -> NiuUuIRGen.genExpr(ctx,n,codeBlock);
			case IF_STMT -> emitIf(ctx,(IfStatement)n,codeBlock);
			case WHILE_STMT -> emitWhile(ctx,(WhileStatement)n,codeBlock);
			case FOR_STMT -> emitFor(ctx,(ForStatement)n,codeBlock);
			case BREAK_STMT -> emitLoopJump(ctx,false,((BreakStatement)n).label,codeBlock);
			case CONTINUE_STMT -> emitLoopJump(ctx,true,((ContinueStatement)n).label,codeBlock);
			case BLOCK -> {
				CodeBlock cb=(CodeBlock)n;
				NiuUuIRARC.arcPushScope(ctx);
				// 块作用域的局部槽快照：出块时恢复。子块共享同一个 NiuUuIRCodeBlock
				//（都 emit 到当前函数块），块内 var 声明的槽若不清理，
				// 出块后仍留在 localSlots 里，会**遮蔽同名全局变量** —— 后续按名
				// 查槽（赋值/闭包捕获）全部错绑到已死的块内槽
				//（FunctionPointerTest：块内 `var a=4` 残留 → 顶层捕获 a 读到 4 而非 2）。
				Map<String,String> savedSlots=new LinkedHashMap<>(codeBlock.localSlots);
				Map<String,String> savedTypes=new LinkedHashMap<>(codeBlock.localTypes);
				// 跨文件合成的块自带源文件名（顶层语句降级把每个文件的语句包一层块）；
				// 进块切 currentSource，出块恢复 —— 私有类型可见性 / 内建
				// __niuuu_current_source_name() / g_v_<文件>_ 的解析都跟着块走。
				String savedSource=ctx.symbolTable.currentSource;
				if(cb.sourceName!=null) ctx.symbolTable.currentSource=cb.sourceName;
				try{
					for(ASTNode nd: cb.nodes) emitToCodeBlock(ctx,nd,codeBlock);
				}finally{
					ctx.symbolTable.currentSource=savedSource;
				}
				NiuUuIRARC.arcPopScope(ctx,codeBlock);
				codeBlock.localSlots.clear();
				codeBlock.localSlots.putAll(savedSlots);
				codeBlock.localTypes.clear();
				codeBlock.localTypes.putAll(savedTypes);
			}
			case DELETE_STMT -> throw new IllegalStateException("C-153: DELETE_STMT 逸出 AST Lowering，IR 不再认识 delete 语句");
			case TRY_STMT -> {
				// try/catch：简化，只生?try 块内?
				TryStatement ts=(TryStatement)n;
				String hdl="L_exc_hdl_"+NiuUuIRUtil.freshLabel(ctx);
				String cleanup="L_exc_cln_"+NiuUuIRUtil.freshLabel(ctx);
				String after="L_exc_after_"+NiuUuIRUtil.freshLabel(ctx);
				String prop="L_exc_prop_"+NiuUuIRUtil.freshLabel(ctx);
				// try 入口：压 TLS 异常链（恢复点 + handler 分发入口）
				codeBlock.emit(new IRExcPush(cleanup));
				int cleanupBodyStart=codeBlock.irInstructions.size();
				int mark=ctx.tryContext.size();
				int cleanupMark=ctx.functionCleanupLocals.size();
				ctx.tryContext.add(new TryCtx(ts.finallyBlock,false));
				if(ts.tryBlock!=null) emitToCodeBlock(ctx,ts.tryBlock,codeBlock);
				while(ctx.tryContext.size()>mark) ctx.tryContext.remove(ctx.tryContext.size()-1);
				java.util.List<String[]> tryCleanupLocals=new java.util.ArrayList<>(
						ctx.functionCleanupLocals.subList(cleanupMark,ctx.functionCleanupLocals.size()));
				// Zero ref slots before the body so an exception occurring before a
				// declaration cannot make cleanup release 0xcc poison.
				java.util.List<yzrilyzr.niuuu.ir.inst.IRInstruction> cleanupZeroInits=new java.util.ArrayList<>();
				java.util.HashSet<String> zseen=new java.util.HashSet<>();
				for(String[] e: tryCleanupLocals){
					if(e==null||e.length<4||!"ref".equals(e[2])) continue;
					if(zseen.add(e[3])) cleanupZeroInits.add(new IRAssign(e[3],IRBinaryOp.MOVE,"#0",null,IRType.I64));
				}
				if(!cleanupZeroInits.isEmpty()) codeBlock.irInstructions.addAll(cleanupBodyStart,cleanupZeroInits);
				// try 正常完成：弹链 + finally + 跳出
				codeBlock.emit(new IRExcPop());
				emitFinally(ctx,ts.finallyBlock,codeBlock);
				codeBlock.emit(new IRJump(after));
				// catch 分发入口（trap 恢复现场后从这里开始匹配）
				// Exception path: release try-scope locals before entering the
				// catch matcher. The chain head is kept in LANGUAGE_SCRATCH.
				codeBlock.emit(new IRLabel(cleanup));
				// 不要把 r0 用 PUSH 保护：cleanup 访问局部槽全是 sp 相对偏移，
				// 压栈会让每个槽整体错位 8 字节。改用帧内专用槽（IRMoveR0 不动 sp）。
				// 必须保护：下面的 release 会 call __rel$obj，r0 是返回值寄存器，
				// 释放完 r0 就变成上一个 release 的返回值 —— catch 匹配拿它当异常对象，
				// 读 [r0+16] 取 ClassMeta 直接 fault（带局部变量的 throw 静默 halt 的真因）。
				String excSaveSlot=NiuUuIRUtil.localSlotName(ctx,codeBlock,"_exc_val_"+NiuUuIRUtil.freshLabel(ctx));
				codeBlock.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excSaveSlot,false));
				java.util.HashSet<String> cleanupSeen=new java.util.HashSet<>();
				for(int i=tryCleanupLocals.size()-1;i>=0;i--){
					String[] e=tryCleanupLocals.get(i);
					if(e==null||e.length<4) continue;
					if(cleanupSeen.add(e[3])) NiuUuIRARC.arcDropLocalNull(ctx,e,codeBlock);
				}
				codeBlock.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excSaveSlot,true));
				codeBlock.emit(new IRJump(hdl));
				codeBlock.emit(new IRLabel(hdl));
				List<String> catchLabels=new ArrayList<>();
				List<IRExcHandler.CatchInfo> cinfos=new ArrayList<>();
				for(int i=0;i<ts.catchCauses.size();i++){
					CatchCause cc=ts.catchCauses.get(i);
					String catchLabel="L_exc_catch_"+NiuUuIRUtil.freshLabel(ctx)+"_"+i;
					catchLabels.add(catchLabel);
					Parameter p=cc.args!=null&&!cc.args.params.isEmpty()?cc.args.params.get(0):null;
					boolean catchAll=(p==null||p.isVarArg||p.name==null||p.type==null||p.type.name==null);
					if(catchAll){
						// catch(...) 没有绑定名字，但 r0 里的异常对象仍要有人释放：
						// 不绑定的话「throw new X() → catch(...){...}」每次漏整个对象
						// + message + 数据缓冲（实测 4 块/次）。造一个隐藏槽承接 r0，
						// 块尾统一释放（见下面的 emitRelease）。名字用 freshLabel 保证唯一。
						String hiddenName="_exc_caught_"+NiuUuIRUtil.freshLabel(ctx);
						String hiddenSlot=NiuUuIRUtil.localSlotName(ctx,codeBlock,hiddenName);
						codeBlock.localSlots.put(hiddenName,hiddenSlot);
						cinfos.add(new IRExcHandler.CatchInfo(null,-1,false,false,false,true,catchLabel,hiddenSlot,-1,null,-1,null));
					}
					else{
						String tn=normalizeTypeName(p.type.name.value);
						String matchType=tn;
						String box=RuntimeTypes.boxedTypeOf(tn);
						long typeId=-1;
						boolean isIface=false;
						boolean mObj=false;
						int unbox=-1;
						if(box!=null){
							// 基本类型 catch（catch(int e)）→ 匹配装箱类，拆箱绑定
							matchType=box;
							TypeSymbol bts=ctx.symbolTable.getType(matchType);
							if(bts!=null){
								FieldSymbol vf=bts.fields.get("value");
								if(vf!=null) unbox=vf.offset;
							}
						}
						if(NiuUuIRUtil.stdObject(ctx).equals(matchType)){
							mObj=true;
						}
						else{
							TypeSymbol ms=ctx.symbolTable.getType(matchType);
							if(ms!=null){
								typeId=NiuUuIRUtil.typeIdOf(ctx,matchType);
								isIface=ms.isInterface;
							}
						}
						// 硬件故障映射（编译期静态：AV/ArithmeticException 及接口祖先链）
						boolean mAV=NiuUuIRUtil.matchesHardware(ctx,tn,RuntimeTypes.ACCESS_VIOLATION_EXCEPTION)||NiuUuIRUtil.matchesHardware(ctx,matchType,
																												 RuntimeTypes.ACCESS_VIOLATION_EXCEPTION);
						boolean mDiv=NiuUuIRUtil.matchesHardware(ctx,tn,RuntimeTypes.ARITHMETIC_EXCEPTION)||NiuUuIRUtil.matchesHardware(ctx,matchType,
																											RuntimeTypes.ARITHMETIC_EXCEPTION);
						// A5：硬件故障对象化——catch 变量绑定真异常对象（new AccessViolationException/
						// ArithmeticException，字段可访问），而不是 HW_MARKER|code 打包值。
						// 异常类缺（std 未编译）→ hwTypeName=null 回退旧行为（绑打包值）。
						String hwType=null;
						int hwSize=-1;
						if(mAV||mDiv){
							hwType=mAV?RuntimeTypes.ACCESS_VIOLATION_EXCEPTION:RuntimeTypes.ARITHMETIC_EXCEPTION;
							TypeSymbol hts=ctx.symbolTable.getType(hwType);
							if(hts==null){
								hwType=null;
							}
							else{
								// 布局优先；回退 32（header16 + 首个字段 8）——24 太小：
								// message 字段在 +24，24 字节对象写 +24 越界 8 字节（破坏堆/后续行为）
								hwSize=(hts.typeLayout!=null&&hts.typeLayout.size>0)?hts.typeLayout.size:(hts.size>0?hts.size:32);
							}
						}
						String varOp="%l_"+p.name.value+"_exc_"+NiuUuIRUtil.freshLabel(ctx);
						// catch(e: int)：varOp 槽里是**拆箱值**，r0 的装箱对象没人引用 →
						// 另存一份原始 r0，块尾释放（否则 `throw 7` 每次都漏一个 Integer）。
						String rawOp=null;
						if(unbox>=0){
							String rn="_exc_box_"+NiuUuIRUtil.freshLabel(ctx);
							rawOp=NiuUuIRUtil.localSlotName(ctx,codeBlock,rn);
							codeBlock.localSlots.put(rn,rawOp);
						}
						cinfos.add(new IRExcHandler.CatchInfo(matchType,typeId,isIface,mAV,mDiv,mObj,catchLabel,varOp,unbox,hwType,hwSize,rawOp));
					}
				}
				codeBlock.emit(new IRExcHandler(cinfos,prop));
				// catch 块（分发匹配成功后跳转到这里；顺序与 catch 子句一致）
				for(int i=0;i<ts.catchCauses.size();i++){
					CatchCause cc=ts.catchCauses.get(i);
					codeBlock.emit(new IRLabel(catchLabels.get(i)));
					Parameter p=cc.args!=null&&!cc.args.params.isEmpty()?cc.args.params.get(0):null;
					if(p!=null&&!p.isVarArg&&p.name!=null&&p.type!=null&&p.type.name!=null){
						// 注册 catch 变量（块作用域；块结束恢复外层同名映射）。
						// 必须用分发信息里同一个 varOperand（ObjectGenerator 绑定用）
						String varOp=cinfos.get(i).varOperand;
						String oldSlot=codeBlock.localSlots.get(p.name.value);
						String oldType=codeBlock.localTypes.get(p.name.value);
						codeBlock.localSlots.put(p.name.value,varOp);
						codeBlock.localTypes.put(p.name.value,normalizeTypeName(p.type.name.value));
						int mark2=ctx.tryContext.size();
						ctx.tryContext.add(new TryCtx(ts.finallyBlock,true));
						emitToCodeBlock(ctx,cc.block,codeBlock);
						while(ctx.tryContext.size()>mark2) ctx.tryContext.remove(ctx.tryContext.size()-1);
						if(oldSlot!=null) codeBlock.localSlots.put(p.name.value,oldSlot);
						else codeBlock.localSlots.remove(p.name.value);
						if(oldType!=null) codeBlock.localTypes.put(p.name.value,oldType);
						else codeBlock.localTypes.remove(p.name.value);
					}
					else{
						int mark2=ctx.tryContext.size();
						ctx.tryContext.add(new TryCtx(ts.finallyBlock,true));
						emitToCodeBlock(ctx,cc.block,codeBlock);
						while(ctx.tryContext.size()>mark2) ctx.tryContext.remove(ctx.tryContext.size()-1);
					}
					// C-149：catch 变量是**该对象的一份引用**（异常链把异常对象交给 handler，
					// 计数由 throw 侧 retain 或 new 表达式的 +1 提供）。catch 块结束必须释放，
					// 否则「throw new X() → catch(e){...}」每次都漏 X + 它的 message String +
					// String 的数据缓冲（实测每次 4 个块，`C:/Temp/lpE3` 3 次 = 12 块）。
					// 拆箱的 catch(int e) 绑的是基本类型值，不是引用，跳过。
					IRExcHandler.CatchInfo ciRel=cinfos.get(i);
					if(ciRel.rawOperand!=null){
						// catch(e: int)：释放的是 r0 那个装箱对象（varOperand 里是拆箱值）
						emitRelease(ctx,ciRel.rawOperand,NiuUuIRUtil.stdObject(ctx),codeBlock);
					}
					if(ciRel.varOperand!=null&&ciRel.unboxOffset<0&&ciRel.typeName==null){
						// catch(...)：可能接住硬件故障（r0 = HW_MARKER|code，不是对象地址），
						// 直接 release 会拿 0x8000... 当对象头 → fault trap。按最高位判：
						// 对象指针恒 < 2^63，只有 marker 会让 value < 0。
						String hw=NiuUuIRUtil.newTemp(ctx);
						codeBlock.emit(new IRAssign(hw,IRBinaryOp.CLT,ciRel.varOperand,"#0",IRType.I64));
						// 注意 IRConditionalJump 必须**两个标签都填**：labelFalse 为 null 时
						// CodeGen 只发 `JUMP labelTrue`（无条件跳），条件被丢掉 ——
						// 释放就永远不执行（踩过：catch(...) 的对象照样漏）。
						String rel="L_exc_caught_rel_"+NiuUuIRUtil.freshLabel(ctx);
						String end="L_exc_caught_end_"+NiuUuIRUtil.freshLabel(ctx);
						codeBlock.emit(new IRConditionalJump(hw,end,rel));   // 硬件 marker → end
						codeBlock.emit(new IRLabel(rel));
						emitRelease(ctx,ciRel.varOperand,NiuUuIRUtil.stdObject(ctx),codeBlock);
						codeBlock.emit(new IRLabel(end));
					}
					// catch 路径 finally
					emitFinally(ctx,ts.finallyBlock,codeBlock);
					codeBlock.emit(new IRJump(after));
				}
				// 传播路径：finally → 释放本函数局部 → 恢复 r0 重抛。
				// r0 不能用 PUSH 保护（sp 一变，finally/释放里的 sp 相对槽全错位），
				// 统一落到帧内专用槽，重抛前再取回。
				codeBlock.emit(new IRLabel(prop));
				String excPropSlot=NiuUuIRUtil.localSlotName(ctx,codeBlock,"_exc_prop_"+NiuUuIRUtil.freshLabel(ctx));
				codeBlock.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excPropSlot,false));
				emitFinally(ctx,ts.finallyBlock,codeBlock);
				// item A2.12/#5：重抛前释放当前函数作用域局部引用（异常值已存槽保护，无需 retain）
				NiuUuIRARC.arcReleaseAllScopes(ctx,codeBlock);
				codeBlock.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excPropSlot,true));
				codeBlock.emit(new IRRethrow(false));
				codeBlock.emit(new IRLabel(after));
			}
			case THROW_STMT -> {
				// throw expr：求值异常对象后跳到模块 trap（trap 未设置=结束执行）
				ThrowStatement ts=(ThrowStatement)n;
				String v=ts.expr!=null?NiuUuIRGen.genExpr(ctx,ts.expr,codeBlock):"#0";
				String vt=ts.expr!=null?NiuUuIRUtil.inferArgType(ctx,ts.expr):null;
				if(vt==null&&ts.expr!=null&&ts.expr.getType()==ASTType.LITERAL_NUMBER){
					vt="int32";   // 数字字面量：默认 int32
				}
				// item A2.12/#5：异常传播路径 ARC 释放（malabehavior 隐式 finally release）。
				// C-158：throw 的借用 retain 已由 NiuUuASTArcOwnership 在 AST 插入
				// __niuuu_retain 语句；引用作用域的释放同样由 AST 插入（先保新后杀旧）。
				if(vt!=null&&RuntimeTypes.boxedTypeOf(vt)!=null){
					// 基本类型 throw → 自动装箱（malabehavior 可抛基本类型）
					String boxed=NiuUuIRUtil.boxValue(ctx,v,normalizeTypeName(vt),RuntimeTypes.boxedTypeOf(vt),codeBlock);
					if(boxed!=null&&!boxed.equals(v)){
						v=boxed;
					}
				}
				// 异常值先落帧内槽再释放作用域：arcReleaseAllScopesNull 会 call __rel$obj，
				// 既可能覆盖 r0，也会把短命临时变量所在的 caller-saved 寄存器冲掉
				//（原先只有被溢出到栈的临时才侥幸正确）。落到 %l_ 槽后 IRThrow 读的是内存。
				if(v!=null&&!"#0".equals(v)){
					String throwSlot=NiuUuIRUtil.localSlotName(ctx,codeBlock,"_exc_throw_"+NiuUuIRUtil.freshLabel(ctx));
					codeBlock.emit(new IRAssign(throwSlot,IRBinaryOp.MOVE,v,null,IRType.I64));
					v=throwSlot;
				}
				// struct/栈数组局部的 throw 路径清理保留（AST 只管引用计数）
				NiuUuIRARC.arcReleaseAllScopesNull(ctx,codeBlock);
				codeBlock.emit(new IRThrow(v));
			}
			default -> NiuUuIRGen.genExpr(ctx,n,codeBlock);
		}
		// C-158：语句级未消费自有引用的释放已由 NiuUuASTArcOwnership 在 AST 插入
		// __niuuu_release 语句（语句尾临时持有者销毁），IR 不再做 owned 判定。
	}

	public static void emitStructLocalDecl(NiuUuIRContext ctx,ValueDeclarator vd,TypeSymbol dts,String declType,NiuUuIRCodeBlock block){
		int size=NiuUuIRUtil.structSizeOf(ctx,declType);
		String ptr=NiuUuIRUtil.localSlotName(ctx,block,vd.name.value);
		// 帧内预留 + 清零（未在构造函数里初始化的字段保持 0，与全局默认初始化一致）
		block.emit(new IRAlloc(ptr,"#"+size,IRType.PTR));
		for(int off=0;off<size;off+=8){
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,ptr+"+"+off,"#0",IRType.I64));
		}
		// item 28：结构体字段声明处的默认值（同样早于任何构造体）
		emitFieldDefaults(ctx,declType,ptr,block);
		ASTNode init=vd.initializer;
		if(init!=null){
			if(init.getType()==ASTType.FUNC_CALL&&((FunctionCall)init).callee!=null&&((FunctionCall)init).callee.getType()==ASTType.IDENTIFIER&&ctx.symbolTable.getType(
					((Identifier)((FunctionCall)init).callee).value)!=null){
				// T(...) 构造：直接构造到本变量的帧内存储（省一次拷贝）
				FunctionCall fc=(FunctionCall)init;
				// 先推断实参类型解析构造器，补默认实参（C-33），再生成实参值
				List<String> argTypes=new ArrayList<>();
				if(fc.args!=null){
					for(ASTNode a: fc.args.args) argTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				}
				FunctionSymbol ctor=NiuUuIRResolve.resolveStructCtor(ctx,dts,argTypes,argTypes.size());
				if(ctor!=null) NiuUuIRUtil.fillDefaultArgs(ctx,ctor,fc.args,NiuUuIRUtil.where(ctx));
				int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,argTypes);
				boolean packed=packVa>=0;
				boolean packedAdded=false;
				List<String> packOwnedVals=new ArrayList<>();
				List<String> packOwnedTypes=new ArrayList<>();
				List<String> args=new ArrayList<>();
				args.add(ptr);
				if(fc.args!=null){
					int ai=0;
					for(ASTNode a: fc.args.args){
						if(packed&&ai>=packVa){
							args.add(NiuUuIRGen.genVarArgArray(ctx,ctor,fc.args,packVa,packOwnedVals,packOwnedTypes));
							packedAdded=true;
							break;
						}
						ai++;
						args.add(NiuUuIRGen.genExpr(ctx,a,block));
					}
				}
				if(packed&&!packedAdded){
					args.add(NiuUuIRGen.genVarArgArray(ctx,ctor,fc.args,packVa,packOwnedVals,packOwnedTypes));
				}
				if(ctor!=null){
					block.emit(new IRCall(dts.name,ctor.name,args,null,IRType.VOID));
					NiuUuIRARC.arcReleaseTemps(ctx,packOwnedVals,packOwnedTypes,block);
				}
			}
			else{
				// 其它值语义初始化（标识符拷贝 / 运算符重载 / 返回 struct 的函数调用）：
				// 先求出 struct 值的地址，再整块拷进本变量
				String src=NiuUuIRGen.genExpr(ctx,init,block);
				emitStructCopy(ctx,ptr,src,declType,block);
			}
		}
		block.localSlots.put(vd.name.value,ptr);
		block.localTypes.put(vd.name.value,declType);
		// 统一生命周期回调：AST 已登记该 struct 局部并插入 __niuuu_destroy_struct，
		// IR 不再重复登记（否则块尾双重析构）。AST 未识别的边界情况仍走 IR 兜底。
		if(!vd.astManagedDestroy) NiuUuIRARC.arcRegisterStructLocal(ctx,vd.name.value,declType,ptr);
	}

	public static void emitStructDestroy(NiuUuIRContext ctx,String ptr,String typeName,NiuUuIRCodeBlock block){
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null||!ts.isStruct) return;
		// 基址折叠成纯寄存器（同 emitStructCopy 的理由）
		ptr=NiuUuIRUtil.flatAddr(ctx,ptr,block);
		// 1) 显式析构
		for(FunctionSymbol m: ts.methods.values()){
			if("<destroy>".equals(m.originalName)){
				List<String> dargs=new ArrayList<>();
				dargs.add(ptr);
				block.emit(new IRCall(ts.name,m.name,dargs,null,IRType.VOID));
				break;
			}
		}
		// 2) 引用型字段 release（malabehavior：struct 内有引用类型字段则先 release）
		//    用 structRefFields 取**绝对偏移**并**递归**嵌套 struct —— 以前只遍历本类型的直接字段，
		//    嵌套 struct 里的引用字段既不 retain 也不 release（泄漏），与 class 路径（emitRelease 递归）不对称。
		if(!ctx.arcReleaseStack.contains(ts.name)){
			ctx.arcReleaseStack.add(ts.name);
			for(RefFieldSlot f: NiuUuIRUtil.structRefFields(ctx,ts.name)){
				String fv=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,ptr+"+"+f.offset,fv,IRType.I64));
				emitRelease(ctx,fv,f.typeName,block);
			}
			ctx.arcReleaseStack.remove(ts.name);
		}
	}

	public static void emitIf(NiuUuIRContext ctx,IfStatement stmt,NiuUuIRCodeBlock block){
		String cond=NiuUuIRGen.genExpr(ctx,stmt.condition,block);
		// 编译期常量条件（模板单态化后的 __niuuu_* 内建）：直接裁剪死分支，
		// 未命中分支不生成任何代码（AOT 单态化语义）
		if("#1".equals(cond)){
			if(stmt.thenPart!=null) emitToCodeBlock(ctx,stmt.thenPart,block);
			return;
		}
		if("#0".equals(cond)){
			if(stmt.elsePart!=null) emitToCodeBlock(ctx,stmt.elsePart,block);
			return;
		}
		String labelThen="L_if_"+NiuUuIRUtil.freshLabel(ctx);
		String labelElse="L_else_"+NiuUuIRUtil.freshLabel(ctx);
		String labelEnd="L_end_"+NiuUuIRUtil.freshLabel(ctx);
		// ★ ARC 重构：条件只求值一次（genExpr 是纯函数），直接按 0/1 跳转，
		// 不再二次求值（二次求值会重复生成调用/ARC 代码）
		block.emit(new IRConditionalJump(cond,labelThen,labelElse));
		block.emit(new IRLabel(labelThen));
		if(stmt.thenPart!=null) emitToCodeBlock(ctx,stmt.thenPart,block);
		block.emit(new IRJump(labelEnd));
		block.emit(new IRLabel(labelElse));
		if(stmt.elsePart!=null) emitToCodeBlock(ctx,stmt.elsePart,block);
		block.emit(new IRLabel(labelEnd));
	}

	public static void emitLoopJump(NiuUuIRContext ctx,boolean isContinue,Identifier label,NiuUuIRCodeBlock block){
		String keyword=isContinue?"continue":"break";
		if(label!=null){
			throw new RuntimeException("IR 生成器暂不支持带标签的 "+keyword+": "+label.value);
		}
		LoopContext target=null;
		for(LoopContext loop: ctx.loops){
			if(loop.block()==block){
				target=loop;
				break;
			}
		}
		if(target==null) throw new RuntimeException(keyword+" 只能用于循环内");
		// 仅清理本次跳转离开的作用域；保留编译期作用域栈供其它控制流路径使用。
		int remaining=ctx.scopes.size()-target.scopeDepth();
		for(List<String[]> layer: ctx.scopes){
			if(remaining--<=0) break;
			for(int i=layer.size()-1;i>=0;i--) NiuUuIRARC.arcDropLocal(ctx,layer.get(i),block);
		}
		block.emit(new IRJump(isContinue?target.continueTarget():target.breakTarget()));
	}

	public static void emitLoopBody(NiuUuIRContext ctx,ASTNode body,String breakTarget,String continueTarget,NiuUuIRCodeBlock block){
		ctx.loops.push(new LoopContext(block,breakTarget,continueTarget,ctx.scopes.size()));
		NiuUuIRARC.arcPushScope(ctx);
		try{
			if(body!=null) emitToCodeBlock(ctx,body,block);
			NiuUuIRARC.arcPopScope(ctx,block);
		}finally{
			ctx.loops.pop();
		}
	}

	public static void emitWhile(NiuUuIRContext ctx,WhileStatement stmt,NiuUuIRCodeBlock block){
		String labelCond="L_while_"+NiuUuIRUtil.freshLabel(ctx);
		String labelBody="L_body_"+NiuUuIRUtil.freshLabel(ctx);
		String labelEnd="L_end_"+NiuUuIRUtil.freshLabel(ctx);
		block.emit(new IRLabel(labelCond));
		String cond=NiuUuIRGen.genExpr(ctx,stmt.condition,block);
		block.emit(new IRConditionalJump(cond,labelBody,labelEnd));
		block.emit(new IRLabel(labelBody));
		emitLoopBody(ctx,stmt.body,labelEnd,labelCond,block);
		block.emit(new IRJump(labelCond));
		block.emit(new IRLabel(labelEnd));
	}

	public static void emitFor(NiuUuIRContext ctx,ForStatement stmt,NiuUuIRCodeBlock block){
		String labelCond="L_for_"+NiuUuIRUtil.freshLabel(ctx);
		String labelBody="L_body_"+NiuUuIRUtil.freshLabel(ctx);
		String labelIncrement="L_increment_"+NiuUuIRUtil.freshLabel(ctx);
		String labelEnd="L_end_"+NiuUuIRUtil.freshLabel(ctx);
		NiuUuIRARC.arcPushScope(ctx);
		// 初始化可以是声明（var i = 0）或赋值表达式（i = 0?
		if(stmt.initializer!=null){
			if(stmt.initializer.getType()==ASTType.VAR_STMT){
				NiuUuIRGen.emitVarStmt(ctx,(ValueDeclStatement)stmt.initializer,block);
			}
			else{
				NiuUuIRGen.genExpr(ctx,stmt.initializer,block);
			}
		}
		block.emit(new IRLabel(labelCond));
		if(stmt.condition!=null){
			// ★ ARC 重构：条件每轮只求值一次（genExpr 纯函数）
			String cond=NiuUuIRGen.genExpr(ctx,stmt.condition,block);
			block.emit(new IRConditionalJump(cond,labelBody,labelEnd));
		}
		else{
			block.emit(new IRJump(labelBody));
		}
		block.emit(new IRLabel(labelBody));
		emitLoopBody(ctx,stmt.body,labelEnd,labelIncrement,block);
		block.emit(new IRLabel(labelIncrement));
		if(stmt.increment!=null) emitToCodeBlock(ctx,stmt.increment,block);
		block.emit(new IRJump(labelCond));
		block.emit(new IRLabel(labelEnd));
		NiuUuIRARC.arcPopScope(ctx,block);
	}

	public static void emitC153ConstructorCall(NiuUuIRContext ctx,String typeName,String thisPtr,ArgumentList args,NiuUuIRCodeBlock block){
		NewExpr dummy=new NewExpr();
		dummy.args=args;
		emitNewConstructorCall(ctx,dummy,typeName,thisPtr,block);
	}

	public static void emitNewConstructorCall(NiuUuIRContext ctx,NewExpr n,String typeName,String thisPtr,NiuUuIRCodeBlock block){
		if(typeName==null) return;
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null) return;
		List<String> argTypes=new ArrayList<>();
		if(n.args!=null) for(ASTNode a: n.args.args) argTypes.add(NiuUuIRResolve.resolverArgType(ctx,a,block));
		FunctionSymbol ctor=NiuUuIRResolve.resolveStructCtor(ctx,ts,argTypes,argTypes.size(),NiuUuIRUtil.stringLiteralFlags(ctx,n.args));
		if(ctor==null) return;
		if(n.args==null&&!ctor.params.isEmpty()) n.args=new ArgumentList();
		NiuUuIRUtil.fillDefaultArgs(ctx,ctor,n.args,NiuUuIRUtil.where(ctx));
		List<String> args=new ArrayList<>();
		int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,argTypes);
		boolean packed=packVa>=0;
		boolean packedAdded=false;
		List<String> packOwnedVals=new ArrayList<>();
		List<String> packOwnedTypes=new ArrayList<>();
		List<String> ownedArgVals=new ArrayList<>();
		List<String> ownedArgTypes=new ArrayList<>();
		if(n.args!=null){
			int ai=0;
			for(ASTNode a: n.args.args){
				if(packed&&ai>=packVa){
					args.add(NiuUuIRGen.genVarArgArray(ctx,ctor,n.args,packVa,packOwnedVals,packOwnedTypes));
					packedAdded=true;
					break;
				}
				ai++;
				String av=a.getType()==ASTType.LITERAL_ARRAY?NiuUuIRGen.genArrayLiteralRaw(ctx):NiuUuIRGen.genExpr(ctx,a,block);
				args.add(av);
				if(a.getType()!=ASTType.LITERAL_ARRAY&&NiuUuIRUtil.isOwnedExpr(ctx,a)){
					ownedArgVals.add(av);
					ownedArgTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				}
			}
		}
		if(packed&&!packedAdded){
			args.add(NiuUuIRGen.genVarArgArray(ctx,ctor,n.args,packVa,packOwnedVals,packOwnedTypes));
		}
		NiuUuIRUtil.materializeStringLiteralArgs(ctx,n.args,ctor,args,0,block);
		List<String> callArgs=new ArrayList<>();
		callArgs.add(thisPtr);
		callArgs.addAll(args);
		boolean isTemplateInstance=ts.name!=null&&ts.name.contains("<");
		boolean crossCtor=!isTemplateInstance&&ctor.ownerModule!=null&&!ctor.ownerModule.equals(ctx.symbolTable.getModuleName());
		if(crossCtor){
			String importSymbol=ctor.ownerModule+"."+ts.name+"."+(ctor.originalName!=null?ctor.originalName:ctor.name)+NiuUuIRUtil.methodSig(ctx,ctor);
			block.emit(new IRCall(typeName,importSymbol,callArgs,null,IRType.VOID,ctor.ownerModule));
		}
		else{
			if(isTemplateInstance&&ctor.declaration!=null&&!ctx.emittedTemplateInstances.contains(ctor.name)){
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,ctor);
			}
			block.emit(new IRCall(typeName,ctor.name,callArgs,null,IRType.VOID));
		}
		NiuUuIRARC.arcReleaseTemps(ctx,packOwnedVals,packOwnedTypes,block);
		NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
	}

	public static void emitFieldDefaults(NiuUuIRContext ctx,String typeName,String obj,NiuUuIRCodeBlock block){
		if(typeName==null||obj==null) return;
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null||ts.fields.isEmpty()) return;
		for(FieldSymbol f: ts.fields.values()){
			if(f==null||f.isStatic||f.offset<0) continue;
			if(!(f.declaration instanceof ValueDeclarator v)) continue;
			if(v.initializer==null) continue;
			String value=NiuUuIRGen.genExpr(ctx,v.initializer,block);
			if(value==null) continue;
			// ★ ARC 重构：字段默认值的所有权由静态分析判定（isOwnedExpr），
			// 不再依赖 genExpr 留下的 lastOwned 状态（装箱构造的 +1 由装箱判定覆盖）
			boolean owned=NiuUuIRUtil.isOwnedExpr(ctx,v.initializer);
			// 与变量初始化同规则：拓宽 / 装箱 / 拆箱
			String it=NiuUuIRUtil.inferTypeInBlock(ctx,v.initializer,block);
			if(it!=null&&f.typeName!=null&&!f.typeName.equals(it)){
				value=NiuUuIRUtil.adaptArg(ctx,value,it,f.typeName,block,owned,null,null,"字段默认值 "+typeName+"."+f.name,true);
				// 装箱（原始类型 → 引用类型）产生新对象：所有权转移
				if(!owned&&CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,f.typeName)) owned=true;
			}
			NiuUuIRGen.arcFieldAssign(ctx,block,NiuUuIRUtil.addrPlus(ctx,obj,f.offset,block),f.typeName,value,owned,f.isConst);
		}
	}

	public static void emitForeignOwnerTemplateMethods(NiuUuIRContext ctx){
		String mod=ctx.symbolTable.getModuleName();
		for(TypeSymbol t: new java.util.ArrayList<>(ctx.symbolTable.getAllTypes())){
			if(t==null||t.name==null) continue;
			if(t.fromModule==null||t.fromModule.equals(mod)) continue;
			if(t.name.contains("<")) continue;
			for(Map.Entry<String,FunctionSymbol> e: new java.util.ArrayList<>(t.methods.entrySet())){
				emitForeignOwnerTemplateMethod(ctx,e,t.name);
			}
			for(Map.Entry<String,FunctionSymbol> e: new java.util.ArrayList<>(t.staticMethods.entrySet())){
				emitForeignOwnerTemplateMethod(ctx,e,t.name);
			}
		}
	}

	public static void emitForeignOwnerTemplateMethod(NiuUuIRContext ctx,Map.Entry<String,FunctionSymbol> e,String ownerName){
		FunctionSymbol m=e.getValue();
		if(m==null||!m.isTemplateInstance||!m.astSpecialized) return;
		// 只发**本模块**造的实例：外部类型的方法表里也可能有定义模块（std）自己
		// 实例化好、随符号深拷贝过来的实例 —— 那些代码归 std 的 vmm，在这里再发
		// 一份会和 std 的同名函数抢定义（实测产出 +4KB、Java VM 跑飞）。
		if(m.ownerModule==null||!m.ownerModule.equals(ctx.symbolTable.getModuleName())) return;
		if(ctx.emittedTemplateInstances.contains(m.name)) return;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=ownerName;
		emitInstanceMethod(ctx,e,ownerName);
		ctx.currentOwnerType=savedOwner;
		ctx.emittedTemplateInstances.add(m.name);
	}

	public static void emitExternalTemplateInstanceMethods(NiuUuIRContext ctx){
		String mod=ctx.symbolTable.getModuleName();
		for(TypeSymbol t: ctx.symbolTable.getAllTypes()){
			if(t.fromModule==null||t.fromModule.equals(mod)) continue;
			if(t.name==null||!t.name.contains("<")) continue;
			for(String ifaceName: NiuUuIRUtil.interfaceSlots(ctx).implementedInterfaces(t)){
				TypeSymbol it=ctx.symbolTable.getType(ifaceName);
				if(it==null) continue;
				for(FunctionSymbol im: it.methods.values()){
					if(im.originalName==null) continue;
					FunctionSymbol impl=null;
					for(FunctionSymbol cand: t.methods.values()){
						if(cand.originalName!=null&&cand.originalName.equals(im.originalName)&&cand.params.size()==im.params.size()){
							impl=cand;
							break;
						}
					}
					if(impl==null||impl.declaration==null) continue;
					if(ctx.emittedTemplateInstances.contains(impl.name)) continue;
					NiuUuIRUtil.ensureTemplateInstanceCode(ctx,impl);
				}
			}
		}
		// 外部**接口实例**的默认方法（`Iterable<int32>.forEach`）：
		// 接口实例的方法体只在接口声明所在模块生成（emitInterfaceInstance），
		// 而依赖方模块里这个实例是"用到了才物化"的 → 本模块没有它的代码。
		// VTable 填槽时链接器按 instanceDefaultImpl 选中它 → 必须有代码（COMDAT）。
		for(TypeSymbol it: ctx.symbolTable.getAllTypes()){
			if(it.fromModule==null||it.fromModule.equals(mod)) continue;
			if(!it.isInterface||it.name==null||!it.name.contains("<")) continue;
			// 不仅本地类型：使用方引用的**外部模板实例**（std.ArrayList<int>）也实现
			// 了 Iterable<int>，它的默认 forEach 代码同样要在使用方生成。
			// interfaceSlots 会 stripGenerics，所以按 base 名检查实现关系。
			String baseName=yzrilyzr.mala.CodeUtil.stripGenerics(it.name);
			if(!NiuUuIRUtil.implementedByAnyType(ctx,baseName)&&!NiuUuIRUtil.implementedByLocalType(ctx,baseName)) continue;
			for(FunctionSymbol m: it.methods.values()){
				if(m.declaration==null||m.isStatic) continue;
				// 方法级模板（`virtual fn reduce<U>(...)`）**不占自己的 VTable 槽**：
				// 槽签名只有「方法名/实参个数」，与非模板重载 `reduce(E,E)` 撞在一起去重；
				// 而且模板调用永远是静态绑定（调用点带着具体 U），虚分派永远不会落到它。
				// 在这里生成等于用 subst={E=int32} 硬造一份 U 未替换的体（体内 U 没有任何
				// 实参，只能按 8 字节原样搬）—— 死代码，且一旦链接器的
				// instanceDefaultImpl 按声明顺序取到它就会真的被填进槽里。
				// 声明顺序取的是非模板那份（ICollection 里 reduce<E> 在前），行为不变。
				if(NiuUuIRUtil.isMethodLevelTemplate(ctx,m)) continue;
				if(ctx.emittedTemplateInstances.contains(m.name)) continue;
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,m);
			}
		}
		// 外部接口（依赖模块的 Object/Comparable 等）的默认方法：
		// 本模块有类型实现该接口时，默认实现由使用方生成（COMDAT）—— VTable 填槽需要
		for(TypeSymbol it: ctx.symbolTable.getAllTypes()){
			if(it.fromModule==null||it.fromModule.equals(mod)) continue;
			if(!it.isInterface) continue;
			// 裸模板接口（`interface Iterable<E>`，名字里没有实例实参）不能在这里生成默认实现：
			// 它的方法体是**形式泛型**语义（`forEach` 里的 `Iterator<E>`），宏式替换还没发生，
			// 直接 genExpr 会报「无法解析方法调用 hasNext，接收者静态类型=Iterator<E>」。
			// 真正的实现由具体实例类型（Iterable<int32>，名字含 `<`，走上一段循环）生成。
			// 但**没有实例**的裸模板不能跳：`Object<T>` 是每个类隐式实现的根接口，
			// 方法体不依赖 T（`return null` / `this == o`），跳过会让所有类的 VTable
			// 缺 getClass/toString/hashCode/equals 的实现代码（链接器硬错误）。
			if(!it.templateParams.isEmpty()&&NiuUuIRUtil.hasConcreteInstanceOf(ctx,it.name)) continue;
			for(FunctionSymbol im: it.methods.values()){
				if(im.declaration==null||im.isStatic) continue;
				if(NiuUuIRUtil.isMethodLevelTemplate(ctx,im)) continue;
				if(ctx.emittedTemplateInstances.contains(im.name)) continue;
				// 使用方也可能只有**外部模板实例**（std.HashSet<String>）实现该接口；
				// 不能只看本地类型，否则外部实例的 Object.equals/hashCode 等默认方法
				// 不生成，VTable 槽仍然是 0。
				// 只有本模块的实现类型才需要在这里补默认实现（依赖模块的类型由依赖自己
				// 生成，避免在消费方模块里解析跨模块的 native / 模板 struct 构造符号）。
				boolean used=NiuUuIRUtil.implementedByLocalType(ctx,yzrilyzr.mala.CodeUtil.stripGenerics(it.name));
				if(used) NiuUuIRUtil.ensureTemplateInstanceCode(ctx,im);
			}
		}
	}

	public static void emitFnRefThunk(NiuUuIRContext ctx,String thunkName,String target,int argc){
		NiuUuIRCodeBlock cb=new NiuUuIRCodeBlock();
		cb.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		ctx.currentOwnerType=null;
		NiuUuIRUtil.beginFunction(ctx,null);
		List<String> args=new ArrayList<>();
		for(int i=0;i<argc;i++) args.add("%p"+(i+1));
		String tmp=NiuUuIRUtil.newTemp(ctx);
		FunctionSymbol tgt=ctx.symbolTable.getFunction(target);
		String mod=tgt!=null&&tgt.ownerModule!=null&&!tgt.ownerModule.equals(ctx.symbolTable.getModuleName())?tgt.ownerModule:null;
		cb.emit(new IRCall(target,target,args,tmp,IRType.I64,mod));
		cb.emit(new IRReturn(tmp));
		ctx.irObject.codes.put(thunkName,cb);
		ctx.currentOwnerType=savedOwner;
	}

}
