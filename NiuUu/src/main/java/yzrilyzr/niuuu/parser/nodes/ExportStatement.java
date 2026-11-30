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
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class ExportStatement extends ASTNode{
	public final ArrayList<Identifier> exports=new ArrayList<>();
	@Override
	public ASTType getType(){
		return ASTType.EXPORT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(exports,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("export ");
		if(exports.size()==1){
			sb.append(exports.get(0).toSource(cfg,depth));
		}
		else{
			sb.append("{ ");
			for(int i=0;i<exports.size();i++){
				sb.append(exports.get(i).toSource(cfg,depth));
				if(i!=exports.size()-1) sb.append(", ");
			}
			sb.append(" }");
		}
		sb.append(";");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(exports,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(Identifier e: exports) arr.add(e.toJson());
		return JsonObject.of("astType",getType().name(),"exports",arr);
	}
}
