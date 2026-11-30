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
public final class NiuUuIRGen{
	public static String genStructCompare(NiuUuIRContext ctx,String la,String ra,String typeName,String op,NiuUuIRCodeBlock block){
		int size=NiuUuIRUtil.structSizeOf(ctx,typeName);
		String diff="#0";
		for(int off=0;off<size;){
			int w=size-off;
			if(w>8) w=8;
			else if(w>4) w=4;
			else if(w>2) w=2;
			else if(w>1) w=1;
			IRType t=NiuUuIRUtil.irTypeForWidth(ctx,w);
			String x=NiuUuIRUtil.newTemp(ctx);
			String y=NiuUuIRUtil.newTemp(ctx);
			String d=NiuUuIRUtil.newTemp(ctx);
			String nz=NiuUuIRUtil.newTemp(ctx);
			String nx=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,la+"+"+off,x,t));
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,ra+"+"+off,y,t));
			block.emit(new IRAssign(d,IRBinaryOp.XOR,x,y,IRType.I64));
			block.emit(new IRAssign(nz,IRBinaryOp.CNE,d,"#0",IRType.I64));
			block.emit(new IRAssign(nx,IRBinaryOp.OR,diff,nz,IRType.I64));
			diff=nx;
			off+=w;
		}
		String res=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(res,"==".equals(op)?IRBinaryOp.CEQ:IRBinaryOp.CNE,diff,"#0",IRType.I64));
		return res;
	}

	public static void emitGlobalGetter(NiuUuIRContext ctx,VariableSymbol gv){
		String label=NiuUuIRUtil.globalAccessorLabel(ctx,gv,false);
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRUtil.registerSyntheticGlobalAccessor(ctx,gv,label,false);
		NiuUuIRCodeBlock blk=new NiuUuIRCodeBlock();
		blk.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		String savedRet=ctx.currentReturnTypeName;
		String savedStruct=ctx.currentReturnStructType;
		try{
			ctx.currentOwnerType=null;
			NiuUuIRUtil.beginFunction(ctx,gv.typeName);
			String val=NiuUuIRUtil.newTemp(ctx);
			blk.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+gv.name,val,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,gv.typeName))));
			// getter 返回纯借用值，不 retain：使用方 AST 侧对"全局读"按借用处理
			// （存字段/返回等进入新持有者时才 retain，临时使用不 retain/release）。
			// getter 若再 retain +1，调用点没有配对 release → SRef 累积 → std 全局
			// StdOut/StdErr 泄漏（SRef=1）。实测 __mono_print_0 里 `call System.out()`
			// 直接传 println，无 release，残留正是 getter 的 +1。
			// if(isRefType(gv.typeName)) emitRetain(val,gv.typeName,blk);
			// C-158 注：getter 的 retain 属于「借用读出 → 调用点 AST 侧按规则复制」的
			// 承接方；AST pass 对全局读（借用）插 retain，getter 保留借出 +1 配对。
			blk.emit(new IRReturn(val));
			ctx.irObject.codes.put(label,blk);
		}finally{
			ctx.currentOwnerType=savedOwner;
			ctx.currentReturnTypeName=savedRet;
			ctx.currentReturnStructType=savedStruct;
		}
	}

	public static String genExternalGlobalGet(NiuUuIRContext ctx,VariableSymbol gv,NiuUuIRCodeBlock block){
		NiuUuIRUtil.ensureExternalGlobalAccessor(ctx,gv,false);
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCall("",NiuUuIRUtil.externalGlobalAccessorSymbol(ctx,gv,false),new ArrayList<>(),tmp,IRType.I64,gv.fromModule));
		return tmp;
	}

	public static void genExternalGlobalSet(NiuUuIRContext ctx,VariableSymbol gv,ASTNode right,String value,boolean owned,NiuUuIRCodeBlock block){
		if(gv.typeName!=null&&right!=null){
			String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
			if(it!=null&&!gv.typeName.equals(normalizeTypeName(it))){
				value=NiuUuIRUtil.adaptArg(ctx,value,it,gv.typeName,block,owned,null,null,"跨模块全局赋值 "+gv.name,true);
				if(!owned&&CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,gv.typeName)) owned=true;
			}
		}
		value=NiuUuIRUtil.boxClosureForFnPtr(ctx,gv.typeName,right,value,block);
		NiuUuIRUtil.ensureExternalGlobalAccessor(ctx,gv,true);
		List<String> args=new ArrayList<>();
		args.add(value);
		block.emit(new IRCall("",NiuUuIRUtil.externalGlobalAccessorSymbol(ctx,gv,true),args,null,IRType.VOID,gv.fromModule));
		if(owned) NiuUuIREmit.emitRelease(ctx,value,gv.typeName,block);
	}

	public static String genVarArgArray(NiuUuIRContext ctx,FunctionSymbol f,ArgumentList args,int va,List<String> ownedVals,List<String> ownedTypes){
		ArrayList<ASTNode> tail=new ArrayList<>();
		if(args!=null&&args.args!=null&&va<args.args.size()){
			tail.addAll(args.args.subList(va,args.args.size()));
		}
		ArrayLiteral lit=new ArrayLiteral();
		lit.array=tail;
		String elem=FunctionSymbol.varArgElementType(f.params.get(va).typeName);
		String prev=ctx.arrayLitElemOverride;
		ctx.arrayLitElemOverride=elem;
		String packed;
		try{
			packed=genArrayLiteral(ctx);
		}finally{
			ctx.arrayLitElemOverride=prev;
		}
		ownedVals.add(packed);
		ownedTypes.add(f.params.get(va).typeName);
		return packed;
	}

	public static void emitStaticFieldGetter(NiuUuIRContext ctx,TypeSymbol clazz,FieldSymbol f){
		String label=NiuUuIRUtil.staticFieldAccessorLabel(ctx,clazz.runtimeName(),f.name,false);
		if(ctx.irObject.codes.containsKey(label)) return;
		NiuUuIRUtil.registerSyntheticStaticMethod(ctx,clazz,label,f,false);
		NiuUuIRCodeBlock blk=new NiuUuIRCodeBlock();
		blk.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		String savedRet=ctx.currentReturnTypeName;
		String savedStruct=ctx.currentReturnStructType;
		Map<String,String> savedParams=new HashMap<>(ctx.paramMap);
		Map<String,String> savedParamTypes=new HashMap<>(ctx.paramTypes);
		try{
			ctx.currentOwnerType=clazz.name;
			NiuUuIRUtil.beginFunction(ctx,f.typeName);
			String val=NiuUuIRUtil.newTemp(ctx);
			blk.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+MangleUtil.mangleStaticField(clazz.runtimeName(),f.name),val,
									NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,f.typeName))));
			// getter 返回纯借用值，不 retain（同 emitGlobalGetter）：使用方 AST 侧
			// 对"全局/static 字段读"按借用处理——临时使用不 retain/release，
			// 进入新持有者槽时才 retain。getter 再 retain +1 没有配对 release，
			// 会让 System.out 的 PrintStream SRef 随每次 print 累积 → 泄漏。
			// if(isRefType(f.typeName)) emitRetain(val,f.typeName,blk);
			blk.emit(new IRReturn(val));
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

	public static void emitInterfaceDecl(NiuUuIRContext ctx,InterfaceDecl n){
		if(n.name==null||n.name.name==null) return;
		// 泛型接口（interface Iterable<E>）：模板本体不生成 —— 体内引用形式泛型 E
		// （var _it=ctx.iterator() → Iterator<E>、action: (E)->void）在模板上无法解析。
		// 和模板类一样 AOT 单态化：S3 已为每个实例复制方法符号（mangle 含实例名 +
		// templateSubst），这里为每个实例生成一份代码。
		if(!n.name.templateTypeName.isEmpty()){
			java.util.List<TypeSymbol> insts=ctx.symbolTable.getTemplateInstancesOf(n.name.name.value);
			if(insts.isEmpty()){
				// 没有任何实例（如 std 的 Object<T>：getClass 体是 T 无关的 return null）：
				// 回退生成模板本体 —— T 相关的体本来就会在生成期报错（旧行为），
				// T 无关的体（getClass）照常可用，链接器的默认实现兜底也指向它
				NiuUuIREmit.emitInterfaceDeclFormal(ctx,n);
				return;
			}
			for(TypeSymbol inst: insts){
				NiuUuIREmit.emitInterfaceInstance(ctx,inst);
			}
			return;
		}
		NiuUuIREmit.emitInterfaceDeclFormal(ctx,n);
	}

	public static void emitVarStmt(NiuUuIRContext ctx,ValueDeclStatement stmt,NiuUuIRCodeBlock codeBlock){
		for(ValueDeclarator vd: stmt.values){
			String declType=vd.type!=null?typeNameOf(ctx.dict,vd.type):null;
			// 模板实例体内的显式声明 `var copy: T` / `T[]`：先按当前实例替换表
			// 落成具体类型，再决定是否登记 ARC 局部引用。否则 T 不是 isRefType，
			// 模板函数不会生成作用域 release（对象/数组返回值泄漏）。
			// auto 变量：初始化器是**引用返回**（`var b = x.begin()`，T&）时补回 "&"：
			// 这类变量的槽里存的是被引用者地址（指针语义），`*b` 解引用、`b!=e` 比地址、
			// `++b` 按元素宽度步进。两处来源：
			//  ① S2 的 auto 推断留痕（ValueDeclarator.autoRefType，用户源码里的 `var p = at(a,i)`）；
			//  ② S2.5 for-in 降级合成的声明（`vd.type==null`，S2 已跑完不再补，只能按调用点推）。
			if(vd.autoRefType&&declType!=null&&!declType.endsWith("&")&&!declType.endsWith("*")){
				declType=declType+"&";
			}
			else if(declType==null&&vd.initializer!=null){
				declType=NiuUuIRUtil.inferArgType(ctx,vd.initializer);   // auto 推断
				// B.4/B.7：`var a = null;` 的 auto 类型取 Object（null 字面量签名只用于实参匹配）
				if("null".equals(declType)) declType=NiuUuIRUtil.stdObject(ctx);
				String autoRef=NiuUuIRUtil.autoRefDeclType(ctx,vd.initializer,codeBlock);
				if(autoRef!=null) declType=autoRef;
			}
			TypeSymbol dts=declType!=null?ctx.symbolTable.getType(declType):null;
			// 引用局部变量（`var r: T& = a;` / `var e: int& = _iter.next();`）：
			// 别名语义（malabehavior「迭代器for循环」MyData2 形态）——槽里存**被引用者的地址**，
			// 读 r → 解引用出值（genIdentifier）；写 r = v → 穿透写回（genStore）。
			// 借用必须绑定到有主对象（hasOwner，同 return 借用检查），否则悬空。
			if(vd.type!=null&&vd.type.isRefer){
				if(vd.initializer==null){
					throw new RuntimeException("引用局部变量必须初始化：var "+vd.name.value+": "+declType+"（引用是别名，必须绑定到已存在的对象）");
				}
				if(!NiuUuIRUtil.hasOwner(ctx,vd.initializer)){
					throw new RuntimeException("引用局部变量 "+vd.name.value+" 的初始化表达式没有持有者"+"（new / 函数调用结果等），借用会悬空。请先让变量持有对象，再绑定引用。");
				}
				// 初始化器本身是 T& 表达式（如 `_iter.next()` 借用返回）：其值就是地址，
				// 直接绑定；否则对 lvalue 取地址
				String initT=vd.initializer!=null?NiuUuIRUtil.inferTypeInBlock(ctx,vd.initializer,codeBlock):null;
				// C-178：`var p: T& = cast<T&>(raw)` —— cast 已在 AST 降级成内建调用，
				// inferTypeInBlock 不认它，必须按 TypeInfo.isRefer 识别；其结果就是底层
				// 指针值（genCast 恒等发射），可直接绑定，不能再 lvalueAddressOf。
				boolean castToBorrow=false;
				if(vd.initializer instanceof FunctionCall cf){
					TypeInfo ci=NiuUuIRUtil.castTargetInfoOf(ctx,cf);
					castToBorrow=ci!=null&&ci.isRefer;
				}
				String addr=(castToBorrow||(initT!=null&&initT.endsWith("&")))?genExpr(ctx,vd.initializer,codeBlock):NiuUuIRUtil.lvalueAddressOf(ctx,vd.initializer,
																																 codeBlock);
				if(addr==null){
					throw new RuntimeException(
							"引用局部变量 "+vd.name.value+" 的初始化表达式"+"不是可取地址的 lvalue（目前支持：局部/全局变量、成员访问、数组下标、this）："+vd.initializer.toSource(
									new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
				}
				String slot=NiuUuIRUtil.localSlotName(ctx,codeBlock,vd.name.value);
				codeBlock.emit(new IRAssign(slot,IRBinaryOp.MOVE,addr,null,IRType.I64));
				codeBlock.localSlots.put(vd.name.value,slot);
				codeBlock.localTypes.put(vd.name.value,declType);
				codeBlock.refAliasNames.add(vd.name.value);
				continue;
			}
			// 结构体局部变量：值语义? ?堆上放一份值对象（this 指针可得），
			// 退出作用域时先调析构、再 release 引用字段、最后释放内存（A2.14 / B.9?
			if(dts!=null&&dts.isStruct){
				NiuUuIREmit.emitStructLocalDecl(ctx,vd,dts,declType,codeBlock);
				continue;
			}
			// 局部变量：分配到栈帧槽位（无初始化器也建槽，默?0?
			// 声明类型是 Array<T> 且初始化器是数组字面量 → 元素类型用声明的 T
			//（闭包/fnptr 元素按字面量推断互不相同会退化 Array<Object>，见 arrayLitElemOverride）
			String val=vd.initializer!=null?genExpr(ctx,vd.initializer,codeBlock):"#0";
			// 模板函数 `copyArr(original, n): T[]` 的隐式实例化：返回类型是数组/引用，
			// 值本身是 owned 的新对象；调用点不应再额外 retain。
			// 函数指针统一表示：闭包临时量流入 fnptr 类型槽 → 堆装箱（见 boxClosureForFnPtr）
			if(NiuUuIRUtil.isFunctionPointerTypeName(ctx,declType)){
				val=NiuUuIRUtil.boxClosureForFnPtr(ctx,declType,vd.initializer,val,codeBlock,false);
			}
			// A1.5/A1.6/A1.7：初始化表达式按声明类型隐式适配（拓宽 / 装箱 / 拆箱）
			String initType=vd.initializer!=null?NiuUuIRUtil.inferTypeInBlock(ctx,vd.initializer,codeBlock):null;
			// 自动推断（var x = f()）时 inferTypeInBlock 可能把 T& 调用折成 T，
			// 用被调函数符号的原始返回类型兜底（callRawReturnType）。
			if(vd.initializer instanceof yzrilyzr.niuuu.parser.nodes.FunctionCall rfc
			   &&(initType==null||!initType.endsWith("&"))){
				String raw=NiuUuIRUtil.callRawReturnType(ctx,rfc);
				if(raw!=null&&raw.endsWith("&")) initType=raw;
			}
			// C++ 引用语义：T& 表达式的值是**槽位地址**。绑定给非引用局部（var x = f()
			// 或 var x: T = f()，f 返回 T&）时要 load 槽取出对象/值，否则槽地址会被
			// 当成对象指针（`c.i` 读到引用计数字段而非数据，实测输出 96）。
			// 绑定给 T& 局部（declType 以 & 结尾）时保持槽地址，由 genIdentifier 的
			// refAliasNames 路径读时解引用。
			// 显式 `var r: T&` 已在上面的引用局部分支 continue，不会走到这里。
			if(initType!=null&&initType.endsWith("&")){
				String loaded=NiuUuIRUtil.newTemp(ctx);
				codeBlock.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,val,loaded,IRType.I64));
				val=loaded;
			}
			// 引用类型局部（`int&`）：槽里存的是地址，不做值语义适配（拓宽/装箱都无意义）
			if(declType!=null&&initType!=null&&!declType.equals(initType)&&!NiuUuIRUtil.isFunctionPointerTypeName(ctx,declType)&&!declType.endsWith("&")){
				// 装箱产生的自有对象所有权直接移交给变量（不在这里释放）
				val=NiuUuIRUtil.adaptArg(ctx,val,initType,declType,codeBlock,false,null,null,"变量初始化 "+NiuUuIRUtil.where(ctx),true);
			}
			// C-158：声明的 retain（借用右值复制）已由 NiuUuASTArcOwnership 插入
			// __niuuu_retain 语句；出生右值 +1 直接转交。IR 只做透传登记：
			// arcManaged 的引用局部进 functionCleanupLocals（trap 展开消费），
			// 不再进 scopes（正常路径块尾/return 的释放全部由 AST 插入语句承担）。
			String slot=NiuUuIRUtil.localSlotName(ctx,codeBlock,vd.name.value);
			if(NiuUuIRUtil.isRefType(ctx,declType)&&vd.arcManaged){
				ctx.functionCleanupLocals.add(new String[]{vd.name.value,declType,"ref",slot});
			}
			// 记录局部变量槽位/类型（代码生成器按序分配栈帧偏移）
			codeBlock.localSlots.put(vd.name.value,slot);
			if(declType!=null) codeBlock.localTypes.put(vd.name.value,declType);
			NiuUuIRUtil.storeLocalValue(ctx,codeBlock,slot,declType,val);
		}
	}

	public static String genStructConstructCall(NiuUuIRContext ctx,String typeName,ArgumentList argList,NiuUuIRCodeBlock block){
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null||!ts.isStruct){
			throw new RuntimeException("不是结构体类型: "+typeName);
		}
		String dest=NiuUuIRUtil.allocStructTemp(ctx,typeName,block);
		// item 28：结构体字段声明处的默认值（同样早于任何构造体）
		NiuUuIREmit.emitFieldDefaults(ctx,typeName,dest,block);
		// 先推断实参类型解析构造器，补默认实参（C-33），再生成实参值
		List<String> argTypes=new ArrayList<>();
		if(argList!=null){
			for(ASTNode a: argList.args) argTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
		}
		FunctionSymbol ctor=NiuUuIRResolve.resolveStructCtor(ctx,ts,argTypes,argTypes.size(),NiuUuIRUtil.stringLiteralFlags(ctx,argList));
		if(ctor!=null) NiuUuIRUtil.fillDefaultArgs(ctx,ctor,argList,NiuUuIRUtil.where(ctx));
		int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,argTypes);
		boolean packed=packVa>=0;
		boolean packedAdded=false;
		List<String> packOwnedVals=new ArrayList<>();
		List<String> packOwnedTypes=new ArrayList<>();
		List<String> ownedArgVals=new ArrayList<>();
		List<String> ownedArgTypes=new ArrayList<>();
		List<String> args=new ArrayList<>();
		args.add(dest);                                  // 隐式 this = 帧内存储
		if(argList!=null){
			int ai=0;
			for(ASTNode a: argList.args){
				if(packed&&ai>=packVa){
					args.add(genVarArgArray(ctx,ctor,argList,packVa,packOwnedVals,packOwnedTypes));
					packedAdded=true;
					break;
				}
				ai++;
				String av=genExpr(ctx,a,block);
				args.add(av);
				// C-151：结构体构造的实参如果是自有临时量（`TplVec<String>("a","b")` 里的
				// `new String(...)`、模板返回的数组等），构造器只借用/按需 retain，
				// 调用结束后调用方必须释放自己那份 —— 以前这条路径**只调 genExpr 不登记**，
				// 于是每个 `new String(...)` 实参（还有它的 codePoints 数组和数据块）
				// 全部永久泄漏。class 路径 genConstructCall 一直是对的，这里对齐。
				if(a.getType()!=ASTType.LITERAL_ARRAY&&NiuUuIRUtil.isOwnedExpr(ctx,a)){
					ownedArgVals.add(av);
					ownedArgTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				}
			}
		}
		if(packed&&!packedAdded){
			args.add(genVarArgArray(ctx,ctor,argList,packVa,packOwnedVals,packOwnedTypes));
		}
		if(ctor!=null){
			if(ts.name!=null&&ts.name.contains("<")&&ctor.declaration!=null){
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,ctor);
			}
			block.emit(new IRCall(ts.name,ctor.name,args,null,IRType.VOID));
			NiuUuIRARC.arcReleaseTemps(ctx,packOwnedVals,packOwnedTypes,block);
			NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
		}
		else{
			// #12：显式构造调用解析不到 = 语义错误，硬错误不再"字段保持默认初始化"
			if(argList==null||argList.args==null||argList.args.isEmpty()) return dest;
			throw new RuntimeException("[IR] 无法解析 struct 构造函数 "+typeName+"（参数类型不匹配）");
		}
		return dest;
	}

	public static String genExpr(NiuUuIRContext ctx,ASTNode expr,NiuUuIRCodeBlock block){
		if(expr==null) return "#0";
		switch(expr.getType()){
			case LITERAL_NUMBER:
				// A1.5/B.13：立即数按后缀归一（123L→#123；1.5→#1.5；1.5f→#1.5f）
				return "#"+yzrilyzr.mala.CodeUtil.literalImm(((NumberLiteral)expr).value);
			case LITERAL_BOOL:
				return ((BooleanLiteral)expr).value?"#1":"#0";
			case LITERAL_CHAR:{
				// 转义解码：'\n' 是 10、'\\' 是 92、'\u4e2d' 是 20013（B.13「与 java 一样」）
				String cv=yzrilyzr.mala.CodeUtil.unescapeJava(((CharLiteral)expr).value);
				return "#"+(long)(cv==null||cv.isEmpty()?0:cv.charAt(0));
			}
			case LITERAL_STRING:
				return "\""+((StringLiteral)expr).value+"\"";
			case VALUE_NULL:
				return "#0";
			case VALUE_THIS:
				// this = %p0（方?构?析构的第一个参?r1 就是对象指针?
				return NiuUuIRUtil.thisOperand(ctx);
			case IDENTIFIER:
				return genIdentifier(ctx,(Identifier)expr,block);
			case EXPR_NEW:
				throw new IllegalStateException(
						"C-153: EXPR_NEW 逸出 AST Lowering，IR 不再认识 new 表达式: "+expr.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),
																						  0)+" [fn="+ctx.currentFnLabel+" src="+ctx.symbolTable.currentSource+"]");
			case EXPR_UNARY:
				return genUnary(ctx,(UnaryExpr)expr,block);
			case EXPR_BINARY:
				return genBinary(ctx,(BinaryExpr)expr,block);
			case EXPR_TERNARY:
				return genTernary(ctx,(TernaryExpr)expr,block);
			case MEMBER_ACCESS:
				return genMemberRead(ctx,(MemberAccessExpr)expr,block);
			case SUBSCRIPT_EXPR:
				return genSubscript(ctx,(SubscriptExpr)expr,block);
			case FUNC_CALL:
				FunctionCall castCallExpr=(FunctionCall)expr;
				TypeInfo castTargetInfo=NiuUuIRUtil.castTargetInfoOf(ctx,castCallExpr);
				if(castTargetInfo!=null){
					return genCast(ctx,castTargetInfo,castCallExpr.args.args.get(1),block);
				}
				return genFunctionCall(ctx,castCallExpr,block);
			case LITERAL_FILE_BLOB:
				return genFileBlob(ctx,(yzrilyzr.niuuu.parser.nodes.FileBlobLiteral)expr,block);
			case LITERAL_ARRAY:
				return genArrayLiteral(ctx);
			case LAMBDA_EXPR:
				return genLambda(ctx);
			case STATIC_CAST:
				return genStaticCast(ctx,(StaticCast)expr,block);
			case FUNC_PTR_TYPE:
			case TYPE_INFO:
				return genTypeRef(ctx,expr);
			default:
				throw new RuntimeException("IR 生成器暂不支持的表达式: "+expr.getType()+" "+expr.toSource(new ToSourceConfig(),0));
		}
	}

	public static String genTypeRef(NiuUuIRContext ctx,ASTNode expr){
		if(expr instanceof TypeInfo ti){
			String name=NiuUuIRResolve.resolveInstanceTypeName(ctx,ti);
			return NiuUuIRUtil.classMetaRef(ctx,name);
		}
		throw new RuntimeException("IR 生成器不支持的表达式: "+expr.getType());
	}

	public static String genStaticCast(NiuUuIRContext ctx,StaticCast sc,NiuUuIRCodeBlock block){
		return genCast(ctx,sc.type,sc.expr,block);
	}

	public static String genCast(NiuUuIRContext ctx,TypeInfo castType,ASTNode castValue,NiuUuIRCodeBlock block){
		String to=castType!=null&&castType.name!=null?(normalizeTypeName(castType.name.value)):null;
		// 模板体内 `cast<U>(a)`：a 的静态类型是模板参数（T/U），必须先用当前实例的
		// 替换表还原成具体类型，否则会走"未知类型"的恒等转换（int→float 变按位重解释，
		// 实测 test2<int,float>(2,5.0f) 打出 -0.000000）
		String from=(NiuUuIRUtil.inferTypeInBlock(ctx,castValue,block));
		// C-178：`T` / `T&` / `T*` 底层都是同一个 64 位指针，cast 只换类型不改位。
		// 目标是指针或借用时统一取**底层指针值**（槽内容），不 LOAD、不数值转换 ——
		// `cast<int*>(p:int&)` 与 `cast<int&>(raw:int*)` 因此发出完全相同的字节码。
		// 必须绕开 genExpr：它对基本类型借用别名会 deref 出被借的值（42）而非地址，
		// 低地址在 VM 上不 fault，写成 42 只会静默改错内存（比崩溃更隐蔽）。
		if(castType!=null&&(castType.isRawPtr||castType.ptrDepth>0||castType.isRefer)){
			return NiuUuIRUtil.rawPointerValueOf(ctx,castValue,block);
		}
		// 装箱：cast<Integer>(1)
		// 只有**源表达式是基本类型**时才装箱。`cast<Integer>(obj)` 里 obj 是引用类型
		// （Object 或任何类），那是正常的引用下行转换，绝不能走装箱 —— 否则会把
		// 对象地址当数值重新装一个 Integer（worklog.md C-09：
		// cast<Integer>(boxed) 打出 193751 这种地址值）。
		boolean fromPrimitive=from!=null&&(NiuUuIRUtil.isIntTypeOrFloat(ctx,from)||"bool".equals(from));
		if(TypeTraits.isBoxed(ctx.dict,to)&&(from==null||fromPrimitive)){
			// B.14/A1.6：显式装箱必须严格配对 —— malabehavior L127 明确
			// `cast<Long>(1)`（int → Long）是编译错误，必须写 `cast<Long>(1L)`；
			// `cast<Integer>(1L)`、`cast<Byte>(1)` 同理。char/short 在 IR 层同为 int16，
			// 所以判据用"包装类的原始类型"而不是 boxedTypeOf(from)。
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			if(from!=null&&(NiuUuIRUtil.isIntTypeOrFloat(ctx,from)||"bool".equals(from))&&!from.equals(RuntimeTypes.unboxedTypeOf(to))){
				// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
				yzrilyzr.niuuu.semantic.SemanticUtil.error("无法转换 "+from+" 到 "+to+"（装箱要求严格配对："+to+" 只能由 "+RuntimeTypes.unboxedTypeOf(to)+" 装箱）",
														   castValue);
			}
			String v=genExpr(ctx,castValue,block);
			NiuUuIRUtil.isOwnedExpr(ctx,castValue);
			return NiuUuIRUtil.boxValue(ctx,v,from,to,block);
		}
		// 拆箱：cast<int>(integerObj) / cast<double>(doubleObj)
		if(to!=null&&(NiuUuIRUtil.isIntType(ctx,to)||NiuUuIRUtil.isFloatType(ctx,to))&&TypeTraits.isBoxed(ctx.dict,from)){
			String v=genExpr(ctx,castValue,block);
			String un=NiuUuIRUtil.unboxValue(ctx,v,from,block);
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			return NiuUuIRUtil.convertValue(ctx,un,RuntimeTypes.unboxedTypeOf(from),to,block);
		}
		String v=genExpr(ctx,castValue,block);
		// 指针互转 / 重解释（T* → U*）：值本身不变（byte* 仍是 64 位地址，绝不可窄化）。
		// C-153：AST 初始化序列用 cast<int64*>(p) 写对象头；typeNameOf 只给基名
		// （int64），不带 ptrDepth 就会被当成数值窄化，生成 TRUNC null。
		if(castType!=null&&(castType.isRawPtr||castType.ptrDepth>0)) return v;
		// 引用互转（含转 Object）：值本身不变
		if(NiuUuIRUtil.isRefType(ctx,to)) return v;
		return NiuUuIRUtil.convertValue(ctx,v,from,to,block);
	}

	public static String genIdentifier(NiuUuIRContext ctx,Identifier id,NiuUuIRCodeBlock block){
		// C-153：AST 初始化节点里的 ClassMeta 占位符。具体符号字符串仍由 IR 的
		// classMetaRefForObject 按当前 new 类型算出（跨模块 import / COMDAT 判定
		// 都依赖这条路径，AST 阶段无法决定）。
		if(id.value!=null&&id.value.startsWith("&a:")) return id.value;
		if("__c153$classmeta".equals(id.value)) return NiuUuIRUtil.classMetaRefForObject(ctx,ctx.currentC153TypeName);
		// 0. 引用形参（T& 别名）：%pN 存的是被引用者的地址，读 → 解引用出值
		//（struct& → 地址即值；class& → 地址即对象指针；基本类型& → LOAD）
		String refParam=ctx.paramMap.get(id.value);
		if(refParam!=null){
			String pt=ctx.paramTypes.get(id.value);
			if(pt!=null&&pt.endsWith("&")){
				return NiuUuIRUtil.derefRefValue(ctx,refParam,pt,block);
			}
			return refParam;
		}
		// 1. 引用别名局部（var r: T&）：读 → 解引用。auto 推断出 T& 的迭代器变量
		//    不在 refAliasNames（指针语义：!= 比较地址、++ 步进、* 显式解引用）
		String local=block.localSlots.get(id.value);
		if(local!=null){
			String lt=block.localTypes.get(id.value);
			if(lt!=null&&lt.endsWith("&")&&block.refAliasNames.contains(id.value)){
				return NiuUuIRUtil.derefRefValue(ctx,local,lt,block);
			}
			// 标量局部按声明宽度读写（不再依赖“8 字节槽 + 大端高半”约定）：
			// 取地址/引用写回与普通读写都落在同一个 slot 基址，Java/C++ VM 端序无关。
			String scalar=NiuUuIRUtil.scalarLocalRead(ctx,local,lt,block);
			if(scalar!=null) return scalar;
			return local;
		}
		// 3. 当前类的裸字?/ 静态字段：**优先于全局变量**
		//    （否?Impl.value() 里的 `v` 会串到别的文件的全局 var v?
		if(ctx.currentOwnerType!=null){
			TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
			// 静态字段：rw 段（静态方法里裸名访问?
			if(ts!=null&&ts.staticFields.containsKey(id.value)){
				FieldSymbol sf=ts.staticFields.get(id.value);
				// C-44：编译期常量（含折叠结果，浮点存位模式）→ rodata
				if(sf.hasConstValue) return "&v:"+sf.constValue;
				if(sf.hasConstString){
					if(sf.constStringValue==null) return "#0";
					return genStringConstruct(ctx,sf.constStringValue,block);
				}
				// C-182：字面量解析失败 → 编译错误，不再静默当 0
				ASTNode cdecl=sf.declaration;
				if(cdecl!=null&&cdecl.getType()==ASTType.LITERAL_NUMBER){
					try{
						return "&v:"+yzrilyzr.mala.CodeUtil.literalBits(((NumberLiteral)cdecl).value);
					}catch(NumberFormatException e){
						throw new RuntimeException("[IR] 静态字段 "+sf.name+" 的字面量无法解析："+((NumberLiteral)cdecl).value,e);
					}
				}
				if(cdecl!=null&&cdecl.getType()==ASTType.VALUE_NULL) return "&v:0";
				// item A2.8：值语义 struct 静态字段的操作数就是地址（同全局 struct 的 @name 语义）
				if(NiuUuIRUtil.structTypeNameOrNull(ctx,sf.typeName)!=null){
					return "@"+MangleUtil.mangleStaticField(ts.runtimeName(),sf.name);
				}
				// 读宽度按字段类型（int 4 字节，否则 8 字节 LOAD 把相邻槽残留一起读进值）
				String tmp=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+MangleUtil.mangleStaticField(ts.runtimeName(),sf.name),tmp,
										  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,sf.typeName))));
				return tmp;
			}
			if(ts!=null&&ts.fields.containsKey(id.value)){
				int off=NiuUuIRUtil.fieldOffsetOf(ctx,ctx.currentOwnerType,id.value);
				FieldSymbol bf=ts.fields.get(id.value);
				// 值语义 struct 字段：操作数就是**地址**，不能再 LOAD。
				// 否则拿到的是字段前 8 字节，再拿它当地址用（`cap.x` → `*(cap+0)+0`）
				// → 越界崩溃。实测：闭包 __invoke 捕获 struct 时必崩（本轮 25）。
				if(NiuUuIRUtil.structTypeNameOrNull(ctx,bf.typeName)!=null) return NiuUuIRUtil.flatAddr(ctx,NiuUuIRUtil.thisOperand(ctx)+"+"+off,block);
				String tmp=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,NiuUuIRUtil.thisOperand(ctx)+"+"+off,tmp,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,bf.typeName))));
				return tmp;
			}
		}
		// 4. 全局变量（按原始名查 mangled 名，优先当前文件，避免跨文件同名串号?
		VariableSymbol gv=NiuUuIRResolve.resolveGlobalByName(ctx,id);
		if(gv!=null){
			// 顶层 const：字面量初始??编译期常量，?rodata（malabehavior「顶层变量」）
			// "&v:<?" 操作数语义就??rodata 常量的?（见 emitLoadEnumValue），不要?LOAD
			Long cv=NiuUuIRUtil.constGlobalValue(ctx,gv);
			if(cv!=null){
				return "&v:"+cv;
			}
			// public 顶层全局跨模块：rw 槽在定义模块，调用它的 getter
			if(gv.fromModule!=null&&!gv.fromModule.equals(ctx.symbolTable.getModuleName())){
				return genExternalGlobalGet(ctx,gv,block);
			}
			// 值语义的 struct 全局：操作数本身就是**地址**，不能再 LOAD
			// （否则拿到的是首 8 字节，表现为「全局闭包/结构体调用读出 0」）
			if(NiuUuIRUtil.structTypeNameOrNull(ctx,gv.typeName)!=null) return "@"+gv.name;
			String tmp=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+gv.name,tmp,IRType.I64));
			return tmp;
		}
		// A1.8/B.19：裸函数名 → 函数指针值（隐式取指针，由目标类型承接）
		String fpRef=NiuUuIRUtil.funcPtrOperand(ctx,id.value);
		if(fpRef!=null) return fpRef;
		throw new RuntimeException(
				"IR 生成器找不到标识符: "+id.value+" [func="+block.functionName+" owner="+ctx.currentOwnerType+" params="+ctx.paramMap.keySet()+" locals="+block.localSlots.keySet()+"]");
	}

	public static String genStringConstruct(NiuUuIRContext ctx,String text,NiuUuIRCodeBlock block){
		NewExpr ne=yzrilyzr.niuuu.parser.NiuUuASTEarlyLowering.makeStringNew(text,ctx.symbolTable.stdDict);
		ArrayList<ASTNode> roots=new ArrayList<>();
		roots.add(ne);
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lower(ctx.dict,roots,ctx.symbolTable,null);
		ASTNode rep=roots.get(0);
		if(rep instanceof FunctionCall fc&&fc.c153ConstructorCall) return genC153Construct(ctx,fc,block);
		throw new IllegalStateException("C-153: String 常量构造去糖失败");
	}

	public static String genC153Construct(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		if(fc.rawObjectNew){
			// `newraw MyClass()`：只调 operator_new 拿裸内存，返回对象头地址（按 long 使用）
			String typeName=NiuUuIRUtil.constructTypeNameOf(ctx,fc);
			if(typeName==null){
				throw new IllegalStateException("C-153: newraw 解析不出类型名");
			}
			if(typeName.contains("<")) NiuUuIRUtil.ensureTemplateTypeInstance(ctx,typeName);
			int size=NiuUuIRUtil.computeObjectSize(ctx,typeName);
			String tmp=NiuUuIRUtil.newTemp(ctx);
			NiuUuIREmit.emitAllocatorCall(ctx,fc.allocatorSymbol,"#"+size,tmp,block);
			return tmp;
		}
		if(fc.rawArrayNew){
			ASTNode lenExpr=fc.rawArrayLength;
			String len=lenExpr!=null?genExpr(ctx,lenExpr,block):"#0";
			if(len==null) len="#0";
			String size=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRAssign(size,IRBinaryOp.MUL,len,"#"+fc.rawElemWidth,IRType.I64));
			String tmp=NiuUuIRUtil.newTemp(ctx);
			NiuUuIREmit.emitAllocatorCall(ctx,fc.allocatorSymbol,size,tmp,block);
			return tmp;
		}
		String typeName=NiuUuIRUtil.constructTypeNameOf(ctx,fc);
		if(typeName==null){
			throw new IllegalStateException("C-153: 构造表达式解析不出类型名");
		}
		// `WeakRef(c)` 形式：从构造实参反推模板参数（与 genNew 同规则）。
		TypeSymbol tpl=ctx.symbolTable.getType(typeName);
		if(tpl!=null&&!tpl.templateParams.isEmpty()&&fc.args!=null){
			List<String> at=new ArrayList<>();
			for(ASTNode a: fc.args.args) at.add(NiuUuIRResolve.resolverArgType(ctx,a,block));
			String inferred=NiuUuIRUtil.inferTemplateArgsFromCtor(ctx,tpl,at);
			if(inferred!=null) typeName=inferred;
		}
		if(typeName.contains("<")) NiuUuIRUtil.ensureTemplateTypeInstance(ctx,typeName);
		// ★ C-175：struct 是 POD 值类型，没有对象头，也没有 ClassMeta。`new S(...)`
		// 与 `S(...)` 等价，必须走值语义构造（栈帧内临时 + 构造调用）。过去这里
		// 对 struct 也调 ensureConstructInit 补 class 风格 initNodes：写
		// +0/+8/+16 对象头、+24.. 字段清零，而 computeObjectSize 按 POD 布局只
		// 分配 8 字节（AliasLib 的 RStruct<int>），越界写坏 VM 堆 free list，
		// 下一次 new 直接 FATAL: Corrupted free list（AliasMain 打印 7 后崩）。
		TypeSymbol cts=ctx.symbolTable.getType(typeName);
		if(cts!=null&&cts.isStruct){
			return genStructConstructCall(ctx,typeName,fc.args,block);
		}
		// 模板实例在 S3 才 materialize：主 AST lowering 时查不到 TypeSymbol 的构造
		// （Array<bool>/Array<int64> 等）只生成了 3 节点对象头，漏掉字段清零与构造器。
		// 此刻实例已齐备，补跑一次纯 AST 变换重建 initNodes；IR 依旧只发射普通节点。
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.ensureConstructInit(ctx.dict,fc,ctx.symbolTable);
		int size=NiuUuIRUtil.computeObjectSize(ctx,typeName);
		String tmp=NiuUuIRUtil.newTemp(ctx);
		NiuUuIREmit.emitAllocatorCall(ctx,fc.allocatorSymbol,"#"+size,tmp,block);
		if(fc.initNodes==null||fc.ptrLocal==null){
			throw new IllegalStateException("C-153: 构造表达式缺少 AST 初始化序列: "+typeName);
		}
		block.localSlots.put(fc.ptrLocal,tmp);
		block.localTypes.put(fc.ptrLocal,"byte*");
		boolean defaultsEmitted=false;
		String savedMetaType=ctx.currentC153TypeName;
		ctx.currentC153TypeName=typeName;
		try{
			for(ASTNode init: fc.initNodes){
				if(!defaultsEmitted&&init instanceof FunctionCall ctorCall&&ctorCall.callee instanceof Identifier cid&&cid.value!=null&&cid.value.startsWith(
						"__c153$ctor")){
					NiuUuIREmit.emitFieldDefaults(ctx,typeName,tmp,block);
					NiuUuIREmit.emitC153ConstructorCall(ctx,typeName,tmp,fc.args,block);
					defaultsEmitted=true;
					continue;
				}
				NiuUuIREmit.emitToCodeBlock(ctx,init,block);
			}
			// 类没有构造器时 buildInit 不会生成 __c153$ctor 节点，上面的分支进不去，
			// 字段初始值（var b: int = 7）就被静默丢弃（CommentInTypeProbe: getB() 得 0）。
			// 在 initNodes（头部 + 字段清零）全部发射完之后补发字段默认值。
			if(!defaultsEmitted) NiuUuIREmit.emitFieldDefaults(ctx,typeName,tmp,block);
		}finally{
			ctx.currentC153TypeName=savedMetaType;
		}
		return tmp;
	}

	public static String genConstructCall(NiuUuIRContext ctx,String typeName,ArgumentList args,NiuUuIRCodeBlock block){
		// 模板类无显式 <T>（`WeakRef(c)` 形式）：从构造实参反推模板参数
		{
			TypeSymbol tpl=ctx.symbolTable.getType(typeName);
			if(tpl!=null&&!tpl.templateParams.isEmpty()&&args!=null&&args.args!=null){
				List<String> at=new ArrayList<>();
				for(ASTNode a: args.args) at.add(NiuUuIRResolve.resolverArgType(ctx,a,block));
				String inferred=NiuUuIRUtil.inferTemplateArgsFromCtor(ctx,tpl,at);
				if(inferred!=null) typeName=inferred;
			}
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		int size=NiuUuIRUtil.computeObjectSize(ctx,typeName);
		block.emit(new IRAlloc(tmp,"#"+size,IRType.PTR));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+0","#1",IRType.I64));
		for(int off=8;off<size;off+=8){
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+"+off,"#0",IRType.I64));
		}
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+16",NiuUuIRUtil.classMetaRefForObject(ctx,typeName),IRType.I64));
		// item 28：字段声明处的默认值（早于任何构造体）
		NiuUuIREmit.emitFieldDefaults(ctx,typeName,tmp,block);
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts!=null){
			// 同 genNew：先推断实参类型解析构造器，补默认实参（C-33），再生成实参值
			List<String> argTypes=new ArrayList<>();
			if(args!=null){
				for(ASTNode a: args.args) argTypes.add(NiuUuIRResolve.resolverArgType(ctx,a,block));
			}
			FunctionSymbol ctor=NiuUuIRResolve.resolveStructCtor(ctx,ts,argTypes,argTypes.size(),NiuUuIRUtil.stringLiteralFlags(ctx,args));
			if(ctor!=null) NiuUuIRUtil.fillDefaultArgs(ctx,ctor,args,NiuUuIRUtil.where(ctx));
			List<String> cargs=new ArrayList<>();
			// 变长构造参数：尾部实参打包成 Array<elem>（第 6 级）
			int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,argTypes);
			boolean packed=packVa>=0;
			boolean packedAdded=false;
			List<String> packOwnedVals=new ArrayList<>();
			List<String> packOwnedTypes=new ArrayList<>();
			List<String> ownedArgVals=new ArrayList<>();
			List<String> ownedArgTypes=new ArrayList<>();
			if(args!=null){
				int ai=0;
				for(ASTNode a: args.args){
					if(packed&&ai>=packVa){
						cargs.add(genVarArgArray(ctx,ctor,args,packVa,packOwnedVals,packOwnedTypes));
						packedAdded=true;
						break;
					}
					ai++;
					String av=genExpr(ctx,a,block);
					cargs.add(av);
					if(NiuUuIRUtil.isOwnedExpr(ctx,a)){
						ownedArgVals.add(av);
						ownedArgTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
					}
				}
			}
			if(packed&&!packedAdded){
				cargs.add(genVarArgArray(ctx,ctor,args,packVa,packOwnedVals,packOwnedTypes));
			}
			if(ctor!=null){
				NiuUuIRUtil.materializeStringLiteralArgs(ctx,args,ctor,cargs,0,block);
				List<String> callArgs=new ArrayList<>();
				callArgs.add(tmp);
				callArgs.addAll(cargs);
				// 模板实例类型（Array<int32> 等）：构造由使用方生成（COMDAT）；
				// 外部非模板类型：导入符号 = 模块名.类型名.<init>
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
				// 打包出来的 Array 是新对象（+1）：构造器已按需 retain，调用方释放自己那份
				NiuUuIRARC.arcReleaseTemps(ctx,packOwnedVals,packOwnedTypes,block);
				NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
			}
		}
		// new 出来的对象自带 +1（isOwnedExpr EXPR_NEW 静态判定）
		return tmp;
	}

	public static String genUnary(NiuUuIRContext ctx,UnaryExpr expr,NiuUuIRCodeBlock block){
		if(expr.op==null){
			throw new RuntimeException("[IR] 不支持的一元运算符 null "+NiuUuIRUtil.where(ctx));
		}
		// 自增/自减：i++ / ++i / i-- / --i（返回值：后缀=旧值，前缀=新值）
		if("++".equals(expr.op)||"--".equals(expr.op)){
			return genIncDec(ctx,expr,block);
		}
		// A1.8/B.19：取函数指针 &f（f 是顶层函数）。必须在生成操作数之前拦下 ——
		// 否则 genExpr(f) 会走进"找不到标识符"（函数名不是变量）。
		if("&".equals(expr.op)&&expr.operand!=null&&expr.operand.getType()==ASTType.FUNC_CALL&&((FunctionCall)expr.operand).templateRef){
			FunctionSymbol inst=NiuUuIRUtil.explicitTemplateRef(ctx,(FunctionCall)expr.operand);
			if(inst!=null){
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,inst);
				return "&c:"+inst.name;
			}
		}
		if("&".equals(expr.op)&&expr.operand!=null&&expr.operand.getType()==ASTType.IDENTIFIER){
			String fpRef=NiuUuIRUtil.funcPtrOperand(ctx,((Identifier)expr.operand).value);
			if(fpRef!=null) return fpRef;
		}
		// 成员方法引用 &obj.method（如 Thread.start 里 `&ctx.run` 传给 thread_spawn）：
		// 生成未绑定方法指针 &c:<mangle>（与 &Type.method 同一语义，见 genMemberRead）。
		// 以前这里没有拦截，走通用成员求值会把方法名当字段读（load 对象头）→ 静默生成垃圾值。
		if("&".equals(expr.op)&&expr.operand!=null&&expr.operand.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)expr.operand;
			if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol){
				String mn=ma.member.resolvedSymbol.name;
				if(mn!=null) return "&c:"+mn;
			}
			String oot=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,ma.object,block);
			TypeSymbol ots=ctx.symbolTable.getType(oot);
			if(ots!=null&&ma.member!=null){
				FunctionSymbol mf=NiuUuIRUtil.findMethodByName(ctx,ots,ma.member.value);
				if(mf!=null&&mf.name!=null) return "&c:"+mf.name;
			}
		}
		// 取地址 &lvalue：局部/全局变量、成员、数组元素都要走 lvalueAddressOf，
		// 不能先 genExpr(operand)（那会读成变量值，`&h` 直接变成 h=0）。
		// 函数指针 / 成员方法引用已在上面的专门分支处理。
		if("&".equals(expr.op)){
			String addr=NiuUuIRUtil.lvalueAddressOf(ctx,expr.operand,block);
			if(addr!=null) return addr;
		}
		String operand=genExpr(ctx,expr.operand,block);
		// 一元解引用（*p）：操作数是 T* 指针 / T& 引用（值 = 地址），产出所指的值。
		// 迭代器 for 降级产物（for(; it!=end; ++it){ e=*it; }）用到。
		if("*".equals(expr.op)){
			String ot=NiuUuIRUtil.derefOperandType(ctx,expr.operand,block);
			if(ot==null||!(ot.endsWith("&")||ot.endsWith("*"))){
				throw new RuntimeException("一元 * 的操作数必须是引用/指针类型（T&/T*），当前类型: "+ot+"："+expr.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
			}
			// 显式引用别名（var r: T&）：读即解引用，*r 与 r 等价（C++ 引用语义）
			if(expr.operand.getType()==ASTType.IDENTIFIER&&block.refAliasNames.contains(((Identifier)expr.operand).value)){
				return operand;
			}
			String base=normalizeTypeName(ot.substring(0,ot.length()-1));
			// 值语义 struct：地址即值；引用类型（class/Array/String）：地址即对象指针
			if(NiuUuIRUtil.structTypeNameOrNull(ctx,base)!=null) return operand;
			if(NiuUuIRUtil.isRefType(ctx,base)){
				// ★ `*(x.operator[](i))`（AST Lowering 展开的元素访问）例外：operator[]
				//   返回的是**元素槽地址**（C-29：所有权归容器），对象指针在槽里 —— 必须
				//   再 load 一次。直接把槽地址当对象用，`rb[0].v` 会读到槽地址+24
				//   （Array 的 length/越界堆数据，C++ VM 打 80、Java VM 打 0，都是垃圾）。
				//   其余 T&（别名 / `return this` 借用返回）：值就是对象指针，不 load。
				if(NiuUuIRUtil.isElementSlotRef(ctx,expr)){
					String out=NiuUuIRUtil.newTemp(ctx);
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,operand+"+0",out,IRType.I64));
					return out;
				}
				// malabehavior：MyClass* 等价于 shared_ptr<MyClass>*，其解引用得到
				// 槽里的对象引用，必须 load；MyStruct*/int* 是裸指针，地址即值（上面
				// 已按 struct/primitive 分开处理）。std 的 operator_delete_array<T>
				// 用 __niuuu_release(arrPtr+i)，经 ArcLowering 降级成 *(arrPtr+i)；
				// 不 load 会把槽地址当对象释放，元素引用永不归零（大面积泄漏）。
				// T& 借用则值就是对象指针，保持不 load。
				if(ot.endsWith("*")){
					String out=NiuUuIRUtil.newTemp(ctx);
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,operand,out,IRType.I64));
					return out;
				}
				return operand;
			}
			int w=NiuUuIRUtil.elemWidth(ctx,base);
			String out=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,operand,out,NiuUuIRUtil.irTypeForWidth(ctx,w)));
			return out;
		}
		// 一元运算符重载（operator- / operator! / operator~ / operator+）已经在 AST
		// Lowering 阶段变成普通调用（`x.operator-()`），IR 不再查重载表。
		// 走到这里操作数却还是引用/值语义类型 → 说明 Lowering 漏了，硬错而不是算指针。
		if(("-".equals(expr.op)||"~".equals(expr.op)||"+".equals(expr.op))&&expr.operand!=null){
			String ot=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,expr.operand,block);
			if(ot!=null&&!NiuUuIRUtil.isBuiltinArrayType(ctx,ot)&&(NiuUuIRUtil.isRefType(ctx,ot)||NiuUuIRUtil.structTypeNameOrNull(ctx,ot)!=null)){
				throw new RuntimeException("[IR] 一元运算符 "+expr.op+" 的操作数类型 "+ot+" 未在 AST Lowering 阶段降级（IR 不再做运算符重载解析）"+NiuUuIRUtil.where(ctx));
			}
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		IRBinaryOp op=switch(expr.op){
			case "-" -> IRBinaryOp.NEG;
			case "!" -> IRBinaryOp.CEQ;   // !x == (x==0)
			case "~" -> IRBinaryOp.XOR;
			// C-182：未知一元运算符 → 编译错误，不再静默 MOVE（等于该运算被吞掉）
			default -> throw new RuntimeException("[IR] 不支持的一元运算符 "+expr.op+NiuUuIRUtil.where(ctx));
		};
		if("!".equals(expr.op)){
			block.emit(new IRAssign(tmp,IRBinaryOp.CEQ,operand,"#0",IRType.I64));
		}
		else if(op==IRBinaryOp.XOR){
			block.emit(new IRAssign(tmp,IRBinaryOp.XOR,operand,"#-1",IRType.I64));
		}
		else{
			// 浮点操作数 → FNEG（对象生成器编成 NEGATE_FLOAT_64/32；
			// 不能走整数 NEG 的 0-x 位模式运算，double 位模式取补码不是取负）
			String ot=expr.operand!=null?normalizeTypeName(NiuUuIRUtil.inferTypeInBlock(ctx,expr.operand,block)):null;
			if(NiuUuIRUtil.isFloatType(ctx,ot)){
				block.emit(new IRAssign(tmp,IRBinaryOp.FNEG,operand,null,"float32".equals(ot)?IRType.F32:IRType.F64));
			}
			else{
				block.emit(new IRAssign(tmp,op,operand,null,IRType.I64));
			}
		}
		return tmp;
	}

	public static String genIncDec(NiuUuIRContext ctx,UnaryExpr expr,NiuUuIRCodeBlock block){
		String operand=genExpr(ctx,expr.operand,block);
		// 旧值（后缀表达式的结果值）；前缀不需要单独保?
		String old=expr.isPrefix?null:genExpr(ctx,expr.operand,block);
		// 指针 / 迭代器步进：++p 前进**一个元素**（按元素宽度），不是 +1 字节。
		// 迭代器 for 降级产物 `++_begin`（begin() 返回 T&/T*）依赖这一点。
		// 显式引用别名（var r: int&）例外：++ 语义是给被引用者 +1（步进=1）。
		long step=1;
		String ot=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,expr.operand,block);
		boolean alias=expr.operand.getType()==ASTType.IDENTIFIER&&block.refAliasNames.contains(((Identifier)expr.operand).value);
		if(ot!=null&&!alias&&(ot.endsWith("*")||ot.endsWith("&"))){
			String base=normalizeTypeName(ot.substring(0,ot.length()-1));
			String st=NiuUuIRUtil.structTypeNameOrNull(ctx,base);
			step=(st!=null)?NiuUuIRUtil.structSizeOf(ctx,st):NiuUuIRUtil.elemWidth(ctx,base);
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(tmp,expr.op.equals("++")?IRBinaryOp.ADD:IRBinaryOp.SUB,operand,"#"+step,IRType.I64));
		genStore(ctx,expr.operand,expr.operand,tmp,block);
		return expr.isPrefix?tmp:old;
	}

	public static String genInstanceof(NiuUuIRContext ctx,BinaryExpr expr,NiuUuIRCodeBlock block){
		String typeName=NiuUuIRUtil.instanceofTargetType(ctx,expr);
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null||ts.isStruct||ts.isEnum||yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(typeName))){
			throw new RuntimeException("[IR] instanceof 右侧必须是类/接口 类型: "+typeName);
		}
		boolean isObject=NiuUuIRUtil.stdObject(ctx).equals(typeName);
		long typeId=isObject?-1:NiuUuIRUtil.typeIdOf(ctx,typeName);
		String obj=genExpr(ctx,expr.left,block);
		String res=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(res,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		String body="L_iofb"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_iofe"+NiuUuIRUtil.freshLabel(ctx);
		String c0=genTempNotNull(ctx,obj,block);
		block.emit(new IRConditionalJump(c0,body,end));
		block.emit(new IRLabel(body));
		if(isObject){
			// Object 特判：非 null 即 true
			block.emit(new IRAssign(res,IRBinaryOp.MOVE,"#1",null,IRType.I64));
			block.emit(new IRJump(end));
		}
		else{
			String cm=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,NiuUuIRUtil.addrPlus(ctx,obj,16,block),cm,IRType.I64));
			String tid=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,cm,tid,IRType.I64));
			String c1=NiuUuIRUtil.newTemp(ctx);
			block.emit(new IRAssign(c1,IRBinaryOp.CEQ,tid,"#"+typeId,IRType.I64));
			String found="L_ioff"+NiuUuIRUtil.freshLabel(ctx);
			String tail=ts.isInterface?("L_iofi"+NiuUuIRUtil.freshLabel(ctx)):end;
			block.emit(new IRConditionalJump(c1,found,tail));
			if(ts.isInterface){
				// 遍历 [cm+48] 接口表：InterfaceSlot{interface_id(u64), vtable_offset(u64)}，interface_id==0 终止
				block.emit(new IRLabel(tail));
				String p=NiuUuIRUtil.newTemp(ctx);
				// ★ 先加载表指针 [cm+48]（interfaces 字段存的是 InterfaceSlot*），再按 16 字节步进遍历
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,NiuUuIRUtil.addrPlus(ctx,cm,48,block),p,IRType.I64));
				String loop="L_iofl"+NiuUuIRUtil.freshLabel(ctx);
				block.emit(new IRLabel(loop));
				String ifid=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,p,ifid,IRType.I64));
				String cnull=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(cnull,IRBinaryOp.CEQ,ifid,"#0",IRType.I64));
				String cont="L_iofc"+NiuUuIRUtil.freshLabel(ctx);
				block.emit(new IRConditionalJump(cnull,end,cont));
				block.emit(new IRLabel(cont));
				String cmatch=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(cmatch,IRBinaryOp.CEQ,ifid,"#"+typeId,IRType.I64));
				String next="L_iofn"+NiuUuIRUtil.freshLabel(ctx);
				block.emit(new IRConditionalJump(cmatch,found,next));
				block.emit(new IRLabel(next));
				block.emit(new IRAssign(p,IRBinaryOp.ADD,p,"#16",IRType.I64));
				block.emit(new IRJump(loop));
			}
			block.emit(new IRLabel(found));
			block.emit(new IRAssign(res,IRBinaryOp.MOVE,"#1",null,IRType.I64));
		}
		block.emit(new IRLabel(end));
		return res;
	}

	public static String genBinary(NiuUuIRContext ctx,BinaryExpr expr,NiuUuIRCodeBlock block){
		String op=expr.op;
		// ============ instanceof：运行时类型判断 ============
		if("instanceof".equals(op)){
			return genInstanceof(ctx,expr,block);
		}
		// ============ 赋?============
		if("=".equals(op)){
			// 数组字面量赋给 Array<T>/T[] 目标：元素类型跟随**目标声明类型**
			//（与变量声明处的规则一致，见 arrayLitElemOverride）。
			// 顶层 `var arr: Array<TestFuncPtrType> = [f1, f2, ...]` 现在走的是
			// "声明 + 函数体内赋值"（AST Lowering），没有这一步会退化成 Array<Object>。
			String savedOv=ctx.arrayLitElemOverride;
			ctx.arrayLitElemOverride=null;
			String value=genExpr(ctx,expr.right,block);
			ctx.arrayLitElemOverride=savedOv;
			// C-56：赋值给浮点目标做**数值转换**（int → float32/float64）——
			// 以前裸 STORE/MOVE 把整数的位模式重解释成浮点（`ff = 5;` 打出 0.000000）。
			// 数值拓宽（int32→float64）在类型检查层是合法的（重载金字塔第 2 级），
			// 这里负责落指令；窄化（float64→int）不允许隐式，不走这条。
			String storeT=NiuUuIRUtil.inferTypeInBlock(ctx,expr.left,block);
			if(storeT!=null&&NiuUuIRUtil.isFloatType(ctx,normalizeTypeName(storeT))&&expr.right!=null){
				String vType=NiuUuIRUtil.inferTypeInBlock(ctx,expr.right,block);
				if(vType!=null&&NiuUuIRUtil.isIntType(ctx,normalizeTypeName(vType))){
					value=NiuUuIRUtil.convertValue(ctx,value,vType,storeT,block);
				}
			}
			genStore(ctx,expr.left,expr.right,value,block,expr.arcKillOldInserted);
			return value;
		}
		if("&&".equals(op)||"||".equals(op)){
			return genLogicalBinary(ctx,expr,block);
		}
		// ============ 复合赋值：a op= b → a = a op b ============
		// 统一构造 `a op b` 走 genBinary：浮点/指针算术/运算符重载/拆箱/拓宽
		// 都由同一条路径处理。以前这里直接 `IRAssign(irTypeOf(op), left, right)`
		// 用整数指令算浮点（`xx -= w` 变成位模式整数减法 → 0/垃圾）。
		if(NiuUuIRUtil.isCompoundAssign(ctx,op)){
			String binOpStr=op.substring(0,op.length()-1);
			BinaryExpr inner=new BinaryExpr(expr.left,binOpStr,expr.right);
			String value=genBinary(ctx,inner,block);
			genStore(ctx,expr.left,expr.right,value,block,expr.arcKillOldInserted);
			return value;
		}
		// ============ 运算符重载已在 AST Lowering 降级成普通调用（C-135）============
		// IR 不再查 operator<op>、不再有权重解析：来到这里的二元表达式只剩内建运算。
		// 对象引用类型（class/String/Array/接口，非指针）参与真正的运算只会变成
		// 指针算术垃圾 —— 立即编译错误，不静默降级。==/!= 保留默认引用比较（C++ 指针比较语义）。
		if(!"==".equals(op)&&!"!=".equals(op)){
			String ltF=NiuUuIRUtil.inferTypeInBlock(ctx,expr.left,block);
			String rtF=NiuUuIRUtil.inferTypeInBlock(ctx,expr.right,block);
			if(ltF!=null&&(NiuUuIRUtil.isRefType(ctx,ltF)||NiuUuIRUtil.structTypeNameOrNull(ctx,ltF)!=null)){
				throw new RuntimeException("[IR] 类型 "+normalizeTypeName(
						ltF)+" 参与运算符 "+op+" 时未在 AST Lowering 阶段降级为 operator 调用"+"（IR 不再做运算符重载解析）"+NiuUuIRUtil.where(ctx)+" 表达式："+expr.toSource(
						new yzrilyzr.niuuu.parser.ToSourceConfig(),0)+"  右操作数类型="+rtF);
			}
			if(rtF!=null&&(NiuUuIRUtil.isRefType(ctx,rtF)||NiuUuIRUtil.structTypeNameOrNull(ctx,rtF)!=null)){
				// 左操作数不是引用（int 等）而右是引用：运算符重载只查左操作数的成员，
				// `1 + "a"` 的 int 没有 operator+ → 编译错误（右操作数的 operator 不作为候选）
				throw new RuntimeException(
						"[IR] 左操作数类型 "+(ltF!=null?normalizeTypeName(ltF):"未知")+" 参与运算符 "+op+" 时未在 AST Lowering 阶段降级（右操作数 "+normalizeTypeName(
								rtF)+" 的 operator 不作为候选；IR 不再做运算符重载解析）");
			}
		}
		// ============ B.5 + A2.15：struct 的 ==/!= 默认按内存逐字节比较 ============
		// 用户裁定：逐字节比；padding 用 0 填充（构造/分配处已清零）；引用字段也是 8 字节
		// 指针 → 相当于比指针。struct 自己定义了 operator== 时，Lowering 已改写成调用。
		if("==".equals(op)||"!=".equals(op)){
			String structType=NiuUuIRUtil.structComparableType(ctx,expr,block);
			if(structType!=null){
				return genStructCompare(ctx,NiuUuIRUtil.structAddressOf(ctx,expr.left,block),NiuUuIRUtil.structAddressOf(ctx,expr.right,block),structType,op,block);
			}
		}
		// ============ A1.5 拓宽推断：二元运算取两边较宽的类型 ============
		String lt=NiuUuIRUtil.inferTypeInBlock(ctx,expr.left,block);
		String rt=NiuUuIRUtil.inferTypeInBlock(ctx,expr.right,block);
		// FMA 融合（新指令集：a*b+c / c+a*b → 单条 FMA，替代 FMUL+FADD 两条；仅 float64）。
		// 在 genExpr(left/right) 之前识别，避免先发射出独立的 FMUL。
		if("+".equals(op)){
			BinaryExpr mul=null;
			ASTNode add=null;
			if(expr.left instanceof BinaryExpr){
				BinaryExpr le=(BinaryExpr)expr.left;
				if("*".equals(le.op)&&NiuUuIRUtil.isFloatType(ctx,normalizeTypeName(NiuUuIRUtil.inferTypeInBlock(ctx,le.left,block)))){
					mul=le;
					add=expr.right;
				}
			}
			if(mul==null&&expr.right instanceof BinaryExpr){
				BinaryExpr re=(BinaryExpr)expr.right;
				if("*".equals(re.op)&&NiuUuIRUtil.isFloatType(ctx,normalizeTypeName(NiuUuIRUtil.inferTypeInBlock(ctx,re.left,block)))){
					mul=re;
					add=expr.left;
				}
			}
			if(mul!=null&&("float64".equals(normalizeTypeName(lt))||"float64".equals(normalizeTypeName(rt)))){
				String a=genExpr(ctx,mul.left,block);
				String b=genExpr(ctx,mul.right,block);
				String c=genExpr(ctx,add,block);
				String at=NiuUuIRUtil.inferTypeInBlock(ctx,mul.left,block);
				if(at!=null&&!"float64".equals(normalizeTypeName(at))){
					a=NiuUuIRUtil.convertValue(ctx,a,at,"float64",block);
				}
				String bt=NiuUuIRUtil.inferTypeInBlock(ctx,mul.right,block);
				if(bt!=null&&!"float64".equals(normalizeTypeName(bt))){
					b=NiuUuIRUtil.convertValue(ctx,b,bt,"float64",block);
				}
				String ct=NiuUuIRUtil.inferTypeInBlock(ctx,add,block);
				if(ct!=null&&!"float64".equals(normalizeTypeName(ct))){
					c=NiuUuIRUtil.convertValue(ctx,c,ct,"float64",block);
				}
				String ft=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(ft,IRBinaryOp.FMA,a,b,c,IRType.F64));
				return ft;
			}
		}
		String left=genExpr(ctx,expr.left,block);
		String right=genExpr(ctx,expr.right,block);
		// ============ A1.6 拆箱：装箱类型参与算术/比较先取 value ============
		// （否则拿对象指针当整数算：`i + 1` 会读到垃圾地址并崩）
		// 注意：这里只读 value，不释放装箱对象 —— 它可能是借用的（局部变量/字段），
		// 释放时机仍由原有所有权规则决定（释放临时量需要单独核对 lastOwned 的语义）。
		// 例外：`boxed == null` / `boxed != null` 是**引用比较**，不能拆箱 ——
		// 否则 Integer(0) 被当成 value==0 → 误判为 null（安全拆箱 fallback 会走错分支）。
		boolean nullCompare=("==".equals(op)||"!=".equals(op))&&(NiuUuIRUtil.isNullNode(ctx,expr.left)||NiuUuIRUtil.isNullNode(ctx,expr.right));
		// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
		if(!nullCompare&&TypeTraits.isBoxed(ctx.dict,lt)&&RuntimeTypes.unboxedTypeOf(lt)!=null){
			left=NiuUuIRUtil.unboxValue(ctx,left,lt,block);
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			lt=RuntimeTypes.unboxedTypeOf(lt);
		}
		// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
		if(!nullCompare&&TypeTraits.isBoxed(ctx.dict,rt)&&RuntimeTypes.unboxedTypeOf(rt)!=null){
			right=NiuUuIRUtil.unboxValue(ctx,right,rt,block);
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			rt=RuntimeTypes.unboxedTypeOf(rt);
		}
		String common=yzrilyzr.mala.CodeUtil.numericWider(lt,rt);
		// 原始指针算术：T* + n / T* - n —— 偏移量按指针指向的元素宽度缩放
		// （byte* 宽度=1，行为不变；int*/struct* 等按元素尺寸，AOT 实例里 T 已知）
		if(("+".equals(op)||"-".equals(op))&&lt!=null&&lt.endsWith("*")){
			int es=NiuUuIRUtil.sizeOfTypeForWidth(ctx,lt.substring(0,lt.length()-1));
			if(es>1){
				String s=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(s,IRBinaryOp.MUL,right,"#"+es,IRType.I64));
				right=s;
			}
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		if(common!=null&&(NiuUuIRUtil.isFloatType(ctx,common)||NiuUuIRUtil.isFloatType(ctx,lt)||NiuUuIRUtil.isFloatType(ctx,rt))){
			// 浮点运算（含混合 int/float：先转成公共类型）
			left=NiuUuIRUtil.convertValue(ctx,left,lt,common,block);
			right=NiuUuIRUtil.convertValue(ctx,right,rt,common,block);
			// A1.5（IEEE 754 / 同 Java）：浮点相等**不能**用位模式比较 ——
			//   `0.0 == -0.0` 必须为 true，`NaN == NaN` 必须为 false。
			//   用 a==b ⇔ (a<=b) && (b<=a) 表达：+0/-0 两边都成立，NaN 两边都不成立。
			if("==".equals(op)||"!=".equals(op)){
				IRType ft=NiuUuIRUtil.irTypeOfName(ctx,common);
				String c1=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(c1,IRBinaryOp.CLE,left,right,ft));
				String c2=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(c2,IRBinaryOp.CLE,right,left,ft));
				String eq=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(eq,IRBinaryOp.AND,c1,c2,IRType.I64));
				if("==".equals(op)) return eq;
				String ne=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(ne,IRBinaryOp.XOR,eq,"#1",IRType.I64));
				return ne;
			}
			IRBinaryOp fop=switch(op){
				case "+" -> IRBinaryOp.FADD;
				case "-" -> IRBinaryOp.FSUB;
				case "*" -> IRBinaryOp.FMUL;
				case "/" -> IRBinaryOp.FDIV;
				case "<" -> IRBinaryOp.CLT;
				case "<=" -> IRBinaryOp.CLE;
				case ">" -> IRBinaryOp.CGT;
				case ">=" -> IRBinaryOp.CGE;
				default -> null;
			};
			if(fop==null){
				// % / 位运算对浮点无意义：按整数路径处理（显式 cast 才可用）
				block.emit(new IRAssign(tmp,NiuUuIRUtil.irBinaryOp(ctx,op),left,right,IRType.I64));
				return tmp;
			}
			block.emit(new IRAssign(tmp,fop,left,right,NiuUuIRUtil.irTypeOfName(ctx,common)));
			return tmp;
		}
		// 整型：窄类型操作数先拓宽到公共类型
		if(common!=null){
			left=NiuUuIRUtil.convertValue(ctx,left,lt,common,block);
			right=NiuUuIRUtil.convertValue(ctx,right,rt,common,block);
		}
		IRBinaryOp binOp=NiuUuIRUtil.irBinaryOp(ctx,op);
		block.emit(new IRAssign(tmp,binOp,left,right,NiuUuIRUtil.irTypeOf(ctx)));
		// ★ 2026-11-04 用户裁定：int 运算全程 64 位不回卷（IR 层不再 TRUNC I32，
		// VM 寄存器 64 位，低 32 位有效；只在存储到 int 字段/数组时按 4 字节截断）。
		// 删掉 A1.5 的 int32 回卷截断：fib 递归 n-1/n-2 不再有 I64→I32→I64 往返。
		// 注意：显式 cast<int32> 仍经 genCast 的 truncTo 截断（显式窄化语义保留）。
		return tmp;
	}

	public static String genLogicalBinary(NiuUuIRContext ctx,BinaryExpr expr,NiuUuIRCodeBlock block){
		// && : tmp=0; if(!left) goto END; tmp=right; END:
		// || : tmp=left; if(left) goto END; tmp=right; END:
		String left=genExpr(ctx,expr.left,block);
		String tmp=NiuUuIRUtil.newTemp(ctx);
		String labelA="L_log_"+NiuUuIRUtil.freshLabel(ctx);
		String labelEnd="L_loge_"+NiuUuIRUtil.freshLabel(ctx);
		if("&&".equals(expr.op)){
			block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,"#0",null,IRType.I64));
			block.emit(new IRConditionalJump(left,labelA,labelEnd));
			block.emit(new IRLabel(labelA));
			String right=genExpr(ctx,expr.right,block);
			block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,right,null,IRType.I64));
			block.emit(new IRJump(labelEnd));
			block.emit(new IRLabel(labelEnd));
		}
		else{
			block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,left,null,IRType.I64));
			block.emit(new IRConditionalJump(left,labelEnd,labelA));
			block.emit(new IRLabel(labelA));
			String right=genExpr(ctx,expr.right,block);
			block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,right,null,IRType.I64));
			block.emit(new IRLabel(labelEnd));
		}
		return tmp;
	}

	public static String genTernary(NiuUuIRContext ctx,TernaryExpr expr,NiuUuIRCodeBlock block){
		// 分支里的字符串字面量已由 AST Lowering 展开成 new String(rodata, UTF8)，
		// IR 不再判断"分支是不是字面量"（见 howtodo.md 架构红线）。
		String cond=genExpr(ctx,expr.condition,block);
		String labelTrue="L_t_"+NiuUuIRUtil.freshLabel(ctx);
		String labelFalse="L_f_"+NiuUuIRUtil.freshLabel(ctx);
		String labelEnd="L_te_"+NiuUuIRUtil.freshLabel(ctx);
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRConditionalJump(cond,labelTrue,labelFalse));
		block.emit(new IRLabel(labelTrue));
		String t=genExpr(ctx,expr.trueExpr,block);
		block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,t,null,IRType.I64));
		block.emit(new IRJump(labelEnd));
		block.emit(new IRLabel(labelFalse));
		String f=genExpr(ctx,expr.falseExpr,block);
		block.emit(new IRAssign(tmp,IRBinaryOp.MOVE,f,null,IRType.I64));
		block.emit(new IRLabel(labelEnd));
		return tmp;
	}

	public static void genStore(NiuUuIRContext ctx,ASTNode left,ASTNode right,String value,NiuUuIRCodeBlock block){
		genStore(ctx,left,right,value,block,false);
	}
	/**
	 * @param arcKillOldInserted ArcOwnership 已为本次赋值插入 `__arc_old_N` 杀旧：
	 *                           模板实例兜底只能补 retain，不能重复读旧/release。
	 */
	public static void genStore(NiuUuIRContext ctx,ASTNode left,ASTNode right,String value,
								NiuUuIRCodeBlock block,boolean arcKillOldInserted){
		// ★ ARC 重构：右值是否自有引用由静态分析判定（不依赖 lastOwned 状态）
		boolean owned=NiuUuIRUtil.isOwnedExpr(ctx,right);
		switch(left.getType()){
			case MEMBER_ACCESS -> {
				MemberAccessExpr ma=(MemberAccessExpr)left;
				// 静态字段写：System.out = ...（rw 段静态槽）
				if(ma.object.getType()==ASTType.IDENTIFIER){
					Identifier oid=(Identifier)ma.object;
					TypeSymbol sts=ctx.symbolTable.getType(oid.value);
					if(sts!=null){
						FieldSymbol sf=sts.staticFields.get(ma.member.value);
						if(sf!=null){
							if(sf.hasConstValue||sf.hasConstString){
								throw new RuntimeException("不能给静态常量赋值: "+sts.name+"."+ma.member.value);
							}
							// 静态字段也按左值类型装箱/拓宽（同实例字段，`Class.objField = 7`；
							// 只引用类型，数值字段保持原样避免误报显式窄化）
							if(sf.typeName!=null&&right!=null){
								String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
								if(it!=null&&!sf.typeName.equals(normalizeTypeName(it))){
									value=NiuUuIRUtil.adaptArg(ctx,value,it,sf.typeName,block,owned,null,null,"静态字段赋值 "+sts.name+"."+sf.name,true);
									// 装箱（原始类型 → 引用类型）产生新对象：所有权转移
									if(!owned&&CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,sf.typeName)) owned=true;
								}
							}
							// item A2.8：值语义 struct 静态字段整块拷贝（含 ARC），
							// 与顶层全局 struct 的 emitStructAssign 对齐
							String st=NiuUuIRUtil.structTypeNameOrNull(ctx,sf.typeName);
							// 函数指针统一表示：闭包临时量流入 fnptr 类型静态字段 → 堆装箱
							value=NiuUuIRUtil.boxClosureForFnPtr(ctx,sf.typeName,right,value,block);
							// 跨模块静态字段写：槽在定义模块 → 调它的 setter（见
							// emitStaticFieldAccessors）。形参按借用传（setter 内 retain），
							// 自有临时值必须在这里释放，否则每写一次漏一个引用计数。
							String[] sfSet=NiuUuIRUtil.externalStaticFieldAccessor(ctx,sts,sf,true);
							if(sfSet!=null){
								List<String> setArgs=new ArrayList<>();
								setArgs.add(value);
								block.emit(new IRCall(sts.name+"."+sf.name+"$set",sfSet[1],setArgs,null,IRType.VOID,sfSet[0]));
								// C-158：写槽的 retain 由 AST 插入（调用点）；装箱/出生值
								// +1 转交字段槽（setter 内不再 retain），无需释放。
								return;
							}
							if(st!=null){
								NiuUuIREmit.emitStructAssign(ctx,"@"+MangleUtil.mangleStaticField(sts.runtimeName(),sf.name),value,st,true,block);
							}
							else{
								block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"@"+MangleUtil.mangleStaticField(sts.runtimeName(),sf.name),value,
														  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,sf.typeName))));
							}
							return;
						}
					}
				}
				NiuUuIRUtil.requireMemberExists(ctx,ma,block,false);
				int offset=NiuUuIRResolve.resolveFieldOffset(ctx,ma,block);
				String ftype=NiuUuIRUtil.fieldTypeOf(ctx,ma,block);
				// struct 值语义的全局变量：成员写需要对象地址（@a）而不是读出的?
				if(ma.object.getType()==ASTType.IDENTIFIER){
					Identifier oid=(Identifier)ma.object;
					VariableSymbol sv=block.localSlots.containsKey(oid.value)?null:NiuUuIRResolve.resolveGlobalByName(ctx,oid);
					if(sv!=null){
						TypeSymbol vts=ctx.symbolTable.getType(sv.typeName);
						if(vts!=null&&vts.isStruct){
							// 字段本身是值语义 struct 时也要整块拷贝（同 arcFieldAssign 的理由）
							String st=NiuUuIRUtil.structTypeNameOrNull(ctx,ftype);
							if(st!=null){
								NiuUuIREmit.emitStructAssign(ctx,"@"+sv.name+"+"+offset,value,st,true,block);
							}
							else{
								block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"@"+sv.name+"+"+offset,value,
														  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,ftype))));
							}
							return;
						}
					}
				}
				String obj=genExpr(ctx,ma.object,block);
				// 显式赋值装箱/拓宽（同 emitFieldDefaults / 变量初始化）：
				// `b.v = 7`（字段 Object）不按左值类型装箱 → STORE 8 字节原始 int
				// 当引用 → 运行期崩（读字段时把 int 当指针）。
				// 只对引用类型字段做适配（数值字段保持原样，避免误报显式窄化）。
				if(ftype!=null&&right!=null){
					String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
					if(it!=null&&!ftype.equals(normalizeTypeName(it))){
						value=NiuUuIRUtil.adaptArg(ctx,value,it,ftype,block,owned,null,null,"字段赋值 "+ftype,true);
						// 装箱（原始类型 → 引用类型）产生新对象：所有权转移
						if(!owned&&CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,ftype)) owned=true;
					}
				}
				// 函数指针统一表示：闭包临时量流入 fnptr 类型字段 → 堆装箱
				value=NiuUuIRUtil.boxClosureForFnPtr(ctx,ftype,right,value,block);
				// C-158：用户字段赋值语句的 ARC 由 AST 插入，这里只做机械写入
				NiuUuIRUtil.storeFieldNoArc(ctx,block,NiuUuIRUtil.addrPlus(ctx,obj,offset,block),ftype,value);
			}
			case SUBSCRIPT_EXPR -> {
				SubscriptExpr se=(SubscriptExpr)left;
				// 类/结构体的 `v[i] = x` 走 operator[]：Lowering 后左值已经是
				// `*(v.operator[](i))`，genStore 看到的是解引用而不是下标。
				// 这里还见到「非指针目标的下标赋值」= Lowering 漏了 → 硬错：
				// 静默按「对象指针 + idx*8」裸写会直接踩坏对象头/字段。
				{
					String lt=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,se.array,block);
					if(lt!=null&&!NiuUuIRUtil.isPointerSubscriptType(ctx,lt)){
						throw new RuntimeException("[IR] 下标赋值目标 "+lt+" 未在 AST Lowering 阶段降级为 operator[] 调用"+"（IR 不再做运算符重载解析）"+NiuUuIRUtil.where(ctx));
					}
				}
				String arr=genExpr(ctx,se.array,block);
				String idx=genExpr(ctx,se.index,block);
				String arrType=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,se.array,block);
				// Array<T> 对象：数据在 arr 字段
				String data=arr;
				if(NiuUuIRUtil.isGenericTypeName(ctx,arrType)){
					int off=NiuUuIRUtil.arrayDataFieldOffset(ctx,arrType);
					String tmpData=NiuUuIRUtil.newTemp(ctx);
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,arr+"+"+off,tmpData,IRType.I64));
					data=tmpData;
				}
				int elem=8;
				String elemType=null;
				if(arrType!=null){
					if(NiuUuIRUtil.isGenericTypeName(ctx,arrType)){
						elemType=NiuUuIRUtil.genericArg0(ctx,arrType);
						elem=NiuUuIRUtil.elemWidth(ctx,elemType);
					}
					else if(arrType.endsWith("*")){
						elemType=arrType.substring(0,arrType.length()-1);
						elem=NiuUuIRUtil.elemWidth(ctx,elemType);
					}
					else if(arrType.endsWith("[]")){
						// B.9/A2.16：栈上定长数组 var a:int[32]
						elemType=arrType.substring(0,arrType.length()-2);
						elem=NiuUuIRUtil.elemWidth(ctx,elemType);
					}
				}
				String tmp=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(tmp,IRBinaryOp.MUL,idx,"#"+elem,IRType.I64));
				String tmp3=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRAssign(tmp3,IRBinaryOp.ADD,data,tmp,IRType.I64));
				// 元素赋值装箱/拓宽（同字段赋值）：`arr[i] = 7`（Array<Object> 元素）
				// 不按元素类型装箱 → STORE 原始 int 当引用 → 运行期崩。
				// 只对引用类型元素做适配（数值/struct 元素保持原样直接存，
				// 否则 int8 元素写 int32 值会被误判显式窄化——std 内部合法窄化）。
				if(NiuUuIRUtil.isRefType(ctx,elemType)&&right!=null){
					String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
					if(it!=null&&!elemType.equals(it)){
						value=NiuUuIRUtil.adaptArg(ctx,value,it,elemType,block,owned,null,null,"数组元素赋值 "+elemType,true);
						// 装箱（原始类型 → 引用类型）产生新对象：所有权转移
						if(!owned&&CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,elemType)) owned=true;
					}
				}
				// 值语义 struct 元素：整块拷贝（同 arcFieldAssign 的理由）
				String est=elemType!=null?NiuUuIRUtil.structTypeNameOrNull(ctx,elemType):null;
				if(est!=null){
					NiuUuIREmit.emitStructAssign(ctx,tmp3,value,est,true,block);
				}
				else{
					// 函数指针统一表示：闭包临时量流入 fnptr 类型元素槽 → 堆装箱
					value=NiuUuIRUtil.boxClosureForFnPtr(ctx,elemType,right,value,block);
					// C-158：用户元素赋值语句的 ARC（retain 新值 + 读旧值释放）已由
					// NiuUuASTArcOwnership 在 AST 插入，这里只做机械 STORE。
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp3,value,NiuUuIRUtil.irTypeForWidth(ctx,elem)));
				}
			}
			case EXPR_UNARY -> {
				// 一元解引用作赋值目标：`*p = v`（p 是 T& 指针语义 / T*）。
				// 操作数的值就是目标地址；按元素类型宽度 + ARC 规则写入（arcFieldAssign 通吃
				// 基本类型宽度、引用类型 retain/release、值语义 struct 整块拷贝）。
				UnaryExpr ue=(UnaryExpr)left;
				if(!"*".equals(ue.op)){
					throw new RuntimeException("不支持的赋值目标: * 以外的单元表达式（"+ue.op+"）");
				}
				String refType=NiuUuIRUtil.derefOperandType(ctx,ue.operand,block);
				if(refType==null||!(refType.endsWith("&")||refType.endsWith("*"))){
					throw new RuntimeException(
							"一元 * 写回的地址必须是引用/指针类型（T&/T*），当前类型: "+refType+"："+left.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
				}
				String addr=genExpr(ctx,ue.operand,block);
				String base=normalizeTypeName(refType.substring(0,refType.length()-1));
				// 显式引用别名（var r: T&）的槽里已是地址，genExpr 直接给出地址，无需再取
				value=NiuUuIRUtil.boxClosureForFnPtr(ctx,base,right,value,block);
				// 用户代码 `*ptr = v`（含 Array<T> 元素赋值降级）的 retain 新值 +
				// 释放旧值已由 NiuUuASTArcOwnership 在 AST 插入（__arc_old_N），
				// 这里必须裸 STORE：再调用 arcFieldAssign 会重复 retain（新值 rc=2
				// 泄漏）并重复释放旧值（double-free，ArrayRefProbe 2 块泄漏）。
				// ★ 例外：IR 阶段才物化的模板实例，其模板本体里 T/E 未具体化 →
				//   S6.5 ArcOwnership 把引用槽判否，"借用复制 retain + 杀旧 release"全没插。
				//   实例类型已确定，这里补足完整赋值序列：读旧值 → retain 新值 → release 旧值。
				//   新槽旧值为 null，__rel$obj 判空安全（HashSet/ArrayList/LinkedList 的
				//   `elements[i]=e` / removeAt 左移都靠这条路径配对，否则泄漏或二次释放）。
				// ArcOwnership 若已在 AST 插过 ARC，右值会被换成 __arc_rhs_N 隐藏局部
				// （processAssign 的 stored=ident(rhn)）。此时不能再补，否则同一赋值出现
				// 两段 retain/release —— 多一份 retain（泄漏）+ 多一次 release（double-free）。
				boolean arcAlreadyInAst=right instanceof yzrilyzr.niuuu.parser.nodes.Identifier rid&&rid.value!=null&&rid.value.startsWith(
						"__arc_rhs_");
				if(ctx.templateInstanceDepth>0&&!owned&&NiuUuIRUtil.isRefType(ctx,base)&&!arcAlreadyInAst){
					if(arcKillOldInserted){
						// ArcOwnership 已插 __arc_old_N 读旧/杀旧（AST 单态化克隆里会出现
						// 「有杀旧、无 __arc_rhs_ retain」的半套 ARC）。这里只补 retain，
						// 绝不能再读旧/release —— 那会让旧元素被 release 两次。
						// store 先发，避免 CALL 破坏 caller-saved 的 addr/value。
						block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,IRType.I64));
						NiuUuIREmit.emitRetain(ctx,value,base,block);
					}
					else{
						String oldVal=NiuUuIRUtil.newTemp(ctx);
						block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,addr,oldVal,IRType.I64));
						// 先写入 + retain：addr/value 在使用完后才发 __rel$obj 调用，
						// 避免 CALL 破坏 caller-saved 临时寄存器导致 store 写到错误地址。
						block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,IRType.I64));
						NiuUuIREmit.emitRetain(ctx,value,base,block);
						block.emit(new yzrilyzr.niuuu.ir.inst.IRCall("__rel$obj","__rel$obj",java.util.Arrays.asList(oldVal),null,IRType.VOID));
					}
				}
				NiuUuIRUtil.storeFieldNoArc(ctx,block,addr,base,value);
			}
			case IDENTIFIER -> {
				Identifier id=(Identifier)left;
				// 0. 函数参数写回：参数操作数是栈帧槽 %pN（在 paramMap，不在 localSlots）。
				//    以前参数赋值不发射任何指令（storeToLocalSlot 的退化分支只改别名映射，
				//    而读又永远优先 paramMap → 参数值永不更新）→ 循环里 `b = ...` 无效 → 死循环。
				//    这里必须真正写回 %pN，后续读 %pN 才能拿到新值。
				String param=ctx.paramMap.get(id.value);
				if(param!=null){
					String pt=ctx.paramTypes.get(id.value);
					// 引用形参（T& 别名）：穿透写到被引用者（调用方的实参对象）
					if(pt!=null&&pt.endsWith("&")){
						NiuUuIRUtil.storeThroughRef(ctx,param,pt,value,owned,block);
						break;
					}
					// 形参赋值按声明类型适配（`u = boxed` 隐式拆箱等）
					if(pt!=null&&right!=null){
						String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
						if(it!=null&&!pt.equals(normalizeTypeName(it))){
							value=NiuUuIRUtil.adaptArg(ctx,value,it,pt,block,owned,null,null,"形参赋值 "+id.value,true);
							if(!owned&&yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,pt)) owned=true;
						}
					}
					// 函数指针统一表示：闭包临时量流入 fnptr 类型形参槽 → 堆装箱
					value=NiuUuIRUtil.boxClosureForFnPtr(ctx,pt,right,value,block);
					String pst=NiuUuIRUtil.structTypeNameOrNull(ctx,pt);
					if(pst!=null){
						// 值语义 struct 形参：%pN 是地址，整块拷贝
						NiuUuIREmit.emitStructAssign(ctx,param,value,pst,true,block);
					}
					else{
						// C-158：形参是借用槽（不持有引用），重新绑定无计数动作；
						// 旧 ARC 在这里 retain 新值但函数退出从不 release（泄漏 +1）
						block.emit(new IRAssign(param,IRBinaryOp.MOVE,value,null,IRType.I64));
					}
					break;
				}
				// 局部变量优先（内层遮蔽外层）：否则与全局同名的局部变?
				// 会被写进全局槽，跨函数共享导致乱?
				String local=block.localSlots.get(id.value);
				if(local!=null){
					String lt=block.localTypes.get(id.value);
					// 引用别名局部（var r: T&）：穿透写到被引用者
					if(lt!=null&&lt.endsWith("&")&&block.refAliasNames.contains(id.value)){
						NiuUuIRUtil.storeThroughRef(ctx,local,lt,value,owned,block);
						break;
					}
					// 局部变量普通赋值也要按声明类型适配（`u = boxed` 隐式拆箱等）
					if(lt!=null&&right!=null){
						String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
						if(it!=null&&!lt.equals(normalizeTypeName(it))){
							value=NiuUuIRUtil.adaptArg(ctx,value,it,lt,block,owned,null,null,"局部变量赋值 "+id.value,true);
							if(!owned&&yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,lt)) owned=true;
						}
					}
					// 函数指针统一表示：闭包临时量流入 fnptr 类型局部槽 → 堆装箱
					value=NiuUuIRUtil.boxClosureForFnPtr(ctx,lt,right,value,block,false);
					String st=NiuUuIRUtil.structTypeNameOrNull(ctx,lt);
					if(st!=null){
						// 值语义 struct 的**整块赋值** `b = a;`：
						// 以前落到 storeToLocalSlot → 一条 MOVE，把 a 的**地址**写进 b 的槽（不是拷贝），
						// 而帧内 struct 又不在对象生成器的 localSlots 里，那里会直接 NPE。
						NiuUuIREmit.emitStructAssign(ctx,local,value,st,true,block);
					}
					else{
						// C-158：局部赋值的 ARC（读旧值 + retain 借用 + release 旧值）
						// 已由 NiuUuASTArcOwnership 在 AST 插入
						NiuUuIRUtil.storeToLocalSlot(ctx,block,id,value);
					}
				}
				else{
					// 当前类的裸字?/ 静态字段优先于全局变量（同 genIdentifier 的顺序）
					boolean handled=false;
					if(ctx.currentOwnerType!=null){
						TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
						if(ts!=null&&ts.staticFields.containsKey(id.value)){
							FieldSymbol sf=ts.staticFields.get(id.value);
							if(NiuUuIRUtil.structTypeNameOrNull(ctx,sf.typeName)!=null){
								// 值语义 struct 静态字段整块拷贝（与 L3498 静态字段写对齐）
								NiuUuIREmit.emitStructAssign(ctx,"@"+MangleUtil.mangleStaticField(ts.runtimeName(),id.value),value,NiuUuIRUtil.structTypeNameOrNull(ctx,sf.typeName),
												 true,block);
								handled=true;
							}
							else{
								// 函数指针统一表示：闭包临时量流入 fnptr 类型静态字段 → 堆装箱
								value=NiuUuIRUtil.boxClosureForFnPtr(ctx,sf.typeName,right,value,block);
								// C-158：静态字段赋值 ARC 由 AST 插入（读旧值/retain/release）
								// 写宽度按字段类型（int 4 字节；STORE I64 大端写 8 字节时
								// 值落在最高 4 字节，int 读 4 字节会读到 0 —— StaticTest 实测）
								block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"@"+MangleUtil.mangleStaticField(ts.runtimeName(),id.value),value,
														  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,sf.typeName))));
								handled=true;
							}
						}
						else if(ts!=null&&ts.fields.containsKey(id.value)){
							FieldSymbol cf=ts.fields.get(id.value);
							int off=NiuUuIRUtil.fieldOffsetOf(ctx,ctx.currentOwnerType,id.value);
							String ft=cf.typeName;
							// 函数指针统一表示：闭包临时量流入 fnptr 类型字段 → 堆装箱
							value=NiuUuIRUtil.boxClosureForFnPtr(ctx,ft,right,value,block);
							// C-158：用户赋值语句（ctx.f = v）ARC 由 AST 插入
							NiuUuIRUtil.storeFieldNoArc(ctx,block,NiuUuIRUtil.thisOperand(ctx)+"+"+off,ft,value);
							handled=true;
						}
					}
					if(!handled){
						VariableSymbol gv=NiuUuIRResolve.resolveGlobalByName(ctx,id);
						if(gv!=null){
							// public 顶层全局跨模块：写定义模块的 setter
							if(gv.fromModule!=null&&!gv.fromModule.equals(ctx.symbolTable.getModuleName())){
								genExternalGlobalSet(ctx,gv,right,value,owned,block);
								return;
							}
							// 值语义 struct 全局：整块拷贝（`d = b` / 顶层构造初始化）。
							// 以前这里只发一条 8 字节 STORE，把源的**地址**写进首字段。
							String gst=NiuUuIRUtil.structTypeNameOrNull(ctx,gv.typeName);
							if(gst!=null){
								NiuUuIREmit.emitStructAssign(ctx,"@"+gv.name,value,gst,true,block);
								return;
							}
							// 全局赋值按声明类型适配（隐式拆箱/装箱/数值拓宽）。
							// 顶层 `var unboxed: int = boxed;` 降级成模块加载里的
							// `unboxed = boxed`；不 unbox 会把 Integer 指针低 32 位写进 int。
							if(gv.typeName!=null&&right!=null){
								String it=NiuUuIRUtil.inferTypeInBlock(ctx,right,block);
								if(it!=null&&!gv.typeName.equals(normalizeTypeName(it))){
									value=NiuUuIRUtil.adaptArg(ctx,value,it,gv.typeName,block,owned,null,null,"全局赋值 "+gv.name,true);
									if(!owned&&yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(it))&&NiuUuIRUtil.isRefType(ctx,gv.typeName)) owned=true;
								}
							}
							// 函数指针统一表示：闭包临时量流入 fnptr 类型全局槽 → 堆装箱
							value=NiuUuIRUtil.boxClosureForFnPtr(ctx,gv.typeName,right,value,block);
							// C-158：全局赋值 ARC 由 AST 插入（读旧值/retain/release）
							block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"@"+gv.name,value,IRType.I64));
						}
						else{
							NiuUuIRUtil.storeToLocalSlot(ctx,block,id,value);
						}
					}
				}
			}
			case FUNC_CALL -> {
				String addr=NiuUuIRUtil.lvalueAddressOf(ctx,left,block);
				if(addr==null){
					throw new RuntimeException("AST operator lowering target is not addressable T&: "+left.getType());
				}
				String lt=NiuUuIRUtil.inferTypeInBlock(ctx,left,block);
				String base=lt!=null&&lt.endsWith("&")?lt.substring(0,lt.length()-1):lt;
				if(NiuUuIRUtil.isRefType(ctx,base)){
					arcFieldAssign(ctx,block,addr,base,value,owned,false);
				}
				else{
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,base))));
				}
			}
			default -> throw new RuntimeException("不支持的赋值目标: "+left.getType());
		}
	}

	public static void arcFieldAssign(NiuUuIRContext ctx,NiuUuIRCodeBlock block,String fieldAddr,String fieldType,String value,boolean owned,boolean skipOldRelease){
		// 值语义 struct 字段：必须**整块拷贝**。
		// 以前这里落到下面那条 STORE，宽度 sizeOfTypeForWidth(struct 类型名) 会退化成 8，
		// 于是把**源 struct 的地址**写进字段的前 8 字节 —— 既不是 memcpy 也不是逐字段，引用字段也没有 ARC。
		String st=NiuUuIRUtil.structTypeNameOrNull(ctx,fieldType);
		if(st!=null){
			NiuUuIREmit.emitStructAssign(ctx,fieldAddr,value,st,true,block);
			return;
		}
		if(NiuUuIRUtil.isRefType(ctx,fieldType)){
			// C-158：用户赋值语句（obj.f = v）的 retain/release 由 NiuUuASTArcOwnership
			// 在 AST 插入（读旧值 → 写槽 → 先保新后杀旧）。本方法剩下的 ARC 只服务
			// **编译器合成路径**（字段默认值 / 构造初始化列表 / clone 浅拷贝）。
			// owned=true 的值（如装箱常量 7 → new Integer(7)）本身已带 +1 所有权，
			// 写槽是直接转交，不能再 retain —— 否则强计数 2，字段析构只 release 一次 →
			// 泄漏且 vm_test_assert(*__niuuu_strong_ref(...)) 拿到 2 而非 1（FAR25）。
			if(!owned) NiuUuIREmit.emitRetain(ctx,value,fieldType,block);
			if(!skipOldRelease){
				String old=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,fieldAddr,old,IRType.I64));
				NiuUuIREmit.emitRelease(ctx,old,fieldType,block);
			}
		}
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,fieldAddr,value,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,fieldType))));
	}

	public static String genMemberRead(NiuUuIRContext ctx,MemberAccessExpr ma,NiuUuIRCodeBlock block){
		boolean callTarget=ma!=null&&ma.parent instanceof FunctionCall fc&&fc.callee==ma;
		NiuUuIRUtil.requireMemberExists(ctx,ma,block,callTarget);
		// 静态成员访问：MyClass.STATIC_CONST / MyEnum.MEMBER ?直接取声明?
		assert ma!=null;
		if(ma.object.getType()==ASTType.IDENTIFIER){
			Identifier objId=(Identifier)ma.object;
			TypeSymbol ts=ctx.symbolTable.getType(objId.value);
			if(ts!=null){
				// A1.8/B.19：方法指针 Type.method —— 未绑定形式，第一个实参就是接收者
				// （"方法指针就是函数指针，只不过第一个参数默认是当前类型"）。
				FunctionSymbol mf=ma.member!=null?NiuUuIRUtil.findMethodByName(ctx,ts,ma.member.value):null;
				if(mf!=null&&mf.name!=null) return "&c:"+mf.name;
				assert ma.member!=null;
				FieldSymbol sf=ts.staticFields.get(ma.member.value);
				if(sf!=null){
					// 跨模块静态字段读：槽在**定义模块**的 rw 段，本模块没有自己的槽
					// → 调定义模块的 getter（见 emitStaticFieldAccessors 的说明）
					String[] sfAcc=NiuUuIRUtil.externalStaticFieldAccessor(ctx,ts,sf,false);
					if(sfAcc!=null){
						String accVal=NiuUuIRUtil.newTemp(ctx);
						block.emit(new IRCall(ts.name+"."+sf.name,sfAcc[1],new ArrayList<>(),accVal,IRType.I64,sfAcc[0]));
						return accVal;
					}
					// item A2.8：值语义 struct 静态字段的操作数就是地址（同全局 struct 的 @name 语义）
					if(NiuUuIRUtil.structTypeNameOrNull(ctx,sf.typeName)!=null){
						return "@"+MangleUtil.mangleStaticField(ts.runtimeName(),sf.name);
					}
					// enum String 成员：rodata string_t ?构?String 对象（null 成员 = 空引用）
					if(sf.hasConstString){
						if(sf.constStringValue==null) return "#0";
						return genStringConstruct(ctx,sf.constStringValue,block);
					}
					// enum 成员 / 静态常量：编译期已填充的??rodata 常量
					// （right 必须是字面量，S1 已算?constValue；值统一?rodata 段）
					if(sf.hasConstValue){
						return "&v:"+sf.constValue;
					}
					// 兜底：decl 里的字面?
					ASTNode decl=sf.declaration;
					if(decl!=null&&decl.getType()==ASTType.LITERAL_NUMBER){
						try{
							return "&v:"+yzrilyzr.mala.CodeUtil.literalBits(((NumberLiteral)decl).value);
						}catch(NumberFormatException e){
							throw new RuntimeException("[IR] 静态字段 "+sf.name+" 的字面量无法解析："+((NumberLiteral)decl).value,e);
						}
					}
					if(decl!=null&&decl.getType()==ASTType.VALUE_NULL){
						return "&v:0";
					}
					// 普通静态字段：rw 段槽位（和顶层全局变量一样）
					// item A2.8 修复：读宽度按字段类型（int 读 4 字节，否则 8 字节 LOAD
					// 把相邻槽残留一起读进值，如 tag 旁的数据污染 int 读数）
					String tmp=NiuUuIRUtil.newTemp(ctx);
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+MangleUtil.mangleStaticField(ts.runtimeName(),sf.name),tmp,
											  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,sf.typeName))));
					return tmp;
				}
			}
		}
		String obj;
		// struct 值语义的全局变量：成员读需要对象地址（@a）而不是读出的?
		// 注意：同名局部变量优先（否则跨文件的同名全局会串号）
		if(ma.object.getType()==ASTType.IDENTIFIER){
			Identifier oid=(Identifier)ma.object;
			VariableSymbol sv=block.localSlots.containsKey(oid.value)?null:NiuUuIRResolve.resolveGlobalByName(ctx,oid);
			if(sv!=null){
				TypeSymbol vts=ctx.symbolTable.getType(sv.typeName);
				if(vts!=null&&vts.isStruct){
					int offset=NiuUuIRResolve.resolveFieldOffset(ctx,ma,block);
					// 字段本身是 struct：返回字段**地址**（同下面的通用分支）
					if(NiuUuIRUtil.structTypeNameOrNull(ctx,NiuUuIRUtil.fieldTypeOf(ctx,ma,block))!=null){
						return NiuUuIRUtil.flatAddr(ctx,"@"+sv.name+"+"+offset,block);
					}
					String tmp=NiuUuIRUtil.newTemp(ctx);
					block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,"@"+sv.name+"+"+offset,tmp,
											  NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,NiuUuIRUtil.fieldTypeOf(ctx,ma,block)))));
					return tmp;
				}
			}
		}
		obj=genExpr(ctx,ma.object,block);
		int offset=NiuUuIRResolve.resolveFieldOffset(ctx,ma,block);
		// 值语义 struct 字段：它的"值"就是**字段的地址**（约定：struct 操作数即地址）。
		// 以前这里一律 LOAD 8 字节，于是 `b = obj.inner;` 拿到的是字段的前 8 字节而不是地址。
		String ftn=NiuUuIRUtil.fieldTypeOf(ctx,ma,block);
		if(NiuUuIRUtil.structTypeNameOrNull(ctx,ftn)!=null){
			return NiuUuIRUtil.flatAddr(ctx,NiuUuIRUtil.addrPlus(ctx,obj,offset,block),block);
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,NiuUuIRUtil.addrPlus(ctx,obj,offset,block),tmp,NiuUuIRUtil.irTypeForWidth(ctx,NiuUuIRUtil.sizeOfTypeForWidth(ctx,ftn))));
		// obj 若是自有表达式（new / 返回引用的调用）且被本次字段读取消费 → 就地释放：
		// 否则没人再释放它 → retain 白加、strong_ref 多 1 → alive()/get() 误判（WeakRefTest 触发）。
		if(NiuUuIRUtil.isOwnedExpr(ctx,ma.object)){
			NiuUuIREmit.emitRelease(ctx,obj,NiuUuIRUtil.inferArgType(ctx,ma.object),block);
		}
		return tmp;
	}

	public static String genSubscript(NiuUuIRContext ctx,SubscriptExpr se,NiuUuIRCodeBlock block){
		String arr=genExpr(ctx,se.array,block);
		String idx=genExpr(ctx,se.index,block);
		String arrType=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,se.array,block);
		// 只有**原始指针**（`T*`）与栈上定长数组（`T[]`）的 `[]` 是内建快路径（不做边界检查）。
		// `Array<T>` / 自定义类的 `[]` 是成员 operator[]，AST Lowering 必须已经把它改成
		// `*(x.operator[](i))`；这里再见到就是漏降级 → 硬错（IR 不再做运算符重载解析）。
		if(arrType!=null&&!NiuUuIRUtil.isPointerSubscriptType(ctx,arrType)){
			throw new RuntimeException("[IR] 下标 "+arrType+" 未在 AST Lowering 阶段降级为 operator[] 调用（IR 不再做运算符重载解析）"+NiuUuIRUtil.where(ctx)+" 表达式："+se.toSource(
					new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
		}
		// 指针/栈数组的元素基址就是它自己（`T*` 已指向首元素，`T[]` 是栈上一整块）
		// 元素宽度：byte=1、short/char=2、其余 8（值语义 struct 则是它自己的布局大小）
		String elemType=null;
		int elem=8;
		if(arrType!=null){
			if(arrType.endsWith("*")){
				elemType=arrType.substring(0,arrType.length()-1);
			}
			else if(arrType.endsWith("[]")){
				// B.9/A2.16：栈上定长数组 var a:int[32]（typeNameOf 记为 int[]）
				elemType=arrType.substring(0,arrType.length()-2);
			}
			if(elemType!=null) elem=NiuUuIRUtil.elemWidth(ctx,elemType);
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(tmp,IRBinaryOp.MUL,idx,"#"+elem,IRType.I64));
		String tmp2=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(tmp2,IRBinaryOp.ADD,arr,tmp,IRType.I64));
		// 值语义 struct 元素：它的"值"就是**元素地址**（约定：struct 操作数即地址）。
		// 以前这里一律 LOAD 8 字节，读到的是元素的前 8 字节。
		if(elemType!=null&&NiuUuIRUtil.structTypeNameOrNull(ctx,elemType)!=null) return tmp2;
		String tmp3=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,tmp2,tmp3,NiuUuIRUtil.irTypeForWidth(ctx,elem)));
		return tmp3;
	}

	public static String genIsTriviallyCopyable(NiuUuIRContext ctx,FunctionCall fc){
		String t=NiuUuIRUtil.templateArgTypeName(ctx,fc);
		return TypeTraits.isTriviallyCopyable(ctx.symbolTable,t)?"#1":"#0";
	}

	public static String genTempNotNull(NiuUuIRContext ctx,String val,NiuUuIRCodeBlock block){
		String c=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(c,IRBinaryOp.CNE,val,"#0",IRType.I64));
		return c;
	}

	public static String genSizeof(NiuUuIRContext ctx,FunctionCall fc){
		String t=NiuUuIRUtil.templateArgTypeName(ctx,fc);
		return "#"+NiuUuIRUtil.sizeOfTypeForWidth(ctx,t);
	}

	public static String genStackAllocate(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		ASTNode sizeArg=(fc.args!=null&&!fc.args.args.isEmpty())?fc.args.args.get(0):null;
		Long bytes=NiuUuIRUtil.constByteCount(ctx,sizeArg);
		if(bytes==null||bytes<=0){
			throw new RuntimeException("[IR] __niuuu_stack_allocate 的字节数必须是正的编译期常量（"+"栈帧大小在 enter 时固定）");
		}
		// C-157：dest 必须是**帧槽名**（非 %t 前缀），codegen 把非临时 IRAlloc 预留进
		// 栈帧（frameStructs，enter 时一次性腾出）——用 newTemp() 会被当成普通堆
		// 分配发 VM_MEM_ALLOCATE，栈数组反而在堆上且永不释放（Files.read 每调
		// 一次漏 1024+16 字节）。帧内 struct（emitStructLocalDecl）同款机制。
		String ptr=NiuUuIRUtil.localSlotName(ctx,block,"__sa_alloc_"+NiuUuIRUtil.freshLabel(ctx));
		block.emit(new IRAlloc(ptr,"#"+bytes,IRType.PTR));
		// VM 栈帧是 0xcc 毒值：栈上数组按语言规范默认 0 填充
		int off=0;
		int total=bytes.intValue();
		for(;off+8<=total;off+=8){
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,ptr+"+"+off,"#0",IRType.I64));
		}
		while(off<total){
			int w=total-off;
			if(w>4) w=4;
			else if(w>2) w=2;
			else if(w>1) w=1;
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,ptr+"+"+off,"#0",NiuUuIRUtil.irTypeForWidth(ctx,w)));
			off+=w;
		}
		return ptr;
	}

	public static String genMemoryCopy(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block,boolean move){
		List<String> a=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode x: fc.args.args) a.add(genExpr(ctx,x,block));
		}
		if(a.size()<3){
			// #12：内建参数不足 = 调用错误（标准库调用点固定），硬错误不再静默忽略
			throw new RuntimeException("[IR] __niuuu_memory_copy 参数不足");
		}
		block.emit(new IRMemCopy(a.get(0),a.get(1),a.get(2),move));
		return "#0";
	}

	public static String genMemorySet(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		List<String> a=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode x: fc.args.args) a.add(genExpr(ctx,x,block));
		}
		if(a.size()<3){
			throw new RuntimeException("[IR] __niuuu_memory_set 参数不足（需要 addr, value, len）");
		}
		String size=a.get(2);
		// spec: len:int（32 位）。VM_MEMORY_SET 把 rt 当 64 位长度读，I32 实参的
		// 高位若未定义会变成巨大长度 → 越界写。先把窄整型扩展成 I64 再发射。
		ASTNode sizeExpr=fc.args.args.get(2);
		String st=NiuUuIRUtil.inferTypeInBlock(ctx,sizeExpr,block);
		if(st!=null){
			String n=normalizeTypeName(st);
			IRType srcType=null;
			if("int8".equals(n)||"uint8".equals(n)||"byte".equals(n)) srcType=IRType.I8;
			else if("int16".equals(n)||"uint16".equals(n)||"char".equals(n)) srcType=IRType.I16;
			else if("int32".equals(n)||"uint32".equals(n)||"short".equals(n)) srcType=IRType.I32;
			if(srcType!=null){
				String ext=NiuUuIRUtil.newTemp(ctx);
				// SEXT 的 type 是**源宽度**（convertVmi 约定），VM 转换指令把寄存器
				// 里已按源宽度归一的值符号扩展到 64 位，消除高位残留。
				block.emit(new IRAssign(ext,IRBinaryOp.SEXT,size,null,srcType));
				size=ext;
			}
		}
		block.emit(new IRMemSet(a.get(0),a.get(1),size));
		return "#0";
	}

	public static String genObjectClone(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		List<String> a=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode x: fc.args.args) a.add(genExpr(ctx,x,block));
		}
		if(a.size()<1){
			// #12：内建参数不足 = 调用错误，硬错误不再静默忽略
			throw new RuntimeException("[IR] __niuuu_object_clone 参数不足");
		}
		String src=a.get(0);
		String tn=null;
		if(fc.args!=null&&fc.args.args.get(0)!=null){
			tn=NiuUuIRResolve.resolverArgType(ctx,fc.args.args.get(0),block);
		}
		TypeSymbol ts=tn!=null?ctx.symbolTable.getType(normalizeTypeName(tn)):null;
		String tmp=NiuUuIRUtil.newTemp(ctx);
		String meta=NiuUuIRUtil.newTemp(ctx);
		// 对象头 +16 → ClassMeta；ClassMeta +16 → instance_size（运行时实际大小，含头）
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,src+"+16",meta,IRType.I64));
		String size="%l_clone_sz_"+NiuUuIRUtil.freshLabel(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,meta+"+16",size,IRType.I64));
		block.emit(new IRAlloc(tmp,size,IRType.PTR));
		// 整块拷贝（含头），然后重置计数：strong_ref=1、weak_ref=0、class_meta 沿用（同类型）
		block.emit(new IRMemCopy(tmp,src,size,false));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+0","#1",IRType.I64));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+8","#0",IRType.I64));
		// 引用字段 retain：副本持有与本体相同的引用 → 各 retain 一份（浅拷贝语义）
		if(ts!=null){
			for(Map.Entry<String,FieldSymbol> e: ts.fields.entrySet()){
				FieldSymbol f=e.getValue();
				if(f==null||f.offset<24||f.typeName==null) continue;
				String ft=normalizeTypeName((f.typeName));
				if(!NiuUuIRUtil.isRefType(ctx,ft)) continue;
				String fv=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,tmp+"+"+f.offset,fv,IRType.I64));
				NiuUuIREmit.emitRetain(ctx,fv,ft,block);
			}
		}
		// new 数组对象自带 +1（isOwnedExpr EXPR_NEW 静态判定）
		return tmp;
	}

	public static String genAtomicAdd(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		if(fc.args==null||fc.args.args.size()!=2){
			throw new RuntimeException("[IR] __niuuu_atomic_add 需要 2 个参数");
		}
		String addr=genExpr(ctx,fc.args.args.get(0),block);
		String delta=genExpr(ctx,fc.args.args.get(1),block);
		String old=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAtomicAdd(old,addr,delta));
		return old;
	}

	public static String genFunctionCall(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		// C-153：构造节点（__c153$ctor）只在 genNew 的 initNodes 循环里发射，
		// 且必须走 emitNewConstructorCall（参数求值依赖 IRCodeBlock 状态）。
		// 这里若再遇到它说明有降级路径遗漏 —— fail-closed，禁止用通用 genExpr
		// 处理构造实参（会把数组字面量 lit 递归生成 Array 对象 → 字段存错指针）。
		if(fc.callee instanceof Identifier cid&&cid.value!=null&&cid.value.startsWith("__c153$ctor"))
			throw new IllegalStateException("C-153: __c153$ctor 逸出 genNew.initNodes，构造降级路径不完整");
		// C-153：delete/delete[] 已去糖成带符号的普通 FUNC_CALL；IR 只复用
		// emitFreeGuarded 的 null 守卫 + 静态释放器调用，不再认识 DELETE_STMT。
		if(fc.c153DeallocatorCall){
			if(fc.args==null||fc.args.args.size()!=1){
				throw new IllegalStateException("C-153: 释放调用参数不合法");
			}
			String ptr=genExpr(ctx,fc.args.args.get(0),block);
			Symbol dealloc=fc.callee instanceof Identifier cid?cid.resolvedSymbol:null;
			NiuUuIREmit.emitFreeGuarded(ctx,ptr,block,dealloc);
			return "#0";
		}
		// C-153：AST 已把 new / T(args) 统一去糖成普通构造 FUNC_CALL。
		if(fc.c153ConstructorCall) return genC153Construct(ctx,fc,block);
		// __niuuu_* 编译器内建（malabehavior 内建章节）：编译期常量替换
		if(fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER){
			String cname=((Identifier)fc.callee).value;
			// 新指令集内置浮点函数：sqrt/abs/floor/ceil/trunc/min/max → 直接生成
			// VM 浮点指令（SQRT/ABS/ROUND_*/MIN/MAX），跳过 Mala 函数体（纯函数，语义一致）。
			if(cname!=null&&fc.args!=null){
				String bi=NiuUuIRUtil.tryBuiltinFloatOp(ctx,cname,fc.args.args,block);
				if(bi!=null) return bi;
			}
			if("__niuuu_is_trivially_copyable".equals(cname)){
				return genIsTriviallyCopyable(ctx,fc);
			}
			if("__niuuu_current_source_name".equals(cname)){
				throw new RuntimeException("[IR] __niuuu_current_source_name 应在 AST Lowering 展开为 new String(源文件名, UTF8)，不应留到 IR");
			}
			if("__niuuu_sizeof".equals(cname)){
				return genSizeof(ctx,fc);
			}
			if("__niuuu_stack_allocate".equals(cname)){
				return genStackAllocate(ctx,fc,block);
			}
			// IR_EMIT 内建：符号表标签优先，名字匹配只作未注册路径的兜底。
			// 命中后直接发射 VM 原生指令，绝不高层解释 ARC / 对象布局 / 析构。
			FunctionSymbol intrinsic=ctx.symbolTable.getIntrinsic(cname);
			boolean irEmit=intrinsic!=null&&intrinsic.isIrEmitIntrinsic()||cname.startsWith("__niuuu_memory_")||cname.startsWith(
					"__niuuu_atomic_")||"__niuuu_destroy_struct".equals(cname);
			if(irEmit){
				switch(Objects.requireNonNull(cname)){
					case "__niuuu_memory_copy","__niuuu_memory_move":
						return genMemoryCopy(ctx,fc,block,"__niuuu_memory_move".equals(cname));
					case "__niuuu_memory_set":
						return genMemorySet(ctx,fc,block);
					case "__niuuu_memory_allocate":{
						if(fc.args==null||fc.args.args.size()!=1) throw new RuntimeException("[IR] __niuuu_memory_allocate 需要 1 个参数");
						String dest=NiuUuIRUtil.newTemp(ctx);
						block.emit(new IRAlloc(dest,genExpr(ctx,fc.args.args.get(0),block),IRType.PTR));
						return dest;
					}
					case "__niuuu_memory_free":{
						if(fc.args==null||fc.args.args.size()!=1) throw new RuntimeException("[IR] __niuuu_memory_free 需要 1 个参数");
						block.emit(new IRFree(genExpr(ctx,fc.args.args.get(0),block)));
						return "#0";
					}
					case "__niuuu_set_uncaught_handler":{
						if(fc.args==null||fc.args.args.size()!=1) throw new RuntimeException("[IR] __niuuu_set_uncaught_handler 需要 1 个参数");
						String fn=genExpr(ctx,fc.args.args.get(0),block);
						String stored=fn;
						// 生成一个有正常栈帧的 wrapper：调用用户 handler，然后 release 异常对象。
						// trap_dispatch 在 trap 上下文中没有有效栈帧，直接 CALL __rel$obj 会破坏栈
						// 并递归 fault；wrapper 是普通函数，codegen 会为它生成 ENTER/LEAVE 栈帧。
						if(fn!=null&&fn.startsWith("&c:")){
							String callee=fn.substring(3);
							String wlabel="__niuuu_uncaught_wrapper_"+NiuUuIRUtil.freshLabel(ctx);
							NiuUuIRCodeBlock wb=new NiuUuIRCodeBlock();
		wb.srcCtx=ctx.srcPosCtx;
							wb.functionName=wlabel;
							wb.irInstructions.add(new yzrilyzr.niuuu.ir.inst.IRCall(callee,callee,java.util.Arrays.asList("%p0"),null,IRType.VOID));
							wb.irInstructions.add(
									new yzrilyzr.niuuu.ir.inst.IRCall("__rel$obj","__rel$obj",java.util.Arrays.asList("%p0"),null,IRType.VOID));
							wb.irInstructions.add(new yzrilyzr.niuuu.ir.inst.IRReturn(null));
							ctx.irObject.codes.put(wlabel,wb);
							stored="&c:"+wlabel;
						}
						block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"@"+NiuUuIRContext.UNCAUGHT_HANDLER_GLOBAL,stored,IRType.I64));
						return "#0";
					}
					case "__niuuu_atomic_add":
						return genAtomicAdd(ctx,fc,block);
					case "__niuuu_destroy_struct":{
						// 统一生命周期回调：AST 按类型分派，struct 槽析构生成此调用；
						// IR 只机械展开 <destroy> + 引用字段释放，不做类型/语义判断。
						if(fc.args==null||fc.args.args.size()!=2) throw new RuntimeException("[IR] __niuuu_destroy_struct 需要 2 个参数(slot, 类型名)");
						String slot=genExpr(ctx,fc.args.args.get(0),block);
						ASTNode tnArg=fc.args.args.get(1);
						String typeName=tnArg instanceof StringLiteral sl?sl.value:tnArg instanceof Identifier id?id.value:null;
						if(typeName==null) throw new RuntimeException("[IR] __niuuu_destroy_struct 类型名无法解析");
						NiuUuIREmit.emitStructDestroy(ctx,slot,typeName,block);
						return null;
					}
					case "__niuuu_retain":{
						// C-158：ARC 规则 1 的 IR_EMIT 内建（NiuUuASTArcOwnership 插入）。
						// 判空 + atomic_add(val+0, 1) —— emitRetain 的指令序列原样保留。
						if(fc.args==null||fc.args.args.size()!=1) throw new RuntimeException("[IR] __niuuu_retain 需要 1 个参数");
						String rv=genExpr(ctx,fc.args.args.get(0),block);
						// 自定义 std 下 Object 不叫 "Object"，必须走字典；硬编码会让
						// isRefType("Object") 判否 → retain 被跳过 → 提前释放/悬垂。
						NiuUuIREmit.emitRetain(ctx,rv,NiuUuIRUtil.stdObject(ctx),block);
						return "#0";
					}
					default:
						throw new RuntimeException("[IR] IR_EMIT 内建未实现: "+cname);
				}
			}
			if("__niuuu_object_clone".equals(cname)){
				return genObjectClone(ctx,fc,block);
			}
			// __niuuu_release / __niuuu_weak_ref / __niuuu_weak_release
			// 已在 ARC AST Lowering 阶段拆成普通指针加法 / 原子操作 / __rel$obj 调用。
			// 留到 IR 就是 lowering 漏，fail-closed：不再提供任何高层内建兜底。
		}
		assert fc.callee!=null;
		if(fc.callee.getType()==ASTType.MEMBER_ACCESS){
			// item 20/A1.8：`obj.fp(args)` —— 成员是**函数指针字段**（不是方法）时走间接调用。
			// 以前这里直接进 genMethodCall，找不到同名方法就静默降级成常量 0，
			// 表现为"闭包/回调字段调用无声地不生效"。
			MemberAccessExpr fpma=(MemberAccessExpr)fc.callee;
			String fpOwner=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,fpma.object,block);
			// 函数指针别名变量（`var c: CallableWithResult = ...; c()`）被 lowering
			// 改写成 `c.__fn(...)`；接收者是别名函数类型，字段表里没有 __fn，
			// 必须按块内局部类型判定为函数指针调用。
			if(NiuUuIRUtil.isFunctionPointerFieldCall(ctx,fpma)||(NiuUuIRUtil.isFunctionPointerTypeName(ctx,fpOwner))){
				return genFuncPtrCall(ctx,fc,block);
			}
			return genMethodCall(ctx,(MemberAccessExpr)fc.callee,fc,block);
		}
		// 构造委?this(...)：调用当前类的另一个构造函数，this 沿用 %p0
		// （malabehavior B.2：`this(Array<byte>.wrap_ref(...), encoding);`?
		if(fc.callee.getType()==ASTType.VALUE_THIS){
			if(ctx.currentOwnerType==null){
				throw new RuntimeException("this(...) 只能出现在构造函数里");
			}
			TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
			List<String> cargTypes=new ArrayList<>();
			if(fc.args!=null){
				for(ASTNode a: fc.args.args) cargTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
			}
			FunctionSymbol ctor=ts!=null?NiuUuIRResolve.resolveStructCtor(ctx,ts,cargTypes,cargTypes.size()):null;
			// 默认参数值（C-33）：构造委托同样按调用点补齐缺省实参
			if(ctor!=null) NiuUuIRUtil.fillDefaultArgs(ctx,ctor,fc.args,NiuUuIRUtil.where(ctx));
			int packVa=NiuUuIRUtil.varArgPackIndex(ctx,ctor,cargTypes);
			List<String> cargs=new ArrayList<>();
			List<String> packOwnedVals=new ArrayList<>();
			List<String> packOwnedTypes=new ArrayList<>();
			cargs.add("%p0");
			if(fc.args!=null){
				int ai=0;
				for(ASTNode a: fc.args.args){
					if(packVa>=0&&ai>=packVa){
						cargs.add(genVarArgArray(ctx,ctor,fc.args,packVa,packOwnedVals,packOwnedTypes));
						break;
					}
					ai++;
					cargs.add(genExpr(ctx,a,block));
				}
			}
			if(ctor!=null&&packVa>=0&&cargs.size()==1+packVa){
				cargs.add(genVarArgArray(ctx,ctor,fc.args,packVa,packOwnedVals,packOwnedTypes));
			}
			if(ctor!=null){
				block.emit(new IRCall(ts.name,ctor.name,cargs,null,IRType.VOID));
				NiuUuIRARC.arcReleaseTemps(ctx,packOwnedVals,packOwnedTypes,block);
			}
			else{
				// #12：构造委托解析不到 = 语义错误（S1 应已校验），硬错误不再静默降级
				throw new RuntimeException("[IR] 无法解析构造委托 this(...)，参数类型不匹配（"+(ts!=null?ts.name:ctx.currentOwnerType)+"）");
			}
			return "#0";
		}
		String calleeName=null;
		if(fc.callee.getType()==ASTType.IDENTIFIER){
			calleeName=((Identifier)fc.callee).value;
		}
		// A1.8/B.19：callee 是函数指针变量/字段（类型名以 '(' 开头，typealias 展开）→ 间接调用。
		// 函数指针统一用闭包对象表示（见 genFuncPtrCall 注释）。
		// 注意：callee 是**函数符号**本身时必须走普通直接调用——即使该函数的返回类型
		// 是 fnptr（typealias），也不能把函数代码地址当闭包对象解引用（[code+0] 取
		// "字段"是垃圾 → calli 跳到指令字节流 → Invalid pc）。
		if(fc.callee.getType()==ASTType.IDENTIFIER){
			Identifier cid=(Identifier)fc.callee;
			if(!(cid.resolvedSymbol instanceof FunctionSymbol)){
				// 名字本身就是函数（含 native / 跨模块导入）→ 一定是直接调用：
				// `vm_set_timer()` 的 callee 被推成 `()->void` 时会误走间接调用，
				// 生成 `[codeAddr+0]` 解引用（native 没有代码 → 链接期未解析引用）
				boolean isFuncName=cid.value!=null
								   // 形参 / 局部变量**遮蔽**同名顶层函数（`fn applyTwice(f: FPtr,..)` 里
								   // `f(x)` 与 TopLevelTest 的 `fn f(x:int)` 撞名）：此时 f 是函数指针值，
								   // 必须走间接调用；否则调到同名顶层函数上，返回值全是默认值（实测 0）。
								   &&!ctx.paramTypes.containsKey(cid.value)&&!block.localTypes.containsKey(
						cid.value)&&ctx.symbolTable.findFunctionsByOriginalName(cid.value)!=null&&!ctx.symbolTable.findFunctionsByOriginalName(cid.value)
																										  .isEmpty();
				String pt=isFuncName?null:NiuUuIRUtil.partTypeOf(ctx,fc.callee,block);
				if(NiuUuIRUtil.isFunctionPointerTypeName(ctx,pt)){
					return genFuncPtrCall(ctx,fc,block);
				}
			}
		}
		else if(fc.callee.getType()==ASTType.SUBSCRIPT_EXPR){
			// `arr[0](5)`：数组元素是函数指针类型 → 间接调用（元素类型按声明取）
			if(NiuUuIRUtil.fnPtrElementType(ctx,(SubscriptExpr)fc.callee,block)!=null){
				return genFuncPtrCall(ctx,fc,block);
			}
		}
		else if(fc.callee.getType()==ASTType.EXPR_UNARY){
			// `arr[0](5)` 经运算符 AST Lowering 后是 `(*(arr.operator[](0)))(5)`：
			// 解引用出来的元素就是函数指针 → 走同一条间接调用路径
			UnaryExpr ue=(UnaryExpr)fc.callee;
			String t="*".equals(ue.op)?NiuUuIRUtil.derefOperandType(ctx,ue.operand,block):null;
			if(t!=null&&t.endsWith("&")) t=t.substring(0,t.length()-1);
			if(NiuUuIRUtil.isFunctionPointerTypeName(ctx,t)) return genFuncPtrCall(ctx,fc,block);
			throw new RuntimeException("IR 生成器暂不支持的方法调用: "+fc.callee.getType()+"（解引用后的类型 "+(t==null?"未知":t)+" 不是函数指针）");
		}
		else if(fc.callee.getType()==ASTType.TYPE_INFO){
			// 模板函数调用：arraycopy<int>(a, 1, b, 0, 3) —?callee 是类型名节点
			TypeInfo ti=(TypeInfo)fc.callee;
			if(ti.name==null||ti.templateTypeName.isEmpty()){
				throw new RuntimeException("IR 生成器暂不支持的类型名调用: "+fc.callee.getType());
			}
			calleeName=ti.name.value;
			// 类型模板的构造调用 `Vector&lt;int&gt;(1,2)`：callee 是**模板基名** + 实参。
			// 必须换成实例名（Vector&lt;int32&gt;），否则构造调用生成模板形式的 mangle
			// `s_init_Vector@src_..._T_T_`，实例代码里不存在该符号 → 链接期报
			// 「未解析的同模块函数引用」（struct 模板构造曾经必然触发）。
			TypeSymbol baseTpl=ctx.symbolTable.getType(ti.name.value);
			if(baseTpl!=null&&!baseTpl.templateParams.isEmpty()){
				StringBuilder sb=new StringBuilder(ti.name.value).append("<");
				for(int i=0;i<ti.templateTypeName.size();i++){
					if(i>0) sb.append(",");
					sb.append(typeNameOf(ctx.dict,ti.templateTypeName.get(i)));
				}
				sb.append(">");
				if(ctx.symbolTable.getType(sb.toString())!=null) calleeName=sb.toString();
			}
		}
		else{
			throw new RuntimeException("IR 生成器暂不支持的方法调用: "+fc.callee.getType());
		}
		// 类型名构造调用（struct/class）只在全局变量初始化场景由 emitGlobal 特判处理?
		// 表达式场景（局部变量、实参等）暂不支?
		// item 20：闭包调用 `counter(...)` —— callee 是闭包结构体变量时注入接收者后间接调用。
		// 判断只看符号表（见 closureStructType 的注释）。
		calleeName=NiuUuIRUtil.expandCalleeAlias(ctx,calleeName);
		if(fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER){
			String clo=NiuUuIRUtil.closureStructType(ctx,(Identifier)fc.callee);
			if(clo!=null) return genClosureCall(ctx,(Identifier)fc.callee,clo,fc,block);
		}
		if(calleeName!=null&&calleeName.contains("<")) NiuUuIRUtil.ensureTemplateTypeInstance(ctx,calleeName);
		TypeSymbol ctorTs=ctx.symbolTable.getType(calleeName);
		if(ctorTs!=null&&(ctorTs.isStruct||NiuUuIRUtil.isClassLike(ctx,ctorTs))){
			// T(args) 构造表达式（与 new T(args) 等价；struct 仍走值语义路径）
			if(NiuUuIRUtil.isClassLike(ctx,ctorTs)){
				return genConstructCall(ctx,calleeName,fc.args,block);
			}
			return genStructConstructCall(ctx,calleeName,fc.args,block);
		}
		// 先推断实参类型（AST 层面），解析目标函数
		// 用块内推断：局部变量被同名全局遮蔽时，非块内推断会把实参类型串到别的类上，
		// 从而选错重载（ArrayElemTest：s[0].v 选到 print(String)，把 int 当字符串指针）
		List<String> argTypes=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode a: fc.args.args){
				argTypes.add(NiuUuIRUtil.inferTypeInBlock(ctx,a,block));
			}
		}
		if(System.getenv("NIUUU_DBG_FP")!=null&&"fold".equals(calleeName)){
			System.err.println(
					"[dbg-fold] block="+(block!=null)+" argTypes="+argTypes+" forms="+fc.args.args.stream().map(x->x.getType()+"").toList());
		}
		List<FunctionSymbol> overloads=NiuUuIRUtil.localFirstOverloads(ctx,calleeName);
		FunctionSymbol target=overloads.isEmpty()?null:NiuUuIRResolve.resolveFunction(ctx,calleeName,argTypes.size(),argTypes);
		// AST 单态化后的具体函数调用：调用点已经绑定到唯一具体 FunctionSymbol。
		// 这里优先接受该绑定，避免再按名字做一次重载匹配（模板实例 mangle 名与
		// originalName 不一致时会被重载表漏掉）。
		if(target==null&&calleeName!=null&&calleeName.startsWith(
				"__mono_")&&fc.callee instanceof Identifier boundId&&boundId.resolvedSymbol instanceof FunctionSymbol bound&&bound.templateParams.isEmpty()&&bound.matches(
				argTypes,ctx.symbolTable)){
			target=bound;
		}
		// 显式模板实参（`test<int>(5)`）强制实例化模板，即使有同名具体重载；
		// 具体函数优先只适用于没有显式 `<...>` 的普通调用。
		List<String> explicitTargs=NiuUuIRUtil.templateArgsOf(ctx,fc);
		if(explicitTargs!=null){
			target=NiuUuIRUtil.explicitTemplateRef(ctx,fc);
			if(target!=null) NiuUuIRUtil.ensureTemplateInstanceCode(ctx,target);
		}
		// 模板函数 AOT 单态化：普通重载未命中**或命中模板原始符号**时，按显式/推导实参实例化。
		// resolveFunction 的 matches 对模板参数（如 Array<T>）是宽松匹配，会直接命中模板原始
		// 符号；模板原始不生成代码（COMDAT 只生成实例），链接时"未解析的同模块函数引用"
		// （BubbleSort 的 assertArrayEqual<T>(Array<T>,Array<T>) 曾因此失败）。
		else if(target==null||(!target.templateParams.isEmpty())||NiuUuIRUtil.declaresTemplateParams(ctx,target)){
			FunctionSymbol tpl=target!=null&&!target.templateParams.isEmpty()?target:NiuUuIRUtil.findTemplateFunction(ctx,calleeName);
			if(tpl==null&&NiuUuIRUtil.declaresTemplateParams(ctx,target)) tpl=target;
			if(tpl!=null){
				NiuUuIRUtil.repairTemplateSymbol(ctx,tpl);
				List<String> targs=NiuUuIRUtil.templateArgsOf(ctx,fc);
				if(targs==null) targs=NiuUuIRUtil.deduceTemplateArgs(ctx,tpl,argTypes);
				if(targs==null){
					// ★ 推不出就不能留着模板原始符号发调用（链接期只会报「未解析的同模块
					//   函数引用」，用户看不懂）。口径：能推导就**不要**写 `<T>`，只有实参里
					//   没有可推导信息时才要求显式写出模板实参。
					throw new RuntimeException("[IR] 无法从实参推导模板实参 "+calleeName+"<"+String.join(",",
																							  tpl.templateParams)+">（实参类型 "+argTypes+" 不足以确定它）—— 请在调用点显式写 "+calleeName+"<"+String.join(
							",",tpl.templateParams)+">(...)，"+"或给实参加上明确的类型标注（位于 "+NiuUuIRUtil.where(ctx)+"）");
				}
				target=NiuUuIRUtil.instantiateTemplateFunction(ctx,tpl,targs);
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,target);
			}
		}
		// 生成实参：目标参数是 String 且实参是字符串字面量 ?lowering ?new String(rodata_ptr, UTF8)
		// 裸方法调用（hashCode() / toString() 等）：当前类的实例方法，this = %p0
		boolean bareInstance=false;
		if(target==null&&fc.callee.getType()==ASTType.IDENTIFIER&&ctx.currentOwnerType!=null){
			TypeSymbol ownerTs=ctx.symbolTable.getType(ctx.currentOwnerType);
			FunctionSymbol bare=NiuUuIRResolve.resolveTypeMethod(ctx,ownerTs,calleeName,argTypes);
			if(bare==null){
				// 接口默认方法：类实现/继承的接口（含隐式 Object）里的方法，
				// 如 PrintStream.println 里裸调 flush()/close()（接口默认实现）
				bare=NiuUuIRResolve.resolveInterfaceDefaultMethod(ctx,ownerTs,calleeName,argTypes);
			}
			if(bare==null){
				// 同类**模板**静态方法的裸调用：`abs(x)` / `min(a,b)` 写在 Math 自己的
				// 方法体里。模板形参 T 与 int/double 实参不算"类型兼容"，前面的
				// resolveTypeMethod 必然落空 —— 这里按「同名 + 参数个数」找模板原始符号，
				// 交给下面的单态化分支实例化（否则报"未找到函数符号"）。
				bare=NiuUuIRUtil.findStaticTemplateMethod(ctx,ownerTs,calleeName,argTypes.size());
			}
			if(bare==null){
				// 同类**实例模板方法**的裸调用：`PrintStream.println<T>` 的 null 重载里
				// 写 `println("null")`。同静态模板：T 与具体实参不算类型兼容，
				// resolveTypeMethod 落空，按「同名 + 参数个数」找模板原始符号再单态化。
				bare=NiuUuIRUtil.findTemplateMethod(ctx,ownerTs,calleeName,argTypes.size());
			}
			if(bare!=null&&!bare.isStatic){
				target=bare;
				bareInstance=true;
				// 裸调用模板实例类型的方法（如 fill 里裸调 fill(0,length,val)）：
				// 实例实现由使用方生成（COMDAT），不 ensure 的话只发出调用、
				// 链接期报"未找到同名模板函数实现"（ctx.fill 路径有这步，这里对齐）
				// ★ 只对**模板实例类型**的方法生成实现（ownerType 含 `<`）。普通外部类型的
				//   方法（PrintStream.write(String)）实现归定义模块，这里再生成一份会把
				//   它的函数体搬进使用方模块 —— 体内引用定义模块的顶层 private 函数
				//   → "未找到函数符号：encodeCodePointsToUTF8"（MiniTest 首次踩中）。
				NiuUuIRUtil.ensureInstanceMethodCode(ctx,target);
			}
			// 静态函数内部裸调用同类静态函数（Math.round 里写 floor(x) 而非 Math.floor(x)）：
			// 解析为同类静态方法，不注入 this（静态方法没有接收者）。
			else if(bare!=null){
				target=bare;
			}
			// 模板方法必须单态化（静态 / 实例都一样）：模板原始符号不生成代码，
			// 直接按 originalName 发调用会在链接期报「未解析的同模块函数引用」
			// （`abs<T>` 曾直接死在解析阶段；`println(null)` 里裸调 `println("null")` 同理）。
			if(target!=null&&!target.templateParams.isEmpty()){
				List<String> targs=NiuUuIRUtil.templateArgsOf(ctx,fc);
				if(targs==null) targs=NiuUuIRUtil.deduceTemplateArgs(ctx,target,argTypes);
				if(targs==null){
					// ★ 推导失败不能静默保留模板原始符号（调用必然链接失败/错绑）
					throw new RuntimeException("[IR] 无法推导模板实参："+calleeName+"，实参类型 "+argTypes+NiuUuIRUtil.where(ctx));
				}
				target=NiuUuIRUtil.instantiateTemplateFunction(ctx,target,targs);
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,target);
			}
			else if(target!=null&&bareInstance){
				// 同上：只有模板实例类型的方法才由使用方生成实现
				NiuUuIRUtil.ensureInstanceMethodCode(ctx,target);
			}
		}
		// 默认参数值（C-33）：实参不足时按形参默认值补齐，必须在实参循环之前
		NiuUuIRUtil.fillDefaultArgs(ctx,target,fc.args,NiuUuIRUtil.where(ctx));
		// 变长参数（金字塔第 6 级）：尾部实参打包成 Array<elem>，见 varArgPackIndex
		int packVa=NiuUuIRUtil.varArgPackIndex(ctx,target,argTypes);
		List<String> args=new ArrayList<>();
		List<String> ownedArgVals=new ArrayList<>();
		List<String> ownedArgTypes=new ArrayList<>();
		boolean packed=packVa>=0;
		boolean packedAdded=false;
		if(fc.args!=null){
			int i=0;
			for(ASTNode a: fc.args.args){
				// ——— 变长参数：从这里开始（含）的实参整体打包，循环结束 ———
				if(packed&&i>=packVa){
					args.add(genVarArgArray(ctx,target,fc.args,packVa,ownedArgVals,ownedArgTypes));
					packedAdded=true;
					break;
				}
				// native 也要取形参类型（float→double 等隐式转换同样适用）
				String paramType=(target!=null&&i<target.params.size())?target.params.get(i).typeName:null;
				// String 形参 + 字符串字面量/三元实参：字符串字面量语义（new String(rodata,UTF8)）
				// 由 AST Lowering 统一降级（lowerStringLiteral），IR 不特判 String 类名。
				// 到这里还有 StringLiteral 实参说明 lowering 遗漏（如走 S2 阶段直接构造的 AST）：
				// 硬错误，不静默降级成 rodata 指针（运行期读 [文本+24] 崩溃）。
				String atype=NiuUuIRUtil.inferTypeInBlock(ctx,a,block);
				// 引用形参（T& 别名）：调用点传**实参地址**（借用，不 retain）。
				// 值语义 struct 的 & 现行为就是"操作数即地址"（struct 传参即地址），保持不变；
				// 其它类型（int&/class&）必须显式取地址，否则被调方写穿透会写坏形参槽。
				if(paramType!=null&&paramType.endsWith("&")){
					String refBase=normalizeTypeName(paramType.substring(0,paramType.length()-1));
					if(NiuUuIRUtil.structTypeNameOrNull(ctx,refBase)!=null){
						args.add(genExpr(ctx,a,block));
					}
					else{
						String addr=NiuUuIRUtil.lvalueAddressOf(ctx,a,block);
						if(addr==null){
							throw new RuntimeException(
									"[IR] 引用形参实参必须是可取地址的 lvalue（"+paramType+"）："+a.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
						}
						args.add(addr);
					}
					i++;
					continue;
				}
				String v=genExpr(ctx,a,block);
				// 函数指针形参 + 函数引用实参（`apply(&inc1,41)` / `fold(a,0,addi)`）：
				// 统一表示要求槽里是**闭包对象**（[+0]=代码偏移，被调方 `fp=[v+0]; fp(v,args)`），
				// 而 `&c:NAME` 是裸代码偏移 → 用跳板函数装箱（见 boxFunctionRefForFnPtr）
				if(NiuUuIRUtil.isFunctionPointerTypeName(ctx,paramType)){
					String boxed=NiuUuIRUtil.boxFunctionRefForFnPtr(ctx,v,paramType,block);
					if(boxed!=null) v=boxed;
				}
				// ★ ARC 重构：实参是否"自有引用"由静态分析判定（isOwnedExpr），
				// 不再依赖上一表达式留下的 lastOwned 隐式状态
				boolean vOwned=NiuUuIRUtil.isOwnedExpr(ctx,a);
				String vOwnedType=vOwned?NiuUuIRUtil.inferArgType(ctx,a):null;
				String orig=v;
				// A1.5/A1.6/A1.7：按形参类型插入隐式转换 / 装箱 / 拆箱
				// （adaptArg 若产生新对象/消费原对象，会自行登记或释放）
				v=NiuUuIRUtil.adaptArg(ctx,v,atype,paramType,block,vOwned,ownedArgVals,ownedArgTypes,"实参 "+NiuUuIRUtil.where(ctx),false);
				// item A2.2/#6：值语义 struct 实参按值拷贝 —— `fn f(x: S)` 传副本，
				// 被调方写形参不影响调用方；`fn f(x: S&)` 保持传地址（引用语义）。
				// structTypeNameOrNull 内部 normalizeTypeName 会去掉尾部 &，需先判引用形参。
				String pstArg=NiuUuIRUtil.structTypeNameOrNull(ctx,paramType);
				boolean refParam=paramType!=null&&paramType.endsWith("&");
				if(pstArg!=null&&!refParam){
					assert block!=null;
					String copy=NiuUuIRUtil.allocStructTemp(ctx,pstArg,block);
					NiuUuIREmit.emitStructCopy(ctx,copy,v,pstArg,block);
					v=copy;
				}
				// 实参"自有"临时量（new / 返回引用的调用）：实参约定为借用，
				// 被调方不会持有，调用后由调用方释放（否则每个实参都泄漏一个对象）
				if(vOwned&&v.equals(orig)){
					ownedArgVals.add(v);
					ownedArgTypes.add(vOwnedType);
				}
				args.add(v);
				i++;
			}
		}
		// `f()` / 只传了固定参数：变长位置仍要传一个**空数组**（不是 null），
		// 这样函数体内 `v.length`、`for(e in v)` 都不需要判空。
		if(packed&&!packedAdded){
			args.add(genVarArgArray(ctx,target,fc.args,packVa,ownedArgVals,ownedArgTypes));
		}
		// 裸实例方法调用：this 作为第一个实参（r1 / %p0）
		if(bareInstance){
			args.add(0,"%p0");
		}
		// 模块函数 or native
		if(target!=null){
			if(target.isNative){
				String tmp=NiuUuIRUtil.newTemp(ctx);
				assert block!=null;
				block.emit(new IRCallNative(calleeName,target.name,args,tmp,IRType.I64));
				NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
				return tmp;
			}
			// 裸调接口虚方法（this 是接口实例）：VTable 分派（B.16）
			// —— 接口方法没有函数体（functionOffsets 无此项），不能直接 CALL_THIS_MODULE
			if(bareInstance&&target.ownerType!=null){
				TypeSymbol ot=ctx.symbolTable.getType(target.ownerType);
				if(ot!=null&&ot.isInterface){
					// 接口槽签名按源码声明类型（awaitTermination(long, TimeUnit)），
					// 而 argTypes 里枚举常量是底层 int64；用 resolverArgType 恢复成
					// 枚举类型再查槽，否则槽查找失败 → 误生成直接调用 → 链接失败。
					List<String> slotArgTypes=new ArrayList<>();
					if(fc.args!=null){
						for(ASTNode a: fc.args.args) slotArgTypes.add(NiuUuIRResolve.resolverArgType(ctx,a,block));
					}
					String disp=genInterfaceDispatch(ctx,target.ownerType,target.originalName!=null?target.originalName:target.name,args,slotArgTypes,
													 block);
					if(disp!=null){
						NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
						return disp;
					}
				}
			}
			// 返回 struct（值语义）：调用方提供 sret 存储（隐藏末位实参），表达式的值就是该存储地址
			String sret=NiuUuIRUtil.appendSretArg(ctx,target,args,block);
			String tmp=sret!=null?null:NiuUuIRUtil.newTemp(ctx);
			// ★ mono 实例的定义模块不导出（C-139）：本地已生成 COMDAT 副本就必须指本地
			String[] ct=NiuUuIRUtil.callTargetOf(ctx,target);
			assert block!=null;
			if(ct[1]!=null){
				block.emit(new IRCall(calleeName,ct[0],args,tmp,IRType.I64,ct[1]));
			}
			else{
				block.emit(new IRCall(calleeName,ct[0],args,tmp,IRType.I64));
			}
			// C-150：`T&` 借用返回的**裸调**（隐含 this 的方法调用，如
			// `append(x);` 写在 StringBuilder 自己的方法体里）必须和成员调用路径一样
			// 在调用点抵消被调方 return 时的 retain。以前只有 `obj.m()` 形态抵消，
			// 裸调多 +1 → 接收者永远掉不到 0：std 的 `StringBuilder.append(Object)`
			// 里 `append(s == null ? "null" : s.toString());` 正是裸调，
			// 于是每次 `String.valueOf(<对象>)` 都漏整条 StringBuilder 链
			//（StringBuilder + ArrayList<int32> + Array<int32> + 数据块）。
			// 规范「this 借用语义」：return this 的 T& 方法零开销（return 点未 retain），
			// 调用点也跳过 release 配对，否则计数被打低 → 提前释放。
			if(sret==null&&target.returnType!=null&&target.returnType.endsWith("&")&&!"operator[]".equals(target.originalName)&&!NiuUuIRUtil.isPureThisBorrow(ctx,
					target)){
				NiuUuIREmit.emitRelease(ctx,tmp,NiuUuIRUtil.derefType(ctx,target.returnType),block);
			}
			NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
			if(sret!=null) return sret;
			String boxType=ctx.closureBoxReturnTypes.get(target.name);
			if(boxType!=null) NiuUuIRARC.arcRegisterHeapStruct(ctx,tmp,boxType);
			// 返回引用：被调函数在 return ?retain 过，结果自带 +1
			return tmp;
		}
		// native 函数（符号表里没有的按原生处理）
		if(overloads.isEmpty()){
			throw new RuntimeException("未找到函数符号："+calleeName+"（callee 形态 "+(fc.callee!=null?fc.callee.getType():null)+"，源码："+fc.toSource(
					new yzrilyzr.niuuu.parser.ToSourceConfig(),0)+"，当前模块 "+ctx.symbolTable.getModuleName()+"）");
		}
		// 同名函数存在但实参类型全部明确且无兼容重载：报"类型不兼容"而不是静默绑定
		// （assertEqual(res, expect) 传 Array<int32> 给 assertEqual(long,long) 曾静默通过）
		throw new RuntimeException("无参数类型兼容的重载："+calleeName+"，实参类型 "+argTypes+"，候选="+overloads.stream()
																							  .map(f->f.name+":"+f.argTypes()+" match="+f.matches(
																									  argTypes,
																									  ctx.symbolTable)+(f.isTemplateInstance?"[inst]":""))
																							  .toList()+"（callee 形态 "+(fc.callee!=null?fc.callee.getType():null)+(fc.callee instanceof Identifier?" '"+((Identifier)fc.callee).value+"'"+(((Identifier)fc.callee).resolvedSymbol!=null?" 符号="+((Identifier)fc.callee).resolvedSymbol.getClass()
																																																																																	.getSimpleName()+" 类型="+NiuUuIRUtil.describeSymType(ctx,
				((Identifier)fc.callee).resolvedSymbol):" 无绑定符号"):"")+(fc.args!=null?" 实参形态 "+NiuUuIRUtil.describeArgShapes(ctx,fc):"")+"）"+NiuUuIRUtil.where(ctx)+NiuUuIRUtil.nullArgHint(ctx,
				argTypes));
	}

	public static String genQualifiedSuperCall(NiuUuIRContext ctx,MemberAccessExpr callee,FunctionCall fc,NiuUuIRCodeBlock block){
		String ifaceName=callee.qualifiedSuperIface;
		String memberName=callee.member.value;
		TypeSymbol iface=ctx.symbolTable.getType(ifaceName);
		if(iface==null||!iface.isInterface){
			throw new RuntimeException("[IR] 限定父接口调用失败：'"+ifaceName+"' 不是接口");
		}
		List<String> callArgTypes=new ArrayList<>();
		boolean argTypesKnown=true;
		if(fc.args!=null){
			for(ASTNode a: fc.args.args){
				String at=NiuUuIRResolve.resolverArgType(ctx,a,block);
				if(at==null||NiuUuIRUtil.hasUnknownType(ctx,java.util.List.of(at))){
					argTypesKnown=false;
					break;
				}
				callArgTypes.add(at);
			}
		}
		FunctionSymbol target=argTypesKnown?NiuUuIRResolve.resolveTypeMethod(ctx,iface,memberName,callArgTypes,Boolean.FALSE):null;
		if(target==null){
			int argc=fc.args==null?0:fc.args.args.size();
			for(FunctionSymbol m: iface.methods.values()){
				if(memberName.equals(m.originalName)&&m.params.size()==argc){
					target=m;
					break;
				}
			}
		}
		if(target==null){
			throw new RuntimeException("[IR] 限定父接口调用失败："+ifaceName+"."+memberName+" 没有参数匹配的方法");
		}
		if(!target.templateParams.isEmpty()){
			throw new RuntimeException("[IR] 限定父接口调用不支持模板方法："+ifaceName+"."+memberName);
		}
		List<String> args=new ArrayList<>();
		args.add("%p0");                       // 接收者 = 当前 this
		List<String> ownedArgVals=new ArrayList<>();
		List<String> ownedArgTypes=new ArrayList<>();
		if(fc.args!=null){
			int i=0;
			for(ASTNode a: fc.args.args){
				String paramType=target.params.size()>i?target.params.get(i).typeName:null;
				String v=genExpr(ctx,a,block);
				boolean vOwned=NiuUuIRUtil.isOwnedExpr(ctx,a);
				String orig=v;
				v=NiuUuIRUtil.adaptArg(ctx,v,NiuUuIRUtil.inferTypeInBlock(ctx,a,block),paramType,block,vOwned,ownedArgVals,ownedArgTypes,"实参 "+NiuUuIRUtil.where(ctx),false);
				if(vOwned&&v.equals(orig)){
					ownedArgVals.add(v);
					ownedArgTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				}
				args.add(v);
				i++;
			}
		}
		String tmp=NiuUuIRUtil.newTemp(ctx);
		// ★ mono 实例的定义模块不导出（C-139）：本地已生成 COMDAT 副本就必须指本地
		String[] ct=NiuUuIRUtil.callTargetOf(ctx,target);
		if(ct[1]!=null){
			block.emit(new IRCall(memberName,ct[0],args,tmp,IRType.I64,ct[1]));
		}
		else{
			block.emit(new IRCall(memberName,ct[0],args,tmp,IRType.I64));
		}
		NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
		return tmp;
	}

	public static String genMethodCall(NiuUuIRContext ctx,MemberAccessExpr callee,FunctionCall fc,NiuUuIRCodeBlock block){
		String memberName=callee.member!=null?callee.member.value:null;
		if(memberName==null){
			throw new RuntimeException("IR 生成器遇到空方法体");
		}
		// 0) 限定父接口调用 `I1.ctx.test()`：直接调用 I1 的默认实现，不参与虚分派
		if(callee.qualifiedSuperIface!=null){
			return genQualifiedSuperCall(ctx,callee,fc,block);
		}
		// 静态调用：callee.object 是类型名（Array<int>.wrap_ref(...) ?TYPE_INFO?
		// 普?Counter.add(...) 是标识符，但名字能查到类型）
		boolean staticCall=false;
		String staticOwnerType=null;
		if(callee.object.getType()==ASTType.TYPE_INFO){
			staticCall=true;
			staticOwnerType=NiuUuIRResolve.resolveInstanceTypeName(ctx,(TypeInfo)callee.object);
		}
		else if(callee.object.getType()==ASTType.IDENTIFIER){
			Identifier oid=(Identifier)callee.object;
			if(oid.value!=null&&ctx.symbolTable.getType(oid.value)!=null){
				staticCall=true;
				staticOwnerType=normalizeTypeName(oid.value);
			}
		}
		// 新指令集内置浮点函数（Math.sqrt / Math.abs / Math.floor / Math.ceil /
		// Math.trunc / Math.min / Math.max）：静态调用直接生成 VM 浮点指令。
		if(staticCall&&fc.args!=null){
			String bi=NiuUuIRUtil.tryBuiltinFloatOp(ctx,memberName,fc.args.args,block);
			if(bi!=null) return bi;
		}
		List<String> args=new ArrayList<>();
		List<String> ownedArgVals=new ArrayList<>();
		List<String> ownedArgTypes=new ArrayList<>();
		if(!staticCall){
			// 接收者一律按普通表达式求值：`"abc".length()` 的字面量已由 AST Lowering
			// 展开成 new String(rodata, UTF8)，IR 不再有"字面量接收者"这个特例。
			String obj;
			{
				// 链式接收者（sb.append(x).append(y)）：callee.object 是另一个方法调用，
				// 被求值调用的结果将作为本调用的 receiver —— 接收链根（new 的临时对象）
				// 的生命周期要延伸到整个链（链尾释放），不能在链中途释放（UAF）。
				boolean recvIsChain=callee.object!=null&&callee.object.getType()==ASTType.FUNC_CALL;
				if(recvIsChain) ctx.chainRecvDepth++;
				obj=genExpr(ctx,callee.object,block);
				if(recvIsChain) ctx.chainRecvDepth--;
			}
			// 接收者若是自有临时量（new X().m() / f().m()），调用后释放
			if(NiuUuIRUtil.isOwnedExpr(ctx,callee.object)){
				// 链式（receiver 是调用结果、链还在继续）：接收链根延迟到链尾释放；
				// 孤立调用（new X().m() / f().m()）照常调用后释放。
				if(ctx.chainRecvDepth>0){
					ctx.deferredChainRecvs.add(obj);
					ctx.deferredChainTypes.add(NiuUuIRUtil.inferArgType(ctx,callee.object));
				}
				else{
					ownedArgVals.add(obj);
					ownedArgTypes.add(NiuUuIRUtil.inferArgType(ctx,callee.object));
				}
			}
			args.add(obj);   // this 作为第一个参数（r1?
		}
		if(fc.args!=null){
			// 预解析目标：形参类型用于数值拓宽（int→double 等隐式转换）。
			// 否则 Math.sqrt(4) 会把 int 4 直接当 double 传（64 位寄存器高 32 位
			// 未初始化 → 运行期 sqrt 读到垃圾 → 结果 0.0）。
			FunctionSymbol preTarget=null;
			{
				String pt0=staticCall?staticOwnerType:NiuUuIRUtil.inferOwnerTypeInBlock(ctx,callee.object,block);
				if(pt0!=null){
					TypeSymbol pts=ctx.symbolTable.getType(pt0);
					if(pts!=null){
						List<String> ats0=new ArrayList<>();
						boolean known0=true;
						if(fc.args!=null){
							for(ASTNode a0: fc.args.args){
								String at0=NiuUuIRResolve.resolverArgType(ctx,a0,block);
								if(at0==null){
									known0=false;
									break;
								}
								ats0.add(at0);
							}
						}
						if(known0) preTarget=NiuUuIRResolve.resolveTypeMethod(ctx,pts,memberName,ats0,staticCall?Boolean.TRUE:Boolean.FALSE);
					}
				}
				if(preTarget==null&&callee.member!=null&&callee.member.resolvedSymbol instanceof FunctionSymbol){
					preTarget=(FunctionSymbol)callee.member.resolvedSymbol;
				}
			}
			// 默认参数值（C-33）：按解析到的目标形参表补齐缺省实参（须在实参循环之前）
			NiuUuIRUtil.fillDefaultArgs(ctx,preTarget,fc.args,NiuUuIRUtil.where(ctx));
			// 变长参数（第 6 级）：尾部实参打包成 Array<elem>（见 varArgPackIndex）
			// ★ 必须传真实实参类型：varArgPackIndex 的「整数组转发」保护依赖 argTypes
			//   （argTypes.size()==params.size() 且尾部实参已是 Array<E>/E[] 时不打包）。
			//   传 null 会让所有变长**方法**调用都被强制重新打包 —— 而 AST 层 S2.7 已把
			//   vararg 打包成临时数组（如链式 lg.log("t").log("t2","a","b") 的 ["a","b"]），
			//   二次打包使临时数组求值后无人使用 → 孤儿泄漏。普通函数/构造路径用的是真实
			//   argTypes，不受影响，这里与它们对齐。
			List<String> packAts=new ArrayList<>();
			for(ASTNode pa: fc.args.args) packAts.add(NiuUuIRUtil.inferArgType(ctx,pa));
			int packVa=NiuUuIRUtil.varArgPackIndex(ctx,preTarget,packAts);
			boolean packed=packVa>=0;
			boolean packedAdded=false;
			int i=0;
			for(ASTNode a: fc.args.args){
				if(packed&&i>=packVa){
					args.add(genVarArgArray(ctx,preTarget,fc.args,packVa,ownedArgVals,ownedArgTypes));
					packedAdded=true;
					break;
				}
				String paramType=(preTarget!=null&&i<preTarget.params.size())?preTarget.params.get(i).typeName:null;
				// 引用形参（T& 别名）：调用点传实参地址（借用）；struct& 保持"操作数即地址"
				if(paramType!=null&&paramType.endsWith("&")){
					String refBase=normalizeTypeName(paramType.substring(0,paramType.length()-1));
					if(NiuUuIRUtil.structTypeNameOrNull(ctx,refBase)!=null){
						args.add(genExpr(ctx,a,block));
					}
					else{
						String addr=NiuUuIRUtil.lvalueAddressOf(ctx,a,block);
						if(addr==null){
							throw new RuntimeException(
									"[IR] 引用形参实参必须是可取地址的 lvalue（"+paramType+"）："+a.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
						}
						args.add(addr);
					}
					i++;
					continue;
				}
				String v=genExpr(ctx,a,block);
				// ★ ARC 重构：实参自有判定由静态分析给出
				boolean vOwned=NiuUuIRUtil.isOwnedExpr(ctx,a);
				String vOwnedType=vOwned?NiuUuIRUtil.inferArgType(ctx,a):null;
				String orig=v;
				v=NiuUuIRUtil.adaptArg(ctx,v,NiuUuIRUtil.inferTypeInBlock(ctx,a,block),paramType,block,vOwned,ownedArgVals,ownedArgTypes,"实参 "+NiuUuIRUtil.where(ctx),false);
				if(vOwned&&v.equals(orig)){
					ownedArgVals.add(v);
					ownedArgTypes.add(vOwnedType);
				}
				args.add(v);
				i++;
			}
			// 没有尾部实参（`obj.f()`）：变长位置仍传空数组
			if(packed&&!packedAdded){
				args.add(genVarArgArray(ctx,preTarget,fc.args,packVa,ownedArgVals,ownedArgTypes));
			}
		}
		// ★ 实参类型（独立于 ownerType 推断）：类型全部已知时，任何分派路径都必须命中
		// 类型兼容的重载，否则立即编译失败（原来会静默按 name/argc 分派/绑定 → 运行期
		// 把不兼容实参当别的类型用，曾把 write(utf8)（Array<byte>）绑到 write(String) 递归崩溃）。
		List<String> callArgTypes=new ArrayList<>();
		boolean argTypesKnown=true;
		if(fc.args!=null){
			for(ASTNode a: fc.args.args){
				String at=NiuUuIRResolve.resolverArgType(ctx,a,block);
				if(at==null){
					argTypesKnown=false;
					break;
				}
				callArgTypes.add(at);
			}
		}
		if(argTypesKnown&&NiuUuIRUtil.hasUnknownType(ctx,callArgTypes)) argTypesKnown=false;
		if(System.getenv("NIUUU_DBG_SLOT")!=null&&"open".equals(memberName)&&fc.args!=null){
			System.err.println(
					"[dbg-open] forms="+fc.args.args.stream().map(a->a.getType()+":"+a+":"+NiuUuIRResolve.resolverArgType(ctx,a,block)).toList()+" types="+callArgTypes);
		}
		// 1) 模板实例（如 Array&lt;int8&gt;）：优先用实例类型的方法表（mangle 已单态化?
		FunctionSymbol target=null;
		// 用块内推断：非块内 inferOwnerType 不认 SUBSCRIPT_EXPR（spheres[si].hit(...)
		// 的接收者），ownerType 拿不到 → target 解析失败降级成常量 0，调用整个丢失
		// （运行期 h=null、load [h+32] 读垃圾 → hits 累加出巨大乱数）。
		String ownerType=staticCall?staticOwnerType:NiuUuIRUtil.expandAliasKeepSuffix(ctx,NiuUuIRUtil.inferOwnerTypeInBlock(ctx,callee.object,block));
		if(ownerType!=null&&ownerType.endsWith("&")){
			ownerType=ownerType.substring(0,ownerType.length()-1);
		}
		// 1.4) instanceof 收窄（malabehavior「类型转换」）：S2 在 `if(x instanceof T)`
		// 分支里把 `x.m()` 解析到 T 的成员（member.resolvedSymbol=T.m）。此时接收者的
		// **声明**类型还是接口（Runner），但调用点是静态可知的具体类视图 —— 必须按
		// 具体类直接调用，否则会走接口分派，而 T 的独有方法在接口槽表里没有槽位。
		if(!staticCall&&callee.member!=null&&callee.member.resolvedSymbol instanceof FunctionSymbol rm&&rm.ownerType!=null&&ownerType!=null){
			TypeSymbol declTs=ctx.symbolTable.getType(ownerType);
			TypeSymbol realTs=ctx.symbolTable.getType(rm.ownerType);
			if(declTs!=null&&declTs.isInterface&&realTs!=null&&!realTs.isInterface){
				ownerType=rm.ownerType;
			}
		}
		// 1.5) 接口虚方法：接收者静态类型是接口 ?按对?type_id 分派到具体实?
		if(!staticCall&&ownerType!=null){
			TypeSymbol ots=ctx.symbolTable.getType(ownerType);
			// 鸭子类型（无约束模板参数 T，成员在实例化时才绑定）：具体类型没有该成员 →
			// 直接给出"成员不存在"的精确诊断，别退化成笼统的"参数类型不兼容"。
			if(callee.duckDeferred&&ots!=null&&!ots.isInterface&&NiuUuIRUtil.findMethodByName(ctx,ots,memberName)==null){
				boolean viaIface=false;
				for(String ifaceName: NiuUuIRUtil.interfaceSlots(ctx).implementedInterfaces(ots)){
					boolean viaSlot=argTypesKnown&&!callArgTypes.isEmpty()?NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(ifaceName,memberName,
																										callArgTypes)>=0:NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(
							ifaceName,memberName,args.size()-1)>=0;
					if(viaSlot){
						viaIface=true;
						break;
					}
				}
				if(!viaIface){
					throw new RuntimeException(
							"无法解析成员访问 '"+memberName+"'：模板实例化后具体类型 '"+ownerType+"' 没有该成员（无约束模板参数 T 的成员按实参类型在实例化时绑定，"+"实例化类型必须提供同名成员）");
				}
			}
			// ★ 接口分派前校验：实参类型全部已知时，接口（含父接口）必须存在类型兼容的方法；
			//   没有 → 立即编译失败（不再静默按 name/argc 分派到不兼容实现）。
			if(argTypesKnown&&ots!=null&&!NiuUuIRUtil.isTemplateMemberCall(ctx,callee)){
				FunctionSymbol compat=NiuUuIRUtil.findCompatibleInterfaceMethod(ctx,ots,memberName,callArgTypes);
				if(compat==null){
					throw new RuntimeException("[IR] 方法调用参数类型不兼容（接口分派无匹配重载）："+ownerType+"."+memberName+"("+callArgTypes+") —— 没有参数类型兼容的实现/默认方法");
				}
			}
			if(ots!=null&&ots.isInterface){
				String dispatch=genInterfaceDispatch(ctx,ownerType,memberName,args,callArgTypes,block);
				if(dispatch!=null){
					NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
					return dispatch;
				}
				// 接收者静态类型就是接口，却查不到槽位 → 说明这个接口没有登记进槽表
				// （典型：泛型接口带模板实参的形态没被支持）。以前会**继续往下走**，
				// 按普通方法表解析，最后生成一个"调用不存在函数"的静默错误结果。
				throw new RuntimeException("接口方法无法分派："+ownerType+"."+memberName+"（接口没有槽位。泛型接口继承只支持"+"「接口名 + 模板实参」，且接口必须已声明）");
			}
			// A1.7/A1.12：class 接收者调用"只由接口提供实现"的方法（Object.toString /
			// 接口默认方法）也必须走虚分派 —— 否则下面按类自己的方法表找不到，
			// 一路降级成常量 0（曾让 `c.name()`、`b.toString()` 静默变 0/null）。
			if(ots!=null&&NiuUuIRUtil.findMethodByName(ctx,ots,memberName)==null){
				int argc=args.size()-1;
				for(String ifaceName: NiuUuIRUtil.interfaceSlots(ctx).implementedInterfaces(ots)){
					boolean viaSlot;
					if(argTypesKnown&&!callArgTypes.isEmpty()){
						viaSlot=NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(ifaceName,memberName,callArgTypes)>=0;
					}
					else{
						viaSlot=NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(ifaceName,memberName,argc)>=0;
					}
					if(!viaSlot) continue;
					String dispatch=genInterfaceDispatch(ctx,ifaceName,memberName,args,callArgTypes,block);
					if(dispatch!=null){
						NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
						return dispatch;
					}
				}
			}
		}
		if(ownerType!=null&&ownerType.indexOf('<')>=0){
			TypeSymbol its=ctx.symbolTable.getType(ownerType);
			if(its!=null){
				// Generic receiver (e.g. ArrayList<Particle>): resolve overloads by
				// actual argument types first. Picking the first same-name method
				// would bind remove(int) to remove(Particle).
				if(argTypesKnown){
					target=NiuUuIRResolve.resolveTypeMethodAmong(ctx,its,memberName,callArgTypes,staticCall?Boolean.TRUE:Boolean.FALSE,true);
				}
				if(target==null){
					for(FunctionSymbol m: its.methods.values()){
						if(memberName.equals(m.originalName)&&m.params.size()==args.size()-(staticCall?0:1)){
							target=m;
							break;
						}
					}
				}
				if(target==null){
					for(FunctionSymbol m: its.staticMethods.values()){
						if(memberName.equals(m.originalName)&&m.params.size()==args.size()){
							target=m;
							break;
						}
					}
				}
			}
		}
		// 1.8) 按实参类型做重载解析：优先于语义阶段回填的单一符号。
		// 语义阶段对重载集（如 StringBuilder.append(String/int/long/...))
		// 可能只回填第一个同名方法，会把 `sb.append(12)` 绑到 append(String)——
		// 那会把 12 当成 String 指针，运行期读到垃圾。
		if(target==null&&ownerType!=null&&ownerType.indexOf('<')<0){
			TypeSymbol ots=ctx.symbolTable.getType(ownerType);
			if(ots!=null){
				List<String> ats=new ArrayList<>();
				boolean known=true;
				if(fc.args!=null){
					for(ASTNode a: fc.args.args){
						String at=NiuUuIRResolve.resolverArgType(ctx,a,block);
						if(at==null){
							known=false;
							break;
						}
						ats.add(at);
					}
				}
				if(known) target=NiuUuIRResolve.resolveTypeMethod(ctx,ots,memberName,ats,staticCall?Boolean.TRUE:Boolean.FALSE);
			}
		}
		// 2) 语义分析已解析的方法符号（S2 只是按名字的占位绑定，可能挑错重载）
		//    —— 实参类型全部已知时，占位符号必须类型兼容才采用（模板方法交给单态化）；
		//       实参类型**无法完全推断**时也不再静默采用占位符号（曾把 int 实参绑到
		//       print(String) → 把整数当字符串指针 → 运行期 0xc0000005 崩溃），
		//       一律留给统一校验报错。
		if(target==null){
			assert callee.member!=null;
			if(callee.member.resolvedSymbol instanceof FunctionSymbol){
				FunctionSymbol rs=(FunctionSymbol)callee.member.resolvedSymbol;
				if(!rs.templateParams.isEmpty()||rs.matches(callArgTypes,ctx.symbolTable)){
					target=rs;
				}
			}
		}
		// 3) 兜底：按对象类型查方法表（按原始名 + 参数个数匹配）
		//    —— 实参类型全部已知时同样要求类型兼容；推断不出实参类型时同样不静默
		//      绑第一个同名同参个数的方法。
		if(target==null){
			if(ownerType!=null){
				TypeSymbol ts=ctx.symbolTable.getType(ownerType);
				if(ts!=null){
					Map<String,FunctionSymbol> table=staticCall?ts.staticMethods:ts.methods;
					for(FunctionSymbol m: table.values()){
						if(memberName.equals(m.originalName)&&m.params.size()==args.size()-(staticCall?0:1)){
							if(!m.templateParams.isEmpty()||m.matches(callArgTypes,ctx.symbolTable)){
								target=m;
								break;
							}
						}
					}
				}
			}
		}
		// 4) 模板方法 AOT 单态化（如 System.arraycopy&lt;T&gt;）：显式 &lt;T&gt; 或按实参推导
		if(target!=null&&!target.templateParams.isEmpty()){
			List<String> targs=NiuUuIRUtil.templateArgsOf(ctx,fc);
			if(targs==null){
				List<String> callTypes=new ArrayList<>();
				if(fc.args!=null){
					for(ASTNode a: fc.args.args) callTypes.add(NiuUuIRUtil.inferArgType(ctx,a));
				}
				targs=NiuUuIRUtil.deduceTemplateArgs(ctx,target,callTypes);
			}
			if(targs==null){
				// ★ 模板实参推导失败 → 立即编译失败（原来静默降级常量 0，调用整个丢失）。
				// 口径：能推导就**不要**写 `<T>`；只有实参里没有可推导的信息
				// （null 字面量、返回类型未知的调用…）时才要求显式写出模板实参。
				throw new RuntimeException("[IR] 无法从实参推导模板实参 "+memberName+"<"+String.join(",",
																						  target.templateParams)+">"+"（实参类型不足以确定它）—— 请在调用点显式写 "+memberName+"<"+String.join(
						",",target.templateParams)+">(...)，"+"或给实参加上明确的类型标注（位于 "+NiuUuIRUtil.where(ctx)+"）");
			}
			target=NiuUuIRUtil.instantiateTemplateFunction(ctx,target,targs);
			NiuUuIRUtil.ensureTemplateInstanceCode(ctx,target);
		}
		// 4b) 模板实例类型的方法（Array<int8>.data 等）：实例类型名含 <（外部模板类派生，
		// 主项目无 Array.mala 源码）→ 使用方生成实现（COMDAT 模型）；非模板外部类型
		// （String.valueOf）走跨模块直调，不复制实现
		if(target!=null&&!ctx.emittedTemplateInstances.contains(target.name)&&target.declaration!=null){
			TypeSymbol ownerTs=target.ownerType!=null?ctx.symbolTable.getType(target.ownerType):null;
			boolean instOwner=ownerTs!=null&&ownerTs.name!=null&&ownerTs.name.contains("<");
			// mono 已具体化的**成员模板实例**（`String.__mono_valueOf_21`）挂在外部
			// **非模板** owner 上：`emitClassDecl` 只为本模块 AST 里的类型生成方法，
			// 外部类型（String / System / Assert）永远轮不到 → 调用点指向的符号没有
			// 代码，链接期「未解析的同模块函数引用」。就地补一份（COMDAT，同 IR 惰性
			// 实例化模型）。astSpecialized 保证体里没有残留模板参数，可以直接搬。
			if(instOwner||(target.isTemplateInstance&&target.astSpecialized)){
				NiuUuIRUtil.ensureTemplateInstanceCode(ctx,target);
			}
		}
		if(target==null){
			// ★ 解析不出兼容重载 → 立即编译失败，**无论实参类型是否完全已知**（原来实参
			//   类型推断不出时静默降级常量 0，调用整个丢失/读到垃圾；曾把 write(utf8)
			//   静默绑到 write(String) 递归崩溃、print(int) 被绑到 print(String) 崩溃）。
			//   模板方法（templateParams 非空）由上方单态化路径处理，不会走到这里。
			throw new RuntimeException(
					"[IR] 无法解析方法调用："+memberName+"("+(argTypesKnown?callArgTypes.toString():"实参类型无法完全推断")+") —— 接收者类型="+ownerType+"，没有参数类型兼容的重载（请检查参数类型、显式标注类型，或补全方法定义）");
		}
		NiuUuIRUtil.materializeStringLiteralArgs(ctx,fc.args,target,args,staticCall?0:1,block);
		// 返回 struct（值语义）：追加隐藏 sret 存储，值就是该存储地址（不走 r0）
		String sret=target.isNative?null:NiuUuIRUtil.appendSretArg(ctx,target,args,block);
		String tmp=sret!=null?null:NiuUuIRUtil.newTemp(ctx);
		if(target.isNative){
			block.emit(new IRCallNative(memberName,target.name,args,tmp,IRType.I64));
		}
		else{
			// 跨模块方法调用（项目依赖）：导入符号 = 模块名.类型名.方法名（如 std.String.valueOf）
			// ★ mono 实例的定义模块不导出（C-139）：本地已生成 COMDAT 副本就必须指本地
			String[] ct=NiuUuIRUtil.callTargetOf(ctx,target);
			if(ct[1]!=null){
				block.emit(new IRCall(memberName,ct[0],args,tmp,IRType.I64,ct[1]));
			}
			else{
				block.emit(new IRCall(memberName,ct[0],args,tmp,IRType.I64));
			}
			if(sret==null){
				if(target.returnType!=null&&target.returnType.endsWith("&")&&!"operator[]".equals(target.originalName)
				   &&!NiuUuIRUtil.isPureThisBorrow(ctx,target)){
					// 借用返回（Java API 的 return this）：方法在 return 处 retain 了一份，
					// 调用点立即抵消（调用方只借用返回值，不持有）；返回值不登记 owned。
					// 链式 `a.append(x).append(y)` 的中间值因此不泄漏、标准库里
					// `sb.append(s);` 语句也不会误释放接收者。
					// ★ operator[]（元素槽借用）**例外**（C-29 口径）：return 不 retain、
					//   所有权归容器，调用点抵消会把元素槽的旧值当对象减计数——旧值为 null
					//   时槽变 0xFFFF...FF，随后 arcFieldAssign 读到的"旧值"就是垃圾，
					//   emitRelease 撞非法地址 → 段错误（ArrMyClassTest 的
					//   `Array<MyBox2> rb[0] = …` 元素写入实测；Java VM 的 ATOMIC_ADD 不查
					//   地址有效性所以同产物不崩，别被它骗了）。
					NiuUuIREmit.emitRelease(ctx,tmp,NiuUuIRUtil.derefType(ctx,target.returnType),block);
				}
				// 引用返回：+1 由调用方按 isOwnedExpr 静态判定（T&/借用返回不登记）
			}
		}
		NiuUuIRARC.arcReleaseTemps(ctx,ownedArgVals,ownedArgTypes,block);
		// 链式接收链尾（depth 回到 0）：释放延迟的接收链根（new 的临时对象）。
		// 链中途（depth>0）不释放 —— 接收者还在被后续链调用使用（UAF 防护）。
		if(ctx.chainRecvDepth==0&&!ctx.deferredChainRecvs.isEmpty()){
			NiuUuIRARC.arcReleaseTemps(ctx,ctx.deferredChainRecvs,ctx.deferredChainTypes,block);
			ctx.deferredChainRecvs.clear();
			ctx.deferredChainTypes.clear();
		}
		return sret!=null?sret:tmp;
	}

	public static String genClosureCall(NiuUuIRContext ctx,Identifier callee,String cloType,FunctionCall fc,NiuUuIRCodeBlock block){
		TypeSymbol ts=ctx.symbolTable.getType(cloType);
		FieldSymbol ff=ts!=null?ts.fields.get("__fn"):null;
		if(ff==null){
			// #12：闭包结构体缺 __fn = 编译器内部结构错误（闭包 lowering 必生成），硬错误
			throw new RuntimeException("[IR] 闭包结构体 "+cloType+" 缺 __fn 字段");
		}
		String val=genExpr(ctx,callee,block);
		String fp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,val+"+"+ff.offset,fp,IRType.I64));
		List<String> args=new ArrayList<>();
		args.add(val);
		if(fc.args!=null){
			for(ASTNode a: fc.args.args) args.add(genExpr(ctx,a,block));
		}
		String result=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		String skip="L_clonull_"+NiuUuIRUtil.freshLabel(ctx);
		String doCall="L_clocall_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_cloend_"+NiuUuIRUtil.freshLabel(ctx);
		String cond=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(cond,IRBinaryOp.CEQ,fp,"#0",IRType.I64));
		block.emit(new IRConditionalJump(cond,skip,doCall));
		block.emit(new IRLabel(skip));
		block.emit(new IRJump(end));
		block.emit(new IRLabel(doCall));
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCallIndirect("(*fp)",fp,args,tmp,IRType.I64));
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,tmp,null,IRType.I64));
		block.emit(new IRLabel(end));
		return result;
	}

	public static String genFuncPtrCall(NiuUuIRContext ctx,FunctionCall fc,NiuUuIRCodeBlock block){
		if(fc.callee.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
			if(!(ma.member!=null&&"__fn".equals(ma.member.value))){
				// 情形 2：fnptr 类型字段（h.onEvent(...) / t.runnable()）
				String v=genExpr(ctx,ma,block);
				return genClosureObjectCall(ctx,v,fc,block);
			}
		}
		else{
			// 情形 2：fnptr 类型变量/形参/数组元素（f(x) / fnPtr(x) / arr[0](x)）
			String v=genExpr(ctx,fc.callee,block);
			return genClosureObjectCall(ctx,v,fc,block);
		}
		String fp=genExpr(ctx,fc.callee,block);
		List<String> args=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode a: fc.args.args){
				args.add(genExpr(ctx,a,block));
			}
		}
		String result=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		String skip="L_fpnull_"+NiuUuIRUtil.freshLabel(ctx);
		String doCall="L_fpcall_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_fpend_"+NiuUuIRUtil.freshLabel(ctx);
		String cond=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(cond,IRBinaryOp.CEQ,fp,"#0",IRType.I64));
		block.emit(new IRConditionalJump(cond,skip,doCall));
		block.emit(new IRLabel(skip));
		block.emit(new IRJump(end));
		block.emit(new IRLabel(doCall));
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCallIndirect("(*fp)",fp,args,tmp,IRType.I64));
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,tmp,null,IRType.I64));
		block.emit(new IRLabel(end));
		return result;
	}

	public static String genClosureObjectCall(NiuUuIRContext ctx,String v,FunctionCall fc,NiuUuIRCodeBlock block){
		String fp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,v+"+0",fp,IRType.I64));
		List<String> args=new ArrayList<>();
		args.add(v);
		if(fc.args!=null){
			for(ASTNode a: fc.args.args){
				args.add(genExpr(ctx,a,block));
			}
		}
		String result=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		String tmp=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCallIndirect("(*fp)",fp,args,tmp,IRType.I64));
		block.emit(new IRAssign(result,IRBinaryOp.MOVE,tmp,null,IRType.I64));
		return result;
	}

	public static String genInterfaceDispatch(NiuUuIRContext ctx,String ifaceName,String methodName,List<String> args,List<String> argTypes,NiuUuIRCodeBlock block){
		int argCount=args.size()-1;
		int slot=argTypes!=null&&!argTypes.isEmpty()?NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(ifaceName,methodName,argTypes):NiuUuIRUtil.interfaceSlots(ctx).slotIndexOf(
				ifaceName,methodName,argCount);
		if(slot<0){
			if(System.getenv("NIUUU_DBG_SLOT")!=null){
				System.err.println("[dbg-slot] "+ifaceName+"."+methodName+argTypes+" sigs="+NiuUuIRUtil.interfaceSlots(ctx).signatures(ifaceName));
			}
			return null;
		}
		String obj=args.get(0);
		String meta=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,obj+"+16",meta,IRType.I64));
		String vt=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,meta+"+"+TypeMeta.META_VTABLE,vt,IRType.I64));
		String fn=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,vt+"+"+(TypeMeta.VT_SLOTS+slot*8),fn,IRType.I64));
		// 接口方法的返回类型在签名里：返回 struct → 调用方提供 sret 存储（追加为末位实参）
		FunctionSymbol decl=NiuUuIRUtil.findInterfaceMethod(ctx,ifaceName,methodName,argCount,new java.util.HashSet<>());
		String sretType=decl!=null?NiuUuIRUtil.structTypeNameOrNull(ctx,decl.returnType):null;
		String sretDest=sretType!=null?NiuUuIRUtil.allocStructTemp(ctx,sretType,block):null;
		if(sretDest!=null) args.add(sretDest);
		String result=sretDest!=null?sretDest:NiuUuIRUtil.newTemp(ctx);
		if(sretDest==null){
			block.emit(new IRAssign(result,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		}
		String nullSlot="L_ifnull_"+NiuUuIRUtil.freshLabel(ctx);
		String doCall="L_ifcall_"+NiuUuIRUtil.freshLabel(ctx);
		String end="L_ifend_"+NiuUuIRUtil.freshLabel(ctx);
		String cond=NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRAssign(cond,IRBinaryOp.CEQ,fn,"#0",IRType.I64));
		// cond != 0（槽为空）→ nullSlot；否则 → doCall
		block.emit(new IRConditionalJump(cond,nullSlot,doCall));
		block.emit(new IRLabel(nullSlot));
		block.emit(new IRJump(end));
		block.emit(new IRLabel(doCall));
		String tmp=sretDest!=null?null:NiuUuIRUtil.newTemp(ctx);
		block.emit(new IRCallIndirect(ifaceName+"."+methodName,fn,new ArrayList<>(args),tmp,IRType.I64));
		if(sretDest==null){
			block.emit(new IRAssign(result,IRBinaryOp.MOVE,tmp,null,IRType.I64));
		}
		block.emit(new IRLabel(end));
		// 被调方法在 return 时已经 retain 过 → 返回值自有 +1（isOwnedExpr 静态判定）
		return result;
	}

	/**
	 * 段文件插入：把编译期读好的 byte_arr_t（varint 长度 + 数据）放进指定段。
	 * RO/RW 返回段内地址操作数（由 codegen 发 RELOC_RODATA_REF / RELOC_RWDATA_REF，
	 * linker 在解析重定位时把字节写进对应段）；STACK 则在帧内预留空间并从 rodata 拷贝。
	 */
	public static String genFileBlob(NiuUuIRContext ctx,yzrilyzr.niuuu.parser.nodes.FileBlobLiteral blob,
									 NiuUuIRCodeBlock block){
		String token=blob.labelToken();
		switch(blob.placement){
			case RO: return "b:"+token;
			case RW: return "B:"+token;
			case STACK:{
				String slot="%l___blob_"+(++ctx.blobSeq);
				block.emit(new yzrilyzr.niuuu.ir.inst.IRAlloc(slot,"#"+blob.data.length,yzrilyzr.niuuu.ir.IRType.PTR));
				block.emit(new yzrilyzr.niuuu.ir.inst.IRMemCopy(slot,"b:"+token,"#"+blob.data.length,false));
				return slot;
			}
			default: throw new RuntimeException("[段文件插入] 未知放置方式: "+blob.placement);
		}
	}
	public static String genArrayLiteral(NiuUuIRContext ctx){
		throw new RuntimeException("[IR] 数组字面量不应到达 IR：AST 阶段必须已降级为 new Array<T>(n)+逐元素赋值");
	}

	public static String genArrayLiteralRaw(NiuUuIRContext ctx){
		throw new RuntimeException("[IR] 数组字面量不应到达 IR：AST 阶段必须已降级为 new Array<T>(n)+逐元素赋值");
	}

	public static String genLambda(NiuUuIRContext ctx){
		throw new RuntimeException("IR 生成器暂不支持 lambda 表达式");
	}

}
