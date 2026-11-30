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
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class Parameter extends ASTNode{
	public final ArrayList<Modifier> modifiers=new ArrayList<>();
	public Identifier name;
	public TypeInfo type;
	public ASTNode defVal;
	/**
	 * AST Lowering 前的默认实参源码形态，供 IR 重新 mangling 时保持符号稳定。
	 */
	public String defValSourceForMangle;
	public boolean isVarArg;
	@Override
	public ASTType getType(){
		return ASTType.PARAMETER;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNode(type,this);
		setParentForNode(defVal,this);
		setParentForNodes(modifiers,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(name!=null) sb.append(name.toSource(cfg,depth+1));
		if(type!=null){
			if(name!=null) sb.append(": ");
			// 变长形参的 type.isArr 是 parser 里 markVarArgArray 加的内部标记（函数体内
			// 按 Array 处理），但源码写法是 `int...` 而非 `int[]...`。round-trip 时
			// 屏蔽该 isArr 产生的 []，否则 toSource 出的源码再 parse 就变成 int[]...，
			// 与源码不一致（AST round-trip 检查失败）。
			if(isVarArg&&type.isArr&&type.arrLen==null){
				boolean saved=true;
				try{
					type.isArr=false;
					sb.append(type.toSource(cfg,depth+1));
				}finally{type.isArr=true;}
			}
			else sb.append(type.toSource(cfg,depth+1));
		}
		if(isVarArg){
			sb.append("...");
		}
		if(defVal!=null){
			sb.append(" = ").append(removeIndent(defVal.toSource(cfg,depth+1)));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			if(type!=null) type.visit(v);
			if(defVal!=null) defVal.visit(v);
			visitNodes(modifiers,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray mods=new JsonArray();
		for(Modifier m: modifiers) mods.add(m.toJson());
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"type",type!=null?type.toJson():null,"defVal",
							 defVal!=null?defVal.toJson():null,"isVarArg",isVarArg,"modifiers",mods);
	}
}
