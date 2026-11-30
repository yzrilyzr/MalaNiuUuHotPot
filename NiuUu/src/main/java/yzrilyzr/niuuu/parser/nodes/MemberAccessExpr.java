package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;

public class MemberAccessExpr extends ASTNode{
	public ASTNode object;
	public Identifier member;
	/**
	 * 语义分析阶段填：区分实例/静态、字段/方法
	 */
	public AccessKind accessKind=AccessKind.UNKNOWN;
	/**
	 * 语义分析阶段填：限定父接口调用 `I1.this.test()` 的接口名（`I1`）。
	 * 非空表示这次调用要**直接调用该接口提供的默认实现**，不走虚分派。
	 */
	public String qualifiedSuperIface;
	/**
	 * 鸭子类型（无约束模板参数接收者）：`fn f&lt;T&gt;(x: T){ x.m(); }` 的 `x.m` 在声明处
	 * 没有具体类型可绑 —— S2 只标记延迟，真正的成员绑定发生在**实例化**时（AOT 单态化，
	 * 形参类型已被替换成实参类型）。实例化类型没有该成员 → IR 报错（fail-closed）。
	 */
	public boolean duckDeferred;
	public MemberAccessExpr(){}
	public MemberAccessExpr(ASTNode object,Identifier member){
		this.object=object;
		this.member=member;
	}
	/**
	 * 成员访问的种类
	 */
	public enum AccessKind{
		/**
		 * 尚未解析
		 */
		UNKNOWN,
		/**
		 * a.x —— 实例字段
		 */
		INSTANCE_FIELD,
		/**
		 * MyClass.count —— 静态字段
		 */
		STATIC_FIELD,
		/**
		 * a.inc() —— 实例方法
		 */
		INSTANCE_METHOD,
		/**
		 * MyClass.create() —— 静态方法
		 */
		STATIC_METHOD
	}
	@Override
	public ASTType getType(){
		return ASTType.MEMBER_ACCESS;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(object,this);
		setParentForNode(member,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		// 接收者不是原子表达式（三元 / 赋值等）时必须加括号：
		// `(a ? b : c).d` 不加括号会重解析成 `a ? b : c.d`（round-trip 不对称，语义也变）
		if(object!=null&&object.getPrecedence()!=Integer.MIN_VALUE){
			sb.append("(").append(object.toSource(cfg,0)).append(")");
		}
		else{
			assert object!=null;
			sb.append(object.toSource(cfg,depth));
		}
		sb.append(".").append(member.toSource(cfg,depth));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(object!=null) object.visit(v);
			if(member!=null) member.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"object",object!=null?object.toJson():null,"member",member!=null?member.toJson():null);
	}
}
