package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 重复的函数 / 方法 / 代码块。跨类、跨源文件统一比较：
 * 把节点 toSource 后去掉空白作为指纹（不忽略变量名，避免把“结构相似但语义不同”的代码误报）。
 */
public final class DuplicateCodeCheck implements LintCheck{
	@Override
	public String name(){
		return "duplicate-code";
	}
	@Override
	public void run(LintContext ctx){
		Map<String,List<Site>> functions=new LinkedHashMap<>();
		Map<String,List<Site>> blocks=new LinkedHashMap<>();
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(node instanceof FunctionDecl f&&f.code!=null){
					String key=LintAstUtil.normalizedCode(f.code);
					if(key.length()>=ctx.config.duplicateMinChars){
						functions.computeIfAbsent(key,k->new ArrayList<>())
								 .add(new Site(f,f.name==null?"<匿名函数>":f.name.value+"()"));
					}
				}
				else if(node instanceof ConstructorFuncDecl c&&c.code!=null){
					String key=LintAstUtil.normalizedCode(c.code);
					if(key.length()>=ctx.config.duplicateMinChars){
						functions.computeIfAbsent(key,k->new ArrayList<>())
								 .add(new Site(c,c.name==null?"<构造>":c.name.value+"(...)"));
					}
				}
				else if(node instanceof CodeBlock b&&isOrdinaryBlock(b)
						&&b.nodes.size()>=ctx.config.duplicateMinStatements){
					StringBuilder sb=new StringBuilder();
					for(ASTNode n: b.nodes) sb.append(LintAstUtil.normalizedCode(n)).append(';');
					String key=sb.toString();
					if(key.length()>=ctx.config.duplicateMinChars){
						blocks.computeIfAbsent(key,k->new ArrayList<>()).add(new Site(b,"代码块"));
					}
				}
			});
		}
		reportGroups(ctx,functions,"函数/方法");
		reportGroups(ctx,blocks,"代码块");
	}
	private static boolean isOrdinaryBlock(CodeBlock b){
		return !(b.parent instanceof FunctionDecl||b.parent instanceof ConstructorFuncDecl
				 ||b.parent instanceof DestructorFuncDecl||b.parent instanceof LambdaExpr);
	}
	private void reportGroups(LintContext ctx,Map<String,List<Site>> groups,String what){
		for(List<Site> sites: groups.values()){
			if(sites.size()<2) continue;
			Site first=sites.get(0);
			String firstLoc=LintAstUtil.fileOf(first.node)+":"+ctx.lineOf(first.node);
			for(int i=1;i<sites.size();i++){
				Site s=sites.get(i);
				String label=s.label;
				ctx.report(s.node,LintRule.DUPLICATE_CODE,
						   label+" 与 "+firstLoc+" 的 "+what+" 代码完全相同；建议提取公共函数/方法");
			}
		}
	}
	private static final class Site{
		final ASTNode node;
		final String label;
		Site(ASTNode node,String label){
			this.node=node;
			this.label=label;
		}
	}
}
