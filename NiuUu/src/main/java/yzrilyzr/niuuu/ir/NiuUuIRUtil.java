package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.InterfaceSlotTable;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.ir.inst.*;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.semantic.SemanticUtil;
import yzrilyzr.niuuu.semantic.TypeTraits;
import yzrilyzr.niuuu.symbol.*;
import java.util.*;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.typeNameOf;
/** 静态过程函数集合（DOP）：所有状态经 ctx 显式传递，无实例字段。 */
public final class NiuUuIRUtil{
	public static boolean isClassLike(NiuUuIRContext ctx,TypeSymbol ts){
		return !ts.isInterface&&!ts.isStruct&&!ts.isEnum;
	}

	public static IRType irTypeOfName(NiuUuIRContext ctx,String typeName){
		if(typeName==null) return IRType.I64;
		return switch(normalizeTypeName(typeName)){
			case "float32" -> IRType.F32;
			case "float64" -> IRType.F64;
			default -> IRType.I64;
		};
	}

	public static boolean isFloatType(NiuUuIRContext ctx,String t){
		return "float32".equals(t)||"float64".equals(t);
	}

	public static boolean isIntType(NiuUuIRContext ctx,String t){
		if(t==null) return false;
		return switch(t){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64","bool","char" -> true;
			default -> false;
		};
	}

	public static int numericRank(NiuUuIRContext ctx,String t){
		return switch(t){
			case "int8","uint8" -> 0;
			case "int16","uint16" -> 1;
			case "int32","uint32","char" -> 2;
			case "int64","uint64" -> 3;
			case "float32" -> 4;
			case "float64" -> 5;
			default -> -1;
		};
	}

	public static IRType irWidthType(NiuUuIRContext ctx,String t){
		if(t==null) return IRType.I64;
		return switch(t){
			case "int8","uint8" -> IRType.I8;
			case "int16","uint16" -> IRType.I16;
			case "int32","uint32","char" -> IRType.I32;
			default -> IRType.I64;
		};
	}

	public static String unboxedNumeric(NiuUuIRContext ctx,String t){
		// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
		String p=RuntimeTypes.unboxedTypeOf(t);
		return p!=null?p:t;
	}

	public static boolean intConstantFits(NiuUuIRContext ctx,long v,String to){
		return switch(to){
			case "int8" -> v>=-128&&v<=127;
			case "uint8" -> v>=0&&v<=255;
			case "int16" -> v>=-32768&&v<=32767;
			case "uint16","char" -> v>=0&&v<=65535;
			case "int32" -> v>=-2147483648L&&v<=2147483647L;
			case "uint32" -> v>=0&&v<=4294967295L;
			default -> false;
		};
	}

	public static boolean isIntTypeOrFloat(NiuUuIRContext ctx,String t){
		return isIntType(ctx,t)||isFloatType(ctx,t);
	}

	public static boolean isNullNode(NiuUuIRContext ctx,ASTNode n){
		return n!=null&&n.getType()==ASTType.VALUE_NULL;
	}

	public static String derefType(NiuUuIRContext ctx,String t){
		return t!=null&&t.endsWith("&")?t.substring(0,t.length()-1):t;
	}

	public static boolean isThisReturn(NiuUuIRContext ctx,ASTNode e){
		return e!=null&&e.getType()==ASTType.VALUE_THIS;
	}

	public static boolean isCastThisReturn(NiuUuIRContext ctx,ASTNode e){
		if(!(e instanceof FunctionCall fc)||!(fc.callee instanceof Identifier id)) return false;
		if(!"__niuuu_cast".equals(id.value)) return false;
		return fc.args!=null&&fc.args.args.size()>=2&&fc.args.args.get(fc.args.args.size()-1).getType()==ASTType.VALUE_THIS;
	}

	public static boolean isPureThisBorrow(NiuUuIRContext ctx,FunctionSymbol f){
		if(f==null||f.returnType==null||!f.returnType.endsWith("&")) return false;
		ASTNode d=f.declaration;
		ASTNode code=d instanceof FunctionDecl fd?fd.code:d instanceof ConstructorFuncDecl cd?cd.code:null;
		if(!(code instanceof CodeBlock cb)) return false;
		List<ASTNode> stmts=new ArrayList<>();
		for(ASTNode n: cb.nodes) if(n!=null) stmts.add(n);
		if(stmts.size()!=1) return false;
		if(!(stmts.get(0) instanceof ReturnStatement rs)) return false;
		// `return this` 与 `return 成员字段` 都是零开销借用 getter（规范 C-177）：
		// 借用的是接收者内部的字段地址，不产生 +1，调用点绝不能 release（否则
		// 把借用地址当对象释放，引用计数被打坏、读 [borrow+off] 得垃圾）。
		if(isThisReturn(ctx,rs.expr)||rs.expr instanceof yzrilyzr.niuuu.parser.nodes.MemberAccessExpr) return true;
		// `return d;` 里 d 是隐式 this 的字段（S1 绑成 FieldSymbol，AST 仍是 Identifier），
		// 同属零开销借用 getter（与 ArcOwnership 的隐式字段访问口径一致）。
		return rs.expr instanceof yzrilyzr.niuuu.parser.nodes.Identifier id
			   &&id.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.FieldSymbol;
	}

	public static String globalAccessorOriginalName(NiuUuIRContext ctx,VariableSymbol gv,boolean setter){
		String n=gv!=null&&gv.originalName!=null?gv.originalName:gv!=null?gv.name:"global";
		return n+(setter?"__set$":"__get$");
	}

	public static String globalAccessorLabel(NiuUuIRContext ctx,VariableSymbol gv,boolean setter){
		return "f_gacc_"+(setter?"set_":"get_")+(gv!=null?gv.name:"global");
	}

	public static String globalAccessorSig(NiuUuIRContext ctx,VariableSymbol gv,boolean setter){
		return setter&&gv!=null&&gv.typeName!=null?"("+gv.typeName+")":"()";
	}

	public static boolean[] stringLiteralFlags(NiuUuIRContext ctx,ArgumentList args){
		if(args==null||args.args==null) return new boolean[0];
		boolean[] out=new boolean[args.args.size()];
		for(int i=0;i<out.length;i++){
			ASTNode a=args.args.get(i);
			out[i]=a!=null&&(a.getType()==ASTType.LITERAL_STRING);
		}
		return out;
	}

	public static String staticFieldAccessorOriginalName(NiuUuIRContext ctx,FieldSymbol f,boolean setter){
		return f.name+(setter?"__set$":"__get$");
	}

	public static String staticFieldAccessorLabel(NiuUuIRContext ctx,String typeRuntimeName,String fieldName,boolean setter){
		return "c_sfa_"+(setter?"set_":"get_")+typeRuntimeName+"_"+fieldName;
	}

	public static List<ASTNode> initArgs(NiuUuIRContext ctx,InitializerEntry ie){
		List<ASTNode> l=new ArrayList<>();
		if(ie!=null){
			if(ie.args!=null&&ie.args.args!=null) l.addAll(ie.args.args);
			else if(ie.expr!=null) l.add(ie.expr);
		}
		return l;
	}

