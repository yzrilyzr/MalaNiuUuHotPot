package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.wrapChild;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class TernaryExpr extends ASTNode{
	public ASTNode condition;
	public ASTNode trueExpr;
	public ASTNode falseExpr;
	/**
	 * 由 `?.` 生成（用于 S2 校验 receiver 必须是 class 对象类型）。
	 */
	public boolean safeAccess;
	/**
	 * `?.` 的接收者表达式（member/subscript 左侧）。
	 */
	public ASTNode safeAccessReceiver;
	public TernaryExpr(ASTNode condition,ASTNode trueExpr,ASTNode falseExpr){
		this.condition=condition;
		this.trueExpr=trueExpr;
		this.falseExpr=falseExpr;
	}
	@Override
	public ASTType getType(){
		return ASTType.EXPR_TERNARY;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(condition,this);
		setParentForNode(trueExpr,this);
		setParentForNode(falseExpr,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		// `?.` 在 parse 阶段被降级成三元（cond ? null/-1 : access），但源码格式化时
		// 应还原成 `?.` 原始语法——保持语法原样，不把糖展开成条件表达式输出。
		if(safeAccess){
			String safe=safeAccessToSource(cfg,depth);
			if(safe!=null) return safe;
		}
		int myPrec=getPrecedence();
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append(wrapChild(condition,condition.toSource(cfg,0),myPrec,true,true));
		sb.append(" ? ");
		sb.append(wrapBranch(trueExpr,cfg));
		sb.append(" : ");
		sb.append(wrapBranch(falseExpr,cfg));
		return sb.toString();
	}
	/**
	 * 把 `?.` 降级三元还原成 `receiver?.member` / `receiver?.[idx]` / `receiver?.length`。
	 */
	private String safeAccessToSource(ToSourceConfig cfg,int depth){
		if(safeAccessReceiver==null||falseExpr==null) return null;
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		// 接收者本身可能是另一个 ?. 链（a?.b?.c）——它的 toSource 已还原成 ?. 形式，
		// 链式访问不需要括号（a?.b?.c 而非 (a?.b)?.c）。
		String recv=safeAccessReceiver.toSource(cfg,0);
		boolean recvIsSafeChain=safeAccessReceiver instanceof TernaryExpr st&&st.safeAccess;
		if(recvIsSafeChain) sb.append(recv);
		else sb.append(wrapChild(safeAccessReceiver,recv,getPrecedence(),true,true));
		sb.append("?.");
		if(falseExpr instanceof SubscriptExpr se){
			sb.append("[").append(se.index!=null?se.index.toSource(cfg,0):"").append("]");
		}
		else if(falseExpr instanceof MemberAccessExpr ma){
			sb.append(ma.member!=null?ma.member.toSource(cfg,0):"");
		}
		else return null;
		return sb.toString();
	}
	/**
	 * 三元分支包装：复合表达式（需要操作符的节点）必须加括号。
	 * 解析器对 `cond ? a : b + c` 会把 + 归入 false 分支，
	 * 若 toSource 不加括号，`cond ? a : (b + c)` 会被重解析成
	 * `(cond ? a : b) + c`，改变语义（round-trip 保真）。
	 */
	private String wrapBranch(ASTNode child,ToSourceConfig cfg){
		if(child==null) return "";
		if(child.getPrecedence()!=Integer.MIN_VALUE){
			return "("+child.toSource(cfg,0)+")";
		}
		return child.toSource(cfg,0);
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(condition!=null) condition.visit(v);
			if(trueExpr!=null) trueExpr.visit(v);
			if(falseExpr!=null) falseExpr.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"condition",condition!=null?condition.toJson():null,"trueExpr",
							 trueExpr!=null?trueExpr.toJson():null,"falseExpr",falseExpr!=null?falseExpr.toJson():null);
	}
	@Override
	public int getPrecedence(){
		return 14;
	}
}
