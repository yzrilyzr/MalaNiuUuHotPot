package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

/**
 * 结构体字面量里的一个条目：`name: expr` 或 `...expr`。
 */
public class StructLiteralEntry extends ASTNode{
	public Identifier name;     // spread 时为 null
	public ASTNode value;
	public boolean isSpread;
	@Override
	public ASTType getType(){
		return ASTType.STRUCT_LITERAL_ENTRY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(value,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		if(isSpread) return "..."+removeIndent(value!=null?value.toSource(cfg,0):"");
		return (name!=null?name.toSource(cfg,0):"")+": "+removeIndent(value!=null?value.toSource(cfg,0):"");
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(value!=null) value.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"spread",isSpread,
							 "name",name!=null?name.toJson():null,
							 "value",value!=null?value.toJson():null);
	}
}