	public static TypeInfo castTargetInfoOf(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.args==null||fc.args.args.size()!=2) return null;
		if(!(fc.callee instanceof Identifier id)||!yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.CAST_FUNC.equals(id.value)) return null;
		ASTNode t=fc.args.args.get(0);
		return t instanceof TypeInfo ti?ti:null;
	}

	public static boolean isNativeSymbol(NiuUuIRContext ctx,FunctionSymbol fn){
		if(fn.isNative) return true;
		String nm=fn.originalName!=null?fn.originalName:fn.name;
		return nm.startsWith("vm_");
	}

	public static String methodSig(NiuUuIRContext ctx,FunctionSymbol m){
		return "("+String.join(",",m.argTypes())+")";
	}

	public static boolean declaresTemplateParams(NiuUuIRContext ctx,FunctionSymbol fs){
		if(fs==null||fs.isTemplateInstance||fs.templateSubst!=null) return false;
		if(!fs.templateParams.isEmpty()) return true;
		return fs.declaration instanceof FunctionDecl fd&&!fd.templateTypeName.isEmpty();
	}

	public static boolean sameTemplateSubst(NiuUuIRContext ctx,Map<String,String> a,Map<String,String> b){
		if(a==null||b==null) return a==b;
		return a.equals(b);
	}

	public static boolean isMethodLevelTemplate(NiuUuIRContext ctx,FunctionSymbol m){
		if(m==null) return false;
		if(!m.templateParams.isEmpty()) return true;
		if(m.declaration instanceof FunctionDecl fd){
			return !fd.templateTypeName.isEmpty();
		}
		return false;
	}

	public static String nullArgHint(NiuUuIRContext ctx,List<String> argTypes){
		if(argTypes==null) return "";
		int idx=-1;
		for(int i=0;i<argTypes.size();i++){
			if("null".equals(argTypes.get(i))){
				idx=i;
				break;
			}
		}
		if(idx<0) return "";
		return "；第 "+(idx+1)+" 个实参是 null 字面量：null 不携带类型信息，不能用来推导模板形参 T。"+"请改用显式类型（如 cast<Object>(null) / 声明为具体类型的变量），"+"或由被调方声明专门的 null 重载：`fn f(null){...}` 与 `fn f(val: Object){...}` 是两个独立重载";
	}

	public static String genericArg0(NiuUuIRContext ctx,String t){
		if(t==null) return null;
		int lt=t.indexOf('<');
		int gt=t.lastIndexOf('>');
		if(lt<=0||gt<=lt) return null;
		return t.substring(lt+1,gt).trim();
	}

	public static boolean isGenericTypeName(NiuUuIRContext ctx,String t){
		return t!=null&&t.indexOf('<')>0&&t.lastIndexOf('>')>t.indexOf('<');
	}

	public static boolean isCompareOp(NiuUuIRContext ctx,String op){
		if(op==null) return false;
		return switch(op){
			case "==","!=","<","<=",">",">=" -> true;
			default -> false;
		};
	}

	public static boolean isUnresolvedTemplateParam(NiuUuIRContext ctx,String t){
		// 未替换的模板参数通常是单字母大写（T/E/K/V/N…）；且符号表未登记为真实类型。
		if(t==null||t.length()!=1||!Character.isUpperCase(t.charAt(0))) return false;
		return ctx.symbolTable.getType(t)==null&&structTypeNameOrNull(ctx,t)==null;
	}

	public static String constructTypeNameOf(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.callee==null) return null;
		String base=null;
		List<TypeInfo> targs=null;
		if(fc.callee instanceof TypeInfo ti){
			base=ti.name!=null?ti.name.value:null;
			targs=ti.templateTypeName;
		}
		else if(fc.callee instanceof Identifier id){
			// 源码 `C(args)` 经 S1 后 callee 常是标识符（resolvedSymbol 指向 TypeSymbol），
			// genFunctionCall 也是按 calleeName 查 TypeSymbol 决定走构造路径。
			base=id.value;
			targs=fc.templateTypeName;
		}
		if(base==null||base.isEmpty()) return null;
		if(targs!=null&&!targs.isEmpty()){
			StringBuilder sb=new StringBuilder(base).append("<");
			for(int i=0;i<targs.size();i++){
				if(i>0) sb.append(",");
				sb.append(typeNameOf(ctx.dict,targs.get(i)));
			}
			String full=sb.append(">").toString();
			if(ctx.symbolTable.getType(full)!=null) return full;
		}
		return ctx.symbolTable.getType(base)!=null?base:null;
	}

	public static String stdObject(NiuUuIRContext ctx){return ctx.symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);}

	public static boolean matchesHardware(NiuUuIRContext ctx,String typeName,String hwType){
		if(typeName==null) return false;
		if(typeName.equals(hwType)||stdObject(ctx).equals(typeName)) return true;
		java.util.Set<String> seen=new java.util.HashSet<>();
		java.util.List<String> queue=new java.util.ArrayList<>();
		TypeSymbol h=ctx.symbolTable.getType(hwType);
		if(h!=null) queue.addAll(h.interfaces);
		while(!queue.isEmpty()){
			String it=queue.remove(0);
			if(typeName.equals(it)) return true;
			if(!seen.add(it)) continue;
			TypeSymbol ts=ctx.symbolTable.getType(it);
			if(ts!=null) queue.addAll(ts.interfaces);
		}
		return false;
	}

	public static NiuUuIRObject generate(NiuUuIRContext ctx,NiuUuASTRoot root){
		ctx.irObject=new NiuUuIRObject();
		// 模块级 uncaught handler 槽：每个源文件都登记（linker 用 putIfAbsent 合并），
		// 初值 0（未注册）。_trap_dispatch_ 的无捕获路径读它，非空则间接调用。
		NiuUuIRGlobal uh=new NiuUuIRGlobal();
		uh.label=NiuUuIRContext.UNCAUGHT_HANDLER_GLOBAL;
		uh.initializer=new yzrilyzr.niuuu.parser.nodes.NumberLiteral("0");
		ctx.irObject.globals.putIfAbsent(uh.label,uh);
		// linker 只给符号表里的全局分配 rw 槽：这里同步注册（函数指针 → 8 字节）。
		if(ctx.symbolTable.getGlobal(NiuUuIRContext.UNCAUGHT_HANDLER_GLOBAL)==null)
			ctx.symbolTable.defineGlobal(NiuUuIRContext.UNCAUGHT_HANDLER_GLOBAL,"__niuuu_uncaught_handler_","("+stdObject(ctx)+")->void");
		ctx.root=root;
		// 顶层可见性：本文件生成期间，非 public 类型按本源文件解析
		String savedSource=ctx.symbolTable.currentSource;
		ctx.symbolTable.currentSource=ctx.root!=null?ctx.root.sourceName:null;
		try{
			visitRoot(ctx);
		}finally{
			ctx.symbolTable.currentSource=savedSource;
		}
		// COMDAT 模板模型（项目依赖）：外部依赖的模板实例（Array<Box> 等）在本模块被使用时，
		// 其实例方法（含接口实现方法）由使用方生成代码 —— 供 VTable 填槽与直调
		NiuUuIREmit.emitExternalTemplateInstanceMethods(ctx);
		// AST 单态化把模板实例挂到**外部**类型的符号表上（PrintStream.println<int32>、
		// System.arraycopy<int32>、String.valueOf<int32>）：代码由本模块生成（同 COMDAT）。
		NiuUuIREmit.emitForeignOwnerTemplateMethods(ctx);
		// 释放桩（VTable 末尾隐藏槽指向它）：按**本模块拥有 ClassMeta 的全部类型**补一遍。
		NiuUuIREmit.emitAllReleaseStubs(ctx);
		// 释放派发函数（每模块一份）：release 点只发一条 call，避免把 10 条取槽指令
		// 内联到几万个释放点上（实测会让产物多 15%）。
		NiuUuIREmit.emitReleaseDispatchFunc(ctx);
		// 释放一个对象的固定流程（计数/派发/free）也收成一份，释放点只发一条 call。
		NiuUuIREmit.emitReleaseObjFunc(ctx);
		// IR 层优化管线（DCE → ARC 借用消除 → 死块清理 → 局部寄存器化 → 循环不变量提升）
		// 顶层语句已被 AST Lowering 收进 `_module_load_` 函数（普通函数），所以没有
		// "模块加载专用"的优化入口。
		for(NiuUuIRCodeBlock f: ctx.irObject.codes.values()){
			NiuUuIROptimizer.optimize(f);
		}
		// 诊断开关：`MALA_IR_DUMP=<子串>` 打印函数名含该子串的**最终 IR**（优化后）。
		// ARC 计数失衡、表达式降级错误这类问题看 IR 比看反汇编快得多。
		String dump=System.getenv("MALA_IR_DUMP");
		if(dump!=null&&!dump.isEmpty()){
			for(var e: ctx.irObject.codes.entrySet()){
				if(!e.getKey().contains(dump)) continue;
				System.err.println("[ir] ==== "+e.getKey());
				for(IRInstruction in: e.getValue().irInstructions) System.err.println("[ir]   "+in);
			}
		}
		return ctx.irObject;
	}

	public static void visitRoot(NiuUuIRContext ctx){
		// 类型声明（类 / 结构体 / 接口 / 枚举）：AST 里已经没有这些节点了 ——
		// NiuUuASTToIRPrep 把它们从 root.nodes 摘掉（IR 只认 FUNC_DECL / VAR_STMT /
		// TYPE_INFO / GLOBAL_VAR）。改为**从符号表查询**「本源文件声明了哪些类型」，
		// 按源码顺序发射对象布局 / 方法 / 释放桩。
		NiuUuIREmit.emitTypeDeclsFromSymbols(ctx);
		for(ASTNode n: ctx.root.nodes){
			if(n==null) continue;
			switch(n.getType()){
				case VAR_STMT -> NiuUuIREmit.emitTopLevelGlobalVal(ctx,(ValueDeclStatement)n);
				case TYPE_ALIAS -> {
					// typealias 是编译期透明展开（语义层已记 aliasTarget），不生成任何代?
				}
				case FUNC_DECL -> NiuUuIREmit.emitGlobalFunction(ctx,(FunctionDecl)n);
				case EXPORT -> {
					// export 语句只影响符号表导出标记（语义层已处理），无需生成代码
				}
				case IMPORT -> {
					// import 语句只影响编译期可见性（S1 已注册 ImportSymbol，调用解析
					// 靠依赖模块注册的外部符号 + ownerModule 判断跨模块调用），无需生成代码
				}
				default -> throw new RuntimeException(
						"[IR] 顶层出现了可执行语句 "+n.getType()+"：语法糖必须在 AST Lowering 全部消掉（顶层语句应已收进 "+yzrilyzr.niuuu.semantic.NiuUuModuleLoadLowering.FUNCTION_NAME+" 函数）  "+n.toSource(
								new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
			}
		}
	}

	public static Long constGlobalValue(NiuUuIRContext ctx,VariableSymbol gv){
		if(gv==null||!gv.isConst) return null;
		if(!(gv.declaration instanceof ValueDeclarator)) return null;
		ASTNode init=((ValueDeclarator)gv.declaration).initializer;
		if(init==null) return null;
		if(init.getType()==ASTType.LITERAL_NUMBER){
			String v=((NumberLiteral)init).value;
			try{
				// 整数返回原值；浮点返回 IEEE 位模式（rodata 常量按 64 位寄存器表示存储）
				return yzrilyzr.mala.CodeUtil.literalBits(v);
			}catch(NumberFormatException e){
				return null;
			}
		}
		if(init.getType()==ASTType.LITERAL_BOOL){
			return ((BooleanLiteral)init).value?1L:0L;
		}
		if(init.getType()==ASTType.LITERAL_CHAR){
			return (long)((CharLiteral)init).value.charAt(0);
		}
		if(init.getType()==ASTType.VALUE_NULL) return 0L;
		return null;
	}

	public static long typeIdOf(NiuUuIRContext ctx,String typeName){
		// 非 public 类型运行期用「名字@源文件」标识（与链接器一致），否则不同源文件的
		// 同名私有类型会共用 type_id（catch / instanceof 精确匹配会串）
		TypeSymbol t=ctx.symbolTable.getType(typeName);
		return TypeMeta.typeId(t!=null?t.runtimeName():typeName);
	}

	public static String classMetaRef(NiuUuIRContext ctx,String typeName){
		TypeSymbol t=ctx.symbolTable.getType(typeName);
		return "&a:"+TypeMeta.classMetaName(t!=null?t.runtimeName():typeName);
	}

	public static String classMetaRefForObject(NiuUuIRContext ctx,String typeName){
		return classMetaRef(ctx,typeName);
	}

	public static boolean isStaticConstStringRef(NiuUuIRContext ctx,MemberAccessExpr ma){
		if(ma==null||ma.object==null||ma.member==null||ma.member.value==null) return false;
		if(ma.object.getType()!=ASTType.IDENTIFIER) return false;
		Identifier objId=(Identifier)ma.object;
		if(objId.value==null) return false;
		TypeSymbol ts=ctx.symbolTable.getType(objId.value);
		if(ts==null) return false;
		FieldSymbol sf=ts.staticFields.get(ma.member.value);
		if(sf==null||!sf.hasConstString||sf.constStringValue==null) return false;
		if(structTypeNameOrNull(ctx,sf.typeName)!=null) return false;
		return externalStaticFieldAccessor(ctx,ts,sf,false)==null;
	}

	public static boolean isOwnedExpr(NiuUuIRContext ctx,ASTNode expr){
		if(expr==null) return false;
		switch(expr.getType()){
			case EXPR_NEW:
				return true;
			case LITERAL_FILE_BLOB:
				// 段文件插入的字节数组是模块段里的静态数据，不参与 ARC
				return false;
			case LITERAL_STRING:
				// 这里残留的字符串字面量是 **rodata string_t***（例如
				// new String("123", UTF8) 的 byte* 实参 / native 函数的 byte* 实参），
				// 不是堆上的 String 对象，不能 release/free。普通 String 实参在
				// AST Lowering 已改写成 new String(rodata, UTF8)，那是一个 EXPR_NEW。
				return false;
			case LITERAL_ARRAY:
				// 数组字面量 = new Array（对象头 strong_ref=1，元素由数组持有）
				return true;
			case MEMBER_ACCESS:{
				// C-151：`Type.MEMBER` 形态的**静态 String 常量**（enum String 成员
				// `StrEnum.A` / `static const NAME = "..."`）在 IR 里不是读 rw 槽，
				// 而是**内联展开成 `new String(rodata, UTF8)`**（见 genExpr 静态成员分支：
				// 这些字段 hasConstString，不分配 rw 槽，也没有跨模块访问器）。
				// 每次求值都是一个新对象（+1 自有），以前这里返回 false 当"借用"，
				// 于是调用点不释放 → String + 它的 codePoints Array<int32> + 数据块全部泄漏。
				return isStaticConstStringRef(ctx,(MemberAccessExpr)expr);
			}
			case EXPR_TERNARY:{
				// 对齐旧 lastOwned 语义：绑定点看到的是「最后生成的分支（falseExpr）」的状态；
				// 字符串字面量分支在 IR 层保证物化为 new String（ternaryStringBranch），+1 随结果转移
				TernaryExpr te=(TernaryExpr)expr;
				if(te.falseExpr!=null&&te.falseExpr.getType()==ASTType.LITERAL_STRING) return true;
				return isOwnedExpr(ctx,te.falseExpr);
			}
			case STATIC_CAST:{
				// 显式装箱 cast<Integer>(1) / cast<Object>(1)：产生新装箱对象（+1）
				StaticCast sc=(StaticCast)expr;
				String from=inferArgType(ctx,sc.expr);
				String to=sc.type!=null&&sc.type.name!=null?normalizeTypeName(sc.type.name.value):null;
				if(from!=null&&to!=null){
					if(TypeTraits.isBoxed(ctx.dict,to)) return isIntTypeOrFloat(ctx,from);
					if(stdObject(ctx).equals(to)) return isIntTypeOrFloat(ctx,from);
				}
				return false;
			}
			case EXPR_BINARY:{
				// 运算符重载已在 AST Lowering 阶段变成普通调用（`a.operator+(b)` / 全局
				// `operator+(a,b)`），IR 不再做运算符重载解析 —— 走到这里的二元表达式
				// 只剩数值运算，结果不持有引用。字符串拼接的自有判定走 FUNC_CALL 分支。
				return false;
			}
			case FUNC_CALL:{
				if(isBorrowedMethodCall(ctx,expr)) return false;
				FunctionCall ownedCall=(FunctionCall)expr;
				// `cast<T>(e)` 已降级为内建调用：只有**显式装箱**（基本类型 → 包装类 /
				// 转 Object）产生新对象（+1），其余引用/指针/数值转换都是借用原值。
				// 判据必须与 genCast 的装箱分支逐条一致，否则「发射算自有、判定算借用」
				// 会单边失衡（多 retain → 泄漏 / 少 retain → 悬垂）。
				TypeInfo castTo=castTargetInfoOf(ctx,ownedCall);
				if(castTo!=null){
					String cto=castTo.name!=null?normalizeTypeName(castTo.name.value):null;
					String cfrom=inferArgType(ctx,ownedCall.args.args.get(1));
					if(cto!=null&&cfrom!=null){
						if(TypeTraits.isBoxed(ctx.dict,cto)) return isIntTypeOrFloat(ctx,cfrom);
						if(stdObject(ctx).equals(cto)) return isIntTypeOrFloat(ctx,cfrom);
					}
					return false;
				}
				// 类型名构造调用 `T(args)`（C-153：与 new T(args) 等价）产生新对象
				// +1。必须在这里认出来，否则 var/return/实参路径会当成借用临时量
				// 多 retain 一次，函数退出时少一次 release（实测泄漏 1 块）。
				String ct=constructTypeNameOf(ctx,ownedCall);
				if(ct!=null){
					TypeSymbol cts=ctx.symbolTable.getType(ct);
					if(cts!=null&&isClassLike(ctx,cts)) return true;
				}
				// 运算符 Lowering 后产生的是普通全局/成员函数调用，但名字是
				// operator+ 等。这里直接按解析后的符号判断返回值是否 owned，
				// 避免链式 "a" + b + c 中中间结果被当成借用而不释放。
				List<String> opAts=new ArrayList<>();
				if(ownedCall.args!=null){
					for(ASTNode arg: ownedCall.args.args) opAts.add(inferArgType(ctx,arg));
				}
				String opRt=null;
				if(ownedCall.callee instanceof Identifier id&&id.value!=null&&id.value.startsWith("operator")){
					for(FunctionSymbol f: ctx.symbolTable.findFunctionsByOriginalName(id.value)){
						if(!f.templateParams.isEmpty()) continue;
						if(f.params.size()!=opAts.size()) continue;
						if(f.matches(opAts,ctx.symbolTable)){
							opRt=f.returnType;
							break;
						}
					}
				}
				else if(ownedCall.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.value!=null&&ma.member.value.startsWith(
						"operator")&&ma.member.resolvedSymbol instanceof FunctionSymbol f){
					opRt=f.returnType;
				}
				if(opRt!=null){
					String rn=normalizeTypeName(opRt);
					return !rn.endsWith("&")&&isRefType(ctx,rn);
				}
				// 显式模板调用 `getArr<int>()`：callRawReturnType 只按实参推导 T，
				// 无实参时拿到未替换的 `T[]`/`Array<T>`，会被误判成非自有值 → 调用点
				// 多 retain 一次，返回的数组对象+data 泄漏。这里按显式实例符号取返回类型。
				// 隐式模板调用 `copyArr(a,32)`：callee 是普通 Identifier，模板参数靠
				// 实参推导；callRawReturnType 可能留下未替换的 `T[]`，先按模板形参
				// 返回类型判断“可能返回引用/数组”，避免调用点额外 retain。
				if(ownedCall.templateRef||!ownedCall.templateTypeName.isEmpty()||ownedCall.callee instanceof TypeInfo){
					java.util.List<String> ta=templateArgsOf(ctx,ownedCall);
					// 泛型模板体里的 `T(...)` / 未确定实参的调用不能在声明期
					// 实例化/物化（会把形式参数 T 带进 ClassMeta）。
					boolean concrete=ta!=null&&!ta.isEmpty();
					if(concrete){
						for(String x: ta){
							if("T".equals(x)||"U".equals(x)||"E".equals(x)||"K".equals(x)||"V".equals(x)){
								concrete=false;
								break;
							}
						}
					}
					if(concrete&&ownedCall.callee instanceof TypeInfo ti&&ti.name!=null){
						FunctionSymbol tpl=findTemplateFunction(ctx,ti.name.value);
						if(tpl!=null){
							String r=substitutedReturnOf(ctx,tpl,ownedCall,null);
							if(r!=null) return !r.endsWith("&")&&isRefType(ctx,r);
						}
					}
					if(concrete&&ownedCall.callee instanceof Identifier){
						FunctionSymbol inst=explicitTemplateRef(ctx,ownedCall);
						if(inst!=null&&inst.returnType!=null){
							String r=normalizeTypeName(inst.returnType);
							if(r.endsWith("&")) return false;
							return isRefType(ctx,r);
						}
					}
				}
				String rt=callRawReturnType(ctx,ownedCall);
				if(rt!=null){
					rt=normalizeTypeName(rt);
					if(rt.endsWith("&")) return false;
					if(rt.endsWith("[]")) return true;
					if(isRefType(ctx,rt)) return true;
				}
				// 方法/静态模板调用的返回类型可能未在签名里替换（MyUtil.copyOf
				// 返回 T[]）；按块内最终推断把数组返回视为 owned。
				String inferred=inferArgType(ctx,ownedCall);
				return inferred!=null&&!inferred.endsWith("&")&&(inferred.endsWith("[]"));
			}
			default:
				return false;
		}
	}

	public static String callRawReturnType(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.callee==null) return null;
		// 类型名构造调用（callee 也可能是标识符）：返回类型就是被构造的类型。
		String ct=constructTypeNameOf(ctx,fc);
		if(ct!=null) return ct;
		java.util.List<String> callArgTypes=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode arg: fc.args.args) callArgTypes.add(inferArgType(ctx,arg));
		}
		if(fc.callee instanceof Identifier){
			String cname=((Identifier)fc.callee).value;
			if(cname!=null&&cname.startsWith("__niuuu_")) return null;
			Symbol sym=((Identifier)fc.callee).resolvedSymbol;
			if(sym instanceof FunctionSymbol){
				FunctionSymbol real=realFunctionSymbol(ctx,(FunctionSymbol)sym);
				String rt=templateCallReturnType(ctx,real,callArgTypes);
				if(rt!=null) return rt;
			}
			// 兜底：S2 未回填 / 只回填了作用域占位符时，按名称 + 实参类型重载解析
			FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,cname,callArgTypes.size(),callArgTypes);
			String rt2=templateCallReturnType(ctx,fs,callArgTypes);
			if(rt2!=null) return rt2;
			// 裸方法调用（hashCode() 等）：按当前类解析
			if(ctx.currentOwnerType!=null){
				TypeSymbol ots=ctx.symbolTable.getType(ctx.currentOwnerType);
				FunctionSymbol bare=ots!=null?findMethodByName(ctx,ots,cname):null;
				String rt3=templateCallReturnType(ctx,bare,callArgTypes);
				if(rt3!=null) return rt3;
				// 同类**模板**静态方法的裸调用（`abs(x)` 写在 Math 自己的方法体里）
				FunctionSymbol tpl=findStaticTemplateMethod(ctx,ots,cname,callArgTypes.size());
				return templateCallReturnType(ctx,tpl,callArgTypes);
			}
			return null;
		}
		if(fc.callee instanceof MemberAccessExpr ma){
			if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol ms){
				FunctionSymbol real=realFunctionSymbol(ctx,ms);
				String rt=templateCallReturnType(ctx,real,callArgTypes);
				if(rt!=null) return rt;
			}
			// 兜底：按对象类型查方法（模板实例里 member 可能未回填）
			String owner=inferOwnerType(ctx,ma.object);
			if(owner==null&&ma.object!=null&&ma.object.getType()==ASTType.STATIC_CAST){
				// C-151：`cast<CastDog>(d).bark()` 的接收者类型是**转换目标类型**。
				// ⚠ 只在这里兜、**不要**加成 inferOwnerType 的 STATIC_CAST 分支：
				// inferOwnerType 同时被 resolveFieldOffset 用来算字段偏移，给它加分支
				// 会让 `cast<T>(x).f` 的偏移按目标类型算，ListProbe 直接段错误。
				StaticCast sc=(StaticCast)ma.object;
				if(sc.type!=null&&sc.type.name!=null) owner=normalizeTypeName(sc.type.name.value);
			}
			if(owner==null&&ma.object instanceof FunctionCall castCall){
				// `cast<T>(e)` 已降级成内建调用（NiuUuASTCastLowering）：
				// `cast<CastDog>(d).bark()` 的接收者类型同样是**转换目标类型**。
				// 与上面 STATIC_CAST 分支同样的理由：只在这里兜，不进 inferOwnerType
				// （那个还被 resolveFieldOffset 用来算字段偏移）。
				TypeInfo cti=castTargetInfoOf(ctx,castCall);
				if(cti!=null&&cti.name!=null) owner=normalizeTypeName(cti.name.value);
			}
			if(owner!=null){
				TypeSymbol ts=ctx.symbolTable.getType(owner);
				FunctionSymbol f=ts!=null?findMethodByName(ctx,ts,ma.member.value):null;
				String rt=templateCallReturnType(ctx,f,callArgTypes);
				if(rt!=null) return rt;
				// 静态模板方法（`Math.min(3,7)`）：成员表里只有模板原始符号，返回类型是 T，
				// 必须按实参推导后替换，否则 `"min=" + Math.min(3,7)` 的类型推不出来
				FunctionSymbol stpl=findStaticTemplateMethod(ctx,ts,ma.member.value,callArgTypes.size());
				return templateCallReturnType(ctx,stpl,callArgTypes);
			}
		}
		return null;
	}

	public static String templateCallReturnType(NiuUuIRContext ctx,FunctionSymbol f,List<String> argTypes){
		if(f==null||f.returnType==null) return null;
		if(f.templateParams.isEmpty()) return (f.returnType);
		List<String> tps=new ArrayList<>(f.templateParams);
		List<String> targs=deduceTemplateArgs(ctx,f,argTypes);
		if(targs==null||targs.size()!=tps.size()) return (f.returnType);
		Map<String,String> subst=new HashMap<>();
		if(f.templateSubst!=null) subst.putAll(f.templateSubst);
		for(int i=0;i<tps.size();i++){
			if(tps.get(i)!=null&&targs.get(i)!=null) subst.put(tps.get(i),targs.get(i));
		}
		return (yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(f.returnType,subst));
	}

	public static boolean hasOwner(NiuUuIRContext ctx,ASTNode expr){
		if(expr==null) return false;
		switch(expr.getType()){
			case VALUE_THIS:
			case IDENTIFIER:
				return true;
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)expr;
				return hasOwner(ctx,ma.object);
			}
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)expr;
				return hasOwner(ctx,se.array);
			}
			case EXPR_UNARY:{
				// `*(x.operator[](i))`（AST Lowering 展开后的元素访问）：
				// 元素槽借用的持有者是**容器**，不是调用结果本身
				UnaryExpr ue=(UnaryExpr)expr;
				if("*".equals(ue.op)&&ue.operand instanceof FunctionCall fc&&fc.callee instanceof MemberAccessExpr ma){
					return hasOwner(ctx,ma.object);
				}
				return false;
			}
			case FUNC_CALL:{
				// C-178：`cast<T&>(raw)` / `cast<T&>(obj)` 是显式重解释，底层指针的持有者
				// 就是**源表达式**的持有者（裸指针由程序员管理，对象引用由变量持有）。
				// `cast<T&>(new T())` 的源无持有者 → 仍然拒绝，借用逃逸规则不放松。
				if(expr instanceof FunctionCall cf){
					TypeInfo ci=castTargetInfoOf(ctx,cf);
					if(ci!=null&&ci.isRefer&&cf.args!=null&&cf.args.args.size()==2) return hasOwner(ctx,cf.args.args.get(1));
				}
				// C-177：`var c: Data& = a.getBorrow()` —— 借用返回方法调用（T&）借用自
				// **接收者对象**，不是调用结果临时量。只要接收者有持有者，借用就安全。
				// 只认返回类型带 & 的实例方法调用；普通引用返回调用（getData(): Data）
				// 仍是临时量，继续判无持有者（借用它会悬空，IR 原行为不变）。
				if(isBorrowedMethodCall(ctx,expr)&&expr instanceof FunctionCall fc&&fc.callee instanceof MemberAccessExpr ma) return hasOwner(ctx,ma.object);
				return false;
			}
			default:
				return false;
		}
	}

	public static boolean isElementSlotRef(NiuUuIRContext ctx,ASTNode e){
		if(!(e instanceof UnaryExpr ue)||!"*".equals(ue.op)) return false;
		if(!(ue.operand instanceof FunctionCall fc)||!(fc.callee instanceof MemberAccessExpr ma)||ma.member==null) return false;
		Symbol ms=ma.member.resolvedSymbol;
		return ms instanceof FunctionSymbol f&&"operator[]".equals(f.originalName);
	}

	public static boolean isRefType(NiuUuIRContext ctx,String typeName){
		if(typeName==null||typeName.isEmpty()) return false;
		if("null".equals(typeName)||"auto".equals(typeName)) return false;
		if(typeName.endsWith("*")) return false;
		// 统一到 TypeTraits（含跨源兜底）；enumAsRef=false 保留原「enum 一律非引用」语义。
		return TypeTraits.isRef(ctx.symbolTable,typeName,false);
	}

	public static void startFunctionCleanup(NiuUuIRContext ctx,NiuUuIRCodeBlock block){
		// 每个函数重置（槽号是函数局部的，跨函数残留会误 release 别的槽）。
		ctx.pendingTryCleanups=new java.util.ArrayList<>();
		ctx.functionCleanupLocals=new java.util.ArrayList<>();
		String label="L_fnclean_"+freshLabel(ctx);
		block.functionExc=true;
		block.functionCleanupLabel=label;
		block.emit(new IRExcPush(label));
	}

	public static void endFunctionCleanup(NiuUuIRContext ctx,NiuUuIRCodeBlock block){
		// C-158：try 层的 cleanup 已在 emitToCodeBlock 的 TRY_STMT 分支里就地生成，
		// 这里只负责**函数级**展开清理：异常穿越本函数帧时释放已登记的局部引用。
		// 旧实现曾在这里再遍历 pendingTryCleanups 发一遍 cleanup 标签，与 inline
		// 那份重复发射（同一标签两份代码 → 链接冲突/重复 release），这是当初
		// 整个禁用函数级清理的原因；现在删掉重复那份，只保留函数级部分。
		ctx.pendingTryCleanups.clear();
		block.functionCleanupLocals=new java.util.ArrayList<>(ctx.functionCleanupLocals);
		// 函数入口把所有 ARC 局部槽清零：trap 可能发生在声明之前，
		// cleanup 不能拿 0xcc 毒值去 release。
		int zeroAt=1;
		java.util.HashSet<String> zeroed=new java.util.HashSet<>();
		for(String[] e: block.functionCleanupLocals){
			if(e==null||e.length<4||!"ref".equals(e[2])) continue;
			if(!zeroed.add(e[3])) continue;
			block.irInstructions.add(zeroAt++,new IRAssign(e[3],IRBinaryOp.MOVE,"#0",null,IRType.I64));
		}
		block.emit(new IRLabel(block.functionCleanupLabel));
		// _trap_dispatch_ has already popped this frame; do not push r0
		// because that shifts sp-relative local slots by 8 bytes.
		// release 会 call __rel$obj 破坏 r0（异常载荷），用帧内槽保护。
		String excSave=localSlotName(ctx,block,"_fnclean_exc_"+freshLabel(ctx));
		block.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excSave,false));
		java.util.HashSet<String> seen=new java.util.HashSet<>();
		for(int i=block.functionCleanupLocals.size()-1;i>=0;i--){
			String[] e=block.functionCleanupLocals.get(i);
			if(e==null||e.length<4||!"ref".equals(e[2])) continue;
			String slot=e[3];
			if(!seen.add(slot)) continue;
			// release 后置 null：正常路径若已 release 过，展开不会重复释放。
			NiuUuIRARC.arcDropLocalNull(ctx,e,block);
		}
		block.emit(new yzrilyzr.niuuu.ir.inst.IRMoveR0(excSave,true));
		block.emit(new IRRethrow(false));
	}

	public static String newTemp(NiuUuIRContext ctx){
		return "%t"+(NiuUuIRContext.TEMP_SEQ.getAndIncrement());
	}

	public static int structSizeOf(NiuUuIRContext ctx,String typeName){
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		return ts!=null&&ts.typeLayout!=null&&ts.typeLayout.size>0?ts.typeLayout.size:8;
	}

	public static String allocStructTemp(NiuUuIRContext ctx,String typeName,NiuUuIRCodeBlock block){
		int size=structSizeOf(ctx,typeName);
		String name="%s"+NiuUuIRContext.STRUCT_SEQ.getAndIncrement();
		block.emit(new IRAlloc(name,"#"+size,IRType.PTR));
		for(int off=0;off<size;off+=8){
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,name+"+"+off,"#0",IRType.I64));
		}
		NiuUuIRARC.arcRegisterStructTemp(ctx,name,typeName);
		return name;
	}

	public static String structComparableType(NiuUuIRContext ctx,BinaryExpr expr,NiuUuIRCodeBlock block){
		String lt=inferTypeInBlock(ctx,expr.left,block);
		String rt=inferTypeInBlock(ctx,expr.right,block);
		if(lt==null||rt==null) return null;
		TypeSymbol l=ctx.symbolTable.getType(lt);
		TypeSymbol r=ctx.symbolTable.getType(rt);
		if(l==null||r==null||!l.isStruct||!r.isStruct) return null;
		return l.name.equals(r.name)?l.name:null;
	}

	public static String thisOperand(NiuUuIRContext ctx){
		return "%p0";
	}

	public static String lvalueAddressOf(NiuUuIRContext ctx,ASTNode a,NiuUuIRCodeBlock block){
		if(a==null) return null;
		if(a.getType()==ASTType.EXPR_UNARY){
			// `*p` 是 lvalue，它的地址就是 p 的值（AST Lowering 把重载 `arr[i]`
			// 展开成 `*(arr.operator[](i))`，`&arr[i]` 走这里）
			UnaryExpr ue=(UnaryExpr)a;
			if("*".equals(ue.op)){
				String t=derefOperandType(ctx,ue.operand,block);
				if(t!=null&&(t.endsWith("&")||t.endsWith("*"))) return NiuUuIRGen.genExpr(ctx,ue.operand,block);
				return null;
			}
		}
		if(a.getType()==ASTType.VALUE_THIS){
			// Java API 风格 `return this;`（StringBuilder.append 等）：this 就是方法的
			// 首个参数（%p0，对象指针槽），其地址可直接作引用返回。
			return thisOperand(ctx);
		}
		if(a.getType()==ASTType.IDENTIFIER){
			Identifier id=(Identifier)a;
			// 引用形参转发：`fn h(..., moves: int&){ h(..., moves); }`
			// %pN 槽里存的已经是地址，不能再对这个标识符做局部变量取地址。
			String param=ctx.paramMap.get(id.value);
			String paramType=ctx.paramTypes.get(id.value);
			if(param!=null&&paramType!=null&&paramType.endsWith("&")) return param;
			String local=block!=null?block.localSlots.get(id.value):null;
			if(local!=null){
				String lt=block.localTypes.get(id.value);
				// ①②　槽里存的**本来就是地址**：引用/指针局部（T&/T*，槽存被引用者地址）、
				// 引用类型局部（class/Array/String，槽存对象指针）——取地址 = 取槽里的值。
				if(lt!=null&&(lt.endsWith("&")||lt.endsWith("*")||isRefType(ctx,lt))){
					return NiuUuIRGen.genExpr(ctx,a,block);
				}
				// ③ 基本类型 / 值语义 struct 局部：槽里放的是**值**，地址要靠 LEA
				//   （IRAddrOf → 对象生成器 LOAD_MEM_BASE_FRAME + LOAD_EFFECTIVE_ADDRESS）。
				//   直接返回槽名不行：槽名当操作数用时会被"读值"。
				//   ★ 偏移修正：局部槽一律 8 字节，且 STORE_TO_STACK_POINTER 是**大端 8 字节**写，
				//   所以 int32 的值实际落在槽的最后 4 字节（slot+4）。引用按声明宽度（4 字节）
				//   读写，必须指向 slot+(8-宽度)，否则 `v = v+1` 改的是高半部分（实测 a 一直是 10）。
				// 标量局部现在按声明宽度存在 slot 基址（见 scalarLocalRead/Store），
				// 取地址就是 slot 基址；不再额外 +（8-宽度）。
				String t=newTemp(ctx);
				block.emit(new IRAddrOf(t,local));
				return t;
			}
			// 全局变量也可取地址（引用绑定到全局）
			VariableSymbol gv=NiuUuIRResolve.resolveGlobalByName(ctx,id);
			if(gv!=null) return "@"+gv.name;
			// C-177：当前类的**隐式实例字段**（`fn getInner(): int& { return v; }`
			// 里的裸 `v` 未被 S2 解析成 MemberAccessExpr）——返回 this+字段偏移，
			// 与 genIdentifier(4156) 读值路径对称；静态字段返回 @mangled 槽。
			if(ctx.currentOwnerType!=null){
				TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
				if(ts!=null&&ts.fields.containsKey(id.value)){
					int off=fieldOffsetOf(ctx,ctx.currentOwnerType,id.value);
					// C++ 引用语义（malabehavior：借用就是 C++ 引用）：T& 是字段槽
					// 本身的引用（MyClass* ≡ shared_ptr<MyClass>*，T& ≡ shared_ptr<T>&），
					// 因此 `return val;` 返回 this+off（槽地址），不能 load 成对象指针。
					// 调用方读值时再 load 槽（genUnary 的 T&/元素槽分支），写值时穿透
					// 槽（storeThroughRef），这与 C++ 引用一致。
					return flatAddr(ctx,thisOperand(ctx)+"+"+off,block);
				}
				if(ts!=null&&ts.staticFields.containsKey(id.value)) return "@"+MangleUtil.mangleStaticField(ts.runtimeName(),id.value);
			}
			return null;
		}
		if(a.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)a;
			int offset=NiuUuIRResolve.resolveFieldOffset(ctx,ma,block);
			String obj=NiuUuIRGen.genExpr(ctx,ma.object,block);
			String tmp=newTemp(ctx);
			block.emit(new IRAssign(tmp,IRBinaryOp.ADD,obj,"#"+offset,IRType.I64));
			return tmp;
		}
		if(a.getType()==ASTType.SUBSCRIPT_EXPR){
			// 数组元素地址（arr[i] 的 &）：迭代器 begin()/end() 借用返回的基础
			return arrayElemAddress(ctx,(SubscriptExpr)a,block);
		}
		if(a.getType()==ASTType.FUNC_CALL){
			// AST operator lowering: arr.operator[](i) returns T&.
			FunctionCall fc=(FunctionCall)a;
			String t=inferTypeInBlock(ctx,a,block);
			if(t==null||!t.endsWith("&")){
				FunctionSymbol fs=null;
				if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f) fs=f;
				if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol f) fs=f;
				if(fs!=null) t=fs.returnType;
			}
			if(t!=null&&t.endsWith("&")) return NiuUuIRGen.genExpr(ctx,a,block);
			return null;
		}
		return null;
	}

	public static String arrayElemAddress(NiuUuIRContext ctx,SubscriptExpr se,NiuUuIRCodeBlock block){
		String arrType=inferOwnerTypeInBlock(ctx,se.array,block);
		if(arrType!=null&&!isPointerSubscriptType(ctx,arrType)){
			// `Array<T>` / 自定义类的 [] 是成员 operator[]，AST Lowering 必须已经把它变成
			// `*(x.operator[](i))`（取地址场景里 `&*(call)` 正好抵消，剩下的就是调用结果）。
			// IR 不再做运算符重载解析（C-135）：这里是硬错误，不是兜底。
			throw new RuntimeException("[IR] 下标表达式 "+arrType+" 未在 AST Lowering 阶段降级为 operator[] 调用（IR 不再做运算符重载解析）"+where(ctx));
		}
		String arr=NiuUuIRGen.genExpr(ctx,se.array,block);
		String idx=NiuUuIRGen.genExpr(ctx,se.index,block);
		String elemType=null;
		int elem=8;
		if(arrType!=null){
			if(arrType.endsWith("*")){
				elemType=arrType.substring(0,arrType.length()-1);
			}
			else if(arrType.endsWith("[]")){
				elemType=arrType.substring(0,arrType.length()-2);
			}
			if(elemType!=null) elem=elemWidth(ctx,elemType);
		}
		String tmp=newTemp(ctx);
		block.emit(new IRAssign(tmp,IRBinaryOp.MUL,idx,"#"+elem,IRType.I64));
		String tmp2=newTemp(ctx);
		block.emit(new IRAssign(tmp2,IRBinaryOp.ADD,arr,tmp,IRType.I64));
		return tmp2;
	}

	public static String structAddressOf(NiuUuIRContext ctx,ASTNode a,NiuUuIRCodeBlock block){
		if(a!=null&&a.getType()==ASTType.IDENTIFIER){
			Identifier id=(Identifier)a;
			String local=block!=null?block.localSlots.get(id.value):null;
			if(local!=null) return local;
			VariableSymbol gv=NiuUuIRResolve.resolveGlobalByName(ctx,id);
			if(gv!=null) return "@"+gv.name;
		}
		return NiuUuIRGen.genExpr(ctx,a,block);
	}

	public static List<RefFieldSlot> structRefFields(NiuUuIRContext ctx,String typeName){
		List<RefFieldSlot> out=new ArrayList<>();
		collectStructRefFields(ctx,typeName,0,out,new java.util.HashSet<>());
		return out;
	}

	public static void collectStructRefFields(NiuUuIRContext ctx,String typeName,int base,List<RefFieldSlot> out,java.util.Set<String> visited){
		if(typeName==null||!visited.add(typeName)) return;
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts!=null&&ts.isStruct){
			for(FieldSymbol f: ts.fields.values()){
				if(f.isStatic) continue;
				if(isRefType(ctx,f.typeName)) out.add(new RefFieldSlot(base+f.offset,f.typeName));
				else{
					TypeSymbol ft=ctx.symbolTable.getType(f.typeName);
					if(ft!=null&&ft.isStruct){
						collectStructRefFields(ctx,f.typeName,base+f.offset,out,visited);
					}
				}
			}
		}
		visited.remove(typeName);
	}

	public static String appendSretArg(NiuUuIRContext ctx,FunctionSymbol target,List<String> args,NiuUuIRCodeBlock block){
		if(target==null) return null;
		String rt=structTypeNameOrNull(ctx,target.returnType);
		if(rt==null) return null;
		String dest=allocStructTemp(ctx,rt,block);
		args.add(dest);
		return dest;
	}

	public static String sretParamOperand(NiuUuIRContext ctx){
		// 有隐式 this 时 %p0 被占，sret 至少要 %p1（零参数实例方法
		// `fn getBounds(): Rect` 以前会错写成 %p0 = this，把结构体写回对象头）。
		int max=ctx.currentImplicitThis-1;
		for(String v: ctx.paramMap.values()){
			if(v==null||!v.startsWith("%p")) continue;
			try{
				max=Math.max(max,Integer.parseInt(v.substring(2)));
			}catch(NumberFormatException e){
				// 形参名异常 → 忽略
			}
		}
		return "%p"+(max+1);
	}

	public static void beginFunction(NiuUuIRContext ctx,String returnTypeName){
		beginFunction(ctx,returnTypeName,0);
	}

	public static void beginFunction(NiuUuIRContext ctx,String returnTypeName,int implicitThis){
		ctx.paramMap.clear();
		ctx.paramTypes.clear();
		ctx.currentImplicitThis=implicitThis;
		ctx.currentReturnTypeName=returnTypeName;
		ctx.currentReturnStructType=structTypeNameOrNull(ctx,returnTypeName);
	}

	public static String returnTypeOfDecl(NiuUuIRContext ctx,FunctionDecl fd){
		return fd!=null&&fd.returnType!=null?typeNameOf(ctx.dict,fd.returnType):null;
	}

	public static void registerSyntheticGlobalAccessor(NiuUuIRContext ctx,VariableSymbol gv,String label,boolean setter){
		if(ctx.symbolTable.getFunction(label)!=null) return;
		FunctionSymbol m=ctx.symbolTable.defineFunction(label);
		m.originalName=globalAccessorOriginalName(ctx,gv,setter);
		m.ownerModule=ctx.symbolTable.getModuleName();
		m.isStatic=true;
		m.isPublic=true;
		m.isExported=true;
		m.returnType=setter?"void":gv.typeName;
		m.declaration=null;
		if(setter) m.addParam("v",gv.typeName,false);
	}

	public static void ensureExternalGlobalAccessor(NiuUuIRContext ctx,VariableSymbol gv,boolean setter){
		// 显式登记 import：全局访问器不是源码声明的函数，可能不在依赖摘要的
		// autoImport 函数集合里；直接按导出名补一条，linker 才能解析重定位。
		ctx.symbolTable.addImport(globalAccessorOriginalName(ctx,gv,setter)+globalAccessorSig(ctx,gv,setter),gv.fromModule);
		String label="_ext_"+globalAccessorLabel(ctx,gv,setter);
		if(ctx.symbolTable.getFunction(label)!=null) return;
		FunctionSymbol m=ctx.symbolTable.defineFunction(label);
		m.originalName=globalAccessorOriginalName(ctx,gv,setter);
		m.ownerModule=gv.fromModule;
		m.isStatic=true;
		m.isPublic=true;
		m.isExported=true;
		m.returnType=setter?"void":gv.typeName;
		m.declaration=null;
		if(setter) m.addParam("v",gv.typeName,false);
	}

	public static String externalGlobalAccessorSymbol(NiuUuIRContext ctx,VariableSymbol gv,boolean setter){
		// 顶层函数 import 符号不带模块前缀（模块由 IRCall 的 ownerModule 提供，
		// linker 统一拼成 `模块::符号`）；带前缀会被当成两层模块名。
		return globalAccessorOriginalName(ctx,gv,setter)+globalAccessorSig(ctx,gv,setter);
	}

	public static boolean isLiteral(NiuUuIRContext ctx,ASTNode n){
		if(n==null) return true;
		return switch(n.getType()){
			case LITERAL_NUMBER,LITERAL_STRING,LITERAL_BOOL,LITERAL_CHAR,VALUE_NULL -> true;
			default -> false;
		};
	}

	public static int varArgPackIndex(NiuUuIRContext ctx,FunctionSymbol f,List<String> argTypes){
		if(f==null) return -1;
		int va=f.varArgIndex();
		if(va<0) return -1;
		String arr=f.params.get(va).typeName;
		if(argTypes!=null&&argTypes.size()==f.params.size()){
			String at=argTypes.get(va);
			if(at!=null){
				String nf=normalizeTypeName(at), na=normalizeTypeName(arr);
				// 整数组转发（Java 口径）：实参本身就是该数组类型（Array<E>）或等价的 E[]。
				// ★ 不能把“元素类型 E”误当成数组：模板 `fn sum<T>(mul:T, nums:T...)`
				//   调用 `sum(1L,2L)` 时形参个数=2、实参个数=2，第 2 位是元素 long，
				//   旧判断 `na.equals("Array<"+nf+">")` 会命中 → 不打包，把 long 当 Array 传。
				if(nf.equals(na)) return -1;
			}
		}
		return va;
	}

	public static void registerSyntheticStaticMethod(NiuUuIRContext ctx,TypeSymbol clazz,String label,FieldSymbol f,boolean setter){
		if(clazz.staticMethods.containsKey(label)) return;
		FunctionSymbol m=new FunctionSymbol(label);
		m.originalName=staticFieldAccessorOriginalName(ctx,f,setter);
		m.ownerType=clazz.name;
		m.ownerModule=ctx.symbolTable.getModuleName();
		m.isStatic=true;
		m.isPublic=true;
		m.isExported=true;
		m.returnType=setter?"void":f.typeName;
		m.declaration=null;   // 合成：没有 AST（emitClass 见到 null 跳过）
		if(setter) m.addParam("v",f.typeName,false);
		clazz.staticMethods.put(label,m);
	}

	public static String[] externalStaticFieldAccessor(NiuUuIRContext ctx,TypeSymbol ts,FieldSymbol f,boolean setter){
		if(ts==null||f==null||ts.fromModule==null) return null;
		if(ts.fromModule.equals(ctx.symbolTable.getModuleName())) return null;
		if(!f.isPublic||f.isConst||f.hasConstValue||f.hasConstString) return null;
		if(f.typeName==null||f.typeName.indexOf('<')>=0) return null;
		if(structTypeNameOrNull(ctx,f.typeName)!=null) return null;
		String sym=ts.fromModule+"."+ts.name+"."+staticFieldAccessorOriginalName(ctx,f,setter)+(setter?"("+f.typeName+")":"()");
		return new String[]{ts.fromModule,sym};
	}

	public static List<String> splitTemplateArgs(NiuUuIRContext ctx,String instanceName){
		int lt=instanceName.indexOf('<');
		int gt=instanceName.lastIndexOf('>');
		if(lt<0||gt<=lt) return java.util.Collections.emptyList();
		String inner=instanceName.substring(lt+1,gt);
		List<String> out=new ArrayList<>();
		StringBuilder sb=new StringBuilder();
		int depth=0;
		for(char c: inner.toCharArray()){
			if(c=='<'||c=='('||c=='[') depth++;
			if(c=='>'||c==')'||c==']') depth--;
			if(c==','&&depth==0){
				out.add(sb.toString().trim());
				sb.setLength(0);
			}
			else sb.append(c);
		}
		if(sb.length()>0) out.add(sb.toString().trim());
		return out;
	}

	public static void lowerLateBeforeIR(NiuUuIRContext ctx,ASTNode... nodes){
		if(nodes==null) return;
		for(ASTNode node: nodes){
			if(node==null) continue;
			yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(node,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,node,ctx.symbolTable);
			// 编译期常量内建（is_obj_ref / has_destructor）就地替换成 BooleanLiteral
			yzrilyzr.niuuu.semantic.NiuUuASTIntrinsicLowering.lowerLate(ctx.dict,node,ctx.symbolTable);
			yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(node,ctx.symbolTable);
		}
	}

	public static boolean isBorrowedMethodCall(NiuUuIRContext ctx,ASTNode e){
		// 表达式整体是一个 `T&`（借用返回）方法调用：callee 是 MemberAccessExpr 且
		// 其方法符号的返回类型以 `&` 结尾（跨模块 std 方法也一样，S1 采集保留 &）。
		if(!(e instanceof FunctionCall fc)||fc.callee==null) return false;
		if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol){
			String rt=((FunctionSymbol)ma.member.resolvedSymbol).returnType;
			return rt!=null&&rt.endsWith("&");
		}
		return false;
	}

	public static String autoRefDeclType(NiuUuIRContext ctx,ASTNode init,NiuUuIRCodeBlock block){
		if(init==null||init.getType()!=ASTType.FUNC_CALL) return null;
		FunctionCall fc=(FunctionCall)init;
		if(fc.callee==null) return null;
		// obj.method(...) —— 方法返回 T&
		if(fc.callee.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
			if(ma.member==null) return null;
			String owner=block!=null?inferOwnerTypeInBlock(ctx,ma.object,block):inferOwnerType(ctx,ma.object);
			FunctionSymbol m=null;
			if(ma.member.resolvedSymbol instanceof FunctionSymbol fs) m=fs;
			if(m==null&&owner!=null){
				TypeSymbol ts=ctx.symbolTable.getType(normalizeTypeName(owner));
				if(ts!=null) m=findMethodByName(ctx,ts,ma.member.value);
			}
			if(m==null||m.returnType==null) return null;
			String rt=substReturnByReceiver(ctx,normalizeTypeName(m.returnType),owner);
			return rt!=null&&rt.endsWith("&")?rt:null;
		}
		// f(...) —— 自由函数返回 T&
		if(fc.callee.getType()==ASTType.IDENTIFIER){
			Identifier id=(Identifier)fc.callee;
			String rt=null;
			if(id.resolvedSymbol instanceof FunctionSymbol f){
				rt=normalizeTypeName(f.returnType);
			}
			else{
				// S2 未回填 resolvedSymbol（合成的/跨文件调用）：按名 + 实参类型重载解析
				List<String> ats=new ArrayList<>();
				if(fc.args!=null){
					for(ASTNode arg: fc.args.args) ats.add(inferTypeInBlock(ctx,arg,block));
				}
				FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,id.value,ats.size(),ats);
				if(fs!=null) rt=normalizeTypeName(fs.returnType);
			}
			return rt!=null&&rt.endsWith("&")?rt:null;
		}
		return null;
	}

	public static int freshLabel(NiuUuIRContext ctx){
		return NiuUuIRContext.LABEL_SEQ.getAndIncrement();
	}

	public static String localSlotName(NiuUuIRContext ctx,NiuUuIRCodeBlock block,String name){
		String base="%l_"+name;
		String cand=base;
		int k=1;
		while(block.usedLocalSlots.contains(cand)){
			cand=base+"_"+(++k);
		}
		block.usedLocalSlots.add(cand);
		return cand;
	}

	public static String convertValue(NiuUuIRContext ctx,String val,String from,String to,NiuUuIRCodeBlock block){
		if(val==null) return null;
		if(from==null||to==null) return val;
		String f=normalizeTypeName(from);
		String t=normalizeTypeName(to);
		if(f.equals(t)) return val;
		if(isRefType(ctx,f)||isRefType(ctx,t)) return val;
		int fr=numericRank(ctx,f);
		int tr=numericRank(ctx,t);
		if(fr<0||tr<0) return val;
		// 先归一到"原始宽度"（寄存器里已经符号扩展的整型 / 浮点位模式）
		// 1) 浮点 → 浮点
		if(isFloatType(ctx,f)&&isFloatType(ctx,t)){
			if("float32".equals(f)&&"float64".equals(t)){
				String tmp=newTemp(ctx);
				block.emit(new IRAssign(tmp,IRBinaryOp.F2F64,val,null,IRType.F64));
				return tmp;
			}
			if("float64".equals(f)&&"float32".equals(t)){
				String tmp=newTemp(ctx);
				block.emit(new IRAssign(tmp,IRBinaryOp.F2F32,val,null,IRType.F32));
				return tmp;
			}
			return val;
		}
		// 2) 整型 → 浮点
		if(isIntType(ctx,f)&&isFloatType(ctx,t)){
			String d=newTemp(ctx);
			// 窄整型（int8/16/32/char/bool，寄存器里符号扩展）用 CONVERT_I32_TO_FLOAT64
			// （读低 32 位）；int64/uint64 用 CONVERT_I64_TO_FLOAT64
			String cn=normalizeTypeName(f);
			boolean narrow32="int8".equals(cn)||"int16".equals(cn)||"int32".equals(cn)||"char".equals(cn)||"bool".equals(cn);
			block.emit(new IRAssign(d,narrow32?IRBinaryOp.I2F32:IRBinaryOp.I2F,val,null,IRType.F64));
			if("float32".equals(t)){
				String r=newTemp(ctx);
				block.emit(new IRAssign(r,IRBinaryOp.F2F32,d,null,IRType.F32));
				return r;
			}
			return d;
		}
		// 3) 浮点 → 整型
		if(isFloatType(ctx,f)&&isIntType(ctx,t)){
			String d=val;
			if("float32".equals(f)){
				String up=newTemp(ctx);
				block.emit(new IRAssign(up,IRBinaryOp.F2F64,val,null,IRType.F64));
				d=up;
			}
			// int32 目标直接用 CONVERT_FLOAT64_TO_I32（一条指令，免 F64→I64→TRUNC 两条）
			if("int32".equals(normalizeTypeName(t))){
				String i32=newTemp(ctx);
				block.emit(new IRAssign(i32,IRBinaryOp.F2I32,d,null,IRType.I64));
				return i32;
			}
			String i=newTemp(ctx);
			block.emit(new IRAssign(i,IRBinaryOp.F2I,d,null,IRType.I64));
			return truncTo(ctx,i,t,block);
		}
		// 4) 整型 → 整型
		if(isIntType(ctx,f)&&isIntType(ctx,t)){
			// VM 的 CONVERT_I64_TO_I8/I16/I32 本身就按目标宽度"符号扩展"回 64 位，
			// 因此寄存器里的窄整型值始终是符号扩展形式：
			//   拓宽（int8→int32）只需按源宽度归一；
			//   窄化（int32→int8）按目标宽度截断。
			if(numericRank(ctx,t)>numericRank(ctx,f)) return truncTo(ctx,val,f,block);
			return truncTo(ctx,val,t,block);
		}
		return val;
	}

	public static String truncTo(NiuUuIRContext ctx,String val,String targetType,NiuUuIRCodeBlock block){
		IRType w=irWidthType(ctx,targetType);
		if(w==IRType.I64) return val;
		String tmp=newTemp(ctx);
		block.emit(new IRAssign(tmp,IRBinaryOp.TRUNC,val,null,w));
		return tmp;
	}

	public static String rawPointerValueOf(NiuUuIRContext ctx,ASTNode e,NiuUuIRCodeBlock block){
		if(e instanceof Identifier id){
			String n=id.value;
			if(block!=null){
				String lt=block.localTypes.get(n);
				if(lt!=null&&lt.endsWith("&")){
					String local=block.localSlots.get(n);
					if(local!=null) return local;
				}
			}
			String pt=ctx.paramTypes.get(n);
			if(pt!=null&&pt.endsWith("&")){
				String p=ctx.paramMap.get(n);
				if(p!=null) return p;
			}
		}
		return NiuUuIRGen.genExpr(ctx,e,block);
	}

	public static String boxValue(NiuUuIRContext ctx,String val,String fromType,String boxClass,NiuUuIRCodeBlock block){
		TypeSymbol ts=ctx.symbolTable.getType(boxClass);
		if(ts==null) return val;
		String tmp=newTemp(ctx);
		int size=computeObjectSize(ctx,boxClass);
		block.emit(new IRAlloc(tmp,"#"+size,IRType.PTR));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+0","#1",IRType.I64));
		for(int off=8;off<size;off+=8){
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+"+off,"#0",IRType.I64));
		}
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,tmp+"+16",classMetaRefForObject(ctx,boxClass),IRType.I64));
		// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
		String prim=RuntimeTypes.unboxedTypeOf(boxClass);
		if(prim==null) prim=fromType;
		String conv=convertValue(ctx,val,fromType,prim,block);
		List<String> argTypes=new ArrayList<>();
		argTypes.add(prim);
		FunctionSymbol ctor=NiuUuIRResolve.resolveStructCtor(ctx,ts,argTypes,1);
		if(ctor!=null){
			List<String> cargs=new ArrayList<>();
			cargs.add(tmp);
			cargs.add(conv);
			// 跨模块构造（项目依赖）：装箱类（Integer 等）实现在依赖模块
			boolean crossCtor=ctor.ownerModule!=null&&!ctor.ownerModule.equals(ctx.symbolTable.getModuleName());
			if(crossCtor){
				String importSymbol=ctor.ownerModule+"."+boxClass+"."+(ctor.originalName!=null?ctor.originalName:ctor.name)+methodSig(ctx,ctor);
				block.emit(new IRCall(boxClass,importSymbol,cargs,null,IRType.VOID,ctor.ownerModule));
			}
			else{
				block.emit(new IRCall(boxClass,ctor.name,cargs,null,IRType.VOID));
			}
		}
		// 装箱产物 +1 由调用方静态判定（isOwnedExpr STATIC_CAST / 绑定装箱判定）
		return tmp;
	}

	public static String unboxValue(NiuUuIRContext ctx,String obj,String boxClass,NiuUuIRCodeBlock block){
		TypeSymbol ts=ctx.symbolTable.getType(boxClass);
		if(ts==null) return obj;
		FieldSymbol vf=ts.fields.get("value");
		if(vf!=null){
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			String prim=RuntimeTypes.unboxedTypeOf(boxClass);
			String tmp=newTemp(ctx);
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,obj+"+"+vf.offset,tmp,irTypeForWidth(ctx,sizeOfTypeForWidth(ctx,prim))));
			return tmp;
		}
		for(FunctionSymbol m: ts.methods.values()){
			if(m.params.isEmpty()&&m.returnType!=null&&!isRefType(ctx,m.returnType)){
				String tmp=newTemp(ctx);
				List<String> args=new ArrayList<>();
				args.add(obj);
				// 跨模块方法（项目依赖）：装箱类取值方法（Integer.value 等）
				boolean cross=m.ownerModule!=null&&!m.ownerModule.equals(ctx.symbolTable.getModuleName());
				if(cross){
					String importSymbol=m.ownerModule+"."+boxClass+"."+(m.originalName!=null?m.originalName:m.name)+methodSig(ctx,m);
					block.emit(new IRCall(boxClass,importSymbol,args,tmp,IRType.I64,m.ownerModule));
				}
				else{
					block.emit(new IRCall(boxClass,m.name,args,tmp,IRType.I64));
				}
				return tmp;
			}
		}
		return obj;
	}

	public static String adaptArg(NiuUuIRContext ctx,String val,String argType,String paramType,NiuUuIRCodeBlock block,boolean valOwned,List<String> ownedVals,List<String> ownedTypes,String where,boolean allowConstNarrow){
		if(val==null||paramType==null) return val;
		String at=argType!=null?normalizeTypeName(argType):null;
		String pt=normalizeTypeName(paramType);
		if(at!=null&&at.equals(pt)) return val;
		// 装箱类型形参：int → Integer / int → Object（自动装箱，A1.6/A1.7）
		// bool → Boolean / Object 同理（A1.6 的装箱表里有 Boolean，缺了这条
		// `put("flag", flag)` 这类调用会把裸 0/1 当指针传给 Object 形参）。
		String boxClass=TypeTraits.isBoxed(ctx.dict,pt)?pt:(stdObject(ctx).equals(pt)&&at!=null?RuntimeTypes.boxedTypeOf(at):null);
		if(boxClass!=null&&at!=null&&(isIntTypeOrFloat(ctx,at)||"bool".equals(at))){
			String boxed=boxValue(ctx,val,at,boxClass,block);
			if(boxed!=null&&!boxed.equals(val)){
				if(ownedVals!=null){
					ownedVals.add(boxed);
					ownedTypes.add(boxClass);
				}
				if(valOwned) NiuUuIREmit.emitRelease(ctx,val,at,block);
				// 装箱产物 +1 随结果移交：变量/字段初始化路径由调用方按绑定规则
				// （isOwnedExpr / 装箱判定）处理；函数调用实参路径由 arcReleaseTemps 释放。
			}
			return boxed;
		}
		// 拆箱：Integer → int
		if(TypeTraits.isBoxed(ctx.dict,at)&&(isIntType(ctx,pt)||isFloatType(ctx,pt))){
			String un=unboxValue(ctx,val,at,block);
			// 装箱/拆箱是语言规定的映射表（A1.6），统一放在 RuntimeTypes，IR 里不再写类型名
			String conv=convertValue(ctx,un,RuntimeTypes.unboxedTypeOf(at),pt,block);
			if(valOwned) NiuUuIREmit.emitRelease(ctx,val,at,block);
			return conv;
		}
		// 数值拓宽 / 窄化
		if(at!=null&&isIntTypeOrFloat(ctx,at)&&isIntTypeOrFloat(ctx,pt)){
			// B.14：拓宽隐式、窄化必须显式 cast<T>(x)。
			// 变量初始化允许"范围内的整型常量"（同 Java 的赋值转换，JLS 5.2）；
			// 实参位置连常量也不放宽（同 Java）。
			int rf=numericRank(ctx,at), rt=numericRank(ctx,pt);
			if(rt>=0&&rt<rf){
				boolean ok=false;
				if(allowConstNarrow&&val.startsWith("#")){
					try{
						ok=intConstantFits(ctx,yzrilyzr.mala.CodeUtil.literalBits(val.substring(1)),pt);
					}catch(Exception ignored){
					}
				}
				if(!ok) ctx.compiler.reportNarrowing(where,at,pt);
			}
			return convertValue(ctx,val,at,pt,block);
		}
		return val;
	}

	public static String where(NiuUuIRContext ctx){
		StringBuilder sb=new StringBuilder();
		sb.append(ctx.root!=null&&ctx.root.sourceName!=null?ctx.root.sourceName:"?");
		if(ctx.currentOwnerType!=null) sb.append(".").append(ctx.currentOwnerType);
		return sb.toString();
	}

	public static String structTypeNameOrNull(NiuUuIRContext ctx,String typeName){
		if(typeName==null||typeName.isEmpty()) return null;
		String n=(normalizeTypeName(typeName));
		TypeSymbol ts=ctx.symbolTable.getType(n);
		return ts!=null&&ts.isStruct?n:null;
	}

	public static void putParam(NiuUuIRContext ctx,Parameter p,int idx){
		if(p==null||p.name==null||p.name.value==null) return;
		// 引用形参（`T&`）：调用点传实参地址（见 genFunctionCall/genMethodCall 的
		// 引用实参分支），被调方读写都穿透（genIdentifier / genStore 的 & 分支）。
		// struct& 与"操作数即地址"的既有语义一致；class& 是对象指针别名。
		ctx.paramMap.put(p.name.value,"%p"+idx);
		putParamType(ctx,p);
	}

	public static void putParamType(NiuUuIRContext ctx,Parameter p){
		if(p==null||p.name==null||p.name.value==null||p.type==null) return;
		// 形参类型直接用声明里的写法：模板实例的形参已在 AST 层具体化（C-144 后 IR 不再
		// 做 T→实参 的现场替换），声明 AST 里拿到的就是 `(int)->void` 这种实例形态。
		// 若这里拿到 `(E)->void`，说明该实例漏了 AST 具体化（fail-closed 的失败信号）。
		ctx.paramTypes.put(p.name.value,(yzrilyzr.mala.CodeUtil.declTypeName(ctx.dict,p)));
	}

	public static String derefRefValue(NiuUuIRContext ctx,String addr,String refType,NiuUuIRCodeBlock block){
		String base=refType.endsWith("&")?refType.substring(0,refType.length()-1):refType;
		String nb=normalizeTypeName(base);
		if(structTypeNameOrNull(ctx,nb)!=null) return addr;
		// C++ 引用语义：T& 是 shared_ptr<T> 的槽位引用，读值时必须 load 槽里的
		// 对象句柄；直接把槽地址当对象用会读到引用计数字段（实测输出 96）。
		int w=isRefType(ctx,nb)?8:elemWidth(ctx,nb);
		String tmp=newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,addr,tmp,irTypeForWidth(ctx,w)));
		return tmp;
	}

	public static void storeThroughRef(NiuUuIRContext ctx,String addr,String refType,String value,boolean owned,NiuUuIRCodeBlock block){
		String base=refType.endsWith("&")?refType.substring(0,refType.length()-1):refType;
		String nb=normalizeTypeName(base);
		String st=structTypeNameOrNull(ctx,nb);
		if(st!=null){
			NiuUuIREmit.emitStructAssign(ctx,addr,value,st,true,block);
			return;
		}
		if(isRefType(ctx,nb)){
			if(!owned) NiuUuIREmit.emitRetain(ctx,value,nb,block);
			// 被引用者自己拥有旧值并会在其作用域退出时释放：这里不 release 旧值
			block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,IRType.I64));
			return;
		}
		// 基本类型：写穿透（类型是别名绑定对象的类型，别名不能改绑定）
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,irTypeForWidth(ctx,elemWidth(ctx,nb))));
	}

	public static int fieldOffsetOf(NiuUuIRContext ctx,String ownerType,String fieldName){
		TypeSymbol ts=ownerType!=null?ctx.symbolTable.getType(ownerType):null;
		if(ts!=null){
			FieldSymbol fs=ts.fields.get(fieldName);
			if(fs!=null&&fs.offset>=0) return fs.offset;
		}
		if(ts!=null){
			int off=ts.typeLayout!=null?ts.typeLayout.headerSize:24;
			for(FieldSymbol f: ts.fields.values()){
				if(f.name.equals(fieldName)) return off;
				off+=8;
			}
		}
		throw new RuntimeException("[IR] 无法解析字段偏移：类型 "+ownerType+" 没有实例字段 "+fieldName+"（S2 应已拦截；禁止默认 +24 造成静默越界写）");
	}

	public static int requireCtorInitFieldOffset(NiuUuIRContext ctx,String ownerType,String fieldName,String where){
		TypeSymbol ts=ownerType!=null?ctx.symbolTable.getType(ownerType):null;
		FieldSymbol fs=ts!=null?ts.fields.get(fieldName):null;
		if(fs==null){
			throw new RuntimeException("[IR] 构造函数初始值列表 "+where+"：类型 "+ownerType+" 没有实例字段 "+fieldName+"（S2 应已拦截）");
		}
		if(fs.offset>=0) return fs.offset;
		// 布局阶段没写偏移（跨模块导入类型）：按声明顺序推 24 + 8n
		int off=ts.typeLayout!=null?ts.typeLayout.headerSize:24;
		for(FieldSymbol f: ts.fields.values()){
			if(f.name.equals(fieldName)) return off;
			off+=8;
		}
		return 24;
	}

	public static String requireCtorInitFieldType(NiuUuIRContext ctx,String ownerType,String fieldName,String where){
		TypeSymbol ts=ownerType!=null?ctx.symbolTable.getType(ownerType):null;
		FieldSymbol fs=ts!=null?ts.fields.get(fieldName):null;
		if(fs==null){
			throw new RuntimeException("[IR] 构造函数初始值列表 "+where+"：类型 "+ownerType+" 没有实例字段 "+fieldName+"（S2 应已拦截）");
		}
		return fs.typeName;
	}

	public static String inferTemplateArgsFromCtor(NiuUuIRContext ctx,TypeSymbol tpl,List<String> argTypes){
		if(tpl==null||tpl.templateParams.isEmpty()||argTypes==null) return null;
		FunctionSymbol ctor=null;
		// 选与实参数量匹配的构造函数：Test1 同时有 Test1() 和 Test1(val: T)，
		// 总取第一个（无参）会让 `new Test1(123)` 推导失败 → 模板实例类型退化成裸
		// `Test1@main`，ClassMeta 未登记 → 链接失败。
		int argc=argTypes.size();
		for(FunctionSymbol m: tpl.methods.values()){
			if("<init>".equals(m.originalName)&&m.params.size()==argc){
				ctor=m;
				break;
			}
		}
		if(ctor==null||ctor.params.isEmpty()) return null;
		List<String> tparams=new ArrayList<>(tpl.templateParams);
		Map<String,String> subst=new LinkedHashMap<>();
		int n=Math.min(argTypes.size(),ctor.params.size());
		for(int i=0;i<n;i++){
			String ptype=ctor.params.get(i).typeName;
			String atype=argTypes.get(i);
			if(ptype==null||atype==null) continue;
			String pt=normalizeTypeName(ptype);
			if(tparams.contains(pt)){
				if(!subst.containsKey(pt)) subst.put(pt,atype);
			}
		}
		if(subst.size()!=tparams.size()) return null;
		StringBuilder sb=new StringBuilder(tpl.name).append("<");
		for(int i=0;i<tparams.size();i++){
			if(i>0) sb.append(",");
			sb.append(subst.get(tparams.get(i)));
		}
		sb.append(">");
		return sb.toString();
	}

	public static void fillDefaultArgs(NiuUuIRContext ctx,FunctionSymbol fd,ArgumentList args,String where){
		if(fd==null||args==null||args.args==null) return;
		int have=args.args.size();
		int want=fd.params.size();
		if(have>=want) return;
		List<ASTNode> fill=new ArrayList<>();
		for(int i=have;i<want;i++){
			ParamSymbol p=fd.params.get(i);
			if(!p.hasDefault) return;   // 中间夹着必填形参（S2 已禁止）：不补，让调用解析失败
			ASTNode def=defaultValueNode(ctx,fd,i);
			if(def==null){
				throw new RuntimeException(
						"[IR] 形参 '"+p.name+"' 声明了默认值，但取不到默认表达式（"+(fd.originalName!=null?fd.originalName:fd.name)+"）；默认参数值按调用点求值，形参声明必须随符号可见"+where);
			}
			fill.add(def);
		}
		if(!fill.isEmpty()) args.args.addAll(fill);
	}

	public static ASTNode defaultValueNode(NiuUuIRContext ctx,FunctionSymbol fd,int index){
		if(fd==null||index<0||index>=fd.params.size()) return null;
		ParamSymbol p=fd.params.get(index);
		ASTNode def=null;
		Parameter par=null;
		if(p.declaration instanceof Parameter dp&&dp.defVal!=null){
			par=dp;
			def=dp.defVal;
		}
		else{
			ParameterList pl=null;
			if(fd.declaration instanceof FunctionDecl f) pl=f.arguments;
			else if(fd.declaration instanceof ConstructorFuncDecl c) pl=c.arguments;
			if(pl!=null&&index<pl.params.size()){
				par=pl.params.get(index);
				def=par!=null?par.defVal:null;
			}
		}
		if(def==null) return null;
		// 跨模块导入的形参声明没进主 AST roots，其默认实参里的 new 没被去糖。
		// 在取用点补跑一次（幂等）；mangle 仍用改写前源码，避免链接符号漂移。
		if(par.defValSourceForMangle==null||par.defValSourceForMangle.isEmpty()){
			par.defValSourceForMangle=def.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0);
		}
		ArrayList<ASTNode> roots=new ArrayList<>();
		roots.add(def);
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lower(ctx.dict,roots,ctx.symbolTable,null);
		return roots.get(0);
	}

	public static String[] callTargetOf(NiuUuIRContext ctx,FunctionSymbol target){
		String mod=ctx.symbolTable.getModuleName();
		// AST 单态化实例（__mono_*）在使用方模块生成代码，跨模块 ownerModule 是
		// 从依赖 export 反序列化带回来的，必须按本地调用处理。
		boolean localMono=target.name!=null&&target.name.contains("__mono_");
		if(!localMono&&target.ownerModule!=null&&!target.ownerModule.equals(mod)&&!ctx.emittedTemplateInstances.contains(target.name)){
			String sym=target.originalName!=null?target.originalName:target.name;
			if(!isNativeSymbol(ctx,target)){
				sym+=methodSig(ctx,target);
			}
			if(target.ownerType!=null){
				sym=target.ownerModule+"."+target.ownerType+"."+sym;
			}
			return new String[]{sym,target.ownerModule};
		}
		return new String[]{target.name,null};
	}

	public static int sizeOfTypeForWidth(NiuUuIRContext ctx,String typeName){
		if(typeName==null) return 8;
		if(typeName.endsWith("*")) return 8;
		String base=normalizeTypeName(typeName);
		int lt=base.indexOf('<');
		if(lt>0) base=base.substring(0,lt);
		int s=yzrilyzr.mala.CodeUtil.sizeOfPrimitiveType(base);
		return s>0?s:8;
	}

	public static int elemWidth(NiuUuIRContext ctx,String type){
		String st=structTypeNameOrNull(ctx,type);
		if(st!=null) return structSizeOf(ctx,st);
		return sizeOfTypeForWidth(ctx,type);
	}

	public static int computeObjectSize(NiuUuIRContext ctx,String typeName){
		if(typeName==null){
			throw new RuntimeException("[IR] 无法计算对象大小：类型名为 null"+"（禁止默认 24 字节造成越界写）");
		}
		TypeSymbol ts=ctx.symbolTable.getType(typeName);
		if(ts==null){
			throw new RuntimeException("[IR] 无法计算对象大小：未登记类型 "+typeName+"（模板实例可能未物化；禁止默认 24 字节）");
		}
		// 空类（如 Object）只有对象头、没有字段，size==0 合法，按 ABI 固定 24 字节。
		// 这里不能用 typeLayout.headerSize（它不是分配大小），否则 Object 只分到几字节，
		// 字段写入越界会破坏整个 VM 堆。真正的 fail-open 是「类型根本没登记」。
		if(ts.typeLayout!=null) return ts.typeLayout.size>0?ts.typeLayout.size:24;
		if(ts.size>0) return ts.size;
		return 24;
	}

	public static String instanceofTargetType(NiuUuIRContext ctx,BinaryExpr expr){
		ASTNode r=expr.right;
		if(r instanceof Identifier id&&id.value!=null&&ctx.symbolTable.getType(id.value)!=null){
			return id.value;
		}
		throw new RuntimeException("[IR] instanceof 右侧必须是类名/接口名（暂不支持泛型类型）");
	}

	public static boolean isCompoundAssign(NiuUuIRContext ctx,String op){
		if(op==null||op.length()<2||op.charAt(op.length()-1)!='=') return false;
		String b=op.substring(0,op.length()-1);
		return switch(b){
			case "+","-","*","/","%","&","|","^","<<",">>",">>>" -> true;
			default -> false;
		};
	}

	public static boolean isBuiltinArrayType(NiuUuIRContext ctx,String t){
		return t.endsWith("[]")||t.endsWith("*");
	}

	public static boolean isPointerSubscriptType(NiuUuIRContext ctx,String t){
		return t!=null&&(t.endsWith("*")||t.endsWith("[]"));
	}

	public static String substReturnByReceiver(NiuUuIRContext ctx,String ret,String recvType){
		if(ret==null||recvType==null) return ret;
		int lt=recvType.indexOf('<');
		if(lt<0||!recvType.endsWith(">")) return ret;
		TypeSymbol ts=ctx.symbolTable.getType(recvType.substring(0,lt));
		if(ts==null||ts.templateParams.isEmpty()) return ret;
		List<String> args=splitTemplateArgs(ctx,recvType);
		List<String> params=new ArrayList<>(ts.templateParams);
		if(args.size()!=params.size()) return ret;
		Map<String,String> subst=new HashMap<>();
		for(int i=0;i<args.size();i++){
			if(params.get(i)!=null) subst.put(params.get(i),args.get(i));
		}
		return yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(ret,subst);
	}

	public static IRBinaryOp irBinaryOp(NiuUuIRContext ctx,String op){
		return switch(op){
			case "+" -> IRBinaryOp.ADD;
			case "-" -> IRBinaryOp.SUB;
			case "*" -> IRBinaryOp.MUL;
			case "/" -> IRBinaryOp.DIV;
			case "%" -> IRBinaryOp.MOD;
			case "&" -> IRBinaryOp.AND;
			case "|" -> IRBinaryOp.OR;
			case "^" -> IRBinaryOp.XOR;
			case "<<" -> IRBinaryOp.SHL;
			case ">>" -> IRBinaryOp.SAR;
			case ">>>" -> IRBinaryOp.SHR;
			case "==" -> IRBinaryOp.CEQ;
			case "!=" -> IRBinaryOp.CNE;
			case "<" -> IRBinaryOp.CLT;
			case "<=" -> IRBinaryOp.CLE;
			case ">" -> IRBinaryOp.CGT;
			case ">=" -> IRBinaryOp.CGE;
			default -> throw new RuntimeException("不支持的二元运算?: "+op);
		};
	}

	public static IRType irTypeOf(NiuUuIRContext ctx){
		return IRType.I64;
	}

	public static String addrPlus(NiuUuIRContext ctx,String base,int offset,NiuUuIRCodeBlock block){
		if(base==null) return null;
		if(offset==0) return base;
		if(base.indexOf('+')<0) return base+"+"+offset;
		String tmp=newTemp(ctx);
		block.emit(new IRAssign(tmp,IRBinaryOp.ADD,base,"#"+offset,IRType.I64));
		return tmp;
	}

	public static String flatAddr(NiuUuIRContext ctx,String addr,NiuUuIRCodeBlock block){
		if(addr==null) return null;
		if(addr.indexOf('+')<0&&!addr.startsWith("@")) return addr;
		int plus=addr.indexOf('+');
		String base=plus<0?addr:addr.substring(0,plus);
		int off=0;
		if(plus>=0){
			try{
				off=Integer.parseInt(addr.substring(plus+1));
			}catch(NumberFormatException e){
				// C-182：偏移解析失败 → 编译错误，不再静默按 +0 读写错位
				throw new RuntimeException("[IR] 地址偏移无法解析："+addr,e);
			}
		}
		String tmp=newTemp(ctx);
		block.emit(new IRAssign(tmp,IRBinaryOp.ADD,base,"#"+off,IRType.I64));
		return tmp;
	}

	public static void requireMemberExists(NiuUuIRContext ctx,MemberAccessExpr ma,NiuUuIRCodeBlock block,boolean callTarget){
		if(ma==null||ma.member==null||ma.member.value==null) return;
		// S2 已绑定到真实符号（含闭包合成 __invoke 等）就直接信任。
		if(ma.member.resolvedSymbol!=null) return;
		String owner=inferOwnerTypeInBlock(ctx,ma.object,block);
		if(owner==null) return;
		owner=yzrilyzr.mala.CodeUtil.stripGenerics(normalizeTypeName(owner));
		TypeSymbol ts=ctx.symbolTable.getType(owner);
		if(ts==null) return;
		String m=ma.member.value;
		// 闭包/函数指针/内建合成成员（__invoke/__fn 等）不是普通字段。
		if(m.startsWith("__")) return;
		if(ts.fields.containsKey(m)||ts.staticFields.containsKey(m)||ts.staticConsts.containsKey(m)) return;
		if(callTarget&&findMethodByName(ctx,ts,m)!=null) return;
		throw new RuntimeException("[IR] 类型 "+owner+" 没有字段/属性 '"+m+"'"+"（模板实例化后的成员校验）"+where(ctx));
	}

	public static void storeFieldNoArc(NiuUuIRContext ctx,NiuUuIRCodeBlock block,String fieldAddr,String fieldType,String value){
		String st=structTypeNameOrNull(ctx,fieldType);
		if(st!=null){
			NiuUuIREmit.emitStructAssign(ctx,fieldAddr,value,st,true,block);
			return;
		}
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,fieldAddr,value,irTypeForWidth(ctx,sizeOfTypeForWidth(ctx,fieldType))));
	}

	public static String fieldTypeOf(NiuUuIRContext ctx,MemberAccessExpr ma,NiuUuIRCodeBlock block){
		if(ma.member==null) return null;
		String ownerGlobal=inferOwnerType(ctx,ma.object);
		String ownerBlock=inferOwnerTypeInBlock(ctx,ma.object,block);
		// 同 resolveFieldOffset：仅同名遮蔽时才采用块内 owner
		if(ownerBlock!=null&&!ownerBlock.equals(ownerGlobal)){
			String byBlock=fieldTypeOfOwner(ctx,ownerBlock,ma.member.value);
			if(byBlock!=null) return byBlock;
		}
		// 模板实例（LRS<int> / 展开后指向实例的别名）：字段类型按实例替换后的声明
		// 取（T → int32），不能直接用模板本体的 FieldSymbol.typeName（"T"），
		// 否则 load 宽度/print 重载都会按未知类型处理。
		if(ownerGlobal!=null){
			TypeSymbol ot=ctx.symbolTable.getType(ownerGlobal);
			if(ot!=null&&ot.name!=null&&ot.name.contains("<")){
				String byInst=fieldTypeOfOwner(ctx,ownerGlobal,ma.member.value);
				if(byInst!=null) return byInst;
			}
		}
		if(ma.member.resolvedSymbol instanceof FieldSymbol){
			return ((FieldSymbol)ma.member.resolvedSymbol).typeName;
		}
		return fieldTypeOfOwner(ctx,ownerGlobal,ma.member.value);
	}

	public static String fieldTypeOfOwner(NiuUuIRContext ctx,String ownerType,String fieldName){
		if(ownerType==null) return null;
		TypeSymbol ts=ctx.symbolTable.getType(ownerType);
		if(ts==null) return null;
		FieldSymbol f=ts.fields.get(fieldName);
		if(f==null) return null;
		// 模板实例（Array<byte> 等）：字段声明里的 T 必须按实例模板实参替换。
		// 否则 Array<byte>.arr 推断出未实例化的 "T*"，指针算术把元素宽度兜底成 8
		// （st.arr + 2 编译成 +16），其他按元素宽度缩放的地方也会一起算错。
		int lt=ownerType.indexOf('<');
		if(lt>0&&ownerType.endsWith(">")){
			String base=ownerType.substring(0,lt);
			TypeSymbol bts=ctx.symbolTable.getType(base);
			if(bts!=null&&!bts.templateParams.isEmpty()){
				String inner=ownerType.substring(lt+1,ownerType.length()-1);
				List<String> targs=new ArrayList<>();
				int depth=0, start=0;
				for(int i=0;i<=inner.length();i++){
					char ch=i<inner.length()?inner.charAt(i):',';
					if(ch=='<') depth++;
					else if(ch=='>') depth--;
					else if(ch==','&&depth==0){
						targs.add(inner.substring(start,i).trim());
						start=i+1;
					}
				}
				if(start<inner.length()) targs.add(inner.substring(start).trim());
				if(!targs.isEmpty()){
					Map<String,String> subst=new HashMap<>();
					Iterator<String> pit=bts.templateParams.iterator();
					int ti=0;
					while(pit.hasNext()&&ti<targs.size()){
						subst.put(pit.next(),targs.get(ti));
						ti++;
					}
					return SemanticUtil.substituteType(f.typeName,subst);
				}
			}
		}
		return f.typeName;
	}

	public static int scalarLocalWidth(NiuUuIRContext ctx,String typeName){
		if(typeName==null) return 0;
		String t=normalizeTypeName(typeName);
		if(t.endsWith("&")||t.endsWith("*")||t.endsWith("[]")) return 0;
		if(isGenericTypeName(ctx,t)||isRefType(ctx,t)||structTypeNameOrNull(ctx,t)!=null) return 0;
		int w=elemWidth(ctx,t);
		return w>0&&w<8?w:0;
	}

	public static String scalarLocalRead(NiuUuIRContext ctx,String slot,String typeName,NiuUuIRCodeBlock block){
		int w=scalarLocalWidth(ctx,typeName);
		if(w<=0) return null;
		String addr=newTemp(ctx);
		block.emit(new IRAddrOf(addr,slot));
		String out=newTemp(ctx);
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,addr,out,irTypeForWidth(ctx,w)));
		return out;
	}

	public static boolean scalarLocalStore(NiuUuIRContext ctx,String slot,String typeName,String value,NiuUuIRCodeBlock block){
		int w=scalarLocalWidth(ctx,typeName);
		if(w<=0) return false;
		String addr=newTemp(ctx);
		block.emit(new IRAddrOf(addr,slot));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,addr,value,irTypeForWidth(ctx,w)));
		return true;
	}

	public static void storeLocalValue(NiuUuIRContext ctx,NiuUuIRCodeBlock block,String slot,String typeName,String value){
		if(scalarLocalStore(ctx,slot,typeName,value,block)) return;
		block.emit(new IRAssign(slot,IRBinaryOp.MOVE,value,null,IRType.I64));
	}

	public static void storeToLocalSlot(NiuUuIRContext ctx,NiuUuIRCodeBlock block,Identifier id,String value){
		String slot=block.localSlots.get(id.value);
		if(slot!=null){
			String lt=block.localTypes.get(id.value);
			storeLocalValue(ctx,block,slot,lt,value);
		}
		else{
			// 未声明的名称：退化为寄存器别名（语义层应已拦截大部分情况?
			block.localSlots.put(id.value,value);
		}
	}

	public static int fieldOffsetOfType(NiuUuIRContext ctx,String ownerType,String fieldName){
		if(ownerType==null||fieldName==null) return -1;
		TypeSymbol ts=ctx.symbolTable.getType(ownerType);
		if(ts==null) return -1;
		FieldSymbol fs=ts.fields.get(fieldName);
		if(fs==null) return -1;
		if(fs.offset>=0) return fs.offset;
		// 兜底：按声明顺序计算
		int offset=ts.typeLayout!=null?ts.typeLayout.headerSize:(ts.isStruct?0:24);
		for(FieldSymbol f: ts.fields.values()){
			if(f.name.equals(fieldName)) return offset;
			offset+=8;
		}
		return -1;
	}

	public static IRType irTypeForWidth(NiuUuIRContext ctx,int width){
		return switch(width){
			case 1 -> IRType.I8;
			case 2 -> IRType.I16;
			case 4 -> IRType.I32;
			default -> IRType.I64;
		};
	}

	public static int arrayDataFieldOffset(NiuUuIRContext ctx,String arrType){
		TypeSymbol ts=ctx.symbolTable.getType(arrType);
		if(ts!=null&&ts.typeLayout!=null){
			FieldSymbol f=ts.fields.get(NiuUuIRContext.ARRAY_FIELD_BUF);
			if(f!=null&&f.offset>=0) return f.offset;
		}
		return 32;
	}

	public static String derefOperandType(NiuUuIRContext ctx,ASTNode operand,NiuUuIRCodeBlock block){
		// AST Lowering 合成的指针解引用 `*(cast<T*>(base) + n)`：
		// 指针加法的左操作数类型就是解引用后的元素指针类型。IR 这里只读类型名，
		// 不做任何 ARC / 对象头语义判断。
		if(operand instanceof StaticCast sc&&sc.type!=null){
			// typeNameOf 只给基名（int64），ptrDepth 要自己补回去，
			// 否则 `*(cast<int64*>(p)) = v` 被判成非指针写回而报错。
			return normalizeTypeName(typeNameOf(ctx.dict,sc.type))+"*".repeat(Math.max(0,sc.type.ptrDepth));
		}
		// 同上，但 cast 已在 AST Lowering 降级成内建调用 `__niuuu_cast(TYPE_INFO, e)`：
		// ARC / 分配器 lowering 合成对象头指针时用的 `*(cast<int64*>(obj) + 0)` 走这里。
		if(operand instanceof FunctionCall castOp){
			TypeInfo cti=castTargetInfoOf(ctx,castOp);
			if(cti!=null){
				return normalizeTypeName(typeNameOf(ctx.dict,cti))+"*".repeat(Math.max(0,cti.ptrDepth));
			}
		}
		if(operand instanceof BinaryExpr be&&"+".equals(be.op)&&be.left!=null){
			return derefOperandType(ctx,be.left,block);
		}
		if(operand instanceof FunctionCall fc&&fc.callee!=null){
			FunctionSymbol fs=null;
			if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol m){
				fs=m;
			}
			else if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol m){
				fs=m;
			}
			if(fs!=null&&fs.returnType!=null&&fs.returnType.trim().endsWith("&")){
				String rt=normalizeTypeName(fs.returnType);
				// 模板本体的 operator[] 符号 returnType 仍是未替换的 T&/E&（实例在 IR 阶段
				// 才生成，AST 节点的 resolvedSymbol 没回写）→ 按 receiver 容器的泛型实参
				// 补出具体元素类型，否则 genUnary 用 elemWidth("T") 默认 8 →
				// `values[s]`（E=int32）生成 load/store I64，越界写 8 字节破坏堆。
				if(rt.endsWith("&")&&isUnresolvedTemplateParam(ctx,
						rt.substring(0,rt.length()-1))&&fc.callee instanceof MemberAccessExpr ma2&&ma2.object!=null){
					String recv=inferOwnerTypeInBlock(ctx,ma2.object,block);
					if(isGenericTypeName(ctx,recv)){
						String elem=genericArg0(ctx,recv);
						if(elem!=null) return elem+"&";
					}
				}
				return rt;
			}
		}
		return inferOwnerTypeInBlock(ctx,operand,block);
	}

	public static String inferOwnerTypeInBlock(NiuUuIRContext ctx,ASTNode obj,NiuUuIRCodeBlock block){
		if(obj!=null&&block!=null){
			if(obj.getType()==ASTType.IDENTIFIER){
				String t=block.localTypes.get(((Identifier)obj).value);
				if(t!=null) return (t);
			}
			// 成员链的 owner 类型（递归）：`b.inner.s` 的 owner 是 `b.inner` 的类型。
			// 语义分析对局部变量的成员链常常只解析第一层，全局推断拿不到 → 字段偏移
			// 和字段类型都会退化（实测 `b.inner.s.length` 取到偏移 0、类型退化成 String）。
			if(obj.getType()==ASTType.MEMBER_ACCESS){
				MemberAccessExpr ma=(MemberAccessExpr)obj;
				String oo=inferOwnerTypeInBlock(ctx,ma.object,block);
				String ft=fieldTypeOfOwner(ctx,oo,ma.member!=null?ma.member.value:null);
				if(ft!=null) return (ft);
			}
			// 元素类型 = 数组的 owner 类型。这里必须继续走块内推断：
			// 局部变量会遮蔽同名全局变量，用 inferOwnerType 会把局部数组解析成
			// 别的文件里的同名全局（ArrayElemTest：t2() 的局部 s: Array<Box> 与
			// ClassTest 的全局 s: IShape 同名 → s[0].v 曾解析成偏移 0 / 类型 String，
			// 生成 `load r16,[o1+0]` 后当 String 打印，直接读到 ARC 头）。
			if(obj.getType()==ASTType.SUBSCRIPT_EXPR){
				SubscriptExpr se=(SubscriptExpr)obj;
				String at=inferOwnerTypeInBlock(ctx,se.array,block);
				if(at!=null){
					if(isGenericTypeName(ctx,at)) return genericArg0(ctx,at);
					if(at.endsWith("[]")) return at.substring(0,at.length()-2);
					if(at.endsWith("*")) return at.substring(0,at.length()-1);
				}
			}
			// 二元表达式不再有「运算符重载返回类型」这一支：`"a" + "b"` 这类已经被
			// AST Lowering 改成 operator+ 调用，IR 看到的 BinaryExpr 只有数值运算。
		}
		return inferOwnerType(ctx,obj);
	}

	public static String inferArrayLiteralType(NiuUuIRContext ctx){
		throw new RuntimeException("[IR] 数组字面量不应到达 IR：AST 阶段必须已降级为 new Array<T>(n)+逐元素赋值");
	}

	public static String inferTypeInBlock(NiuUuIRContext ctx,ASTNode a,NiuUuIRCodeBlock block){
		if(a!=null&&block!=null){
			if(a.getType()==ASTType.IDENTIFIER){
				String t=block.localTypes.get(((Identifier)a).value);
				if(t!=null){
					// 引用别名局部（var r: T&）当右值用时类型就是 T（读 r 已解引用）：
					// 不剥掉 & 的话 `print(r)` 的实参类型是 "int&"，匹配不到 print(int32)，
					// 重载解析会退化到 print(String) → 把 40 当字符串指针 → 非法访问。
					if(t.endsWith("&")&&block.refAliasNames.contains(((Identifier)a).value)){
						return (derefType(ctx,t));
					}
					return (t);
				}
			}
			// 函数名（`fold(arr,0,addi)`）/ `&函数名` 作实参：静态类型是函数指针类型
			// `(int32,int32)->int32`。缺这一支时实参类型推成 null/int32 → 重载匹配失败
			// 报「无参数类型兼容的重载」。
			if(a.getType()==ASTType.IDENTIFIER){
				String fpt=fnPtrTypeOfIdentifier(ctx,(Identifier)a);
				if(fpt!=null) return fpt;
			}
			if(a.getType()==ASTType.EXPR_UNARY&&System.getenv("NIUUU_DBG_FP")!=null){
				UnaryExpr du=(UnaryExpr)a;
				System.err.println(
						"[dbg-fp] unary op="+du.op+" operand="+(du.operand==null?"null":du.operand.getType()+" sym="+(du.operand instanceof Identifier?String.valueOf(
								((Identifier)du.operand).resolvedSymbol):"-")));
			}
			if(a.getType()==ASTType.EXPR_UNARY&&"&".equals(((UnaryExpr)a).op)&&((UnaryExpr)a).operand instanceof Identifier){
				String fpt=fnPtrTypeOfIdentifier(ctx,(Identifier)((UnaryExpr)a).operand);
				if(fpt!=null) return fpt;
			}
			// 一元解引用 `*p` —— 结果类型是操作数类型剥掉 &/*（否则实参类型是 "int&"，
			// print 匹配不到 print(int32)，退化成 print(String) 把值当指针 → 非法访问）。
			if(a.getType()==ASTType.EXPR_UNARY&&"*".equals(((UnaryExpr)a).op)){
				String ot=inferTypeInBlock(ctx,((UnaryExpr)a).operand,block);
				if(ot!=null&&ot.endsWith("&")) return (derefType(ctx,ot));
				if(ot!=null&&ot.endsWith("*")) return (ot.substring(0,ot.length()-1));
			}
			// 数组字面量：元素全部一致 → Array<elem>；空/异构/未知 → Array<Object>。
			// 缺失时 LITERAL_ARRAY 被推成 null，print([c[0],c[1]]) 的重载解析退化
			// 成第一个同名重载（print(String)），把数组对象当字符串指针 → 运行期崩溃。
			if(a.getType()==ASTType.LITERAL_ARRAY){
				return inferArrayLiteralType(ctx);
			}
			// 字段访问 / 下标：**仅当块内推断的 owner 与全局推断不一致时**才用块内的结果。
			// 不一致即说明发生了同名遮蔽（局部变量被别的文件里的同名全局抢走），此时
			// 非块内推断会把成员类型串到别的类上（ArrayElemTest：s[0].v 曾推成 String
			// → print 选到 print(String) 重载，把 ARC 头当字符串指针用）。
			// 其余情况保持原逻辑不变（枚举常量 `EnumType.CONST` 等特判走 inferArgType）。
			if(a.getType()==ASTType.MEMBER_ACCESS){
				MemberAccessExpr ma=(MemberAccessExpr)a;
				String ob=inferOwnerTypeInBlock(ctx,ma.object,block);
				// 块内能推断出 owner 时优先按字段类型取（含模板实参替换）：
				// Array<byte>.arr 的字段声明是 T*，inferArgType 拿不到块内局部 owner
				// 会退回未替换的 "T*"，指针算术把元素宽度兜底成 8（st.arr+2 编译成 +16）。
				if(ob!=null){
					String ft=fieldTypeOfOwner(ctx,ob,ma.member!=null?ma.member.value:null);
					if(ft!=null) return (ft);
				}
				// 兜底：块内拿不到 owner（如枚举常量）时按全局符号表推断
				if(inferArgType(ctx,a)==null){
					String ob2=inferOwnerType(ctx,ma.object);
					if(ob2!=null){
						String ft2=fieldTypeOfOwner(ctx,ob2,ma.member!=null?ma.member.value:null);
						if(ft2!=null) return (ft2);
					}
				}
			}
			// 下标：类/结构体（含 Array<T>）的 [] 已经在 AST Lowering 阶段变成
			// `*(x.operator[](i))`，IR 这里只会见到指针 / 栈数组的下标。
			if(a.getType()==ASTType.SUBSCRIPT_EXPR){
				String ob=inferOwnerTypeInBlock(ctx,a,block);
				String og=inferOwnerType(ctx,a);
				if(ob!=null&&!ob.equals(og)) return (ob);
			}
			// A1.8/B.19：通过函数指针调用 p(args) → 返回类型取指针类型的返回部分。
			// 不处理的话 print(p(41)) 的实参类型会退回非块内推断 → 选到 print(String)
			// （把 int 当字符串指针 → 运行期 0xCC 崩溃）。
			if(a.getType()==ASTType.FUNC_CALL){
				FunctionCall fpc=(FunctionCall)a;
				// **直接调用**已知函数（含模板函数 `tmax<int>(3,5)`）时不能走"函数指针调用"
				// 分支：callee 的静态类型是 `(T,T)->T`，取返回部分得到未替换的 `T`，
				// 外层重载解析（assertEqual(tmax&lt;int&gt;(3,5),5)）就报「无参数类型兼容的重载」。
				// 只有 callee 是**局部变量/字段/数组元素**（真函数指针值）时才取指针返回类型。
				// 判据用符号类别：形参 `fn applyTwice(f: FPtr,..)` 里的 f 也是 VariableSymbol，
				// 按名字查函数表会把它误判成直接调用（同名的顶层函数 f）。
				boolean directCall=fpc.callee instanceof Identifier fcid&&fcid.value!=null&&!block.localTypes.containsKey(fcid.value)
								   // 形参（`fn applyTwice(f: FPtr, ..)` 里的 f）即使被 S2 绑成了
								   // FunctionSymbol（同名顶层函数），也是**函数指针值**，必须走间接调用
								   &&!ctx.paramTypes.containsKey(fcid.value)
								   // 显式模板调用可能没有 resolvedSymbol（S2 只登记模板本体），
								   // 但 callee 仍是函数名，必须按实例返回类型推断。
								   &&(fcid.resolvedSymbol instanceof FunctionSymbol||!fpc.templateTypeName.isEmpty());
				// 直接调用：按「名字 + 块内实参类型」解析目标函数的**返回类型**。
				// 不能靠 callee 的静态类型——S2 回填的占位符号返回类型是 void
				// （`print(testA(new Cat()))` 曾因此实参类型推成 null → 重载解析失败）；
				// 也不能当函数指针取返回部分——模板本体的返回类型是未替换的 `T`
				// （`assertEqual(tmax&lt;int&gt;(3,5),5)` 曾因此报「无参数类型兼容的重载」）。
				if(directCall){
					String dr=directCallReturnType(ctx,((Identifier)fpc.callee).value,fpc,block);
					if(dr!=null) return dr;
				}
				if(fpc.callee!=null&&!directCall&&(fpc.callee.getType()==ASTType.IDENTIFIER||fpc.callee.getType()==ASTType.SUBSCRIPT_EXPR||fpc.callee.getType()==ASTType.MEMBER_ACCESS)){
					// A1.8/B.19 + 函数指针统一表示：通过函数指针值调用 p(args)，
					// callee 可以是标识符（fnptr 变量）、下标（fnptr 数组元素 arr[0](5)、
					// 或成员访问（fnptr 字段 obj.fpField(x) / 闭包改写形 x.__fn(x,...)）——
					// 返回类型一律取 callee 表达式类型（fnptr 形如 (args)->ret）的返回部分。
					String fpRet=funcPtrReturnType(ctx,inferTypeInBlock(ctx,fpc.callee,block));
					if(fpRet!=null) return fpRet;
				}
				// item 20：闭包调用 counter(...) → 返回类型取 __fn 的返回部分
				String cloRet=closureCallReturnType(ctx,fpc);
				if(cloRet!=null) return cloRet;
				// item 20/A1.8：`obj.fpField(args)` 的返回类型
				String fpFieldRet=fpFieldCallReturnType(ctx,fpc);
				if(fpFieldRet!=null) return fpFieldRet;
			}
			// 复合表达式：把块内推断**递归**用下去。否则 `s[0].v + s[1].v` 这类表达式的
			// 操作数会退回非块内推断（被同名全局串号）→ 实参类型推不出来 → 重载解析
			// 退化成"第一个同名重载"（曾把 int 实参送到 print(String)，当字符串指针用）。
			if(a.getType()==ASTType.EXPR_BINARY){
				BinaryExpr be=(BinaryExpr)a;
				// instanceof：右侧是类型名（不推断为值表达式），结果恒为 bool（与 S2 inferExprType 一致）
				if("instanceof".equals(be.op)) return "bool";
				if(isCompareOp(ctx,be.op)||"&&".equals(be.op)||"||".equals(be.op)) return "bool";
				// 运算符重载（String 的 +/* 等）已在 AST Lowering 阶段变成函数调用，
				// IR 的 BinaryExpr 只剩数值运算 → 直接走下面的数值拓宽。
				// String 连接：任一操作数是 String → 结果是 String。缺了它 `"FAIL " + name +
				// ": not sorted"` / `name + " OK, sum=" + before` 推成 null → print 重载解析
				// 失败（严格化后"未找到函数符号 print"；宽松版静默降级到 print(String) 把
				// 别的类型当 String 指针用）。
				// C-182：删除 IR 侧的标准库 String 特判（malabehavior「IR 绝不能耦合标准库」）。
				// 字符串拼接必须在 AST Lowering 阶段降级为普通函数调用；若仍有 BinaryExpr
				// 带 String 操作数，那是 lowering 缺口，应由 IR 的 fail-closed 门禁报错，
				// 而不是在 IR 里认出 String 再猜结果类型。
				String l=unboxedNumeric(ctx,inferTypeInBlock(ctx,be.left,block));
				String r=unboxedNumeric(ctx,inferTypeInBlock(ctx,be.right,block));
				if(l==null) return r;
				if(r==null) return l;
				String w=yzrilyzr.mala.CodeUtil.numericWider(l,r);
				return w!=null?w:(l.equals(r)?l:null);
			}
			if(a.getType()==ASTType.EXPR_UNARY){
				UnaryExpr ue=(UnaryExpr)a;
				// 一元运算符重载已在 AST Lowering 阶段变成调用，这里只剩内建一元运算。
				if("!".equals(ue.op)) return "bool";
				// 取地址 `&f`（f 是顶层函数）：函数指针类型（与裸函数名同一套表示）
				if("&".equals(ue.op)&&ue.operand instanceof FunctionCall tfc&&tfc.templateRef){
					FunctionSymbol inst=explicitTemplateRef(ctx,tfc);
					if(inst!=null) return fnPtrTypeOf(ctx,inst);
				}
				if("&".equals(ue.op)&&ue.operand instanceof Identifier){
					String fpt=fnPtrTypeOfIdentifier(ctx,(Identifier)ue.operand);
					if(fpt!=null) return fpt;
				}
				// 取地址 `&var` / `&obj.field`：类型 = 操作数类型 + *（T → T*）
				// （native 出参 `attr: FileAttributes*` ← `&a` 曾被推成 T → 重载失败）
				if("&".equals(ue.op)){
					String ot=inferTypeInBlock(ctx,ue.operand,block);
					if(ot!=null){
						String base=ot.endsWith("&")?ot.substring(0,ot.length()-1):ot;
						return (base+"*");
					}
				}
				return unboxedNumeric(ctx,inferTypeInBlock(ctx,ue.operand,block));
			}
			if(a.getType()==ASTType.EXPR_TERNARY){
				TernaryExpr te=(TernaryExpr)a;
				String t=unboxedNumeric(ctx,inferTypeInBlock(ctx,te.trueExpr,block));
				String f=unboxedNumeric(ctx,inferTypeInBlock(ctx,te.falseExpr,block));
				// 安全访问链 lowering 出来的 `cond ? null : x`：null 分支不参与定型，
				// 直接取另一分支（否则 assertEqual(arr?.[1], 2) 的实参类型是 null）
				if(t==null||"null".equals(t)) return f;
				if(f==null||"null".equals(f)) return t;
				String w=yzrilyzr.mala.CodeUtil.numericWider(t,f);
				return w!=null?w:t;
			}
			// 普通函数调用的兜底重载解析：用块内实参类型（符号已回填时走 inferArgType 即可）
			if(a.getType()==ASTType.FUNC_CALL){
				FunctionCall fc=(FunctionCall)a;
				// item 20：闭包调用 counter(...) → 返回类型取 __fn 的返回部分
				String cloRet=closureCallReturnType(ctx,fc);
				if(cloRet!=null) return cloRet;
				// item 20/A1.8：`obj.fpField(args)` 的返回类型（否则 print 会选错重载）
				String fpFieldRet=fpFieldCallReturnType(ctx,fc);
				if(fpFieldRet!=null) return fpFieldRet;
				// 编译器内建的值类型（否则实参重载解析会退化）
				if(fc.callee instanceof Identifier){
					String cn=((Identifier)fc.callee).value;
					if("__niuuu_sizeof".equals(cn)) return "int";
					// 编译期布尔常量内建（断言/条件里用到时也要能推断出 bool）
					if("__niuuu_is_trivially_copyable".equals(cn)) return "bool";
					if("__niuuu_has_native".equals(cn)) return "bool";
					if("__niuuu_sqrt".equals(cn)||"__niuuu_fma".equals(cn)) return "float64";
					if("__niuuu_import_file_bytes".equals(cn)) return "byte*";
					// 裸方法调用（hashCode()/toString() 等，模板字符串的 String.valueOf(hashCode())
					// 实参）：按当前类的方法解析返回类型（与 partTypeOf 的兜底一致），
					// 否则 valueOf 重载解析拿到 null →「实参类型无法完全推断」编译失败
					if(ctx.currentOwnerType!=null){
						TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
						FunctionSymbol f=ts!=null?findMethodByName(ctx,ts,cn):null;
						if(f!=null) return (derefType(ctx,normalizeTypeName(f.returnType)));
					}
				}
				if(fc.callee instanceof Identifier&&!(((Identifier)fc.callee).resolvedSymbol instanceof FunctionSymbol)){
					List<String> ats=new ArrayList<>();
					if(fc.args!=null){
						for(ASTNode arg: fc.args.args) ats.add(inferTypeInBlock(ctx,arg,block));
					}
					FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,((Identifier)fc.callee).value,ats.size(),ats);
					if(fs!=null) return (derefType(ctx,normalizeTypeName(fs.returnType)));
				}
				// 直接成员方法调用 `bytes.data()`：无块上下文的 inferArgType 拿不到局部
				// 接收者（inferOwnerType 返回 null），只能给出未替换的 T*；这里用块内
				// owner 补一次模板实参替换，否则重载解析 [int64,T*,int32] 匹配不到
				// [int64,int8*,int32]（std Thread.setName 全线编译失败）。
				if(fc.callee instanceof MemberAccessExpr ma){
					String ob=inferOwnerTypeInBlock(ctx,ma.object,block);
					if(ob!=null){
						String raw=inferArgType(ctx,a);
						String sub=substReturnByReceiver(ctx,raw,ob);
						if(sub!=null&&!sub.equals(raw)) return sub;
					}
				}
			}
		}
		return inferArgType(ctx,a);
	}

	public static List<String> templateArgsOf(NiuUuIRContext ctx,FunctionCall fc){
		if(fc!=null&&!fc.templateTypeName.isEmpty()){
			List<String> out=new ArrayList<>();
			for(TypeInfo ti: fc.templateTypeName) out.add(typeNameOf(ctx.dict,ti));
			return out;
		}
		if(fc!=null&&fc.callee!=null&&fc.callee.getType()==ASTType.TYPE_INFO){
			TypeInfo ti=(TypeInfo)fc.callee;
			if(!ti.templateTypeName.isEmpty()){
				List<String> out=new ArrayList<>();
				for(TypeInfo a: ti.templateTypeName) out.add(typeNameOf(ctx.dict,a));
				return out;
			}
		}
		return null;
	}

	public static String directCallReturnType(NiuUuIRContext ctx,String name,FunctionCall fc,NiuUuIRCodeBlock block){
		if(name==null) return null;
		List<String> ats=new ArrayList<>();
		if(fc!=null&&fc.args!=null){
			for(ASTNode arg: fc.args.args) ats.add(inferTypeInBlock(ctx,arg,block));
		}
		// 类/接口成员方法（隐式 this 裸调用）不在全局函数表，S2 已把符号绑到 callee，
		// 优先用它取返回类型。
		if(fc!=null&&fc.callee instanceof Identifier cid&&cid.resolvedSymbol instanceof FunctionSymbol bound&&bound.returnType!=null&&!"void".equals(
				normalizeTypeName(bound.returnType))){
			return substitutedReturnOf(ctx,bound,fc,ats);
		}
		FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,name,ats.size(),ats);
		if(fs==null||!fs.templateParams.isEmpty()){
			FunctionSymbol tpl=fs!=null?fs:findTemplateFunction(ctx,name);
			if(tpl==null) return fs!=null?substitutedReturnOf(ctx,fs,fc,ats):null;
			return substitutedReturnOf(ctx,tpl,fc,ats);
		}
		return substitutedReturnOf(ctx,fs,fc,ats);
	}

	public static String substitutedReturnOf(NiuUuIRContext ctx,FunctionSymbol fs,FunctionCall fc){
		return substitutedReturnOf(ctx,fs,fc,null);
	}

	public static String substitutedReturnOf(NiuUuIRContext ctx,FunctionSymbol fs,FunctionCall fc,List<String> argTypes){
		if(fs==null||fs.returnType==null) return null;
		if("void".equals(derefType(ctx,normalizeTypeName(fs.returnType)))) return null;
		String rt=fs.returnType;
		if(!fs.templateParams.isEmpty()){
			List<String> targs=templateArgsOf(ctx,fc);
			if(targs==null){
				List<String> ats=argTypes;
				if(ats==null){
					ats=new ArrayList<>();
					if(fc!=null&&fc.args!=null){
						for(ASTNode arg: fc.args.args) ats.add(inferArgType(ctx,arg));
					}
				}
				targs=deduceTemplateArgs(ctx,fs,ats);
			}
			List<String> tps=new ArrayList<>(fs.templateParams);
			if(targs!=null&&targs.size()==tps.size()){
				Map<String,String> subst=new HashMap<>();
				for(int k=0;k<targs.size();k++) subst.put(tps.get(k),targs.get(k));
				rt=SemanticUtil.substituteType(rt,subst);
			}
			else{
				// 推导不出模板实参：返回类型仍是占位符 `T`，不能当实参类型用
				return null;
			}
		}
		return (derefType(ctx,normalizeTypeName(rt)));
	}

	public static FunctionSymbol findTemplateFunction(NiuUuIRContext ctx,String originalName){
		for(FunctionSymbol f: ctx.symbolTable.findFunctionsByOriginalName(originalName)){
			if(!f.templateParams.isEmpty()) return f;
		}
		return null;
	}

	public static void repairTemplateSymbol(NiuUuIRContext ctx,FunctionSymbol fs){
		if(fs==null) return;
		if(fs.templateParams.isEmpty()&&fs.declaration instanceof FunctionDecl fd){
			for(TypeInfo ti: fd.templateTypeName){
				if(ti!=null&&ti.name!=null&&ti.name.value!=null) fs.templateParams.add(ti.name.value);
			}
		}
		if(fs.params.isEmpty()&&fs.declaration instanceof FunctionDecl fd2&&fd2.arguments!=null){
			for(Parameter p: fd2.arguments.params){
				if(p==null) continue;
				fs.addParam(p.name!=null?p.name.value:null,p.type!=null?typeNameOf(ctx.dict,p.type):null,p.defVal!=null,p);
				fs.params.get(fs.params.size()-1).isVarArg=p.isVarArg;
			}
		}
	}

	public static List<String> deduceTemplateArgs(NiuUuIRContext ctx,FunctionSymbol tpl,List<String> callTypes){
		List<String> params=new ArrayList<>(tpl.templateParams);
		if(params.isEmpty()) return null;
		Map<String,String> subst=new HashMap<>();
		for(int i=0;i<tpl.params.size()&&i<callTypes.size();i++){
			String pt=tpl.params.get(i).typeName;
			String at=callTypes.get(i);
			if(pt==null||at==null) continue;
			// ★ null 字面量不携带类型信息，**不能**用来推导模板实参（Java 同口径：
			//   `<T> void f(T)` 传 null 在 Java 里推成 Object，但那等于静默替用户选类型）。
			//   这里直接跳过 → 推不全 → 调用点报"无匹配重载"编译错误；要接受 null 就写
			//   专门的 `fn f(null)` 重载（parser 形态 2 / S2 B.7 已支持），或显式 cast。
			if("null".equals(at)) continue;
			for(String p: params){
				if(subst.containsKey(p)) continue;
				if(pt.equals(p)){
					subst.put(p,at);
				}
				else if(isGenericTypeName(ctx,pt)){
					String inner=genericArg0(ctx,pt);
					if(inner!=null&&inner.equals(p)&&isGenericTypeName(ctx,at)){
						subst.put(p,genericArg0(ctx,at));
					}
				}
			}
		}
		if(subst.size()!=params.size()) return null;
		List<String> out=new ArrayList<>();
		for(String p: params) out.add(subst.get(p));
		return out;
	}

	public static FunctionSymbol instantiateTemplateFunction(NiuUuIRContext ctx,FunctionSymbol tpl,List<String> targs){
		return instantiateTemplateFunction(ctx,tpl,targs,false);
	}

	public static FunctionSymbol instantiateTemplateFunction(NiuUuIRContext ctx,FunctionSymbol tpl,List<String> targs,boolean explicit){
		if(tpl==null||targs==null||targs.size()!=tpl.templateParams.size()) return null;
		// 模板泛型约束（T: A & B | C）在 IR 侧函数模板实例化入口再校验一次：
		// S3 只覆盖类型模板，函数模板直到这里才拿到实参。
		if(!tpl.templateConstraints.isEmpty()){
			String bad=yzrilyzr.niuuu.semantic.TemplateConstraints.check(ctx.symbolTable,tpl.templateConstraints,new ArrayList<>(tpl.templateParams),
																		 targs,"函数模板 "+tpl.originalName+"<"+String.join(", ",tpl.templateParams)+">");
			if(bad!=null) yzrilyzr.niuuu.semantic.SemanticUtil.error("[模板约束] "+bad,tpl.declaration);
		}
		Map<String,String> subst=new HashMap<>();
		// 成员模板方法（`Box<int>.twice<U>`）：实例方法的 templateSubst 已含类模板实参
		// （T→int32），必须并进来 —— 方法体里的 `cast<U>(value)`（value 的声明类型是 T）
		// 少了 T 的替换就会按未知类型做恒等转换（实测打出 0.000000）。
		if(tpl.templateSubst!=null) subst.putAll(tpl.templateSubst);
		int idx=0;
		for(String p: tpl.templateParams) subst.put(p,targs.get(idx++));
		String baseName=substituteMangle(ctx,tpl.name,subst);
		FunctionSymbol inst=ctx.symbolTable.getFunction(baseName);
		// 普通推导实例保持旧 mangle（既有模板调用/跨模块引用依赖它）；
		// 只有**显式** `test<int>` 且 base 名称已被具体函数或另一组模板实参占用时，
		// 才加 `[tpl:...]` 后缀区分（用户规范：显式特化可能与具体函数 mangle 冲突）。
		if(inst!=null&&(!explicit||sameTemplateSubst(ctx,inst.templateSubst,subst))) return inst;
		String instName=baseName;
		if(inst!=null){
			instName=baseName+"[tpl:"+String.join(",",targs)+"]";
			inst=ctx.symbolTable.getFunction(instName);
			if(inst!=null) return inst;
		}
		// 每个模板实例必须持有独立 AST：lowerLate（尤其 is_obj_ref/has_destructor
		// 就地替换成 BooleanLiteral）会修改节点，共享 declaration 会让先生成的实例
		// 污染后续实例（String 判 true 后 int32 实例也跟着 release）。
		inst=ctx.symbolTable.defineFunction(instName,yzrilyzr.niuuu.semantic.ASTCloner.cloneKeepSemantic(tpl.declaration));
		inst.originalName=tpl.originalName;
		// COMDAT 模板模型：实例代码在使用方模块生成（defineFunction 已置本模块名）；
		// 外部模板（依赖模块）的实例 ownerModule 不能继承依赖模块，否则会被误判跨模块调用
		inst.ownerType=tpl.ownerType;
		inst.sourceName=tpl.sourceName;
		inst.isStatic=tpl.isStatic;
		inst.isNative=tpl.isNative;
		inst.returnType=SemanticUtil.substituteType(tpl.returnType,subst);
		for(ParamSymbol p: tpl.params){
			inst.addParam(p.name,SemanticUtil.substituteType(p.typeName,subst),p.hasDefault,p.declaration);
			// 变长形参标记必须随实例复制：否则实例丢了 isVarArg，调用点不打包，
			// 把尾部实参直接按普通参数传（模板 + 可变参数时 `sum(1L,2L)` 传成裸 2）。
			inst.params.get(inst.params.size()-1).isVarArg=p.isVarArg;
		}
		inst.templateSubst=subst;
		// 标记为模板单态化实例：不参与重载解析（它只是某次调用投影出的具体函数，
		// 不是源码里的重载）。否则 `print(null)` 会绑到先前生成的 print<String>
		// （null 可赋给任何引用类型），绕过"null 不能推导模板形参"的规则。
		inst.isTemplateInstance=true;
		// 模板体里的 `Array<T>` 在 S3 扫描时因 T 不具体而没有物化；实例化后
		// `Array<int64>` 等必须补物化（方法/布局），否则 `v[i]` 查不到 operator[]。
		ensureTemplateTypeInstance(ctx,inst.returnType);
		for(ParamSymbol p: inst.params) ensureTemplateTypeInstance(ctx,p.typeName);
		return inst;
	}

	public static void ensureTemplateTypeInstance(NiuUuIRContext ctx,String typeName){
		if(typeName==null||!typeName.contains("<")) return;
		new yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS3(ctx.compiler,ctx.symbolTable).ensureTemplateType(typeName);
	}

	public static FunctionSymbol explicitTemplateRef(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.callee==null) return null;
		String name;
		List<String> targs=templateArgsOf(ctx,fc);
		if(fc.callee.getType()==ASTType.IDENTIFIER){
			name=((Identifier)fc.callee).value;
		}
		else if(fc.callee.getType()==ASTType.TYPE_INFO&&((TypeInfo)fc.callee).name!=null){
			name=((TypeInfo)fc.callee).name.value;
		}
		else return null;
		if(targs==null||targs.isEmpty()){
			throw new RuntimeException("[IR] 显式模板函数引用缺少模板实参："+name);
		}
		FunctionSymbol tpl=findTemplateFunction(ctx,name);
		if(tpl==null){
			// TYPE_INFO 形态也可能是模板类型构造 `Vector<int>(...)`：不是模板函数，
			// 交回调用方按构造路径处理。
			return null;
		}
		FunctionSymbol inst=instantiateTemplateFunction(ctx,tpl,targs,true);
		if(inst==null){
			throw new RuntimeException("[IR] 无法实例化模板函数 "+name+"<"+String.join(",",targs)+">"+where(ctx));
		}
		return inst;
	}

	public static String substituteMangle(NiuUuIRContext ctx,String mangle,Map<String,String> subst){
		if(mangle==null||subst==null||subst.isEmpty()) return mangle;
		String[] seg=mangle.split("_",-1);
		for(int i=0;i<seg.length;i++){
			String s=seg[i];
			if(s.isEmpty()) continue;
			// 返回类型段形如 "->T"：保留箭头，只替换后半段
			String lead=s.startsWith("->")?"->":"";
			String body=lead.isEmpty()?s:s.substring(2);
			String rep=SemanticUtil.substituteType(body,subst);
			seg[i]=lead+rep;
		}
		return String.join("_",seg);
	}

	public static void ensureInstanceMethodCode(NiuUuIRContext ctx,FunctionSymbol m){
		if(m==null||m.declaration==null||m.ownerType==null) return;
		TypeSymbol ts=ctx.symbolTable.getType(m.ownerType);
		if(ts!=null&&ts.name!=null&&ts.name.contains("<")) ensureTemplateInstanceCode(ctx,m);
	}

	public static void ensureTemplateInstanceCode(NiuUuIRContext ctx,FunctionSymbol inst){
		if(inst==null||ctx.emittedTemplateInstances.contains(inst.name)) return;
		if(ctx.templateInstanceDepth>=64){
			throw new RuntimeException("[IR] 模板实例化递归过深（≥64 层，可能是模板体内不断产生新的"+"类型实例导致无限递归）："+inst.name+where(ctx));
		}
		ctx.templateInstanceDepth++;
		try{
			ensureTemplateInstanceCode0(ctx,inst);
		}finally{
			ctx.templateInstanceDepth--;
		}
	}

	public static void ensureTemplateInstanceCode0(NiuUuIRContext ctx,FunctionSymbol inst){
		if(inst==null||ctx.emittedTemplateInstances.contains(inst.name)) return;
		FunctionDecl fd=inst.declaration instanceof FunctionDecl?(FunctionDecl)inst.declaration:null;
		DestructorFuncDecl dd=inst.declaration instanceof DestructorFuncDecl?(DestructorFuncDecl)inst.declaration:null;
		ConstructorFuncDecl cd=inst.declaration instanceof ConstructorFuncDecl?(ConstructorFuncDecl)inst.declaration:null;
		if((fd==null&&dd==null&&cd==null)||(fd!=null&&fd.code==null)||(dd!=null&&dd.code==null)||(cd!=null&&cd.code==null)){
			// 千万不要在这里把 name 记进 emitted：符号还没有 declaration（S3 尚未复制）
			// 时先记，后续真正拿到 AST 的实例就永远不会生成代码，链接器报
			// 「未找到同模块函数 s_init_Box<int32>_...」。
			return;
		}
		// 这类模板实例的方法体到 IR 阶段才被物化，主 AST Lowering 遍历看不到它们。
		// ★ 先把模板形参替换成具体类型（T→Box）：否则 slotTypeOf 看到 arrPtr:T* 时
		//   elem="T" 判不出引用 → arrPtr[i]=null 只发裸 store 不 release（实测
		//   CustomStdTest 的 operator_delete_array<Box*> 漏 3 个 Box）。
		//   declaration 是 instantiateTemplateFunction 独占的 clone，替换不污染其它实例。
		if(inst.templateSubst!=null&&!inst.templateSubst.isEmpty()&&!inst.astSpecialized){
			yzrilyzr.niuuu.semantic.NiuUuASTMonomorphizer.substituteTypes(inst.declaration,inst.templateSubst);
			// 类型替换后必须补跑完整 ARC 所有权分析（赋值杀旧/块尾释放），否则
			// arrPtr[i]=null 这类引用槽写入只有裸 store、没有 release。
			yzrilyzr.niuuu.semantic.NiuUuASTArcOwnership.lower(
					new java.util.ArrayList<yzrilyzr.niuuu.parser.ASTNode>(java.util.Collections.singletonList(inst.declaration)),
					ctx.symbolTable,null);
		}
		// 在生成代码前补跑同一套 ARC lowering（纯 AST 变换，幂等），保证 IR 只看到
		// 普通指针加法、原子操作和 __rel$obj 调用。
		yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lowerLate(inst.declaration,ctx.symbolTable);
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lowerLate(ctx.dict,inst.declaration,ctx.symbolTable);
		// 编译期常量内建：模板实例体里 T 已具体化，is_obj_ref(T)/has_destructor(T)
		// 必须就地替换成 BooleanLiteral，否则死分支消除不生效（delete[] 漏 release）。
		yzrilyzr.niuuu.semantic.NiuUuASTIntrinsicLowering.lowerLate(ctx.dict,inst.declaration,ctx.symbolTable,inst.templateSubst);
		yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lowerLate(inst.declaration,ctx.symbolTable);
		ctx.emittedTemplateInstances.add(inst.name);
		String auditLvl=System.getenv("MALA_IR_AUDIT");
		if(auditLvl!=null&&!auditLvl.isEmpty()&&!"0".equals(auditLvl)){
			// 口径：只有真的带类级替换表（templateSubst!=null）的才是「模板实例」。
			// subst==null 的两类东西（`i_m_Object` 的 getClass/equals 形式体、
			// `c_dsty_String` 这类普通析构）本来就要在使用方模块物化，拿它们当
			// 「未具体化」会把真实待办数虚高 3 倍（C-136 实测 689 里 447 条是噪音）。
			String tag=inst.templateSubst==null?" [AST形式体（非模板实例）]":(inst.astSpecialized?" [AST已具体化]":" [AST未具体化]");
			System.err.println("[AUDIT-IR-TPL] 实例代码由 IR 生成: "+inst.name+" subst="+inst.templateSubst+tag+("2".equals(auditLvl)?(" ← "+where(ctx)):""));
		}
		NiuUuIRCodeBlock codeBlock=new NiuUuIRCodeBlock();
		codeBlock.srcCtx=ctx.srcPosCtx;
		String savedOwner=ctx.currentOwnerType;
		// 实例化发生在任意函数体中（ARC 释放点等）：外层函数的形参表必须保存/恢复，
		// 否则 beginFunction 清空后外层形参名全部丢失（实测：checkIndex 的 index 找不到）
		Map<String,String> savedParams=new HashMap<>(ctx.paramMap);
		Map<String,String> savedParamTypes=new HashMap<>(ctx.paramTypes);
		// ★ ARC 作用域栈同样必须隔离：实例函数体里的 return 会 arcReleaseAllScopes，
		// 若复用外层栈，会把外层函数残留的局部槽（如 main 的数组变量）当成实例函数自己的
		// 局部来 release —— 生成对未初始化栈槽的析构/释放（data() 实例曾 free 垃圾指针崩溃）。
		// 用引用替换而非 clear：外层可能在迭代 scopes（emitLoopJump 的 for-each），
		// clear 触发 ConcurrentModificationException。
		java.util.ArrayDeque<java.util.List<String[]>> savedScopes=ctx.scopes;
		ctx.scopes=new java.util.ArrayDeque<>();
		// ★ try 上下文栈同样必须隔离：实例函数体里的 return 会 emitTryExit 弹栈，
		// 若复用外层 tryContext，会把外层 try 的帧（如 TryCatchTest 的 finally）当成
		// 实例函数自己的来弹 —— 实例块里生成 IRExcPop+finally，而外层 try 的正常路径
		// 反而漏掉 pop/finally → 异常链帧残留，后续测试（WeakRefTest 析构）被残留帧
		// 捕获成假异常（access violation×2 + finally do something + Failed）。
		java.util.List<TryCtx> savedTryContext=ctx.tryContext;
		ctx.tryContext=new java.util.ArrayList<>();
		// ★ 返回类型上下文同样必须保存/恢复：beginFunction 会把 currentReturnTypeName 置成
		// 实例方法的返回类型（如 Array<T>.operator[] 的 `T&`→`int32&`）。实例化发生在
		// 任意表达式的求值过程中，不恢复的话**外层函数**后续的 `return` 会按实例方法的
		// 返回类型判定 —— 实测 JSON.jsonCodePointToString 的 `return String.valueOf(...)`
		// 被判成"引用返回需要 lvalue"，整模块编译失败。
		String savedReturnTypeName=ctx.currentReturnTypeName;
		String savedReturnStructType=ctx.currentReturnStructType;
		int savedImplicitThis=ctx.currentImplicitThis;
		ctx.currentOwnerType=inst.ownerType;
		// ★ 方法体已由 NiuUuASTClassSpecializer 具体化（astSpecialized=true）时，体内类型
		// 全是具体类型，这里**不能再挂模板替换表**：表里的 T/E 在具体 AST 里已不存在，
		// 挂着只会让残留的模板参数被"现场替换"掩盖过去，双轨就永远清不掉。
		beginFunction(ctx,inst.returnType,(inst.ownerType!=null&&!inst.isStatic)?1:0);
		if(fd!=null){
			// 静态方法无隐式 this（%p0 起）；实例方法 %p0 是 this
			int idx=(inst.ownerType!=null&&!inst.isStatic)?1:0;
			for(Parameter p: fd.arguments.params){
				if(p.name==null||p.name.value==null){
					idx++;
					continue;
				}
				ctx.paramMap.put(p.name.value,"%p"+idx);
				// 引用形参（T&）：同 putParam —— 调用点传地址，体内读写穿透
				// 变长形参：体内类型是 Array<elem>（同 putParamType）
				putParamType(ctx,p);
				idx++;
			}
		}
		else if(cd!=null){
			// 构造函数 %p0 是隐式 this，显式参数从 %p1 开始
			int idx=1;
			for(Parameter p: cd.arguments.params){
				if(p.name==null||p.name.value==null){
					idx++;
					continue;
				}
				ctx.paramMap.put(p.name.value,"%p"+idx);
				putParamType(ctx,p);
				idx++;
			}
			// 构造初始值列表：ctx.field = expr（模板替换后的字段偏移）
			for(InitializerEntry ie: cd.initializers){
				if(ie==null||ie.name==null) continue;
				List<ASTNode> ieArgs=initArgs(ctx,ie);
				if(ieArgs.isEmpty()) continue;
				if("this".equals(ie.name.value)){
					TypeSymbol ts=ctx.symbolTable.getType(inst.ownerType);
					List<String> cargs=new ArrayList<>();
					List<String> cargTypes=new ArrayList<>();
					for(ASTNode a: ieArgs) cargTypes.add(inferArgType(ctx,a));
					FunctionSymbol ctor=ts!=null?NiuUuIRResolve.resolveStructCtor(ctx,ts,cargTypes,cargTypes.size()):null;
					ArgumentList av=new ArgumentList();
					av.args=new ArrayList<>(ieArgs);
					int packVa=varArgPackIndex(ctx,ctor,cargTypes);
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
						throw new RuntimeException("[IR] 无法解析构造委托 this(...)，参数类型不匹配（"+inst.ownerType+"）");
					}
					continue;
				}
				ASTNode ieValue=ieArgs.get(0);
				int off=requireCtorInitFieldOffset(ctx,inst.ownerType,ie.name.value,inst.ownerType+" 的构造函数实例");
				String v=NiuUuIRGen.genExpr(ctx,ieValue,codeBlock);
				boolean owned=isOwnedExpr(ctx,ieValue);
				String ftype=requireCtorInitFieldType(ctx,inst.ownerType,ie.name.value,inst.ownerType+" 的构造函数实例");
				if(isRefType(ctx,ftype)){
					if(!owned) NiuUuIREmit.emitRetain(ctx,v,ftype,codeBlock);
				}
				codeBlock.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"%p0+"+off,v,irTypeForWidth(ctx,sizeOfTypeForWidth(ctx,ftype))));
			}
		}
		CodeBlock body=fd!=null?fd.code:dd!=null?dd.code:cd.code;
		if(body!=null){
			NiuUuIRARC.arcPushScope(ctx);
			for(ASTNode nd: body.nodes){
				NiuUuIREmit.emitToCodeBlock(ctx,nd,codeBlock);
			}
			NiuUuIRARC.arcPopScope(ctx,codeBlock);   // 实例函数退出：release 局部引用
		}
		// ★ 2026-11-04：函数体所有路径已以 return 结束时不再追加默认 return null，
		// 避免 return 后的不可达死代码（fib 递归每层省 2 条 leave/return）。
		boolean lastIsReturn=!codeBlock.irInstructions.isEmpty()&&codeBlock.irInstructions.get(codeBlock.irInstructions.size()-1) instanceof IRReturn;
		if(!lastIsReturn){
			codeBlock.emit(new IRReturn(null));
		}
		ctx.irObject.codes.put(inst.name,codeBlock);
		ctx.currentOwnerType=savedOwner;
		ctx.paramMap.clear();
		ctx.paramMap.putAll(savedParams);
		ctx.paramTypes.clear();
		ctx.paramTypes.putAll(savedParamTypes);
		ctx.scopes=savedScopes;   // ★ 恢复外层 ARC 作用域栈（原引用原样返回，外层迭代器不受影响）
		ctx.tryContext=savedTryContext;   // ★ 恢复外层 try 上下文栈
		ctx.currentReturnTypeName=savedReturnTypeName;          // ★ 恢复外层返回类型上下文
		ctx.currentReturnStructType=savedReturnStructType;
		ctx.currentImplicitThis=savedImplicitThis;
	}

	public static boolean implementedByAnyType(NiuUuIRContext ctx,String ifaceName){
		if(ifaceName==null||ifaceName.isEmpty()) return false;
		for(TypeSymbol t: ctx.symbolTable.getAllTypes()){
			if(t.isInterface||t.isStruct||t.isEnum) continue;
			if(interfaceSlots(ctx).implementedInterfaces(t).contains(ifaceName)) return true;
		}
		return false;
	}

	public static boolean implementedByLocalType(NiuUuIRContext ctx,String ifaceName){
		if(ifaceName==null||ifaceName.isEmpty()) return false;
		String mod=ctx.symbolTable.getModuleName();
		for(TypeSymbol t: ctx.symbolTable.getAllTypes()){
			if(t.isInterface||t.isStruct||t.isEnum) continue;
			// 外部类型的**模板实例**（Box<int32> / ArrayList<IView>）由本模块物化并生成
			// ClassMeta / 代码，等价于本地类型：它们的 Object 默认实现也要在本模块生成，
			// 否则 VTable 的 equals/hashCode/toString/getClass 槽是 0。
			boolean localInstance=t.name!=null&&t.name.contains("<");
			if(!localInstance&&t.fromModule!=null&&!t.fromModule.equals(mod)) continue;
			if(interfaceSlots(ctx).implementedInterfaces(t).contains(ifaceName)) return true;
		}
		return false;
	}

	public static boolean hasConcreteInstanceOf(NiuUuIRContext ctx,String templateName){
		if(templateName==null||templateName.isEmpty()) return false;
		String prefix=templateName+"<";
		for(TypeSymbol t: ctx.symbolTable.getAllTypes()){
			if(t.name!=null&&t.name.startsWith(prefix)) return true;
		}
		return false;
	}

	public static Long constByteCount(NiuUuIRContext ctx,ASTNode a){
		if(a==null) return null;
		if(a.getType()==ASTType.LITERAL_NUMBER){
			try{
				return Long.parseLong(((NumberLiteral)a).value.replaceAll("[lL]$",""));
			}catch(NumberFormatException e){
				return null;
			}
		}
		if(a.getType()==ASTType.FUNC_CALL){
			FunctionCall c=(FunctionCall)a;
			if(c.callee!=null&&c.callee.getType()==ASTType.IDENTIFIER&&"__niuuu_sizeof".equals(((Identifier)c.callee).value)){
				String t=templateArgTypeName(ctx,c);
				if(t==null) return null;
				return (long)sizeOfTypeForWidth(ctx,t);
			}
			return null;
		}
		if(a.getType()==ASTType.EXPR_BINARY){
			BinaryExpr be=(BinaryExpr)a;
			Long l=constByteCount(ctx,be.left);
			Long r=constByteCount(ctx,be.right);
			if(l==null||r==null) return null;
			return switch(be.op){
				case "*" -> l*r;
				case "+" -> l+r;
				default -> null;
			};
		}
		return null;
	}

	public static String templateArgTypeName(NiuUuIRContext ctx,FunctionCall fc){
		if(fc.args==null||fc.args.args.isEmpty()) return null;
		ASTNode a=fc.args.args.get(0);
		if(a.getType()==ASTType.TYPE_INFO) return typeNameOf(ctx.dict,(TypeInfo)a);
		if(a.getType()==ASTType.IDENTIFIER){
			String n=((Identifier)a).value;
			return (normalizeTypeName(n));
		}
		return null;
	}

	public static String describeSymType(NiuUuIRContext ctx,Symbol s){
		if(s instanceof VariableSymbol) return ((VariableSymbol)s).typeName;
		if(s instanceof FieldSymbol) return ((FieldSymbol)s).typeName;
		if(s instanceof FunctionSymbol) return ((FunctionSymbol)s).returnType;
		return String.valueOf(s);
	}

	public static String describeArgShapes(NiuUuIRContext ctx,FunctionCall fc){
		StringBuilder sb=new StringBuilder("[");
		for(int i=0;i<fc.args.args.size();i++){
			ASTNode a=fc.args.args.get(i);
			if(i>0) sb.append(", ");
			sb.append(a.getType());
			if(a instanceof Identifier){
				Identifier id=(Identifier)a;
				sb.append(":").append(id.value).append(id.resolvedSymbol!=null?"(绑:"+describeSymType(ctx,id.resolvedSymbol)+")":"(未绑)");
			}
			if(a.getType()==ASTType.FUNC_CALL){
				assert a instanceof FunctionCall;
				FunctionCall sub=(FunctionCall)a;
				sb.append("{calleeType=").append(sub.callee!=null?sub.callee.getType():null);
				if(sub.callee instanceof Identifier){
					Identifier cd=(Identifier)sub.callee;
					sb.append(" callee=").append(cd.value).append(cd.resolvedSymbol!=null?"(绑:"+describeSymType(ctx,cd.resolvedSymbol)+")":"(未绑)");
				}
				else{
					sb.append(" calleeSrc=").append(sub.callee!=null?sub.callee.toString().replaceAll("\\s+"," "):"null");
					if(sub.callee instanceof yzrilyzr.niuuu.parser.nodes.MemberAccessExpr){
						yzrilyzr.niuuu.parser.nodes.MemberAccessExpr ma=(yzrilyzr.niuuu.parser.nodes.MemberAccessExpr)sub.callee;
						sb.append(" objType=").append(inferArgType(ctx,ma.object)).append(".mem=").append(ma.member!=null?ma.member.value:"?");
					}
				}
				sb.append(",inferArgType(callee)=").append(inferArgType(ctx,sub.callee)).append("}");
			}
		}
		return sb.append("]").toString();
	}

	public static List<FunctionSymbol> localFirstOverloads(NiuUuIRContext ctx,String originalName){
		List<FunctionSymbol> all=ctx.symbolTable.findFunctionsByOriginalName(originalName);
		if(all.size()<=1) return all;
		List<FunctionSymbol> local=new ArrayList<>();
		List<FunctionSymbol> global=new ArrayList<>();
		List<FunctionSymbol> external=new ArrayList<>();   // 跨模块符号（依赖模块注册，排最后）
		// "当前源文件"以 symbolTable.currentSource 为准（顶层语句收进同一个函数后，
		// 块上会切源文件名；root 只是宿主文件 —— 用 root 会把别的文件的私有函数当不可见）
		String cur=ctx.symbolTable.currentSource!=null?ctx.symbolTable.currentSource:(ctx.root!=null?ctx.root.sourceName:null);
		for(FunctionSymbol f: all){
			if(f.ownerModule!=null&&!f.ownerModule.equals(ctx.symbolTable.getModuleName())){
				external.add(f);
				continue;
			}
			if(f.sourceName!=null){
				if(f.sourceName.equals(cur)) local.add(f);
				// 其他文件的非 public 同名函数：本文件不可见，跳过
			}
			else{
				global.add(f);
			}
		}
		local.addAll(global);
		local.addAll(external);
		return local;
	}

	public static List<FunctionSymbol> matchingCandidates(NiuUuIRContext ctx,List<FunctionSymbol> overloads,List<String> argTypes,boolean nativeOnly){
		List<FunctionSymbol> out=new ArrayList<>();
		for(FunctionSymbol f: overloads){
			if(f.isNative!=nativeOnly) continue;
			if(f.matches(argTypes,ctx.symbolTable)) out.add(f);
		}
		return out;
	}

	public static List<FunctionSymbol> scoredCandidates(NiuUuIRContext ctx,List<FunctionSymbol> matched,List<String> argTypes){
		List<FunctionSymbol> top=new ArrayList<>();
		int bestScore=Integer.MIN_VALUE;
		for(FunctionSymbol f: matched){
			int s=f.matchScore(argTypes,ctx.symbolTable);
			if(s>bestScore){
				bestScore=s;
				top.clear();
				top.add(f);
			}
			else if(s==bestScore){
				top.add(f);
			}
		}
		return top;
	}

	public static void checkNullLiteralAmbiguity(NiuUuIRContext ctx,List<FunctionSymbol> matched,List<String> argTypes){
		checkNullLiteralAmbiguity(ctx,matched,argTypes,null);
	}

	public static void checkNullLiteralAmbiguity(NiuUuIRContext ctx,List<FunctionSymbol> matched,List<String> argTypes,String displayName){
		if(matched==null||matched.size()<2||argTypes==null) return;
		int idx=-1;
		for(int i=0;i<argTypes.size();i++){
			if("null".equals(argTypes.get(i))){
				idx=i;
				break;
			}
		}
		if(idx<0) return;
		List<FunctionSymbol> distinct=new ArrayList<>();
		for(FunctionSymbol f: matched){
			if(idx>=f.params.size()) continue;
			// null 专属形参（第一级精确锚点）在场 → 由锚点独占，不算歧义
			if("null".equals(f.params.get(idx).typeName)) return;
			boolean dup=false;
			for(FunctionSymbol d: distinct){
				if(d.sameSignatureAs(f)){
					dup=true;
					break;
				}
			}
			if(!dup) distinct.add(f);
		}
		if(distinct.size()>1){
			throw new RuntimeException("重载歧义：null 字面量与 "+distinct.size()+" 个引用类型形参都兼容，无法判断该选哪个 —— "+describeCandidates(ctx,distinct,
																													   displayName)+"；请显式 cast（如 cast<Object>(null)），"+"或声明专门的 null 重载 `fn f(null)`");
		}
	}

	public static FunctionSymbol pickBestScored(NiuUuIRContext ctx,List<FunctionSymbol> cands,List<String> argTypes){
		return pickBestScored(ctx,cands,argTypes,null);
	}

	public static FunctionSymbol pickBestScored(NiuUuIRContext ctx,List<FunctionSymbol> cands,List<String> argTypes,String displayName){
		if(cands==null||cands.isEmpty()) return null;
		FunctionSymbol best=cands.get(0);
		for(int i=1;i<cands.size();i++){
			FunctionSymbol c=cands.get(i);
			if(c.sameSignatureAs(best)) continue;
			if(c.isMoreSpecificThan(best,ctx.symbolTable)){
				best=c;
				continue;
			}
			if(best.isMoreSpecificThan(c,ctx.symbolTable)) continue;
			throw new RuntimeException(
					"重载歧义：候选处于同一优先级且无法判定更具体者 —— "+describeCandidates(ctx,cands,displayName)+"，实参类型 "+argTypes+"；请显式 cast 实参，或去掉其中一个重载");
		}
		return best;
	}

	public static String ctorName(NiuUuIRContext ctx,TypeSymbol ts){
		if(ts==null) return null;
		if(ts.simpleName!=null&&!ts.simpleName.isEmpty()) return ts.simpleName;
		return ts.name;
	}

	public static String describeCandidates(NiuUuIRContext ctx,List<FunctionSymbol> cands,String displayName){
		StringBuilder sb=new StringBuilder("[");
		for(int i=0;i<cands.size();i++){
			FunctionSymbol f=cands.get(i);
			if(i>0) sb.append(", ");
			String nm=displayName!=null?displayName:(f.originalName!=null?f.originalName:f.name);
			sb.append(nm).append("(");
			for(int k=0;k<f.params.size();k++){
				if(k>0) sb.append(",");
				sb.append(f.params.get(k).typeName);
			}
			sb.append(")");
			// 构造函数已经用类型名做展示名，再挂 ownerType 是重复信息
			if(f.ownerType!=null&&displayName==null) sb.append("@").append(f.ownerType);
		}
		return sb.append("]").toString();
	}

	public static FunctionSymbol findMethodByName(NiuUuIRContext ctx,TypeSymbol ts,String name){
		if(ts==null||name==null) return null;
		for(FunctionSymbol f: ts.methods.values()){
			String n=f.originalName!=null?f.originalName:f.name;
			if(name.equals(n)) return f;
		}
		for(FunctionSymbol f: ts.staticMethods.values()){
			String n=f.originalName!=null?f.originalName:f.name;
			if(name.equals(n)) return f;
		}
		return null;
	}

	public static FunctionSymbol realFunctionSymbol(NiuUuIRContext ctx,FunctionSymbol fs){
		if(fs==null||fs.name==null) return null;
		// ScopeBuilder 建的符号：名字即原始名、originalName 为空，且不在符号表里
		if(fs.originalName==null||fs.name.equals(fs.originalName)) return null;
		if(ctx.symbolTable.getFunction(fs.name)==null) return null;
		return fs;
	}

	public static String enumConstType(NiuUuIRContext ctx,MemberAccessExpr ma){
		if(ma==null||ma.member==null||ma.member.value==null) return null;
		String owner=null;
		if(ma.object instanceof Identifier){
			String id=((Identifier)ma.object).value;
			if(id!=null&&ctx.symbolTable.getType(id)!=null) owner=normalizeTypeName(id);
		}
		if(owner==null) owner=inferOwnerType(ctx,ma.object);
		if(owner==null) return null;
		TypeSymbol ts=ctx.symbolTable.getType(owner);
		if(ts==null||!ts.isEnum) return null;
		// 只认常量名（枚举常量在 staticFields 里）
		if(ts.staticFields.containsKey(ma.member.value)||ts.fields.containsKey(ma.member.value)||ts.staticConsts.containsKey(ma.member.value)){
			return owner;
		}
		return null;
	}

	public static boolean isEnumTypeName(NiuUuIRContext ctx,String t){
		if(t==null) return false;
		TypeSymbol ts=ctx.symbolTable.getType(yzrilyzr.mala.CodeUtil.stripGenerics(t));
		return ts!=null&&ts.isEnum;
	}

	public static void materializeStringLiteralArgs(NiuUuIRContext ctx,ArgumentList al,FunctionSymbol fn,List<String> args,int base,NiuUuIRCodeBlock block){
		if(al==null||fn==null||fn.isNative) return;
		int i=0;
		for(ASTNode a: al.args){
			int ai=base+i;
			int pi=i;
			i++;
			if(a.getType()!=ASTType.LITERAL_STRING) continue;
			if(pi>=fn.params.size()||ai>=args.size()) continue;
			String pt=normalizeTypeName(fn.params.get(pi).typeName);
			// byte*（stringTypePtr）形参：字符串字面量 → rodata 文本指针（长度前缀+utf8），
			// 不能物化成 String 对象（String 构造期望 rodata 指针，读 [ptr+0..1] 长度前缀）。
			// 否则 `new String("b", UTF8)` 把 String 对象指针传进来 → 读对象头 → length=0。
			if("int8*".equals(pt)||"byte*".equals(pt)){
				String ptr=newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.ADDR,"\""+((StringLiteral)a).value+"\"",ptr,IRType.PTR));
				args.set(ai,ptr);
				continue;
			}
			// 字符串字面量 → String 对象的展开属于 AST Lowering（lowerStringLiteral）；
			// IR 不再兜底物化（否则等于在 IR 里写 String 特判）。
			throw new RuntimeException(
					"[IR] String 形参收到未降级的字符串字面量（应在 AST Lowering 展开为 "+"new String(rodata, StringEncoding.UTF8)）："+((StringLiteral)a).value);
		}
	}

	public static String fnPtrTypeOfIdentifier(NiuUuIRContext ctx,Identifier id){
		if(id==null||id.value==null) return null;
		if(id.resolvedSymbol instanceof FunctionSymbol raw){
			// 函数模板本体不是函数指针值：它的形参/返回类型还是占位符 `T`，当成
			// `(T,T)->T` 会把 `tmax<int>(3,5)` 这类**直接调用**推成返回 `T`，
			// 外层重载解析（assertEqual(tmax<int>(3,5),5)）随即失败。
			if(!raw.templateParams.isEmpty()) return null;
			FunctionSymbol real=realFunctionSymbol(ctx,raw);
			// realFunctionSymbol 对作用域占位符号返回 null；占位符号带着声明，
			// fnPtrTypeOf 能从声明读形参/返回类型，所以直接用原符号
			return fnPtrTypeOf(ctx,real!=null?real:raw);
		}
		// 不按名兜底：`vm_set_timer()` 这类**直接调用**的 callee 若被推成函数指针类型，
		// 调用点会误判成"函数指针间接调用"，生成对 native 代码地址的解引用（链接期报
		// 「未解析的同模块函数引用」）。函数指针实参的标识符一定已被 S2 回填符号。
		return null;
	}

	public static String fnPtrTypeOf(NiuUuIRContext ctx,FunctionSymbol fs){
		if(fs==null) return null;
		StringBuilder sb=new StringBuilder("(");
		boolean fromDecl=false;
		// 作用域占位符号（ScopeBuilder 建的、不在符号表里）：params/returnType 是空的
		// 占位值，必须回退到声明的形参/返回类型，否则函数指针类型退化成 `()->void`
		if(fs.params.isEmpty()&&fs.declaration instanceof FunctionDecl fd&&fd.arguments!=null){
			fromDecl=true;
			List<Parameter> ps=fd.arguments.params;
			for(int i=0;i<ps.size();i++){
				if(i>0) sb.append(',');
				Parameter p=ps.get(i);
				String pt=p!=null&&p.type!=null?(normalizeTypeName(typeNameOf(ctx.dict,p.type))):"auto";
				sb.append(pt!=null?pt:"auto");
			}
		}
		if(!fromDecl){
			for(int i=0;i<fs.params.size();i++){
				if(i>0) sb.append(',');
				ParamSymbol pp=fs.params.get(i);
				String pt=pp!=null&&pp.typeName!=null?(normalizeTypeName(pp.typeName)):"auto";
				sb.append(pt!=null?pt:"auto");
			}
		}
		sb.append(")->");
		String rt=null;
		if(fromDecl){
			FunctionDecl fd=(FunctionDecl)fs.declaration;
			rt=fd.returnType!=null?(normalizeTypeName(typeNameOf(ctx.dict,fd.returnType))):null;
		}
		if(rt==null||rt.isEmpty()){
			rt=fs.returnType!=null&&!fs.returnType.isEmpty()?(normalizeTypeName(fs.returnType)):"void";
		}
		sb.append(rt);
		return sb.toString();
	}

	public static String expandCalleeAlias(NiuUuIRContext ctx,String name){
		String expanded=expandAliasKeepSuffix(ctx,name);
		if(expanded==null||expanded.indexOf('<')<0||!expanded.endsWith(">")) return expanded;
		int lt=expanded.indexOf('<');
		StringBuilder sb=new StringBuilder(expanded.substring(0,lt+1));
		String inner=expanded.substring(lt+1,expanded.length()-1);
		int depth=0, start=0;
		for(int i=0;i<=inner.length();i++){
			char c=i<inner.length()?inner.charAt(i):',';
			if(c=='<') depth++;
			else if(c=='>') depth--;
			if(c==','&&depth==0){
				String part=inner.substring(start,i).trim();
				sb.append(normalizeTypeName(part));
				if(i<inner.length()) sb.append(',');
				start=i+1;
			}
		}
		return sb.append('>').toString();
	}

	public static String expandAliasKeepSuffix(NiuUuIRContext ctx,String t){
		if(t==null||t.isEmpty()) return t;
		StringBuilder suffix=new StringBuilder();
		String base=t;
		while(base.endsWith("&")||base.endsWith("*")||base.endsWith("[]")){
			if(base.endsWith("[]")){
				suffix.insert(0,"[]");
				base=base.substring(0,base.length()-2);
			}
			else{
				suffix.insert(0,base.charAt(base.length()-1));
				base=base.substring(0,base.length()-1);
			}
		}
		return expandAliasType(ctx,base)+suffix;
	}

	public static String inferArgType(NiuUuIRContext ctx,ASTNode a){
		return expandAliasType(ctx,inferArgTypeRaw(ctx,a));
	}

	public static String expandAliasType(NiuUuIRContext ctx,String t){
		if(t==null||t.isEmpty()) return t;
		String cur=t;
		for(int i=0;i<8;i++){
			if(cur.indexOf('<')>=0||cur.endsWith("*")||cur.endsWith("&")||cur.endsWith("[]")) break;
			TypeSymbol raw=ctx.symbolTable.getTypeRaw(cur);
			if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
			String next=raw.aliasTarget.trim();
			if(next.equals(cur)) break;
			cur=next;
		}
		return cur;
	}

	public static String inferArgTypeRaw(NiuUuIRContext ctx,ASTNode a){
		if(a==null) return null;
		switch(a.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)a;
				if(id.resolvedType!=null&&id.resolvedType.name!=null&&!"auto".equals(id.resolvedType.name.value)){
					// 必须保留模板实参（Array<byte> → Array<int8>），
					// 否则会退化成模板名 Array，析构/方法解析落到未生成代码上
					return (typeNameOf(ctx.dict,id.resolvedType));
				}
				// 当前函数的形参（参数一般没有 resolvedSymbol，必须先查）
				String pt=ctx.paramTypes.get(id.value);
				if(pt!=null&&!"auto".equals(pt)) return (normalizeTypeName(pt));
				if(id.resolvedSymbol instanceof VariableSymbol){
					String t=((VariableSymbol)id.resolvedSymbol).typeName;
					return "auto".equals(t)?null:(normalizeTypeName(t));
				}
				if(id.resolvedSymbol instanceof FieldSymbol){
					return (normalizeTypeName(((FieldSymbol)id.resolvedSymbol).typeName));
				}
				// 函数名直接作函数指针实参（`fold(arr,0,addi)`）：静态类型是函数指针类型
				// `(p1,p2)->ret`。没有这一支会被当成"类型未知"，重载匹配把 addi 推成
				// int32/null → 报「无参数类型兼容的重载」
				String fpt=fnPtrTypeOfIdentifier(ctx,id);
				if(fpt!=null) return fpt;
				// 方法体内的裸字段（如 return codePoints;）：按当前类字段解析
				if(ctx.currentOwnerType!=null){
					TypeSymbol ots=ctx.symbolTable.getType(ctx.currentOwnerType);
					if(ots!=null){
						FieldSymbol bf=ots.fields.get(id.value);
						if(bf!=null) return (normalizeTypeName(bf.typeName));
						FieldSymbol sf2=ots.staticFields.get(id.value);
						if(sf2!=null) return (normalizeTypeName(sf2.typeName));
					}
				}
				return null;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)a;
				if(ma.member!=null&&ma.member.resolvedType!=null&&ma.member.resolvedType.name!=null&&!"auto".equals(
						ma.member.resolvedType.name.value)){
					// 模板实例方法的声明类型可能还是形式参数（Array<int8>.data(): T*）：
					// 必须按接收者的模板实参替换后再交给重载解析，否则实参类型停在 T*
					// 匹配不到 int8*（std Thread.setName 全线编译失败）。
					String mt=normalizeTypeName(typeNameOf(ctx.dict,ma.member.resolvedType));
					return substReturnByReceiver(ctx,mt,inferOwnerType(ctx,ma.object));
				}
				if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol){
					return (normalizeTypeName(((FieldSymbol)ma.member.resolvedSymbol).typeName));
				}
				// 兜底：按对象类型查字段（auto 推断后的变量?
				if(ma.member!=null){
					String owner=inferOwnerType(ctx,ma.object);
					if(owner!=null){
						TypeSymbol ts=ctx.symbolTable.getType(owner);
						if(ts!=null){
							FieldSymbol f=ts.fields.get(ma.member.value);
							if(f!=null) return (normalizeTypeName(f.typeName));
						}
					}
				}
				return null;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)a;
				// 类型名构造调用 `T(args)` / 去糖后的 new：静态类型就是 T。
				// callee 经 S1 后通常是标识符，必须在这里统一识别，否则构造实参
				// 嵌套 String(...) 会被推成 null → 外层构造器重载解析失败。
				String ct=constructTypeNameOf(ctx,fc);
				if(ct!=null) return ct;
				// 经运算符 AST Lowering 的函数指针元素调用 `(*(arr.operator[](i)))(...)`：
				// 返回类型 = 元素函数指针类型的返回部分
				if(fc.callee!=null&&fc.callee.getType()==ASTType.EXPR_UNARY){
					String t=derefOperandType(ctx,((UnaryExpr)fc.callee).operand,null);
					if(t!=null&&t.endsWith("&")) t=t.substring(0,t.length()-1);
					String fr=t==null?null:funcPtrReturnType(ctx,t);
					if(fr!=null) return fr;
				}
				// 显式模板函数调用 `tmax<int>(a,b)`：callee 是 TYPE_INFO 节点（不是标识符）。
				// 只做类型推导：返回类型取模板符号的 returnType 按实参替换，
				// 不在这里 materialize 实例（推断阶段可能有副作用，实例化交给调用点）。
				if(fc.callee instanceof TypeInfo){
					TypeInfo ti=(TypeInfo)fc.callee;
					if(ti.name!=null){
						FunctionSymbol tpl=findTemplateFunction(ctx,ti.name.value);
						if(tpl!=null){
							List<String> targs=templateArgsOf(ctx,fc);
							if(targs==null){
								List<String> ats=new ArrayList<>();
								if(fc.args!=null){
									for(ASTNode arg: fc.args.args) ats.add(inferArgType(ctx,arg));
								}
								targs=deduceTemplateArgs(ctx,tpl,ats);
							}
							String rt=tpl.returnType;
							List<String> tps=new ArrayList<>(tpl.templateParams);
							if(targs!=null&&targs.size()==tps.size()){
								Map<String,String> subst=new HashMap<>();
								for(int k=0;k<targs.size();k++){
									subst.put(tps.get(k),targs.get(k));
								}
								rt=SemanticUtil.substituteType(rt,subst);
							}
							return (derefType(ctx,normalizeTypeName(rt)));
						}
					}
				}
				if(fc.callee instanceof Identifier){
					// 编译器内建：__niuuu_current_source_name() 返回 String（编译期常量）——
					// 不补上类型，print(...) 会按参数数量回退到 print_int，把字符串指针当整数打印
					String cname=((Identifier)fc.callee).value;
					// cast<T>(e) 的静态类型 = 第一个实参 TYPE_INFO 给出的目标类型
					// （含 ptrDepth：cast<int64*>(p) 必须推成 int64*，否则参与 +1 会走
					//  数值拓宽 → 生成 TRUNC null 破坏指针，见 C-153）。
					if(yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.CAST_FUNC.equals(cname)){
						TypeInfo cti=castTargetInfoOf(ctx,fc);
						if(cti==null||cti.name==null) return null;
						return normalizeTypeName(cti.name.value)+"*".repeat(Math.max(0,cti.ptrDepth));
					}
					// 编译期常量内建：不补类型的话 `assertEqual(__niuuu_sizeof(int),4)`
					// 实参类型是 null → 重载解析失败
					if("__niuuu_sizeof".equals(cname)) return "int";
					if("__niuuu_is_trivially_copyable".equals(cname)||"__niuuu_has_native".equals(cname)) return "bool";
					if("__niuuu_sqrt".equals(cname)||"__niuuu_fma".equals(cname)) return "float64";
					if("__niuuu_import_file_bytes".equals(cname)) return "byte*";
					// 裸方法调用（hashCode() 等）按当前类的方法解析返回类型
					if(ctx.currentOwnerType!=null){
						TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
						FunctionSymbol f=ts!=null?findMethodByName(ctx,ts,cname):null;
						if(f!=null) return (derefType(ctx,normalizeTypeName(f.returnType)));
					}
				}
				// item 20：`obj.fpField(args)` 的返回类型
				String fpFieldRet=fpFieldCallReturnType(ctx,fc);
				if(fpFieldRet!=null) return fpFieldRet;
				// A1.8/B.19：通过函数指针调用 → 返回类型取指针类型的返回部分
				// （否则 print(p(41)) 会按"同名函数"解析，选错重载：print(String) 拿 int 当指针）
				if(fc.callee instanceof Identifier){
					Symbol cs=((Identifier)fc.callee).resolvedSymbol;
					if(cs instanceof VariableSymbol){
						String fpRet=funcPtrReturnType(ctx,((VariableSymbol)cs).typeName);
						if(fpRet!=null) return fpRet;
					}
				}
				if(fc.callee instanceof Identifier){
					Symbol sym=((Identifier)fc.callee).resolvedSymbol;
					if(sym instanceof FunctionSymbol){
						FunctionSymbol real=realFunctionSymbol(ctx,(FunctionSymbol)sym);
						if(real!=null) return substitutedReturnOf(ctx,real,fc);
					}
					// 兜底：S2 未回?/ 只回填了作用域占位符时，按名?实参类型重载解析
					List<String> ats=new ArrayList<>();
					if(fc.args!=null){
						for(ASTNode arg: fc.args.args) ats.add(inferArgType(ctx,arg));
					}
					FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,((Identifier)fc.callee).value,ats.size(),ats);
					if(fs!=null) return substitutedReturnOf(ctx,fs,fc);
				}
				if(fc.callee instanceof MemberAccessExpr){
					MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
					if(ma.member!=null){
						String owner=inferOwnerType(ctx,ma.object);
						Symbol ms=ma.member.resolvedSymbol;
						if(ms instanceof FunctionSymbol){
							// item 29：泛型方法的返回类型必须按**接收者**替换（`Array<int32>.at` 声明返回
							// `T`，若拿未具体化的声明看，替换不到 → 返回类型还是 `T` →
							// 重载解析选错重载：`print(arr.at(1))` 选到 print(String) → 把 int 当指针 → 崩溃）
							// C-144 后实例的声明 AST 本身已具体化，这里拿到的是 `int32`。
							FunctionSymbol fms=(FunctionSymbol)ms;
							// ★ S2 对重载集只回填第一个同名符号（CustomMath.clamp(int/float/double/long)
							//   实测拿到 clamp(int)）。genFunctionCall 会按实参重解析目标，但类型推断
							//   仍读旧符号 → cast<long>(clamp(50f,...)) 以为源是 int32，只做位重解释。
							//   非模板重载在这里同样按实参解析；模板实例已由单态化回填具体符号。
							if(!fms.isTemplateInstance&&owner!=null&&owner.indexOf('<')<0){
								List<String> ats=new ArrayList<>();
								if(fc.args!=null){
									for(ASTNode arg: fc.args.args) ats.add(inferArgType(ctx,arg));
								}
								TypeSymbol ts=ctx.symbolTable.getType(owner);
								if(ts!=null){
									FunctionSymbol probe=NiuUuIRResolve.resolveTypeMethod(
										ctx,ts,ma.member.value,ats,fms.isStatic?Boolean.TRUE:Boolean.FALSE);
									if(probe!=null) fms=probe;
								}
							}
							String rt=derefType(ctx,normalizeTypeName(fms.returnType));
							// ★ 成员模板方法（`print(bx.twice&lt;int&gt;(7))`）：返回类型里是方法自己的
							//   模板参数（U），必须先用显式 &lt;T&gt;/推导出的实参替换，否则仍是 U →
							//   print 匹不到重载 → 整条打印语句静默丢掉（实测什么都不输出）
							if(!fms.templateParams.isEmpty()){
								List<String> mtargs=templateArgsOf(ctx,fc);
								if(mtargs==null){
									List<String> ats=new ArrayList<>();
									if(fc.args!=null){
										for(ASTNode arg: fc.args.args) ats.add(inferArgType(ctx,arg));
									}
									mtargs=deduceTemplateArgs(ctx,fms,ats);
								}
								if(mtargs!=null&&mtargs.size()==fms.templateParams.size()){
									Map<String,String> sub=new HashMap<>();
									if(fms.templateSubst!=null) sub.putAll(fms.templateSubst);
									List<String> mtps=new ArrayList<>(fms.templateParams);
									for(int k=0;k<mtargs.size();k++){
										sub.put(mtps.get(k),mtargs.get(k));
									}
									rt=derefType(ctx,normalizeTypeName(SemanticUtil.substituteType(fms.returnType,sub)));
								}
							}
							// 上面的 return 注释同义，这里统一走接收者替换
							return substReturnByReceiver(ctx,rt,owner);
						}
						// 兜底：按对象类型查方法（模板实例里 member 可能未回填）
						if(owner!=null){
							TypeSymbol ts=ctx.symbolTable.getType(owner);
							FunctionSymbol f=ts!=null?findMethodByName(ctx,ts,ma.member.value):null;
							if(f!=null){
								return substReturnByReceiver(ctx,derefType(ctx,normalizeTypeName(f.returnType)),owner);
							}
						}
					}
				}
				return null;
			}
			case LITERAL_FILE_BLOB:
				return "byte*";
			case LITERAL_STRING:
				return "string_t";
			case LITERAL_NUMBER:
				// A1.5/B.13：按后缀定类型（123→int32、123L→int64、1.5→float64、1.5f→float32）
				return yzrilyzr.mala.CodeUtil.literalTypeOf(((NumberLiteral)a).value);
			case LITERAL_BOOL:
				return "bool";
			case LITERAL_CHAR:
				// char 字面量：类型名用 `char`（CodeUtil 归一化到 int32）。
				// 不能写 int8 —— 会把 '中'(20013) 之类的码点在 8 位比较/适配里截断；
				// 没有这一支时模板实参推导拿到 null → String.valueOf('"') 报"无法推导模板实参"。
				return "char";
			case LITERAL_JSON:
				// JSON 字面量已由 AST Lowering 展开成普通调用，IR 不需要也不允许知道
				// 它的运行期类型（曾经在这里写死 JSONObject，属于标准库耦合）。
				return null;
			case VALUE_NULL:
				// B.4/B.7：null 字面量是独立签名类型，只匹配 f(null)；
				// 显式标注类型（var a:Object=null）走变量类型，匹配 f(Object)
				return "null";
			case VALUE_THIS:
				return ctx.currentOwnerType;
			case EXPR_NEW:{
				NewExpr ne=(NewExpr)a;
				return NiuUuIRResolve.resolveInstanceTypeName(ctx,ne.type);
			}
			case LITERAL_ARRAY:{
				return inferArrayLiteralType(ctx);
			}
			case STATIC_CAST:{
				StaticCast sc=(StaticCast)a;
				// 模板体内 `cast<U>(a)`：U 先按实例替换表还原，否则 `cast<U>(a)*b`
				// 会被当成整型乘法（U 不是浮点 → 数值拓宽推成 int）→ 结果整错。
				// C-153：ptrDepth 必须补回，否则 cast<int64*>(p) 被推成 int64，
				// 参与 +1 时走数值拓宽 → 生成 TRUNC null 破坏指针。
				if(sc.type==null||sc.type.name==null) return null;
				return normalizeTypeName(sc.type.name.value)+"*".repeat(Math.max(0,sc.type.ptrDepth));
			}
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)a;
				// instanceof：右侧是类型名（不推断为值表达式），结果恒为 bool（与 S2 inferExprType 一致）
				if("instanceof".equals(be.op)) return "bool";
				// 比较/逻辑运算的结果是 bool，不参与数值拓宽
				if(isCompareOp(ctx,be.op)||"&&".equals(be.op)||"||".equals(be.op)) return "bool";
				// 运算符重载（String 的 +/* 等）已由 AST Lowering 改成函数调用，
				// IR 的 BinaryExpr 只剩数值运算。
				// String 连接（与 inferTypeInBlock 一致）：任一操作数是 String → String
				if("+".equals(be.op)){
					normalizeTypeName(inferArgType(ctx,be.left));
					normalizeTypeName(inferArgType(ctx,be.right));
				}
				String l=unboxedNumeric(ctx,inferArgType(ctx,be.left));
				String r=unboxedNumeric(ctx,inferArgType(ctx,be.right));
				if(l==null) return r;
				if(r==null) return l;
				String w=yzrilyzr.mala.CodeUtil.numericWider(l,r);
				return w!=null?w:(l.equals(r)?l:null);
			}
			case EXPR_UNARY:{
				// A1.5：一元运算保持操作数类型（`!x` 结果为 bool，`-x`/`~x` 保持数值类型）
				UnaryExpr ue=(UnaryExpr)a;
				// 一元运算符重载已由 AST Lowering 改成函数调用，这里只剩内建一元运算。
				if("!".equals(ue.op)) return "bool";
				// 取地址 `&f`（f 是顶层函数）：函数指针类型（与裸函数名同一套表示）
				if("&".equals(ue.op)&&ue.operand instanceof FunctionCall tfc&&tfc.templateRef){
					FunctionSymbol inst=explicitTemplateRef(ctx,tfc);
					if(inst!=null) return fnPtrTypeOf(ctx,inst);
				}
				if("&".equals(ue.op)&&ue.operand instanceof Identifier){
					String fpt=fnPtrTypeOfIdentifier(ctx,(Identifier)ue.operand);
					if(fpt!=null) return fpt;
				}
				// 取地址 `&var` / `&obj.field`：类型 = 操作数类型 + *（T → T*）。
				// 缺失时 native 出参（`attr: FileAttributes*` ← `&a`）被推成 T，
				// 重载匹配报「无参数类型兼容的重载」
				if("&".equals(ue.op)){
					String ot=inferArgType(ctx,ue.operand);
					if(ot!=null){
						String base=ot.endsWith("&")?ot.substring(0,ot.length()-1):ot;
						return (base+"*");
					}
				}
				// 一元解引用：结果类型 = 操作数类型剥掉 &/*
				if("*".equals(ue.op)){
					String ot=unboxedNumeric(ctx,inferArgType(ctx,ue.operand));
					if(ot!=null&&ot.endsWith("&")) return derefType(ctx,ot);
					if(ot!=null&&ot.endsWith("*")) return ot.substring(0,ot.length()-1);
					return ot;
				}
				return unboxedNumeric(ctx,inferArgType(ctx,ue.operand));
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)a;
				String t=unboxedNumeric(ctx,inferArgType(ctx,te.trueExpr));
				String f=unboxedNumeric(ctx,inferArgType(ctx,te.falseExpr));
				// 同上：null 分支不参与定型（安全访问链的缺失值）
				if(t==null||"null".equals(t)) return f;
				if(f==null||"null".equals(f)) return t;
				String w=yzrilyzr.mala.CodeUtil.numericWider(t,f);
				return w!=null?w:t;
			}
			case SUBSCRIPT_EXPR:{
				// 数组元素类型 = 数组类型去掉 Array<> / [] / T*
				SubscriptExpr se=(SubscriptExpr)a;
				String at=inferOwnerType(ctx,se.array);
				if(at==null) return null;
				if(at.endsWith("*")) return at.substring(0,at.length()-1);
				if(at.endsWith("[]")) return at.substring(0,at.length()-2);
				// 类 / Array<T> 的下标是成员 operator[]，Lowering 后已是 `*(x.operator[](i))`
				// 调用形态，不会以 SubscriptExpr 出现在这里。
				return null;
			}
			default:
				return null;
		}
	}

	public static String tryBuiltinFloatOp(NiuUuIRContext ctx,String fnName,List<ASTNode> args,NiuUuIRCodeBlock block){
		if(fnName==null||args==null) return null;
		IRBinaryOp op;
		int need;
		switch(fnName){
			case "sqrt","__niuuu_sqrt" -> {
				op=IRBinaryOp.FSQRT;
				need=1;
			}
			case "__niuuu_fma" -> {
				op=IRBinaryOp.FMA;
				need=3;
			}
			case "abs" -> {
				op=IRBinaryOp.FABS;
				need=1;
			}
			case "floor" -> {
				op=IRBinaryOp.FFLOOR;
				need=1;
			}
			case "ceil" -> {
				op=IRBinaryOp.FCEIL;
				need=1;
			}
			case "trunc" -> {
				op=IRBinaryOp.FTRUNC;
				need=1;
			}
			case "min" -> {
				op=IRBinaryOp.FMIN;
				need=2;
			}
			case "max" -> {
				op=IRBinaryOp.FMAX;
				need=2;
			}
			default -> {return null;}
		}
		if(args.size()!=need) return null;
		// abs/min/max 只对浮点实参用 VM 指令（整数版走 Mala 的整数实现更快更准）；
		// sqrt/floor/ceil/trunc 接受 int 实参（拓宽为 double，如 Math.sqrt(4)）。
		boolean needFloat=op==IRBinaryOp.FABS||op==IRBinaryOp.FMIN||op==IRBinaryOp.FMAX||op==IRBinaryOp.FMA;
		List<String> vals=new ArrayList<>();
		List<String> ats=new ArrayList<>();
		for(ASTNode a: args){
			String at=inferTypeInBlock(ctx,a,block);
			if(at==null) return null;
			at=normalizeTypeName(at);
			ats.add(at);
			if(needFloat?!isFloatType(ctx,at):!isIntTypeOrFloat(ctx,at)) return null;
		}
		for(int i=0;i<args.size();i++){
			ASTNode a=args.get(i);
			String v=NiuUuIRGen.genExpr(ctx,a,block);
			// 数值拓宽（int→double 等），同 genMethodCall 实参适配；浮点实参不会 owned
			String av=adaptArg(ctx,v,ats.get(i),"float64",block,false,null,null,"内置浮点实参",false);
			vals.add(av!=null?av:v);
		}
		String tmp=newTemp(ctx);
		block.emit(new IRAssign(tmp,op,vals.get(0),need>=2?vals.get(1):null,
								need==3?vals.get(2):null,IRType.F64));
		return tmp;
	}

	public static boolean isTemplateMemberCall(NiuUuIRContext ctx,MemberAccessExpr callee){
		return callee!=null&&callee.member!=null&&callee.member.resolvedSymbol instanceof FunctionSymbol fs&&!fs.templateParams.isEmpty();
	}

	public static boolean isFunctionPointerFieldCall(NiuUuIRContext ctx,MemberAccessExpr ma){
		if(ma==null||ma.object==null||ma.member==null) return false;
		String name=ma.member.value;
		if(ma.member.resolvedSymbol instanceof FieldSymbol){
			return isFunctionPointerTypeName(ctx,((FieldSymbol)ma.member.resolvedSymbol).typeName);
		}
		String owner=inferOwnerType(ctx,ma.object);
		if(owner==null) return false;
		// 函数指针别名变量上的闭包调用被 lowering 改写成 `c.__fn(...)`：
		// 接收者本身就是函数指针类型（Callable<int64> → () -> int64），
		// 不是含 __fn 字段的结构体，字段表里查不到。按函数指针调用处理。
		if(isFunctionPointerTypeName(ctx,owner)) return true;
		TypeSymbol ts=ctx.symbolTable.getType(owner);
		if(ts==null) return false;
		FieldSymbol f=ts.fields.get(name);
		return f!=null&&isFunctionPointerTypeName(ctx,f.typeName);
	}

	public static String closureStructType(NiuUuIRContext ctx,Identifier id){
		if(id==null) return null;
		String t=null;
		if(id.resolvedSymbol instanceof VariableSymbol){
			t=((VariableSymbol)id.resolvedSymbol).typeName;
		}
		if(t==null) return null;
		return isClosureStructTypeName(ctx,t)?t:null;
	}

	public static boolean isClosureStructTypeName(NiuUuIRContext ctx,String t){
		return t!=null&&t.startsWith("__Closure_")&&!t.startsWith("__Closure_make_");
	}

	public static String closureCallReturnType(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.callee==null||fc.callee.getType()!=ASTType.IDENTIFIER) return null;
		String clo=closureStructType(ctx,(Identifier)fc.callee);
		if(clo==null) return null;
		TypeSymbol ts=ctx.symbolTable.getType(clo);
		FieldSymbol ff=ts!=null?ts.fields.get("__fn"):null;
		return ff!=null?funcPtrReturnType(ctx,ff.typeName):null;
	}

	public static boolean isFunctionPointerTypeName(NiuUuIRContext ctx,String t){
		if(t==null) return false;
		String expanded=expandTypeAlias(ctx,t);
		if(expanded!=null) t=expanded;
		t=t.replaceAll("\\s","");
		if(!t.startsWith("(")) return false;
		return t.lastIndexOf(")->")>0;
	}

	public static String expandTypeAlias(NiuUuIRContext ctx,String t){
		if(t==null||t.startsWith("(")) return null;
		String cur=t;
		// 递归展开：嵌套别名 + 带模板实参的别名参数替换
		// （CallableWithResult → Callable<int64> → () -> int64）。
		for(int depth=0;depth<8;depth++){
			String base=cur;
			List<String> args=null;
			int lt=cur.indexOf('<');
			int gt=cur.lastIndexOf('>');
			if(lt>0&&gt>lt){
				base=cur.substring(0,lt);
				args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(cur.substring(lt+1,gt));
			}
			TypeSymbol ts=ctx.symbolTable.getTypeRaw(base);
			if(ts==null||ts.aliasTarget==null||ts.aliasTarget.isEmpty()) break;
			String target=ts.aliasTarget;
			if(args!=null&&!ts.templateParams.isEmpty()){
				java.util.Map<String,String> subst=new java.util.HashMap<>();
				java.util.List<String> params=new java.util.ArrayList<>(ts.templateParams);
				for(int i=0;i<params.size()&&i<args.size();i++) subst.put(params.get(i),args.get(i));
				target=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(target,subst);
			}
			if(target==null||target.equals(cur)) break;
			cur=target;
		}
		return cur;
	}

	public static String fpFieldCallReturnType(NiuUuIRContext ctx,FunctionCall fc){
		if(fc==null||fc.callee==null||fc.callee.getType()!=ASTType.MEMBER_ACCESS) return null;
		MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
		if(!isFunctionPointerFieldCall(ctx,ma)) return null;
		FieldSymbol f=null;
		if(ma.member.resolvedSymbol instanceof FieldSymbol){
			f=(FieldSymbol)ma.member.resolvedSymbol;
		}
		else{
			String owner=inferOwnerType(ctx,ma.object);
			TypeSymbol ts=owner!=null?ctx.symbolTable.getType(owner):null;
			if(ts!=null&&ma.member!=null) f=ts.fields.get(ma.member.value);
		}
		return f!=null?funcPtrReturnType(ctx,f.typeName):null;
	}

	public static String funcPtrReturnType(NiuUuIRContext ctx,String t){
		if(t==null) return null;
		String expanded=expandTypeAlias(ctx,t);
		if(expanded!=null) t=expanded;
		t=t.replaceAll("\\s","");
		if(!t.startsWith("(")) return null;
		int i=t.lastIndexOf(")->");
		if(i<0) return null;
		String ret=t.substring(i+3);
		if(ret.isEmpty()||"void".equals(ret)) return null;
		return ret;
	}

	public static String funcPtrOperand(NiuUuIRContext ctx,String name){
		if(name==null) return null;
		List<FunctionSymbol> fns=ctx.symbolTable.findFunctionsByOriginalName(name);
		if(fns==null) return null;
		for(FunctionSymbol f: fns){
			if(f==null||f.name==null) continue;
			return "&c:"+f.name;
		}
		return null;
	}

	public static int fnPtrParamCount(NiuUuIRContext ctx,String fnPtrType){
		if(fnPtrType==null||!fnPtrType.startsWith("(")) return -1;
		int close=fnPtrType.lastIndexOf(")->");
		if(close<0) return -1;
		String inner=fnPtrType.substring(1,close).trim();
		if(inner.isEmpty()) return 0;
		return yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(inner).size();
	}

	public static String boxFunctionRefForFnPtr(NiuUuIRContext ctx,String value,String fnPtrType,NiuUuIRCodeBlock block){
		if(value==null||!value.startsWith("&c:")||fnPtrType==null) return null;
		int argc=fnPtrParamCount(ctx,fnPtrType);
		if(argc<0) return null;
		String target=value.substring(3);
		String key=target+"|"+argc;
		String thunk=ctx.fnRefThunks.get(key);
		if(thunk==null){
			thunk="__fnthunk_"+(ctx.fnRefThunks.size()+1)+"_"+target.replaceAll("[^0-9A-Za-z]","_");
			ctx.fnRefThunks.put(key,thunk);
			NiuUuIREmit.emitFnRefThunk(ctx,thunk,target,argc);
		}
		// C++ 路线：闭包/函数引用 box 是值类型，栈帧分配（非 %t 的帧槽名 → codegen 预留
		// 进 frameStructs，出帧自动回收），不再用 newTemp 走 VM_MEM_ALLOCATE 堆分配且永不释放。
		String box=localSlotName(ctx,block,"__fnbox_"+freshLabel(ctx));
		block.emit(new IRAlloc(box,"#16",IRType.PTR));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,box+"+0","&c:"+thunk,IRType.I64));
		block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,box+"+8","#0",IRType.I64));
		return box;
	}

	public static String fnPtrElementType(NiuUuIRContext ctx,SubscriptExpr se,NiuUuIRCodeBlock block){
		String at=inferOwnerTypeInBlock(ctx,se.array,block);
		if(at==null) at=inferOwnerType(ctx,se.array);
		if(at==null) return null;
		String elem=null;
		if(isGenericTypeName(ctx,at)) elem=genericArg0(ctx,at);
		else if(at.endsWith("*")) elem=at.substring(0,at.length()-1);
		else if(at.endsWith("[]")) elem=at.substring(0,at.length()-2);
		if(elem==null) return null;
		return isFunctionPointerTypeName(ctx,elem)?elem:null;
	}

	public static String boxClosureForFnPtr(NiuUuIRContext ctx,String targetType,ASTNode right,String value,NiuUuIRCodeBlock block){
		return boxClosureForFnPtr(ctx,targetType,right,value,block,true);
	}

	public static String boxClosureForFnPtr(NiuUuIRContext ctx,String targetType,ASTNode right,String value,NiuUuIRCodeBlock block,boolean escape){
		if(value==null||!isFunctionPointerTypeName(ctx,targetType)) return value;
		// 只有显式模板函数引用 `&test<int>` 走这里：S2.6 之前 AST Lowering 不认识它，
		// 没有合成为闭包结构体，值还是裸 `&c:name`，用跳板闭包对象统一调用约定。
		// 普通 `&func` 已经由 AST Lowering 合成为闭包结构体，不能在这里重复装箱
		// （否则既有函数指针赋值/回调会被二次装箱，运行时全挂）。
		if(value.startsWith("&c:")&&right instanceof UnaryExpr ue&&ue.operand instanceof FunctionCall tfc&&tfc.templateRef){
			String boxed=boxFunctionRefForFnPtr(ctx,value,targetType,block);
			if(boxed!=null) return boxed;
		}
		if(right==null) return value;
		ASTType rt=right.getType();
		if(rt==ASTType.IDENTIFIER||rt==ASTType.MEMBER_ACCESS||rt==ASTType.SUBSCRIPT_EXPR) return value;
		String vt=inferTypeInBlock(ctx,right,block);
		if(!isClosureStructTypeName(ctx,vt)) return value;
		int size=structSizeOf(ctx,vt);
		// C++ 值语义闭包：捕获字段按值拷贝（emitStructCopy 对引用字段 retain，随 struct 析构 release）。
		// 非逃逸（局部声明/赋值）→ 栈帧槽，出帧自动回收；逃逸（return/全局/字段/数组）→ 堆 box，
		// 由 return 调用点/全局卸载按所有权析构+free（否则调用方拿到悬垂栈地址）。
		String box=escape?newTemp(ctx):localSlotName(ctx,block,"__clobox_"+freshLabel(ctx));
		block.emit(new IRAlloc(box,"#"+size,IRType.PTR));
		NiuUuIREmit.emitStructCopy(ctx,box,value,vt,block);
		ctx.lastClosureBoxType=vt;
		return box;
	}

	public static InterfaceSlotTable interfaceSlots(NiuUuIRContext ctx){
		if(ctx.interfaceSlotTable==null) ctx.interfaceSlotTable=new InterfaceSlotTable(ctx.symbolTable);
		return ctx.interfaceSlotTable;
	}

	public static FunctionSymbol findInterfaceMethod(NiuUuIRContext ctx,String ifaceName,String methodName,int argCount,java.util.Set<String> visited){
		if(ifaceName==null||!visited.add(ifaceName)) return null;
		TypeSymbol t=ctx.symbolTable.getType(ifaceName);
		if(t==null) return null;
		for(FunctionSymbol m: t.methods.values()){
			if(methodName.equals(m.originalName)&&m.params.size()==argCount) return m;
		}
		for(String parent: t.interfaces){
			FunctionSymbol m=findInterfaceMethod(ctx,parent,methodName,argCount,visited);
			if(m!=null) return m;
		}
		return null;
	}

	public static String inferOwnerType(NiuUuIRContext ctx,ASTNode obj){
		if(obj==null) return null;
		switch(obj.getType()){
			case LITERAL_STRING:
				// 字符串字面量的 owner 类型：String（operator+/* 重载判定需要）
				return "string_t";
			case IDENTIFIER:{
				Identifier id=(Identifier)obj;
				if(id.resolvedType!=null&&id.resolvedType.name!=null&&!"auto".equals(id.resolvedType.name.value))
					return (typeNameOf(ctx.dict,id.resolvedType));
				// S2 已把裸字段名绑到 FieldSymbol（隐式 this 的字段访问）。必须先用它
				// 的类型，否则类字段接收者（VECTest 的 `fs = getDefaultFileSystem()`）
				// 推不出接口类型，接口方法被当成跨模块全局函数直调 → 跳到 std 偏移 0。
				if(id.resolvedSymbol instanceof FieldSymbol fsym
				   &&fsym.typeName!=null&&!"auto".equals(normalizeTypeName(fsym.typeName)))
					return normalizeTypeName(fsym.typeName);
				VariableSymbol gv2=NiuUuIRResolve.resolveGlobalByName(ctx,id);
				if(gv2!=null) return (gv2.typeName);
				// 当前类的裸字段兜底（同 inferArgType）：模板实例方法里裸用 T* 字段
				// （如 Array.fill 的 arr[i]=val、toString 的 sb.append(arr[i])），
				// 没有它推断返回 null → 下标访问按未知元素类型退化 8 字节跨步读写，
				// 对 Array<int32> 直接越界写坏堆（实测 fill(1) 后 [0,1,0,1,...] + Heap allocation failed）。
				if(ctx.currentOwnerType!=null){
					TypeSymbol ots=ctx.symbolTable.getType(ctx.currentOwnerType);
					if(ots!=null){
						FieldSymbol bf=ots.fields.get(id.value);
						if(bf!=null) return (normalizeTypeName(bf.typeName));
						FieldSymbol sf2=ots.staticFields.get(id.value);
						if(sf2!=null) return (normalizeTypeName(sf2.typeName));
					}
				}
				return null;
			}
			case EXPR_NEW:{
				NewExpr ne=(NewExpr)obj;
				return NiuUuIRResolve.resolveInstanceTypeName(ctx,ne.type);
			}
			case VALUE_THIS:
				// 方法体内?this：所属类型（接口默认实现里就是接口类型，Java 语义?
				return ctx.currentOwnerType;
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)obj;
				if(ma.member!=null&&ma.member.resolvedType!=null&&ma.member.resolvedType.name!=null&&!"auto".equals(
						ma.member.resolvedType.name.value)){
					return typeNameOf(ctx.dict,ma.member.resolvedType);
				}
				if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol){
					return ((FieldSymbol)ma.member.resolvedSymbol).typeName;
				}
				return null;
			}
			case FUNC_CALL:{
				FunctionCall inner=(FunctionCall)obj;
				// 类型名构造调用 `T(args)` 的 owner 就是 T（如 `make().value`）
				String ct=constructTypeNameOf(ctx,inner);
				if(ct!=null) return ct;
				if(inner.callee instanceof Identifier){
					// 编译器内建：__niuuu_current_source_name() 返回 String（编译期常量）
					String cname=((Identifier)inner.callee).value;
					// 编译期常量内建：不补类型的话 `assertEqual(__niuuu_sizeof(int),4)`
					// 实参类型是 null → 重载解析失败
					if("__niuuu_sizeof".equals(cname)) return "int";
					if("__niuuu_is_trivially_copyable".equals(cname)||"__niuuu_has_native".equals(cname)) return "bool";
					if("__niuuu_sqrt".equals(cname)||"__niuuu_fma".equals(cname)) return "float64";
					if("__niuuu_import_file_bytes".equals(cname)) return "byte*";
				}
				// 显式模板调用：按模板实参替换返回类型（getArr<int>() → int[]），
				// 不能拿模板本体的未替换 T[] 去推 auto/所有权。
				if(inner.callee instanceof Identifier tid&&!inner.templateTypeName.isEmpty()){
					String dr=directCallReturnType(ctx,tid.value,inner,null);
					if(dr!=null) return dr;
				}
				// item 20 前置：`obj.fpField(args)` 的返回类型
				String fpFieldRet=fpFieldCallReturnType(ctx,inner);
				if(fpFieldRet!=null) return fpFieldRet;
				if(inner.callee instanceof Identifier){
					// A1.8/B.19：函数指针变量的调用 → 返回类型取指针类型的返回部分
					Symbol cs=((Identifier)inner.callee).resolvedSymbol;
					if(cs instanceof VariableSymbol){
						String fpRet=funcPtrReturnType(ctx,((VariableSymbol)cs).typeName);
						if(fpRet!=null) return fpRet;
					}
					Symbol sym=((Identifier)inner.callee).resolvedSymbol;
					if(sym instanceof FunctionSymbol){
						FunctionSymbol real=realFunctionSymbol(ctx,(FunctionSymbol)sym);
						if(real!=null) return derefType(ctx,real.returnType);
					}
					List<String> ats=new ArrayList<>();
					if(inner.args!=null){
						for(ASTNode arg: inner.args.args) ats.add(inferArgType(ctx,arg));
					}
					FunctionSymbol fs=NiuUuIRResolve.resolveFunction(ctx,((Identifier)inner.callee).value,ats.size(),ats);
					if(fs!=null) return derefType(ctx,fs.returnType);
				}
				// 方法调用：obj.method(...) 的返回类?
				if(inner.callee instanceof MemberAccessExpr){
					MemberAccessExpr ma=(MemberAccessExpr)inner.callee;
					if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol){
						// 泛型方法的返回类型必须按**接收者**替换（WeakRef<T>.get(): T →
						// WeakRef<Counter>.get(): Counter）。否则 `.value` 字段访问的 owner
						// 推成 "T"，resolveFieldOffset 查不到字段偏移 → 退化 0（读对象头）、
						// 类型退化成 Object（实测 print(w.get().value) 输出 "Object @..."）。
						String owner=inferOwnerType(ctx,ma.object);
						return substReturnByReceiver(ctx,derefType(ctx,normalizeTypeName(((FunctionSymbol)ma.member.resolvedSymbol).returnType)),owner);
					}
					if(ma.member!=null&&ma.member.resolvedType!=null&&ma.member.resolvedType.name!=null&&!"auto".equals(
							ma.member.resolvedType.name.value)){
						return typeNameOf(ctx.dict,ma.member.resolvedType);
					}
				}
				return null;
			}
			case EXPR_UNARY:{
				// `*(obj.method(...))` 成员访问的接收者：operator[] 返回 T&，解引用后 owner 是 T。
				// 缺这条 → resolveFieldOffset 拿不到 owner → 字段偏移退化 0（读对象头）→ 崩溃/错值。
				UnaryExpr ue=(UnaryExpr)obj;
				if("*".equals(ue.op)&&ue.operand!=null){
					String ot=inferOwnerType(ctx,ue.operand);
					if(ot!=null){
						if(ot.endsWith("&")||ot.endsWith("*")) return ot.substring(0,ot.length()-1);
						return ot;
					}
				}
				return null;
			}
			case TYPE_INFO:{
				// #12：`Array<byte>.wrap_ref(...)` 静态模板调用 —— 接收者是带模板实参的
				// TypeInfo。不补这条，inferOwnerType 返回 null → 返回类型不按实参替换
				// （Array<T> 不是 byte[]）→ 外层重载解析匹配失败
				return typeNameOf(ctx.dict,(TypeInfo)obj);
			}
			default:
				return null;
		}
	}

	public static String partTypeOf(NiuUuIRContext ctx,ASTNode n,NiuUuIRCodeBlock block){
		if(n==null) return null;
		String t=inferTypeInBlock(ctx,n,block);
		if(t==null) t=inferArgType(ctx,n);
		if(t==null&&n instanceof FunctionCall fc&&fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER&&ctx.currentOwnerType!=null){
			// 裸方法调用（hashCode() / toString() 等）：按当前类的方法解析返回类型
			TypeSymbol ts=ctx.symbolTable.getType(ctx.currentOwnerType);
			FunctionSymbol f=ts!=null?findMethodByName(ctx,ts,((Identifier)fc.callee).value):null;
			if(f!=null) t=(derefType(ctx,normalizeTypeName(f.returnType)));
		}
		return t;
	}

	public static FunctionSymbol findStaticTemplateMethod(NiuUuIRContext ctx,TypeSymbol ts,String originalName,int argCount){
		if(ts==null||originalName==null) return null;
		for(FunctionSymbol m: ts.staticMethods.values()){
			if(!m.isStatic||m.templateParams.isEmpty()) continue;
			if(originalName.equals(m.originalName)&&m.params.size()==argCount) return m;
		}
		for(String iname: ts.interfaces){
			TypeSymbol it=ctx.symbolTable.getType(iname);
			FunctionSymbol f=findStaticTemplateMethod(ctx,it,originalName,argCount);
			if(f!=null) return f;
		}
		return null;
	}

	public static FunctionSymbol findTemplateMethod(NiuUuIRContext ctx,TypeSymbol ts,String originalName,int argCount){
		if(ts==null||originalName==null) return null;
		for(FunctionSymbol m: allMethodsOf(ctx,ts)){
			if(m.templateParams.isEmpty()||m.isTemplateInstance) continue;
			if(originalName.equals(m.originalName)&&m.params.size()==argCount) return m;
		}
		return null;
	}

	public static FunctionSymbol findCompatibleInterfaceMethod(NiuUuIRContext ctx,TypeSymbol ts,String originalName,List<String> argTypes){
		if(ts==null||argTypes==null) return null;
		boolean sawTemplate=false;
		for(FunctionSymbol m: ts.methods.values()){
			// 变长方法（`log(tag: String, v: String...)`）的实参个数没有上限：交给 matches 判
			if(originalName.equals(m.originalName)&&(m.params.size()==argTypes.size()||m.varArgIndex()>=0)){
				if(!m.templateParams.isEmpty()){
					// 模板方法（如 StringBuilder.append<T>）由模板单态化负责解析，这里放行
					sawTemplate=true;
					continue;
				}
				if(m.matches(argTypes,ctx.symbolTable)) return m;
			}
		}
		for(String iname: ts.interfaces){
			TypeSymbol it=ctx.symbolTable.getType(iname);
			if(it==null) continue;
			FunctionSymbol f=findCompatibleInterfaceMethod(ctx,it,originalName,argTypes);
			if(f!=null) return f;
		}
		if(sawTemplate) return ts.methods.values().iterator().next();
		return null;
	}

	public static boolean hasUnknownType(NiuUuIRContext ctx,List<String> types){
		if(types==null) return true;
		for(String t: types){
			if(t==null||t.isEmpty()) return true;
			// 模板形参（如 T、K）在实例化前不是真实类型：按"未知"处理，交给模板单态化
			if(!isKnownTypeName(ctx,t)) return true;
		}
		return false;
	}

	public static boolean isKnownTypeName(NiuUuIRContext ctx,String t){
		if(t==null) return false;
		String s=t.trim();
		if(s.endsWith("*")) return isKnownTypeName(ctx,s.substring(0,s.length()-1));
		if(s.endsWith("[]")) return isKnownTypeName(ctx,s.substring(0,s.length()-2));
		if(isGenericTypeName(ctx,s)) return isKnownTypeName(ctx,genericArg0(ctx,s));
		switch(s){
			case "int8":
			case "int16":
			case "int32":
			case "int64":
			case "float32":
			case "float64":
			case "bool":
			case "byte":
			case "char":
			case "int":
			case "long":
			case "float":
			case "double":
			case "boolean":
			case "void":
				return true;
		}
		return ctx.symbolTable.getType(s)!=null;
	}

	public static List<FunctionSymbol> allMethodsOf(NiuUuIRContext ctx,TypeSymbol ts){
		List<FunctionSymbol> all=new ArrayList<>(ts.methods.values());
		all.addAll(ts.staticMethods.values());
		return all;
	}

}
