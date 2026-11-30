package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class ArrayLiteral extends ASTNode{
	public ArrayList<ASTNode> array=new ArrayList<>();
	/**
	 * 编译器内部：强制元素类型（可变参数 AST 降级生成 `Array<元素>` 实参时使用）。
	 * 源码里写不出来，toSource 不输出；S2/IR 推断数组字面量类型时优先用它。
	 */
	public String elemTypeOverride;
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_ARRAY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(array,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("[");
		for(int i=0;i<array.size();i++){
			String s=array.get(i).toSource(cfg,depth);
			sb.append(removeIndent(s));
			if(i!=array.size()-1) sb.append(", ");
		}
		sb.append("]");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(array,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(ASTNode n: array) arr.add(n.toJson());
		return JsonObject.of("astType",getType().name(),"array",arr);
	}
}
