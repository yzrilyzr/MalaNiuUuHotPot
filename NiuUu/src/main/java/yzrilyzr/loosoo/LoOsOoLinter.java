package yzrilyzr.loosoo;
import yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo;
import yzrilyzr.niuuu.parser.NiuUuASTEarlyLowering;
import yzrilyzr.niuuu.parser.NiuUuASTParser;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.project.MalaProjectInfo;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.ScopeBuilder;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS1;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS2;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.util.Logger;
import yzrilyzr.util.Util;

import java.io.File;
import java.util.*;

/**
 * LoOsOo（漏勺）Lint 检查器入口。
 * <p>
 * 设计目标：只看“不影响程序预期结果”的问题，绝不参与编译成败判定。
 * 使用两套 AST：
 * <ul>
 *   <li><b>语义 AST</b>：S1/S2 之后的完整类型/符号绑定，用于空引用、拆箱、大 struct、未使用符号；</li>
 *   <li><b>原始 AST</b>：Lowering 之前的源码结构，用于死代码、for-in、注释、命名、重复代码。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>
 *   java -cp ... yzrilyzr.loosoo.LoOsOoLinter &lt;项目目录&gt;
 * </pre>
 * 编译器内可选启用：{@code -Dmala.lint=true}（默认关闭，避免影响正常构建日志）。
 * LSP 侧由 {@code NiuUuTextDocumentService} 调用 {@link #lintLsp} 发布 Warning 诊断。
 */
