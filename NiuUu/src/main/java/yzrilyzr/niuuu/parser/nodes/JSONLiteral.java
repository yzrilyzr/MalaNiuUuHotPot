package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.LinkedHashMap;
import java.util.Map;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class JSONLiteral extends ASTNode{
	public final LinkedHashMap<Identifier,ASTNode> map=new LinkedHashMap<>();
	@Override
	public ASTType getType(){
		return ASTType.LITERAL_JSON;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		for(Map.Entry<Identifier,ASTNode> entry: map.entrySet()){
			setParentForNode(entry.getKey(),this);
			setParentForNode(entry.getValue(),this);
		}
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("{\n");
		makeIndent(sb,depth+1);
		int i=0;
		for(Map.Entry<Identifier,ASTNode> ent: map.entrySet()){
			String k=ent.getKey().value;
			if(isValidID(k)){
				sb.append(k);
			}
			else{
				sb.append("\"");
				sb.append(k);
				sb.append("\"");
			}
			sb.append(": ");
			sb.append(removeIndent(ent.getValue().toSource(cfg,depth+1)));
			if(i!=map.size()-1){
				sb.append(", ");
				sb.append("\n");
				makeIndent(sb,depth+1);
			}
			i++;
		}
		sb.append("\n");
		makeIndent(sb,depth);
		sb.append("}");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			for(Map.Entry<Identifier,ASTNode> entry: map.entrySet()){
				entry.getKey().visit(v);
				entry.getValue().visit(v);
			}
		}
	}
	public static boolean isValidID(String id){
		// 规则1：不能为 null 或空字符串
		if(id==null||id.isEmpty()){
			return false;
		}
		// 规则2：首字符必须是字母、下划线或美元符号
		char first=id.charAt(0);
		if(!Character.isJavaIdentifierStart(first)){
			return false;
		}
		// 规则3：后续字符必须是字母、数字、下划线或美元符号
		for(int i=1;i<id.length();i++){
			if(!Character.isJavaIdentifierPart(id.charAt(i))){
				return false;
			}
		}
		return true;
	}
	@Override
	public JsonObject toJson(){
		JsonObject mapObj=new JsonObject();
		for(Map.Entry<Identifier,ASTNode> e: map.entrySet()) mapObj.put(e.getKey().value,e.getValue().toJson());
		return JsonObject.of("astType",getType().name(),"map",mapObj);
	}
}
