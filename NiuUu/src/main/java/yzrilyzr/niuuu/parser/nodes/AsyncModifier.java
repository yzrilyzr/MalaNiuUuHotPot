package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;

public class AsyncModifier extends ASTNode{
	public Identifier poolName;
	@Override
	public ASTType getType(){
		return ASTType.ASYNC_MODIFIER;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(poolName,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("async");
		if(poolName!=null){
			sb.append("(\"").append(poolName.toSource(cfg,depth)).append("\")");
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(poolName!=null) poolName.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"poolName",poolName!=null?poolName.toJson():null);
	}
}
