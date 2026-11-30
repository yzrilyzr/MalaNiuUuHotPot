package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;

import java.util.ArrayList;
import java.util.List;

/**
 * AST 输入到 IR 前的合规性检查。
 * <p>
 * 这里查的全是「应该在 AST Lowering 阶段消失的形态」：IR 只吃砖块节点，
 * 一旦某种语法糖既没被降级、IR 侧也不再认识它，就**必须在生成代码前**炸掉，
 * 而不是靠 IR 现场重新解析（那会变成"降级 + 现场解析"双轨，谁覆盖谁都说不清）。
 */
public class NiuUuASTToIRChecker implements ASTNodeVisitor{
	final StdTranslateDict dict;
	/**
	 * 符号表：只有运算符重载这一组检查需要（要问「这个类型是不是定义了 operator<op>」）。
	 * 拿不到时退化成只看语法形态，真正兜底交给 IR 生成侧的 fail-closed。
	 */
	private final NiuUuSymbolTable symbolTable;
	public NiuUuASTToIRChecker(NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict;
		this.symbolTable=symbolTable;
	}
	private static String normalize(String t){
		if(t==null) return null;
		String n=yzrilyzr.mala.CodeUtil.normalizeTypeName(t);
		if(n.endsWith("&")) n=n.substring(0,n.length()-1);
		if(n.isEmpty()||"auto".equals(n)||"null".equals(n)||"void".equals(n)) return null;
		return n;
	}
	// ============================================================
	// 运算符重载：必须在 AST Lowering 里变成方法调用，IR 不再有权重解析
	// ============================================================
	private static String typeNameOfSymbol(yzrilyzr.niuuu.symbol.Symbol s){
		if(s instanceof VariableSymbol v) return v.typeName;
		if(s instanceof FieldSymbol f) return f.typeName;
		if(s instanceof ParamSymbol p) return p.typeName;
		if(s instanceof FunctionSymbol f) return f.returnType;
		return null;
	}
	private static void error(ASTNode node,String msg){
		throw new IllegalArgumentException("Invalid node for ir, check ast lowering: "+node.getType()+" "+node+" msg: "+msg);
	}
	/**
	 * 表达式类型名；推不出来返回 null（调用方一律按"放行"处理，绝不因此报错）。
	 * <p>
	 * 只覆盖判据需要的几个形态：标识符（S2 已回填 resolvedType/resolvedSymbol）、
	 * 字段访问、下标、函数调用返回类型、`*p` / `&x`。
	 */
	private String typeNameOf(ASTNode n){
		if(n==null) return null;
		switch(n.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)n;
				if(id.resolvedType!=null&&id.resolvedType.name!=null){
					String t=yzrilyzr.mala.CodeUtil.typeNameOf(dict,id.resolvedType);
					if(t!=null&&!t.isEmpty()) return t;
				}
				return typeNameOfSymbol(id.resolvedSymbol);
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)n;
				return typeNameOf(ma.member);
			}
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)n;
				String at=typeNameOf(se.array);
				if(at==null) return null;
				if(at.endsWith("[]")) return at.substring(0,at.length()-2);
				if(at.endsWith("*")) return at.substring(0,at.length()-1);// 原始指针
				return null;   // 类的 operator[] 返回类型不在这里推（对应表达式本应已降级）
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)n;
				if(fc.callee instanceof Identifier id
				   &&id.resolvedSymbol instanceof FunctionSymbol f){
					return f.returnType;
				}
				return null;
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)n;
				if("*".equals(ue.op)){
					String ot=typeNameOf(ue.operand);
					if(ot==null) return null;
					if(ot.endsWith("&")) return ot.substring(0,ot.length()-1);
					if(ot.endsWith("*")) return ot.substring(0,ot.length()-1);
					return null;
				}
				if("&".equals(ue.op)){
					String ot=typeNameOf(ue.operand);
					return ot==null?null:ot+"*";
				}
				return null;
			}
			default:
				return null;
		}
	}
	@Override
	public boolean visit(ASTNode node){
		ASTType type=node.getType();
		switch(type){
			case LITERAL_TEMPLATE_STRING,// 模板字符串，应该在 AST 脱糖到 StringBuilder 标准库
					LITERAL_REGEXP,// 正则字面量，应该在 AST 脱糖到 Pattern.compile 标准库
					LITERAL_JSON,// JSON 字面量，应该在 AST 脱糖到动态填入，例如 SJF4J 的 JSONObject.of
					ASYNC_MODIFIER,// 异步+池名修饰，应该在 AST 脱糖到 AsyncTask 标准库
					LAMBDA_EXPR,// 闭包，应该在 AST 脱糖到匿名结构体 + 函数指针
					FOR_EACH_STMT,// 增强 for，应该在 AST 脱糖到 iterator/while 循环
					EXPR_TERNARY,// 三元运算符 a ? b : c ，应该在 AST 脱糖到控制流 if-else 块
					TYPE_ALIAS,// typealias 是编译期透明展开（语义层已记 aliasTarget）
					IMPORT,// import 语句只影响编译期可见性（S1 已注册 ImportSymbol，调用解析，靠依赖模块注册的外部符号 + ownerModule 判断跨模块调用），无需生成代码
					IMPORT_ID,// import 的符号名称
					CLASS_DECL,// 应该从符号表查询，转换为对象布局+普通函数，IR 层只认 FUNC_DECL（全局函数）、TYPE_INFO（物理大小）和 GLOBAL_VAR（VTable 数据）
					STRUCT_DECL,// 应该从符号表查询，转换为对象布局+普通函数
					INTERFACE_DECL,// 应该从符号表查询，转换为普通函数（带函数体的才转换）
					CONSTRUCTOR_DECL,// 应该降级为普通函数
					DESTRUCTOR_DECL,// 应该降级为普通函数
					ENUM_DECL,// 应该是使用位置直接替换为该符号对应的常量，不能出现在 IR
					MATCH_EXPR,// 模式匹配本质上就是复杂的 if-else 和跳转
					MATCH_CASE,// 模式匹配本质上就是复杂的 if-else 和跳转
					INITIALIZER_ENTRY,// 在 AST 阶段，直接降解为在构造函数体最前面插入的普通字段赋值语句
					STATIC_CAST,// STATIC_CAST 未在 AST Lowering 阶段降解：数值转换应降级为 CONVERT 指令/位运算，引用转换应直接消除节点，常量应直接折叠
					STRUCT_LITERAL,// 须降级为 VAR_DECL 加上一系列对字段的赋值（MEMBER_ACCESS 赋值）
					STRUCT_LITERAL_ENTRY,// 须降级为 VAR_DECL 加上一系列对字段的赋值（MEMBER_ACCESS 赋值）
					FUNC_PTR_TYPE,// 转成 TYPE_INFO 节点
					DELETE_STMT,//遇到 delete raw_ptr，直接变成 FUNC_CALL(__niuuu_memory_free, raw_ptr)。遇到 delete class_obj，直接展开为析构函数调用和内存释放。
					EXPORT// export 语句只影响符号表导出标记（语义层已处理），无需生成代码
					-> error(node,"非法 IR 节点");
			case MODIFIER -> {
				// 部分仅前端语义分析可见性用，不影响代码生成
				Modifier n=(Modifier)node;
				if(n.name.equals("public")||n.name.equals("private")||n.name.equals("protected")){
					error(node,"仍然包含修饰符");
				}
			}
			case LITERAL_NUMBER -> {
				NumberLiteral n=(NumberLiteral)node;
				if(n.numberType==NumberLiteral.NumberType.BIG_DECIMAL||n.numberType==NumberLiteral.NumberType.BIG_INTEGER){
					// 应该在 AST 脱糖 为标准库
					error(node,"仍然包含高级数字类型语法糖");
				}
			}
			case EXPR_NEW -> {
				NewExpr n=(NewExpr)node;
				if(!n.isRaw){
					// 应该在 AST 脱糖 为标准库
					error(node,"仍然包含 new 语法糖");
				}
			}
			case ANNOTATION -> {
				AnnotationNode n=(AnnotationNode)node;
				if(!n.isAtRuntime){
					// 不在运行期的应直接剔除
					error(node,"仍然包含非运行期注解");
				}
			}
			case EXPR_UNARY -> {
				UnaryExpr n=(UnaryExpr)node;
				if(n.op.equals("await")){
					// 应该在 AST 脱糖为标准库
					error(node,"仍然包含异步语法糖");
				}
				else if(n.op.equals("...")){
					// 应该在 AST 脱糖：1. 成员字段自动展开 2. 插入字段自动展开和添加的代码（例如JSON）
					error(node,"仍然包含展开语法糖");
				}
				else{
					checkUnaryOverload(n);
				}
			}
			case EXPR_BINARY -> {
				BinaryExpr n=(BinaryExpr)node;
				if(n.op.equals("?.")){
					// 应该在 AST 脱糖：if 检查 guard
					error(node,"仍然包含安全访问语法糖");
				}
				else{
					checkBinaryOverload(n);
				}
			}
			case SUBSCRIPT_EXPR -> checkSubscriptOverload((SubscriptExpr)node);
			case VAR_DECL -> {
				ValueDeclarator n=(ValueDeclarator)node;
				if(n.isAtStack&&n.type.isArr){
					// 检查栈上数组：应该在 AST 转换
					error(node,"仍然包含栈上数组语法糖");
				}
			}
			case TYPE_INFO -> {
				// 模板约束 TypeInfo（如 `T: DuckInterface`）会随泛型 AST 保留到
				// IR 检查；它不参与代码生成，真正使用时由 S2/IR 的成员与返回类型
				// 校验负责。这里不能因为约束信息而阻断合法模板。
			}
			case FUNC_DECL -> {
				FunctionDecl n=(FunctionDecl)node;
				if(!n.templateTypeName.isEmpty()){
					error(node,"函数泛型未单态化！存在未解析的泛型参数："+n.templateTypeName);
				}
			}
		}
		return true;
	}
	/**
	 * `a &lt;op&gt; b` 里 a（或 b）的类型定义了 {@code operator<op>} → 一定是没降级的漏网之鱼。
	 * <p>
	 * 降级后的形态是普通函数调用（{@code a.operator+(b)} 或全局 {@code operator+(a,b)}），
	 * 不再走 {@code BinaryExpr}；所以这里见到「类型上有对应 operator 的二元表达式」就可以报错。
	 * 推不出操作数类型时放行 —— 由 IR 生成侧按「操作数是引用/值语义类型且不是 ==/!=」硬错兜底。
	 */
	private void checkBinaryOverload(BinaryExpr n){
		String op=n.op;
		if(op==null||op.isEmpty()) return;
		// `s == null` / `s != null` 是引用比较（比指针是否为 0），不是运算符重载
		if(("==".equals(op)||"!=".equals(op))
		   &&(n.left instanceof NullValue||n.right instanceof NullValue)) return;
		String opName="operator"+op;
		String lt=typeNameOf(n.left);
		if(hasMemberOperator(lt,opName,1)){
			error(n,"运算符重载未在 AST Lowering 阶段降级："+lt+" 定义了 "+opName
					+"，应改写为成员调用 "+opName+"(…)，IR 不再做运算符重载解析");
		}
		// 全局运算符重载（模块级 `operator<op>(l: T, r: T)`，如 std 的 String 拼接）
		String rt=typeNameOf(n.right);
		if(lt!=null&&rt!=null&&hasGlobalOperator(opName,lt,rt)){
			error(n,"运算符重载未在 AST Lowering 阶段降级：存在全局 "+opName+"("+lt+", "+rt
					+")，应改写为该函数调用，IR 不再做运算符重载解析");
		}
	}
	/**
	 * 一元 `-x` / `!x` / `~x` / `+x` 的成员重载（0 个参数）。
	 */
	private void checkUnaryOverload(UnaryExpr n){
		String op=n.op;
		if(op==null||op.isEmpty()) return;
		String opName="operator"+op;
		String ot=typeNameOf(n.operand);
		if(hasMemberOperator(ot,opName,0)){
			error(n,"一元运算符重载未在 AST Lowering 阶段降级："+ot+" 定义了 "+opName
					+"，应改写为成员调用 "+opName+"()，IR 不再做运算符重载解析");
		}
	}
	/**
	 * `x[i]`：只有原始指针 `T*` 与栈上定长数组 `T[]` 的 `[]` 是内建快路径；
	 * 类（含 `Array&lt;T&gt;`）的 `[]` 是成员 `operator[]`，必须已经降级成
	 * `*(x.operator[](i))`。
	 */
	private void checkSubscriptOverload(SubscriptExpr n){
		String at=typeNameOf(n.array);
		if(at==null) return;
		if(at.endsWith("*")||at.endsWith("[]")) return;
		if(hasMemberOperator(at,"operator[]",1)){
			error(n,"下标未在 AST Lowering 阶段降级：类型 "+at+" 的 [] 是成员 operator[]"
					+"，应改写为 *(x.operator[](i))，IR 不再做运算符重载解析");
		}
	}
	// ============================================================
	// 尽力而为的静态类型推断（只用于上面几条"是否还停在语法糖形态"的判定）
	// ============================================================
	/**
	 * 类型自身是否定义了 `opName(args)`（argc 个形参）的成员运算符。
	 */
	private boolean hasMemberOperator(String typeName,String opName,int argc){
		TypeSymbol ts=typeSymbolOf(typeName);
		if(ts==null) return false;
		for(FunctionSymbol m: ts.methods.values()){
			if(opName.equals(m.originalName)&&m.params.size()==argc) return true;
		}
		return false;
	}
	/**
	 * 模块级（全局）`opName(l, r)` 是否存在（跨模块 std 的运算符从这里查）。
	 */
	private boolean hasGlobalOperator(String opName,String lt,String rt){
		if(symbolTable==null) return false;
		String l=normalize(lt);
		String r=normalize(rt);
		if(l==null||r==null) return false;
		List<String> ats=new ArrayList<>();
		ats.add(l);
		ats.add(r);
		try{
			return symbolTable.resolveByOriginalName(opName,ats)!=null;
		}catch(RuntimeException e){
			return false;   // 解析过程中的歧义等由 S2 负责报，这里只做存在性判断
		}
	}
	private TypeSymbol typeSymbolOf(String typeName){
		if(symbolTable==null||typeName==null) return null;
		String t=normalize(typeName);
		if(t==null) return null;
		try{
			return symbolTable.getType(t);
		}catch(RuntimeException e){
			return null;
		}
	}
}
