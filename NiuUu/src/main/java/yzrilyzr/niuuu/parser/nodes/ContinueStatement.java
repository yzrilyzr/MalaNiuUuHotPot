package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class ContinueStatement extends ASTNode{
	public Identifier label;
	@Override
	public ASTType getType(){
		return ASTType.CONTINUE_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(label,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(label==null){
			sb.append("continue");
		}
		else{
			sb.append("continue ").append(removeIndent(label.toSource(cfg,depth)));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(label!=null) label.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"label",label!=null?label.toJson():null);
	}
}