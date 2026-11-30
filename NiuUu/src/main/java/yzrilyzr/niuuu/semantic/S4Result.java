package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.nodes.BinaryExpr;
import yzrilyzr.niuuu.parser.nodes.CodeBlock;
import yzrilyzr.niuuu.parser.nodes.ReturnStatement;
import yzrilyzr.niuuu.parser.nodes.ValueDeclarator;

import java.util.*;

/**
 * S4 引用分析的输出。
 * <p>
 * 供 S5（Scope 展开）和后续 IR 生成使用。
 */
public class S4Result{
	/**
	 * ValueDeclarator → 是否持有 ARC 引用
	 */
	public final Map<ValueDeclarator,Boolean> varHoldsRef=new IdentityHashMap<>();
	/**
	 * CodeBlock → 退出时需要 release 的变量列表（逆序：后声明先 release）
	 */
	public final Map<CodeBlock,List<ValueDeclarator>> scopeDrops=new IdentityHashMap<>();
	/**
	 * 赋值表达式 → 需要插入的 RC 动作
	 */
	public final Map<BinaryExpr,AssignAction> assignActions=new IdentityHashMap<>();
	/**
	 * 函数返回值 → 是否需要 retain
	 */
	public final Set<ReturnStatement> returnNeedsRetain=Collections.newSetFromMap(new IdentityHashMap<>());
	public String summary(){
		return "vars="+varHoldsRef.size()
			   +", scopes="+scopeDrops.size()
			   +", assigns="+assignActions.size()
			   +", returns="+returnNeedsRetain.size();
	}
	/**
	 * 赋值的 RC 动作
	 */
	public static class AssignAction{
		public boolean retainNew;     // 需要 retain 新值
		public boolean releaseOld;    // 需要 release 旧值（目标原来有引用）
	}
}