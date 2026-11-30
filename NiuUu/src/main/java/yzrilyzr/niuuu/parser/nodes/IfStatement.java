package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.*;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.appendStmtOrCodeBlock;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class IfStatement extends ASTNode{
	public ASTNode condition;
	public ASTNode thenPart;
	public ASTNode elsePart;
	public transient Token token_else;//语法高亮用
	@Override
	public ASTType getType(){
		return ASTType.IF_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(condition,this);
		setParentForNode(thenPart,this);
		setParentForNode(elsePart,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("if").append("(").append(removeIndent(condition.toSource(cfg,depth))).append(")");
		appendStmtOrCodeBlock(sb,thenPart,cfg,depth);
		if(elsePart!=null){
			if(thenPart!=null&&ASTUtil.isIndependentStatement(thenPart)){
				sb.append("else ");
			}
			else{
				sb.append("\n");
				makeIndent(sb,depth);
				sb.append("else\n");
				makeIndent(sb,depth+1);
			}
			if(ASTUtil.isIndependentStatement(elsePart)){
				sb.append(removeIndent(elsePart.toSource(cfg,depth)));
			}
			else{
				sb.append(removeIndent(elsePart.toSource(cfg,depth))).append(";\n");
			}
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(condition!=null) condition.visit(v);
			if(thenPart!=null) thenPart.visit(v);
			if(elsePart!=null) elsePart.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"condition",condition!=null?condition.toJson():null,"thenPart",
							 thenPart!=null?thenPart.toJson():null,"elsePart",elsePart!=null?elsePart.toJson():null);
	}
}

