package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class StringLiteral extends ASTNode{
	public String value;
	public boolean isMultiLine;
	public StringLiteral(){
	}
	public StringLiteral(String value){
		this.value=value;
	}
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_STRING;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(isMultiLine){
			sb.append("\"\"\"");
			sb.append(value);
			sb.append("\"\"\"");
		}
		else{
			sb.append("\"");
			sb.append(value);
			sb.append("\"");
		}
		return sb.toString();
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
