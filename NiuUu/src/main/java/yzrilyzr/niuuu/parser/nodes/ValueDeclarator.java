package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;

public class ValueDeclarator extends ASTNode{
	public Identifier name;
	public TypeInfo type;
	public ASTNode initializer;
	public boolean isAtStack;
	/**
	 * 该变量的类型是 auto 推断出来的，且推断结果带引用（初始化器是 `T&` 返回的调用，
	 * 如 `var b = x.begin()`）。此时变量类型里没有写 `&`（S2 的 auto 推断按右值语义
	 * 去掉了），但 IR 必须按**指针语义**处理：槽里存被引用者地址，`*b` 解引用、
	 * `b != e` 比地址、`++b` 按元素宽度步进。与显式 `var r: T&`（别名）语义不同。
	 */
	public boolean autoRefType;
	/**
	 * 声明里没写类型（`var x = expr;`），{@code type} 是 S2 从初始化器推断出来的。
	 * 「声明类型 vs 初始化器类型」校验（C-47）要跳过这类声明：
	 * 推断值本身就是 {@code inferArgType(初始化器)}，再拿 {@code inferExprType} 比一遍
	 * 只会在两者口径不同时（如 `&a` 在 IR 是 `T*`、在 S2 推断是 `T`）误报。
	 */
	public boolean autoInferred;
	/**
	 * C-158：本声明是 ARC 引用局部（NiuUuASTArcOwnership 登记，块尾由 AST 插入
	 * release）。IR 端 emitVarStmt 据此透传登记 functionCleanupLocals（try cleanup /
	 * trap 展开消费），不再自行判定引用类型。
	 */
	public boolean arcManaged;
	/**
	 * 本声明的析构由 AST 统一生命周期回调（NiuUuASTArcOwnership.destroySlot）发出
	 * （当前用于 struct 局部：AST 插入 __niuuu_destroy_struct）。IR 端据此跳过
	 * emitStructLocalDecl 里的 arcRegisterStructLocal，避免块尾双重析构。
	 * AST 未识别的边界情况（如 IR 阶段才实例化的模板体）不置位，仍走 IR 兜底。
	 */
	public boolean astManagedDestroy;
	@Override
	public ASTType getType(){
		return ASTType.VAR_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(type,this);
		setParentForNode(initializer,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append(name.toSource(cfg,depth));
		if(type!=null){
			sb.append(": ").append(type.toSource(cfg,depth));
		}
		if(initializer!=null){
			if(isAtStack){
				// 语法：name: Type(args) —— 类型已经输出过，这里只补参数列表，
				// 否则会重复输出类型名（如 var b: Vector2IVector2I(3, 4);）
				if(initializer.getType()==ASTType.FUNC_CALL&&((FunctionCall)initializer).args!=null){
					sb.append(((FunctionCall)initializer).args.toSource(cfg,0));
				}
				else{
					sb.append(initializer.toSource(cfg,0));
				}
			}
			else{
				sb.append(" = ");
				if(initializer.getType()==ASTType.LAMBDA_EXPR){
					sb.append(initializer.toSource(cfg,depth));
				}
				else{
					sb.append(initializer.toSource(cfg,0));
				}
			}
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(type!=null) type.visit(v);
			if(initializer!=null) initializer.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"type",type!=null?type.toJson():null,"initializer",
							 initializer!=null?initializer.toJson():null,"isAtStack",isAtStack);
	}
}
