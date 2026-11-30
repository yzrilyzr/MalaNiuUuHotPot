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

public class ArgumentList extends ASTNode{
	public ArrayList<ASTNode> args=new ArrayList<>();
	@Override
	public ASTType getType(){
		return ASTType.ARG_LIST;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(args,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("(");
		for(int i=0;i<args.size();i++){
			sb.append(removeIndent(args.get(i).toSource(cfg,depth)));
			if(i!=args.size()-1){
				sb.append(", ");
			}
		}
		sb.append(")");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(args,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(ASTNode n: args) arr.add(n.toJson());
		return JsonObject.of("astType",getType().name(),"args",arr);
	}
}
