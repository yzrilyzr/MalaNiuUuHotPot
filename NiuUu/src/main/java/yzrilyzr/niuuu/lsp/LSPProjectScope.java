package yzrilyzr.niuuu.lsp;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.Symbol;

import java.util.HashMap;
import java.util.Map;

/**
 * LSP 专用的项目作用域：在 {@link ProjectScope} 的跨文件 public 查找上叠加
 * 「本模块优先 + 依赖模块可见」规则。
 * <p>
 * LSP 会把主项目（含 src2 等非 src 目录）和整个依赖图的源码全部注册进同一个
 * projectScope，所以同名 public 符号可能同时出现在多个模块里。编译器语义是
 * 「本模块声明优先、依赖模块只暴露导出符号」；这里用 sourceName → 项目目录
 * 的映射区分模块，查找时：
 * <ol>
 *   <li>先扫主项目源码（注册顺序 = 确定性顺序），命中 public 即返回；</li>
 *   <li>再扫依赖项目源码，同样只返回 public（std 的导出符号都是 public；
 *       依赖侧 isExported 只打在符号表副本上，作用域副本不可靠，故放宽到 public）。</li>
 * </ol>
 */
public class LSPProjectScope extends ProjectScope{
	/**
	 * 主项目（root 项目）绝对目录。
	 */
	public final String mainProjectDir;
	/**
	 * sourceName（LSP 文件键）→ 所属项目绝对目录。
	 */
	public final Map<String,String> sourceDirs=new HashMap<>();
	public LSPProjectScope(String mainProjectDir){
		super();
		this.mainProjectDir=mainProjectDir;
	}
	/**
	 * 记录某 sourceName 属于哪个项目目录（在注册 SourceScope 后调用）。
	 */
	public void setSourceProject(String sourceName,String projectDir){
		if(sourceName==null||projectDir==null) return;
		sourceDirs.put(sourceName,projectDir);
	}
	@Override
	public Symbol findPublicSymbol(String name){
		// 1) 主项目源码（本模块优先）
		Symbol sym=scanSources(name,true);
		if(sym!=null) return sym;
		// 2) 依赖项目源码
		return scanSources(name,false);
	}
	private Symbol scanSources(String name,boolean main){
		for(Map.Entry<String,SourceScope> e: sources.entrySet()){
			String srcName=e.getKey();
			String projectDir=sourceDirs.get(srcName);
			if(isMain(projectDir)!=main) continue;
			SourceScope s=e.getValue();
			Symbol sym=s.resolveLocal(name);
			if(sym!=null&&sym.isPublic) return sym;
		}
		return null;
	}
	private boolean isMain(String projectDir){
		return projectDir==null||projectDir.equals(mainProjectDir);
	}
}
