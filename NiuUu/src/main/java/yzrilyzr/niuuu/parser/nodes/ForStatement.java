package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.appendStmtOrCodeBlock;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class ForStatement extends ASTNode{
	public ASTNode initializer;
	public ASTNode condition;
	public ASTNode increment;
	public ASTNode body;
	@Override
	public ASTType getType(){
		return ASTType.FOR_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(increment,this);
		setParentForNode(condition,this);
		setParentForNode(increment,this);
		setParentForNode(body,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("for(");
		if(initializer!=null) sb.append(initializer.toSource(cfg,0));
		sb.append("; ");
		if(condition!=null) sb.append(condition.toSource(cfg,0));
		sb.append("; ");
		if(increment!=null) sb.append(increment.toSource(cfg,0));
		sb.append(")");
		appendStmtOrCodeBlock(sb,body,cfg,depth);
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(initializer!=null) initializer.visit(v);
			if(condition!=null) condition.visit(v);
			if(increment!=null) increment.visit(v);
			if(body!=null) body.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"initializer",
							 initializer!=null?initializer.toJson():null,"condition",
							 condition!=null?condition.toJson():null,"increment",
							 increment!=null?increment.toJson():null,"body",
							 body!=null?body.toJson():null);
	}
}
