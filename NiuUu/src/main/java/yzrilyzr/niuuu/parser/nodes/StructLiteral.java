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

/**
 * 结构体字面量（AST 语法糖）：`Type{...a, ...b, c: 1}`。
 * 由 S2.6 降级成「临时 struct 变量 + 按字段赋值」，展开按字段名合并，冲突编译错误。
 */
public class StructLiteral extends ASTNode{
	public final ArrayList<StructLiteralEntry> entries=new ArrayList<>();
	public TypeInfo type;
	@Override
	public ASTType getType(){
		return ASTType.STRUCT_LITERAL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(type,this);
		setParentForNodes(entries,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append(type!=null?type.toSource(cfg,0):"?").append("{");
		for(int i=0;i<entries.size();i++){
			sb.append(entries.get(i).toSource(cfg,0));
			if(i!=entries.size()-1) sb.append(", ");
		}
		sb.append("}");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(type!=null) type.visit(v);
			visitNodes(entries,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray es=new JsonArray();
		for(StructLiteralEntry e: entries) es.add(e.toJson());
		return JsonObject.of("astType",getType().name(),
							 "type",type!=null?type.toJson():null,"entries",es);
	}
}
