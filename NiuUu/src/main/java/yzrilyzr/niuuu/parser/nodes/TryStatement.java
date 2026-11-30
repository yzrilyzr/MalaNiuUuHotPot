package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeFirstIndent;

public class TryStatement extends ASTNode{
	public final ArrayList<CatchCause> catchCauses=new ArrayList<>();
	public CodeBlock tryBlock;
	public CodeBlock finallyBlock;
	@Override
	public ASTType getType(){
		return ASTType.TRY_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(tryBlock,this);
		setParentForNode(finallyBlock,this);
		setParentForNodes(catchCauses,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("try");
		sb.append(removeFirstIndent(tryBlock,cfg,depth));
		if(!catchCauses.isEmpty()){
			for(CatchCause c: catchCauses){
				sb.append(c.toSource(cfg,depth));
			}
		}
		if(finallyBlock!=null){
			sb.append("finally").append(removeFirstIndent(finallyBlock,cfg,depth));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(tryBlock!=null) tryBlock.visit(v);
			visitNodes(catchCauses,v);
			if(finallyBlock!=null) finallyBlock.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray catches=new JsonArray();
		for(CatchCause c: catchCauses) catches.add(c.toJson());
		return JsonObject.of("astType",getType().name(),"tryBlock",tryBlock!=null?tryBlock.toJson():null,"catchCauses",catches,"finallyBlock",
							 finallyBlock!=null?finallyBlock.toJson():null);
	}
}
