package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeFirstIndent;

public class DestructorFuncDecl extends ASTNode{
	public Identifier name;
	public CodeBlock code;
	/**
	 * 析构函数只能是 public；显式写了 public 时保留（toSource 原样写回），private 在 parser 直接报错。
	 */
	public Modifier isPublic;
	@Override
	public ASTType getType(){
		return ASTType.DESTRUCTOR_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(code,this);
		setParentForNode(isPublic,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isPublic!=null){
			sb.append(isPublic.toSource(cfg,depth)).append(" ");
		}
		sb.append("~");
		sb.append(name.toSource(cfg,depth));
		sb.append("()");
		sb.append(removeFirstIndent(code,cfg,depth));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			// 与 ConstructorFuncDecl 一致：可见性修饰符只参与前端语义，不进入 IR 遍历
			if(name!=null) name.visit(v);
			if(code!=null) code.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"code",
							 code!=null?code.toJson():null,"isPublic",isPublic!=null?isPublic.toJson():null);
	}
}
