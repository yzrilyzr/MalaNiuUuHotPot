package yzrilyzr.niuuu;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.ToSourceConfig;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;

public class MangleUtil{
	/**
	 * 类实例方法的 mangle，owner 由调用方给出（非 public 类用
	 * {@link yzrilyzr.niuuu.symbol.TypeSymbol#runtimeName()}——带文件限定，
	 * 否则两个源文件的同名私有类方法会撞名）。
	 */
	public static String mangleClassMethod(StdTranslateDict dict,NiuUuASTRoot ast,String ownerName,FunctionDecl m){
		return "c_m_"+
			   ownerName+
			   "_"+
			   mangleFunction(dict,ast,m);
	}
	public static String mangleFunction(StdTranslateDict dict,NiuUuASTRoot ast,FunctionDecl f){
		return mangleFunction(dict,f,ASTUtil.hasModifierFlag(f,"public"),
							  ast==null?null:ast.sourceName);
	}
	/**
	 * @param hasPublicModifier 声明是否带 public
	 * @param sourceName        声明所在源文件（非 public 时作为名字前缀）
	 */
	public static String mangleFunction(StdTranslateDict dict,FunctionDecl f,boolean hasPublicModifier,String sourceName){
		StringBuilder sb=new StringBuilder();
		sb.append("f_");
		if(!hasPublicModifier&&sourceName!=null){
			sb.append(sourceName).append("_");
		}
		sb.append(f.name.value);
		sb.append("_");
		sb.append(f.arguments.params.size());
		sb.append("_");
		for(Parameter p: f.arguments.params){
			sb.append(mangleTypeToken(dict,p.type));
			if(p.defVal!=null){
				sb.append("&def=");
				sb.append(p.defValSourceForMangle!=null&&!p.defValSourceForMangle.isEmpty()
								  ?p.defValSourceForMangle:p.defVal.toSource(new ToSourceConfig(),0));
			}
			if(p.isVarArg){
				sb.append("[varg]");
			}
			sb.append("_");
		}
		sb.append("->");
		// ★ 返回类型：显式标注优先，否则从函数体推断
		if(f.returnType!=null&&(f.returnType.name!=null||f.returnType.funcType!=null)){
			sb.append(mangleTypeToken(dict,f.returnType));
		}
		else{
			sb.append(inferReturnType());
		}
		return sb.toString();
	}
	/**
	 * A1.8/B.19：类型名 token。函数指针类型 `(int)->int` 的 TypeInfo.name 是 null，
	 * 直接用类型名字符串（形如 "(int32)->int32"）当 token，声明点与调用点一致。
	 * 泛型类（templateTypeName 非空）：类名后逐个附加模板实参段（递归），
	 * 段间以下划线分隔，例如 `Array<T>` → `Array_T`、实例化后 `Array_int32`。
	 * 模板参数名因此以 `_T_` 形式进入 mangle，AOT 单态化（substituteMangle）才能
	 * 把不同 T 的实例区分成不同 mangle；否则同一模板函数的所有 T 实例共享一个
	 * mangle（符号表只留第一个实例，第二个 T 的调用会复用错误实例）。
	 */
	private static String mangleTypeToken(StdTranslateDict dict,TypeInfo t){
		if(t==null) return "auto";
		// mangle 必须使用 AST Lowering 之后的规范类型名：
		//   byte*  -> int8*（原始指针）
		//   byte[] -> Array<int8>（AST 数组语法糖）
		// 不能只看 t.name，否则二者都是 "byte"，会误报函数签名重复。
		String n=yzrilyzr.mala.CodeUtil.typeNameOf(dict,t);
		return n!=null?n:"auto";
	}
	/**
	 * 从函数体推断返回类型 —— 已删除（C-182）。
	 * 文档规定：不写返回类型默认 void，且不得返回任何值。因此省略返回类型的函数
	 * 在 mangle 里一律是 void，不再按 return 表达式的形状猜 int32/float64 ——
	 * 猜错会造出与实际签名不符的 mangle 名，跨模块链接时静默错绑。
	 */
	private static String inferReturnType(){
		return "void";
	}
	public static String mangleStructMethod(StdTranslateDict dict,NiuUuASTRoot ast,String ownerName,FunctionDecl m){
		return "s_m_"+
			   ownerName+
			   "_"+
			   mangleFunction(dict,ast,m);
	}
	public static String mangleInterfaceMethod(StdTranslateDict dict,NiuUuASTRoot ast,String ownerName,FunctionDecl m){
		return "i_m_"+
			   ownerName+
			   "_"+
			   mangleFunction(dict,ast,m);
	}
	public static String mangleClassConstructor(StdTranslateDict dict,String ownerName,ConstructorFuncDecl c){
		return "c_init_"+
			   ownerName+
			   "_"+
			   mangleConstructor(dict,c);
	}
	public static String mangleConstructor(StdTranslateDict dict,ConstructorFuncDecl f){
		StringBuilder sb=new StringBuilder();
		sb.append("f_");
		sb.append(f.name.value);
		sb.append("_");
		sb.append(f.arguments.params.size());
		sb.append("_");
		for(Parameter p: f.arguments.params){
			sb.append(mangleParameter(dict,p));
		}
		return sb.toString();
	}
	private static String mangleParameter(StdTranslateDict dict,Parameter p){
		StringBuilder sb=new StringBuilder();
		sb.append(mangleTypeToken(dict,p.type));
		if(p.defVal!=null){
			sb.append("&def=");
			sb.append(p.defValSourceForMangle!=null&&!p.defValSourceForMangle.isEmpty()
							  ?p.defValSourceForMangle:p.defVal.toSource(new ToSourceConfig(),0));
		}
		if(p.isVarArg){
			sb.append("[varg]");
		}
		sb.append("_");
		return sb.toString();
	}
	public static String mangleStructConstructor(StdTranslateDict dict,String ownerName,ConstructorFuncDecl c){
		return "s_init_"+
			   ownerName+
			   "_"+
			   mangleConstructor(dict,c);
	}
	public static String mangleClassDestructor(String ownerName){
		return "c_dsty_"+ownerName;
	}
	public static String mangleGlobalVariable(NiuUuASTRoot ast,ValueDeclarator node){
		StringBuilder sb=new StringBuilder();
		sb.append("g_v_");
		if(node.parent!=null&&node.parent.getType()==ASTType.VAR_STMT){
			ValueDeclStatement stmt=(ValueDeclStatement)node.parent;
			// ★ 必须用 hasModifierFlag：IR 生成阶段（NiuUuASTToIRPrep 之后）`public` 已被摘进
			//   modifierFlags，`modifiers` 列表是空的。用 hasModifier 会判成"非 public"→ 多加
			//   源文件名前缀，于是同一个变量**两处名字不一致**：
			//   链接器 assignRwOffsets 分配的是 S1 阶段算出的 `g_v__X`（public），
			//   IR 引用的是 `g_v_io/Files_X` → [Linker] 未解析全局变量。
			if(!ASTUtil.hasModifierFlag(stmt,"public")){
				sb.append(ast.sourceName);
			}
		}
		sb.append("_");
		sb.append(node.name.value);
		return sb.toString();
	}
	public static String mangleStructDestructor(String ownerName){
		return "s_dsty_"+ownerName;
	}
	/**
	 * 类的静态字段：和顶层全局变量一样放在 rw 段。
	 */
	public static String mangleStaticField(String className,String fieldName){
		return "g_s_"+className+"_"+fieldName;
	}
}
