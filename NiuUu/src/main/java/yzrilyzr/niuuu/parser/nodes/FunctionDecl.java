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
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeFirstIndent;

public class FunctionDecl extends ASTNode{
	public final ArrayList<ASTNode> modifiers=new ArrayList<>();
	// 模板参数：fn arraycopy<T>(...) 里的 <T>（AOT 单态化）
	public final ArrayList<TypeInfo> templateTypeName=new ArrayList<>();
	public TypeInfo returnType;
	public Identifier name;
	public ParameterList arguments;
	public CodeBlock code;
	public TypeInfo throwType;
	public boolean isStatic(){
		return yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(this,"static");
	}
	@Override
	public ASTType getType(){
		return ASTType.FUNC_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(returnType,this);
		setParentForNodes(templateTypeName,this);
		setParentForNode(arguments,this);
		setParentForNode(code,this);
		setParentForNode(throwType,this);
		setParentForNodes(modifiers,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		for(ASTNode n: modifiers){
			sb.append(n.toSource(cfg,depth)).append(" ");
		}
		sb.append("fn ").append(name.toSource(cfg,depth));
		if(!templateTypeName.isEmpty()){
			sb.append("<");
			for(int i=0;i<templateTypeName.size();i++){
				sb.append(templateTypeName.get(i).toSource(cfg,depth));
				if(i<templateTypeName.size()-1) sb.append(",");
			}
			sb.append(">");
		}
		sb.append(arguments.toSource(cfg,depth));
		if(throwType!=null){
			sb.append("throws ").append(throwType.toSource(cfg,depth));
		}
		if(returnType!=null) sb.append(": ").append(returnType.toSource(cfg,depth));
		if(isNative()||code==null){
			sb.append(";");
		}
		else{
			sb.append(removeFirstIndent(code,cfg,depth));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(modifiers,v);
			if(name!=null) name.visit(v);
			visitNodes(templateTypeName,v);
			if(arguments!=null) arguments.visit(v);
			if(returnType!=null) returnType.visit(v);
			if(throwType!=null) throwType.visit(v);
			if(code!=null) code.visit(v);
		}
	}
	public boolean isNative(){
		return yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(this,"native");
	}
	@Override
	public JsonObject toJson(){
		JsonArray mods=new JsonArray();
		for(ASTNode m: modifiers) mods.add(m.toJson());
		JsonArray tps=new JsonArray();
		for(TypeInfo tp: templateTypeName) tps.add(tp.toJson());
		return JsonObject.of("astType",getType().name(),"modifiers",mods,"returnType",
							 returnType!=null?returnType.toJson():null,"name",
							 name!=null?name.toJson():null,"templateTypeName",tps,"arguments",
							 arguments!=null?arguments.toJson():null,"code",
							 code!=null?code.toJson():null,
							 "throwType",throwType!=null?throwType.toJson():null);
	}
}
