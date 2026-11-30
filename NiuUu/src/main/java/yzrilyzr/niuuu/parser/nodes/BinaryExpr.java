package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.*;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.wrapChild;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class BinaryExpr extends ASTNode{
	public ASTNode left;
	public ASTNode right;
	public String op;
	/**
	 * 这个赋值是 **AST Lowering 注入的"初始化"**，不是源码里的赋值。
	 * <p>
	 * 顶层 `const g = new Object();` 降级后是 `const g_src_g;` + 函数体里
	 * `g_src_g = new Object();` —— 那条 store 是常量**唯一**的初始化路径，
	 * 但它长得和"给常量重新赋值"一模一样。C-50（const 只能初始化一次）见到本标记直接
	 * 跳过，不必为它开语法口子（用户规范：展开形只存在于编译器内部，源码写不出这种形态）。
	 */
	public boolean loweredInitAssign;
	public BinaryExpr(){}
	public BinaryExpr(ASTNode left,String op,ASTNode right){
		this.left=left;
		this.right=right;
		this.op=op;
	}
	@Override
	public ASTType getType(){
		return ASTType.EXPR_BINARY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(left,this);
		setParentForNode(right,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		int myPrec=getPrecedence();
		boolean rightAssoc=OperatorPrecedence.isRightAssociative(op);
		sb.append(wrapChild(left,left.toSource(cfg,0),myPrec,rightAssoc,true));
		sb.append(" ").append(op).append(" ");
		sb.append(wrapChild(right,right.toSource(cfg,0),myPrec,rightAssoc,false));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(left!=null) left.visit(v);
			if(right!=null) right.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"left",left!=null?left.toJson():null,"op",op,"right",right!=null?right.toJson():null);
	}
	@Override
	public int getPrecedence(){
		return OperatorPrecedence.getPrecedence(op);
	}
}
