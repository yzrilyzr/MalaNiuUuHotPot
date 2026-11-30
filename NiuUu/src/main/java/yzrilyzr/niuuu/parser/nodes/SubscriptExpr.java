package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class SubscriptExpr extends ASTNode{
	public ASTNode array;
	public ASTNode index;
	public SubscriptExpr(){}
	public SubscriptExpr(ASTNode array,ASTNode index){
		this.array=array;
		this.index=index;
	}
	@Override
	public ASTType getType(){
		return ASTType.SUBSCRIPT_EXPR;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(array,this);
		setParentForNode(index,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		// 数组表达式不是原子时加括号（同 MemberAccessExpr：`(a ? b : c)[0]`）
		if(array!=null&&array.getPrecedence()!=Integer.MIN_VALUE){
			sb.append("(").append(array.toSource(cfg,0)).append(")");
		}
		else{
			assert array!=null;
			sb.append(array.toSource(cfg,depth));
		}
		sb.append("[").append(index.toSource(cfg,depth)).append("]");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(array!=null) array.visit(v);
			if(index!=null) index.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"array",array!=null?array.toJson():null,"index",index!=null?index.toJson():null);
	}
}
