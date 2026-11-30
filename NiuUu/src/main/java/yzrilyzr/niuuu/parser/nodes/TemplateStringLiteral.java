package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.ArrayList;
import java.util.List;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;

public class TemplateStringLiteral extends ASTNode{
	public final List<ASTNode> nodes=new ArrayList<>();
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_TEMPLATE_STRING;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(nodes,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("`");
		for(ASTNode node: nodes){
			if(node.getType()==ASTType.LITERAL_STRING){
				sb.append(((StringLiteral)node).value);
			}
			else{
				sb.append("${ ");
				sb.append(node.toSource(cfg,0));
				sb.append(" }");
			}
		}
		sb.append("`");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(nodes,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(ASTNode n: nodes) arr.add(n.toJson());
		return JsonObject.of("astType",getType().name(),"nodes",arr);
	}
	@Override
	public String toString(){
		return "TemplateStringLiteral{"+"nodes="+nodes+'}';
	}
}
