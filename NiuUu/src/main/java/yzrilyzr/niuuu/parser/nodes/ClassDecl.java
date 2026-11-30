package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.*;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class ClassDecl extends ASTNode{
	public final ArrayList<TypeInfo> implementsList=new ArrayList<>();
	public final ArrayList<ValueDeclStatement> fields=new ArrayList<>();
	public final ArrayList<ConstructorFuncDecl> constructors=new ArrayList<>();
	public final ArrayList<FunctionDecl> methods=new ArrayList<>();
	public TypeInfo name;
	public DestructorFuncDecl destructor;
	public Modifier isPublic;//同项目内跨文件可见性
	@Override
	public ASTType getType(){
		return ASTType.CLASS_DECL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(destructor,this);
		setParentForNodes(implementsList,this);
		setParentForNodes(fields,this);
		setParentForNodes(constructors,this);
		setParentForNodes(methods,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isPublic!=null){
			sb.append(isPublic.toSource(cfg,depth)).append(" ");
		}
		sb.append("class ").append(name.toSource(cfg,depth));
		if(!implementsList.isEmpty()){
			sb.append(": ");
			for(int i=0, j=implementsList.size();i<j;i++){
				TypeInfo t=implementsList.get(i);
				sb.append(t.toSource(cfg,depth+1));
				if(i<j-1){
					sb.append(", ");
				}
			}
		}
		sb.append("{");
		ASTUtil.MemberComments plan=ASTUtil.planMemberComments(comments,allMembers());
		if(!isEmpty()||!plan.isEmpty()){
			sb.append("\n");
		}
		for(ValueDeclStatement v: fields){
			ASTUtil.emitMemberLeading(sb,plan,v,cfg,depth+1);
			sb.append(v.toSource(cfg,depth+1));
			sb.append(";\n");
		}
		for(ConstructorFuncDecl v: constructors){
			ASTUtil.emitMemberLeading(sb,plan,v,cfg,depth+1);
			sb.append(v.toSource(cfg,depth+1));
			sb.append("\n");
		}
		if(destructor!=null){
			ASTUtil.emitMemberLeading(sb,plan,destructor,cfg,depth+1);
			sb.append(destructor.toSource(cfg,depth+1));
			sb.append("\n");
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
	private java.util.List<ASTNode> allMembers(){
		java.util.ArrayList<ASTNode> l=new java.util.ArrayList<>();
		l.addAll(fields);
		l.addAll(constructors);
		if(destructor!=null) l.add(destructor);
		l.addAll(methods);
		return l;
	}
	public boolean isEmpty(){
		return fields.isEmpty()&&constructors.isEmpty()&&methods.isEmpty()&&destructor==null;
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(destructor!=null) destructor.visit(v);
			visitNodes(implementsList,v);
			visitNodes(fields,v);
			visitNodes(constructors,v);
			visitNodes(methods,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray impls=new JsonArray();
		for(TypeInfo t: implementsList) impls.add(t.toJson());
		JsonArray flds=new JsonArray();
		for(ValueDeclStatement f: fields) flds.add(f.toJson());
		JsonArray ctors=new JsonArray();
		for(ConstructorFuncDecl c: constructors) ctors.add(c.toJson());
		JsonArray mths=new JsonArray();
		for(FunctionDecl m: methods) mths.add(m.toJson());
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,
							 "destructor",destructor!=null?destructor.toJson():null,
							 "implementsList",impls,"fields",flds,"constructors",ctors,"methods",
							 mths,"isPublic",isPublic!=null?isPublic.toJson():null);
	}
}