public final class LoOsOoLinter{
	private static final List<LintCheck> CHECKS=List.of(
			new CircularReferenceCheck(),
			new UnusedSymbolCheck(),
			new DeadCodeCheck(),
			new StringConcatInLoopCheck(),
			new NullAccessCheck(),
			new LargeStructCopyCheck(),
			new DuplicateCodeCheck(),
			new NamingConventionCheck(),
			new CommentDensityCheck(),
			new TypoCheck(),
			new SuspiciousAssignmentCheck(),
			new ArrayFillAndForeachCheck(),
			new RedundantModifierCheck()
	);
	private LoOsOoLinter(){}
	/**
	 * LSP 入口：对一个项目当前文件做全项目 Lint，只返回该文件的诊断。
	 * 原始 AST 按内容哈希缓存，避免每次 didChange 重解析整个项目。
	 */
	public static LintReport lintLsp(NiuUuLSPProjectInfo p,String currentFile){
		if(p==null||currentFile==null) return new LintReport();
		NiuUuASTRoot sem=p.fileAsts.get(currentFile);
		if(sem==null) return new LintReport();
		sem.sourceName=currentFile;
		String text=p.documentContents.get(currentFile);
		NiuUuASTRoot raw=text==null?sem:LintContext.rawAst(currentFile,text,true);
		Map<String,NiuUuASTRoot> rawRoots=new HashMap<>();
		rawRoots.put(currentFile,raw==null?sem:raw);
		List<NiuUuASTRoot> semanticRoots=new ArrayList<>();
		Map<String,String> sources=new HashMap<>();
		sources.put(currentFile,text==null?"":text);
		// 默认只 Lint 当前文件（每次 didChange 都跑，必须快）。跨文件重复代码 /
		// 循环引用全项目扫描用 -Dmala.lint.lsp.project=true 打开。
		if(Boolean.getBoolean("mala.lint.lsp.project")){
			for(Map.Entry<String,NiuUuASTRoot> e: p.fileAsts.entrySet()){
				NiuUuASTRoot r=e.getValue();
				if(r==null) continue;
				r.sourceName=e.getKey();
				semanticRoots.add(r);
				String t=p.documentContents.get(e.getKey());
				NiuUuASTRoot rr=t==null?r:LintContext.rawAst(e.getKey(),t,true);
				rawRoots.put(e.getKey(),rr==null?r:rr);
				if(t!=null) sources.put(e.getKey(),t);
			}
		}
		else{
			semanticRoots.add(sem);
		}
		NiuUuSymbolTable symbols=p.fileSymbolTables.get(currentFile);
		LintReport all=lint(semanticRoots,rawRoots,sources,symbols,p.projectScope,
							p.projectModule,LintConfig.fromSystemProperties(),null);
		return all.filter(currentFile);
	}
	/**
	 * 对已经完成语义分析的工程运行全部规则。任何单条规则抛异常都会被隔离，
	 * 不影响其它规则，也不影响调用方（编译器 / LSP）。
	 */
	public static LintReport lint(List<NiuUuASTRoot> semanticRoots,
								  Map<String,NiuUuASTRoot> rawRoots,
								  Map<String,String> sources,
								  NiuUuSymbolTable symbols,
								  ProjectScope projectScope,
								  MalaProjectInfo project,
								  LintConfig config,
								  Logger logger){
		LintReport report=new LintReport();
		report.checkedFiles=semanticRoots==null?0:semanticRoots.size();
		// 词典加载是懒的：编译器/LSP 第一次跑 Lint 时后台加载，不阻塞正常编译；
		// 独立 CLI 在 lintProject 里改为同步加载。
		EnglishDictionary.preloadAsync();
		LintContext ctx=new LintContext(semanticRoots,rawRoots,sources,symbols,projectScope,
										project,config,report,logger);
		for(LintCheck check: CHECKS){
			try{
				check.run(ctx);
			}catch(Throwable t){
				if(logger!=null) logger.w("LoOsOo","规则 "+check.name()+" 执行失败（已忽略）: "+t);
			}
		}
		report.issues();   // 排序
		return report;
	}
	public static List<LintCheck> checks(){
		return CHECKS;
	}
	// ============================================================
	// CLI
	// ============================================================
	public static void main(String[] args) throws Exception{
		if(args.length==0){
			System.out.println("用法: java -cp ... yzrilyzr.loosoo.LoOsOoLinter <mala项目目录>");
			System.out.println("可选参数: --write  把报告写到 <项目>/out/log/lint.txt");
			return;
		}
		String path=args[0];
		boolean write=false;
		for(int i=1;i<args.length;i++){
			if("--write".equals(args[i])) write=true;
		}
		File dir=new File(path);
		if(!dir.isDirectory()){
			System.err.println("不是目录: "+path);
			return;
		}
		LintReport report=lintProject(null,path);
		report.print();
		if(write){
			File out=new File(dir,"out/log/lint.txt");
			report.writeTo(out);
			System.out.println("Lint 报告已写入: "+out.getAbsolutePath());
		}
	}
	/**
	 * 独立分析一个 mala 项目目录：解析 → EarlyLowering → S1/S2 → 全部 Lint。
	 * 依赖模块的导出符号这里没有编译期摘要，因此跨模块符号可能未绑定；
	 * 规则本身对缺失符号是容错的（只影响该符号相关的提示）。
	 */
	public static LintReport lintProject(StdTranslateDict dict,String projectPath){
		EnglishDictionary.preloadBlocking();
		String abs=new File(projectPath).getAbsolutePath();
		MalaProjectInfo info=new MalaProjectInfo(abs);
		List<File> files=info.collectSourceFiles();
		files.sort(Comparator.comparing(File::getAbsolutePath));
		String srcAbs=new File(info.srcPath).getAbsolutePath();
		List<NiuUuASTRoot> semanticRoots=new ArrayList<>();
		Map<String,NiuUuASTRoot> rawRoots=new LinkedHashMap<>();
		Map<String,String> sources=new LinkedHashMap<>();
		for(File f: files){
			String text=Util.UTF8(Util.read(f));
			if(Util.isNull(text)) continue;
			String name=relativeName(srcAbs,f);
			sources.put(name,text);
			try{
				NiuUuASTRoot raw=new NiuUuASTParser(text).parse();
				raw.sourceName=name;
				rawRoots.put(name,raw);
			}catch(Exception ignored){
				// 语法错误交给编译器/LSP 报，Lint 跳过该文件
			}
			try{
				NiuUuASTRoot sem=new NiuUuASTParser(text).parse();
				sem.sourceName=name;
				NiuUuASTEarlyLowering.lower(sem,info.stdDict);
				semanticRoots.add(sem);
			}catch(Exception ignored){
			}
		}
		semanticRoots.sort(Comparator.comparing(r->r.sourceName==null?"":r.sourceName));
		ProjectScope projectScope=new ProjectScope();
		NiuUuSymbolTable symbols=new NiuUuSymbolTable(info.name==null?"mala":info.name,
													  projectScope);
		for(NiuUuASTRoot root: semanticRoots){
			try{
				SourceScope fs=ScopeBuilder.buildScopes(dict,root,projectScope);
				fs.srcPath=root.sourceName;
			}catch(Exception ignored){
			}
		}
		Logger logger=new Logger("LoOsOo");
		try{
			new NiuUuSemanticAnalyzerS1(new ArrayList<>(semanticRoots),symbols,logger).analyze();
		}catch(Throwable t){
			// 依赖缺失等语义错误不阻止 Lint；已绑定的部分仍然可用
		}
		try{
			new NiuUuSemanticAnalyzerS2(new ArrayList<>(semanticRoots),symbols).analyze();
		}catch(Throwable ignored){
		}
		return lint(semanticRoots,rawRoots,sources,symbols,projectScope,info,
					LintConfig.fromSystemProperties(),logger);
	}
	private static String relativeName(String srcAbs,File f){
		String name=f.getAbsolutePath().substring(srcAbs.length()+1).replace('\\','/');
		if(name.endsWith(".mala")) name=name.substring(0,name.length()-5);
		return name;
	}
}
