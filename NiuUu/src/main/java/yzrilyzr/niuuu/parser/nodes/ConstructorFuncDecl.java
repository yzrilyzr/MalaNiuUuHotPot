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

public class ConstructorFuncDecl extends ASTNode{
	public final ArrayList<InitializerEntry> initializers=new ArrayList<>();
	public Identifier name;
	public ParameterList arguments;
	public CodeBlock code;
	public Modifier isPublicOrPrivate;//是否仅本文件内可见，或者全部可见
	@Override
	public ASTType getType(){
		return ASTType.CONSTRUCTOR_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(arguments,this);
		setParentForNode(code,this);
		setParentForNodes(initializers,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isPublicOrPrivate!=null){
			sb.append(isPublicOrPrivate.toSource(cfg,depth)).append(" ");
		}
		sb.append(name.toSource(cfg,depth)).append(arguments.toSource(cfg,depth));
		if(!initializers.isEmpty()){
			sb.append(": ");
			for(int i=0;i<initializers.size();i++){
				sb.append(initializers.get(i).toSource(cfg,depth));
				if(i!=initializers.size()-1){
					sb.append(", ");
				}
			}
		}
		sb.append(removeFirstIndent(code,cfg,depth));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(arguments!=null) arguments.visit(v);
			visitNodes(initializers,v);
			if(code!=null) code.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray inits=new JsonArray();
		for(InitializerEntry e: initializers) inits.add(e.toJson());
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"arguments",arguments!=null?arguments.toJson():null,
							 "initializers",inits,"code",code!=null?code.toJson():null,"isPublic",
							 isPublicOrPrivate!=null?isPublicOrPrivate.toJson():null);
	}
}
