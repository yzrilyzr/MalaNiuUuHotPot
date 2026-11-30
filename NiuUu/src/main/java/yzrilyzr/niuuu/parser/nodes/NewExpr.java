package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class NewExpr extends ASTNode{
	public TypeInfo type;
	public ArgumentList args;
	public boolean isRaw;
	/**
	 * C-153：AST Lowering 沿继承链选定的分配器（Object.operator_* 或用户覆盖）。
	 */
	public yzrilyzr.niuuu.symbol.Symbol allocatorSymbol;
	/**
	 * C-153：对象头 ClassMeta 符号引用，由 AST 编译期算出（AST 初始化节点直接引用）。
	 */
	public String classMetaSymbol;
	/**
	 * C-153：AST Lowering 生成的初始化序列（对象头 + 字段清零 + 构造调用）。
	 * 这些是普通 AST 语句节点，IR 只按顺序发射，不做任何 ARC / 对象布局判断。
	 */
	public java.util.ArrayList<ASTNode> initNodes;
	/**
	 * C-153：初始化序列里代表新对象的局部槽名。
	 */
	public String ptrLocal;
	@Override
	public ASTType getType(){
		return ASTType.EXPR_NEW;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(type,this);
		setParentForNode(args,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(isRaw) sb.append("newraw ");
		else sb.append("new ");
		sb.append(type.toSource(cfg,depth));
		if(args!=null) sb.append(removeIndent(args.toSource(cfg,depth)));
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(type!=null) type.visit(v);
			if(args!=null) args.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"type",type!=null?type.toJson():null,"args",
							 args!=null?args.toJson():null,"isRaw",isRaw);
	}
}
