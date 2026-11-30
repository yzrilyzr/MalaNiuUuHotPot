package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

/**
 * 构造函数初始化成员的项目
 */
public class InitializerEntry extends ASTNode{
	public Identifier name;
	/**
	 * 单实参形态（字段初始化器）；多实参 `this(a,b)` 用 args
	 */
	public ASTNode expr;
	/**
	 * 构造委托 `this(a,b)` 的完整实参表；普通字段初始化器也可以只有 1 个
	 */
	public ArgumentList args;
	@Override
	public ASTType getType(){
		return ASTType.INITIALIZER_ENTRY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(expr,this);
		setParentForNode(args,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append(name.toSource(cfg,depth)).append("(");
		if(args!=null){
			// ArgumentList.toSource 自带括号；这里剥掉首尾各一个，避免 a((x))
			String s=removeIndent(args.toSource(cfg,depth));
			if(s.startsWith("(")&&s.endsWith(")")) s=s.substring(1,s.length()-1);
			sb.append(s);
		}
		else{
			sb.append(expr!=null?removeIndent(expr.toSource(cfg,depth)):"");
		}
		sb.append(")");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(expr!=null) expr.visit(v);
			if(args!=null) args.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,
							 "expr",expr!=null?expr.toJson():null,
							 "args",args!=null?args.toJson():null);
	}
}
