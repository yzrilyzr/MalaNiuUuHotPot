package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.List;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeFirstIndent;

public class LambdaExpr extends ASTNode{
	public TypeInfo returnType;
	public ParameterList parameterList;
	public ASTNode body;
	public boolean isAsync;
	/**
	 * item 20 闭包：捕获列表 `[a, b]`；null 表示不是带捕获列表的闭包
	 */
	public List<Identifier> captures;
	@Override
	public ASTType getType(){
		return ASTType.LAMBDA_EXPR;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(returnType,this);
		setParentForNode(parameterList,this);
		setParentForNode(body,this);
		if(captures!=null){
			for(Identifier c: captures) setParentForNode(c,this);
		}
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(isAsync) sb.append("async ");
		if(captures!=null){
			sb.append("[");
			for(int i=0;i<captures.size();i++){
				if(i>0) sb.append(", ");
				sb.append(captures.get(i).toSource(cfg,0));
			}
			sb.append("]");
		}
		String param=parameterList.toSource(cfg,depth);
		if(parameterList.params.size()==1){
			Parameter p=parameterList.params.get(0);
			if(p.type==null){
				param=param.substring(1,param.length()-1);
			}
		}
		sb.append(param);
		if(returnType!=null){
			sb.append(": ").append(returnType.toSource(cfg,depth));
		}
		sb.append(" -> ");
		if(body.getType()==ASTType.BLOCK){
			sb.append(removeFirstIndent((CodeBlock)body,cfg,depth));
		}
		else{
			sb.append(body.toSource(cfg,0));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(returnType!=null) returnType.visit(v);
			if(parameterList!=null) parameterList.visit(v);
			if(body!=null) body.visit(v);
			if(captures!=null){
				for(Identifier c: captures) c.visit(v);
			}
		}
	}
	@Override
	public JsonObject toJson(){
		JsonObject o=JsonObject.of("astType",getType().name(),"returnType",
								   returnType!=null?returnType.toJson():null,"parameterList",
								   parameterList!=null?parameterList.toJson():null,"body",
								   body!=null?body.toJson():null,"isAsync",isAsync);
		if(captures!=null){
			org.sjf4j.JsonArray arr=new org.sjf4j.JsonArray();
			for(Identifier c: captures) arr.add(c.toJson());
			o.put("captures",arr);
		}
		return o;
	}
	@Override
	public int getPrecedence(){
		return 100; // 比所有运算符都松，作为子节点时一律加括号
	}
}
