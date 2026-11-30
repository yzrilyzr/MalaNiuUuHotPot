package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.ast.TokenReader;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;
import yzrilyzr.niuuu.symbol.Symbol;

public class Identifier extends ASTNode{
	public String value;
	/**
	 * 语义分析阶段绑定：这个标识符指向的类型（S1 或 S2 填）
	 */
	public TypeInfo resolvedType;
	/**
	 * 语义分析阶段绑定：这个标识符实际指向的符号（S1 或 S2 填）
	 */
	public Symbol resolvedSymbol;
	public Identifier(){}
	public Identifier(TokenReader tokens){
		setSourceIndex(tokens);
		this.value=tokens.getString();
	}
	public Identifier(String v){
		this.value=v;
	}
	@Override
	public int hashCode(){
		return value.hashCode();
	}
	@Override
	public ASTType getType(){
		return ASTType.IDENTIFIER;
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
