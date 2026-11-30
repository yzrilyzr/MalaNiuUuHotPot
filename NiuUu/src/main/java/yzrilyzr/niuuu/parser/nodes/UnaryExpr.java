package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.wrapChild;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class UnaryExpr extends ASTNode{
	public final boolean isPrefix;
	public final String op;
	public ASTNode operand;
	public UnaryExpr(String op,ASTNode operand,boolean isPrefix){
		this.isPrefix=isPrefix;
		this.operand=operand;
		this.op=op;
	}
	@Override
	public ASTType getType(){
		return ASTType.EXPR_UNARY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(operand,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		int myPrec=getPrecedence();
		if(isPrefix){
			if("await".equals(op)) sb.append(op).append(" ");
			else sb.append(op);
			sb.append(wrapChild(operand,operand.toSource(cfg,0),myPrec,false,false));
		}
		else{
			sb.append(wrapChild(operand,operand.toSource(cfg,0),myPrec,false,true)).append(op);
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(operand!=null) operand.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"isPrefix",isPrefix,"op",op,"operand",operand!=null?operand.toJson():null);
	}
	@Override
	public int getPrecedence(){
		return isPrefix?3:2;
	}
}