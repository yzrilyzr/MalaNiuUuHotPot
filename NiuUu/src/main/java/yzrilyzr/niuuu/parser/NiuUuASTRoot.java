package yzrilyzr.niuuu.parser;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;

import java.util.ArrayList;
import java.util.List;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;

public class NiuUuASTRoot extends ASTNode{
	public List<ASTNode> nodes=new ArrayList<>();
	public String sourceName;
	/** 是否由本项目源码直接解析得到（单态化 clone 等合成 root 为 false） */
	public transient boolean isProjectSource;
	@Override
	public ASTType getType(){
		return ASTType.ROOT;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(nodes,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		ASTUtil.emitNodesWithComments(sb,comments,nodes,cfg,depth,(o,n)->{
			o.append(n.toSource(cfg,depth));
			switch(n.getType()){
				case VAR_STMT,TYPE_ALIAS,FUNC_CALL,EXPR_BINARY,EXPR_UNARY,EXPR_TERNARY,RETURN_STMT,DELETE_STMT,MATCH_EXPR -> o.append(";");
				default -> {}
			}
		});
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(nodes,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray arr=new JsonArray();
		for(ASTNode n: nodes) arr.add(n.toJson());
		return JsonObject.of("astType",getType().name(),"sourceName",sourceName,"nodes",arr);
	}
}
