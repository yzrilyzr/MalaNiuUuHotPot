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

public class ValueDeclStatement extends ASTNode{
	public final ArrayList<Modifier> modifiers=new ArrayList<>();
	public boolean isConst;
	public ArrayList<ValueDeclarator> values=new ArrayList<>();
	public boolean isStatic(){
		return yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(this,"static");
	}
	@Override
	public ASTType getType(){
		return ASTType.VAR_STMT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(values,this);
		setParentForNodes(modifiers,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		for(Modifier modifier: modifiers){
			sb.append(modifier.toSource(cfg,depth));
			sb.append(" ");
		}
		if(isConst) sb.append("const ");
		else sb.append("var ");
		for(int i=0;i<values.size();i++){
			ValueDeclarator v=values.get(i);
			sb.append(v.toSource(cfg,depth));
			if(i!=values.size()-1) sb.append(", ");
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(modifiers,v);
			visitNodes(values,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray mods=new JsonArray();
		for(Modifier m: modifiers) mods.add(m.toJson());
		JsonArray vals=new JsonArray();
		for(ValueDeclarator v: values) vals.add(v.toJson());
		return JsonObject.of("astType",getType().name(),"modifiers",mods,"isConst",isConst,"values",vals);
	}
}
