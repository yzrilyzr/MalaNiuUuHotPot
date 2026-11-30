package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.CodeBlock;
import yzrilyzr.niuuu.parser.nodes.ReturnStatement;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * S5 Scope 展开的输出。
 * <p>
 * 目前只承载"每个作用域的清理顺序"，将来 IR 生成器按这个顺序插入 release。
 */
public class S5Result{
	/**
	 * CodeBlock → 最终展开后的清理序列（元素可能是 release 调用）
	 */
	public final Map<CodeBlock,List<ASTNode>> finalCleanup=new IdentityHashMap<>();
	/**
	 * 提前 return 路径 → 需要展开的清理动作
	 */
	public final Map<ReturnStatement,List<ASTNode>> earlyReturnCleanup=new IdentityHashMap<>();
	/**
	 * 是否发生过重写（用于调试）
	 */
	public boolean rewritten=false;
	public String summary(){
		return "scopes="+finalCleanup.size()
			   +", earlyReturns="+earlyReturnCleanup.size()
			   +", rewritten="+rewritten;
	}
}