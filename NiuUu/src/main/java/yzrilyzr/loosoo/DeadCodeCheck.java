package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.List;

/**
 * 恒定的条件分支 + return/throw/break/continue 之后的不可达语句。
 * <p>
 * 用**原始 AST**：语义阶段会把 for-in / 三元 / 模式匹配降级成 if/for，
 * 那些合成节点不是用户写的死代码。
 */
public final class DeadCodeCheck implements LintCheck{
	@Override
	public String name(){
		return "dead-code";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->checkNode(ctx,node));
			checkStatements(ctx,root.nodes);
			if(root.nodes!=null){
				for(ASTNode n: root.nodes){
					if(n instanceof CodeBlock) checkStatements(ctx,((CodeBlock)n).nodes);
				}
			}
		}
	}
	private void checkNode(LintContext ctx,ASTNode node){
		if(node instanceof IfStatement s){
			ConstEval.Value v=ConstEval.eval(s.condition,ctx);
			if(v.kind!=ConstEval.Kind.BOOL) return;
			if(v.bool){
				ctx.report(s.condition,LintRule.DEAD_BRANCH,
						   "条件恒为 true，then 分支永远执行"
						   +(s.elsePart!=null?"，else 分支不可达":""));
			}
			else{
				ctx.report(s.condition,LintRule.DEAD_BRANCH,
						   "条件恒为 false，then 分支不可达"
						   +(s.elsePart!=null?"，else 分支永远执行":""));
			}
			if(s.thenPart!=null&&s.elsePart!=null
			   &&LintAstUtil.isSameExpr(s.thenPart,s.elsePart)
			   &&!LintAstUtil.normalizedCode(s.thenPart).isEmpty()){
				ctx.report(s,LintRule.DEAD_BRANCH,"if 的 then / else 分支代码完全相同");
			}
		}
		else if(node instanceof WhileStatement s){
			ConstEval.Value v=ConstEval.eval(s.condition,ctx);
			if(v.kind==ConstEval.Kind.BOOL&&!v.bool){
				ctx.report(s.condition,LintRule.DEAD_BRANCH,"条件恒为 false，循环体永远不会执行");
			}
		}
		else if(node instanceof ForStatement s){
			if(s.condition!=null){
				ConstEval.Value v=ConstEval.eval(s.condition,ctx);
				if(v.kind==ConstEval.Kind.BOOL&&!v.bool){
					ctx.report(s.condition,LintRule.DEAD_BRANCH,"循环条件恒为 false，循环体永远不会执行");
				}
			}
		}
		else if(node instanceof TernaryExpr s){
			ConstEval.Value v=ConstEval.eval(s.condition,ctx);
			if(v.kind!=ConstEval.Kind.BOOL) return;
			if(v.bool&&s.falseExpr!=null){
				ctx.report(s.falseExpr,LintRule.DEAD_BRANCH,"三元条件恒为 true，false 分支永远不会求值");
			}
			else if(!v.bool&&s.trueExpr!=null){
				ctx.report(s.trueExpr,LintRule.DEAD_BRANCH,"三元条件恒为 false，true 分支永远不会求值");
			}
		}
		else if(node instanceof CodeBlock b){
			checkStatements(ctx,b.nodes);
		}
	}
	private void checkStatements(LintContext ctx,List<ASTNode> nodes){
		if(nodes==null) return;
		boolean dead=false;
		for(ASTNode n: nodes){
			if(dead){
				ctx.report(n,LintRule.UNREACHABLE_CODE,"这条语句位于 return / throw / break / continue 之后，永远不会执行");
			}
			else if(LintAstUtil.terminates(n)){
				dead=true;
			}
		}
	}
}
