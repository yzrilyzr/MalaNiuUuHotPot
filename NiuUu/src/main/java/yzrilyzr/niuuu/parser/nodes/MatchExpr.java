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
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

/**
 * 模式匹配表达式/语句（AST 语法糖）：`match(subject){ case ... -> ...; default -> ...; }`。
 */
public class MatchExpr extends ASTNode{
	public final ArrayList<MatchCase> cases=new ArrayList<>();
	public ASTNode subject;
	/**
	 * 可为 null（语句形态可省略 default；表达式形态由 lowering 报错）
	 */
	public ASTNode defaultValue;
	@Override
	public ASTType getType(){
		return ASTType.MATCH_EXPR;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(subject,this);
		setParentForNodes(cases,this);
		setParentForNode(defaultValue,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("match(").append(removeIndent(subject!=null?subject.toSource(cfg,0):"")).append("){\n");
		for(MatchCase c: cases){
			sb.append(c.toSource(cfg,depth+1)).append("\n");
		}
		if(defaultValue!=null){
			makeIndent(sb,depth+1);
			sb.append("default -> ").append(removeIndent(defaultValue.toSource(cfg,0))).append(";\n");
		}
		makeIndent(sb,depth);
		sb.append("}");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(subject!=null) subject.visit(v);
			visitNodes(cases,v);
			if(defaultValue!=null) defaultValue.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray cs=new JsonArray();
		for(MatchCase c: cases) cs.add(c.toJson());
		return JsonObject.of("astType",getType().name(),
							 "subject",subject!=null?subject.toJson():null,
							 "cases",cs,
							 "default",defaultValue!=null?defaultValue.toJson():null);
	}
}
