package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class ParameterList extends ASTNode{
	public final ArrayList<Parameter> params=new ArrayList<>();
	@Override
	public ASTType getType(){
		return ASTType.PARAM_LIST;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(params,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("(");
		for(int i=0;i<params.size();i++){
			sb.append(removeIndent(params.get(i).toSource(cfg,depth)));
			if(i!=params.size()-1){
				sb.append(", ");
			}
		}
		sb.append(")");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(params,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(Parameter p: params) arr.add(p.toJson());
		return JsonObject.of("astType",getType().name(),"params",arr);
	}
}
