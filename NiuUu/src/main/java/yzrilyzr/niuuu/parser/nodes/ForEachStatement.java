package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.appendStmtOrCodeBlock;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class ForEachStatement extends ASTNode{
	public ValueDeclStatement varDecl;
	public ASTNode iterableTarget;
	public ASTNode body;
	public transient Token token_in;//语法高亮用
	@Override
	public ASTType getType(){
		return ASTType.FOR_EACH_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(varDecl,this);
		setParentForNode(iterableTarget,this);
		setParentForNode(body,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("for(");
		if(varDecl!=null) sb.append(varDecl.toSource(cfg,0));
		sb.append(" in ");
		if(iterableTarget!=null) sb.append(iterableTarget.toSource(cfg,0));
		sb.append(")");
		appendStmtOrCodeBlock(sb,body,cfg,depth);
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(varDecl!=null) varDecl.visit(v);
			if(iterableTarget!=null) iterableTarget.visit(v);
			if(body!=null) body.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"varDecl",varDecl!=null?varDecl.toJson():null,"iterableTarget",
							 iterableTarget!=null?iterableTarget.toJson():null,"body",body!=null?body.toJson():null);
	}
}

