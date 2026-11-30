package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

/**
 * 可疑赋值：
 * <ul>
 *   <li>if / while / for / 三元的条件里用 {@code =}（大概率想写 {@code ==}）；</li>
 *   <li>自赋值 {@code x = x}；</li>
 *   <li>目标与来源标识符只差一个字符（{@code width = widht}）；</li>
 *   <li>比较两侧表达式完全相同 {@code x == x}（浮点 NaN 除外）。</li>
 * </ul>
 */
public final class SuspiciousAssignmentCheck implements LintCheck{
	@Override
	public String name(){
		return "suspicious-assignment";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(node instanceof IfStatement s) checkCondition(ctx,s.condition);
				else if(node instanceof WhileStatement s) checkCondition(ctx,s.condition);
				else if(node instanceof ForStatement s) checkCondition(ctx,s.condition);
				else if(node instanceof TernaryExpr s) checkCondition(ctx,s.condition);
				else if(node instanceof BinaryExpr b) checkAssignment(ctx,b);
			});
		}
	}
	private void checkCondition(LintContext ctx,ASTNode cond){
		if(cond==null) return;
		LintAstUtil.walk(cond,node->{
			if(node instanceof BinaryExpr b&&"=".equals(b.op)){
				ctx.report(b,LintRule.SUSPICIOUS_ASSIGNMENT,
						   "条件里使用了赋值 '='，可能想写比较 '=='；赋值表达式会改变变量并影响判断");
			}
			else if(node instanceof BinaryExpr b&&("==".equals(b.op)||"!=".equals(b.op))
					&&LintAstUtil.isSameExpr(b.left,b.right)){
				ctx.report(b,LintRule.SUSPICIOUS_ASSIGNMENT,
						   "比较两侧表达式完全相同（浮点 NaN 场景除外），条件结果恒定");
			}
		});
	}
	private void checkAssignment(LintContext ctx,BinaryExpr b){
		if(!"=".equals(b.op)) return;
		if(LintAstUtil.isSameExpr(b.left,b.right)){
			ctx.report(b,LintRule.SUSPICIOUS_ASSIGNMENT,
					   "自赋值：赋值两侧是同一个表达式，这条语句没有效果");
			return;
		}
		String lhs=simpleName(b.left);
		String rhs=simpleName(b.right);
		if(lhs==null||rhs==null||lhs.equals(rhs)) return;
		if(lhs.length()<4||rhs.length()<4) return;
		if(Math.abs(lhs.length()-rhs.length())>1) return;
		if(LintAstUtil.editDistance(lhs,rhs)!=1) return;
		String lt=ctx.typeOf(b.left);
		String rt=ctx.typeOf(b.right);
		if(lt!=null&&rt!=null){
			String lb=LintAstUtil.baseTypeName(lt);
			String rb=LintAstUtil.baseTypeName(rt);
			if(lb!=null&&rb!=null&&!lb.equals(rb)
			   &&!LintAstUtil.isPrimitiveType(lt)&&!LintAstUtil.isPrimitiveType(rt)) return;
		}
		ctx.report(b,LintRule.SUSPICIOUS_ASSIGNMENT,
				   "赋值两侧的标识符非常相似（'"+lhs+"' ← '"+rhs+"'），请确认是否写错了变量");
	}
	private static String simpleName(ASTNode e){
		if(e instanceof Identifier id) return id.value;
		if(e instanceof MemberAccessExpr ma&&ma.member!=null) return ma.member.value;
		if(e instanceof ThisValue) return "this";
		return null;
	}
}
