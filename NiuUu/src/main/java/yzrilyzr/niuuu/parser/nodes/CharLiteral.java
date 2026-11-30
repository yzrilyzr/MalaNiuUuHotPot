package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class CharLiteral extends ASTNode{
	public String value;
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_CHAR;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		// value 是词法阶段原样保留的引号内文本（转义序列保持 `\n` 这种两字符形式），
		// 因此这里直接补回单引号即可，round-trip 才能成立。
		return '\''+
			   (value==null?"":value)+
			   '\'';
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
