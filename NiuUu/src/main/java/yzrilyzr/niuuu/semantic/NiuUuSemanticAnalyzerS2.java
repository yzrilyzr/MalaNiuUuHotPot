package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.symbol.*;

import java.util.*;

import static yzrilyzr.mala.CodeUtil.isPrimitiveType;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.parseTypeString;
import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.semantic.SemanticUtil.error;

/**
 * S2 —— 类型检查
 * <p>
 * 三件事：
 * <ol>
 *   <li>校验所有类型引用可解析</li>
 *   <li>校验 class 的 implements 列表引用的是真接口</li>
 *   <li>遍历 AST，把 auto 变量从 initializer 推断出具体类型，写回 AST + 符号表</li>
 * </ol>
 * 输出：修改后的 AST（auto 被填成具体类型）+ 符号表。
 */
public class NiuUuSemanticAnalyzerS2{
	/**
	 * lexer 定义的、**可重载**的运算符。`OperatorPrecedence` 里的 `instanceof`/`is`/`?.`/`?:`/`...`
	 * 是语法结构不是可重载运算符；赋值类（`=` 及复合赋值）由编译器固化（见下）。
	 */
	private static final java.util.Set<String> OVERLOADABLE_OPERATORS=java.util.Set.of(
			"[]","()","~","!","++","--","+","-","*","/","%","<<",">>",">>>",
			"<","<=",">",">=","==","!=","&","^","|","&&","||");
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	public NiuUuSemanticAnalyzerS2(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
	}
	public static String inferExprType(StdTranslateDict dict,ASTNode expr){
		if(expr==null) return null;
		switch(expr.getType()){
			case EXPR_NEW:{
				NewExpr n=(NewExpr)expr;
				if(n.type!=null&&n.type.name!=null){
					StringBuilder base=new StringBuilder(n.type.name.value);
					// 模板实参不能丢：new Array<int>(...) 必须推断成 Array<int>，
					// 否则 auto 变量类型退化成裸 "Array"，后续按名查方法/元素宽度全错
					if(n.type.templateTypeName!=null&&!n.type.templateTypeName.isEmpty()){
						StringBuilder sb=new StringBuilder(base.toString()).append("<");
						for(int i=0;i<n.type.templateTypeName.size();i++){
							if(i>0) sb.append(", ");
							TypeInfo targ=n.type.templateTypeName.get(i);
							sb.append(targ!=null&&targ.name!=null?targ.name.value:"?");
						}
						sb.append(">");
						base=new StringBuilder(sb.toString());
					}
					// spec:`newraw T[n]` 是原始指针；`newraw MyClass()` 返回对象头
					// 位置的 long（不是 T*）
					if(n.isRaw&&!n.type.isArr) return "int64";
					if(n.isRaw||n.type.isRawPtr||n.type.ptrDepth>0){
						base.append("*".repeat(Math.max(1,n.type.ptrDepth)));
					}
					else if(n.type.isArr) base.append("[]");
					return base.toString();
				}
				return null;
			}
			case LITERAL_NUMBER:
				// A1.5/B.13：按字面量后缀定类型（123→int、123L→long、1.5→double、1.5f→float）
				return yzrilyzr.mala.CodeUtil.literalTypeOf(((NumberLiteral)expr).value);
			case LITERAL_BOOL:
				return "bool";
			case LITERAL_STRING:
			case LITERAL_TEMPLATE_STRING:
				return dict.req(StdTranslateDict.K_STRING_NAME);
			case LITERAL_CHAR:
				return "int8";
			case LITERAL_FILE_BLOB:
				return "byte*";
			case LITERAL_ARRAY:{
				ArrayLiteral al=(ArrayLiteral)expr;
				if(al.elemTypeOverride!=null) return CodeUtil.arrayOf(dict,al.elemTypeOverride);
				if(al.array==null||al.array.isEmpty()){
					return CodeUtil.arrayOf(dict,dict.req(StdTranslateDict.K_OBJECT_NAME));
				}
				String elem=null;
				for(ASTNode e: al.array){
					String t=inferExprType(dict,e);
					if(t==null) return CodeUtil.arrayOf(dict,dict.req(StdTranslateDict.K_OBJECT_NAME));      // 有一个推不出 → 降级
					if(elem==null) elem=t;
					else if(!elem.equals(t)) return CodeUtil.arrayOf(dict,dict.req(StdTranslateDict.K_OBJECT_NAME));  // 异构 → 降级
				}
				return CodeUtil.arrayOf(dict,elem);
			}
			case LITERAL_JSON:
				return "JSON"+dict.req(StdTranslateDict.K_OBJECT_NAME);
			case MATCH_EXPR:
				return inferMatchType((MatchExpr)expr,dict);
			case STRUCT_LITERAL:
				return ((StructLiteral)expr).type!=null?yzrilyzr.mala.CodeUtil.typeNameOf(dict,((StructLiteral)expr).type):null;
			case VALUE_NULL:
				return dict.req(StdTranslateDict.K_OBJECT_NAME);
			// ★ 新增：Identifier —— 优先 resolvedType，再兜底 resolvedSymbol
			case IDENTIFIER:{
				Identifier id=(Identifier)expr;
				// 优先用 VariableSymbol.typeName：auto 推导会更新它（含泛型实参），
				// 而使用点的 resolvedType 可能是 S1 早期绑定的陈旧副本（裸名无泛型），
				// 导致 `_fit1.next(): E` 按 receiver 代入时拿不到 <int>。
				Symbol sym=id.resolvedSymbol;
				if(sym instanceof VariableSymbol){
					String st=((VariableSymbol)sym).typeName;
					if(st!=null&&!"auto".equals(st)) return st;
				}
				if(id.resolvedType!=null&&id.resolvedType.name!=null&&!"auto".equals(id.resolvedType.name.value)){
					// 用全名（含模板实参）：TypeInfo.name.value 是裸名（模板在
					// templateTypeName 里），`var arr=[1,2,3]` 的 resolvedType.name.value
					// 是 "Array"，必须返回 "Array<int>" 否则按类型分派的逻辑全退化
					return yzrilyzr.mala.CodeUtil.typeNameOf(dict,id.resolvedType);
				}
				// 兜底：直接查符号
				if(sym instanceof VariableSymbol){
					String t=((VariableSymbol)sym).typeName;
					return "auto".equals(t)?null:t;
				}
				if(sym instanceof FieldSymbol){
					return ((FieldSymbol)sym).typeName;
				}
				return null;
			}
			// ★ 新增：MemberAccess —— 从 member.resolvedType / resolvedSymbol 拿
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)expr;
				if(ma.member==null) return null;
				if(ma.member.resolvedType!=null&&ma.member.resolvedType.name!=null){
					return ma.member.resolvedType.name.value;
				}
				if(ma.member.resolvedSymbol instanceof FieldSymbol){
					return ((FieldSymbol)ma.member.resolvedSymbol).typeName;
				}
				return null;
			}
			// ★ 新增：函数调用 —— 从返回类型拿
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)expr;
				// C-184：构造调用 `Box<int>(11)` 的 callee 是 TypeInfo（不是 Identifier），
				// 以前这里没有分支 → initType=null → `var x: int = Box<int>(11)` 被静默放行。
				// 构造调用的结果类型就是 callee 的类型（含模板实参）。
				if(fc.callee instanceof TypeInfo ti&&ti.name!=null)
					return yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti);
				if(fc.callee instanceof Identifier){
					// 编译器内建：__niuuu_current_source_name() 返回 String（编译期常量）
					String cname=((Identifier)fc.callee).value;
					if("__niuuu_current_source_name".equals(cname)) return dict.req(StdTranslateDict.K_STRING_NAME);
					// 段文件插入（若在语义前已降级为字面量则走下面的 LITERAL_FILE_BLOB 分支；
					// 保留函数形态的路径按内建返回类型处理）
					if(NiuUuASTFileImportLowering.NAME.equals(cname)) return "byte*";
					if("__niuuu_sqrt".equals(cname)||"__niuuu_fma".equals(cname)) return "float64";
					if(NiuUuASTHasNativeLowering.NAME.equals(cname)) return "bool";
					// cast<T>(e) → __niuuu_cast(TYPE_INFO(T), e)：intrinsic 返回类型是 Object 占位，
					// 单态化 clone 重跑 S2 时按第一个实参 TYPE_INFO 取真实目标类型。
					if(yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.CAST_FUNC.equals(cname)
					   &&fc.args!=null&&!fc.args.args.isEmpty()
					   &&fc.args.args.get(0) instanceof yzrilyzr.niuuu.parser.nodes.TypeInfo ct
					   &&ct.name!=null)
						return yzrilyzr.mala.CodeUtil.typeNameOf(dict,ct);
					// cast<T>(e) 已降级成 __niuuu_cast(TYPE_INFO(T), e)。它的 intrinsic
					// 返回类型登记为 Object（占位），直接用会把 `cast<byte*>(p) - 8`
					// 推成 int32（Object 非 primitive、- 8 是 primitive → 取右操作数）。
					// 单态化 clone 重跑 S2 时（operator_delete_array<T> 等）resolvedSymbol
					// 可能丢失，必须按 AST 的第一个实参 TYPE_INFO 取目标类型。
					Symbol sym=((Identifier)fc.callee).resolvedSymbol;
					if(sym instanceof FunctionSymbol){
						FunctionSymbol fs=(FunctionSymbol)sym;
						// ScopeBuilder 建的占位符号：名字即原始名、originalName 为空、
						// returnType 保持默认 "void"。必须回退到声明的返回类型，否则
						// `var s = f()` 的 auto 推断会得到 "void" 并写进 v.type，
						// 后续 emit(s) 等重载解析退化成"取第一个同名重载"
						// （把 long 实参送进 emit(int32) → 运行期调用错函数/崩溃）。
						if(fs.originalName==null||fs.name.equals(fs.originalName)){
							ASTNode decl=fs.declaration;
							if(decl!=null&&decl.getType()==ASTType.FUNC_DECL){
								FunctionDecl fd=(FunctionDecl)decl;
								if(fd.returnType!=null&&fd.returnType.name!=null
								   &&fd.returnType.name.value!=null
								   &&!"auto".equals(fd.returnType.name.value)){
									// 用 typeNameOf 保留模板实参：`fn f(): Array<byte>` 若只取
									// name.value 会退化成裸 "Array"，构造函数签名匹配、
									// 成员访问都会因此失配。
									String rt=yzrilyzr.mala.CodeUtil.typeNameOf(dict,fd.returnType);
									return rt!=null?rt:normalizeTypeName(fd.returnType.name.value);
								}
							}
						}
						return derefReturn(fs.returnType);
					}
					if(sym instanceof TypeSymbol){
						// 构造调用 `Point(1,2)`：结果类型 = 类型本身（顶层 auto var
						// `var s = Point(1,2)` 的推断靠这条，否则 s 停留 auto → s.x 解析失败）
						return sym.name;
					}
				}
				if(fc.callee instanceof MemberAccessExpr){
					MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
					if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol _g){
						// 模板实例方法（SBRef<SBox>.get(): T）的符号 returnType 是模板形参
						// "T"，但 receiver 成员解析时已按实例实参替换到 ma.member.resolvedType
						// "SBox"。必须优先用它，否则调用点把返回当 "T"（isRefType 判否）
						// → 借用返回 +1 不被提取释放 → 每次 get() 泄漏一个对象。
						String resolved=ma.member.resolvedType!=null&&ma.member.resolvedType.name!=null
								?ma.member.resolvedType.name.value:null;
						if(resolved!=null&&!"auto".equals(resolved)&&!"void".equals(resolved))
							return derefReturn(resolved);
						return derefReturn(_g.returnType);
					}
				}
				return null;
			}
			// ★ 新增：下标 —— 剥掉 [] 后缀
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)expr;
				String arrType=inferExprType(dict,se.array);
				if(arrType==null) return null;
				if(arrType.endsWith("[]")) return arrType.substring(0,arrType.length()-2);
				// 标准库数组模板形态：SharedArray<T> / Array<T>；只认字段名不够，
				// 取翻译词典里的实际数组类名，避免把自定义 Generic<T> 误当数组。
				String an=dict.req(StdTranslateDict.K_ARRAY_NAME);
				String bare=stripGenerics(arrType);
				if(an!=null&&bare.equals(an)&&arrType.indexOf('<')>=0&&arrType.endsWith(">")){
					return arrType.substring(arrType.indexOf('<')+1,arrType.length()-1);
				}
				return null;
			}
			// ★ 新增：cast
			case STATIC_CAST:{
				StaticCast sc=(StaticCast)expr;
				// 必须走 typeNameOf：cast 目标可能是**原始指针 / 数组 / 函数指针**
				// （`cast<byte*>(__niuuu_stack_allocate(...))` 的栈数组降级），
				// 只取 name.value 会丢掉 `*` → `var p: byte* = cast<byte*>(..)` 误判成 byte
				if(sc.type!=null&&sc.type.name!=null) return yzrilyzr.mala.CodeUtil.typeNameOf(dict,sc.type);
				return null;
			}
			// ★ 新增：二元运算 —— 按两边类型取较宽（A1.5 拓宽推断）
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)expr;
				// instanceof：右侧是类型名（不推断为值表达式），结果恒为 bool
				if("instanceof".equals(be.op)) return "bool";
				// 安全拆箱 / 安全访问链 fallback：`a || -1`
				// （LHS 是可空对象/装箱值或 `?.` 链）。结果类型取 fallback 值类型；
				// fallback 为 null 时退回 LHS 静态类型（对象默认 null）。
				if("||".equals(be.op)&&isSafeUnboxFallback(dict,be)){
					String l=inferExprType(dict,be.left);
					String r=inferExprType(dict,be.right);
					if(r!=null&&!"null".equals(r)) return r;
					return l;
				}
				// 比较/逻辑运算结果是 bool
				if(be.op!=null&&switch(be.op){
					case "==","!=","<","<=",">",">=","&&","||" -> true;
					default -> false;
				}) return "bool";
				String l=inferExprType(dict,be.left);
				String r=inferExprType(dict,be.right);
				if(l==null) return r;
				if(r==null) return l;
				String w=yzrilyzr.mala.CodeUtil.numericWider(l,r);
				if(w!=null) return w;
				// 运算符重载：`int + String` 走 String 的 `operator+`，结果是 String。
				// 以前这里直接返回左操作数类型 → `from + " > " + to` 被推断成 int32，
				// 构造函数签名匹配（new IllegalArgumentException(...)）会误报类型不匹配。
				if(!yzrilyzr.mala.CodeUtil.isPrimitiveType(l)
				   &&yzrilyzr.mala.CodeUtil.isPrimitiveType(r)) return l;
				if(yzrilyzr.mala.CodeUtil.isPrimitiveType(l)
				   &&!yzrilyzr.mala.CodeUtil.isPrimitiveType(r)) return r;
				return l;
			}
			case EXPR_UNARY:{
				return inferExprType(dict,((UnaryExpr)expr).operand);
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)expr;
				String t=inferExprType(dict,te.trueExpr);
				String f=inferExprType(dict,te.falseExpr);
				// null 字面量分支不参与定型：安全访问链 lowering 出来的
				// `a == null ? null : a.b` 若把 true 分支定成 "null"，
				// 外层继续取成员时会因为接收者类型是 null 而报「推断不出」。
				if("null".equals(t)) t=null;
				if("null".equals(f)) f=null;
				// null 字面量本身（VALUE_NULL）推出来是 Object —— 那是**兜底类型**，
				// 不是"这一支的静态类型"。`a == null ? null : a.next` 必须定型成 SafeNode，
				// 否则 `var hit: SafeNode = ...` 会被判成 Object → SafeNode 的赋值错误。
				if(te.trueExpr!=null&&te.trueExpr.getType()==ASTType.VALUE_NULL) t=null;
				if(te.falseExpr!=null&&te.falseExpr.getType()==ASTType.VALUE_NULL) f=null;
				return t!=null?t:f;
			}
			default:
				return null;
		}
	}
	/**
	 * const T* / const T[] 里的 const 修饰的是**指向/元素内容**（只读），
	 * 不是指针槽本身 —— 槽可以重绑定（ptr = null 合法）。
	 * parser 把 const 和 * / [] 放在同一 TypeInfo，故用 isRawPtr / isArr 区分。
	 */
	private static boolean isConstPointerType(yzrilyzr.niuuu.parser.nodes.TypeInfo t){
		return t!=null&&(t.isRawPtr||t.isArr||t.ptrDepth>0);
	}
	/**
	 * 引用返回类型 `T&` 当右值用时的类型（去掉 `&`）：方法调用表达式的结果
	 * 是右值（如 `a.append(x).toString()` 里 append 的返回值当接收者），
	 * 不带 & 才能查类型/继续解析成员。
	 */
	private static String derefReturn(String t){
		return t!=null&&t.endsWith("&")?t.substring(0,t.length()-1):t;
	}
	/**
	 * match 表达式的公共结果类型：同型取同型；数值取较宽；混合值/引用取 Object（自动装箱）。
	 */
	private static String inferMatchType(MatchExpr me,StdTranslateDict dict){
		String result=null;
		java.util.List<ASTNode> vals=new java.util.ArrayList<>();
		if(me!=null){
			for(MatchCase c: me.cases) if(c!=null&&c.value!=null) vals.add(c.value);
			if(me.defaultValue!=null) vals.add(me.defaultValue);
		}
		for(ASTNode v: vals){
			if(v==null||v.getType()==ASTType.VALUE_NULL) continue;
			String t=inferExprType(dict,v);
			if(t==null||"null".equals(t)||"auto".equals(t)||"void".equals(t)) continue;
			if(result==null){
				result=t;
				continue;
			}
			if(result.equals(t)) continue;
			String w=yzrilyzr.mala.CodeUtil.numericWider(result,t);
			if(w!=null){
				result=w;
				continue;
			}
			// 引用 + 原始值 / 不同类型引用：统一 Object（分支赋值走自动装箱）
			return dict.req(StdTranslateDict.K_OBJECT_NAME);
		}
		return result!=null?result:dict.req(StdTranslateDict.K_OBJECT_NAME);
	}
	/**
	 * 三元里含 null 字面量分支（安全访问链 `?.` 的降级形态）：可空表达式，静态判不了。
	 */
	private static boolean hasNullBranchTernary(ASTNode e){
		if(e==null) return false;
		if(e.getType()==ASTType.EXPR_TERNARY){
			TernaryExpr te=(TernaryExpr)e;
			if((te.trueExpr!=null&&te.trueExpr.getType()==ASTType.VALUE_NULL)
			   ||(te.falseExpr!=null&&te.falseExpr.getType()==ASTType.VALUE_NULL)) return true;
			return hasNullBranchTernary(te.trueExpr)||hasNullBranchTernary(te.falseExpr);
		}
		return false;
	}
	/**
	 * 三元里取「非缺失」分支：缺失分支是 null 或 -1（?.length 哨兵）。
	 */
	private static ASTNode pickPresentBranch(TernaryExpr te){
		ASTNode t=te.trueExpr, f=te.falseExpr;
		boolean tNull=(t==null)||t.getType()==ASTType.VALUE_NULL||isMinusOneExpr(t);
		boolean fNull=(f==null)||f.getType()==ASTType.VALUE_NULL||isMinusOneExpr(f);
		if(tNull&&!fNull) return f;
		if(fNull&&!tNull) return t;
		return null;
	}
	/**
	 * 表达式（可嵌套）是否含 null 或 -1（?.length）缺失分支的 ?. 三元。
	 */
	private static boolean containsNullishBranch(ASTNode e){
		if(e==null) return false;
		if(e.getType()==ASTType.EXPR_TERNARY){
			TernaryExpr te=(TernaryExpr)e;
			if(te.safeAccess&&(hasNullBranchTernary(te)||hasMinusOneBranchTernary(te))) return true;
			return containsNullishBranch(te.trueExpr)||containsNullishBranch(te.falseExpr);
		}
		return false;
	}
	/**
	 * `?.length` 的缺失哨兵分支是 -1（parser 降级形态 `x==null ? -1 : x.length`）。
	 */
	private static boolean hasMinusOneBranchTernary(ASTNode e){
		if(e==null||e.getType()!=ASTType.EXPR_TERNARY) return false;
		TernaryExpr te=(TernaryExpr)e;
		ASTNode t=te.trueExpr, f=te.falseExpr;
		return isMinusOneExpr(t)||isMinusOneExpr(f);
	}
	private static boolean isMinusOneExpr(ASTNode n){
		return n instanceof UnaryExpr ue&&"-".equals(ue.op)
			   &&ue.operand instanceof NumberLiteral nl&&"1".equals(nl.value);
	}
	/**
	 * `X || fallback` 是否是**安全拆箱/安全访问 fallback**（不是逻辑或）：
	 * LHS 是 `?.` 链（含 null 分支的三元）或非原始类型（Integer/class/Array/Object）。
	 * 逻辑或的两边是 bool，不满足。
	 */
	public static boolean isSafeUnboxFallback(StdTranslateDict dict,BinaryExpr be){
		if(be==null||!"||".equals(be.op)||be.left==null) return false;
		// ?. 链的缺失分支可能是 null（?.成员/?.[]）或 -1（?.length），两者都算
		// 安全访问 fallback 的左操作数。
		if(containsNullishBranch(be.left)) return true;
		String lt=inferExprType(dict,be.left);
		if(lt==null) return false;
		String n=yzrilyzr.mala.CodeUtil.normalizeTypeName(lt);
		return !CodeUtil.isPrimitiveType(n)&&!"void".equals(n);
	}
	/**
	 * 空数组字面量（含 EarlyLowering 降级后的 `new Array<T>([], 0, false)`）：元素类型未知。
	 */
	private static boolean isEmptyArrayLiteral(ASTNode init){
		if(init==null) return false;
		if(init.getType()==ASTType.LITERAL_ARRAY){
			ArrayLiteral al=(ArrayLiteral)init;
			return al.array==null||al.array.isEmpty();
		}
		if(init.getType()==ASTType.EXPR_NEW){
			NewExpr ne=(NewExpr)init;
			if(ne.args!=null&&ne.args.args!=null&&!ne.args.args.isEmpty()){
				ASTNode first=ne.args.args.get(0);
				return first!=null&&first.getType()==ASTType.LITERAL_ARRAY
					   &&((ArrayLiteral)first).array!=null&&((ArrayLiteral)first).array.isEmpty();
			}
		}
		return false;
	}
	private static String arrayElementOf(String t,StdTranslateDict dict){
		if(t==null) return null;
		if(t.startsWith(dict.req(StdTranslateDict.K_ARRAY_NAME))&&t.endsWith(">")){
			String inner=t.substring(6,t.length()-1);
			return inner.isEmpty()?null:inner;
		}
		if(t.endsWith("[]")){
			String inner=t.substring(0,t.length()-2);
			return inner.isEmpty()?null:inner;
		}
		return null;
	}
	private static boolean isNumericTypeName(String t){
		return switch(normalizeTypeName(t)){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64",
					"float32","float64","char" -> true;
			default -> false;
		};
	}
	/**
	 * 常量窄化放行判定 —— 与 IR 的 B.14 检查**同一口径**（{@code adaptArg} 的
	 * {@code allowConstNarrow} + {@code intConstantFits}）：只有**裸整型字面量**
	 * （IR 里是立即数 {@code #N}）且值落在目标类型范围内才允许。
	 * <ul>
	 *   <li>`var b: int8 = 12;`（int32 → int8，12 在范围内）→ 放行</li>
	 *   <li>`var i: int = 5L;`（int64 → int32，5 在范围内）→ 放行</li>
	 *   <li>`var a: int8 = -12;` → **不放行**（取负不是立即数，IR 同样报 B.14）</li>
	 *   <li>`var f: float32 = 1.5;` → **不放行**（浮点窄化必须 `1.5f` 或显式 cast）</li>
	 * </ul>
	 */
	private static boolean narrowingLiteralFits(ASTNode initExpr,String target){
		if(initExpr==null||initExpr.getType()!=ASTType.LITERAL_NUMBER) return false;
		String lit=((NumberLiteral)initExpr).value;
		if(yzrilyzr.mala.CodeUtil.isFloatLiteral(lit)) return false;
		long v;
		try{
			v=yzrilyzr.mala.CodeUtil.parseLongLiteral(lit);
		}catch(NumberFormatException e){
			return false;
		}
		return longFits(v,target);
	}
	private static boolean longFits(long v,String target){
		return switch(normalizeTypeName(target)){
			case "int8" -> v>=-128&&v<=127;
			case "int16" -> v>=-32768&&v<=32767;
			case "int32" -> v>=Integer.MIN_VALUE&&v<=Integer.MAX_VALUE;
			case "int64" -> true;
			case "uint8" -> v>=0&&v<=255;
			case "uint16" -> v>=0&&v<=65535;
			case "uint32" -> v>=0&&v<=4294967295L;
			case "uint64" -> v>=0;
			case "char" -> v>=0&&v<=65535;
			default -> false;
		};
	}
	/**
	 * 类型名里是否出现模板参数（`fn f<T>(...)` 体内 `var x: T`）：无法静态判定 → 放行。
	 */
	private static boolean mentionsTemplateParam(String typeName,Set<String> tps){
		if(typeName==null||tps==null||tps.isEmpty()) return false;
		for(String p: tps){
			if(p==null||p.isEmpty()) continue;
			int idx=typeName.indexOf(p);
			while(idx>=0){
				int end=idx+p.length();
				boolean leftOk=idx==0||!isIdentChar(typeName.charAt(idx-1));
				boolean rightOk=end>=typeName.length()||!isIdentChar(typeName.charAt(end));
				if(leftOk&&rightOk) return true;
				idx=typeName.indexOf(p,idx+1);
			}
		}
		return false;
	}
	private static boolean isIdentChar(char c){
		return Character.isLetterOrDigit(c)||c=='_';
	}
	/**
	 * 赋值 / 复合赋值运算符（C-55 判定用）。
	 */
	private static boolean isAssignOp(String op){
		if(op==null) return false;
		return switch(op){
			case "=","+=","-=","*=","/=","%=","&=","|=","^=","<<=",">>=" -> true;
			default -> false;
		};
	}
	private static boolean isComparisonOrLogic(String op){
		if(op==null) return false;
		return switch(op){
			case "==","!=","<","<=",">",">=","&&","||" -> true;
			default -> false;
		};
	}
	/**
	 * float32 / float64（含别名 float / double，经 normalizeTypeName）。
	 */
	private static boolean isFloatTypeName(String t){
		if(t==null) return false;
		String n=yzrilyzr.mala.CodeUtil.normalizeTypeName(t);
		return "float32".equals(n)||"float64".equals(n);
	}
	/**
	 * 整数类型名（含 char；不含 bool —— bool 上没有除法）。
	 */
	private static boolean isIntegerTypeName(String t){
		if(t==null) return false;
		return switch(yzrilyzr.mala.CodeUtil.normalizeTypeName(t)){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64","char" -> true;
			default -> false;
		};
	}
	/**
	 * `node` 是否位于 `fs` 所属类型的**构造函数体**内（const 字段的合法初始化路径）。
	 * <p>
	 * 沿 {@code parent} 链往上：先遇到 `ConstructorFuncDecl` 才算构造函数体（析构函数不算，
	 * 普通方法不算，Lambda 里也不算——Lambda 在构造函数体内会被一起认成"在构造函数里"，
	 * 这是有意的放宽：它不可能在构造完成之后才跑出这个字段的第一条 store 之外的语义）；
	 * 再往上第一个类型声明就是"当前类型"，必须与字段声明所在的类型是**同一个 AST 节点**
	 * （按名字比较会撞上不同模块里的同名类型，节点的同一性更准）。
	 */
	private static boolean inDeclaringCtor(ASTNode node,FieldSymbol fs){
		if(node==null||fs==null) return false;
		ASTNode type=null;
		boolean inCtor=false;
		for(ASTNode p=node.parent;p!=null;p=p.parent){
			if(p instanceof ConstructorFuncDecl) inCtor=true;
			else if(p instanceof ClassDecl||p instanceof StructDecl
					||p instanceof InterfaceDecl||p instanceof EnumDecl){
				type=p;
				break;
			}
			else if(p instanceof NiuUuASTRoot) break;
		}
		if(!inCtor||type==null) return false;
		ASTNode owner=enclosingTypeDecl(fs.declaration);
		if(owner!=null) return owner==type;
		// 字段声明节点缺失（跨模块导出的符号）：退化成按名字在本类型里找一遍
		return declaresFieldNamed(type,fs.name);
	}
	/**
	 * 沿 {@code parent} 链找最近的类型声明节点（Class / Struct / Interface / Enum）。
	 */
	private static ASTNode enclosingTypeDecl(ASTNode node){
		if(node==null) return null;
		if(node instanceof ClassDecl||node instanceof StructDecl
		   ||node instanceof InterfaceDecl||node instanceof EnumDecl) return node;
		for(ASTNode p=node.parent;p!=null;p=p.parent){
			if(p instanceof ClassDecl||p instanceof StructDecl
			   ||p instanceof InterfaceDecl||p instanceof EnumDecl) return p;
		}
		return null;
	}
	/**
	 * 该类型声明里是否有名为 {@code name} 的字段（Class/Struct 的 `fields`）。
	 */
	private static boolean declaresFieldNamed(ASTNode type,String name){
		if(name==null) return false;
		List<ValueDeclStatement> decls=new ArrayList<>();
		if(type instanceof ClassDecl c) decls.addAll(c.fields);
		else if(type instanceof StructDecl s){
			for(ASTNode f: s.fields) if(f instanceof ValueDeclStatement v) decls.add(v);
		}
		for(ValueDeclStatement vd: decls){
			for(ValueDeclarator d: vd.values){
				if(d.name!=null&&name.equals(d.name.value)) return true;
			}
		}
		return false;
	}
	/**
	 * 赋值目标是不是**本类的 const 实例字段**：`f = ..`（裸名，符号表已绑成 FieldSymbol）
	 * 或 `this.f = ..`（成员访问，接收者是 this）。
	 * <p>
	 * 裸名必须靠 {@code resolvedSymbol} 认：构造函数里 `f = ..` 的同名形参 / 局部变量
	 * 会挡住字段，按名字比较会误判成"字段已初始化"。
	 */
	private static String constFieldTarget(ASTNode target,Map<String,Boolean> constFields){
		if(target==null) return null;
		if(target.getType()==ASTType.IDENTIFIER){
			Identifier id=(Identifier)target;
			if(id.resolvedSymbol instanceof FieldSymbol fs&&fs.name!=null
			   &&constFields.containsKey(fs.name)) return fs.name;
			return null;
		}
		if(target instanceof MemberAccessExpr ma){
			if(!(ma.object instanceof ThisValue)||ma.member==null) return null;
			String n=ma.member.value;
			return n!=null&&constFields.containsKey(n)?n:null;
		}
		return null;
	}
	/**
	 * 本类的实例 const 字段：名字 → 是否在字段声明处带了初始化器。
	 */
	private static Map<String,Boolean> constInstanceFields(TypeSymbol owner){
		Map<String,Boolean> out=new LinkedHashMap<>();
		if(owner==null) return out;
		for(FieldSymbol fs: owner.fields.values()){
			if(fs==null||!fs.isConst) continue;
			out.put(fs.name,fs.declaration instanceof ValueDeclarator vd&&vd.initializer!=null);
		}
		return out;
	}
	/**
	 * 报错文案里的构造函数签名（`Name(a, b)`）。
	 */
	private static String ctorParamList(ConstructorFuncDecl cd){
		StringBuilder sb=new StringBuilder();
		sb.append(cd!=null&&cd.name!=null?cd.name.value:"<构造>");
		sb.append('(');
		if(cd!=null&&cd.arguments!=null){
			for(int i=0;i<cd.arguments.params.size();i++){
				Parameter p=cd.arguments.params.get(i);
				if(i>0) sb.append(", ");
				sb.append(p!=null&&p.name!=null?p.name.value:"?");
			}
		}
		return sb.append(')').toString();
	}
	private static String constructorSig(TypeSymbol ts,FunctionSymbol c){
		StringBuilder sb=new StringBuilder();
		sb.append(ts.simpleName!=null?ts.simpleName:ts.name).append("(");
		for(int i=0;i<c.params.size();i++){
			if(i>0) sb.append(", ");
			sb.append(c.params.get(i).typeName);
		}
		return sb.append(")").toString();
	}
	private static boolean ctorArityOk(FunctionSymbol c,int argc){
		int required=0;
		int va=c.varArgIndex();
		for(int i=0;i<c.params.size();i++){
			if(i==va) continue;                  // 变长形参不要求实参（空数组）
			if(!c.params.get(i).hasDefault) required++;
		}
		// 变长形参：实参个数没有上限
		return argc>=required&&(va>=0||argc<=c.params.size());
	}
	/**
	 * 字面量实参类型不可靠（`new String("x", UTF8)` 的 byte* 形参）→ 不参与类型判定
	 */
	private static boolean isLiteralCtorArg(ASTNode a){
		if(a==null) return true;
		return switch(a.getType()){
			case LITERAL_STRING,LITERAL_TEMPLATE_STRING,LITERAL_NUMBER,LITERAL_BOOL,LITERAL_CHAR,
					VALUE_NULL,LITERAL_ARRAY -> true;
			default -> false;
		};
	}
	/**
	 * 方法名 + 参数类型相同即视为同一方法（返回类型不参与：mala 重载按参数）。
	 */
	private static boolean sameSignature(FunctionSymbol a,FunctionSymbol b){
		if(a.originalName==null||!a.originalName.equals(b.originalName)) return false;
		if(a.params.size()!=b.params.size()) return false;
		for(int i=0;i<a.params.size();i++){
			String ta=yzrilyzr.mala.CodeUtil.normalizeTypeName(a.params.get(i).typeName);
			String tb=yzrilyzr.mala.CodeUtil.normalizeTypeName(b.params.get(i).typeName);
			if(!ta.equals(tb)) return false;
		}
		return true;
	}
	// ============================================================
	// 顶层符号跨文件可见性校验
	// ============================================================
	/**
	 * 接口方法的三种合法形态（用户口径，对应 malabehavior「面向对象 class」L560-561）：
	 * <ul>
	 *   <li><b>纯虚</b>：<code>virtual fn f();</code> —— 带 {@code virtual} 且<b>没有方法体</b>；
	 *       实现类<b>必须</b>实现，实现时必须写 {@code override}；</li>
	 *   <li><b>默认虚</b>：<code>virtual fn f(){...}</code> —— 带 {@code virtual} 且<b>有方法体</b>
	 *       （空体也算，只是什么都不做）；实现类<b>可选</b>覆盖，覆盖时写 {@code override}；</li>
	 *   <li><b>普通 final</b>：<code>fn f(){...}</code> —— <b>不带</b> {@code virtual} 且有方法体；
	 *       实现类<b>不可</b>覆盖。</li>
	 * </ul>
	 * 其余组合（不带 virtual 又没有方法体）不具备任何语义，由
	 * {@link #validateInterfaceMethodForms()} 直接报错，不允许静默归类为纯虚。
	 */
	private static boolean isPureVirtualMethod(FunctionDecl fd){
		return fd!=null&&fd.code==null;
	}
	private static boolean isDefaultMethod(FunctionDecl fd){
		return fd!=null&&fd.code!=null&&ASTUtil.hasModifierFlag(fd,"virtual");
	}
	/**
	 * 接口方法无方法体 = 纯虚（必须实现）；有方法体 + virtual = 默认实现（可不实现）。
	 */
	private static boolean isPureVirtual(FunctionSymbol m){
		ASTNode d=m.declaration;
		return d instanceof FunctionDecl fd&&isPureVirtualMethod(fd);
	}
	/**
	 * 当前类型自己有没有「同签名 + override」的声明（有就不算静默合并）。
	 */
	private static boolean declaresOverride(TypeSymbol type,String key){
		for(FunctionSymbol m: type.methods.values()){
			if(!signatureKey(m).equals(key)) continue;
			FunctionDecl fd=methodDecl(m);
			if(ASTUtil.hasModifierFlag(fd,"override")) return true;
		}
		return false;
	}
	/**
	 * 方法是不是这个类型**自己**声明的（不是从父类型继承/复制的符号）。
	 */
	private static boolean isDeclaredIn(TypeSymbol type,FunctionSymbol m){
		if(type==null||m==null||m.ownerType==null) return false;
		String owner=stripGenerics(m.ownerType);
		if(type.name!=null&&type.name.equals(owner)) return true;
		String rt=type.runtimeName();
		return rt!=null&&rt.equals(m.ownerType);
	}
	/**
	 * 方法名 + 参数类型（规范化后）作为签名键。
	 */
	private static String signatureKey(FunctionSymbol m){
		StringBuilder sb=new StringBuilder(m.originalName==null?"?":m.originalName);
		sb.append('(');
		for(int i=0;i<m.params.size();i++){
			if(i>0) sb.append(',');
			sb.append(yzrilyzr.mala.CodeUtil.normalizeTypeName(m.params.get(i).typeName));
		}
		sb.append(')');
		return sb.toString();
	}
	/**
	 * FunctionSymbol → 声明节点（只有函数声明才有 modifiers）。
	 */
	private static FunctionDecl methodDecl(FunctionSymbol f){
		if(f==null) return null;
		ASTNode d=f.declaration;
		return d instanceof FunctionDecl fd?fd:null;
	}
	// ============================================================
	// 构造函数初始值列表校验（C-42）
	// ============================================================
	/**
	 * 报错；{@code MALA_OVERRIDE_SCAN=1} 时只打印不抛出（批量清理用）。
	 */
	private static void scanOrError(String msg,ASTNode node){
		if(System.getenv("MALA_OVERRIDE_SCAN")!=null){
			System.err.println("[override] "+msg);
			return;
		}
		error(msg,node);
	}
	/**
	 * auto 推断类型回填：把 [] * & 后缀拆到 TypeInfo 的对应标志位。
	 */
	private static void applyInferredType(TypeInfo ti,String inferred){
		if(ti==null||inferred==null) return;
		String s=normalizeTypeName(inferred);
		boolean isArr=false, isPtr=false, isRef=false;
		int depth=0;
		while(s.endsWith("[]")){
			isArr=true;
			s=s.substring(0,s.length()-2);
		}
		while(s.endsWith("*")){
			isPtr=true;
			depth++;
			s=s.substring(0,s.length()-1);
		}
		while(s.endsWith("&")){
			isRef=true;
			s=s.substring(0,s.length()-1);
		}
		// 泛型实参必须拆进 templateTypeName（name 只留裸名）——否则
		// `var it = list.iterator()` 推成 name="Iterator<int>"、tpl 空，
		// 后续 `it.next(): E` 按 receiver 代入时查不到 "Iterator<int>" 的模板参数。
		TypeInfo parsed=parseTypeString(s);
		ti.name=parsed!=null?parsed.name:new Identifier(s);
		if(parsed!=null&&parsed.templateTypeName!=null&&!parsed.templateTypeName.isEmpty())
			ti.templateTypeName=new ArrayList<>(parsed.templateTypeName);
		if(isArr) ti.isArr=true;
		if(isPtr){
			ti.isRawPtr=true;
			ti.ptrDepth=depth;
		}
		if(isRef) ti.isRefer=true;
	}
	private String stdArray(){return symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);}
	/**
	 * 把编译器内部残留的 HardEncoded 代号翻译成字典真实类型名；非代号原样返回。
	 */
	private String normStd(String t){
		if(t==null) return null;
		// 双重编码 Array<Object> 的各种残留形态 → 字典 array<obj>
		if(t.contains("HardEncoded")&&t.endsWith(">")){
			String inner=t.substring(t.indexOf('<')+1,t.length()-1);
			if(inner.contains("HardEncoded")||"null".equals(inner)) return CodeUtil.arrayOf(symbolTable.stdDict,
																							dict.req(StdTranslateDict.K_OBJECT_NAME));
			return stdArray()+"<"+normStd(inner)+">";
		}
		if(t.startsWith("JSONHardEncoded")) return "JSON"+dict.req(StdTranslateDict.K_OBJECT_NAME);
		if(t.startsWith("HardEncoded")) return dict.req(StdTranslateDict.K_OBJECT_NAME);
		return t;
	}
	public void analyze(){
		validateTopLevelVisibility();
		validateTypeReferences();
		validateConstructorCalls();
		validateConstructorInitializers();
		validateDefaultParameters();
		validateVarArgParameters();
		validateStackArrayElements();
		validateReturnPaths();
		validateClassHierarchy();
		validateClassMethodBodies();
		validateOperatorDeclarations();
		validateInterfaceMethodForms();
		validateInterfaceImplementation();
		validateOverrideModifiers();
		validateMissingOverride();
		validateInterfaceDefaults();
		validateFinallyControlFlow();
		// Pass A：第一轮 auto 推导（只处理 new / 字面量这类能立即推的）
		inferAutoTypes();
		// Pass A.5：补绑「隐式 this 的裸方法名调用」（接口默认方法里 `getWidth()`）——
		//   S1 绑定时父接口继承链可能尚未建立，这里继承链已齐备，按类型逐一补绑。
		bindBareMethodCalls();
		// Pass B：解析所有 MemberAccessExpr（a.x / a.foo()）。嵌套方法链
		// （`a.b().c().d()` 模板字符串 lowering / Java 风格手写链）从外到内解析，
		// 一轮只够解一层（外层 resolve 时内层还没绑定），多轮循环直到链解完
		// （上限 8 轮覆盖实际链深；稳定后最终轮兜底报错）。
		for(int i=0;i<8;i++){
			resolveMemberAccess();
		}
		// Pass C：第二轮 auto 推导（现在 a.x 已解析，可以推 var b = a.x）
		inferAutoTypes();
		// 最终轮：成员访问解析（#12——以前"等下一轮"实际没有下一轮，解析不出最终
		// 在 IR 静默降级成 0；现在两轮 auto 后仍解析不出 → 编译错误）
		resolveMemberAccess(true);
		// Pass D：item 10 实例方法 const 性推断（不改 this 的为 const；mutable 字段不算在 const 内）
		inferMethodConstness();
		// #13：显式 const 方法（规范「const 修饰成员方法代表承诺不修改本对象状态」）若修改
		// 非 mutable 字段 → 编译错误。推断 const（无显式声明）是动态的，不校验。
		validateExplicitConst();
		validateConstUsage();
		// #14：局部引用变量 definite assignment（规范 275 行：局部引用变量若被后续使用，
		// 必须有一条路径初始化；malabehavior「面向对象 class」"局部引用的变量如果被后续使用，
		// 必须有一条路径进行初始化（和 java 一样）"）
		checkDefiniteAssignment();
		// C-47：`var x: T = expr;` 的初始化器类型必须能赋给 T（放最后：identifier /
		// 成员访问的 resolvedSymbol、resolvedType 都已有值，inferExprType 才推得出来）
		validateVariableInitializers();
		// return 表达式类型必须能赋给函数的声明返回类型（模板本体延迟到实例化）。
		validateReturnTypes();
		// 不写返回类型默认 void：只允纯 return;（顶层 S1 已覆盖，这里补成员方法/构造/析构）。
		validateVoidReturnStatements();
		// C-177：借用（T&）与引用（T）规则。放最后：依赖成员访问/auto 推断已回填符号。
		// 三条规则：①借用返回不能逃逸（return new/call 临时）；②赋值方向矩阵；
		// ③传参方向矩阵（借用实参不能传给引用形参）。
		validateBorrowRules();
		// 安全访问链 `?.`：接收者必须是可为 null 的类型（class 对象 / 原始指针）
		validateSafeAccessReceivers();
		// C-55：浮点上下文里的整数除法一律编译报错（不做隐式浮点转换）。
		// 依赖同 C-47：inferExprType 此时已能推出各操作数类型
		validateFloatContextIntDivision();
		// C-50：const 只能初始化一次，后续赋值/复合赋值/自增自减一律报错
		validateConstAssignment();
		// C-53：const 字段必须初始化（每个构造函数的每条路径都赋值一次，或字段级初始化器）
		validateConstFieldInitialization();
		// 静态方法 / 顶层函数没有 this：不得访问实例字段、实例方法或用 this
		validateStaticMemberAccess();
	}
	// ============================================================
	// C-177：借用（T&）与引用（T）规则 —— S2，早于单态化与 ARC lowering
	//   规则矩阵（用户 2026-11-19 修正；malabehavior.md「借用与引用与原始指针」）：
	//     赋值：借用←借用 OK / 引用←引用 OK /  borrow→非借用 OK（读取借用值并拷贝）
	//           value borrow→value = 拷贝值；object borrow→ref = retain
	//           引用←借用 FAIL 已撤销；仅保留 借用←引用 FAIL（可悬垂）
	//     传参：借用→借用 OK / 引用→引用 OK / 引用→借用 OK / 借用→引用 OK（同上拷贝/retain）
	//     借用返回(T&)只能 return 有持有者的 lvalue(this/成员)，不能 return 临时(new/call)
	//   只在**对象引用类型**上生效：值类型借用（int& 等 operator[]/指针语义）维持
	//   既有 autoRefType 机制，不受影响（避免误伤 std StringBuilder.append 链）。
	//   fail-open：拿不到符号/类型一律放行，宁可漏报不可误报。
	// ============================================================
	/**
	 * 规范 struct/class 第 223/281 行："实例方法可以修改自身（非const），也可以不修改自身（const），
	 * 编译期推断，mutable 的字段不算在 const 内"。
	 * <p>
	 * 判定"修改自身"（**保守**：拿不准就判成非 const，免得以后做 const 校验时误报）：
	 * <ol>
	 *   <li>给 this 的非 mutable 实例字段赋值 / 复合赋值 / 自增自减（`x = ..`、`this.x += ..`、`x++`）</li>
	 *   <li>给 this 的**值类型**字段的成员赋值（`this.s.x = 1`，s 是 struct/enum/数值 —— 值语义，
	 *       确实改了 this）；引用类型字段（class/Array/String）不算，改的是被指向的对象</li>
	 *   <li>把 this 当实参传出去（`f(this)`、`o.m(this)`，被调用方可能改）</li>
	 *   <li>调用 this 上的非 const 方法（不动点迭代到收敛，覆盖间接修改）</li>
	 * </ol>
	 */
	private void inferMethodConstness(){
		// 用户裁定：方法 const 性**只认显式 `const fn` 声明**，不做不动点推断
		// （推断太复杂）。显式声明是承诺，由 validateExplicitConst 校验并沿调用链传播
		// （const 方法调非 const 方法 → 编译错误）；未声明的一律视为可修改。
		for(TypeSymbol t: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(t.declaration);
			for(FunctionSymbol m: t.methods.values()){
				boolean isCtorOrDtor="<init>".equals(m.originalName)||"<destroy>".equals(
						m.originalName);
				m.isConstMethod=!isCtorOrDtor&&m.isExplicitConst;
			}
		}
	}
	private boolean modifiesThis(FunctionSymbol m,TypeSymbol owner){
		boolean[] hit={false};
		walkAST(m.declaration,n->{
			if(!hit[0]&&modifiesThisNode(n,owner)) hit[0]=true;
		});
		return hit[0];
	}
	/**
	 * #13：显式 const 方法校验。规范（const & mutable 节）："const 修饰成员方法代表该方法承诺
	 * 不修改本对象状态。需要修改的字段用 mutable 修饰"。在 const 方法里写非 mutable 实例字段
	 * （直接赋值 / 复合赋值 / 自增自减 / 改值类型字段成员 / 调非 const 方法 / 把 this 传出去）
	 * 一律编译错误 —— 与推断共用一个 modifiesThisNode 判定。
	 */
	private void validateExplicitConst(){
		for(TypeSymbol t: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(t.declaration);
			for(FunctionSymbol m: t.methods.values()){
				if(!m.isExplicitConst||m.isStatic||m.declaration==null) continue;
				if(modifiesThis(m,t)){
					error("const 方法 "+t.name+"."+m.originalName
						  +" 修改了非 mutable 字段（const 承诺不修改本对象状态，需要修改的字段用 mutable 修饰）",
						  m.declaration);
				}
			}
		}
	}
	/**
	 * const 用法的三项编译期检查（malabehavior「const 不可变修饰 & mutable 可变修饰」）：
	 * <ol>
	 *   <li>显式 const 方法不能返回非 const 借用/指针（返回 const T&/const T* 合法）；</li>
	 *   <li>对 const 类型接收者只能调用 const 成员方法；</li>
	 *   <li>不能通过 const 类型接收者写实例字段（含复合赋值 / ++ --）。</li>
	 * </ol>
	 */
	private void validateConstUsage(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				// (0a) 立即数（基本类型）不带读写属性：`var a: const int = 7` 编译错误
				if(node instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator vd
				   &&vd.type!=null&&vd.type.isConst()
				   &&yzrilyzr.mala.CodeUtil.isPrimitiveType(
						yzrilyzr.mala.CodeUtil.typeNameOf(dict,vd.type))){
					error("立即数不含读写属性，不能用 const 修饰基本类型（"
						  +yzrilyzr.mala.CodeUtil.typeNameOf(dict,vd.type)+"）",vd);
				}
				// (0b) const 借用不能绑定到非 const 借用/指针变量
				if(node instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator vd2
				   &&vd2.type!=null&&(vd2.type.isRefer||vd2.type.isRawPtr)
				   &&!vd2.type.isConst()
				   &&vd2.initializer instanceof yzrilyzr.niuuu.parser.nodes.FunctionCall icall
				   &&icall.callee instanceof yzrilyzr.niuuu.parser.nodes.MemberAccessExpr ima
				   &&ima.member!=null
				   &&ima.member.resolvedSymbol instanceof FunctionSymbol ifs
				   &&ifs.declaration instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl ifd
				   &&ifd.returnType!=null&&ifd.returnType.isConst()){
					error("const 借用/指针不能绑定到非 const 类型（"+vd2.name.value+"）",vd2);
				}
				// (1) const 方法返回借用校验
				if(node instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl fd
				   &&yzrilyzr.niuuu.parser.ASTUtil.hasModifier(fd.modifiers,"const")
				   &&fd.returnType!=null
				   &&(fd.returnType.isRefer||fd.returnType.isRawPtr)
				   &&!fd.returnType.isConst()){
					error("const 方法不能返回非 const 借用/指针（需写成 const "
						  +"T& / const T*）；方法 "+fd.name.value,fd);
				}
				// (2) const 接收者调用非 const 方法
				if(node instanceof yzrilyzr.niuuu.parser.nodes.FunctionCall fc
				   &&fc.callee instanceof yzrilyzr.niuuu.parser.nodes.MemberAccessExpr ma
				   &&ma.member!=null&&isConstReceiver(ma.object)){
					Symbol direct=ma.member.resolvedSymbol;
					if(direct instanceof FunctionSymbol f&&!f.isStatic&&!f.isConstMethod){
						error("const 类型接收者只能调用 const 成员方法（"
							  +ma.member.value+"）",node);
					}
				}
				// (3) const 接收者字段写入
				if(node instanceof yzrilyzr.niuuu.parser.nodes.BinaryExpr be
				   &&be.op!=null
				   &&("=".equals(be.op)||isCompoundAssignOp(be.op))
				   &&be.left instanceof yzrilyzr.niuuu.parser.nodes.MemberAccessExpr ma
				   &&isConstReceiver(ma.object)){
					error("不能通过 const 类型接收者写字段（"+ma.member.value+"）",node);
				}
			});
		}
	}
	/**
	 * 接收者表达式是否是「类型级 const」的变量/形参。
	 */
	private boolean isConstReceiver(ASTNode obj){
		if(obj==null) return false;
		if(obj instanceof yzrilyzr.niuuu.parser.nodes.Identifier id)
			return isConstTypedVar(id.resolvedSymbol);
		return false;
	}
	/**
	 * 变量/形参的**类型级** const（`var x: const T` / `const x: const T`）。
	 */
	private boolean isConstTypedVar(Symbol sym){
		if(!(sym instanceof VariableSymbol vs)) return false;
		if(vs.declaration instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator vd)
			return vd.type!=null&&vd.type.isConst()&&!isConstPointerType(vd.type);
		if(vs.declaration instanceof yzrilyzr.niuuu.parser.nodes.Parameter p){
			return p.type!=null&&p.type.isConst()&&!isConstPointerType(p.type);
		}
		return false;
	}
	private void checkDefiniteAssignment(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			DefState topSt=new DefState(null);
			for(ASTNode n: ast.nodes){
				if(n==null) continue;
				switch(n.getType()){
					case FUNC_DECL -> daBody((FunctionDecl)n);
					case CLASS_DECL -> daClassMethods((ClassDecl)n);
					case STRUCT_DECL -> daStructMethods((StructDecl)n);
					case INTERFACE_DECL -> daInterfaceMethods((InterfaceDecl)n);
					default ->
						// 顶层语句（进 _module_load_，顺序执行）
							daStmt(n,topSt);
				}
			}
		}
	}
	private void daBody(FunctionDecl fd){
		if(fd==null||fd.code==null) return;
		DefState st=new DefState(null);
		// 参数必有值（调用方提供）；this 已初始化，都不注册，不会误报。
		for(ASTNode c: fd.code.nodes) daStmt(c,st);
	}
	private void daClassMethods(ClassDecl d){
		if(d==null) return;
		for(FunctionDecl m: d.methods) daBody(m);
		for(ConstructorFuncDecl c: d.constructors) daCtorBody(c);
		if(d.destructor!=null) daBodyNodes(d.destructor.code);
	}
	private void daStructMethods(StructDecl d){
		if(d==null) return;
		for(FunctionDecl m: d.methods) daBody(m);
		for(ConstructorFuncDecl c: d.constructors) daCtorBody(c);
		if(d.destructor!=null) daBodyNodes(d.destructor.code);
	}
	private void daInterfaceMethods(InterfaceDecl d){
		if(d==null) return;
		for(FunctionDecl m: d.methods) daBody(m);
	}
	private void daCtorBody(ConstructorFuncDecl c){
		if(c==null||c.code==null) return;
		DefState st=new DefState(null);
		for(ASTNode n: c.code.nodes) daStmt(n,st);
	}
	private void daBodyNodes(CodeBlock code){
		if(code==null) return;
		DefState st=new DefState(null);
		for(ASTNode n: code.nodes) daStmt(n,st);
	}
	private void daStmt(ASTNode n,DefState st){
		if(n==null) return;
		switch(n.getType()){
			case BLOCK -> {
				// BLOCK 无条件顺序执行：内层声明的变量块结束出作用域，
				// 外层变量的修改必须传播回 st（Java definite assignment 语义）。
				DefState inner=new DefState(st);
				for(ASTNode c: ((CodeBlock)n).nodes) daStmt(c,inner);
				for(Map.Entry<VariableSymbol,Boolean> e: inner.vars.entrySet()){
					VariableSymbol v=e.getKey();
					if(st.get(v)!=null) st.set(v,e.getValue());
				}
			}
			case VAR_STMT -> {
				ValueDeclStatement vd=(ValueDeclStatement)n;
				for(ValueDeclarator v: vd.values){
					if(v.initializer!=null) daExpr(v.initializer,st);
					VariableSymbol vs=localVarOf(v.name);
					if(vs==null) continue;
					if(v.initializer!=null){
						st.set(vs,true);
					}
					else{
						String tn=vs.typeName;
						if(tn==null||"auto".equals(tn)){
							if(v.type!=null&&v.type.name!=null) tn=v.type.name.value;
						}
						st.set(vs,!isRefTypeName(tn));
					}
				}
			}
			case IF_STMT -> {
				IfStatement s=(IfStatement)n;
				daExpr(s.condition,st);
				DefState thenSt=st.copy();
				daStmt(s.thenPart,thenSt);
				if(s.elsePart!=null){
					DefState elseSt=st.copy();
					daStmt(s.elsePart,elseSt);
					thenSt.mergeAnd(elseSt);
					st.become(thenSt);
				}
				else{
					// 无 else：false 路径保持分支前状态 → 合并 AND
					thenSt.mergeAnd(st);
					st.become(thenSt);
				}
			}
			case WHILE_STMT -> {
				WhileStatement s=(WhileStatement)n;
				daExpr(s.condition,st);
				// 循环体可能 0 次执行：体内修改不传播到循环后；体内读仍要检查
				DefState bodySt=st.copy();
				daStmt(s.body,bodySt);
			}
			case FOR_STMT -> {
				ForStatement s=(ForStatement)n;
				if(s.initializer!=null) daStmt(s.initializer,st);
				if(s.condition!=null) daExpr(s.condition,st);
				DefState bodySt=st.copy();
				daStmt(s.body,bodySt);
				if(s.increment!=null) daExpr(s.increment,bodySt);
				// 循环后 = 初始化器 + 条件后状态
			}
			case TRY_STMT -> {
				TryStatement s=(TryStatement)n;
				DefState tryAfter=st.copy();
				for(ASTNode c: s.tryBlock.nodes) daStmt(c,tryAfter);
				if(!s.catchCauses.isEmpty()){
					DefState merged=st.copy();
					for(CatchCause cc: s.catchCauses){
						DefState cs=st.copy();
						for(Parameter p: cc.args.params){
							VariableSymbol cv=localVarOf(p.name);
							if(cv!=null) cs.set(cv,true);   // catch 参数必有值
						}
						for(ASTNode c: cc.block.nodes) daStmt(c,cs);
						merged.mergeAnd(cs);
					}
					merged.mergeAnd(tryAfter);   // try 正常完成路径也要 AND
					st.become(merged);
				}
				else{
					st.become(tryAfter);
				}
				if(s.finallyBlock!=null){
					for(ASTNode c: s.finallyBlock.nodes) daStmt(c,st);
				}
			}
			default ->
				// RETURN / THROW / DELETE / BREAK / CONTINUE / GOTO / 表达式语句
					daExpr(n,st);
		}
	}
	private void daExpr(ASTNode n,DefState st){
		if(n==null) return;
		switch(n.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)n;
				VariableSymbol vs=localVarOf(id);
				if(vs!=null){
					Boolean b=st.get(vs);
					if(b!=null&&!b){
						error("局部引用变量 '"+id.value+"' 未被初始化就使用"
							  +"（malabehavior：局部引用的变量如果被后续使用，必须有一条路径进行初始化）",id);
					}
				}
				return;
			}
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)n;
				if(be.op!=null&&be.op.equals("=")&&be.left!=null
				   &&be.left.getType()==ASTType.IDENTIFIER){
					// 赋值左侧不算读；先算右值（右值里的读要检查）
					daExpr(be.right,st);
					VariableSymbol vs=localVarOf((Identifier)be.left);
					if(vs!=null&&st.get(vs)!=null) st.set(vs,true);
					return;
				}
				daExpr(be.left,st);
				daExpr(be.right,st);
				// 复合赋值：读 + 写（读已检查，写置 true）
				if(be.op!=null&&be.op.endsWith("=")&&!"==".equals(be.op)&&!"!=".equals(be.op)
				   &&be.left!=null&&be.left.getType()==ASTType.IDENTIFIER){
					VariableSymbol vs=localVarOf((Identifier)be.left);
					if(vs!=null&&st.get(vs)!=null) st.set(vs,true);
				}
				return;
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)n;
				daExpr(ue.operand,st);
				if(("++".equals(ue.op)||"--".equals(ue.op))&&ue.operand!=null
				   &&ue.operand.getType()==ASTType.IDENTIFIER){
					VariableSymbol vs=localVarOf((Identifier)ue.operand);
					if(vs!=null&&st.get(vs)!=null) st.set(vs,true);
				}
				return;
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)n;
				daExpr(te.condition,st);
				DefState t=st.copy();
				daExpr(te.trueExpr,t);
				DefState f=st.copy();
				daExpr(te.falseExpr,f);
				t.mergeAnd(f);
				st.become(t);
				return;
			}
			default:
				for(ASTNode c: n.getChildren()) daExpr(c,st);
		}
	}
	/**
	 * 取 Identifier 解析到的局部变量符号（null = 非变量 / 全局 / 未绑定）。
	 */
	private VariableSymbol localVarOf(Identifier id){
		if(id==null||!(id.resolvedSymbol instanceof VariableSymbol)) return null;
		VariableSymbol vs=(VariableSymbol)id.resolvedSymbol;
		// definite assignment 只管**局部**引用变量。全局变量声明时已由模块加载
		// 初始化（引用类型默认为 null），不参与“必须有一条路径初始化”的检查。
		// 用声明节点归属判断，而不是按名字查表（跨文件私有类型可能同名）。
		ASTNode decl=vs.declaration;
		for(ASTNode p=decl;p!=null;p=p.parent){
			if(p instanceof NiuUuASTRoot||p instanceof ClassDecl
			   ||p instanceof StructDecl||p instanceof InterfaceDecl) return null;
		}
		if(symbolTable!=null&&symbolTable.getAllGlobals().contains(vs)) return null;
		return vs;
	}
	/**
	 * 调用表达式的**引用返回**类型（带 `&`），非引用返回返回 null。
	 * <p>
	 * 只给 auto 变量声明用：{@link #inferExprType} 对 `T&` 返回一律 deref（右值语义），
	 * 表达里拿不到 `&`，于是 `var p = at(a,i)`（at 返回 int&）会被当成普通 int，
	 * IR 阶段的 `*p` / `++p` 全部失效。这里按符号声明的返回类型取原始形态，
	 * 由 AutoTypeInferenceVisitor 记到 {@code ValueDeclarator.autoRefType} 上。
	 */
	private String refReturnTypeOfCall(ASTNode expr){
		if(expr==null||expr.getType()!=ASTType.FUNC_CALL) return null;
		FunctionCall fc=(FunctionCall)expr;
		FunctionSymbol fs=null;
		if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f) fs=f;
		else if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null
				&&ma.member.resolvedSymbol instanceof FunctionSymbol f) fs=f;
		if(fs==null) return null;
		// 声明 AST 上 isRefer 才是权威（占位符号的 returnType 常被初始化成 void）
		ASTNode decl=fs.declaration;
		if(decl!=null&&decl.getType()==ASTType.FUNC_DECL){
			FunctionDecl fd=(FunctionDecl)decl;
			if(fd.returnType!=null&&fd.returnType.isRefer&&fd.returnType.name!=null
			   &&fd.returnType.name.value!=null){
				return normalizeTypeName(fd.returnType.name.value)+"&";
			}
			return null;
		}
		return fs.returnType!=null&&fs.returnType.endsWith("&")?fs.returnType:null;
	}
	/**
	 * 是否引用类型（需 definite 检查）：class / 接口 / Object / Array / String 等；
	 * struct / 枚举（按值类型）/ 数值 / 指针不算。
	 */
	private boolean isRefTypeName(String typeName){
		if(typeName==null) return true;
		if(typeName.endsWith("&")) typeName=typeName.substring(0,typeName.length()-1);
		if(typeName.startsWith("(")) return false;    // 函数指针类型
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(typeName))) return false;
		// 统一到 TypeTraits.resolve（接跨源兜底）；未登记类型仍沿用原宽松语义返回 true。
		TypeSymbol ts=TypeTraits.resolve(symbolTable,stripGenerics(typeName));
		if(ts!=null){
			if(ts.isStruct) return false;
			if(ts.isEnum) return !yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(
					ts.enumValueType));
		}
		return !"void".equals(typeName);
	}
	private boolean modifiesThisNode(ASTNode n,TypeSymbol owner){
		if(n.getType()==ASTType.EXPR_BINARY){
			BinaryExpr be=(BinaryExpr)n;
			if(be.op!=null&&("=".equals(be.op)||isCompoundAssignOp(be.op))&&writesThis(be.left,
																					   owner)){
				return true;
			}
		}
		if(n.getType()==ASTType.EXPR_UNARY){
			UnaryExpr ue=(UnaryExpr)n;
			if(("++".equals(ue.op)||"--".equals(ue.op))&&writesThis(ue.operand,owner)) return true;
		}
		if(n.getType()==ASTType.FUNC_CALL){
			assert n instanceof FunctionCall;
			FunctionCall fc=(FunctionCall)n;
			if(fc.args!=null){
				for(ASTNode a: fc.args.args){
					if(isThisExpr(a)) return true;         // 把 this 传出去
				}
			}
			if(fc.callee!=null&&fc.callee.getType()==ASTType.MEMBER_ACCESS){
				MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
				if(isThisExpr(ma.object)){
					String mn=ma.member!=null?ma.member.value:null;
					if(isNonConstInstanceMethod(ma.member!=null?ma.member.resolvedSymbol:null))
						return true;
					// S2 阶段符号可能还没回填 → 按名字在所属类型里找
					if(isNonConstInstanceMethod(findInstanceMethodByName(owner,mn))) return true;
				}
			}
			if(fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER){
				Identifier id=(Identifier)fc.callee;
				if(isNonConstInstanceMethod(id.resolvedSymbol)) return true;
				return isNonConstInstanceMethod(findInstanceMethodByName(owner,id.value));
			}
		}
		return false;
	}
	private boolean isNonConstInstanceMethod(Symbol s){
		if(!(s instanceof FunctionSymbol)) return false;
		FunctionSymbol f=(FunctionSymbol)s;
		return !f.isStatic&&!f.isConstMethod;
	}
	/**
	 * 裸调用（同类方法直接调用 `bump()`）在 S2 阶段可能还没回填符号 → 按原始名找
	 */
	private FunctionSymbol findInstanceMethodByName(TypeSymbol owner,String name){
		if(owner==null||name==null) return null;
		for(FunctionSymbol f: owner.methods.values()){
			if(name.equals(f.originalName)) return f;
		}
		return null;
	}
	private boolean writesThis(ASTNode target,TypeSymbol owner){
		if(target==null) return false;
		if(target.getType()==ASTType.IDENTIFIER){
			// 裸字段名；解析到局部变量/参数的不算
			if(((Identifier)target).resolvedSymbol instanceof VariableSymbol) return false;
			return isNonMutableInstanceField(owner,((Identifier)target).value);
		}
		if(target.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)target;
			if(isThisExpr(ma.object)){
				return isNonMutableInstanceField(owner,ma.member!=null?ma.member.value:null);
			}
			// this.s.x = 1（s 是 this 的值类型字段）
			if(ma.object!=null&&ma.object.getType()==ASTType.MEMBER_ACCESS){
				MemberAccessExpr inner=(MemberAccessExpr)ma.object;
				if(isThisExpr(inner.object)){
					FieldSymbol f=owner.fields.get(inner.member!=null?inner.member.value:null);
					return f!=null&&!f.isMutable&&isValueTypeField(f.typeName);
				}
			}
		}
		return false;
	}
	private boolean isNonMutableInstanceField(TypeSymbol owner,String name){
		if(name==null||owner==null) return false;
		FieldSymbol f=owner.fields.get(name);
		return f!=null&&!f.isMutable;
	}
	/**
	 * 值语义字段：struct / enum / 基本数值类型（改它的成员等于改 this）。
	 * 引用类型（class / Array&lt;T&gt; / String / T*）不算。
	 */
	private boolean isValueTypeField(String tn){
		if(tn==null) return false;
		TypeSymbol t=symbolTable.getType(normalizeTypeName(tn));
		if(t!=null) return t.isStruct||t.isEnum;
		return true;    // 符号表里没有 → 基本数值类型
	}
	private boolean isThisExpr(ASTNode n){
		return n!=null&&n.getType()==ASTType.VALUE_THIS;
	}
	private boolean isCompoundAssignOp(String op){
		return op.endsWith("=")&&!"==".equals(op)&&!"!=".equals(op)&&!"<=".equals(op)&&!">=".equals(
				op);
	}
	private void walkAST(ASTNode n,java.util.function.Consumer<ASTNode> f){
		if(n==null) return;
		f.accept(n);
		for(ASTNode c: n.getChildren()) walkAST(c,f);
	}
	/**
	 * malabehavior「顶层可见性修饰」：非 public 的顶层函数 / 全局变量 / 类型
	 * 只在声明它的源文件可见，其他源文件引用 → 编译错误（fail-closed）。
	 * <p>
	 * 这里只处理裸 Identifier 形式的顶层符号引用。
	 */
	private void validateTopLevelVisibility(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			String cur=ast.sourceName;
			walkAST(ast,node->{
				if(node==null||node.getType()!=ASTType.IDENTIFIER) return;
				Identifier id=(Identifier)node;
				if(id.value==null) return;
				// 成员名（obj.f / T.f 里的 f）不是顶层符号引用
				if(node.parent instanceof MemberAccessExpr ma&&ma.member==id) return;
				Symbol sym=id.resolvedSymbol;
				if(sym!=null&&!sym.isPublic){
					String declSource=symbolSourceName(sym);
					if(declSource!=null&&cur!=null&&!cur.equals(declSource)){
						error("不能访问 '"+id.value+"'：它在源文件 "+declSource+" 声明且非 public，"
							  +"仅在该文件可见（当前源文件 "+cur+"）",node);
					}
					return;
				}
				// callee 未绑定（resolvedSymbol==null）：S1 跨文件只绑定 public 符号，
				// 非 public 顶层函数在其他源文件不会被绑定 → 这里 fail-closed 报错，
				// 而不是让下游类型推断失败、静默降级成 IR 物化 ARC 不完整。
				if(sym==null&&node.parent instanceof FunctionCall fc&&fc.callee==id){
					for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(id.value)){
						// C-180：ownerModule 非 null 只说明"有归属模块"，本地模块顶层函数
						// 也带 ownerModule=当前模块名。只有**外部模块**符号才按 export 放行。
						if(f.ownerType!=null||f.isPublic
						   ||(f.ownerModule!=null&&!f.ownerModule.equals(symbolTable.getModuleName()))) continue;
						String declSource=f.sourceName!=null?f.sourceName:sourceNameOfNode(f.declaration);
						if(declSource!=null&&cur!=null&&!cur.equals(declSource)){
							error("不能访问函数 '"+id.value+"'：它在源文件 "+declSource+" 声明且非 public，"
								  +"仅在该文件可见（当前源文件 "+cur+"）",node);
						}
					}
				}
			});
		}
	}
	/**
	 * 取顶层符号的声明源文件；非顶层符号（局部/参数/成员/外部模块）返回 null。
	 */
	private String symbolSourceName(Symbol sym){
		if(sym instanceof FunctionSymbol f){
			if(f.ownerType!=null) return null;   // 成员方法由 checkAccess 处理
			// 跨项目只看 export，不看 public：外部模块符号的可见性由 export 保证
			if(f.ownerModule!=null&&!f.ownerModule.equals(symbolTable.getModuleName())) return null;
			if(f.sourceName!=null) return f.sourceName;
			// 本模块顶层函数的 sourceName 可能为 null，从声明节点往上找所属 root
			ASTNode d=f.declaration;
			if(d!=null&&d.parent instanceof NiuUuASTRoot) return ((NiuUuASTRoot)d.parent).sourceName;
			return null;
		}
		if(sym instanceof VariableSymbol v){
			// 跨项目只看 export
			if(v.fromModule!=null&&!v.fromModule.equals(symbolTable.getModuleName())) return null;
			// 只校验顶层全局变量（declaration 的 parent 的 parent 是 root）
			ASTNode d=v.declaration;
			if(d==null||d.parent==null||!(d.parent.parent instanceof NiuUuASTRoot)) return null;
			return sourceNameOfNode(d);
		}
		if(sym instanceof TypeSymbol t){
			// 跨项目只看 export
			if(t.fromModule!=null&&!t.fromModule.equals(symbolTable.getModuleName())) return null;
			// 顶层可见性修饰适用于 struct/class/enum/interface（含接口）
			if(t.sourceName!=null) return t.sourceName;
			ASTNode d=t.declaration;
			if(d!=null&&d.parent instanceof NiuUuASTRoot) return ((NiuUuASTRoot)d.parent).sourceName;
			return null;
		}
		return null;
	}
	/**
	 * 从节点往上找所属 root 的 sourceName。
	 */
	private String sourceNameOfNode(ASTNode n){
		while(n!=null){
			if(n instanceof NiuUuASTRoot r) return r.sourceName;
			n=n.parent;
		}
		return null;
	}
	// ============================================================
	// 类型引用校验
	// ============================================================
	private void validateTypeReferences(){
		// 全局模板参数集合：编译器合成的闭包 struct（__Closure_*）字段可能引用外层
		// 模板函数的形参 T —— 这些 struct 会在 S2.1 单态化时被深拷贝并按 subst 替换，
		// 这里先放行，否则 S2（在 mono 之前）会误报「未定义类型 T」。
		Set<String> allTemplates=new HashSet<>();
		for(TypeSymbol type: symbolTable.getAllTypes()){
			allTemplates.addAll(type.templateParams);
			for(FunctionSymbol m: type.methods.values()) allTemplates.addAll(m.templateParams);
		}
		for(FunctionSymbol fn: symbolTable.getAllFunctions()) allTemplates.addAll(fn.templateParams);
		for(TypeSymbol type: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(type.declaration);
			// 外部注册类型跳过：字段/方法签名里引用的内部类型（如 String.strData:
			// _StringData）只在所属模块可解析，主项目重复校验会误报"未定义类型"。
			// 使用方能否真正构造/传参是 IR 阶段按"未导出不可见"报错，不由这里判。
			if(type.fromModule!=null) continue;
			Set<String> scope=type.templateParams;
			boolean syntheticClosure=type.name!=null&&type.name.startsWith("__Closure_");
			for(FieldSymbol f: type.fields.values()){
				if(syntheticClosure){
					Set<String> cs=new HashSet<>(scope);
					cs.addAll(allTemplates);
					validateType(f.typeName,"字段 "+type.name+"."+f.name,cs);
				}
				else validateType(f.typeName,"字段 "+type.name+"."+f.name,scope);
			}
			for(FieldSymbol c: type.staticConsts.values()){
				validateType(c.typeName,"常量 "+type.name+"."+c.name,scope);
			}
			for(FunctionSymbol m: type.methods.values()){
				Set<String> methodScope=new HashSet<>(scope);
				methodScope.addAll(m.templateParams);
				if(syntheticClosure) methodScope.addAll(allTemplates);
				validateType(m.returnType,"方法 "+m.name,methodScope);
				for(ParamSymbol p: m.params){
					validateType(p.typeName,"方法 "+m.name+" 的参数 "+p.name,methodScope);
				}
			}
		}
		for(FunctionSymbol fn: symbolTable.getAllFunctions()){
			symbolTable.enterDeclaration(fn.declaration);
			if(fn.ownerModule!=null&&!fn.ownerModule.equals(symbolTable.getModuleName())) continue;
			// 编译器合成的闭包 make 函数（__Closure_make_*）形参/返回可能引用外层
			// 模板函数的 T —— 单态化时会替换，这里放行（同上面的闭包 struct）。
			Set<String> fnScope=fn.templateParams;
			String fnOrig=fn.originalName!=null?fn.originalName:fn.name;
			if((fn.name!=null&&fn.name.contains("__Closure_make_"))
			   ||(fnOrig!=null&&fnOrig.contains("__Closure_make_"))){
				fnScope=new HashSet<>(fnScope);
				fnScope.addAll(allTemplates);
			}
			validateType(fn.returnType,"函数 "+fn.name,fnScope);
			for(ParamSymbol p: fn.params){
				validateType(p.typeName,"函数 "+fn.name+" 的参数 "+p.name,fnScope);
			}
		}
		for(VariableSymbol v: symbolTable.getAllGlobals()){
			symbolTable.enterDeclaration(v.declaration);
			if(v.fromModule!=null) continue;
			validateType(v.typeName,"全局变量 "+v.name,Collections.emptySet());
		}
		// ③ 局部变量声明 / new T() / catch 参数 —— validateType 原来覆盖不到，
		// 未定义类型被当基本数值静默降级（严格模式缺口）。模板参数统一放行
		// （泛型方法体 `var x: T` 的 T 是模板参数，不是未定义类型）。
		// allTemplates 已在方法开头收集（闭包 struct 字段也需要它）。
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->validateTypeRefNode(node,allTemplates));
		}
	}
	// ============================================================
	// 浮点上下文的整数除法（C-55）
	// ============================================================
	/**
	 * te 是否是某个 `X || fallback` 的 X（整条 ?. 链的最外层），即已提供 fallback。
	 */
	private boolean isFallbackLhs(ASTNode te){
		ASTNode cur=te;
		while(cur!=null&&cur.parent instanceof TernaryExpr pt
			  &&pt.safeAccess&&(hasNullBranchTernary(pt)||hasMinusOneBranchTernary(pt))){
			cur=pt;   // 上升到 ?. 链最外层（含 ?.length 的 -1 哨兵）
		}
		ASTNode p=cur!=null?cur.parent:null;
		return p instanceof BinaryExpr be&&"||".equals(be.op)&&be.left==cur
			   &&isSafeUnboxFallback(dict,be);
	}
	private void validateTypeRefNode(ASTNode n,Set<String> allTemplates){
		if(n==null) return;
		switch(n.getType()){
			case VAR_STMT -> {
				// 顶层全局变量已由 getAllGlobals 覆盖；class/struct/interface 字段已由
				// getAllTypes 覆盖——都跳过避免双报。只查函数/方法体内的局部变量声明。
				if(n.parent!=null&&(n.parent instanceof NiuUuASTRoot
									||n.parent instanceof ClassDecl
									||n.parent instanceof StructDecl
									||n.parent instanceof InterfaceDecl)) return;
				ValueDeclStatement stmt=(ValueDeclStatement)n;
				if(stmt.values==null) return;
				for(ValueDeclarator v: stmt.values){
					if(v==null||v.type==null||v.type.name==null) continue;
					String tn=v.type.name.value;
					if(tn==null||tn.isEmpty()||"auto".equals(tn)) continue;
					String ft=yzrilyzr.mala.CodeUtil.typeNameOf(dict,v.type);
					if(ft!=null) validateType(ft,"局部变量 "+v.name.value,allTemplates);
				}
			}
			case EXPR_TERNARY -> {
				// 值类型安全访问链 `?.` 必须指定 `|| fallback`（malabehavior）：
				// 只对「最外层」?. 三元检测（父节点不是另一个 ?. 三元 / 不是 || fallback），
				// 避免对嵌套链的内层三元和已有 fallback 的链误报。
				TernaryExpr te=(TernaryExpr)n;
				// 与 null / 缺失哨兵比较是判断链是否短路（合法，不需 fallback）：
				// `x?.p == null`、`arr?.length == -1`。
				// 规范强制：值类型安全访问无论裸用还是比较都必须写 || fallback，
				// 不与 null/-1 比较豁免 —— 缺失分支是「无值」哨兵，不能当正常值比较。
				boolean nullish=hasNullBranchTernary(te)||hasMinusOneBranchTernary(te);
				if(te.safeAccess&&nullish&&!isFallbackLhs(te)){
					String vt=inferExprType(symbolTable.stdDict,te);
					if(vt==null||"auto".equals(vt)||dict.req(StdTranslateDict.K_OBJECT_NAME).equals(vt)
					   ||"null".equals(vt)){
						// 缺失分支参与定型导致 Object：取非缺失分支的值类型。
						// 缺失分支可能是 null（?.成员/?.[]）或 -1（?.length）。
						ASTNode vb=pickPresentBranch(te);
						vt=vb!=null?inferExprType(symbolTable.stdDict,vb):null;
						if(vt==null&&vb instanceof SubscriptExpr se){
							String at=inferExprType(symbolTable.stdDict,se.array);
							if(at!=null){
								if(at.endsWith("[]")) vt=at.substring(0,at.length()-2);
								else if(at.startsWith(dict.req(StdTranslateDict.K_ARRAY_NAME))&&at.endsWith(">"))
									vt=at.substring(6,at.length()-1);
							}
						}
					}
					if(vt!=null&&!"null".equals(vt)&&isValueSemanticsType(vt))
						error("值类型安全访问必须指定 fallback（写成 `expr?.x || 默认值`）: "
							  +te.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0)
								 .replace('\n',' '),te);
				}
			}
			case EXPR_NEW -> {
				NewExpr ne=(NewExpr)n;
				if(ne.type==null||ne.type.name==null) return;
				String tn=ne.type.name.value;
				if(tn==null||tn.isEmpty()||"auto".equals(tn)) return;
				String ft=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ne.type);
				if(ft!=null) validateType(ft,"new 表达式 "+ft,allTemplates);
			}
			case TRY_STMT -> {
				TryStatement ts=(TryStatement)n;
				for(CatchCause cc: ts.catchCauses){
					if(cc==null||cc.args==null) continue;
					for(Parameter p: cc.args.params){
						if(p==null||p.type==null||p.type.name==null) continue;
						String tn=p.type.name.value;
						if(tn==null||tn.isEmpty()||"auto".equals(tn)) continue;
						String ft=yzrilyzr.mala.CodeUtil.typeNameOf(dict,p.type);
						if(ft!=null) validateType(ft,"catch 参数 "+p.name.value,allTemplates);
					}
				}
			}
			default -> {
			}
		}
	}
	/**
	 * `Ctor(形参): 字段(表达式), ...` 里每个名字必须是**本类型真实存在的实例字段**
	 * （`this(...)` 是构造委托，跳过）。
	 * <p>
	 * 以前这条完全没校验：IR 的 {@code fieldOffsetOf} 对找不到的字段名**兜底返回 24**
	 * （碰巧是首字段偏移）、{@code fieldTypeOfOwner} 返回 null 使 store 宽度退化成 64 位。
	 * 实测 `NativeFileHandle(handle, fd, path): fsHandle(handle), fd(fd), path(path)`
	 * （类里没有 `path` 字段）把 String 指针 64 位写进 +24，覆盖首字段 `fsHandle` ——
	 * 构造体里读 `fsHandle` 拿到的是 String 对象的地址（2700880），
	 * 直到 `this.fsHandle = handle` 再写一遍才对。写错字段名不报错、静默改别的字段，
	 * 这是最难查的一类 bug，必须在编译期拦死。
	 * <p>
	 * 顺带区分**静态字段**：初始值列表只能初始化实例字段（静态字段不属于 any 实例，
	 * 写成 `s(x)` 会被当成"字段偏移"写进 this）。
	 */
	private void validateConstructorInitializers(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(!(node instanceof ConstructorFuncDecl cd)) return;
				if(cd.initializers.isEmpty()) return;
				TypeSymbol owner=ownerTypeOfDecl(cd);
				if(owner==null) return;   // 游离构造函数（不该出现）：交给布局阶段报错
				for(InitializerEntry ie: cd.initializers){
					if(ie==null||ie.name==null||ie.name.value==null) continue;
					String fn=ie.name.value;
					int argc=ie.args!=null&&ie.args.args!=null?ie.args.args.size()
							:(ie.expr!=null?1:0);
					if("this".equals(fn)) continue;   // 构造委托 this(...)：签名在 checkConstructCall 里校验
					if(argc!=1){
						error("构造函数初始值列表的字段 "+fn+" 必须且只能有一个表达式",ie);
						continue;
					}
					FieldSymbol field=owner.fields.get(fn);
					if(field!=null){
						ASTNode init=ie.args!=null&&ie.args.args!=null&&!ie.args.args.isEmpty()
								?ie.args.args.get(0):ie.expr;
						String ft=field.typeName;
						String it=initializerType(init);
						if(ft!=null&&it!=null&&!mentionsTemplateParam(ft,owner.templateParams)
						   &&!mentionsTemplateParam(it,owner.templateParams)){
							if(init!=null&&init.getType()==ASTType.VALUE_NULL){
								if(isValueSemanticsType(ft)){
									error("构造函数初始值列表里的 "+fn+" 是值类型 "+ft+"，不能用 null 初始化",ie);
								}
							}
							else if(!isEmptyArrayLiteral(init)
									&&!varInitCompatible(ft,it,init,0)){
								error("构造函数初始值列表里的 "+fn+" 声明类型是 "+ft
									  +"，初始化表达式类型是 "+it+"（隐式窄化 / 无关类型必须显式 cast）",ie);
							}
						}
						continue;
					}
					if(owner.staticFields.containsKey(fn)||owner.staticConsts.containsKey(fn)){
						error("构造函数初始值列表里的 "+fn+" 是类型 "+owner.name
							  +" 的**静态**字段：初始值列表只能初始化本类的实例字段",ie);
						continue;
					}
					error("构造函数初始值列表里写了类型 "+owner.name+" 不存在的字段: "+fn
						  +"（只能写本类已声明的实例字段，或 this(...) 构造委托）",ie);
				}
			});
		}
	}
	/**
	 * 从构造函数声明往上找它所属的 class/struct 声明，再映射到 TypeSymbol。
	 */
	private TypeSymbol ownerTypeOfDecl(ASTNode decl){
		ASTNode p=decl!=null?decl.parent:null;
		while(p!=null&&!(p instanceof ClassDecl)&&!(p instanceof StructDecl)) p=p.parent;
		if(p==null) return null;
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t.declaration==p) return t;
		}
		return null;
	}
	/**
	 * `var x: T = 表达式;` 的初始化器类型必须能赋给 T（局部变量 / 全局变量 / 字段通吃）。
	 * <p>
	 * 以前这条完全没校验：IR 的 {@code emitVarStmt} 只把值 MOVE 进槽位，类型不同时走
	 * {@code adaptArg}，而 adaptArg 对"互不相干"的类型对直接放行 —— 于是
	 * `var s: String = 666;` 编过，`s.length()` 在运行期把 666 当 String 指针解引用
	 * （Fault Trap）；窄化（`var i: int = 5L;`）只静默截断。
	 * <p>
	 * 精确 / 语法糖归一（`byte[]≡Array<int8>`）/ 数值拓宽 / 装箱拆箱 / 类→接口 /
	 * enum↔底层值 / 数组元素等价 → 通过。**窄化不通过**，唯一例外与 IR 的 B.14 一致：
	 * 范围内的**裸整型字面量**（`var b: int8 = 12;`、`var i: int = 5L;`）。
	 * <p>
	 * 推不出类型的一律**放行**（fail-open：宁可漏报也不误报）：auto 推断、lambda、
	 * 模板参数在作用域内、跨模块表达式、函数指针、空/异构数组字面量等。
	 * 排查用 {@code MALA_VARINIT_SCAN=1}（只打印不报错）。
	 */
	private void validateVariableInitializers(){
		Set<String> templateParams=new HashSet<>();
		for(TypeSymbol type: symbolTable.getAllTypes()){
			templateParams.addAll(type.templateParams);
			for(FunctionSymbol m: type.methods.values()) templateParams.addAll(m.templateParams);
		}
		for(FunctionSymbol fn: symbolTable.getAllFunctions()) templateParams.addAll(fn.templateParams);
		boolean scan=System.getenv("MALA_VARINIT_SCAN")!=null;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(node.getType()!=ASTType.VAR_STMT) return;
				ValueDeclStatement stmt=(ValueDeclStatement)node;
				if(stmt.values==null) return;
				for(ValueDeclarator v: stmt.values) checkVariableInitializer(v,templateParams,scan);
			});
		}
	}
	/**
	 * return 表达式类型 vs 函数声明返回类型。模板本体含 T 时跳过（实例化后再由 IR 兜底）。
	 */
	private void validateReturnTypes(){
		// 被调泛型函数常返回未替换的 T（如 Math.lcm 的 `abs(...)`）；S2 的
		// inferExprType 不做调用点替换，遇到任何已登记模板参数都保守放行。
		Set<String> allTps=new HashSet<>();
		for(TypeSymbol type: symbolTable.getAllTypes()){
			allTps.addAll(type.templateParams);
			for(FunctionSymbol m: type.methods.values()) allTps.addAll(m.templateParams);
		}
		for(FunctionSymbol fn: symbolTable.getAllFunctions()) allTps.addAll(fn.templateParams);
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(!(node instanceof FunctionDecl fd)||fd.code==null||fd.isNative()) return;
				if(fd.returnType==null||fd.returnType.name==null) return;   // S1 已按 void 报
				String declared=yzrilyzr.mala.CodeUtil.typeNameOf(dict,fd.returnType);
				if(declared==null||declared.isEmpty()||"void".equals(normalizeTypeName(declared))
				   ||"auto".equals(normalizeTypeName(declared))) return;
				if(declared.endsWith("&")) return;
				Set<String> tps=new HashSet<>();
				for(TypeInfo tp: fd.templateTypeName){
					if(tp!=null&&tp.name!=null) tps.add(tp.name.value);
				}
				TypeSymbol owner=ownerTypeOfDecl(fd);
				if(owner!=null) tps.addAll(owner.templateParams);
				if(mentionsTemplateParam(declared,tps)||mentionsTemplateParam(declared,allTps)) return;
				checkReturnExprs(fd.code,declared,tps,allTps);
			});
		}
	}
	/**
	 * malabehavior「返回路径」：不写返回类型默认 void，此时不得返回任何值，只允许纯 `return;`。
	 * <p>
	 * S1 的 {@code hasReturnValue} 只覆盖顶层函数（顶层函数声明处就能查）；成员方法 /
	 * 构造函数 / 析构函数走各自的 S1 收集路径，没有这道检查，导致 {@code class A{ fn f(){ return 1; } }}
	 * 之类静默编过、IR 按 void 发射丢弃返回值。这里在 S2 统一兜底：
	 * <ul>
	 *   <li>{@link FunctionDecl} 且返回类型缺省/void → code 内不得有带表达式的 return；</li>
	 *   <li>{@link ConstructorFuncDecl} / {@link DestructorFuncDecl} → 一律不得返回值。</li>
	 * </ul>
	 * 顶层函数仍由 S1 把关（避免重复报错），lambda 体内的 return 属于 lambda 自身，跳过。
	 */
	private void validateVoidReturnStatements(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(node instanceof FunctionDecl fd){
					if(fd.code==null||fd.isNative()) return;
					if(fd.parent instanceof NiuUuASTRoot) return;   // 顶层：S1 已查
					String rt=(fd.returnType!=null&&fd.returnType.name!=null)
							?yzrilyzr.mala.CodeUtil.typeNameOf(dict,fd.returnType):null;
					if(rt!=null&&!"void".equals(normalizeTypeName(rt))
					   &&!"auto".equals(normalizeTypeName(rt))) return;   // 显式非 void：S2 checkReturnExprs 查
					checkVoidReturnBody(fd.code,"方法 "+(fd.name!=null?fd.name.value:"?"));
				}
				else if(node instanceof ConstructorFuncDecl cd){
					if(cd.code!=null) checkVoidReturnBody(cd.code,"构造函数 "+(cd.name!=null?cd.name.value:"?"));
				}
				else if(node instanceof DestructorFuncDecl dd){
					if(dd.code!=null) checkVoidReturnBody(dd.code,"析构函数");
				}
			});
		}
	}
	/**
	 * malabehavior：静态方法与顶层函数一样，没有隐式 this。
	 * 因此静态函数体内不得出现 this、裸实例字段、通过类型名访问实例字段/实例方法。
	 * 通过具体对象引用访问实例成员是合法的（例如 obj.field）。
	 */
	private void validateStaticMemberAccess(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||!ast.isProjectSource) continue;   // 单态化 clone 不是用户源码
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(!(node instanceof FunctionDecl fd)||fd.code==null||fd.isNative()) return;
				// 单态化 clone 的源码名会用调用点源文件，按 sourceName 无法区分；
				// 用函数符号的 ownerModule 判定它是否属于本项目声明。
				if(fd.name!=null&&fd.name.resolvedSymbol instanceof FunctionSymbol fs
				   &&fs.ownerModule!=null&&!fs.ownerModule.equals(symbolTable.getModuleName())) return;
				ASTNode owner=enclosingTypeDecl(fd);
				boolean isStatic=owner==null||ASTUtil.hasModifierFlag(fd,"static");
				if(!isStatic) return;
				checkStaticBody(fd.code,owner);
			});
		}
	}
	private void checkStaticBody(ASTNode node,ASTNode ownerType){
		if(node==null||node instanceof LambdaExpr) return;
		if(node instanceof ThisValue){
			error("静态函数没有 this，不能访问实例成员",node);
			return;
		}
		// 顶层函数没有实例成员；单态化 clone 会把依赖模块的实例方法变成顶层函数，
		// 那里的字段访问不属于本检查范围。
		if(ownerType==null) return;
		if(node instanceof Identifier id&&id.resolvedSymbol instanceof FieldSymbol fs&&!isStaticField(fs,ownerType)
		   &&!(id.parent instanceof MemberAccessExpr ma&&ma.member==id)
		   &&declaresFieldNamed(ownerType,fs.name)){
			error("静态函数不能访问实例字段 "+id.value,node);
		}
		if(node instanceof MemberAccessExpr ma){
			if(ma.object instanceof ThisValue){
				error("静态函数没有 this，不能访问实例成员",node);
				return;
			}
			if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol fs&&!isStaticField(fs,ownerType)
			   &&declaresFieldNamed(ownerType,fs.name)
			   &&ma.object instanceof Identifier oid&&symbolTable.getType(oid.value)!=null){
				error("静态函数不能通过类型名访问实例字段 "+ma.member.value,node);
			}
			if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol f&&!f.isStatic
			   &&f.ownerType!=null&&typeNameOfDecl(ownerType).equals(stripGenerics(f.ownerType))
			   &&ma.object instanceof Identifier oid&&symbolTable.getType(oid.value)!=null){
				error("静态函数不能通过类型名调用实例方法 "+ma.member.value,node);
			}
		}
		if(node instanceof FunctionCall fc&&fc.callee instanceof Identifier cid){
			String ownerName=typeNameOfDecl(ownerType);
			if(cid.resolvedSymbol instanceof FunctionSymbol f){
				// 裸调实例方法时 S2 绑定的符号可能没有 ownerType；按当前类型的方法表兜底
				TypeSymbol ts=symbolTable.getType(ownerName);
				boolean ownMethod=ts!=null;
				if(ts!=null){
					ownMethod=false;
					for(FunctionSymbol m:ts.methods.values())
						if(m!=null&&cid.value.equals(m.originalName!=null?m.originalName:m.name)){ownMethod=true;break;}
				}
				if(!f.isStatic&&ownMethod
				   &&(f.ownerType==null||ownerName.equals(stripGenerics(f.ownerType))))
					error("静态函数不能调用实例方法 "+cid.value,node);
			}
			else if(cid.resolvedSymbol==null){
				// 静态上下文里裸调实例方法：S2 可能没有绑定符号，按当前类型的方法表查
				TypeSymbol ts=symbolTable.getType(ownerName);
				if(ts!=null){
					for(FunctionSymbol m:ts.methods.values()){
						if(m!=null&&!m.isStatic&&cid.value.equals(m.originalName!=null?m.originalName:m.name)){
							error("静态函数不能调用实例方法 "+cid.value,node);
							break;
						}
					}
				}
			}
		}
		for(ASTNode c:node.getChildren()) checkStaticBody(c,ownerType);
	}
	private boolean isStaticField(FieldSymbol fs,ASTNode ownerType){
		if(fs==null) return false;
		if(fs.isStatic) return true;
		TypeSymbol ts=symbolTable.getType(typeNameOfDecl(ownerType));
		return ts!=null&&(ts.staticFields.containsKey(fs.name)||ts.staticConsts.containsKey(fs.name));
	}
	private static String typeNameOfDecl(ASTNode type){
		if(type instanceof ClassDecl c&&c.name!=null&&c.name.name!=null) return c.name.name.value;
		if(type instanceof StructDecl s&&s.name!=null&&s.name.name!=null) return s.name.name.value;
		if(type instanceof InterfaceDecl i&&i.name!=null&&i.name.name!=null) return i.name.name.value;
		return "";
	}
	/**
	 * 递归扫描函数体：lambda 内的 return 归 lambda 自己，不按外层 void 规则判。
	 */
	private void checkVoidReturnBody(ASTNode n,String what){
		if(n==null||n instanceof LambdaExpr) return;
		if(n instanceof ReturnStatement rs&&rs.expr!=null){
			error("返回类型为 void 的"+what+"不能返回内容，只允许纯 return;",rs.expr);
			return;
		}
		for(ASTNode c: n.getChildren()) checkVoidReturnBody(c,what);
	}
	/**
	 * 表达式的借用类型（带 `&`）；非借用返回 null。
	 */
	private String borrowTypeOf(ASTNode e){
		if(e==null) return null;
		switch(e.getType()){
			case FUNC_CALL:
				return refReturnTypeOfCall(e);
			case IDENTIFIER:
				return borrowTypeOfSymbol(((Identifier)e).resolvedSymbol);
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)e;
				return borrowTypeOfSymbol(ma.member!=null?ma.member.resolvedSymbol:null);
			}
			default:
				return null;
		}
	}
	// ============================================================
	// const 赋值校验（C-50）
	// ============================================================
	/**
	 * 符号声明是否借用类型（带 `&`），是则返回其类型名。
	 */
	private String borrowTypeOfSymbol(Symbol sym){
		if(sym==null) return null;
		ASTNode d=sym.declaration;
		if(d instanceof FunctionDecl fd){
			if(fd.returnType!=null&&fd.returnType.isRefer&&fd.returnType.name!=null
			   &&fd.returnType.name.value!=null)
				return normalizeTypeName(fd.returnType.name.value)+"&";
			return null;
		}
		if(d instanceof ValueDeclarator vd&&vd.type!=null&&vd.type.isRefer&&vd.type.name!=null
		   &&vd.type.name.value!=null)
			return normalizeTypeName(vd.type.name.value)+"&";
		if(d instanceof Parameter p&&p.type!=null&&p.type.isRefer&&p.type.name!=null
		   &&p.type.name.value!=null)
			return normalizeTypeName(p.type.name.value)+"&";
		if(sym instanceof VariableSymbol vs&&vs.typeName!=null&&vs.typeName.endsWith("&"))
			return vs.typeName;
		return null;
	}
	/**
	 * 类型名是否**对象引用**（非值类型/指针/数组/数值）——区分对象借用与 int& 值借用。
	 */
	private boolean isObjectRefTypeName(String t){
		if(t==null||t.isEmpty()) return false;
		if(t.endsWith("&")) t=t.substring(0,t.length()-1);
		if(t.endsWith("*")||t.endsWith("[]")||t.startsWith("(")) return false;
		String nt=normalizeTypeName(t);
		if(isNumericTypeName(t)||"bool".equals(nt)||"void".equals(nt)||"null".equals(nt)) return false;
		String base=stripGenerics(t);
		// 统一到 TypeTraits.resolve（接跨源兜底）；enum 仍按 enumValueType 是否数值判定。
		TypeSymbol ts=TypeTraits.resolve(symbolTable,base);
		if(ts!=null){
			if(ts.isStruct) return false;
			if(ts.isEnum) return !isNumericTypeName(ts.enumValueType);
			return true;
		}
		return dict.req(StdTranslateDict.K_STRING_NAME).equals(base)||dict.req(StdTranslateDict.K_OBJECT_NAME).equals(base)||dict.req(StdTranslateDict.K_ARRAY_NAME).equals(base)
			   ||symbolTable.hasImport(base);
	}
	/**
	 * 借用返回表达式是否"有持有者"（return 后不会立即销毁）。
	 * <p>
	 * C-184：以前未知形态一律放行，`return c ? g : new Node();` 会被当成有持有者
	 * ——三元的一支是 `new`，函数返回后临时量销毁，借用立刻悬空。现在对三元
	 * 逐分支判定（两支都必须有持有者），cast 一律视为产生新值、不作为借用来源。
	 * 其余 Identifier（局部/参数/字段 lvalue）仍是合法借用来源。
	 */
	private boolean borrowHasHolder(ASTNode e){
		if(e==null) return true;
		if(e.getType()==ASTType.EXPR_NEW||e.getType()==ASTType.FUNC_CALL) return false;
		if(isThisExpr(e)) return true;
		if(e instanceof TernaryExpr te){
			return borrowHasHolder(te.trueExpr)&&borrowHasHolder(te.falseExpr);
		}
		if(e instanceof MemberAccessExpr ma) return borrowHasHolder(ma.object);
		if(e instanceof SubscriptExpr se) return borrowHasHolder(se.array);
		return true;   // Identifier（局部/参数/字段 lvalue）
	}
	private void validateBorrowRules(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(!(node instanceof FunctionDecl fd)||fd.code==null||fd.isNative()) return;
				if(fd.returnType!=null&&fd.returnType.isRefer&&fd.returnType.name!=null
				   &&fd.returnType.name.value!=null)
					checkBorrowReturnExprs(fd.code);
				// 用户 2026-11-19 修正：借用→非借用传参 = 读取借用值并拷贝到形参
				// （值拷贝 / 对象 retain），S2 放行；retain 由 ARC lowering 负责。
			});
		}
	}
	// ============================================================
	// const 字段「必须初始化」（C-53）：明确赋值分析
	// ============================================================
	/**
	 * ①借用返回逃逸：return new / return call() 一律报错。
	 */
	private void checkBorrowReturnExprs(ASTNode n){
		if(n==null||n instanceof LambdaExpr) return;
		if(n instanceof ReturnStatement rs&&rs.expr!=null){
			if(!borrowHasHolder(rs.expr))
				error("借用返回不能返回即将销毁的对象（只能 return this / 成员 / 局部引用）",rs.expr);
			return;
		}
		for(ASTNode c: n.getChildren()) checkBorrowReturnExprs(c);
	}
	private void checkReturnExprs(ASTNode n,String declared,Set<String> tps,Set<String> allTps){
		if(n==null) return;
		if(n instanceof LambdaExpr) return;
		if(n instanceof ReturnStatement rs){
			if(rs.expr==null) return;
			if(rs.expr.getType()==ASTType.VALUE_NULL){
				if(isValueSemanticsType(declared)){
					error("返回类型 "+declared+" 是值类型，不能 return null",rs.expr);
				}
				return;
			}
			String it=initializerType(rs.expr);
			if(it==null||"auto".equals(it)||"void".equals(it)||it.startsWith("(")
			   ||"fnptr".equals(it)) return;
			// C-184：泛型调用的返回类型在 S2 还是裸 T（inferExprType 不做调用点代入）。
			// 先按实参把 T 替换成具体类型再比；仍然含模板参数才按老规则放行。
			String resolved=resolveGenericCallReturn(rs.expr);
			if(resolved!=null) it=resolved;
			if(isTemplateFnNameArtifact(it)) return;
			if(mentionsTemplateParam(it,tps)||mentionsTemplateParam(it,allTps)) return;
			if(!isEmptyArrayLiteral(rs.expr)&&!varInitCompatible(declared,it,rs.expr,0)){
				error("返回类型不符：函数声明返回 "+declared+"，return 表达式类型是 "+it,rs.expr);
			}
			return;
		}
		for(ASTNode c: n.getChildren()) checkReturnExprs(c,declared,tps,allTps);
	}
	/**
	 * 泛型函数调用的**调用点**返回类型推导：与 IR 单态化同口径，按实参把函数模板
	 * 参数代入返回类型。推导不出来（实参数量/类型不足）返回 null → 调用方继续按
	 * 裸 T 放行，避免误伤 S2 早于单态化的合法泛型体。
	 */
	private String resolveGenericCallReturn(ASTNode expr){
		if(!(expr instanceof FunctionCall fc)||fc.args==null) return null;
		FunctionSymbol fs=null;
		if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f) fs=f;
		else if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null
				&&ma.member.resolvedSymbol instanceof FunctionSymbol f) fs=f;
		if(fs==null) return null;
		// ScopeBuilder 的占位符号：name=原始名、originalName=null、returnType="void"、
		// templateParams 为空。inferExprType 在读取返回类型时会回退到声明节点，
		// 这里必须做同样的回退，否则 `id("str")` 的 T 代入永远推不出来。
		Set<String> tps=new LinkedHashSet<>();
		List<String> paramTypes=new ArrayList<>();
		String rt=fs.returnType;
		if(fs.originalName==null||fs.name.equals(fs.originalName)){
			if(!(fs.declaration instanceof FunctionDecl fd)) return null;
			for(TypeInfo tp: fd.templateTypeName)
				if(tp!=null&&tp.name!=null) tps.add(tp.name.value);
			if(fd.arguments!=null)
				for(Parameter p: fd.arguments.params)
					paramTypes.add(p!=null&&p.type!=null?CodeUtil.typeNameOf(dict,p.type):null);
			rt=fd.returnType!=null?CodeUtil.typeNameOf(dict,fd.returnType):null;
		}
		else{
			tps.addAll(fs.templateParams);
			for(ParamSymbol p: fs.params) paramTypes.add(p!=null?p.typeName:null);
		}
		if(tps.isEmpty()||rt==null||!mentionsTemplateParam(rt,tps)) return null;
		Map<String,String> subst=new LinkedHashMap<>();
		int n=Math.min(fc.args.args.size(),paramTypes.size());
		for(int i=0;i<n;i++){
			String pt=paramTypes.get(i);
			if(pt==null) continue;
			String base=stripGenerics(normStd(pt));
			if(!tps.contains(base)) continue;
			String at=inferExprType(symbolTable.stdDict,fc.args.args.get(i));
			if(at==null||"auto".equals(at)||"null".equals(at)) continue;
			if(!subst.containsKey(base)) subst.put(base,at);
		}
		if(subst.size()<tps.size()) return null;
		String resolved=SemanticUtil.substituteType(rt,subst);
		return resolved!=null&&!resolved.isEmpty()?resolved:null;
	}
	private void checkVariableInitializer(ValueDeclarator v,Set<String> templateParams,boolean scan){
		if(v==null||v.name==null||v.initializer==null||v.type==null||v.type.name==null) return;
		if(v.isAtStack) return;                       // `var b: T(args)` 栈上形态：交给 IR
		if(v.autoInferred) return;                    // 类型是推断出来的，天然一致
		String declared=yzrilyzr.mala.CodeUtil.typeNameOf(dict,v.type);
		if(declared==null||declared.isEmpty()||"auto".equals(declared)) return;
		ASTNode init=v.initializer;
		// ★ C-177 ②：借用/引用方向矩阵（只作用于对象引用类型）。
		//   借用←借用 OK；引用←引用 OK；borrow→非借用 OK（读取借用值并拷贝/retain）；
		//   仅 借用←引用 FAIL（引用返回造临时量，借用会悬垂）。
		//   值类型借用（int& 等）交给 IR 的 autoRefType 机制，此处不动。
		boolean dBorrow=declared.endsWith("&");
		if(dBorrow&&isObjectRefTypeName(declared)){
			// 目标 = 借用 T&：只拦"初始化器是**返回值引用的调用**"（getData(): Data）——
			// 它会造出临时对象，借用立刻悬空。其余形态（变量 / 成员 lvalue 别名、
			// 返回借用的调用 getBorrow(): Data&）都放行，交给 IR 的 hasOwner 借用检查。
			if(init.getType()==ASTType.FUNC_CALL&&borrowTypeOf(init)==null){
				String it=initializerType(init);
				if(it!=null&&!it.endsWith("&")&&isObjectRefTypeName(it)){
					reportVarInit("引用不能赋值给借用类型 '"+declared+"'（返回引用不能赋给借用变量）",v,scan);
					return;
				}
			}
			return;   // 借用别名 IR 有专门的借用/悬空检查
		}
		if(dBorrow) return;           // 值类型借用：维持原逻辑（IR 处理）
		// 目标 = 引用 T：借用来源不再报错。语义 = 读取借用值并拷贝到本槽
		// （对象引用 retain，由 ARC lowering 的借用右值规则完成）。
		// 只有“目标 = 借用 T& 且来源是返回引用的调用”才在上方拦截（悬垂）。
		if(declared.startsWith("(")||"fnptr".equals(declared)) return;
		// 函数类型别名（含嵌套、含模板实参）：`typealias Callable<T> = () -> T;`
		// `typealias CWR = Callable<long>;` → `() -> long`，按函数指针类型放行。
		String declAlias=expandAliasFull(declared);
		if(declAlias!=null&&!declAlias.equals(declared)
		   &&(declAlias.startsWith("(")||"fnptr".equals(declAlias))) return;
		if(mentionsTemplateParam(declared,templateParams)) return;
		if(init.getType()==ASTType.VALUE_NULL){
			// null 只能落到引用类型上：数值 / bool / struct / 原始底层 enum 都是值语义
			if(isValueSemanticsType(declared)){
				reportVarInit("变量 "+v.name.value+" 的声明类型 "+declared
							  +" 是值类型，不能用 null 初始化",v,scan);
			}
			return;
		}
		String initType=initializerType(init);
		if(initType==null||"null".equals(initType)||"auto".equals(initType)) return;
		if(isTemplateFnNameArtifact(initType)) return;
		// C-184：void 调用不能当值初始化变量（以前静默放行，IR 读未初始化槽）。
		if("void".equals(initType)){
			reportVarInit("变量 "+v.name.value+" 不能用 void 返回值初始化",v,scan);
			return;
		}
		if(initType.startsWith("(")||"fnptr".equals(initType)) return;
		if(mentionsTemplateParam(initType,templateParams)) return;
		// const 顶层浮点常量允许 double 表达式落 float32（后续 Lowering 折叠成 3.0f 字面量）
		if("float32".equals(normalizeTypeName(declared))
		   &&"float64".equals(normalizeTypeName(initType))
		   &&v.parent instanceof ValueDeclStatement vds&&vds.isConst){
			return;
		}
		// 空数组字面量：EarlyLowering 先降成 `new Array<int>([],0,false)`，元素类型必须按声明侧
		// 回填，否则 `var mag: byte[] = [];` 会造出 4 字节元素的 int 数组。
		if(isEmptyArrayLiteral(init)){
			retargetEmptyArrayLiteral(init,declared);
			return;
		}
		if(init.getType()==ASTType.LITERAL_ARRAY&&CodeUtil.arrayOf(symbolTable.stdDict,dict.req(StdTranslateDict.K_OBJECT_NAME)).equals(initType)) return;
		// 安全访问链 `a?.b` 被降级成 `a == null ? null : a.b`：结果类型是 **T | null**。
		// 值类型必须显式 fallback（规范：`var v: int = obj?.p || 0`），对象默认 null 可以省略。
		if(hasNullBranchTernary(init)){
			boolean fallbackTop=init instanceof BinaryExpr be&&isSafeUnboxFallback(dict,be);
			if(!fallbackTop){
				if(isValueSemanticsType(declared)){
					reportVarInit("变量 "+v.name.value+" 的声明类型 "+declared
								  +" 是值类型，安全访问链可能得到 null，必须指定 fallback"
								  +"（例如 `obj?.p || 默认值`）",v,scan);
				}
				return;
			}
		}
		if(varInitCompatible(declared,initType,init,0)) return;
		reportVarInit("变量 "+v.name.value+" 的初始化器类型 '"+initType+"' 不能赋给声明类型 '"
					  +declared+"'（隐式窄化 / 无关类型必须显式 cast）",v,scan);
	}
	/**
	 * 初始化表达式的类型名。{@link #inferExprType} 的补丁：`&x` 是取地址（`T*`）、
	 * `*p` 是解引用（剥 `*`）—— inferExprType 按"右值"返回操作数类型，
	 * 直接用会把 `var p: T* = &a;` 误判成 T 赋给 T*。
	 */
	private String initializerType(ASTNode init){
		if(init!=null&&init.getType()==ASTType.EXPR_UNARY){
			UnaryExpr ue=(UnaryExpr)init;
			if("&".equals(ue.op)){
				String t=inferExprType(symbolTable.stdDict,ue.operand);
				return t==null||t.endsWith("*")?null:t+"*";
			}
			if("*".equals(ue.op)){
				String t=inferExprType(symbolTable.stdDict,ue.operand);
				return t!=null&&t.endsWith("*")?t.substring(0,t.length()-1):null;
			}
		}
		return inferExprType(symbolTable.stdDict,init);
	}
	/**
	 * 推断结果是不是「函数模板实例名」而不是类型：`getTInstance&lt;AA&gt;` / `id&lt;int32&gt;`。
	 * 单态化 clone 里偶尔会把这类名字当成表达式类型；裸名查不到类型说明它不是
	 * `Box&lt;int&gt;` 这样的真实泛型类型，应跳过 S2 的类型兼容判定，交给 IR 实例体。
	 */
	private boolean isTemplateFnNameArtifact(String t){
		if(t==null||t.indexOf('<')<=0||!t.endsWith(">")) return false;
		return symbolTable.getType(stripGenerics(t))==null;
	}
	/**
	 * 声明/初始化器类型是否兼容（口径同重载匹配）。depth 防递归环（数组元素）。
	 */
	private boolean varInitCompatible(String declared,String initType,ASTNode initExpr,int depth){
		if(depth>4) return true;                      // 递归太深：保守放行
		// 用 expandAliasFull（支持带泛型实参的 typealias，如 FuncWithTpl<int> → ()->int），
		// aliasExpandType 只展开裸别名 → 闭包 struct 赋给泛型 typealias 函数指针时判失败。
		String d=expandAliasFull(normStd(declared)), s=expandAliasFull(normStd(initType));
		if(d==null||s==null) return true;
		if(d.equals(s)) return true;
		if(FunctionSymbol.isAssignable(dict,s,d,symbolTable)) return true;
		// 数值：窄化必须显式 cast，唯一例外与 IR 的 B.14 完全一致 ——
		// **范围内的整型字面量常量**（`var b: int8 = 12;`、`var i: int = 5L;`）
		if(isNumericTypeName(d)&&isNumericTypeName(s)){
			return narrowingLiteralFits(initExpr,d);
		}
		// 数组：元素级递归（`Array<int>` ← `Array<String>` 要报；裸 `Array` 由下面 base 相等放行）
		String de=arrayElementOf(d,symbolTable.stdDict), se=arrayElementOf(s,symbolTable.stdDict);
		if(de!=null&&se!=null) return varInitCompatible(de,se,null,depth+1);
		// 泛型实参信息丢失（成员访问的 resolvedType 只有裸名）：base 相同即放行
		String db=stripGenerics(d), sb=stripGenerics(s);
		if(db==null||sb==null) return true;
		if(db.equals(sb)) return true;
		// 模板接口：`var f: TplIface<int> = new TplPass<int>(..)`（实参化后 VTable 槽位
		// 由 IR 按 mangle 填）—— 只看"base 名是否实现 base 名"，模板实参不参与判定
		return implementsByBase(sb,db);
	}
	/**
	 * `typeBase` 是否实现（含祖先接口）`ifaceBase`（都忽略模板实参）。
	 */
	private boolean implementsByBase(String typeBase,String ifaceBase){
		if(typeBase==null||ifaceBase==null) return false;
		java.util.ArrayDeque<String> queue=new java.util.ArrayDeque<>();
		java.util.Set<String> seen=new java.util.HashSet<>();
		queue.add(typeBase);
		while(!queue.isEmpty()){
			String cur=queue.poll();
			TypeSymbol ts=symbolTable.getType(cur);
			if(ts==null) continue;
			for(String name: ts.interfaces){
				if(name==null) continue;
				String norm=stripGenerics(name);
				if(norm==null||!seen.add(norm)) continue;
				if(norm.equals(ifaceBase)) return true;
				queue.add(norm);
			}
		}
		return false;
	}
	/**
	 * typealias 透明展开（只展开裸名义，带 `*`/`[]`/泛型后缀的保守不动）。
	 */
	private void retargetEmptyArrayLiteral(ASTNode init,String declared){
		String elem=arrayElementOf(declared,symbolTable.stdDict);
		if(elem==null||init==null||init.getType()!=ASTType.EXPR_NEW) return;
		NewExpr ne=(NewExpr)init;
		if(ne.type==null||!ne.type.isArr) return;
		if(ne.type.templateTypeName==null) ne.type.templateTypeName=new ArrayList<>();
		TypeInfo et=parseTypeString(elem);
		if(et==null) return;
		if(ne.type.templateTypeName.isEmpty()) ne.type.templateTypeName.add(et);
		else ne.type.templateTypeName.set(0,et);
		if(ne.args!=null&&ne.args.args!=null&&!ne.args.args.isEmpty()
		   &&ne.args.args.get(0) instanceof ArrayLiteral al){
			al.elemTypeOverride=elem;
		}
	}
	private String aliasExpandType(String t){
		if(t==null) return null;
		String cur=t;
		for(int i=0;i<8;i++){
			TypeSymbol raw=symbolTable.getTypeRaw(cur);
			if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
			cur=raw.aliasTarget;
		}
		return cur;
	}
	/**
	 * typealias 完整透明展开：支持嵌套别名、带模板实参的别名参数替换
	 * （`Callable<T> = () -> T` + `CWR = Callable<long>` → `() -> long`）。
	 * fail-closed：展开超过 8 层或目标名不合法时停止，不静默猜类型。
	 */
	private String expandAliasFull(String t){
		if(t==null) return null;
		String cur=t;
		for(int depth=0;depth<8;depth++){
			String base=cur;
			List<String> args=null;
			int lt=cur.indexOf('<');
			int gt=cur.lastIndexOf('>');
			if(lt>0&&gt>lt){
				base=cur.substring(0,lt);
				args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(cur.substring(lt+1,gt));
			}
			TypeSymbol raw=symbolTable.getTypeRaw(base);
			if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
			String target=raw.aliasTarget;
			if(args!=null&&!raw.templateParams.isEmpty()){
				java.util.Map<String,String> subst=new java.util.HashMap<>();
				List<String> params=new ArrayList<>(raw.templateParams);
				for(int i=0;i<params.size()&&i<args.size();i++){subst.put(params.get(i),args.get(i));}
				// 类型别名左侧泛型约束（`typealias C<T: IBox> = ...`）：函数指针 / 嵌套别名
				// 的 target 里没有 `<T>`，S3 的类型物化不会经过 TemplateConstraints，
				// 必须在别名展开处按具体实参校验（fail-closed）。模板体内的形式实参跳过。
				boolean concrete=true;
				for(String a: args){
					if(a==null||a.isEmpty()||params.contains(a)){
						concrete=false;
						break;
					}
				}
				if(concrete){
					String bad=yzrilyzr.niuuu.semantic.TemplateConstraints.check(symbolTable,
																				 raw.templateConstraints,params,args,
																				 "typealias "+raw.name+"<"+String.join(", ",params)+">");
					if(bad!=null) yzrilyzr.niuuu.semantic.SemanticUtil.error(bad,raw.declaration);
				}
				target=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(target,subst);
			}
			if(target==null||target.equals(cur)) break;
			cur=target;
		}
		return cur;
	}
	/**
	 * 该类型名是否**值语义**（数值 / bool / struct / 原始底层 enum）：不能接 null。
	 */
	private boolean isValueSemanticsType(String typeName){
		String base=aliasExpandType(typeName);
		if(base==null) return false;
		if(base.endsWith("*")||base.endsWith("&")) return false;
		String bare=stripGenerics(base);
		if(bare==null||bare.isEmpty()) return false;
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(bare))) return true;
		return FunctionSymbol.isValueTypeName(bare,symbolTable);
	}
	// ============================================================
	// 构造函数调用校验
	// ============================================================
	private void reportVarInit(String msg,ASTNode at,boolean scan){
		if(scan){
			System.err.println("[varinit] "+symbolTable.getModuleName()+" "+symbolTable.currentSource
							   +": "+msg+"   "
							   +(at==null?"":at.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0)));
			return;
		}
		error(msg,at);
	}
	// ============================================================
	// 变长参数：声明侧校验
	// ============================================================
	/**
	 * `5 / 2` 是**整数除法**（结果截断成 2），把它放进浮点上下文并不能找回精度：
	 * <ul>
	 *   <li>`var a: float = 5 / 2;` → 以前静默编过（int32→float32 走数值拓宽），运行期 a=2.0；</li>
	 *   <li>`fn f(): double { return 5 / 2; }` → 以前静默编过，实测输出 {@code 0.000000}
	 *       （整数值的位模式被重解释成浮点位模式）。</li>
	 * </ul>
	 * 用户规范：**浮点上下文里的整数除法一律编译报错，不做隐式浮点转换**。
	 * 想要浮点除法就写浮点操作数（`5.0 / 2` → 2.5）或显式 `cast<float64>(5) / 2`；
	 * 整数上下文不受影响（`var b: int = 5 / 2;` → 2）。
	 * <p>
	 * 检查三个落点（"预期类型"已知是 float32/float64 的地方）：
	 * <ol>
	 *   <li>变量/字段声明的初始化器（{@code var a: float = 5/2;}）；</li>
	 *   <li>返回 float 类型的函数的 {@code return} 表达式；</li>
	 *   <li>赋值 / 复合赋值的右值（{@code a = 5/2;}，a 是 float）。</li>
	 * </ol>
	 * 表达式内部按**数值提升规则**传播"浮点上下文"：算术节点（+ - * /）只要结果是浮点
	 * （任一操作数是浮点，或外层上下文本来就是浮点），两侧操作数都视为浮点上下文 ——
	 * 所以 {@code var f: float = 5 / 2 * 1.0;} 里的 {@code 5/2} 也报。
	 * 三元两个分支沿用外层上下文；一元 +/- 透传。
	 * <p>
	 * **不传播**（各子树有自己的上下文，fail-open 不误报）：函数调用实参（形参类型可能是
	 * 任何东西）、下标表达式（恒为整数）、显式 cast（用户明确表达了意图）、比较/逻辑运算
	 * （bool 上下文）、lambda / 嵌套函数体。
	 * <p>
	 * 查存量用 {@code MALA_FLOATDIV_SCAN=1}（只打印不报错）。
	 */
	private void validateFloatContextIntDivision(){
		boolean scan=System.getenv("MALA_FLOATDIV_SCAN")!=null;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				// ① return：函数声明返回 float32/float64
				if(node instanceof FunctionDecl fd&&fd.code!=null
				   &&fd.returnType!=null&&fd.returnType.name!=null){
					String rt=yzrilyzr.mala.CodeUtil.typeNameOf(dict,fd.returnType);
					if(isFloatTypeName(rt)){
						scanReturnFloatDivision(fd,fd.code,rt,scan);
					}
					return;                           // 嵌套函数由它自己的 FunctionDecl 节点处理
				}
				// ② 赋值 / 复合赋值：目标类型是 float32/float64
				if(node instanceof BinaryExpr be&&isAssignOp(be.op)){
					String tt=inferExprType(symbolTable.stdDict,be.left);
					if(!isFloatTypeName(tt)) return;
					reportFloatDiv(be.right,"赋给浮点目标 '"+tt+"'",scan);
				}
			});
		}
		// ③ 变量/字段声明初始化器：在 C-47 的 walker 里顺带查（同一遍 walk，避免二次遍历）
		scanVarInitFloatDivision(scan);
	}
	/**
	 * 递归扫函数体里的 {@code return} 语句（C-55）。
	 * 嵌套 FunctionDecl / lambda 的 return 属于它自己的返回类型，不在这里查。
	 */
	private void scanReturnFloatDivision(FunctionDecl fd,ASTNode n,String rt,boolean scan){
		if(n==null) return;
		if(n instanceof FunctionDecl&&n!=fd) return;
		if(n.getType()==ASTType.LAMBDA_EXPR) return;
		if(n.getType()==ASTType.RETURN_STMT){
			assert n instanceof ReturnStatement;
			reportFloatDiv(((ReturnStatement)n).expr,"函数 '"
													 +(fd.name!=null?fd.name.value:"<匿名>")+"'（返回 '"+rt+"'）",scan);
			return;
		}
		for(ASTNode c: n.getChildren()) scanReturnFloatDivision(fd,c,rt,scan);
	}
	// ============================================================
	// 栈数组元素校验（malabehavior「数组」）：
	//   栈数组是 AST 语法糖 → stack_allocate + Array.wrap_ref，栈释放不调用析构，
	//   不能存对象引用。只允许基本值类型，或「无引用字段、无析构」的 struct 值类型。
	// ============================================================
	/**
	 * 声明初始化器的浮点除法检查（C-55）：遍历所有 VAR_STMT，声明类型是浮点才查。
	 */
	private void scanVarInitFloatDivision(boolean scan){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(node.getType()!=ASTType.VAR_STMT) return;
				ValueDeclStatement stmt=(ValueDeclStatement)node;
				if(stmt.values==null) return;
				for(ValueDeclarator v: stmt.values){
					if(v==null||v.initializer==null||v.type==null||v.type.name==null) continue;
					String declared=yzrilyzr.mala.CodeUtil.typeNameOf(dict,v.type);
					if(!isFloatTypeName(declared)) continue;
					reportFloatDiv(v.initializer,"变量 '"+v.name.value
												 +"'（声明类型 '"+declared+"'）",scan);
				}
			});
		}
	}
	/**
	 * 在表达式树里找"浮点上下文中的整数除法"，找到就报错（C-55 的报错落点）。
	 */
	private void reportFloatDiv(ASTNode expr,String where,boolean scan){
		if(expr==null) return;
		BinaryExpr div=findFloatContextIntDivision(expr,true);
		if(div==null) return;
		String src=div.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0);
		String msg=where+"中禁止整数除法：'"+src+"' 的两个操作数都是整数（结果截断），"
				   +"不能隐式转成浮点——请写浮点操作数（如 `5.0 / 2`）或显式 cast";
		if(scan){
			System.err.println("[floatdiv] "+symbolTable.getModuleName()+" "+symbolTable.currentSource
							   +": "+msg);
			return;
		}
		error(msg,div);
	}
	// ============================================================
	// 返回路径校验：声明了非 void 返回类型，所有执行路径都必须 return / throw
	// ============================================================
	/**
	 * 找表达式树里"浮点上下文中的整数除法"节点（C-55）；找不到返回 null。
	 * 上下文传播规则见 {@link #validateFloatContextIntDivision}。
	 */
	private BinaryExpr findFloatContextIntDivision(ASTNode e,boolean floatCtx){
		if(e==null) return null;
		switch(e.getType()){
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)e;
				String op=be.op;
				if(op==null) return null;
				// 比较 / 逻辑 / instanceof / 赋值：bool 或独立上下文，不传播
				if("instanceof".equals(op)||isComparisonOrLogic(op)) return null;
				String lt=inferExprType(symbolTable.stdDict,be.left);
				String rt=inferExprType(symbolTable.stdDict,be.right);
				// 与 Java 的整数除法警告同形：**两个操作数都是整型**才是整数除法。
				// `int / float` 是正常的浮点除法（结果由操作数类型决定，不截断）。
				boolean leftInt=isIntegerTypeName(lt);
				boolean rightInt=isIntegerTypeName(rt);
				// 整数 ÷ 整数 且外层期待浮点 → 命中。
				// `int / float` 本来就是浮点除法（`5 / 600.0` 是 0.008…），不报。
				if("/".equals(op)&&floatCtx&&leftInt&&rightInt) return be;
				// 结果是浮点（任一操作数浮点）→ 两个操作数都在浮点上下文里
				if(floatCtx&&(isFloatTypeName(lt)||isFloatTypeName(rt))){
					BinaryExpr r=findFloatContextIntDivision(be.left,true);
					if(r!=null) return r;
					return findFloatContextIntDivision(be.right,true);
				}
				return null;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)e;
				if(floatCtx&&fc.args!=null){
					for(ASTNode arg: fc.args.args){
						BinaryExpr r=findFloatContextIntDivision(arg,true);
						if(r!=null) return r;
					}
				}
				return null;
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)e;
				BinaryExpr r=findFloatContextIntDivision(te.trueExpr,floatCtx);
				if(r!=null) return r;
				return findFloatContextIntDivision(te.falseExpr,floatCtx);
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)e;
				if("-".equals(ue.op)||"+".equals(ue.op))
					return findFloatContextIntDivision(ue.operand,floatCtx);
				return null;
			}
			default:
				// 字面量 / 标识符 / 成员访问 / 调用 / 下标 / cast：叶子或独立上下文，不传播
				return null;
		}
	}
	/**
	 * `const x = ...` 声明的变量只允许**初始化一次**，之后任何赋值 / 复合赋值 / 自增自减都是
	 * 编译错误（malabehavior：const 是常量，不变量）。
	 * <p>
	 * 以前这条完全没校验：`const g = new Object(); g = new Object();` 能编过（顶层 const 的
	 * 运行期初始化本来就在 `_module_load_` 里发一条 store，再来一条就把它覆盖了，语义上
	 * "有多条初始化路径"）。标量 const 更糟：它没有 rw 槽，重赋值拖到链接期报
	 * 「未解析全局变量」。
	 * <p>
	 * 只查**标识符**目标（`x = ..` / `x += ..` / `x++`）。成员访问目标（`obj.CONST = ..`）
	 * 不在本条范围内（跨对象写在语义上同样非法，但那是另一条"只读成员"校验的事）。
	 * <p>
	 * **例外：const 字段在自己类型的构造函数体内可以赋值** —— 构造函数是实例字段唯一的
	 * 初始化路径。没有这条例外，std 里 `String` 的 `length/strData/hash`、`Array` 的 `arr`
	 * 全被误报：它们（`public const length: int;`）就是在每个构造函数里各赋一次，属于合法的
	 * first-assignment。判定见 {@link #inDeclaringCtor}：赋值点必须有 `ConstructorFuncDecl`
	 * 祖先，且该构造函数属于字段声明所在的类型（同一个 ClassDecl / StructDecl 节点）。
	 * 析构函数、普通方法、构造函数之外的一切赋值仍然报错。
	 * <p>
	 * 注意本例外**不覆盖**顶层 const 的"初始化路径"：用户规范里
	 * `const g_src_g;` + `_module_load_` 里 `g_src_g = new Object();` 是 **AST Lowering
	 * 的内部产物，不是可写的源码**，源码里 `const g = ..; g = ..;` 一律报错。
	 * 现在那个合成发生在 {@link NiuUuModuleLoadLowering}（S6，晚于本校验），注入的赋值节点
	 * 自带 {@link BinaryExpr#loweredInitAssign} 标记，本条校验见到标记直接跳过 ——
	 * 既不靠"校验跑得早"这种时序巧合，也不给源码开语法口子。
	 * <p>
	 * 排查用 {@code MALA_CONST_SCAN=1}（只打印不报错）。
	 */
	private void validateConstAssignment(){
		boolean scan=System.getenv("MALA_CONST_SCAN")!=null;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				ASTNode target=null;
				boolean plainAssign=false;
				switch(node.getType()){
					case EXPR_BINARY -> {
						BinaryExpr be=(BinaryExpr)node;
						// Lowering 注入的"常量初始化"赋值（`const g; ... g = ..`）：不是源码赋值
						if(be.loweredInitAssign) break;
						if(be.op!=null&&("=".equals(be.op)||isCompoundAssignOp(be.op))){
							target=be.left;
							plainAssign="=".equals(be.op);
						}
					}
					case EXPR_UNARY -> {
						UnaryExpr ue=(UnaryExpr)node;
						if("++".equals(ue.op)||"--".equals(ue.op)) target=ue.operand;
					}
					default -> {
					}
				}
				if(target==null) return;
				Symbol sym=null;
				String name=null;
				boolean thisField=false;
				if(target.getType()==ASTType.IDENTIFIER){
					Identifier id=(Identifier)target;
					sym=id.resolvedSymbol;
					name=id.value;
				}
				else if(target instanceof MemberAccessExpr ma
						&&ma.member!=null){
					sym=ma.member.resolvedSymbol;
					name=ma.member.value;
					thisField=ma.object instanceof ThisValue;
				}
				if(sym==null) return;
				boolean isConst=false;
				boolean inDeclaringCtor=false;
				if(sym instanceof VariableSymbol vs) isConst=vs.isConst||isConstTypedVar(vs);
				else if(sym instanceof FieldSymbol fs){
					// const 字段在**自己类型的构造函数体**里赋值 = 唯一的初始化路径，放行；
					// 但只有 `f = ..` / `this.f = ..` 算初始化 —— 复合赋值 / 自增自减要先读旧值，
					// 那时字段还是零值（C-53 的明确赋值分析也据此不认它们）。
					// `other.f = ..` 即使写在构造函数里也不是本对象的初始化路径。
					boolean isThisTarget=target.getType()==ASTType.IDENTIFIER||thisField;
					inDeclaringCtor=isThisTarget&&inDeclaringCtor(node,fs);
					isConst=fs.isConst&&!(plainAssign&&inDeclaringCtor);
				}
				if(!isConst) return;
				String msg=inDeclaringCtor
						?"const 字段 "+name+" 在构造函数里只能用 `"+name+" = 表达式;` 初始化"
						 +"（复合赋值 / 自增自减要先读旧值，那时字段还是零值）"
						:"不能给常量 "+name+" 赋值（const 只能初始化一次）";
				if(scan){
					System.err.println("[const] "+symbolTable.getModuleName()+" "
									   +symbolTable.currentSource+": "+msg);
					return;
				}
				error(msg,node);
			});
		}
	}
	/**
	 * 每个 {@code const} 实例字段都必须在**每个构造函数的每条可达路径**上被赋值一次
	 * （或在字段声明处写初始化器）。
	 * <p>
	 * 为什么必须查：const 字段只有一次写机会（C-50），漏写的那条路径上它保持对象分配时的
	 * 零值 —— `class C{ public const v: int; C(){} }` 里 `c.v` 永远是 0，而编译器完全不吭声。
	 * 这比"重复赋值"更隐蔽：读到 0 的路径通常是分支里的少数派（`String(data, encoding)`
	 * 只处理 UTF8，其它编码就漏了），测试跑不到就不会暴露。
	 * <p>
	 * 判定按"必然已初始化"集合传播（与 #14 局部引用明确赋值同一套思路）：
	 * <ul>
	 *   <li>字段级初始化器 / 构造函数初始值列表（`: f(expr)`）= 已初始化；</li>
	 *   <li>{@code this(...)} 构造委托 = 本构造函数不负责（被委托的那个单独检查）；</li>
	 *   <li>`f = expr` / `this.f = expr` 记为已初始化；复合赋值 / 自增自减不算（它们先读旧值，
	 *       由 C-50 报错）；</li>
	 *   <li>if/else 两分支取交集；无 else 时 false 路径按"未赋值"算；</li>
	 *   <li>while / for / for-each 体内可能 0 次执行 → 体内赋值**不**传播出来；</li>
	 *   <li>try/catch 取 try 与各 catch 的交集（异常可能在任何语句处抛出），finally 顺序执行；</li>
	 *   <li>return / throw / break / continue / goto 之后该路径不可达，不再要求。</li>
	 * </ul>
	 * 拿不准就放行（fail-open）：构造函数体里出现本方法不认识的语句（未来的新语法糖节点）时
	 * 整条构造函数放弃判定，只可能是"漏报"而不是"误报"。
	 * <p>
	 * 没有显式构造函数的类型：只有默认构造，字段级初始化器是唯一来源，缺了直接报错。
	 * 静态 const 不参与本分析（它不靠构造函数初始化），但**必须有初始化器** ——
	 * 否则 C-44 没有表达式可折叠，运行期读到的就是 rw 槽外的 0。
	 * <p>
	 * 排查用 {@code MALA_CONST_INIT_SCAN=1}（只打印不报错）。
	 */
	private void validateConstFieldInitialization(){
		boolean scan=System.getenv("MALA_CONST_INIT_SCAN")!=null;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				List<ConstructorFuncDecl> ctors;
				if(node instanceof ClassDecl cd) ctors=cd.constructors;
				else if(node instanceof StructDecl sd) ctors=sd.constructors;
				else return;
				TypeSymbol owner=typeSymbolOfDecl(node);
				if(owner==null||owner.isInterface||owner.isEnum) return;
				Map<String,Boolean> constFields=constInstanceFields(owner);
				// 静态 const 不靠构造函数初始化，但**必须有初始化器**：它的值来自 S1 的编译期
				// 折叠（C-44），没有初始化器就没有表达式可折 → 运行期只能读到 0。
				// （类里的 static const 记在 staticFields 里，带 isConst 标记；enum 成员才进
				//   staticConsts，那条路由 C-44 自己管。）
				for(FieldSymbol sf: owner.staticFields.values()) checkStaticConstInit(owner,sf,scan);
				for(FieldSymbol sf: owner.staticConsts.values()) checkStaticConstInit(owner,sf,scan);
				if(constFields.isEmpty()) return;
				if(ctors.isEmpty()){
					for(Map.Entry<String,Boolean> e: constFields.entrySet()){
						if(e.getValue()) continue;
						reportConstInit("const 字段 "+owner.name+"."+e.getKey()
										+" 没有初始化器，类型 "+owner.name
										+" 也没有构造函数（const 字段必须初始化）",node,scan);
					}
					return;
				}
				for(ConstructorFuncDecl cd: ctors) checkCtorConstInit(cd,constFields,scan);
			});
		}
	}
	/**
	 * 静态 const 字段必须有初始化器（值走 C-44 的编译期折叠，没有表达式可折就只能读 0）。
	 * <p>
	 * 只查"完全没写初始化器"这一种：写了但折不出来由 C-44 报错；写了字面量但类型是浮点
	 * （`static const x: float = 1.5;`）目前会静默落到 rw 槽，是另一个已知缺口（见 todo.md）。
	 */
	private void checkStaticConstInit(TypeSymbol owner,FieldSymbol sf,boolean scan){
		if(sf==null||!sf.isConst) return;
		if(sf.hasConstValue||sf.hasConstString) return;
		if(!(sf.declaration instanceof ValueDeclarator vd)||vd.initializer!=null) return;
		reportConstInit("静态 const 字段 "+owner.name+"."+sf.name
						+" 没有初始化器（静态 const 的值必须是编译期常量表达式，"
						+"否则只能读到 0 —— 运行期可变的常量请写 static var）",sf.declaration,scan);
	}
	/**
	 * 单个构造函数的 const 字段明确赋值检查（见 {@link #validateConstFieldInitialization}）。
	 */
	/** 构造函数体里是否有 `this(...)` 委托调用（初始化责任交给被委托构造函数） */
	private boolean containsThisDelegation(ASTNode n){
		if(n==null||n instanceof LambdaExpr) return false;
		// parser 把 `this(...)` 的 callee 解析成 VALUE_THIS（不是 Identifier "this"）
		if(n instanceof FunctionCall fc
		   &&(fc.callee instanceof ThisValue
			  ||(fc.callee instanceof Identifier id&&"this".equals(id.value)))) return true;
		for(ASTNode c: n.getChildren()) if(containsThisDelegation(c)) return true;
		return false;
	}
	private void checkCtorConstInit(ConstructorFuncDecl cd,
									Map<String,Boolean> constFields,boolean scan){
		ConstInitState st=new ConstInitState();
		boolean delegates=false;
		for(InitializerEntry ie: cd.initializers){
			if(ie==null||ie.name==null||ie.name.value==null) continue;
			String fn=ie.name.value;
			if("this".equals(fn)){
				delegates=true;                 // `this(...)`：初始化责任交给被委托的构造函数
				continue;
			}
			if(constFields.containsKey(fn)){
				if(!st.assigned.add(fn)) st.duplicates.add(fn);   // 同一初值列表写两次
			}
		}
		// 源码里的 `this(...)` 委托是构造函数体里的 FunctionCall，不是初始值列表项
		if(!delegates) delegates=containsThisDelegation(cd.code);
		for(Map.Entry<String,Boolean> e: constFields.entrySet()){
			if(e.getValue()){
				if(!st.assigned.add(e.getKey())) st.duplicates.add(e.getKey());
			}
		}
		boolean[] ok={true};
		if(delegates){
			// 委托构造函数不能同时用字段初始化器 / 初值列表（C++ 同样规则）
			st.duplicates.addAll(st.assigned);
			if(!st.duplicates.isEmpty()){
				reportConstInit("构造函数 "+ctorParamList(cd)+" 使用了 this(...) 委托，"
								+"不能再通过字段初始化器或初值列表初始化 const 字段: "
								+String.join(", ",st.duplicates),cd,scan);
			}
			return;
		}
		ciStmt(cd.code,st,constFields,ok);
		if(!ok[0]) return;                 // 不认识的语句：放弃判定（fail-open）
		if(!st.duplicates.isEmpty()){
			reportConstInit("const 字段 "+String.join(", ",st.duplicates)+" 在构造函数 "
							+ctorParamList(cd)+" 里被重复初始化（每个 const 字段只能赋值一次）",cd,scan);
			return;
		}
		if(!st.reachable) return;          // 所有路径都 return / throw
		StringBuilder missing=new StringBuilder();
		for(String f: constFields.keySet()){
			if(st.assigned.contains(f)) continue;
			if(missing.length()>0) missing.append(", ");
			missing.append(f);
		}
		if(missing.length()==0) return;
		reportConstInit("const 字段 "+missing+" 在构造函数 "+ctorParamList(cd)
						+" 里没有初始化（const 字段必须在每个构造函数的每条路径上被赋值一次，"
						+"或在字段声明处写初始化器）",cd,scan);
	}
	// ============================================================
	// 默认参数值（C-33）：声明侧校验
	// ============================================================
	/**
	 * const 字段明确赋值的语句流传播（只在构造函数体内用）。
	 * <p>
	 * 不负责读检查（那是 #14 的事），只回答"走到这里为止，哪些 const 字段一定被赋过值"。
	 */
	private void ciStmt(ASTNode n,ConstInitState st,Map<String,Boolean> constFields,boolean[] ok){
		if(n==null||!ok[0]||!st.reachable) return;
		switch(n.getType()){
			case BLOCK:{
				for(ASTNode c: ((CodeBlock)n).nodes) ciStmt(c,st,constFields,ok);
				return;
			}
			case IF_STMT:{
				IfStatement s=(IfStatement)n;
				ConstInitState thenSt=st.copy();
				ciStmt(s.thenPart,thenSt,constFields,ok);
				if(s.elsePart!=null){
					ConstInitState elseSt=st.copy();
					ciStmt(s.elsePart,elseSt,constFields,ok);
					thenSt.mergeAnd(elseSt);
				}
				else{
					thenSt.mergeAnd(st);        // 无 else：false 路径 = 分支前状态
				}
				st.become(thenSt);
				return;
			}
			case WHILE_STMT:{
				ConstInitState bodySt=st.copy();
				ciStmt(((WhileStatement)n).body,bodySt,constFields,ok);
				return;                          // 可能 0 次执行：体内赋值不传播出来
			}
			case FOR_STMT:{
				ConstInitState bodySt=st.copy();
				ciStmt(((ForStatement)n).body,bodySt,constFields,ok);
				return;
			}
			case FOR_EACH_STMT:{
				ConstInitState bodySt=st.copy();
				ciStmt(((ForEachStatement)n).body,bodySt,constFields,ok);
				return;
			}
			case TRY_STMT:{
				TryStatement s=(TryStatement)n;
				ConstInitState trySt=st.copy();
				if(s.tryBlock!=null){
					for(ASTNode c: s.tryBlock.nodes) ciStmt(c,trySt,constFields,ok);
				}
				for(CatchCause cc: s.catchCauses){
					ConstInitState cs=st.copy();     // 异常可能在 try 的第一条语句前就抛
					if(cc.block!=null){
						for(ASTNode c: cc.block.nodes) ciStmt(c,cs,constFields,ok);
					}
					trySt.mergeAnd(cs);
				}
				st.become(trySt);
				if(s.finallyBlock!=null){
					for(ASTNode c: s.finallyBlock.nodes) ciStmt(c,st,constFields,ok);
				}
				return;
			}
			case RETURN_STMT:
			case THROW_STMT:
			case BREAK_STMT:
			case CONTINUE_STMT:
			case GOTO_STMT:
				st.reachable=false;              // 路径到此终止
				return;
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)n;
				// 只认 `=`：复合赋值（`f += ..`）先读旧值，不能算"初始化"，交给 C-50 报错
				if("=".equals(be.op)){
					String f=constFieldTarget(be.left,constFields);
					if(f!=null){
						if(!st.assigned.add(f)) st.duplicates.add(f);
					}
				}
				return;
			}
			case MATCH_EXPR:{
				// C-184：`match` 语句以前落进 default → ok=false → 整条构造函数放弃
				// const 明确赋值判定（漏报）。按分支做 AND 合并；没有 default 时
				// 还要和分支前状态合并（可能一个 case 都不匹配）。
				MatchExpr me=(MatchExpr)n;
				ConstInitState merged=null;
				boolean hasDefault=false;
				for(MatchCase c: me.cases){
					ConstInitState cs=st.copy();
					ciStmt(c.value,cs,constFields,ok);
					if(c.isDefault) hasDefault=true;
					if(merged==null) merged=cs;
					else merged.mergeAnd(cs);
				}
				if(merged==null) return;
				if(!hasDefault) merged.mergeAnd(st);
				st.become(merged);
				return;
			}
			// 与 const 字段初始化无关的语句：顺序执行，状态不变
			case VAR_STMT:
			case FUNC_CALL:
			case EXPR_UNARY:
			case EXPR_TERNARY:
			case EXPR_NEW:
			case SUBSCRIPT_EXPR:
			case STATIC_CAST:
			case DELETE_STMT:
			case LAMBDA_EXPR:
			case IDENTIFIER:
			case VALUE_NULL:
			case MEMBER_ACCESS:
				return;
			default:
				// C-184：不认识的节点不再整条放弃判定（那会静默放过未初始化的 const
				// 字段）。把它当普通表达式容器递归下去：内部若有对 const 字段的
				// 赋值仍然会被看见；没有子节点则等价于"无关语句"。
				for(ASTNode c: n.getChildren()) ciStmt(c,st,constFields,ok);
		}
	}
	/**
	 * 按 AST 节点同一性找类型符号（模板类型的多个实例共享同一个声明节点，取第一个）。
	 */
	private TypeSymbol typeSymbolOfDecl(ASTNode decl){
		if(decl==null) return null;
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t.declaration==decl) return t;
		}
		return null;
	}
	private void reportConstInit(String msg,ASTNode where,boolean scan){
		if(scan){
			System.err.println("[const-init] "+symbolTable.getModuleName()+" "
							   +symbolTable.currentSource+": "+msg);
			return;
		}
		error(msg,where);
	}
	/**
	 * `new T(实参)` / `T(实参)` 必须能找到匹配的构造函数。
	 * <p>
	 * 以前这条完全没校验：IR 的 {@code genNew} / {@code genConstructCall} 在
	 * {@code resolveStructCtor} 返回 null 时**静默跳过构造调用**（对象照常分配、字段保持
	 * 默认值），于是 `new Box(1, 2)`（Box 只有 `Box(int)`）能编译通过，运行期拿到一个
	 * 没初始化的对象；`new NoCtor(5)` 的实参被直接丢弃。
	 * <p>
	 * 这里做**存在性 + 签名**校验：实参个数要落在某个构造函数 `[必填, 总数]` 区间内，
	 * 实参类型也要能被它接受（字面量 / 推不出类型 / 模板形参按 wildcard 放行，见
	 * {@link #ctorTypesOk}）。IR 侧 `resolveStructCtor` 同步改成解析不到就硬错误
	 * （模板实例 / 跨模块等 S2 看不到的路径兜底）。
	 */
	private void validateConstructorCalls(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				switch(node.getType()){
					case EXPR_NEW -> checkNewConstructor((NewExpr)node);
					case FUNC_CALL -> checkConstructCall((FunctionCall)node);
					default -> {
					}
				}
			});
		}
	}
	/**
	 * 安全访问链接收者校验：`?.` 只能用在 class 对象或原始指针上（只有这些值可以为 null）。
	 * parser 保证语法位置只能出现在 `.member` / `[index]`。
	 */
	private void validateSafeAccessReceivers(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(node.getType()!=ASTType.EXPR_TERNARY) return;
				TernaryExpr te=(TernaryExpr)node;
				if(!te.safeAccess||te.safeAccessReceiver==null) return;
				ASTNode recv=te.safeAccessReceiver;
				if(recv.getType()==ASTType.VALUE_NULL){
					error("安全访问 `?.` 的接收者不能是 null 字面量",recv);
					return;
				}
				String rt=inferExprType(symbolTable.stdDict,recv);
				if(rt==null||"auto".equals(rt)||"void".equals(rt)) return;
				String n=normalizeTypeName(rt);
				if(n.endsWith("&")){
					error("安全访问 `?.` 的接收者不能是非空引用 "+rt+"（只有 class 对象或原始指针可以为 null）",recv);
					return;
				}
				if(n.endsWith("*")) return;   // 原始指针
				if(yzrilyzr.mala.CodeUtil.isPrimitiveType(n)){
					error("安全访问 `?.` 的接收者必须是 class 对象或原始指针，当前是 "+rt,recv);
					return;
				}
				TypeSymbol ts=symbolTable.getType(stripGenerics(n));
				if(ts!=null&&(ts.isStruct||ts.isEnum)){
					error("安全访问 `?.` 的接收者必须是 class 对象或原始指针，struct/enum 值不能为 null："
						  +rt,recv);
				}
			});
		}
	}
	private void validateVarArgParameters(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				ParameterList pl=null;
				String what=null;
				if(node instanceof FunctionDecl fd){
					pl=fd.arguments;
					what=fd.name!=null?fd.name.value:"<匿名函数>";
				}
				else if(node instanceof ConstructorFuncDecl cd){
					pl=cd.arguments;
					what="构造函数";
				}
				if(pl==null||pl.params.isEmpty()) return;
				for(int i=0;i<pl.params.size();i++){
					Parameter p=pl.params.get(i);
					if(p==null||!p.isVarArg) continue;
					String pn=p.name!=null?p.name.value:"?";
					if(i!=pl.params.size()-1){
						error(what+" 的变长形参 "+pn
							  +" 必须是参数表的**最后一位**（不定长的实参只能在末尾打包）",p);
					}
					if(p.defVal!=null){
						error(what+" 的变长形参 "+pn
							  +" 不能带默认值：不传实参时它已经是空数组，默认值无法表达",p);
					}
				}
			});
		}
	}
	/**
	 * 栈数组元素类型是否安全（基本值类型 / 无引用无析构 struct；递归判定 struct 字段）。
	 */
	private boolean isSafeStackArrayElem(String typeName,Set<String> visiting){
		if(typeName==null) return false;
		String n=normalizeTypeName(typeName);
		if(n.endsWith("&")||n.endsWith("*")||n.endsWith("[]")) return false;
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(n)) return true;
		TypeSymbol ts=symbolTable.getType(stripGenerics(n));
		if(ts==null) return false;
		if(ts.isEnum) return yzrilyzr.mala.CodeUtil.isPrimitiveType(normalizeTypeName(ts.enumValueType));
		if(!ts.isStruct) return false;   // class / interface 都是引用类型
		if(!visiting.add(ts.name)) return true;   // 递归结构（自引用）按已访问处理，避免死循环
		try{
			// 无析构：AST 声明没有 destructor，或符号 methods 里没有 <destroy>
			if(ts.declaration instanceof StructDecl sd&&sd.destructor!=null) return false;
			if(ts.methods.containsKey("<destroy>")) return false;
			for(FieldSymbol f: ts.fields.values()){
				if(f==null||f.typeName==null) continue;
				if(!isSafeStackArrayElem(f.typeName,visiting)) return false;
			}
			return true;
		}finally{
			visiting.remove(ts.name);
		}
	}
	private void validateStackArrayElements(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				// 栈数组在 EarlyLowering 已降级为：
				//   var __sa_X: T* = cast<T*>(__niuuu_stack_allocate(__niuuu_sizeof(T) * N));
				//   var a: Array<T> = Array<T>.wrap_ref(__sa_X, N);
				// 由 __sa_ 隐藏指针变量精确识别栈数组降级产物（不会误伤用户显式 wrap_ref）。
				if(!(node instanceof ValueDeclStatement vds)||vds.values==null) return;
				for(ValueDeclarator vd: vds.values){
					if(vd==null||vd.name==null||vd.name.value==null) continue;
					String vn=vd.name.value;
					if(!vn.startsWith("__sa_")) continue;
					if(vd.type==null||!vd.type.isRawPtr) continue;
					if(!(vd.initializer instanceof StaticCast sc)||sc.expr==null) continue;
					if(!(sc.expr instanceof FunctionCall fc)||fc.callee==null
					   ||!(fc.callee instanceof Identifier fid)
					   ||!"__niuuu_stack_allocate".equals(fid.value)) continue;
					// 元素类型从 cast 的指针目标取（去掉 *）
					String base=sc.type!=null&&sc.type.name!=null?sc.type.name.value:null;
					if(base==null) continue;
					String elemType=base.startsWith(dict.req(StdTranslateDict.K_ARRAY_NAME))?base
							:yzrilyzr.mala.CodeUtil.typeNameOf(dict,sc.type).replaceAll("\\*+$","");
					if(!isSafeStackArrayElem(elemType,new HashSet<>())){
						error("栈数组的元素类型 `"+elemType+"` 不安全：栈数组不能存对象引用，"
							  +"也不能存含引用字段或需要析构的 struct（栈释放不调用析构）",vd);
					}
				}
			});
		}
	}
	/**
	 * `public override fn readAll(): byte[]{}` —— 声明了 `byte[]` 却给了**空函数体**，
	 * 以前能编过，运行期执行到函数末尾会返回栈上未初始化值（读到什么全看运气）。
	 * 这里做**保守**的"必返回"分析，覆盖：
	 * <ul>
	 *   <li>`return` / `throw` → 该路径必返回；</li>
	 *   <li>语句块：任一语句必返回 → 整块必返回（`return` 之后的语句是死代码）；</li>
	 *   <li>`if/else`：两个分支都必返回才算（缺 `else` 就一定还有一条"什么都不做"的路径）；</li>
	 *   <li>`try`：`finally` 必返回，或（`try` 块与**每个** catch 都必返回）；</li>
	 *   <li>`while(true)` / `for(;;)` 且体内没有跳出本层的 `break` → 必返回。</li>
	 * </ul>
	 * 判断不出来的一律当成"可能没返回"（fail-closed），但只在**最终仍可能落到函数末尾**时
	 * 报错，所以 `if(...) return x; return y;` 这类不会误报。
	 * 无体的声明（接口方法 / `native` / `virtual fn f();`）不检查。
	 */
	private void validateReturnPaths(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(!(node instanceof FunctionDecl fd)) return;
				if(fd.code==null) return;                       // 无体：接口/native 声明
				// 接口里的 `virtual fn f(): E{}` 是**默认实现**（可为空壳，等实现类覆盖），
				// 语言允许它没有返回值语义（malabehavior「接口方法三形态」）。
				if(insideInterfaceDecl(fd)) return;
				if(fd.returnType==null||fd.returnType.name==null) return;
				String rt=fd.returnType.name.value;
				if(rt==null||rt.isEmpty()) return;
				if("void".equals(stripGenerics(rt))) return;
				if(nodeMustReturn(fd.code)) return;
				String name=fd.name!=null?fd.name.value:"<匿名函数>";
				String rtShow=rt+(fd.returnType.isArr?"[]":"")+(fd.returnType.isRefer?"&":"");
				error("函数 "+name+" 声明返回 '"+rtShow+"'，但存在没有返回值的执行路径"
					  +"（空函数体 / if 缺 else / 循环可能一次都不执行）——"
					  +"请补 `return`，或把返回类型改成 void",fd.name!=null?fd.name:fd);
			});
		}
	}
	/**
	 * 声明是否位于 `interface` 内部（接口方法 / 默认虚方法）。
	 */
	private boolean insideInterfaceDecl(ASTNode n){
		for(ASTNode p=n!=null?n.parent:null;p!=null;p=p.parent){
			if(p instanceof yzrilyzr.niuuu.parser.nodes.InterfaceDecl) return true;
		}
		return false;
	}
	/**
	 * 该语句是否**必然**让控制流离开函数（return / throw / 无限循环）。
	 */
	private boolean nodeMustReturn(ASTNode n){
		if(n==null) return false;
		switch(n.getType()){
			case RETURN_STMT:
			case THROW_STMT:
				return true;
			case BLOCK:{
				CodeBlock b=(CodeBlock)n;
				if(b.nodes==null) return false;
				for(ASTNode s: b.nodes) if(nodeMustReturn(s)) return true;
				return false;
			}
			case IF_STMT:{
				IfStatement i=(IfStatement)n;
				return nodeMustReturn(i.thenPart)
					   &&nodeMustReturn(i.elsePart);
			}
			case TRY_STMT:{
				TryStatement t=(TryStatement)n;
				if(nodeMustReturn(t.finallyBlock)) return true;
				if(!nodeMustReturn(t.tryBlock)) return false;
				for(CatchCause c: t.catchCauses){
					if(c==null||!nodeMustReturn(c.block)) return false;
				}
				return true;
			}
			case WHILE_STMT:{
				WhileStatement w=(WhileStatement)n;
				return isAlwaysTrue(w.condition)&&!hasLoopBreak(w.body,0);
			}
			case FOR_STMT:{
				ForStatement f=(ForStatement)n;
				// `for(;;)` 与 `for(; true; )` 是无限循环；带步进也可能永远为真，不猜
				return (f.condition==null||isAlwaysTrue(f.condition))&&!hasLoopBreak(f.body,0);
			}
			default:
				return false;
		}
	}
	private boolean isAlwaysTrue(ASTNode cond){
		if(cond==null) return true;               // `for(;;)`
		if(cond.getType()==ASTType.LITERAL_BOOL){
			return ((yzrilyzr.niuuu.parser.nodes.BooleanLiteral)cond).value;
		}
		if(cond.getType()==ASTType.LITERAL_NUMBER){
			String v=((yzrilyzr.niuuu.parser.nodes.NumberLiteral)cond).value;
			return "1".equals(v);
		}
		return false;
	}
	/**
	 * 体内是否有跳出**本层循环**的 break（嵌套循环里的 break 只跳它自己那层）。
	 */
	private boolean hasLoopBreak(ASTNode n,int loopDepth){
		if(n==null) return false;
		if(n.getType()==ASTType.BREAK_STMT&&loopDepth==0) return true;
		if(n.getType()==ASTType.WHILE_STMT||n.getType()==ASTType.FOR_STMT
		   ||n.getType()==ASTType.FOR_EACH_STMT){
			loopDepth++;
		}
		for(ASTNode c: n.getChildren()){
			if(hasLoopBreak(c,loopDepth)) return true;
		}
		return false;
	}
	/**
	 * 默认参数值按**调用点求值**（用户 2026-11-09 裁定）：`f(1)` 等价于 `f(1, 7)`，
	 * 默认表达式在调用方求值（IR 侧 `fillDefaultArgs` 补到实参表尾部）。因此声明必须满足：
	 * <ol>
	 *   <li><b>默认值只能出现在尾部</b>：`fn f(a: int = 1, b: int)` 无法表达"只传 b"，
	 *       而按个数补实参会把 b 的实参错绑到 a 上（编过、值错），直接报错；</li>
	 *   <li><b>默认值不能引用形参</b>：`fn f(a: int, b: int = a)` 在调用点求值时 a 还不存在，
	 *       形参名会解析到调用方的同名变量/字段（静默取错值）。</li>
	 * </ol>
	 * 只校验本模块的声明；跨模块的默认值由声明模块自己的 S2 负责。
	 */
	private void validateDefaultParameters(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				ParameterList pl=null;
				String what=null;
				if(node instanceof FunctionDecl fd){
					pl=fd.arguments;
					what=fd.name!=null?fd.name.value:"<匿名函数>";
				}
				else if(node instanceof ConstructorFuncDecl cd){
					pl=cd.arguments;
					what="构造函数";
				}
				if(pl!=null&&!pl.params.isEmpty()) checkDefaultParams(pl,what);
			});
		}
	}
	private void checkDefaultParams(ParameterList pl,String what){
		boolean seenDefault=false;
		java.util.Set<String> names=new java.util.HashSet<>();
		for(Parameter p: pl.params){
			if(p!=null&&p.name!=null&&p.name.value!=null) names.add(p.name.value);
		}
		for(Parameter p: pl.params){
			if(p==null) continue;
			if(p.defVal==null){
				if(seenDefault){
					error(what+" 的形参 "+(p.name!=null?p.name.value:"?")
						  +" 没有默认值，但它前面的形参有默认值：默认值只能出现在**参数表尾部**"
						  +"（否则省略的实参无法对应到正确的形参）",p);
				}
				continue;
			}
			seenDefault=true;
			checkDefaultExprRefs(p,names,what);
		}
	}
	/**
	 * 默认表达式里不能出现本函数的形参名（调用点求值：那个位置没有形参）
	 */
	private void checkDefaultExprRefs(Parameter p,java.util.Set<String> paramNames,String what){
		p.defVal.visit(n->{
			if(n.getType()!=ASTType.IDENTIFIER) return true;
			Identifier id=(Identifier)n;
			if(id.value==null||!paramNames.contains(id.value)) return true;
			// `x.f` / `T.f` 里的成员名不是变量引用
			if(n.parent instanceof MemberAccessExpr ma&&ma.member==id) return true;
			// S1 会把形参名绑成 variable/param 符号（本模块内可见），所以只要**名字**命中
			// 形参名且不是成员名位置就拦下（fail-closed：同名全局变量可改用限定名/重载绕开）
			error(what+" 的形参 "+(p.name!=null?p.name.value:"?")
				  +" 的默认值不能引用形参 '"+id.value
				  +"'：默认参数值在**调用点**求值，那里没有形参（请改用常量/字面量或改成重载）",p);
			return true;
		});
	}
	/**
	 * `new T(...)`：`newraw` 与 `new T[n]` 不是构造调用
	 */
	private void checkNewConstructor(NewExpr n){
		if(n==null||n.isRaw||n.type==null||n.type.name==null||n.type.isArr) return;
		TypeSymbol ts=constructorOwnerOf(n.type);
		if(ts!=null) checkConstructorArity(ts,n.args,n);
	}
	/**
	 * `T(...)` 构造表达式（与 `new T(...)` 等价）。变量/参数/字段当函数用（闭包、函数指针）
	 * 不是构造调用；`this(...)` 构造委托由 IR 解析（解析不到会硬错误）。
	 */
	private void checkConstructCall(FunctionCall fc){
		if(fc==null||fc.callee==null) return;
		TypeSymbol ts;
		if(fc.callee.getType()==ASTType.IDENTIFIER){
			Identifier id=(Identifier)fc.callee;
			if(id.resolvedSymbol instanceof VariableSymbol||id.resolvedSymbol instanceof FieldSymbol
			   ||id.resolvedSymbol instanceof ParamSymbol) return;
			if(id.value==null||"this".equals(id.value)) return;
			ts=constructorOwnerOf(null,id.value);
		}
		else if(fc.callee.getType()==ASTType.TYPE_INFO){
			ts=constructorOwnerOf((TypeInfo)fc.callee);
		}
		else return;
		if(ts!=null) checkConstructorArity(ts,fc.args,fc);
	}
	// ============================================================
	// 运算符重载声明校验（用户口径）
	// ============================================================
	private TypeSymbol constructorOwnerOf(TypeInfo ti){
		if(ti==null||ti.name==null) return null;
		return constructorOwnerOf(yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti),ti.name.value);
	}
	/**
	 * 构造调用的目标类型：优先模板实例类型（`Array<int>`）；S3 物化之前实例类型还不在
	 * 符号表里时回退到模板本体（构造函数的形参个数不随实例化改变）。
	 * 枚举 / typealias 不是可构造的实体，直接不校验；接口交给 checkConstructorArity
	 * 报"不能实例化"（根类型 Object 例外）。
	 */
	private TypeSymbol constructorOwnerOf(String fullName,String baseName){
		TypeSymbol ts=fullName!=null?symbolTable.getType(fullName):null;
		if(ts==null&&baseName!=null) ts=symbolTable.getType(baseName);
		if(ts==null||ts.isEnum||ts.aliasTarget!=null) return null;
		return ts;
	}
	/**
	 * 构造函数存在性 + 签名匹配：实参个数要落在某个构造函数的 `[必填形参个数, 形参总数]`
	 * 区间内，且实参类型要能被该构造函数接受。
	 * <p>
	 * 类型判定对**字面量实参**与**推不出类型**的实参放行（wildcard）：
	 * S3 物化前 `new String("x", UTF8)` 的字面量推断成 String 而形参是 `byte*`，
	 * 严格匹配会误报。模板形参（`T` / `T*` / `Array<T>`）同样放行。
	 */
	private void checkConstructorArity(TypeSymbol ts,ArgumentList args,ASTNode site){
		if(ts.isInterface&&!isRootObjectType()){
			error("接口 "+ts.name+" 不能实例化（接口没有构造函数）；请用实现它的具体类"
				  +"（例如 throw new RuntimeException(\"...\")）",site);
			return;
		}
		List<FunctionSymbol> ctors=new ArrayList<>();
		for(FunctionSymbol m: ts.methods.values()){
			if(m!=null&&"<init>".equals(m.originalName)) ctors.add(m);
		}
		List<ASTNode> argNodes=args==null||args.args==null?Collections.emptyList():args.args;
		int argc=argNodes.size();
		if(ctors.isEmpty()){
			// 外部类型的方法表只保证导出成员，构造函数可能没带过来 → 不误报
			if(argc>0&&ts.fromModule==null){
				error("类型 "+ts.name+" 没有可调用的构造函数：它没有声明任何构造函数，只能写 new "
					  +ts.name+"()（实参 "+argc+" 个）",site);
			}
			return;
		}
		boolean arityOk=false;
		FunctionSymbol inaccessible=null;
		for(FunctionSymbol c: ctors){
			if(!ctorArityOk(c,argc)) continue;
			arityOk=true;
			if(!ctorTypesOk(c,argNodes,ts,site)) continue;
			if(constructorAccessible(c)) return;
			if(inaccessible==null) inaccessible=c;
		}
		if(inaccessible!=null){
			error("构造函数不可访问：类型 "+ts.name+" 的 "+constructorSig(ts,inaccessible)
				  +" 是 private，仅声明它的源文件 "+(inaccessible.sourceName!=null?inaccessible.sourceName:"?")
				  +" 内可见",site);
			return;
		}
		StringBuilder sb=new StringBuilder();
		for(FunctionSymbol c: ctors){
			if(sb.length()>0) sb.append("、");
			sb.append(ts.simpleName!=null?ts.simpleName:ts.name).append("(");
			for(int i=0;i<c.params.size();i++){
				if(i>0) sb.append(", ");
				sb.append(c.params.get(i).typeName);
			}
			sb.append(")");
		}
		if(!arityOk){
			error("类型 "+ts.name+" 没有匹配的构造函数（实参 "+argc+" 个）；可用构造："+sb,site);
			return;
		}
		StringBuilder at=new StringBuilder();
		for(ASTNode a: argNodes){
			if(at.length()>0) at.append(", ");
			String t=inferExprType(symbolTable.stdDict,a);
			at.append(t!=null?t:"?");
		}
		error("类型 "+ts.name+" 没有匹配的构造函数：实参类型 ["+at+"]；可用构造："+sb,site);
	}
	// ============================================================
	// 接口完整性校验（纯虚必须实现，默认函数可不实现）
	// ============================================================
	/**
	 * Object 是接口，不能实例化（`new Object()` 应报"接口不能实例化"）。
	 * 所有类型（含根 Object）一律参与该判定 —— 恒 false。
	 */
	private boolean isRootObjectType(){
		return false;
	}
	/**
	 * 构造函数的文件级可见性：public 恒可访问；private 仅声明源文件可访问。
	 * 没有 sourceName 的符号（合成/旧摘要）放行。
	 */
	private boolean constructorAccessible(FunctionSymbol c){
		if(c==null||c.isPublic) return true;
		if(c.sourceName==null) return true;
		String cur=symbolTable.currentSource;
		return cur==null||cur.equals(c.sourceName);
	}
	/**
	 * 实参类型能否被该构造函数接受。字面量 / 推不出类型 / 模板形参三类实参按 wildcard 处理
	 * （把待检类型换成形参自己的类型，等价于"这一位总是匹配"），其余按真实类型走
	 * {@link FunctionSymbol#matches}。
	 * <p>
	 * 变长形参：超出的实参位置按**元素类型**判（`ctor.params.get(va)` 是 `Array&lt;elem&gt;`），
	 * 并把待检类型兜成元素类型 —— S2 这里只做"能不能调"的存在性判断，
	 * 精确裁决留给 IR（那里有真实实参类型）。
	 */
	private boolean ctorTypesOk(FunctionSymbol c,List<ASTNode> argNodes,TypeSymbol owner,ASTNode site){
		int va=c.varArgIndex();
		// C-184：构造点带显式模板实参（`Box<int>("str")`）时，形参里的 T 已经定型。
		// 以前这里仍把字面量/模板形参当 wildcard 放过，IR 单态化后按 int 槽存下 String
		// 引用 → 运行期打印出垃圾。先把实参代入形参类型，再决定是否 wildcard。
		Map<String,String> subst=ctorTemplateSubst(owner,site);
		List<String> probe=new ArrayList<>(argNodes.size());
		for(int i=0;i<argNodes.size();i++){
			if(i>=c.params.size()&&va<0) return false;
			// 落在变长形参的"元素区"时，形参槽一律取变长那一位
			int pi=(va>=0&&i>va)?va:Math.min(i,c.params.size()-1);
			ParamSymbol p=c.params.get(pi);
			ASTNode a=argNodes.get(i);
			String at=inferExprType(symbolTable.stdDict,a);
			String slot=p.typeName;
			boolean concreteSubst=false;
			if(subst!=null&&!subst.isEmpty()&&slot!=null){
				String replaced=SemanticUtil.substituteType(slot,subst);
				if(replaced!=null&&!replaced.equals(slot)){
					slot=replaced;
					concreteSubst=true;
				}
			}
			boolean wildcard=at==null||"auto".equals(at)||"null".equals(at)
							 ||(!concreteSubst&&isLiteralCtorArg(a))
							 ||isTemplateParamType(slot,owner)
							 ||isBareGenericType(at)||isUnsubstitutedTemplateArg(a,at);
			// 形参模板参数已被调用点实参定型：直接用具体 slot 做 assignability 检查。
			// 不能再交给 c.matches —— 它按原始形参 "T" 比，会把具体实参判成不匹配。
			if(concreteSubst&&!wildcard
			   &&!FunctionSymbol.isAssignable(symbolTable.stdDict,at,slot,symbolTable)) return false;
			// 落在变长形参上：实参不是数组 → 按**元素类型**比（`new Logger(1,2,3)`）；
			// 实参本来就是数组 → 整数组转发，按数组类型比（`new Logger(arr)`）。
			if(va>=0&&i>=va){
				String elem=FunctionSymbol.varArgElementType(slot,symbolTable);
				// 实参本身是否已是数组（整数组转发）：字典数组名 Array<E> 或 T[]。
				// 用字典真实名判断，不能用 HardEncoded 代号（自定义 std 下数组名是 SharedArray）。
				String an=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);
				boolean asArray=at!=null&&(at.startsWith(an+"<")||at.endsWith("[]"));
				if(elem!=null&&!asArray) slot=elem;
			}
			probe.add(wildcard?slot:at);
		}
		if(subst!=null&&!subst.isEmpty()) return true;   // 本循环已按具体 slot 逐位校验
		return c.matches(probe,symbolTable);
	}
	/**
	 * 构造点的显式模板实参 → 形参模板参数替换表（`Box<int>(x)` ⇒ T→int32）。
	 * 拿不到完整实参时返回空表，调用方继续按 wildcard 放行（S3 再裁决）。
	 */
	private Map<String,String> ctorTemplateSubst(TypeSymbol owner,ASTNode site){
		if(owner==null) return null;
		String full=null;
		if(site instanceof FunctionCall fc&&fc.callee instanceof TypeInfo ti)
			full=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti);
		else if(site instanceof NewExpr ne&&ne.type!=null)
			full=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ne.type);
		if(full==null) full=owner.name;
		Map<String,String> subst=new LinkedHashMap<>();
		int lt=full==null?-1:full.indexOf('<');
		if(lt<0||!full.endsWith(">")) return subst;
		List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(
				full.substring(lt+1,full.length()-1));
		List<String> tps=new ArrayList<>(owner.templateParams);
		if(tps.isEmpty()){
			TypeSymbol raw=symbolTable.getTypeRaw(stripGenerics(owner.name));
			if(raw!=null) tps.addAll(raw.templateParams);
		}
		for(int i=0;i<tps.size()&&i<args.size();i++){
			if(args.get(i)!=null) subst.put(tps.get(i),args.get(i).trim());
		}
		return subst;
	}
	/**
	 * 裸模板类型名（`Array` 而不是 `Array&lt;byte&gt;`）：S2 有些推断路径只拿到裸名
	 * （成员访问取 `resolvedType.name.value`），拿它做签名匹配会误报 → 不参与判定。
	 */
	private boolean isBareGenericType(String typeName){
		if(typeName==null||typeName.indexOf('<')>=0) return false;
		TypeSymbol t=symbolTable.getType(typeName);
		return t!=null&&!t.templateParams.isEmpty();
	}
	/**
	 * C-171：实参是**模板函数调用**、且 S2 推断出的类型里仍含未单态化的模板形参
	 * （`new MyClassBB(test2(a))` 里 `test2(a)` 在 S2 推断成 `T`，而 `test2&lt;T&gt;(v:T):T`
	 * 要到 S2.1 才按实参 `a: MyClassAA` 单态化成 `MyClassAA`）。
	 * <p>
	 * 模板形参当真实类型去匹配构造函数形参会误报「没有匹配的构造函数：实参类型 [T]」。
	 * 这里只在"调用确实是模板函数 + 推断类型含它自己的形参名"这一窄条件下放行，
	 * 精确裁决交给 IR（那时已有单态化后的真实实参类型）。返回非模板函数 / 返回类型
	 * 不含形参（如 `fn f&lt;T&gt;(x:T):int`）的不放行，仍参与正常类型匹配。
	 */
	private boolean isUnsubstitutedTemplateArg(ASTNode a,String at){
		if(at==null) return false;
		Symbol s=null;
		if(a instanceof FunctionCall fc){
			if(fc.callee instanceof Identifier id) s=id.resolvedSymbol;
			else if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null) s=ma.member.resolvedSymbol;
		}
		if(!(s instanceof FunctionSymbol fs)) return false;
		java.util.Collection<String> tps=fs.templateParams;
		// 调用点可能绑 ScopeBuilder 占位符号（templateParams 为空），
		// 真实模板参数声明在 FunctionDecl 上（与 inferExprType 的回退同源）。
		if(tps.isEmpty()&&fs.declaration instanceof FunctionDecl fd&&!fd.templateTypeName.isEmpty()){
			java.util.List<String> names=new ArrayList<>();
			for(TypeInfo ti: fd.templateTypeName) if(ti!=null&&ti.name!=null) names.add(ti.name.value);
			tps=names;
		}
		if(tps.isEmpty()) return false;
		for(String tp: tps){
			if(tp==null||tp.isEmpty()) continue;
			// 完整标识符边界匹配（覆盖 `T` / `T*` / `Array<T>` 等复合形态）
			if(java.util.regex.Pattern.compile("(^|[^A-Za-z0-9_])"+java.util.regex.Pattern.quote(tp)
											   +"([^A-Za-z0-9_]|$)").matcher(at).find()) return true;
		}
		return false;
	}
	/**
	 * 形参类型里是否含所属类型的模板参数（`T` / `T*` / `Array<T>`）→ 不参与类型判定
	 */
	private boolean isTemplateParamType(String paramType,TypeSymbol owner){
		if(paramType==null||owner==null||owner.templateParams.isEmpty()) return false;
		for(String tp: owner.templateParams){
			if(tp==null||tp.isEmpty()) continue;
			if(java.util.regex.Pattern.compile("(^|[^A-Za-z0-9_])"+java.util.regex.Pattern.quote(tp)
											   +"([^A-Za-z0-9_]|$)").matcher(paramType).find()){
				return true;
			}
		}
		return false;
	}
	// ============================================================
	// 接口继承校验
	// ============================================================
	private void validateClassHierarchy(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(type.declaration);
			// 外部注册类型跳过：接口合法性在所属模块编译时已检查，主项目重复检查
			// 会因本地同名类型遮蔽（如本地 class Queue 遮蔽 std 的 interface Queue）
			// 而把外部接口的父接口误判成非接口。
			if(type.fromModule!=null) continue;
			if(type.isStruct||type.isEnum) continue;
			for(String ifaceName: type.interfaces){
				String base=stripGenerics(ifaceName);
				TypeSymbol iface=symbolTable.getType(base);
				if(iface==null) continue;
				if(!iface.isInterface){
					error("类型 "+type.name+" 试图实现非接口类型: "+ifaceName,null);
				}
				if(iface.isStruct){
					error("类型 "+type.name+" 试图实现结构体: "+ifaceName,null);
				}
				if(iface.isEnum){
					error("类型 "+type.name+" 试图实现枚举: "+ifaceName,null);
				}
			}
		}
	}
	/**
	 * spec「类不允许抽象类，必须完整实现」：class 里的每个方法都必须有方法体。
	 * 接口允许纯虚方法（空函数体），native 声明由 VM/宿主提供实现，两者都不在此列。
	 */
	private void validateClassMethodBodies(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||ast.nodes==null) continue;
			for(ASTNode n: ast.nodes){
				if(!(n instanceof ClassDecl cd)||cd.name==null||cd.name.name==null) continue;
				String owner=cd.name.name.value;
				for(FunctionDecl m: cd.methods){
					if(m==null||m.isNative()||m.code!=null) continue;
					String name=m.name!=null?m.name.value:"<匿名>";
					error("class "+owner+" 的方法 "+name+" 必须有方法体"
						  +"（class 不允许无方法体/抽象方法；只有 interface 可以有纯虚方法）",m);
				}
			}
		}
	}
	/**
	 * 运算符重载声明规则（`malabehavior` 运算符重载 + 用户 2026-11-09 口径）：
	 * <ol>
	 *   <li>只能针对 **lexer 定义的运算符**，不能发明新运算符；</li>
	 *   <li>`operator[]` **强制为成员**（实例非 static）：模块级 `operator[](arr, i)` 拿不到接收者的
	 *       类型 / 类模板参数（`Array<T>` 的 T 就丢在这里），已实测链接失败；</li>
	 *   <li>`operator=` **由编译器固化**：对象赋值自动先 retain 新值、再 release 旧值（ARC），
	 *       不允许用户自定义（含 `+=`/`-=` 等复合赋值，它们按 `a = a op b` 降级）；</li>
	 *   <li>全局 vs 成员的取舍不强制（规范"建议全局，避免左侧 npe"），但 `[]` 必须成员。</li>
	 * </ol>
	 */
	private void validateOperatorDeclarations(){
		for(FunctionSymbol f: symbolTable.getAllFunctions()){
			checkOperatorDecl(f,null);
		}
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t.fromModule!=null) continue;
			symbolTable.enterDeclaration(t.declaration);
			for(FunctionSymbol m: t.methods.values()){
				checkOperatorDecl(m,t);
			}
		}
	}
	private void checkOperatorDecl(FunctionSymbol f,TypeSymbol owner){
		String name=f.originalName;
		if(name==null||!name.startsWith("operator")) return;
		// 内存分配器不是运算符重载（malabehavior「自定义内存分配器」）：
		// operator_new/delete/new_array/delete_array 是编译器识别的分配器名字，
		// 顶层泛型 static fn 定义，不能按运算符重载校验。
		if("operator_new".equals(name)||"operator_delete".equals(name)
		   ||"operator_new_array".equals(name)||"operator_delete_array".equals(name)) return;
		String op=name.substring("operator".length());
		String where=owner!=null?"（"+owner.name+"）":"（模块级）";
		// 赋值类：= 与复合赋值（== != <= >= 是纯比较，不算）
		boolean assignLike="=".equals(op)
						   ||(op.endsWith("=")&&!"==".equals(op)&&!"!=".equals(op)
							  &&!"<=".equals(op)&&!">=".equals(op));
		if(assignLike){
			error("operator"+op+where+" 不能自定义：对象赋值由编译器固化（自动 retain 新值 + release 旧值，"
				  +"即 ARC 的 operator=）；复合赋值按 `a = a op b` 降级。",f.declaration);
			return;
		}
		if(!OVERLOADABLE_OPERATORS.contains(op)){
			error("运算符重载只能针对语言定义的运算符（[] () ~ ! ++ -- + - * / % << >> >>> < <= > >= "
				  +"== != & ^ | && ||），不认识的运算符：operator"+op+where,f.declaration);
			return;
		}
		if("[]".equals(op)){
			if(owner==null){
				error("operator[] 强制为**成员**函数：模块级 operator[](arr, index) 拿不到接收者的类型与"
					  +"类模板参数，请写成类/结构体成员 `fn operator[](index: int): T&`",f.declaration);
			}
			else if(f.isStatic){
				error("operator[] 强制为**实例**成员函数（不能用 static）：它隐含 this 作为第一个操作数",
					  f.declaration);
			}
		}
	}
	// ============================================================
	// override 修饰符校验
	// ============================================================
	/**
	 * 接口里只允许三种方法形态（用户口径，malabehavior「面向对象 class」L560-561）：
	 * <ol>
	 *   <li><b>纯虚</b>：{@code virtual} + <b>无方法体</b>（{@code virtual fn f();}）；</li>
	 *   <li><b>默认虚</b>：{@code virtual} + <b>有方法体</b>（{@code virtual fn f(){...}}，含空体）；</li>
	 *   <li><b>普通 final</b>：<b>无</b> {@code virtual} + 有方法体（{@code fn f(){...}}）。</li>
	 * </ol>
	 * 「无 virtual 且无方法体」不属于任何一种（既没有实现体，又不承诺可覆盖），
	 * 以前会被当成纯虚静默放过；现在直接报编译错误，要求显式写成
	 * {@code virtual fn f();}。静态方法不参与（不能被覆盖）。
	 */
	private void validateInterfaceMethodForms(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			if(!type.isInterface||type.fromModule!=null) continue;
			symbolTable.enterDeclaration(type.declaration);
			for(FunctionSymbol m: type.methods.values()){
				FunctionDecl fd=methodDecl(m);
				if(fd==null) continue;
				if(ASTUtil.hasModifierFlag(fd,"static")) continue;
				if(fd.code!=null) continue;                          // 有体：virtual=默认虚，非 virtual=final
				if(ASTUtil.hasModifierFlag(fd,"virtual")) continue;  // 纯虚
				String msg="接口 "+type.name+" 的方法 "+m.originalName
						   +" 既没有 virtual 也没有方法体：接口方法只能是"
						   +"纯虚（virtual + 无方法体）、默认虚（virtual + 有方法体）、"
						   +"普通 final 方法（无 virtual + 有方法体）三种之一";
				scanOrError(msg,fd);
			}
		}
	}
	/**
	 * 规范 class 一节"必须完整实现接口"（todo 用户清单 P0-2）：
	 * 接口里<b>无函数体</b>的方法（纯虚）class 必须提供同名同签名实现；
	 * 带函数体的默认函数可以不实现（走 VTable 默认槽）。
	 * 校验按 mangle 签名匹配：接口方法 mangle 是 i_m_&lt;接口名&gt;_f_...，
	 * class 实现是 c_m_&lt;类名&gt;_f_...，把前缀替换后查 class 方法表。
	 */
	private void validateInterfaceImplementation(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(type.declaration);
			if(type.isStruct||type.isEnum||type.isInterface) continue;
			java.util.Set<String> visited=new java.util.HashSet<>();
			for(String ifaceName: type.interfaces){
				checkIfacePureVirtuals(type,ifaceName,visited);
			}
		}
	}
	/**
	 * 父接口提供的 default 实现也算实现了同签名纯虚方法。
	 */
	private boolean interfaceHasDefaultImpl(TypeSymbol cls,FunctionSymbol pure,java.util.Set<String> visited){
		for(String iname: cls.interfaces){
			String base=stripGenerics(iname);
			if(base==null||!visited.add(base)) continue;
			TypeSymbol it=symbolTable.getType(base);
			if(it==null||!it.isInterface) continue;
			for(FunctionSymbol m: it.methods.values()){
				if(sameSignature(pure,m)&&!isPureVirtual(m)) return true;
			}
			if(interfaceHasDefaultImpl(it,pure,visited)) return true;
		}
		return false;
	}
	private void checkIfacePureVirtuals(TypeSymbol cls,String ifaceName,java.util.Set<String> visited){
		String base=stripGenerics(ifaceName);
		if(base==null||!visited.add(base)) return;
		TypeSymbol iface=symbolTable.getType(base);
		if(iface==null||!iface.isInterface) return;
		// 注意（C-21）：这里按 mangle 前缀过滤「本接口自己声明的方法」。mangle 里的
		// runtimeName 带模块/文件路径（`i_m_Iterable@collections/ICollection_...`），
		// 所以这条校验实际只对「runtimeName 恰好等于源码名」的接口生效 —— 目前等于
		// 没生效。改成 ownerType 精确判定（isDeclaredIn）会让 std 里的骨架类
		// （`class HashSet<E>: Set<E>{}`）全部报「未实现纯虚方法」；std 补齐实现
		// 之前先保持现状，见 worklog.md 的 C-24（接口实现校验的 mangle 前缀过滤未生效）。
		String ifacePrefix="i_m_"+iface.runtimeName()+"_";
		for(FunctionSymbol im: iface.methods.values()){
			if(im.name==null||!im.name.startsWith(ifacePrefix)) continue;
			if(!isPureVirtual(im)) continue;   // 带函数体的默认函数可不实现
			// 签名匹配：方法名 + 参数（按源码类型名规范化比较）。
			// 不能直接比 mangle：接口方法 `virtual fn` 无显式 public，
			// mangle 里带 sourceName 路径段（f_core/Boxing_byteValue_...），class 实现没有。
			boolean found=false;
			for(FunctionSymbol cm: cls.methods.values()){
				if(sameSignature(im,cm)){
					found=true;
					break;
				}
			}
			if(!found){
				found=interfaceHasDefaultImpl(cls,im,new java.util.HashSet<>());
			}
			if(!found){
				error("类 "+cls.name+" 未实现接口 "+base+" 的纯虚方法 "+im.originalName,cls.declaration);
			}
		}
		for(String parent: iface.interfaces){
			checkIfacePureVirtuals(cls,parent,visited);
		}
	}
	/**
	 * 规范（malabehavior.md「面向对象 class」L560-561；`/doc` 下的旧文档不作依据）：
	 * <ul>
	 *   <li>接口方法带 {@code virtual}（默认实现）= 可被覆盖；</li>
	 *   <li>纯虚方法（{@code virtual} + 无方法体，见 {@link #isPureVirtualMethod}）= 必须实现，
	 *       实现时同样必须写 {@code override}；</li>
	 *   <li>接口方法<b>不带</b> {@code virtual} 且有方法体 = <b>final</b>，实现类不得覆写；</li>
	 *   <li>Mala 不支持类继承（只实现接口），所以 {@code override} 必须命中
	 *       某个父接口（含祖先接口、隐式 {@code Object}）里的同名可覆盖方法。</li>
	 * </ul>
	 * 此前编译器完全不看这两个修饰符：非 virtual 方法写 {@code override} 会静默通过，
	 * 只有当 VTable 槽对不上时才在运行期表现为"调用没生效"。这里前移成编译错误。
	 */
	private void validateOverrideModifiers(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			// 外部注册类型在所属模块编译时已校验；主项目重复校验会因本地同名类型
			// 遮蔽（本地 class Queue 遮蔽 std interface Queue）而误报。
			if(type.fromModule!=null) continue;
			if(type.isStruct||type.isEnum) continue;
			symbolTable.enterDeclaration(type.declaration);
			for(FunctionSymbol m: type.methods.values()){
				FunctionDecl fd=methodDecl(m);
				if(fd==null) continue;
				if(!ASTUtil.hasModifierFlag(fd,"override")) continue;
				java.util.List<FunctionSymbol> exact=new ArrayList<>();
				java.util.List<FunctionSymbol> loose=new ArrayList<>();
				java.util.List<String> exactOwner=new ArrayList<>();
				java.util.List<String> looseOwner=new ArrayList<>();
				collectOverrideCandidates(type,m,new java.util.HashSet<>(),exact,exactOwner,loose,looseOwner);
				java.util.List<FunctionSymbol> pool=exact.isEmpty()?loose:exact;
				java.util.List<String> owners=exact.isEmpty()?looseOwner:exactOwner;
				if(pool.isEmpty()){
					String msg="方法 "+type.name+"."+m.originalName
							   +" 标记了 override，但父类型中没有同名同签名的方法"
							   +"（override 只能覆盖已存在的 virtual 方法）";
					scanOrError(msg,fd);
					continue;
				}
				boolean overridableFound=false;
				String finalOwner=null;
				for(int i=0;i<pool.size();i++){
					FunctionDecl pd=methodDecl(pool.get(i));
					if(pd==null) continue;
					// virtual 默认实现 / 纯虚方法都可以被实现或覆盖
					if(ASTUtil.hasModifierFlag(pd,"virtual")||isPureVirtualMethod(pd)){
						overridableFound=true;
						break;
					}
					if(finalOwner==null) finalOwner=owners.get(i);
				}
				if(!overridableFound){
					String msg="方法 "+type.name+"."+m.originalName+" 标记了 override，但父类型 "
							   +finalOwner+" 中的同名方法是 final"
							   +"（接口里不带 virtual 且有实现），不可覆盖";
					scanOrError(msg,fd);
				}
			}
		}
	}
	/**
	 * 反向规则：**实现/覆盖父接口里同签名的方法，必须显式标 {@code override}**。
	 * <p>
	 * 用户要求（配合 malabehavior.md L560-563 的接口三形态）：实现纯虚方法、覆盖 virtual
	 * 默认实现都要写出 {@code override}；不写虽然 VTable 也能填上槽，但读者无法区分
	 * "实现接口" 与 "只是恰好同名的方法"，改接口签名时也不会报错。
	 * 反过来，对 **final**（非 virtual + 有实现）方法写同签名声明同样报错 ——
	 * 那会静默分成两套（类里一套、接口槽一套）。两种情况都前移成编译错误。
	 */
	private void validateMissingOverride(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			if(type.fromModule!=null) continue;
			if(type.isStruct||type.isEnum) continue;
			symbolTable.enterDeclaration(type.declaration);
			for(FunctionSymbol m: type.methods.values()){
				FunctionDecl fd=methodDecl(m);
				if(fd==null) continue;
				if(ASTUtil.hasModifierFlag(fd,"override")) continue;      // 已标 override，交给上一条规则
				if(ASTUtil.hasModifierFlag(fd,"static")) continue;
				if("virtual".equals(m.originalName)) continue;
				java.util.List<FunctionSymbol> exact=new ArrayList<>();
				java.util.List<String> exactOwner=new ArrayList<>();
				java.util.List<FunctionSymbol> loose=new ArrayList<>();
				java.util.List<String> looseOwner=new ArrayList<>();
				collectOverrideCandidates(type,m,new java.util.HashSet<>(),exact,exactOwner,loose,looseOwner);
				java.util.List<FunctionSymbol> pool=exact.isEmpty()?loose:exact;
				java.util.List<String> owners=exact.isEmpty()?looseOwner:exactOwner;
				String overridableOwner=null;
				String finalOwner=null;
				for(int i=0;i<pool.size();i++){
					FunctionDecl pd=methodDecl(pool.get(i));
					if(pd==null) continue;
					// virtual 默认实现 / 纯虚方法都必须显式写 override（用户要求：不能静默实现）
					if(ASTUtil.hasModifierFlag(pd,"virtual")||isPureVirtualMethod(pd)){
						if(overridableOwner==null) overridableOwner=owners.get(i);
					}
					else if(finalOwner==null){
						finalOwner=owners.get(i);
					}
				}
				if(overridableOwner!=null){
					String msg="方法 "+type.name+"."+m.originalName
							   +" 与父类型 "+overridableOwner+" 的方法同签名（virtual 默认实现或纯虚方法），"
							   +"必须标 override";
					scanOrError(msg,fd);
				}
				else if(finalOwner!=null){
					// malabehavior「面向对象 class」L561：接口的非虚方法 = final（实现类不可覆写）
					String msg="方法 "+type.name+"."+m.originalName+" 与父类型 "+finalOwner
							   +" 的 final 方法（接口里不带 virtual）同签名：final 方法不可覆盖，"
							   +"请改名或删除该声明";
					scanOrError(msg,fd);
				}
			}
		}
	}
	/**
	 * 规范（malabehavior「面向对象 class」L563 + 用户口径）：**多个父接口同签名方法冲突时，
	 * 实现类/子接口必须显式覆写**（不能静默合并）；相同签名的纯虚方法则合并看做一个方法
	 * （实现一次即可，由 {@link #validateInterfaceImplementation} 校验）。
	 * <p>
	 * 冲突判定：从直接父接口往下收「默认虚」实现；**一旦某个接口自己声明了该签名的方法
	 * （override / 纯虚 / final），该签名的收集就在这一支截止** —— 这正是
	 * {@code interface I3: I1, I2{ override virtual fn test(){...} }} 消解菱形冲突的语义：
	 * 再实现 I3 的类型不需要重复 override。
	 * 隐式 {@code Object} 不算父接口 —— 它的方法是所有对象自带的兜底，允许被接口默认实现顶掉。
	 */
	private void validateInterfaceDefaults(){
		for(TypeSymbol type: symbolTable.getAllTypes()){
			if(type.fromModule!=null) continue;
			if(type.isStruct||type.isEnum) continue;
			symbolTable.enterDeclaration(type.declaration);
			java.util.Map<String,java.util.List<String>> owners=new java.util.LinkedHashMap<>();
			java.util.Map<String,java.util.List<String>> pureOwners=new java.util.LinkedHashMap<>();
			java.util.Map<String,FunctionSymbol> sample=new java.util.HashMap<>();
			collectDefaultImpls(type,owners,pureOwners,sample);
			for(java.util.Map.Entry<String,java.util.List<String>> e: owners.entrySet()){
				java.util.List<String> list=e.getValue();
				java.util.List<String> pures=pureOwners.getOrDefault(e.getKey(),java.util.Collections.emptyList());
				// 两个以上默认实现，或「默认实现 + 纯虚」并存 → 语义不唯一，必须显式覆写
				if(list.size()<2&&pures.isEmpty()) continue;
				if(declaresOverride(type,e.getKey())) continue;
				FunctionSymbol m=sample.get(e.getKey());
				String detail=pures.isEmpty()?("都为方法 "+m.originalName+" 提供了默认实现")
						:("为方法 "+m.originalName+" 提供了默认实现，另有纯虚声明来自 "+pures);
				String msg="类/接口 "+type.name+" 的父接口 "+list+" "+detail
						   +"，必须显式覆写（不能静默合并）";
				scanOrError(msg,type.declaration);
			}
		}
	}
	/**
	 * 逐个直接父接口收集默认实现 + 纯虚声明（每个分支自带 path/shadowed，互不污染）。
	 */
	private void collectDefaultImpls(TypeSymbol type,
									 java.util.Map<String,java.util.List<String>> owners,
									 java.util.Map<String,java.util.List<String>> pureOwners,
									 java.util.Map<String,FunctionSymbol> sample){
		for(String ifaceName: type.interfaces){
			String base=stripGenerics(ifaceName);
			if(base==null||dict.req(StdTranslateDict.K_OBJECT_NAME).equals(base)) continue;
			collectDefaultsFromIface(base,new java.util.HashSet<>(),new java.util.HashSet<>(),
									 owners,pureOwners,sample);
		}
	}
	/**
	 * 从一个接口往下收集默认实现与纯虚声明。
	 *
	 * @param path     本分支已访问的接口（防菱形循环）
	 * @param shadowed 已被更近的接口声明过的签名（这一支不再继续往父接口找）
	 */
	private void collectDefaultsFromIface(String base,java.util.Set<String> path,
										  java.util.Set<String> shadowed,
										  java.util.Map<String,java.util.List<String>> owners,
										  java.util.Map<String,java.util.List<String>> pureOwners,
										  java.util.Map<String,FunctionSymbol> sample){
		if(base==null||dict.req(StdTranslateDict.K_OBJECT_NAME).equals(base)||!path.add(base)) return;
		TypeSymbol iface=symbolTable.getType(base);
		if(iface==null||!iface.isInterface) return;
		java.util.Set<String> localShadow=new java.util.HashSet<>(shadowed);
		for(FunctionSymbol m: iface.methods.values()){
			if(!isDeclaredIn(iface,m)) continue;                     // 只算本接口自己声明的
			String key=signatureKey(m);
			FunctionDecl fd=methodDecl(m);
			if(!shadowed.contains(key)){
				if(isDefaultMethod(fd)){
					java.util.List<String> list=owners.computeIfAbsent(key,k->new ArrayList<>());
					if(!list.contains(base)) list.add(base);
					sample.putIfAbsent(key,m);
				}
				else if(isPureVirtualMethod(fd)){
					java.util.List<String> list=pureOwners.computeIfAbsent(key,k->new ArrayList<>());
					if(!list.contains(base)) list.add(base);
					sample.putIfAbsent(key,m);
				}
			}
			// 本接口自己声明过（默认虚 / 纯虚 / final / override）→ 遮蔽父接口的同签名实现
			localShadow.add(key);
		}
		for(String parent: iface.interfaces){
			collectDefaultsFromIface(stripGenerics(parent),path,localShadow,owners,pureOwners,sample);
		}
	}
	/**
	 * 递归收集父类型（接口链 + 隐式 Object）里的同名方法。
	 */
	private void collectOverrideCandidates(TypeSymbol type,FunctionSymbol m,java.util.Set<String> visited,
										   java.util.List<FunctionSymbol> exact,java.util.List<String> exactOwner,
										   java.util.List<FunctionSymbol> loose,java.util.List<String> looseOwner){
		for(String ifaceName: type.interfaces){
			String base=stripGenerics(ifaceName);
			if(base==null||!visited.add(base)) continue;
			TypeSymbol parent=symbolTable.getType(base);
			if(parent==null) continue;
			for(FunctionSymbol pm: parent.methods.values()){
				if(pm.originalName==null||!pm.originalName.equals(m.originalName)) continue;
				if(pm.params.size()!=m.params.size()) continue;
				if(sameSignature(m,pm)){
					exact.add(pm);
					exactOwner.add(base);
				}
				else if(ifaceName.indexOf('<')>=0||!type.templateParams.isEmpty()
						||!parent.templateParams.isEmpty()){
					// 泛型实参把 E 换成 int 后签名文本不同，但仍是同一个方法。
					// 只在「涉及模板」时放宽：非泛型类型里同参数个数的不同签名
					// （`write(String)` vs `write(int)`）是重载，不是覆盖。
					loose.add(pm);
					looseOwner.add(base);
				}
			}
			collectOverrideCandidates(parent,m,visited,exact,exactOwner,loose,looseOwner);
		}
	}
	/**
	 * 规范 598 行：finally 块不能包含 return、break、continue、goto 等控制流跳出语句，
	 * 否则编译器抛出异常（编译错误）；可以包含 throw（异常继续传播）。
	 * 嵌套函数（lambda / 函数声明）体内的 return 属于函数自己的控制流，不拦。
	 */
	private void validateFinallyControlFlow(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walkAST(ast,node->{
				if(node.getType()==ASTType.TRY_STMT){
					TryStatement ts=(TryStatement)node;
					if(ts.finallyBlock!=null) checkFinallySubtree(ts.finallyBlock);
				}
			});
		}
	}
	// ============================================================
	// finally 块控制流拦截（malabehavior：finally 不能 return/break/continue/goto）
	// ============================================================
	private void checkFinallySubtree(ASTNode n){
		if(n==null) return;
		ASTType t=n.getType();
		// 嵌套函数体不属于 finally 的控制流（lambda/闭包/方法声明的 return 是自己的）
		if(t==ASTType.LAMBDA_EXPR||t==ASTType.FUNC_DECL
		   ||t==ASTType.CONSTRUCTOR_DECL||t==ASTType.DESTRUCTOR_DECL) return;
		switch(t){
			case RETURN_STMT -> {
				error("finally 块不能包含 return（malabehavior 598 行：控制流跳出语句禁止）",n);
				return;
			}
			case BREAK_STMT,CONTINUE_STMT,GOTO_STMT -> {
				error("finally 块不能包含 "+t.name()+"（malabehavior 598 行：控制流跳出语句禁止）",n);
				return;
			}
			default -> {
			}
		}
		for(ASTNode c: n.getChildren()) checkFinallySubtree(c);
	}
	/**
	 * `var x = new Generic(args)`（无显式 <T>）的模板实参推导。
	 * IR 阶段有 inferTemplateArgsFromCtor，但 S2 的 auto 推断/member access 更早，
	 * 拿不到实例类型（退化成裸 Generic）→ `x[i].field` 接收者类型推断不出。
	 * 这里按构造函数形参 T ← 实参类型推导，拼出 Generic<int[]>。
	 */
	private String inferGenericNewType(ASTNode init){
		if(!(init instanceof yzrilyzr.niuuu.parser.nodes.NewExpr ne)) return null;
		if(ne.isRaw||ne.type==null||ne.type.name==null) return null;
		// 已有显式模板实参 → inferExprType(EXPR_NEW, symbolTable.stdDict) 已处理
		if(ne.type.templateTypeName!=null&&!ne.type.templateTypeName.isEmpty()) return null;
		String base=ne.type.name.value;
		TypeSymbol ts=symbolTable.getType(base);
		if(ts==null||ts.templateParams.isEmpty()) return null;
		// 找与实参数量匹配的构造函数
		FunctionSymbol ctor=null;
		int argc=ne.args!=null&&ne.args.args!=null?ne.args.args.size():0;
		for(FunctionSymbol m: ts.methods.values()){
			if("<init>".equals(m.originalName)&&m.params.size()==argc){
				ctor=m;
				break;
			}
		}
		if(ctor==null||ctor.params.isEmpty()) return null;
		List<String> tps=new ArrayList<>(ts.templateParams);
		Map<String,String> subst=new LinkedHashMap<>();
		for(int i=0;i<argc&&i<ctor.params.size();i++){
			String pt=ctor.params.get(i).typeName;
			String at=inferExprType(symbolTable.stdDict,ne.args.args.get(i));
			if(pt==null||at==null) continue;
			String pn=yzrilyzr.mala.CodeUtil.normalizeTypeName(pt);
			if(tps.contains(pn)&&!subst.containsKey(pn)) subst.put(pn,at);
		}
		if(subst.size()!=tps.size()) return null;
		StringBuilder sb=new StringBuilder(base).append("<");
		for(int i=0;i<tps.size();i++){
			if(i>0) sb.append(",");
			sb.append(subst.get(tps.get(i)));
		}
		sb.append(">");
		return sb.toString();
	}
	// ============================================================
	// auto 类型推导
	// ============================================================
	/**
	 * auto 变量初始化器的局部独立类型推导（malabehavior：逐节点自底向上、就地缓存）。
	 * 对 {@code receiver.method()} 形式，按 receiver **当前缓存的具体类型**把方法返回
	 * 类型里的模板参数代入（如 {@code _iter: Iterator<int>} 的 {@code next(): E} → int），
	 * 不依赖 MemberAccessResolver 早期在 receiver 类型未稳定时绑定的 member.resolvedType。
	 * 其余形态交给静态 {@link #inferExprType}（它本身就是逐节点求值的）。
	 */
	/**
	 * 未绑定裸函数调用的返回类型回查：只取实参个数兼容且唯一的顶层函数。
	 * 多候选直接放弃（交给 IR 重载解析），避免把 auto 字段推成错误类型。
	 */
	private String unboundGlobalCallReturn(FunctionCall fc,String name){
		if(name==null) return null;
		int argc=fc.args!=null&&fc.args.args!=null?fc.args.args.size():0;
		FunctionSymbol hit=null;
		for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(name)){
			if(f==null||f.isTemplateInstance||f.params.size()!=argc) continue;
			if(hit!=null) return null;
			hit=f;
		}
		if(hit==null||hit.returnType==null||hit.returnType.isEmpty()
		   ||"void".equals(hit.returnType)) return null;
		return hit.returnType;
	}
	private String inferAutoTypeLocal(ASTNode init){
		String base=inferExprType(symbolTable.stdDict,init);
		// 字段初始化器里的裸函数调用在 S1 的标识符绑定阶段还没绑到 FunctionSymbol
		// （`var fs = getDefaultFileSystem();`），inferExprType 因此返回 null。
		// 按原始名 + 实参个数回查顶层函数，回填 auto 字段类型。
		if(init instanceof FunctionCall fc0&&fc0.callee instanceof Identifier cid
		   &&cid.resolvedSymbol==null){
			String rt=unboundGlobalCallReturn(fc0,cid.value);
			if(rt!=null) return rt;
		}
		if(!(init instanceof FunctionCall fc)||!(fc.callee instanceof MemberAccessExpr ma)
		   ||ma.member==null||!(ma.member.resolvedSymbol instanceof FunctionSymbol fsm)) return base;
		String rt=fsm.returnType;
		if(rt==null||rt.isEmpty()||"void".equals(rt)) return base;
		// 直接读 receiver 的 TypeInfo 对象：泛型实参在 templateTypeName 里，
		// 或编码在 name.value（如 "Iterator<int32>"）——两种都要能解析。
		TypeInfo recvTi=null;
		if(ma.object instanceof Identifier rid){
			// VariableSymbol.typeName 由 auto 推导更新（含泛型实参）；resolvedType
			// 可能是 S1 早期绑定的陈旧裸名。优先用符号的 typeName 重新解析。
			if(rid.resolvedSymbol instanceof VariableSymbol rv
			   &&rv.typeName!=null&&!"auto".equals(rv.typeName)) recvTi=parseTypeString(rv.typeName);
			if(recvTi==null) recvTi=rid.resolvedType;
		}
		if(recvTi==null) recvTi=inferTypeOfPublic(ma.object);
		if(recvTi==null||recvTi.name==null) return base;
		String owner=recvTi.name.value;
		List<String> args=new ArrayList<>();
		if(recvTi.templateTypeName!=null&&!recvTi.templateTypeName.isEmpty()){
			for(TypeInfo a: recvTi.templateTypeName) args.add(a!=null&&a.name!=null?a.name.value:null);
		}
		else if(owner.indexOf('<')>0&&owner.endsWith(">")){
			args.addAll(yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(
					owner.substring(owner.indexOf('<')+1,owner.length()-1)));
			owner=owner.substring(0,owner.indexOf('<'));
		}
		if(args.isEmpty()){
			// receiver 还没定型（如 Pass A 时 _fit1 还是裸 Iterator）：若方法返回类型
			// 正是需要代入的模板参数（单个大写字母，如 E/T），此时无法代入 → 返回 null
			// 让变量保持 auto，等 Pass C（receiver 已定为 Iterator<int>）再独立推导。
			// 返回具体类型（FileHandle/Array<int8> 等）的普通方法不受影响。
			String bareRt=yzrilyzr.mala.CodeUtil.stripGenerics(rt).trim();
			return (bareRt.length()==1&&Character.isUpperCase(bareRt.charAt(0)))?null:base;
		}
		TypeSymbol ts=symbolTable.getType(owner);
		if(ts==null||ts.templateParams.isEmpty()) return base;
		Map<String,String> subst=new HashMap<>();
		List<String> tps=new ArrayList<>(ts.templateParams);
		for(int i=0;i<tps.size()&&i<args.size();i++){if(args.get(i)!=null) subst.put(tps.get(i),args.get(i).trim());}
		String resolved=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(rt,subst);
		return resolved!=null&&!resolved.isEmpty()?resolved:base;
	}
	/**
	 * inferTypeOf 的实例代理（MemberAccessResolver 内部方法），供外围 auto 推导调用。
	 */
	private TypeInfo inferTypeOfPublic(ASTNode e){
		// 复用静态推导：返回类型名再 parse 成 TypeInfo（含泛型实参解析）。
		String t=inferExprType(symbolTable.stdDict,e);
		return t!=null?parseTypeString(t):null;
	}
	/**
	 * 补绑「隐式 this 的裸方法名调用」：`getWidth()` 这类无 receiver 的方法调用，
	 * S1 绑定时接口的父接口继承链可能还没建立 → resolvedSymbol=null → IR 把它当
	 * 函数指针 → 实参类型推不出。这里继承链已齐备，按每个类型的方法体遍历，
	 * 对未绑定且当前类型（含继承链）有同名方法的裸 callee 补绑符号。
	 */
	private void bindBareMethodCalls(){
		for(TypeSymbol ts: new ArrayList<>(symbolTable.getAllTypes())){
			if(ts==null) continue;
			List<ASTNode> bodies=new ArrayList<>();
			for(FunctionSymbol m: ts.methods.values()){if(m.declaration instanceof FunctionDecl fd&&fd.code!=null) bodies.add(fd.code);}
			for(FunctionSymbol m: ts.staticMethods.values()){if(m.declaration instanceof FunctionDecl fd&&fd.code!=null) bodies.add(fd.code);}
			for(ASTNode body: bodies) bindBareIn(body,ts,new HashSet<>());
		}
	}
	private void bindBareIn(ASTNode n,TypeSymbol owner,Set<ASTNode> seen){
		if(n==null||!seen.add(n)) return;
		if(n instanceof FunctionCall fc&&fc.callee instanceof Identifier cid
		   &&cid.value!=null&&cid.resolvedSymbol==null){
			FunctionSymbol m=findMethodHierarchyForBare(owner,cid.value,new HashSet<>());
			if(m!=null){
				cid.resolvedSymbol=m;
				TypeInfo rt=parseTypeString(m.returnType!=null?m.returnType:"void");
				if(rt!=null&&!"void".equals(m.returnType)) cid.resolvedType=rt;
			}
		}
		for(ASTNode c: n.getChildren()) bindBareIn(c,owner,seen);
	}
	private FunctionSymbol findMethodHierarchyForBare(TypeSymbol ts,String name,Set<String> seen){
		if(ts==null||name==null||!seen.add(ts.name)) return null;
		for(FunctionSymbol m: ts.methods.values()){if(name.equals(m.originalName)) return m;}
		for(String iface: ts.interfaces){
			FunctionSymbol im=findMethodHierarchyForBare(
					symbolTable.getType(stripGenerics(iface)),name,seen);
			if(im!=null) return im;
		}
		return null;
	}
	private void inferAutoTypes(){
		AutoTypeInferenceVisitor visitor=new AutoTypeInferenceVisitor();
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.visit(visitor);
		}
		// 局部推断补充：从每个 CodeBlock 单独往下跑（进入嵌套块、但不越出当前块边界），
		// 按语句顺序就地缓存变量类型。专门解决语法糖降级产物（如 for-in 的
		// `var _it=x.iterator(); const e=_it.next();`）里 receiver 需要按顺序先定型、
		// 后续成员调用再按具体类型代入模板参数的问题。
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			inferLocalFromBlocks(ast);
		}
	}
	/**
	 * 遍历所有 CodeBlock（含函数体），对每个块单独调用局部推断（不越出块边界）。
	 */
	private void inferLocalFromBlocks(ASTNode n){
		if(n==null) return;
		if(n instanceof CodeBlock cb){
			NiuUuLocalTypeInfer.inferFrom(cb,symbolTable);
		}
		for(ASTNode c: n.getChildren()) inferLocalFromBlocks(c);
	}
	// 成员访问解析
	// ============================================================
	private void resolveMemberAccess(){
		MemberAccessResolver resolver=new MemberAccessResolver();
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.visit(resolver);
		}
	}
	private void resolveMemberAccess(boolean finalPass){
		MemberAccessResolver resolver=new MemberAccessResolver(finalPass);
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.visit(resolver);
		}
	}
	private void validateType(String typeName,String context,Set<String> scopedParams){
		if(typeName==null||typeName.isEmpty()) return;
		String base=stripGenerics(typeName);
		if(base==null||base.isEmpty()) return;
		// B.7：`fn f(null)` 的 null 字面量签名（无名形参的类型名）
		if("null".equals(base)) return;
		// `var x = ...` 的 auto 推断占位符（如 lambda 返回类型未显式标注时）
		// 不是可解析的命名类型，直接放行；真正的类型在推断后回填。
		if("auto".equals(base)) return;
		// A1.8/B.19：函数指针类型（"(int32)->int32"）不是命名类型，直接放行
		if(base.startsWith("(")) return;
		if(isPrimitiveType(base)) return;
		if(scopedParams!=null&&scopedParams.contains(base)) return;
		if(symbolTable.hasType(base)) return;
		if(symbolTable.hasImport(base)) return;
		// C-182：删除 `import *` 通用放行。依赖模块的导出类型已由 registerTo()
		// 注册进符号表，hasType(base) 就能命中；留着这条会让任何拼错的类型名静默编过。
		if(base.equals("Ref")||base.equals(dict.req(StdTranslateDict.K_ARRAY_NAME))) return;
		error("未定义的类型 '"+typeName+"'（位置: "+context+"）",null);
	}
	// ============================================================
	// #14：局部引用变量 definite assignment
	// 规范（malabehavior「面向对象 class」）："局部引用的变量如果被后续使用，必须有一条
	// 路径进行初始化（和 java 一样）"。对每个函数/方法体与顶层语句做保守流分析：
	// 声明无初始化器的引用类型局部变量，在未赋值前被"读"（取值/传参/调方法/成员访问/
	// 复合赋值/自增自减）→ 编译错误。if/else、三元、try/catch 分支合并取 AND（所有路径
	// 都初始化才算已初始化）；循环体至少执行 0 次，循环后状态 = 进入循环前状态。
	// ============================================================
	private static class DefState{
		final Map<VariableSymbol,Boolean> vars=new HashMap<>();
		final DefState parent;
		DefState(DefState parent){this.parent=parent;}
		Boolean get(VariableSymbol v){
			if(vars.containsKey(v)) return vars.get(v);
			return parent!=null?parent.get(v):null;
		}
		void set(VariableSymbol v,boolean b){vars.put(v,b);}
		DefState copy(){
			DefState c=new DefState(parent);
			c.vars.putAll(vars);
			return c;
		}
		/**
		 * 分支合并：公共变量 AND；只出现在单分支的变量（分支内新声明）丢弃。
		 */
		void mergeAnd(DefState other){
			Iterator<Map.Entry<VariableSymbol,Boolean>> it=vars.entrySet().iterator();
			while(it.hasNext()){
				VariableSymbol v=it.next().getKey();
				Boolean ob=other.get(v);
				if(ob==null) it.remove();
				else vars.put(v,vars.get(v)&&ob);
			}
		}
		void become(DefState other){
			vars.clear();
			vars.putAll(other.vars);
		}
	}
	/**
	 * 一条路径上的"必然已初始化"集合 + 可达性。
	 * <p>
	 * 合并规则（{@link #mergeAnd}）：两边都可达 → 交集；某一边必然终止（return/throw）→
	 * 只保留另一边的结论（终止的分支不再有"漏赋值"的问题）。
	 */
	private static final class ConstInitState{
		final Set<String> assigned=new HashSet<>();
		/**
		 * 当前路径上被第二次赋值的 const 字段（C-53 的“最多一次”）
		 */
		final Set<String> duplicates=new HashSet<>();
		boolean reachable=true;
		ConstInitState copy(){
			ConstInitState c=new ConstInitState();
			c.assigned.addAll(assigned);
			c.duplicates.addAll(duplicates);
			c.reachable=reachable;
			return c;
		}
		void mergeAnd(ConstInitState other){
			duplicates.addAll(other.duplicates);
			if(!other.reachable) return;
			if(!reachable){
				assigned.clear();
				assigned.addAll(other.assigned);
				reachable=true;
				return;
			}
			assigned.retainAll(other.assigned);
		}
		void become(ConstInitState other){
			assigned.clear();
			assigned.addAll(other.assigned);
			duplicates.clear();
			duplicates.addAll(other.duplicates);
			reachable=other.reachable;
		}
	}
	private class AutoTypeInferenceVisitor implements ASTNodeVisitor{
		@Override
		public boolean visit(ASTNode node){
			if(node==null) return true;
			if(node.getType()==ASTType.VAR_STMT){
				inferAutoForStmt((ValueDeclStatement)node);
			}
			else if(node instanceof ClassDecl cd){
				for(ValueDeclStatement f: cd.fields) inferAutoForStmt(f);
			}
			else if(node instanceof StructDecl sd){
				for(ASTNode f: sd.fields) if(f instanceof ValueDeclStatement vds) inferAutoForStmt(vds);
			}
			return true;
		}
		private void inferAutoForStmt(ValueDeclStatement stmt){
			if(stmt.values==null) return;
			for(ValueDeclarator v: stmt.values){
				if(v==null||v.name==null) continue;
				boolean isAuto=v.type==null||v.type.name==null||"auto".equals(v.type.name.value);
				// 裸泛型名（new Generic(args) 第一轮只推断出裸名，模板实参丢失）也要重推
				if(!isAuto&&(v.type.templateTypeName==null||v.type.templateTypeName.isEmpty())){
					TypeSymbol bts=symbolTable.getType(v.type.name.value);
					if(bts!=null&&!bts.templateParams.isEmpty()) isAuto=true;
				}
				if(!isAuto) continue;
				if(v.initializer==null) continue;
				// 泛型构造（无显式 <T>）优先从构造实参推导，否则先拿到裸名就轮不到推导
				String inferred=inferGenericNewType(v.initializer);
				if(inferred==null) inferred=refReturnTypeOfCall(v.initializer);
				if(inferred==null) inferred=inferAutoTypeLocal(v.initializer);
				if(inferred==null) continue;
				// C-184：void 调用没有值，不能作为 auto 变量的初始化器。以前这里
				// 静默放行，IR 给变量分配了一个从未写入的槽（读到垃圾）。
				if("void".equals(normalizeTypeName(inferred))){
					error("变量 "+v.name.value+" 不能用 void 返回值初始化",v);
					continue;
				}
				if(v.type==null) v.type=new TypeInfo();
				v.autoInferred=true;
				// 引用返回（`var b = x.begin()` / `var p = at(a,i)`，T&）：类型名照旧去 `&`
				// （S2/S3/S4 都按右值语义处理），但要在声明上留痕 —— IR 阶段要知道
				// 这个变量的槽里存的是**地址**（指针语义：`*p` 解引用、`++p` 步进），
				// 与显式 `var r: T&`（别名）区分。见 ValueDeclarator.autoRefType。
				if(inferred.endsWith("&")){
					String base=inferred.substring(0,inferred.length()-1);
					// 用户 2026-11-19 修正：对象借用赋给无类型 var = 读取借用值并
					// 拷贝到普通引用槽（ARC 对借用右值 retain），**不是**地址别名，
					// 所以 autoRefType 必须为 false（否则 IR 把槽当指针、漏 retain）。
					// 值类型借用（int& 等）保持既有 autoRefType 地址别名机制。
					if(!isObjectRefTypeName(base)) v.autoRefType=true;
					inferred=base;
				}
				// auto 回填：把 [] * & 后缀拆进 TypeInfo 的 isArr/isRawPtr/isRefer 标志，
				// 不能整串塞进 name.value（否则 name=int[] 但 isArr=false，下游取数组语义失败）
				applyInferredType(v.type,inferred);
				// ★ 同步声明节点 name 的 resolvedType：后续使用点（如 _fit1.next() 的
				//   接收者 _fit1）的 resolvedType 由 S1 从这里/符号复制，若这里不更新，
				//   使用点仍是旧的裸类型（Iterator 而非 Iterator<int>），next(): E
				//   就代入不出元素类型。
				v.name.resolvedType=v.type;
				// ★ 关键：同步更新 scope 里的符号（resolvedSymbol 指向的那个）
				if(v.scope!=null){
					Symbol sym=v.scope.resolveLocal(v.name.value);
					if(sym instanceof VariableSymbol){
						VariableSymbol vs=(VariableSymbol)sym;
						if("auto".equals(vs.typeName)){
							vs.typeName=normalizeTypeName(inferred);
						}
					}
				}
				// 类/结构体字段：`var fs = getDefaultFileSystem();` 这类无类型字段
				// 在 S1 里 typeName 停留 "auto"，不回填会让后续 `fs.isDirectory(...)`
				// 的成员解析拿到 auto 而报「无法解析成员」。
				if(v.name.resolvedSymbol instanceof FieldSymbol fs
				   &&"auto".equals(fs.typeName)){
					fs.typeName=normalizeTypeName(inferred);
				}
				// 同步更新 symbolTable 里的全局符号（有些场景 resolvedSymbol 指向它）
				List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(v.name.value);
				for(VariableSymbol vs: vars){
					if("auto".equals(vs.typeName)){
						vs.typeName=normalizeTypeName(inferred);
					}
				}
			}
		}
	}// ============================================================
	private class MemberAccessResolver implements ASTNodeVisitor{
		private final boolean finalPass;
		/**
		 * `instanceof` 收窄：变量名 → 收窄后的类型名。只在 `if(x instanceof T)` 的
		 * then 分支内有效（malabehavior「类型转换 / 动态判断是否实现接口」示例里
		 * `a.bark()` 能调用 Dog 的成员）。语义是**作用域内的编译期视图**：
		 * 不改变量本身的类型（IR 生成仍按声明的引用类型做接收者求值）。
		 */
		private final java.util.Map<String,String> narrowed=new java.util.HashMap<>();
		MemberAccessResolver(){this(false);}
		MemberAccessResolver(boolean finalPass){this.finalPass=finalPass;}
		/**
		 * 这个成员访问是不是**调用目标**（`a.b(...)` 里的 `a.b`）。
		 * 用来区分"取字段"和"调方法"：同名时按有没有实参列表来判定（C-12）。
		 */
		private static boolean isCallTarget(MemberAccessExpr ma){
			ASTNode p=ma.parent;
			if(p instanceof FunctionCall fc) return fc.callee==ma;
			// 模板调用 `a.f<T>(...)` 的 callee 也包一层
			return false;
		}
		@Override
		public boolean visit(ASTNode node){
			if(node==null) return true;
			if(node.getType()==ASTType.BLOCK){
				// 顺序处理块，支持 `if(!(x instanceof T)) return;` 之后
				// 的兄弟语句继续使用 x 的收窄视图。
				CodeBlock cb=(CodeBlock)node;
				java.util.Map<String,String> saved=new java.util.HashMap<>(narrowed);
				for(ASTNode st: cb.nodes){
					if(st==null) continue;
					st.visit(this);
					String[] n=earlyReturnNarrowTarget(st);
					if(n!=null) narrowed.put(n[0],n[1]);
				}
				narrowed.clear();
				narrowed.putAll(saved);
				return false;
			}
			if(node.getType()==ASTType.IF_STMT){
				IfStatement is=(IfStatement)node;
				java.util.Map<String,String> ns=new java.util.LinkedHashMap<>();
				collectNarrowed(is.condition,ns);
				if(!ns.isEmpty()){
					// 手工遍历：条件 → then（收窄生效）→ else（不收窄）
					if(is.condition!=null) is.condition.visit(this);
					visitWithNarrowed(ns,is.thenPart);
					if(is.elsePart!=null) is.elsePart.visit(this);
					return false;
				}
			}
			if(node.getType()==ASTType.WHILE_STMT){
				WhileStatement ws=(WhileStatement)node;
				java.util.Map<String,String> ns=new java.util.LinkedHashMap<>();
				collectNarrowed(ws.condition,ns);
				if(!ns.isEmpty()){
					if(ws.condition!=null) ws.condition.visit(this);
					visitWithNarrowed(ns,ws.body);
					return false;
				}
			}
			if(node.getType()==ASTType.MEMBER_ACCESS){
				resolve((MemberAccessExpr)node);
			}
			return true;
		}
		/**
		 * 收集条件里由 `&&` 串联的所有 instanceof 收窄。
		 * `a instanceof A && b instanceof B` 在 then/while body 内同时生效；
		 * `||` 两侧不能同时收窄，保守忽略。
		 */
		private void collectNarrowed(ASTNode cond,java.util.Map<String,String> out){
			if(cond==null) return;
			if(cond.getType()==ASTType.EXPR_BINARY){
				BinaryExpr be=(BinaryExpr)cond;
				if("&&".equals(be.op)){
					collectNarrowed(be.left,out);
					collectNarrowed(be.right,out);
					return;
				}
				if("instanceof".equals(be.op)
				   &&be.left instanceof Identifier id&&id.value!=null
				   &&be.right instanceof Identifier tid&&tid.value!=null
				   &&symbolTable.getType(tid.value)!=null){
					out.put(id.value,tid.value);
				}
			}
		}
		/**
		 * `if(!(x instanceof T)) return/throw;` → 之后 x 收窄为 T。
		 */
		private String[] earlyReturnNarrowTarget(ASTNode st){
			if(!(st instanceof IfStatement is)) return null;
			if(is.thenPart==null) return null;
			ASTNode term=is.thenPart;
			if(term.getType()==ASTType.BLOCK){
				java.util.List<ASTNode> nodes=((CodeBlock)term).nodes;
				if(nodes==null||nodes.isEmpty()) return null;
				term=nodes.get(nodes.size()-1);
			}
			if(term.getType()!=ASTType.RETURN_STMT&&term.getType()!=ASTType.THROW_STMT) return null;
			if(!(is.condition instanceof UnaryExpr ue)||!"!".equals(ue.op)) return null;
			if(!(ue.operand instanceof BinaryExpr be)||!"instanceof".equals(be.op)) return null;
			if(!(be.left instanceof Identifier id)||id.value==null) return null;
			if(!(be.right instanceof Identifier tid)||tid.value==null) return null;
			if(symbolTable.getType(tid.value)==null) return null;
			return new String[]{id.value,tid.value};
		}
		private void visitWithNarrowed(java.util.Map<String,String> ns,ASTNode body){
			java.util.Map<String,String> saved=new java.util.HashMap<>(narrowed);
			narrowed.putAll(ns);
			if(body!=null) body.visit(this);
			narrowed.clear();
			narrowed.putAll(saved);
		}
		/**
		 * 收窄后的接收者类型（只在收窄类型确实有该成员时生效，否则保留声明类型）
		 */
		private String narrowedNameOf(ASTNode object,String memberName){
			if(!(object instanceof Identifier id)||id.value==null||memberName==null) return null;
			String t=narrowed.get(id.value);
			if(t==null) return null;
			TypeSymbol ts=symbolTable.getType(t);
			if(ts==null) return null;
			if(ts.fields.containsKey(memberName)) return t;
			for(FunctionSymbol m: ts.methods.values()){
				if(memberName.equals(m.originalName)) return t;
			}
			return null;
		}
		/**
		 * 模板参数接收者的成员解析：`v.run()`（v: T，`T: Runner`）。
		 * <p>
		 * 约束写在**声明处**（`fn test&lt;T: A &amp; B | C&gt;` / `class C&lt;T: A&gt;`），
		 * 这里从 AST 的父链上取模板参数声明，把成员绑到约束类型里的字段/接口方法。
		 * `A &amp; B` 的成员可能分别来自 A 和 B，所以遍历所有分支的所有约束取命中者。
		 */
		private boolean resolveViaTemplateConstraint(MemberAccessExpr ma,String paramName){
			ArrayList<ArrayList<TypeInfo>> groups=constraintGroupsOf(ma,paramName);
			if(groups==null) return false;
			for(java.util.List<TypeInfo> and: groups){
				if(and==null) continue;
				for(TypeInfo c: and){
					if(c==null||c.name==null||c.name.value==null) continue;
					TypeSymbol cs=symbolTable.getType(stripGenerics(normalizeTypeName(c.name.value)));
					if(cs==null) continue;
					FieldSymbol f=cs.fields.get(ma.member.value);
					if(f!=null&&!f.isStatic){
						ma.member.resolvedSymbol=f;
						ma.member.resolvedType=parseTypeString(f.typeName);
						ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
						return true;
					}
					FunctionSymbol m=findMethodOf(cs,ma.member.value);
					if(m!=null){
						ma.member.resolvedSymbol=m;
						ma.member.resolvedType=parseTypeString(m.returnType);
						ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_METHOD;
						return true;
					}
				}
			}
			return false;
		}
		/**
		 * 在类型（含接口继承链）里按原始名找实例方法
		 */
		private FunctionSymbol findMethodOf(TypeSymbol ts,String name){
			if(ts==null||name==null) return null;
			for(FunctionSymbol m: ts.methods.values()){
				if(name.equals(m.originalName)) return m;
			}
			if(ts.isInterface){
				return resolveInterfaceMethod(ts,name);
			}
			return null;
		}
		/**
		 * 按实参类型找实例方法。泛型类（ArrayList&lt;Particle&gt;）里
		 * remove(int) / remove(E) 同名时，不能按 Map 迭代顺序取第一个；
		 * 否则 remove(i) 会绑到 remove(E)（返回 boolean），运行期 no-op。
		 */
		private FunctionSymbol findMethodOf(TypeSymbol ts,String name,List<String> argTypes){
			if(ts==null||name==null) return null;
			FunctionSymbol first=null;
			FunctionSymbol best=null;
			int bestScore=Integer.MIN_VALUE;
			for(FunctionSymbol m: ts.methods.values()){
				if(!name.equals(m.originalName)) continue;
				if(first==null) first=m;
				if(argTypes==null) continue;
				if(!m.matches(argTypes,symbolTable)) continue;
				int score=m.matchScore(argTypes,symbolTable);
				if(score>bestScore){
					bestScore=score;
					best=m;
				}
			}
			if(best!=null) return best;
			if(ts.isInterface){
				FunctionSymbol im=resolveInterfaceMethod(ts,name);
				if(im!=null) return im;
			}
			return first;
		}
		/**
		 * 名字是否是**当前所在模板**声明的模板参数（不看有没有约束）。
		 * <p>用于鸭子类型：`fn f&lt;T&gt;(x: T){ x.m(); }` 的 `T` 在声明处没有类型，
		 * 成员绑定必须推迟到实例化（AOT 单态化）。
		 */
		private boolean isTemplateParamInScope(ASTNode node,String paramName){
			if(node==null||paramName==null) return false;
			for(ASTNode cur=node;cur!=null;cur=cur.parent){
				java.util.List<TypeInfo> tps=null;
				if(cur instanceof FunctionDecl fd) tps=fd.templateTypeName;
				else if(cur instanceof ClassDecl cd) tps=cd.name!=null?cd.name.templateTypeName:null;
				else if(cur instanceof StructDecl sd) tps=sd.name!=null?sd.name.templateTypeName:null;
				if(tps==null) continue;
				for(TypeInfo tp: tps){
					if(tp!=null&&tp.name!=null&&paramName.equals(tp.name.value)) return true;
				}
			}
			return false;
		}
		/**
		 * 沿父链找 `paramName` 的模板参数声明，返回其约束组（OR 分支 → AND 类型）
		 */
		private ArrayList<ArrayList<TypeInfo>> constraintGroupsOf(ASTNode node,String paramName){
			if(node==null||paramName==null) return null;
			for(ASTNode cur=node;cur!=null;cur=cur.parent){
				java.util.List<TypeInfo> tps=null;
				if(cur instanceof FunctionDecl fd) tps=fd.templateTypeName;
				else if(cur instanceof ClassDecl cd) tps=cd.name!=null?cd.name.templateTypeName:null;
				else if(cur instanceof StructDecl sd) tps=sd.name!=null?sd.name.templateTypeName:null;
				if(tps==null) continue;
				for(TypeInfo tp: tps){
					if(tp!=null&&tp.name!=null&&paramName.equals(tp.name.value)
					   &&tp.constraintGroups!=null&&!tp.constraintGroups.isEmpty()){
						return tp.constraintGroups;
					}
				}
			}
			return null;
		}
		/** `_fitN.hasNext()/next()` 是否来自早期降级的数组 for-in（S2.5 会改成下标循环） */
		private boolean isEarlyArrayFitMember(MemberAccessExpr ma){
			if(ma==null||!(ma.object instanceof Identifier fit)||fit.value==null
			   ||!fit.value.startsWith("_fit")) return false;
			ValueDeclarator di=null;
			if(fit.resolvedSymbol instanceof VariableSymbol vs&&vs.declaration instanceof ValueDeclarator vd) di=vd;
			else{
				ASTNode cur=ma.parent;
				while(cur!=null&&!(cur instanceof ForStatement)) cur=cur.parent;
				if(cur instanceof ForStatement f&&f.initializer instanceof ValueDeclStatement ivs
				   &&ivs.values!=null&&ivs.values.size()==1) di=ivs.values.get(0);
			}
			if(di==null||di.name==null||!fit.value.equals(di.name.value)
			   ||!(di.initializer instanceof FunctionCall fc)
			   ||!(fc.callee instanceof MemberAccessExpr itma)
			   ||itma.member==null) return false;
			String itName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR);
			if(!itName.equals(itma.member.value)) return false;
			String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,itma.object);
			if(t==null||"auto".equals(t)) return false;
			String nt=normalizeTypeName(t);
			String an=dict.req(StdTranslateDict.K_ARRAY_NAME);
			return nt.endsWith("[]")||nt.startsWith(an+"<");
		}
		private void resolve(MemberAccessExpr ma){
			if(ma.member==null||ma.member.value==null) return;
			// 0) 限定父接口调用 `I1.this.test()`：
			//    内层 `I1.this` 只是"选择父接口"的限定符（不是字段访问），
			//    外层再按该接口查方法；IR 看到 qualifiedSuperIface 会直接调用
			//    I1 里的默认实现，不参与虚分派。
			if("this".equals(ma.member.value)&&ma.object instanceof Identifier qid){
				TypeSymbol qt=symbolTable.getType(qid.value);
				if(qt!=null&&qt.isInterface){
					ma.member.resolvedType=parseTypeString(qt.name);
					ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
					return;
				}
			}
			if(ma.object instanceof MemberAccessExpr inner&&inner.member!=null
			   &&"this".equals(inner.member.value)&&inner.object instanceof Identifier qid){
				String owner=findOwnerTypeName(ma);
				TypeSymbol ot=owner!=null?symbolTable.getType(owner):null;
				TypeSymbol qualifier=symbolTable.getType(qid.value);
				// 只有「限定名确实是接口」时才按限定父接口调用处理；
				// 类名限定（`Outer.this.x()` 这类历史写法）保持原有解析路径，不在这里报错。
				if(qualifier==null||!qualifier.isInterface){
					// fall through：交给下面的常规成员解析
				}
				else if(ot==null||!interfaceClosure(ot).contains(qid.value)){
					if(finalPass){
						error(qid.value+".this."+ma.member.value+"()：类型 "+(owner!=null?owner:"?")
							  +" 没有实现/继承接口 "+qid.value,ma.member);
					}
					return;
				}
				else{
					ma.qualifiedSuperIface=qid.value;
				}
			}
			// ★ 新增：this.xxx → 查当前类的字段/方法
			if(ma.object instanceof ThisValue){
				resolveThisMember(ma);
				return;
			}
			// 早期降级的数组 `_fitN = arr.iterator()`：hasNext/next 由 S2.5 改成下标循环
			if(isEarlyArrayFitMember(ma)
			   &&("hasNext".equals(ma.member.value)||"next".equals(ma.member.value)))
				return;
			// 1) 判断 object 是类型名还是实例
			TypeSymbol staticOwner=tryResolveAsType(ma.object);
			if(staticOwner!=null){
				resolveStaticMember(ma,staticOwner);
				return;
			}
			// 2) 实例访问：推断 object 的类型
			TypeInfo objType=inferTypeOf(ma.object);
			if(objType==null||objType.name==null){
				// #12：最终轮（两轮 auto 后）仍推断不出 object 类型 → 编译错误，不再等 IR 降级 0
				if(finalPass){
					error("无法解析成员访问 '"+ma.member.value
						  +"'：接收者类型推断不出（auto 链无法定类型）",ma.member);
				}
				return;
			}
			String raw=objType.name.value;
			// instanceof 收窄：`if(a instanceof Dog){ a.bark(); }` 里接收者视图是 Dog
			String narrowedName=narrowedNameOf(ma.object,ma.member.value);
			if(narrowedName!=null) raw=narrowedName;
			// #12：数组类型（parseTypeString 把 `[]` 存进 isArr，名字只剩元素名；
			// 直接 stripGenerics 得到元素名 → 基本类型误报"未定义"）归一化成 `Array<T>`
			// 再查符号表（T[] 与 Array<T> 等价，malabehavior 数组节）
			String typeName=raw;
			if(objType.isArr||raw.endsWith("[]")){
				String elem=raw.endsWith("[]")?raw.substring(0,raw.length()-2):raw;
				// 数组类名走字典（自定义 std 下 class.array.name=SharedArray），
				// 硬编码 "Array<T>" 会让 `arr[i].field` 的接收者类型查不到 → 编译错误。
				String arrayName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);
				typeName=arrayName+"<"+elem+">";
			}
			typeName=stripGenerics(normStd(normalizeTypeName(typeName)));
			TypeSymbol typeSym=symbolTable.getType(typeName);
			if(typeSym==null){
				// typealias 指向模板实例（HolderCat = Holder<Cat>）：S2 跑在 S3
				// 物化之前，不能在这里报「类型 HolderCat 未定义」。成员绑定推迟到
				// IR 的实例化类型解析，按模板/鸭子类型同口径放行。
				// 带模板实参的别名（Callable<T> = () -> T 的 Callable<MyBox>）同样如此：
				// stripGenerics 丢掉了实参，必须用完整类型名递归展开（含实参替换），
				// 展开成函数指针时 __fn 由闭包包装生成，也要放行。
				String aliasTarget=expandAliasFull(yzrilyzr.mala.CodeUtil.typeNameOf(dict,objType));
				if(aliasTarget!=null&&!aliasTarget.equals(yzrilyzr.mala.CodeUtil.typeNameOf(dict,objType))
				   &&(aliasTarget.contains("<")||aliasTarget.startsWith("("))){
					ma.accessKind=isCallTarget(ma)
							?MemberAccessExpr.AccessKind.INSTANCE_METHOD
							:MemberAccessExpr.AccessKind.INSTANCE_FIELD;
					ma.member.resolvedType=parseTypeString("auto");
					ma.duckDeferred=true;
					return;
				}
				// 模板参数接收者（`fn test<T: Runner>(v:T){ v.run(); }`）：
				// 模板本体不做语义分析（宏式单态化），但成员访问必须能绑到约束里的
				// 接口方法 —— 否则 S2 直接报"类型 T 未定义"，模板根本没法写。
				// 真正的类型正确性在实例化时按约束校验（TemplateConstraints）。
				if(resolveViaTemplateConstraint(ma,typeName)) return;
				// 无约束模板参数接收者（**鸭子类型 / C++ 模板口径**）：
				// `fn makeSound<T>(duck: T){ duck.quack(); }` 里 T 的具体类型在声明处
				// 根本不存在 —— 模板是 AOT 单态化，成员必须**推迟到实例化**再绑：
				// 实例化时由 AST 单态化把 T 换成 Duck，IR 的
				// inferOwnerTypeInBlock 因此拿到 Duck，按普通成员解析生成调用。
				// 这里只做"延迟"标记，不做任何猜测：不设 resolvedSymbol（IR 会按实例
				// 类型重新解析），accessKind 按是否调用目标给出字段/方法形态。
				// 类型正确性由实例化点保证 —— 若具体类型没有该成员，IR 会报
				// "无法解析成员访问 quack：类型 Robot 未定义"，仍然 fail-closed。
				if(isTemplateParamInScope(ma,typeName)){
					ma.accessKind=isCallTarget(ma)
							?MemberAccessExpr.AccessKind.INSTANCE_METHOD
							:MemberAccessExpr.AccessKind.INSTANCE_FIELD;
					ma.member.resolvedType=parseTypeString("auto");
					ma.duckDeferred=true;
					return;
				}
				if(finalPass){
					error("无法解析成员访问 '"+ma.member.value
						  +"'：类型 '"+typeName+"' 未定义",ma.member);
				}
				return;
			}
			// 3) 实例字段；但**作为调用目标**时（`obj.x(...)`）让位给方法 ——
			//    C-12：字段名与 public 方法同名时，方法调用以前被解析成私有字段访问，
			//    报「不能访问私有成员」。规范：按"是否有实参列表"区分方法与字段。
			boolean callTarget=isCallTarget(ma);
			FieldSymbol field=typeSym.fields.get(ma.member.value);
			if(!callTarget&&field!=null&&!field.isStatic){
				checkAccess(typeSym,field,ma);
				ma.member.resolvedSymbol=field;
				ma.member.resolvedType=parseTypeString(substTemplateType(typeSym,objType,field.typeName));
				ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
				return;
			}
			// 4) 实例方法（按原始名 + 实参类型匹配）
			List<String> callArgTypes=null;
			if(callTarget&&ma.parent instanceof FunctionCall call&&call.args!=null){
				callArgTypes=new ArrayList<>();
				for(ASTNode a: call.args.args){
					TypeInfo at=inferTypeOf(a);
					if(at==null||at.name==null){
						callArgTypes=null;
						break;
					}
					callArgTypes.add(yzrilyzr.mala.CodeUtil.typeNameOf(dict,at));
				}
			}
			FunctionSymbol instanceMethod=findMethodOf(typeSym,ma.member.value,callArgTypes);
			if(instanceMethod!=null){
				if(!checkQualifiedSuperTarget(typeSym,instanceMethod,ma)) return;
				checkAccess(typeSym,instanceMethod,ma);
				ma.member.resolvedSymbol=instanceMethod;
				ma.member.resolvedType=parseTypeString(
						substTemplateType(typeSym,objType,instanceMethod.returnType));
				ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_METHOD;
				return;
			}
			// 5) 接口方法（沿接口继承链）
			if(typeSym.isInterface){
				FunctionSymbol ifaceMethod=resolveInterfaceMethod(typeSym,ma.member.value);
				if(ifaceMethod!=null){
					// `II.this.test()`：纯虚方法没有实现体，无法限定调用
					if(!checkQualifiedSuperTarget(typeSym,ifaceMethod,ma)) return;
					ma.member.resolvedSymbol=ifaceMethod;
					ma.member.resolvedType=parseTypeString(substTemplateType(typeSym,objType,ifaceMethod.returnType));
					ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_METHOD;
					return;
				}
			}
			// 4.6) 类接收者：**接口继承来的方法**。malabehavior「面向对象 class」：
			//   类实现接口后，接口方法就是类的成员 —— 纯虚方法由类自己实现（上面第 4 步已命中），
			//   而**未被覆盖的默认实现**（`virtual fn run(){}`）只能从这里找到。
			//   例：`dog.run()`（Dog 只覆盖 speak/walk，run 用 Animal 的默认实现）。
			//   IR 侧 A1.7/A1.12 已经能按接口槽做虚分派，这里只需把成员绑到接口方法上。
			if(!typeSym.isInterface){
				int argc=-1;
				if(callTarget&&ma.parent instanceof FunctionCall fc0&&fc0.args!=null){
					argc=fc0.args.args.size();
				}
				FunctionSymbol inherited=inheritedInterfaceMethod(typeSym,ma.member.value,argc);
				if(inherited!=null){
					ma.member.resolvedSymbol=inherited;
					ma.member.resolvedType=parseTypeString(inherited.returnType);
					ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_METHOD;
					return;
				}
			}
			// 4.5) 调用位置但没找到方法：退回字段（函数指针字段调用 `obj.fp(...)`）
			if(callTarget&&field!=null&&!field.isStatic){
				checkAccess(typeSym,field,ma);
				ma.member.resolvedSymbol=field;
				ma.member.resolvedType=parseTypeString(field.typeName);
				ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
				return;
			}
			// for-each 对数组 lowered 出的 `arr.iterator()`：SharedArray 本身没有该方法，
			// 由 S2.5 NiuUuSemanticForeachLowering 按数组下标循环降掉，S2 不要在这里报错。
			if("iterator".equals(ma.member.value)){
				String arrayName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);
				// 合成节点可能没设 parent，isCallTarget 会误判为 false，这里只按成员名放行
				if(typeName!=null&&(typeName.equals(arrayName)||typeName.startsWith(arrayName+"<")))
					return;
			}
			// 早期降级出的数组 `_fitN = arr.iterator()`：`arr.iterator()` 本身没有
			// 成员，但 S2.5 会改回下标循环；这里只对这批临时量放行。
			if(isEarlyArrayFitMember(ma)
			   &&("hasNext".equals(ma.member.value)||"next".equals(ma.member.value)))
				return;
			// #12：两轮 auto 后仍找不到该成员 → 编译错误（以前"可能 a 的类型还没确定，
			// 等下一轮"实际没有下一轮 → IR 静默降级成 0）
			if(finalPass){
				error("无法解析成员访问 '"+typeSym.name+"."+ma.member.value+"'"
					  +"（类型没有该字段/方法）",ma.member);
			}
		}
		/**
		 * 处理 this.xxx —— 找当前所在的类/结构体，查它的实例字段/方法。
		 * 静态方法里 this 不存在，所以只查静态成员（理论上语法就该报错，这里保守处理）。
		 */
		private void resolveThisMember(MemberAccessExpr ma){
			String ownerName=findOwnerTypeName(ma);
			if(ownerName==null) return;
			TypeSymbol owner=symbolTable.getType(ownerName);
			if(owner==null) return;
			// 优先实例字段；作为调用目标时让位给方法（C-12：字段名与 public 方法同名）
			boolean callTarget=isCallTarget(ma);
			FieldSymbol field=owner.fields.get(ma.member.value);
			if(!callTarget&&field!=null){
				ma.member.resolvedSymbol=field;
				ma.member.resolvedType=parseTypeString(field.typeName);
				ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
				return;
			}
			// 实例方法（按原始名匹配）
			for(FunctionSymbol m: owner.methods.values()){
				if(ma.member.value.equals(m.originalName)){
					ma.member.resolvedSymbol=m;
					ma.member.resolvedType=parseTypeString(m.returnType);
					ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_METHOD;
					return;
				}
			}
			// 调用位置但没找到方法 → 退回字段（函数指针字段调用）
			if(callTarget&&field!=null){
				ma.member.resolvedSymbol=field;
				ma.member.resolvedType=parseTypeString(field.typeName);
				ma.accessKind=MemberAccessExpr.AccessKind.INSTANCE_FIELD;
				return;
			}
			// 静态字段 / 静态方法（this 访问静态成员，语法上允许）
			FieldSymbol sf=owner.staticFields.get(ma.member.value);
			if(sf!=null){
				ma.member.resolvedSymbol=sf;
				ma.member.resolvedType=parseTypeString(sf.typeName);
				ma.accessKind=MemberAccessExpr.AccessKind.STATIC_FIELD;
				return;
			}
			for(FunctionSymbol m: owner.staticMethods.values()){
				if(ma.member.value.equals(m.originalName)){
					ma.member.resolvedSymbol=m;
					ma.member.resolvedType=parseTypeString(m.returnType);
					ma.accessKind=MemberAccessExpr.AccessKind.STATIC_METHOD;
					return;
				}
			}
		}
		/**
		 * 成员可见性（malabehavior「成员可见性修饰」）：public 全项目可见；
		 * private 仅**声明该成员的源文件**可见（同文件的其他类/顶层函数也可以访问）。
		 * 构造函数/析构函数在构造点单独检查（析构恒 public）。
		 */
		private void checkAccess(TypeSymbol owner,Symbol member,MemberAccessExpr ma){
			if(owner==null||member==null) return;
			if(member.isPublic) return;
			if(member instanceof FunctionSymbol){
				String on=((FunctionSymbol)member).originalName;
				if(("<init>".equals(on)||"<destroy>".equals(on))) return;
			}
			String declSource;
			if(member instanceof FieldSymbol){declSource=((FieldSymbol)member).sourceName;}
			else{
				assert member instanceof FunctionSymbol;
				declSource=((FunctionSymbol)member).sourceName;
			}
			// 没有来源信息 = 合成成员/旧依赖摘要，无法判定，放行
			if(declSource==null) return;
			String cur=symbolTable.currentSource;
			if(cur==null||cur.equals(declSource)) return;
			error("不能访问私有成员 '"+ma.member.value+"'：它声明在源文件 "+declSource
				  +"，仅该文件可见（类型 "+owner.name+"）",ma.member);
		}
		/**
		 * 沿作用域链往上找第一个 ClassDecl / StructDecl，返回它的名字。
		 */
		private String findOwnerTypeName(ASTNode node){
			Scope s=node.scope;
			while(s!=null){
				ASTNode scopeNode=s.scopeNode;
				if(scopeNode instanceof ClassDecl){
					return ((ClassDecl)scopeNode).name.name.value;
				}
				if(scopeNode instanceof StructDecl){
					return ((StructDecl)scopeNode).name.name.value;
				}
				// 接口默认实现/覆盖的方法体：当前类型是接口（I3.this 之类要靠它定位）
				if(scopeNode instanceof InterfaceDecl id){
					return id.name!=null&&id.name.name!=null?id.name.name.value:null;
				}
				s=s.getParent();
			}
			return null;
		}
		/**
		 * 类型（含祖先接口）实现了哪些接口 —— 用于校验 `I1.this.f()` 的限定符。
		 */
		private java.util.Set<String> interfaceClosure(TypeSymbol type){
			java.util.Set<String> out=new java.util.HashSet<>();
			java.util.Deque<String> stack=new java.util.ArrayDeque<>(type.interfaces);
			while(!stack.isEmpty()){
				String name=stripGenerics(stack.pop());
				if(name==null||dict.req(StdTranslateDict.K_OBJECT_NAME).equals(name)||!out.add(name)) continue;
				TypeSymbol it=symbolTable.getType(name);
				if(it!=null) stack.addAll(it.interfaces);
			}
			return out;
		}
		/**
		 * `I1.this.f()` 的限定目标必须是该接口提供的**默认实现**（有方法体）；
		 * 纯虚方法没有实现体，限定调用无意义 → 编译错误。
		 */
		private boolean checkQualifiedSuperTarget(TypeSymbol iface,FunctionSymbol m,
												  MemberAccessExpr ma){
			if(ma.qualifiedSuperIface==null) return true;
			FunctionDecl fd=methodDecl(m);
			if(fd!=null&&fd.code!=null) return true;
			if(finalPass){
				error("接口 "+iface.name+" 的 "+ma.member.value
					  +" 是纯虚方法（没有默认实现），不能用 "
					  +ma.qualifiedSuperIface+".this."+ma.member.value+"() 调用",ma.member);
			}
			return false;
		}
		private TypeSymbol tryResolveAsType(ASTNode object){            // #12：`Array<byte>.wrap_ref` 这类带模板实参的静态调用，object 是 TypeInfo
			// 节点而不是裸 Identifier；只认 Identifier 会导致误走实例路径 → 最终轮误报
			if(object instanceof TypeInfo){
				TypeInfo ti=(TypeInfo)object;
				if(ti.name!=null&&ti.scope!=null){
					Symbol sym=ti.scope.resolve(ti.name.value);
					if(sym instanceof VariableSymbol) return null;
				}
				return ti.name!=null?symbolTable.getType(ti.name.value):null;
			}
			if(!(object instanceof Identifier)) return null;
			String name=((Identifier)object).value;
			// 作用域优先：如果作用域里有同名变量，就不是类型名
			if(object.scope!=null){
				Symbol sym=object.scope.resolve(name);
				if(sym instanceof VariableSymbol) return null;
			}
			return symbolTable.getType(name);
		}
		private void resolveStaticMember(MemberAccessExpr ma,TypeSymbol owner){
			FieldSymbol sf=owner.staticFields.get(ma.member.value);
			if(sf!=null){
				checkAccess(owner,sf,ma);
				ma.member.resolvedSymbol=sf;
				// enum 成员：类型是底层值类型（如 int32 / String），
				// 否则 MyNumberEnum.A 会被当成 enum 类型本身，重载解析选错签名
				String t=owner.isEnum&&owner.enumValueType!=null?owner.enumValueType:sf.typeName;
				ma.member.resolvedType=parseTypeString(t);
				ma.accessKind=MemberAccessExpr.AccessKind.STATIC_FIELD;
				return;
			}
			FieldSymbol sc=owner.staticConsts.get(ma.member.value);
			if(sc!=null){
				checkAccess(owner,sc,ma);
				ma.member.resolvedSymbol=sc;
				ma.member.resolvedType=parseTypeString(sc.typeName);
				ma.accessKind=MemberAccessExpr.AccessKind.STATIC_FIELD;
				return;
			}
			for(FunctionSymbol m: owner.staticMethods.values()){
				if(ma.member.value.equals(m.originalName)){
					checkAccess(owner,m,ma);
					ma.member.resolvedSymbol=m;
					// #12：模板静态方法（`Array<byte>.wrap_ref`）的返回类型按调用点的
					// 模板实参实例化（Array<T> → Array<byte>），否则实参类型推断成
					// Array<T> → 与 byte[] 形参匹配失败（IR 重载解析报错）
					String rt=m.returnType;
					if(rt!=null&&!owner.templateParams.isEmpty()){
						String[] inst=templateArgsOf(ma.object);
						if(inst!=null){
							List<String> tp=new ArrayList<>(owner.templateParams);
							// ★ 必须按标识符边界替换（`substituteType`）：裸 `String.replace("T",…)`
							//   会把 `TplBox<T>` 变成 `int32plBox<int32>`，解析出的类型名整体污染。
							Map<String,String> one=new HashMap<>();
							for(int i=0;i<tp.size()&&i<inst.length;i++){
								one.put(tp.get(i),inst[i]);
							}
							rt=SemanticUtil.substituteType(rt,one);
						}
					}
					ma.member.resolvedType=parseTypeString(rt);
					ma.accessKind=MemberAccessExpr.AccessKind.STATIC_METHOD;
					return;
				}
			}
			// 方法指针取值：`类型名.实例方法`（早降级合成的闭包结构体就是这么取
			// `__Closure_x.__invoke` 的代码地址的）。名字能命中实例方法就放行，
			// 保持 resolvedSymbol 为空，交给 IR 原本的函数指针路径处理。
			for(FunctionSymbol m: owner.methods.values()){
				if(ma.member.value.equals(m.originalName)) return;
			}
			// C-43：静态字段 / 静态常量 / 静态方法都找不到 → 编译错误。
			// 以前这里直接 return，`Integer.MAX_VALUE`（std 的 Integer 没有该常量）
			// 在普通表达式里会一路走到 IR 报「IR 生成器找不到标识符: Integer」，
			// 在 `static const X: int = Integer.MAX_VALUE - 8;` 这种字段初始化器里
			// 更是**一声不响**当成 0（初始化器表达式根本不生成代码，见 todo）。
			if(finalPass){
				error("无法解析静态成员访问 '"+owner.name+"."+ma.member.value
					  +"'（类型 "+owner.name+" 没有该静态字段/静态常量/静态方法）",ma.member);
			}
		}
		/**
		 * 实例成员的类型替换：`ArrayList<Ent>.get()` 的返回类型在 std 里写的是 `E`，
		 * 这里按接收者表达式的模板实参替换成 `Ent`（跨源文件/跨模块时 S2 原本拿不到）。
		 */
		private String substTemplateType(TypeSymbol owner,TypeInfo recv,String typeName){
			if(typeName==null||owner==null||owner.templateParams.isEmpty()) return typeName;
			List<String> args=templateArgNames(recv);
			if(args.isEmpty()) return typeName;
			List<String> tps=new ArrayList<>(owner.templateParams);
			String rt=typeName;
			for(int i=0;i<tps.size()&&i<args.size();i++){
				String a=args.get(i);
				if(a==null||a.isEmpty()) continue;
				rt=rt.replaceAll("\\b"+java.util.regex.Pattern.quote(tps.get(i))+"\\b",a);
			}
			return rt;
		}
		/**
		 * 取接收者表达式的模板实参名（先看 templateTypeName，再退回解析 `Name<A,B>` 文本）。
		 */
		private List<String> templateArgNames(TypeInfo ti){
			List<String> r=new ArrayList<>();
			if(ti==null) return r;
			if(ti.templateTypeName!=null&&!ti.templateTypeName.isEmpty()){
				for(TypeInfo a: ti.templateTypeName){
					r.add(a!=null&&a.name!=null?a.name.value:null);
				}
				return r;
			}
			if(ti.name!=null&&ti.name.value!=null){
				String n=ti.name.value;
				int lt=n.indexOf('<');
				if(lt>=0&&n.endsWith(">")){
					String inner=n.substring(lt+1,n.length()-1);
					int depth=0, start=0;
					for(int i=0;i<inner.length();i++){
						char ch=inner.charAt(i);
						if(ch=='<') depth++;
						else if(ch=='>') depth--;
						else if(ch==','&&depth==0){
							r.add(inner.substring(start,i).trim());
							start=i+1;
						}
					}
					r.add(inner.substring(start).trim());
				}
			}
			return r;
		}
		/**
		 * 从 `Array<byte>.foo` 的 object 提取模板实参名（无则 null）。
		 */
		private String[] templateArgsOf(ASTNode object){
			if(object instanceof TypeInfo){
				TypeInfo ti=(TypeInfo)object;
				if(ti.templateTypeName!=null&&!ti.templateTypeName.isEmpty()){
					String[] r=new String[ti.templateTypeName.size()];
					for(int i=0;i<r.length;i++){
						TypeInfo a=ti.templateTypeName.get(i);
						r[i]=a!=null&&a.name!=null?a.name.value:null;
					}
					return r;
				}
			}
			return null;
		}
		/**
		 * 沿「已实现接口 + 隐式 Object」链找同名方法（类接收者用）。
		 * <p>
		 * {@code argc >= 0}（成员访问是调用目标）时优先返回参数个数相同的重载，
		 * 免得 `obj.f(1)` 绑到接口里另一个同名重载上（真正的重载解析在 IR 阶段还会再做一次）。
		 */
		private FunctionSymbol inheritedInterfaceMethod(TypeSymbol ts,String name,int argc){
			if(ts==null||name==null) return null;
			FunctionSymbol loose=null;
			java.util.Set<String> visited=new java.util.HashSet<>();
			java.util.ArrayDeque<TypeSymbol> queue=new java.util.ArrayDeque<>();
			for(String in: ts.interfaces){
				TypeSymbol p=symbolTable.getType(stripGenerics(in));
				if(p!=null) queue.add(p);
			}
			while(!queue.isEmpty()){
				TypeSymbol p=queue.poll();
				if(p.name==null||!visited.add(p.name)) continue;
				for(FunctionSymbol m: p.methods.values()){
					if(m.isStatic||!name.equals(m.originalName)) continue;
					if(argc<0||m.params.size()==argc) return m;
					if(loose==null) loose=m;
				}
				for(String in: p.interfaces){
					TypeSymbol q=symbolTable.getType(stripGenerics(in));
					if(q!=null) queue.add(q);
				}
			}
			return loose;
		}
		private FunctionSymbol resolveInterfaceMethod(TypeSymbol iface,String name){
			for(FunctionSymbol m: iface.methods.values()){
				if(name.equals(m.originalName)) return m;
			}
			for(String parentName: iface.interfaces){
				TypeSymbol parent=symbolTable.getType(stripGenerics(parentName));
				if(parent!=null){
					FunctionSymbol m=resolveInterfaceMethod(parent,name);
					if(m!=null) return m;
				}
			}
			return null;
		}
		/**
		 * 模板方法返回类型按接收者的模板实参实例化（WeakRef&lt;Counter1&gt;.get(): T
		 * → Counter1；Array&lt;int&gt;.at(): T → int32）。无接收者实参或非模板 → null。
		 */
		private String instantiateMethodReturn(FunctionSymbol m,ASTNode receiver){
			String rt=m.returnType;
			if(rt==null) return null;
			TypeInfo owner=inferTypeOf(receiver);
			if(owner==null||owner.name==null) return null;
			if(owner.templateTypeName==null||owner.templateTypeName.isEmpty()) return null;
			TypeSymbol ts=symbolTable.getType(owner.name.value);
			if(ts==null||ts.templateParams.isEmpty()) return null;
			List<String> params=new ArrayList<>(ts.templateParams);
			Map<String,String> one=new HashMap<>();
			for(int i=0;i<params.size()&&i<owner.templateTypeName.size();i++){
				TypeInfo a=owner.templateTypeName.get(i);
				if(a!=null&&a.name!=null){
					one.put(params.get(i),a.name.value);
				}
			}
			return SemanticUtil.substituteType(rt,one);
		}
		private TypeInfo inferTypeOf(ASTNode expr){
			if(expr==null) return null;
			switch(expr.getType()){
				case IDENTIFIER:{
					Identifier id=(Identifier)expr;
					if(id.resolvedType!=null&&id.resolvedType.name!=null
					   &&!"auto".equals(id.resolvedType.name.value)){
						return id.resolvedType;
					}
					// 隐式 this 的字段访问（`fs.isDirectory(...)`）：Identifier 绑到
					// FieldSymbol，但 resolvedType 可能是 S1 早期留下的 auto。
					if(id.resolvedSymbol instanceof FieldSymbol fs
					   &&fs.typeName!=null&&!"auto".equals(fs.typeName)){
						return parseTypeString(fs.typeName);
					}
					// auto 变量：从符号表回填的类型推断（var d = b 场景）
					if(id.resolvedSymbol instanceof VariableSymbol){
						String t=((VariableSymbol)id.resolvedSymbol).typeName;
						if(t!=null&&!"auto".equals(t)) return parseTypeString(t);
					}
					List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(id.value);
					if(!vars.isEmpty()&&vars.get(0).typeName!=null
					   &&!"auto".equals(vars.get(0).typeName)){
						return parseTypeString(vars.get(0).typeName);
					}
					// A5：catch 变量兜底——catch 参数没有独立符号注册（S1/S2 都不建），
					// 但 IR 层按 catch 参数类型注册局部槽。这里沿祖先链确认 id 在某
					// catch 块子树内且名字匹配参数 → 用参数类型推断（否则 catch 块内
					// 访问 e.getMessage() 这类成员在 Pass B 推断不出 → 最终轮误报）。
					{
						ASTNode cur=id.parent;
						CodeBlock lastBlock=null;
						while(cur!=null){
							if(cur instanceof CodeBlock) lastBlock=(CodeBlock)cur;
							if(cur.getType()==ASTType.TRY_STMT){
								assert cur instanceof TryStatement;
								TryStatement ts=(TryStatement)cur;
								if(lastBlock!=null){
									for(CatchCause cc: ts.catchCauses){
										if(cc!=null&&cc.block==lastBlock&&cc.args!=null){
											for(Parameter cp: cc.args.params){
												if(cp!=null&&cp.name!=null&&cp.name.value!=null
												   &&cp.name.value.equals(id.value)&&cp.type!=null
												   &&cp.type.name!=null
												   &&!"auto".equals(cp.type.name.value)){
													return parseTypeString(cp.type.name.value);
												}
											}
										}
									}
								}
								break;
							}
							cur=cur.parent;
						}
					}
					return id.resolvedType;
				}
				case EXPR_NEW:
					return ((NewExpr)expr).type;
				case SUBSCRIPT_EXPR:{
					// #12：`mbArr[0].v` —— 下标表达式的元素类型（Array<T>[i]→T、
					// T*[i]→T、T[]→T）。没有这条，顶层 auto/成员访问的接收者
					// 推断不出 → 最终轮误报
					SubscriptExpr se=(SubscriptExpr)expr;
					TypeInfo at=inferTypeOf(se.array);
					if(at==null||at.name==null) return null;
					String an=at.name.value;
					// applyInferredType 把 `Sphere[]` 拆成 name="Sphere" + isArr=true，
					// 数组信息不再在 name 字符串里。只查 an.endsWith("[]") 会漏掉 →
					// `spheres[si].hit()` 接收者推断不出（FAR*/PF_RayTraceTest 等）。
					if(at.isArr){
						return parseTypeString(an);
					}
					if(an.endsWith("[]")){
						return parseTypeString(an.substring(0,an.length()-2));
					}
					// parseTypeString("Array<MyBox2>") → name="Array" + template=[MyBox2]
					if(at.templateTypeName!=null&&!at.templateTypeName.isEmpty()){
						TypeInfo e=at.templateTypeName.get(0);
						return e!=null&&e.name!=null?parseTypeString(e.name.value):null;
					}
					if(an.startsWith(dict.req(StdTranslateDict.K_ARRAY_NAME))&&an.endsWith(">")){
						return parseTypeString(an.substring(6,an.length()-1));
					}
					// 泛型类下标（MyFixedObj<T> 的 operator[] 返回 T&）：元素类型 = 第一个模板实参。
					// auto 推断出的类型把实参编码在 name.value 里（templateTypeName 为空），需在此解析。
					if(an.indexOf('<')>0&&an.endsWith(">")){
						String inner=an.substring(an.indexOf('<')+1,an.length()-1);
						String first=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(inner).get(0);
						if(first!=null&&!first.isEmpty()) return parseTypeString(first.trim());
					}
					if(an.endsWith("*")){
						return parseTypeString(an.substring(0,an.length()-1));
					}
					return null;
				}
				case MEMBER_ACCESS:{
					MemberAccessExpr ma=(MemberAccessExpr)expr;
					return ma.member!=null?ma.member.resolvedType:null;
				}
				case FUNC_CALL:{
					FunctionCall fc=(FunctionCall)expr;
					if(fc.callee instanceof Identifier){
						// 编译器内建：__niuuu_current_source_name() 返回 String（编译期常量）
						String cname=((Identifier)fc.callee).value;
						if("__niuuu_current_source_name".equals(cname))
							return parseTypeString(dict.req(StdTranslateDict.K_STRING_NAME));
						Symbol sym=((Identifier)fc.callee).resolvedSymbol;
						if(sym instanceof FunctionSymbol){
							FunctionSymbol fs=(FunctionSymbol)sym;
							// 占位符（ScopeBuilder 建）：returnType 默认 "void"，回退到
							// 声明的返回类型（与 inferAutoTypes 同规则；否则顶层函数调用
							// 推断成 void → `print(make().toString())` 报「类型 void 未定义」）
							String rt=fs.returnType;
							if((fs.originalName==null||fs.name.equals(fs.originalName))
							   &&fs.declaration!=null&&fs.declaration.getType()==ASTType.FUNC_DECL){
								FunctionDecl fd=(FunctionDecl)fs.declaration;
								if(fd.returnType!=null&&fd.returnType.name!=null
								   &&fd.returnType.name.value!=null
								   &&!"auto".equals(fd.returnType.name.value)
								   &&!"void".equals(fd.returnType.name.value)){
									rt=normalizeTypeName(fd.returnType.name.value);
								}
							}
							return parseTypeString(derefReturn(rt));
						}
						// #3/#12：构造调用 `Point(1, 2)` 的 callee 绑定的是 TypeSymbol ——
						// 结果类型 = 该类型本身（顶层 auto 变量 `var p = Point(1,2)` 的
						// 类型推断靠这条，否则 p.typeName 停留 auto → p.x 推断不出）
						if(sym instanceof TypeSymbol){
							return parseTypeString(sym.name);
						}
					}
					if(fc.callee instanceof MemberAccessExpr){
						MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
						// #12：模板方法（`WeakRef<Counter1>.get(): T`）的返回类型按接收者
						// 实例化。否则 `w.get().value` 的接收者类型推成 "T" → 符号表查不到
						// → 最终轮误报「类型 'T' 未定义」
						if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol){
							String rt=instantiateMethodReturn((FunctionSymbol)ma.member.resolvedSymbol,
															  ma.object);
							if(rt!=null) return parseTypeString(derefReturn(rt));
						}
						if(ma.member!=null&&ma.member.resolvedType!=null){
							return ma.member.resolvedType;
						}
					}
					return null;
				}
				// 三元表达式：取非 null 分支的类型（安全访问链 lowering 出来的
				// `a == null ? null : a.b` 作为更外层成员访问的接收者时要能定型）
				case EXPR_TERNARY:{
					TernaryExpr te=(TernaryExpr)expr;
					TypeInfo t=inferTypeOf(te.trueExpr);
					if(t==null||t.name==null||"null".equals(t.name.value)) return inferTypeOf(te.falseExpr);
					return t;
				}
				case LITERAL_STRING:
				case LITERAL_TEMPLATE_STRING:
					return parseTypeString(dict.req(StdTranslateDict.K_OBJECT_NAME));
				case LITERAL_NUMBER:
					return parseTypeString("int32");
				case LITERAL_BOOL:
					return parseTypeString("bool");
				case LITERAL_JSON:
					return parseTypeString("JSON"+dict.req(StdTranslateDict.K_OBJECT_NAME));
				case MATCH_EXPR:
					return parseTypeString(inferMatchType((MatchExpr)expr,dict));
				case STRUCT_LITERAL:
					return ((StructLiteral)expr).type;
				case STATIC_CAST:
					return ((StaticCast)expr).type;
				case LITERAL_ARRAY:{
					ArrayLiteral al=(ArrayLiteral)expr;
					if(al.elemTypeOverride!=null){
						return parseTypeString(CodeUtil.arrayOf(dict,al.elemTypeOverride));
					}
					if(al.array==null||al.array.isEmpty()){
						return parseTypeString(CodeUtil.arrayOf(dict,dict.req(StdTranslateDict.K_OBJECT_NAME)));
					}
					String elem=null;
					for(ASTNode e: al.array){
						String t=inferExprType(dict,e);
						if(t==null||(elem!=null&&!elem.equals(t))){
							return parseTypeString(CodeUtil.arrayOf(dict,dict.req(StdTranslateDict.K_OBJECT_NAME)));
						}
						if(elem==null) elem=t;
					}
					return parseTypeString(CodeUtil.arrayOf(dict,elem));
				}
				default:
					return null;
			}
		}
	}
}
