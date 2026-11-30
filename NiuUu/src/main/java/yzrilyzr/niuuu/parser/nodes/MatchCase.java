package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

/**
 * match 的一个分支：
 * <ul>
 *   <li>{@code case <pattern> -> <value>;}</li>
 *   <li>{@code case <binding> if (<guard>) -> <value>;}</li>
 *   <li>{@code default -> <value>;}</li>
 * </ul>
 */
public class MatchCase extends ASTNode{
	/**
	 * 普通 case 的比较表达式；binding 形态为 null
	 */
	public ASTNode pattern;
	/**
	 * `case val if(...)` 的绑定名；普通 case / default 为 null
	 */
	public Identifier binding;
	/**
	 * `if(...)` 条件；没有则 null
	 */
	public ASTNode guard;
	public ASTNode value;
	public boolean isDefault;
	@Override
	public ASTType getType(){
		return ASTType.MATCH_CASE;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(pattern,this);
		setParentForNode(binding,this);
		setParentForNode(guard,this);
		setParentForNode(value,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isDefault){
			sb.append("default -> ");
		}
		else if(binding!=null){
			sb.append("case ").append(binding.toSource(cfg,0));
			if(guard!=null) sb.append(" if(").append(removeIndent(guard.toSource(cfg,0))).append(")");
			sb.append(" -> ");
		}
		else{
			sb.append("case ").append(removeIndent(pattern!=null?pattern.toSource(cfg,0):"")).append(" -> ");
		}
		sb.append(removeIndent(value!=null?value.toSource(cfg,0):"")).append(";");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(pattern!=null) pattern.visit(v);
			if(binding!=null) binding.visit(v);
			if(guard!=null) guard.visit(v);
			if(value!=null) value.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"default",isDefault,
							 "pattern",pattern!=null?pattern.toJson():null,
							 "binding",binding!=null?binding.toJson():null,
							 "guard",guard!=null?guard.toJson():null,
							 "value",value!=null?value.toJson():null);
	}
}
