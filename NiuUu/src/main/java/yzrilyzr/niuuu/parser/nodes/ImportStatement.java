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

public class ImportStatement extends ASTNode{
	public final ArrayList<ImportIdentifier> imports=new ArrayList<>();
	public Identifier moduleName;
	@Override
	public ASTType getType(){
		return ASTType.IMPORT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(moduleName,this);
		setParentForNodes(imports,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("import ");
		if(isStar()) sb.append("*");
		else if(imports.size()==1){
			sb.append(imports.get(0).toSource(cfg,depth));
		}
		else{
			sb.append("{ ");
			for(int i=0;i<imports.size();i++){
				sb.append(imports.get(i).toSource(cfg,depth));
				if(i!=imports.size()-1) sb.append(", ");
			}
			sb.append(" }");
		}
		sb.append(" from ");
		sb.append(moduleName.toSource(cfg,depth));
		sb.append(";");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(moduleName!=null) moduleName.visit(v);
			visitNodes(imports,v);
		}
	}
	public boolean isStar(){
		return imports.size()==1&&"*".equals(imports.get(0).fromName.value);
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(ImportIdentifier i: imports) arr.add(i.toJson());
		return JsonObject.of("astType",getType().name(),"moduleName",moduleName!=null?moduleName.toJson():null,"imports",arr);
	}
}
