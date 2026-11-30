package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.*;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class EnumDecl extends ASTNode{
	public final ArrayList<ASTNode> enums=new ArrayList<>();//IDENTIFIER 或者 EXPR_BINARY
	public TypeInfo type;
	public Identifier name;
	public Modifier isPublic;//同项目内跨文件可见性
	public static String getEnumMemberName(ASTNode nn){
		return switch(nn.getType()){
			case IDENTIFIER -> ((Identifier)nn).value;
			case EXPR_BINARY -> ((Identifier)((BinaryExpr)nn).left).value;
			default -> throw new RuntimeException("Invalid enum member");
		};
	}
	@Override
	public ASTType getType(){
		return ASTType.ENUM_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNodes(enums,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isPublic!=null){
			sb.append(isPublic.toSource(cfg,depth)).append(" ");
		}
		sb.append("enum ").append(name.toSource(cfg,depth));
		if(type!=null){
			sb.append(": ").append(type.toSource(cfg,depth));
		}
		sb.append("{");
		ASTUtil.MemberComments plan=ASTUtil.planMemberComments(comments,enums);
		if(!isEmpty()||!plan.isEmpty()){
			sb.append("\n");
		}
		for(ASTNode v: enums){
			ASTUtil.emitMemberLeading(sb,plan,v,cfg,depth+1);
			if(v.getType()==ASTType.EXPR_BINARY){
				sb.append(v.toSource(cfg,depth+1));
				sb.append(";\n");
			}
			else if(v.getType()==ASTType.IDENTIFIER){
				makeIndent(sb,depth+1);
				sb.append(v.toSource(cfg,depth+1));
				sb.append(";\n");
			}
		}
		ASTUtil.emitCommentLines(sb,plan.trailing,cfg,depth+1);
		makeIndent(sb,depth);
		sb.append("}");
		return sb.toString();
	}
	public boolean isEmpty(){
		return enums.isEmpty();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			visitNodes(enums,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray flds=new JsonArray();
		for(ASTNode f: enums) flds.add(f.toJson());
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"type",type!=null?type.toJson():null,"enums",flds,
							 "isPublic",isPublic!=null?isPublic.toJson():null);
	}
}
