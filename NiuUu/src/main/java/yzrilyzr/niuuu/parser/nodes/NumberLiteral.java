package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class NumberLiteral extends ASTNode{
	public String value;
	public NumberType numberType;
	public int radix;
	public NumberLiteral(){
	}
	public NumberLiteral(String value){
		this.value=value;
		detectType();
	}
	public void detectType(){
		if(value.endsWith("n")||value.endsWith("N")){
			numberType=NumberType.BIG_INTEGER;
		}
		else if(value.endsWith("m")||value.endsWith("M")){
			numberType=NumberType.BIG_DECIMAL;
		}
		else if(value.endsWith("l")||value.endsWith("L")){
			numberType=NumberType.LONG;
		}
		else if(value.endsWith("f")||value.endsWith("F")){
			numberType=NumberType.FLOAT;
		}
	}
	public enum NumberType{
		BIG_INTEGER,
		BIG_DECIMAL,
		FLOAT,
		DOUBLE,
		INT,
		LONG
	}
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_NUMBER;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return value;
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
