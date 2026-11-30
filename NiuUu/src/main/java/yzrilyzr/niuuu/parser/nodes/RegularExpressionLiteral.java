package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;

public class RegularExpressionLiteral extends ASTNode{
	public String value;
	public Identifier flags;
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_REGEXP;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(flags,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("/");
		sb.append(value);
		sb.append("/");
		if(flags!=null){
			sb.append(flags.toSource(cfg,depth+1));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		v.visit(this);
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"value",value,"flags",
							 flags!=null?flags.toJson():null);
	}
}
