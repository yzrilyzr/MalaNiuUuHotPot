package yzrilyzr.loosoo;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.BlockComment;
import yzrilyzr.niuuu.parser.nodes.LineComment;
import yzrilyzr.niuuu.parser.nodes.Trivia;

import java.util.*;

/**
 * 注释量明显超过代码量。两个触发条件：
 * <ul>
 *   <li>注释行 >= 代码行 * commentRatio，且注释行不少于 minCommentLines；</li>
 *   <li>连续注释 >= maxConsecutiveCommentLines 行。</li>
 * </ul>
 * 只看源码真实注释（原始 AST 的 Trivia），不看编译器生成的节点。
 */
public final class CommentDensityCheck implements LintCheck{
	@Override
	public String name(){
		return "comment-density";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			if(root.sourceName==null) continue;
			Set<Trivia> seen=Collections.newSetFromMap(new IdentityHashMap<>());
			Set<Integer> commentLines=new TreeSet<>();
			LintAstUtil.walk(root,node->{
				for(Trivia t: node.comments){
					if(t==null||!seen.add(t)) continue;
					addCommentLines(t,commentLines);
				}
			});
			List<String> lines=ctx.sourceLines(root.sourceName);
			if(lines.isEmpty()) continue;
			int nonBlank=0;
			int commentOnly=0;
			for(int i=0;i<lines.size();i++){
				String line=lines.get(i);
				if(line.trim().isEmpty()) continue;
				nonBlank++;
				if(commentLines.contains(i+1)&&looksCommentOnly(line)) commentOnly++;
			}
			int codeLines=Math.max(0,nonBlank-commentOnly);
			if(commentLines.size()>=ctx.config.minCommentLines
			   &&commentLines.size()>codeLines*ctx.config.commentRatio){
				ctx.reportAt(root.sourceName,1,1,LintRule.EXCESSIVE_COMMENTS,
							 "注释 "+commentLines.size()+" 行，代码约 "+codeLines
							 +" 行；注释量明显超过代码量，建议只保留解释“为什么”的注释");
			}
			int run=1;
			Integer prev=null;
			for(Integer line: commentLines){
				if(prev!=null&&line==prev+1) run++;
				else{
					reportRun(ctx,root.sourceName,prev,run);
					run=1;
				}
				prev=line;
			}
			reportRun(ctx,root.sourceName,prev,run);
		}
	}
	private static void addCommentLines(Trivia t,Set<Integer> out){
		Token tok=t.srcToken;
		if(tok!=null){
			int start=tok.sourceStartLine+1;
			int end=Math.max(start,tok.sourceEndLine+1);
			for(int i=start;i<=end;i++) out.add(i);
			return;
		}
		if(t instanceof LineComment) out.add(1);
		else if(t instanceof BlockComment) out.add(1);
	}
	private static boolean looksCommentOnly(String line){
		String s=line.trim();
		return s.startsWith("//")||s.startsWith("/*")||s.startsWith("*")||s.startsWith("*/");
	}
	private void reportRun(LintContext ctx,String file,Integer endLine,int run){
		if(endLine==null||run<ctx.config.maxConsecutiveCommentLines) return;
		int start=endLine-run+1;
		ctx.reportAt(file,start,1,LintRule.EXCESSIVE_COMMENTS,
					 "连续 "+run+" 行注释；建议把长注释改成文档注释或拆到单独的说明文件");
	}
}
