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

public class TypeInfo extends ASTNode{
	public final ArrayList<ASTNode> modifiers=new ArrayList<>(); // 类型的修饰
	public Identifier name;
	public ArrayList<TypeInfo> templateTypeName=new ArrayList<>();
	/**
	 * 模板参数约束（malabehavior「模板泛型」）：`T: A &amp; B | C`。
	 * <p>外层 = OR 分支、内层 = AND 组：`T: A &amp; B | C` → [[A,B],[C]]
	 * （满足任一分支即可；分支内必须全部满足）。只在**声明处**的模板参数上有值。
	 */
	public ArrayList<ArrayList<TypeInfo>> constraintGroups;
	public FunctionPointerType funcType;
	public boolean isArr;
	public ASTNode arrLen;
	public boolean isRawPtr;
	/**
	 * A6：指针层级（1=`T*`、2=`T**`…）。isRawPtr 兼容旧 AST（ptrDepth==0 且 isRawPtr → 视作 1）
	 */
	public int ptrDepth;
	public boolean isRefer;
	/**
	 * B.20/A2.18：展开字段 `...A`（只在结构体字段位置合法；展开在 S1 里只改符号表，AST 保留原样）
	 */
	public boolean isExpand;
	public TypeInfo(){}
	public TypeInfo(Identifier name){
		this.name=name;
	}
	/**
	 * 表示该类型存储的内容只读
	 */
	public boolean isConst(){
		return yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(this,"const");
	}
	@Override
	public ASTType getType(){
		return ASTType.TYPE_INFO;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(name,this);
		setParentForNodes(modifiers,this);
		setParentForNodes(templateTypeName,this);
		setParentForNode(funcType,this);
		if(constraintGroups!=null){
			for(ArrayList<TypeInfo> g: constraintGroups) setParentForNodes(g,this);
		}
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(name!=null) name.visit(v);
			visitNodes(templateTypeName,v);
			if(funcType!=null) funcType.visit(v);
			if(constraintGroups!=null){
				for(ArrayList<TypeInfo> g: constraintGroups) visitNodes(g,v);
			}
		}
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(isConst()) sb.append("const ");
		if(isExpand) sb.append("...");
		if(funcType!=null){
			sb.append(funcType.toSource(cfg,depth));
		}
		else{
			sb.append(name.toSource(cfg,depth));
		}
		int depthP=ptrDepth>0?ptrDepth:(isRawPtr?1:0);
		for(int i=0;i<depthP;i++) sb.append("*");
		if(isRefer) sb.append("&");
		if(!templateTypeName.isEmpty()){
			sb.append("<");
			for(int i=0;i<templateTypeName.size();i++){
				sb.append(templateTypeName.get(i).toSource(cfg,depth));
				if(i!=templateTypeName.size()-1) sb.append(", ");
			}
			sb.append(">");
		}
		// 模板参数约束（只在**声明处**的模板参数上有值）：`T: A & B | C`
		// 外层 = OR 分支、内层 = AND 组。漏了这段，`fn f<T: Iface>(x: T)` 会被重新
		// 序列化成 `fn f<T>(x: T)` —— 约束直接丢失（AST round-trip 校验也会不对称）。
		if(constraintGroups!=null&&!constraintGroups.isEmpty()){
			sb.append(": ");
			for(int g=0;g<constraintGroups.size();g++){
				if(g>0) sb.append(" | ");
				ArrayList<TypeInfo> and=constraintGroups.get(g);
				for(int i=0;and!=null&&i<and.size();i++){
					if(i>0) sb.append(" & ");
					sb.append(and.get(i).toSource(cfg,depth));
				}
			}
		}
		if(isArr){
			if(arrLen!=null){
				sb.append("[").append(arrLen.toSource(cfg,depth)).append("]");
			}
			else{
				sb.append("[]");
			}
		}
		return sb.toString();
	}
	@Override
	public JsonObject toJson(){
		JsonArray mods=new JsonArray();
		for(ASTNode m: modifiers) mods.add(m.toJson());
		JsonArray gens=new JsonArray();
		for(TypeInfo t: templateTypeName) gens.add(t.toJson());
		// 模板参数约束：外层 OR 分支、内层 AND 组
		JsonArray cg=new JsonArray();
		if(constraintGroups!=null){
			for(ArrayList<TypeInfo> and: constraintGroups){
				JsonArray grp=new JsonArray();
				if(and!=null) for(TypeInfo t: and) grp.add(t.toJson());
				cg.add(grp);
			}
		}
		return JsonObject.of("astType",getType().name(),"name",name!=null?name.toJson():null,"mod",mods,"funcType",
							 funcType!=null?funcType.toJson():null,"template",gens,"constraints",cg,"isArr",isArr,"isRawPtr",isRawPtr,"ptrDepth",
							 ptrDepth,"isRefer",isRefer,"isExpand",isExpand,"arrLen",arrLen!=null?arrLen.toJson():null);
	}
}
