package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class BooleanLiteral extends ASTNode{
	public final boolean value;
	public BooleanLiteral(boolean v){
		value=v;
	}
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_BOOL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return String.valueOf(value);
	}
	@Override
	public void visit(ASTNodeVisitor v){
		v.visit(this);
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"value",value);
	}
}
