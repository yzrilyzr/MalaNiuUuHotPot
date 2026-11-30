package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.List;

/**
 * 经典 for 的两个建议：
 * <ul>
 *   <li>循环体只有 {@code arr[i] = 常量} → 建议 {@code Arrays.fill}；</li>
 *   <li>循环体里的 i 只作为 {@code arr[i]} 下标 → 建议增强 for。</li>
 * </ul>
 * 用原始 AST，避免把已经降级过的 for-in 再识别成经典 for。
 */
public final class ArrayFillAndForeachCheck implements LintCheck{
	@Override
	public String name(){
		return "array-fill-and-foreach";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(!(node instanceof ForStatement f)) return;
				ForInfo info=analyze(f);
				if(info==null||info.array==null||info.index==null) return;
				if(checkFill(ctx,info)) return;
				checkForeach(ctx,info);
			});
		}
	}
	private ForInfo analyze(ForStatement f){
		if(!(f.initializer instanceof ValueDeclStatement init)||init.values.size()!=1) return null;
		ValueDeclarator d=init.values.get(0);
		if(d.name==null) return null;
		ForInfo info=new ForInfo();
		info.node=f;
		info.index=d.name.value;
		info.body=f.body;
		if(d.initializer instanceof NumberLiteral n){
			try{
				info.start=Integer.parseInt(n.value.replace("_","").replaceAll("[lL]$",""));
			}catch(Exception ignored){
			}
		}
		if(!(f.condition instanceof BinaryExpr cond)) return null;
		if(!("<".equals(cond.op)||"<=".equals(cond.op))) return null;
		if(!(cond.left instanceof Identifier id)||!info.index.equals(id.value)) return null;
		ASTNode array=arrayFromLength(cond.right);
		if(array==null) return null;
		info.array=array;
		if(!isIncrement(f.increment,info.index)) return null;
		return info;
	}
	private boolean checkFill(LintContext ctx,ForInfo info){
		List<ASTNode> stmts=LintAstUtil.statementsOf(info.body);
		if(stmts.size()!=1) return false;
		if(!(stmts.get(0) instanceof BinaryExpr assign)||!"=".equals(assign.op)) return false;
		if(!(assign.left instanceof SubscriptExpr sub)) return false;
		if(!LintAstUtil.isSameExpr(sub.array,info.array)) return false;
		if(!(sub.index instanceof Identifier id)||!info.index.equals(id.value)) return false;
		if(referencesName(assign.right,info.index)) return false;
		if(!ConstEval.eval(assign.right,ctx).isKnown()
		   &&!(assign.right instanceof StringLiteral)
		   &&!(assign.right instanceof BooleanLiteral)
		   &&!(assign.right instanceof NullValue)
		   &&!(assign.right instanceof StructLiteral)){
			return false;
		}
		String array=LintAstUtil.shortName(LintAstUtil.sourceOf(info.array),60);
		ctx.report(info.node,LintRule.ARRAY_FILL,
				   "循环逐个填充数组 "+array+"，建议使用 Arrays.fill("+array+", value)（或带区间重载）");
		return true;
	}
	private void checkForeach(LintContext ctx,ForInfo info){
		if(info.start!=0) return;
		List<ASTNode> stmts=LintAstUtil.statementsOf(info.body);
		if(stmts.isEmpty()) return;
		boolean[] ok={false};
		boolean[] bad={false};
		int[] uses={0};
		for(ASTNode stmt: stmts){
			LintAstUtil.walk(stmt,node->{
				if(bad[0]) return;
				if(!(node instanceof Identifier id)||!info.index.equals(id.value)) return;
				uses[0]++;
				ASTNode p=id.parent;
				if(p instanceof SubscriptExpr sub&&sub.index==id
				   &&LintAstUtil.isSameExpr(sub.array,info.array)){
					ASTNode pp=sub.parent;
					if(pp instanceof BinaryExpr b&&b.left==sub&&"=".equals(b.op)){
						bad[0]=true;   // 写数组元素，增强 for 拿不到可写引用
						return;
					}
					ok[0]=true;
					return;
				}
				if(p instanceof BinaryExpr b&&b.left==id&&LintAstUtil.isAssignment(b.op)){
					bad[0]=true;   // 循环变量被改写
					return;
				}
				if(p instanceof UnaryExpr u&&("++".equals(u.op)||"--".equals(u.op))){
					bad[0]=true;
					return;
				}
				bad[0]=true;
			});
			if(bad[0]) return;
		}
		if(!ok[0]) return;
		String array=LintAstUtil.shortName(LintAstUtil.sourceOf(info.array),60);
		ctx.report(info.node,LintRule.ENHANCED_FOR,
				   "循环变量 "+info.index+" 只用于读取 "+array+"["+info.index
				   +"]，可使用增强 for：for (var item in "+array+")");
	}
	private static ASTNode arrayFromLength(ASTNode node){
		if(node instanceof MemberAccessExpr ma&&ma.member!=null
		   &&"length".equals(ma.member.value)){
			return ma.object;
		}
		return null;
	}
	private static boolean isIncrement(ASTNode inc,String index){
		if(inc instanceof UnaryExpr u&&("++".equals(u.op)||"--".equals(u.op))
		   &&u.operand instanceof Identifier id&&index.equals(id.value)){
			return "++".equals(u.op);
		}
		if(inc instanceof BinaryExpr b&&"+=".equals(b.op)&&b.left instanceof Identifier id
		   &&index.equals(id.value)){
			return b.right instanceof NumberLiteral n&&"1".equals(n.value);
		}
		return false;
	}
	private static boolean referencesName(ASTNode node,String name){
		if(node==null) return false;
		boolean[] found={false};
		LintAstUtil.walk(node,n->{
			if(n instanceof Identifier id&&name.equals(id.value)) found[0]=true;
		});
		return found[0];
	}
	private static final class ForInfo{
		ForStatement node;
		String index;
		ASTNode array;
		ASTNode body;
		int start=0;
	}
}
