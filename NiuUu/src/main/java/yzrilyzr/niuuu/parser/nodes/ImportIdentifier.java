package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTType.IMPORT_ID;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;

public class ImportIdentifier extends ASTNode{
	public Identifier fromName;
	public Identifier asName;
	@Override
	public ASTType getType(){
		return IMPORT_ID;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(fromName,this);
		setParentForNode(asName,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append(fromName.toSource(cfg,depth+1));
		if(asName!=null){
			sb.append(" as ").append(asName.toSource(cfg,depth+1));
		}
		return sb.toString();
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"fromName",fromName!=null?fromName.toJson():null,"asName",asName!=null?asName.toJson():null);
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(fromName!=null) fromName.visit(v);
			if(asName!=null) asName.visit(v);
		}
	}
}
