package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class ThrowStatement extends ASTNode{
	public ASTNode expr;
	@Override
	public ASTType getType(){
		return ASTType.THROW_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(expr,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("throw ");
		sb.append(removeIndent(expr.toSource(cfg,depth)));
		sb.append(";");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(expr!=null) expr.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"expr",expr!=null?expr.toJson():null);
	}
}
