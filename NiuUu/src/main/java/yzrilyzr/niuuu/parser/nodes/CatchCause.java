package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeFirstIndent;

public class CatchCause extends ASTNode{
	public ParameterList args;
	public CodeBlock block;
	@Override
	public ASTType getType(){
		return ASTType.CATCH_CAUSE;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(args,this);
		setParentForNode(block,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return "catch"+
			   args.toSource(cfg,depth)+
			   removeFirstIndent(block,cfg,depth);
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(args!=null) args.visit(v);
			if(block!=null) block.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"args",args!=null?args.toJson():null,"block",block!=null?block.toJson():null);
	}
}
