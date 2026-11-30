package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.BinaryExpr;
import yzrilyzr.niuuu.parser.nodes.MemberAccessExpr;
import yzrilyzr.niuuu.parser.nodes.StringLiteral;
import yzrilyzr.niuuu.parser.nodes.TemplateStringLiteral;

/**
 * 循环体内用 {@code +} 拼接字符串：每次都创建临时 String / StringBuilder，
 * 长循环下会明显放大分配。建议在循环外建 StringBuilder，或先收集再 join。
 */
public final class StringConcatInLoopCheck implements LintCheck{
	@Override
	public String name(){
		return "string-concat-in-loop";
	}
	@Override
	public void run(LintContext ctx){
		// 使用语义 AST：字符串运算依赖类型绑定（String 的 + 是标准库 operator+）
		for(NiuUuASTRoot root: ctx.semanticRoots){
			LintAstUtil.walk(root,node->{
				if(!(node instanceof BinaryExpr b)) return;
				if(!"+".equals(b.op)&&!"+=".equals(b.op)) return;
				ASTNode loop=LintAstUtil.enclosingLoop(b);
				if(loop==null) return;
				// 循环里创建的 lambda 体可能稍后才执行，不一定是循环内热路径
				if(LintAstUtil.insideLambdaBoundary(b,loop)) return;
				if(!isStringConcat(ctx,b)) return;
				ctx.report(b,LintRule.STRING_CONCAT_IN_LOOP,
						   "循环内使用 + 拼接字符串会产生大量临时对象；建议在循环外使用 StringBuilder，或先收集再 join");
			});
		}
	}
	private boolean isStringConcat(LintContext ctx,BinaryExpr b){
		if(b.left instanceof StringLiteral||b.right instanceof StringLiteral) return true;
		if(b.left instanceof TemplateStringLiteral||b.right instanceof TemplateStringLiteral) return true;
		String l=ctx.typeOf(b.left);
		String r=ctx.typeOf(b.right);
		if(LintAstUtil.isStringType(l)||LintAstUtil.isStringType(r)) return true;
		// `s += x` / `s = s + x` 的左值可能是成员 / 调用结果，typeOf 已覆盖大部分
		if(b.left instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedType!=null){
			return LintAstUtil.isStringType(LintAstUtil.typeName(ma.member.resolvedType));
		}
		return false;
	}
}
