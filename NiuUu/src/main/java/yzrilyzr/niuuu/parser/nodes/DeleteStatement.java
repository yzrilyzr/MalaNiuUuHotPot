package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class DeleteStatement extends ASTNode{
	public ASTNode expr;
	public boolean isArray;
	/**
	 * C-153：AST Lowering 沿继承链选定的释放器（Object.operator_delete* 或用户覆盖）。
	 */
	public yzrilyzr.niuuu.symbol.Symbol deallocatorSymbol;
	@Override
	public ASTType getType(){
		return ASTType.DELETE_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(expr,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isArray) sb.append("delete[] ");
		else sb.append("delete ");
		sb.append(removeIndent(expr.toSource(cfg,depth)));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(expr!=null) expr.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"expr",expr!=null?expr.toJson():null,"isArray",isArray);
	}
}