package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class StaticCast extends ASTNode{
	public TypeInfo type;
	public ASTNode expr;
	@Override
	public ASTType getType(){
		return ASTType.STATIC_CAST;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(type,this);
		setParentForNode(expr,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("cast<").append(type.toSource(cfg,0)).append(">(").append(expr.toSource(cfg,0)).append(")");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(type!=null) type.visit(v);
			if(expr!=null) expr.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"type",type!=null?type.toJson():null,"expr",expr!=null?expr.toJson():null);
	}
}
