package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class Modifier extends ASTNode{
	public final String name;
	public Modifier(String string){
		name=string;
	}
	@Override
	public ASTType getType(){
		return ASTType.MODIFIER;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return name;
	}
	@Override
	public void visit(ASTNodeVisitor v){
		v.visit(this);
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"name",name);
	}
}
