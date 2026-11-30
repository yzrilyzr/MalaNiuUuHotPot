package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.*;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class InterfaceDecl extends ASTNode{
	public final ArrayList<TypeInfo> extendsList=new ArrayList<>();
	public final ArrayList<ValueDeclStatement> staticConstList=new ArrayList<>();
	public final ArrayList<FunctionDecl> methods=new ArrayList<>();
	public TypeInfo name;
	public Modifier isPublic;//同项目内跨文件可见性
	@Override
	public ASTType getType(){
		return ASTType.INTERFACE_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNodes(extendsList,this);
		setParentForNodes(staticConstList,this);
		setParentForNodes(methods,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(isPublic!=null){
			sb.append(isPublic.toSource(cfg,depth)).append(" ");
		}
		sb.append("interface ").append(name.toSource(cfg,depth));
		if(!extendsList.isEmpty()){
			sb.append(": ");
			for(int i=0, extendsListSize=extendsList.size();i<extendsListSize;i++){
				TypeInfo t=extendsList.get(i);
				sb.append(t.toSource(cfg,depth+1));
				if(i<extendsListSize-1){
					sb.append(", ");
				}
			}
		}
		sb.append("{");
		ASTUtil.MemberComments plan=ASTUtil.planMemberComments(comments,allMembers());
		if(!isEmpty()||!plan.isEmpty()){
			sb.append("\n");
		}
		for(ValueDeclStatement v: staticConstList){
			ASTUtil.emitMemberLeading(sb,plan,v,cfg,depth+1);
			sb.append(v.toSource(cfg,depth+1));
			sb.append(";\n");
		}
		for(FunctionDecl v: methods){
			ASTUtil.emitMemberLeading(sb,plan,v,cfg,depth+1);
			sb.append(v.toSource(cfg,depth+1));
			sb.append("\n");
		}
		ASTUtil.emitCommentLines(sb,plan.trailing,cfg,depth+1);
		makeIndent(sb,depth);
		sb.append("}");
		return sb.toString();
	}
	public boolean isEmpty(){
		return methods.isEmpty()&&staticConstList.isEmpty();
	}
	private java.util.List<ASTNode> allMembers(){
		java.util.ArrayList<ASTNode> l=new java.util.ArrayList<>();
		l.addAll(staticConstList);
		l.addAll(methods);
		return l;
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			visitNodes(extendsList,v);
			visitNodes(staticConstList,v);
			visitNodes(methods,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray exts=new JsonArray();
		for(TypeInfo t: extendsList) exts.add(t.toJson());
		JsonArray scs=new JsonArray();
		for(ValueDeclStatement v: staticConstList) scs.add(v.toJson());
		JsonArray mths=new JsonArray();
		for(FunctionDecl m: methods) mths.add(m.toJson());
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,
							 "extendsList",exts,"staticConstList",scs,"methods",mths,"isPublic",
							 isPublic!=null?isPublic.toJson():null);
	}
}
