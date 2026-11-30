package yzrilyzr.niuuu.scope;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;

import java.util.Stack;

import static yzrilyzr.mala.CodeUtil.typeNameOf;

/**
 * 作用域构建器：遍历 AST，为每个作用域节点创建 Scope 对象，
 * 并将声明注册到对应的作用域中。
 */
public class ScopeBuilder{
	/**
	 * 构建作用域，返回文件级作用域（SourceScope）。
	 *
	 * @param dict
	 * @param root         抽象语法树根节点
	 * @param projectScope 项目级作用域（全局根）
	 * @return 文件级作用域
	 */
	public static SourceScope buildScopes(StdTranslateDict dict,NiuUuASTRoot root,ProjectScope projectScope){
		// 创建文件作用域，其父作用域为项目作用域
		SourceScope fileScope=new SourceScope(projectScope,root);
		projectScope.registerSource(root.sourceName,fileScope);
		// 使用栈来维护当前作用域链
		Stack<Scope> stack=new Stack<>();
		stack.push(projectScope);
		stack.push(fileScope);
		// 开始递归遍历
		traverse(dict,root,stack);
		return fileScope;
	}
	/**
	 * 递归遍历 AST 节点，维护作用域栈。
	 */
	private static void traverse(StdTranslateDict dict,ASTNode node,Stack<Scope> stack){
		if(node==null) return;
		// 当前作用域 = 栈顶
		Scope currentScope=stack.peek();
		// 设置节点的作用域引用（便于后续类型解析和 LSP 功能）
		node.scope=currentScope;
		// 根据节点类型处理声明和创建子作用域
		// 默认不创建新作用域，使用当前作用域
		Scope newScope=currentScope;
		switch(node.getType()){
			case CONSTRUCTOR_DECL:{
				ConstructorFuncDecl ctor=(ConstructorFuncDecl)node;
				// 构造函数不产生新的类型符号，只产生一个新的作用域
				newScope=new Scope(currentScope,ctor);
				ctor.scope=newScope;
				// 注册参数
				if(ctor.arguments!=null){
					for(Parameter param: ctor.arguments.params){
						if(param.name==null) continue;
						ParamSymbol paramSym=new ParamSymbol(param.name.value,
															 yzrilyzr.mala.CodeUtil.declTypeName(dict,param),false);
						paramSym.isVarArg=param.isVarArg;
						paramSym.declaration=param;
						newScope.declare(paramSym);
						param.scope=newScope;
					}
				}
				break;
			}
			case DESTRUCTOR_DECL:{
				DestructorFuncDecl dtor=(DestructorFuncDecl)node;
				newScope=new Scope(currentScope,dtor);
				dtor.scope=newScope;
				// 析构无参数
				break;
			}
			case LAMBDA_EXPR:{
				LambdaExpr lambda=(LambdaExpr)node;
				newScope=new Scope(currentScope,lambda);
				lambda.scope=newScope;
				if(lambda.parameterList!=null){
					for(Parameter param: lambda.parameterList.params){
						ParamSymbol paramSym=new ParamSymbol(param.name.value,
															 yzrilyzr.mala.CodeUtil.declTypeName(dict,param),false);
						paramSym.isVarArg=param.isVarArg;
						paramSym.declaration=param;
						newScope.declare(paramSym);
						param.scope=newScope;
					}
				}
				break;
			}
			case BLOCK:{
				CodeBlock block=(CodeBlock)node;
				newScope=new Scope(currentScope,block);
				block.scope=newScope;
				break;
			}
			case FOR_STMT:{
				ForStatement forStmt=(ForStatement)node;
				// 为 for 语句创建新作用域（用于包含初始化变量）
				newScope=new Scope(currentScope,forStmt);
				forStmt.scope=newScope;
				// 注意：condition 和 increment 也在该作用域内，但不会声明新变量。
				// body 如果是 CodeBlock，会创建自己的子作用域。
				break;
			}
			// IF_STMT 和 WHILE_STMT 通常不创建新作用域，因为 condition 不引入新变量。
			// 它们的 body 如果是 CodeBlock，会通过 BLOCK 分支创建作用域。
			case IF_STMT:
			case WHILE_STMT:
				// 不创建新作用域，保持当前作用域
				break;
			// ---------- FOR_EACH_STMT 分支 ----------
			// 循环变量是 `for(const e in arr)` 的 `varDecl`（一个 VAR_STMT 子节点），必须
			// 落在**循环自己的作用域**里。以前这里没有分支 → 循环变量被声明进外层函数作用域：
			// 同一个函数里先 `for(const e in arr)` 再 `for(var e: int in arr)`，第二个 `e` 会
			// 撞上第一个（const）符号，`e = e + 1` 就被当成"给常量赋值"（C-50 报错，实为遮蔽错）。
			// 循环体若是 CodeBlock，仍会自己再开一层作用域。
			case FOR_EACH_STMT:{
				ForEachStatement fe=(ForEachStatement)node;
				newScope=new Scope(currentScope,fe);
				fe.scope=newScope;
				break;
			}
			// ---------- CLASS_DECL 分支 ----------
			case CLASS_DECL:{
				ClassDecl cls=(ClassDecl)node;
				TypeSymbol typeSym=new TypeSymbol(cls.name.name.value,cls);
				typeSym.isPublic=cls.isPublic!=null;
				currentScope.declare(typeSym);
				newScope=new Scope(currentScope,cls);
				cls.scope=newScope;
				// ★ 新增：把字段注册为 FieldSymbol
				for(ValueDeclStatement stmt: cls.fields){
					boolean isStatic=stmt.isStatic();
					boolean isConst=stmt.isConst;
					for(ValueDeclarator d: stmt.values){
						if(d.name==null) continue;
						String typeName=(d.type!=null)?typeNameOf(dict,d.type):"auto";
						FieldSymbol fieldSym=new FieldSymbol(d.name.value,typeName);
						fieldSym.isStatic=isStatic;
						fieldSym.isConst=isConst;
						fieldSym.declaration=d;
						newScope.declare(fieldSym);
						d.scope=newScope;
					}
				}
				break;
			}
			// ---------- STRUCT_DECL 分支 ----------
			case STRUCT_DECL:{
				StructDecl st=(StructDecl)node;
				TypeSymbol typeSym=new TypeSymbol(st.name.name.value,st);
				typeSym.isPublic=st.isPublic!=null;
				currentScope.declare(typeSym);
				newScope=new Scope(currentScope,st);
				st.scope=newScope;
				// ★ 新增：字段注册
				for(ASTNode f: st.fields){
					if(f.getType()==ASTType.VAR_STMT){
						ValueDeclStatement stmt=(ValueDeclStatement)f;
						for(ValueDeclarator d: stmt.values){
							if(d.name==null) continue;
							String typeName=(d.type!=null)?typeNameOf(dict,d.type):"auto";
							FieldSymbol fieldSym=new FieldSymbol(d.name.value,typeName);
							fieldSym.declaration=d;
							newScope.declare(fieldSym);
							d.scope=newScope;
						}
					}
					// TYPE_INFO（嵌入字段）暂不处理
				}
				break;
			}
			// ---------- INTERFACE_DECL 分支 ----------
			case INTERFACE_DECL:{
				InterfaceDecl itf=(InterfaceDecl)node;
				TypeSymbol typeSym=new TypeSymbol(itf.name.name.value,itf);
				typeSym.isPublic=itf.isPublic!=null;                     // ← 新增
				currentScope.declare(typeSym);
				newScope=new Scope(currentScope,itf);
				itf.scope=newScope;
				break;
			}
			// ---------- FUNC_DECL 分支 ----------
			case FUNC_DECL:{
				FunctionDecl func=(FunctionDecl)node;
				FunctionSymbol funcSym=new FunctionSymbol(func.name.value,func);
				funcSym.isPublic=ASTUtil.hasModifier(func.modifiers,"public");   // ← 新增
				currentScope.declare(funcSym);
				newScope=new Scope(currentScope,func);
				func.scope=newScope;
				if(func.arguments!=null){
					for(Parameter param: func.arguments.params){
						if(param.name==null) continue;
						VariableSymbol paramSym=new VariableSymbol(param.name.value,param);
						newScope.declare(paramSym);
						param.scope=newScope;
					}
				}
				break;
			}
			// ---------- VAR_STMT 分支 ----------
			case VAR_STMT:{
				ValueDeclStatement vd=(ValueDeclStatement)node;
				// ★ 新增：类/结构体内部的字段已在 CLASS_DECL/STRUCT_DECL 分支注册过
				if(node.parent instanceof ClassDecl||node.parent instanceof StructDecl){
					break;
				}
				boolean isPublic=ASTUtil.hasModifier(vd.modifiers,"public");
				for(ValueDeclarator d: vd.values){
					// C-168：同一作用域不允许重复声明同名变量。Scope.declare 原本对同名
					// 静默忽略，导致两个声明共用同一栈槽：ARC 层登记两条 RefLocal、块尾
					// 两条 releasePair 作用于同一槽，第一条置 null 后第二条空转 → 泄漏。
					// 只查当前层（resolveLocal），内层遮蔽外层仍然合法。
					// 只检查用户源码里真实写的声明：EarlyLowering 在 S0 之前运行，
					// 闭包捕获等 pass 会生成 __fn / self 等局部（srcToken=null、
					// parent=null），它们由 pass 精确控制生命周期，不受用户级约束。
					String dname=d.name.value;
					Symbol dup=(dname!=null&&d.srcToken!=null)
							?currentScope.resolveLocal(dname):null;
					if(dup!=null){
						yzrilyzr.niuuu.semantic.SemanticUtil.error(
								"同一作用域内重复声明变量 `"+dname+"`",d);
					}
					VariableSymbol varSym=new VariableSymbol(d.name.value,d);
					varSym.isPublic=isPublic;
					// const 标记必须跟着走：局部 const 的再赋值校验（C-50）唯一定据就是它，
					// 以前这里没传，函数体里的 `const x = 1; x = 2;` 完全查不出来。
					varSym.isConst=vd.isConst;
					currentScope.declare(varSym);
					d.scope=currentScope;
				}
				break;
			}
			// ---------- CATCH_CAUSE 分支 ----------
			// catch 参数是**块级局部变量**，必须建作用域 + 注册符号。以前没有这个分支：
			// `catch(e: MyErr){ var t: String = e.get(); }` 里 `e` 解析不到符号 →
			// S2 拿不到 owner 类型 → 成员调用的 resolvedSymbol/resolvedType 全空 →
			// IR 的 isOwnedExpr 判不出「返回引用的方法调用」，调用点额外 retain 一次
			// → 被调方 return 已经 retain 过，这次多出来的 +1 没人释放：每抛一次异常
			// 漏一条 message String + 数据缓冲（C-149 实测 3 次抛 = 3 组共 9 块）。
			// catch 块本身是 CodeBlock，会再开一层子作用域，参数经作用域链可见。
			case CATCH_CAUSE:{
				CatchCause cc=(CatchCause)node;
				newScope=new Scope(currentScope,cc);
				cc.scope=newScope;
				if(cc.args!=null){
					for(Parameter param: cc.args.params){
						if(param==null||param.name==null) continue;
						VariableSymbol paramSym=new VariableSymbol(param.name.value,param);
						newScope.declare(paramSym);
						param.scope=newScope;
					}
				}
				break;
			}
			// 其他节点可根据需要添加
			default:
				// 不创建新作用域
				break;
		}
		// 如果创建了新作用域，将其压入栈，以便子节点使用
		if(newScope!=currentScope){
			stack.push(newScope);
		}
		// 递归处理所有子节点
		for(ASTNode child: node.getChildren()){
			// 如果子节点是已经手动处理过的参数（例如 FUNC_DECL 中的参数），
			// 由于我们已经在 FUNC_DECL 分支中设置了它们的 scope 并注册了符号，
			// 再次递归不会造成重复注册（declare 会检查重复），但会重复设置 scope。
			// 这不影响结果，但为了效率，可以跳过某些节点。这里我们统一处理。
			traverse(dict,child,stack);
		}
		// 如果创建了新作用域，遍历完子节点后弹出
		if(newScope!=currentScope){
			stack.pop();
		}
	}
}