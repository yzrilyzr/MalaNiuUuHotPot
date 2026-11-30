package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

/**
 * 类型别名声明：
 * <pre>
 *   type Handler = ()->void;
 *   type Test1 = (ICounter,int)->void;
 *   type Func&lt;T,R&gt; = (T)->R;
 * </pre>
 * 别名是透明的——编译期展开，运行时不生成任何东西。
 */
public class TypeAlias extends ASTNode{
	/**
	 * 别名名称
	 */
	public TypeInfo source;
	/**
	 * 别名指向的目标类型
	 */
	public TypeInfo target;
	/**
	 * 同项目内跨文件可见性
	 */
	public Modifier isPublic;
	@Override
	public ASTType getType(){
		return ASTType.TYPE_ALIAS;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(source,this);
		setParentForNode(target,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isPublic!=null){
			sb.append(isPublic.toSource(cfg,depth)).append(" ");
		}
		sb.append("typealias ").append(source.toSource(cfg,depth));
		sb.append(" = ").append(target.toSource(cfg,depth));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(source!=null) source.visit(v);
			if(target!=null) target.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"name",source!=null?source.toJson():null,"target",target!=null?target.toJson():null,
							 "isPublic",isPublic!=null?isPublic.toJson():null);
	}
}