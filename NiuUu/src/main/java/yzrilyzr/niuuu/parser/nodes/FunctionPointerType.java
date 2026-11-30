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

/**
 * 函数指针类型节点：
 * <pre>
 *   ()-&gt;void
 *   (ICounter,int)-&gt;void
 *   (Counter)-&gt;int
 *   (int,int)-&gt;int*
 * </pre>
 * 表示“接收这些参数、返回这个类型”的函数指针。参数列表只存类型，不存参数名。
 */
public class FunctionPointerType extends ASTNode{
	/**
	 * 参数类型列表
	 */
	public final ArrayList<TypeInfo> paramTypes=new ArrayList<>();
	/**
	 * 返回类型
	 */
	public TypeInfo returnType;
	/**
	 * 变参 (...)，如 (int,...)->void
	 */
	public boolean isVarArg;
	/**
	 * 函数指针自身的 * / & 修饰（极少用，如 ((int)->void)*）
	 */
	public boolean isRawPtr;
	public boolean isRefer;
	@Override
	public ASTType getType(){
		return ASTType.FUNC_PTR_TYPE;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(paramTypes,this);
		setParentForNode(returnType,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		sb.append("(");
		for(int i=0;i<paramTypes.size();i++){
			sb.append(paramTypes.get(i).toSource(cfg,depth));
			if(i!=paramTypes.size()-1) sb.append(", ");
		}
		if(isVarArg){
			if(!paramTypes.isEmpty()) sb.append(", ");
			sb.append("...");
		}
		sb.append(") -> ");
		sb.append(returnType!=null?returnType.toSource(cfg,depth):"void");
		if(isRawPtr) sb.append("*");
		if(isRefer) sb.append("&");
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(paramTypes,v);
			if(returnType!=null) returnType.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray params=new JsonArray();
		for(TypeInfo p: paramTypes) params.add(p.toJson());
		return JsonObject.of("astType",getType().name(),"paramTypes",params,"returnType",
							 returnType!=null?returnType.toJson():null,"isVarArg",isVarArg,
							 "isRawPtr",isRawPtr,"isRefer",isRefer);
	}
}