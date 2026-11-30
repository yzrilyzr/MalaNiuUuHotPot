package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.appendStmtOrCodeBlock;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class WhileStatement extends ASTNode{
	public ASTNode condition;
	public ASTNode body;
	@Override
	public ASTType getType(){
		return ASTType.WHILE_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(condition,this);
		setParentForNode(body,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("while").append("(").append(condition.toSource(cfg,0)).append(")");
		appendStmtOrCodeBlock(sb,body,cfg,depth);
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(condition!=null) condition.visit(v);
			if(body!=null) body.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"condition",
							 condition!=null?condition.toJson():null,"body",
							 body!=null?body.toJson():null);
	}
}
