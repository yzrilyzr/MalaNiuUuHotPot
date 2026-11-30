package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import yzrilyzr.ast.Token;
import yzrilyzr.loosoo.LintIssue;
import yzrilyzr.loosoo.LintReport;
import yzrilyzr.loosoo.LintSeverity;
import yzrilyzr.loosoo.LoOsOoLinter;
import yzrilyzr.niuuu.lexer.NiuUuLexerException;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Pair;

import java.io.File;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static yzrilyzr.niuuu.parser.NiuUuASTParser.FuncKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.ModifierKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.TypeKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.ValueKeywords;

public class NiuUuTextDocumentService implements TextDocumentService{
	//源码到项目的映射，会有多个源码文件地址映射到同一个项目
	//注意：工作区预加载线程和 LSP 请求线程会并发访问，必须用并发容器 + 加载锁
	private static final Map<String,NiuUuLSPProjectInfo> projectFileMapping=new java.util.concurrent.ConcurrentHashMap<>();
	private static final Object PROJECT_LOAD_LOCK=new Object();
	private LanguageClient client;
	public NiuUuTextDocumentService(){}
	private static void addKeywords(List<CompletionItem> items){
		for(String s: FuncKeywords) items.add(keyword(s));
		for(String s: ValueKeywords) items.add(keyword(s));
		for(String s: TypeKeywords) items.add(keyword(s));
		for(String s: ModifierKeywords) items.add(keyword(s));
	}
	private static CompletionItem keyword(String s){
		CompletionItem item=new CompletionItem();
		item.setLabel(s);
		item.setInsertText(s);
		return item;
	}
	private static String getSymbolDetail(Symbol sym){
		if(sym instanceof VariableSymbol){
			String t=((VariableSymbol)sym).typeName;
			return t!=null?t:"";
		}
		if(sym instanceof FunctionSymbol){
			String t=((FunctionSymbol)sym).returnType;
			return t!=null?t:"void";
		}
		if(sym instanceof TypeSymbol) return "类型";
		return null;
	}
	/**
	 * 已预加载/加载过的项目；不会触发扫描（测试/诊断用）。
	 */
	public static NiuUuLSPProjectInfo getLoadedProject(String projectRootDir){
		if(projectRootDir==null) return null;
		return projectFileMapping.get(new File(projectRootDir).getAbsolutePath());
	}
	/**
	 * 工作区启动扫描：递归找 workspace 下的 mala.json 项目并全部预加载。
	 * <p>这样未打开文件里的 struct/class/interface 符号也能马上参与补全和跳转。
	 */
	public static void preloadWorkspace(java.util.Collection<String> workspaceRoots){
		if(workspaceRoots==null) return;
		for(String root: workspaceRoots){
			String path=getFilePath(root);
			if(path==null||path.isEmpty()) continue;
			File dir=new File(path);
			if(!dir.isDirectory()) continue;
			for(File project: findProjectRoots(dir,0)){
				try{
					System.out.println("[LSP] 工作区预加载项目: "+project.getAbsolutePath());
					getOrLoadProject(project.getAbsolutePath());
				}catch(Exception e){
					System.err.println("[LSP] 工作区预加载失败 "+project+": "+e.getMessage());
				}
			}
		}
	}
	/**
	 * 后台线程里跑工作区扫描，避免阻塞 initialize/initialized。
	 */
	public static void preloadWorkspaceAsync(java.util.Collection<String> workspaceRoots){
		if(workspaceRoots==null||workspaceRoots.isEmpty()) return;
		Thread t=new Thread(()->preloadWorkspace(workspaceRoots),"mala-lsp-workspace-preload");
		t.setDaemon(true);
		t.start();
	}
	private static List<File> findProjectRoots(File dir,int depth){
		List<File> out=new ArrayList<>();
		if(dir==null||depth>6) return out;
		File malaJson=new File(dir,"mala.json");
		File srcDir=new File(dir,"src");
		if(malaJson.isFile()&&srcDir.isDirectory()){
			out.add(dir);
			return out;
		}
		File[] children=dir.listFiles();
		if(children==null) return out;
		for(File child: children){
			if(!child.isDirectory()) continue;
			String name=child.getName();
			if(name.equalsIgnoreCase("out")||name.equalsIgnoreCase("target")
			   ||name.equalsIgnoreCase("node_modules")||name.startsWith(".")){
				continue;
			}
			out.addAll(findProjectRoots(child,depth+1));
		}
		return out;
	}
	public void setLanguageClient(LanguageClient client){this.client=client;}
	/**
	 * 取（或首次加载）项目；预加载线程和请求线程并发调用时只扫描一次。
	 */
	/**
	 * 自动补全
	 */
	@Override
	public CompletableFuture<Either<List<CompletionItem>,CompletionList>> completion(CompletionParams params){
		try{
			String uri=params.getTextDocument().getUri();
			NiuUuLSPProjectInfo p=getProject(params);
			String fileName=p.resolveFileName(uri);
			SourceScope fileScope=p.getFileScope(fileName);
			String content=p.getDocumentContent(fileName);
			NiuUuSymbolTable symbolTable=p.fileSymbolTables.get(fileName);
			NiuUuAutoCompletion completion=new NiuUuAutoCompletion(
					p,fileScope,symbolTable,fileName,content,params.getPosition());
			List<CompletionItem> items=completion.complete();
			return CompletableFuture.completedFuture(Either.forLeft(items));
		}catch(Exception e){
			e.printStackTrace();
			return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));
		}
	}
	private static NiuUuLSPProjectInfo getProject(TextDocumentPositionParams params){
		String uri=params.getTextDocument().getUri();
		return getProject(uri);
	}
	private static NiuUuLSPProjectInfo getProject(String uri){
		NiuUuLSPProjectInfo cached=projectFileMapping.get(uri);
		if(cached!=null){
			return cached;
		}
		String currentSourceFile=getFilePath(uri);
		if(currentSourceFile==null||currentSourceFile.trim().isEmpty()){
			throw new RuntimeException("不是合法的文件");
		}
		File dir=new File(currentSourceFile);
		if(!dir.isDirectory()) dir=dir.getParentFile();
		for(int i=0;i<20&&dir!=null;i++){
			File malaJson=new File(dir,"mala.json");
			File srcDir=new File(dir,"src");
			if(malaJson.isFile()&&srcDir.isDirectory()){
				String absDir=dir.getAbsolutePath();
				NiuUuLSPProjectInfo p=getOrLoadProject(absDir);
				projectFileMapping.put(uri,p);
				return p;
			}
			dir=dir.getParentFile();
		}
		throw new RuntimeException("不是合法的项目");
	}
	public static String getFilePath(String uri){
		if(uri==null) return null;
		if(uri.startsWith("file://")){
			uri=URLDecoder.decode(uri);
			uri=uri.substring(7);
		}
		return uri;
	}
	public static NiuUuLSPProjectInfo getOrLoadProject(String projectRootDir){
		String key=new File(projectRootDir).getAbsolutePath();
		NiuUuLSPProjectInfo existing=projectFileMapping.get(key);
		if(existing!=null) return existing;
		synchronized(PROJECT_LOAD_LOCK){
			existing=projectFileMapping.get(key);
			if(existing!=null) return existing;
			NiuUuLSPProjectInfo p=NiuUuLSPProjectInfo.create(key);
			projectFileMapping.put(key,p);
			return p;
		}
	}
	@Override
	public CompletableFuture<CompletionItem> resolveCompletionItem(CompletionItem unresolved){
		CompletionItem resolved=NiuUuKeywordCompletionResolver.resolve(unresolved);
		if(resolved!=null) return CompletableFuture.completedFuture(resolved);
		resolved=resolveScopeCompletion(unresolved);
		if(resolved!=null) return CompletableFuture.completedFuture(resolved);
		return CompletableFuture.completedFuture(unresolved);
	}
	private static CompletionItem resolveScopeCompletion(CompletionItem unresolved){
		Object dataObj=unresolved.getData();
		if(!(dataObj instanceof Map)) return null;
		Map<?,?> data=(Map<?,?>)dataObj;
		String uri=(String)data.get("uri");
		if(uri==null) return null;
		Integer offset=(Integer)data.get("offset");
		if(offset==null) return null;
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		SourceScope fileScope=p.getFileScope(fileName);
		if(fileScope==null) return null;
		ASTNode decl=fileScope.findNodeByOffset(offset);
		if(decl==null) return null;
		ToSourceConfig cfg=new ToSourceConfig();
		String documentation="```mala\n"+decl.toSource(cfg,0)+"\n```";
		CompletionItem resolved=new CompletionItem(unresolved.getLabel());
		resolved.setDocumentation(documentation);
		resolved.setDetail(unresolved.getDetail());
		resolved.setKind(unresolved.getKind());
		resolved.setInsertText(unresolved.getInsertText());
		resolved.setInsertTextFormat(unresolved.getInsertTextFormat());
		resolved.setSortText(unresolved.getSortText());   // 保留评分排序键
		resolved.setFilterText(unresolved.getFilterText());
		return resolved;
	}
	/**
	 * Hover —— 用 Identifier.resolvedType + Scope.resolve
	 */
	@Override
	public CompletableFuture<Hover> hover(HoverParams params){
		String uri=params.getTextDocument().getUri();
		NiuUuLSPProjectInfo p=getProject(params);
		String fileName=p.resolveFileName(uri);
		String content=p.getDocumentContent(fileName);
		if(content==null||content.isEmpty()) return CompletableFuture.completedFuture(null);
		SourceScope fileScope=p.getFileScope(fileName);
		if(fileScope==null) return CompletableFuture.completedFuture(null);
		Position position=params.getPosition();
		Pair<Scope,ASTNode> pair=fileScope.findNodeInSource(position.getLine(),
															position.getCharacter());
		if(pair.second==null) return CompletableFuture.completedFuture(null);
		Hover hover=buildHover(fileScope,pair,p);
		return CompletableFuture.completedFuture(hover);
	}
	/**
	 * Declaration —— 跳转到声明
	 */
	@Override
	public CompletableFuture<Either<List<? extends Location>,List<? extends LocationLink>>> declaration(DeclarationParams params){
		try{
			NiuUuLSPProjectInfo p=getProject(params);
			String fileName=p.resolveFileName(params.getTextDocument().getUri());
			List<Location> result=NiuUuNavigation.declaration(p,p.getFileScope(fileName),
															  fileName,params.getPosition());
			return CompletableFuture.completedFuture(Either.forLeft(result));
		}catch(Exception e){
			e.printStackTrace();
			return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));
		}
	}
	/**
	 * Definition —— 跳转到定义。
	 * 普通函数/类方法与 declaration 完全合一；纯虚接口方法没有函数体，回落到接口声明。
	 */
	@Override
	public CompletableFuture<Either<List<? extends Location>,List<? extends LocationLink>>> definition(DefinitionParams params){
		try{
			NiuUuLSPProjectInfo p=getProject(params);
			String fileName=p.resolveFileName(params.getTextDocument().getUri());
			List<Location> result=NiuUuNavigation.definition(p,p.getFileScope(fileName),
															 fileName,params.getPosition());
			return CompletableFuture.completedFuture(Either.forLeft(result));
		}catch(Exception e){
			e.printStackTrace();
			return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));
		}
	}
	/**
	 * Implementation —— 跳转到实现。
	 * <ul>
	 *   <li>普通函数 / 类方法：完全合一，只返回自己；</li>
	 *   <li>接口纯虚方法：返回所有实现类/子接口里的方法体；</li>
	 *   <li>接口默认虚方法：返回接口默认实现 + 所有覆盖实现；</li>
	 *   <li>接口 final 方法：只返回接口自己的实现（不可覆盖）；</li>
	 *   <li>接口类型：返回实现它的类；类/结构体类型：返回它实现的接口。</li>
	 * </ul>
	 */
	@Override
	public CompletableFuture<Either<List<? extends Location>,List<? extends LocationLink>>> implementation(ImplementationParams params){
		try{
			NiuUuLSPProjectInfo p=getProject(params);
			String fileName=p.resolveFileName(params.getTextDocument().getUri());
			List<Location> result=NiuUuNavigation.implementation(p,p.getFileScope(fileName),
																 fileName,params.getPosition());
			return CompletableFuture.completedFuture(Either.forLeft(result));
		}catch(Exception e){
			e.printStackTrace();
			return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));
		}
	}
	@Override
	public CompletableFuture<List<? extends TextEdit>> formatting(DocumentFormattingParams params){
		String uri=params.getTextDocument().getUri();
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		String content=p.getDocumentContent(fileName);  // 从缓存中获取
		if(content==null||content.isEmpty()){
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		try{
			// 解析并格式化
			NiuUuASTParser parser=new NiuUuASTParser(content);
			NiuUuASTRoot root=parser.parse();
			// 将格式化选项（如缩进大小、空格/tab）传给 ToSourceConfig
			//ToSourceConfig config = buildConfig(params.getOptions());
			ToSourceConfig config=new ToSourceConfig();
			String formatted=root.toSource(config,0);
			// 构造覆盖整个文档的 TextEdit
			Range fullRange=getFullRange(content);
			TextEdit edit=new TextEdit(fullRange,formatted);
			return CompletableFuture.completedFuture(Collections.singletonList(edit));
		}catch(Exception e){
			// 解析失败时，返回空列表（或可以记录日志）
			System.err.println("Formatting failed: "+e.getMessage());
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
	}
	/**
	 * 文档生命周期：每次都重新跑语义分析
	 */
	@JsonNotification
	@Override
	public void didOpen(DidOpenTextDocumentParams params){
		String uri=params.getTextDocument().getUri();
		String content=params.getTextDocument().getText();
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		p.updateDocumentContent(fileName,content);
		analyzeAndValidate(uri,content);
	}
	@Override
	public void didChange(DidChangeTextDocumentParams params){
		String uri=params.getTextDocument().getUri();
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		String currentContent=p.getDocumentContent(fileName);
		if(currentContent==null) return;
		for(TextDocumentContentChangeEvent change: params.getContentChanges()){
			if(change.getRange()==null){
				currentContent=change.getText();
			}
			else{
				Range range=change.getRange();
				int startOffset=offsetAt(currentContent,range.getStart());
				int endOffset=offsetAt(currentContent,range.getEnd());
				currentContent=currentContent.substring(0,
														startOffset)+change.getText()+currentContent.substring(
						endOffset);
			}
		}
		p.updateDocumentContent(fileName,currentContent);
		analyzeAndValidate(uri,currentContent);
	}
	@Override
	public void didClose(DidCloseTextDocumentParams params){
		String uri=params.getTextDocument().getUri();
		clearDiagnostics(uri);
	}
	@Override
	public void didSave(DidSaveTextDocumentParams params){
		analyzeAndValidate(params.getTextDocument().getUri(),null);
	}
	/**
	 * 语义令牌
	 */
	@Override
	public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params){
		String uri=params.getTextDocument().getUri();
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		String content=p.getDocumentContent(fileName);
		if(content==null||content.isEmpty()){
			return CompletableFuture.completedFuture(new SemanticTokens(new ArrayList<>()));
		}
		List<Integer> semanticData=p.semanticData.get(fileName);
		// 1) 语法解析失败：没有 AST，只能保留上一次的高亮
		NiuUuASTRoot root;
		try{
			root=new NiuUuASTParser(content).parse();
		}catch(Exception e){
			e.printStackTrace();
			return CompletableFuture.completedFuture(
					new SemanticTokens(semanticData==null?new ArrayList<>():semanticData));
		}
		// 2) 语法已经通过：之后的语义分析/高亮问题不能让整个文件高亮退出。
		//    analyzeFile 内部已经按阶段容错；这里再兜一层。
		try{
			p.analyzeFile(fileName,root,p.projectRootDir);
		}catch(Exception e){
			System.err.println("[LSP] 语义分析异常，继续生成高亮 "+fileName+": "+e.getMessage());
		}
		SourceScope scope=p.fileScopes.get(fileName);
		NiuUuSymbolTable symbolTable=p.fileSymbolTables.get(fileName);
		try{
			semanticData=new SemanticTokenGenerator().generate(root,scope,symbolTable);
			p.semanticData.put(fileName,semanticData);
			return CompletableFuture.completedFuture(new SemanticTokens(semanticData));
		}catch(Exception e){
			// 生成器内部已按节点兜底；这里只处理更外层的意外，仍返回已有高亮
			System.err.println("[LSP] 语义高亮生成异常，保留部分结果 "+fileName+": "+e.getMessage());
			return CompletableFuture.completedFuture(
					new SemanticTokens(semanticData==null?new ArrayList<>():semanticData));
		}
	}
	@Override
	public CompletableFuture<Either<SemanticTokens,SemanticTokensDelta>> semanticTokensFullDelta(SemanticTokensDeltaParams params){
		return CompletableFuture.completedFuture(
				Either.forLeft(new SemanticTokens(new ArrayList<>())));
	}
	@Override
	public CompletableFuture<SemanticTokens> semanticTokensRange(SemanticTokensRangeParams params){
		return CompletableFuture.completedFuture(new SemanticTokens(new ArrayList<>()));
	}
	private static int offsetAt(String text,Position pos){
		int line=pos.getLine();
		int col=pos.getCharacter();
		int offset=0;
		String[] lines=text.split("\n",-1);
		for(int i=0;i<line&&i<lines.length;i++) offset+=lines[i].length()+1;
		if(line<lines.length) offset+=Math.min(col,lines[line].length());
		return offset;
	}
	/**
	 * 解析 + 语义分析 + 诊断
	 */
	private void analyzeAndValidate(String uri,String content){
		NiuUuLSPProjectInfo p=getProject(uri);
		String fileName=p.resolveFileName(uri);
		if(content==null){
			content=p.getDocumentContent(fileName);
		}
		if(content==null){
			clearDiagnostics(uri);
			return;
		}
		List<Diagnostic> diagnostics=new ArrayList<>();
		NiuUuASTRoot parsedRoot=null;
		try{
			NiuUuASTParser parser=new NiuUuASTParser(content);
			parsedRoot=parser.parse();
			// ---------- 关键改动：走语义分析流程 ----------
			p.analyzeFile(fileName,parsedRoot,p.projectRootDir);
		}catch(Exception e){
			Diagnostic diagnostic=new Diagnostic();
			diagnostic.setSeverity(DiagnosticSeverity.Error);
			diagnostic.setMessage("Syntax error: "+e.getMessage());
			if(e instanceof NiuUuSyntaxException){
				NiuUuSyntaxException syn=(NiuUuSyntaxException)e;
				diagnostic.setMessage(syn.getMessage());
				if(syn.token!=null){
					Range range=new Range();
					range.setStart(
							new Position(syn.token.sourceStartLine,syn.token.sourceStartLineCol));
					range.setEnd(new Position(syn.token.sourceEndLine,syn.token.sourceEndLineCol));
					diagnostic.setRange(range);
				}
			}
			else if(e instanceof NiuUuLexerException){
				NiuUuLexerException syn=(NiuUuLexerException)e;
				diagnostic.setMessage(syn.getMessage());
				if(syn.charReader!=null){
					int line=syn.charReader.getLine();
					int col=syn.charReader.getLineCol();
					Range range=new Range();
					range.setStart(new Position(line,col));
					range.setEnd(new Position(line,col+1));
					diagnostic.setRange(range);
				}
			}
			if(diagnostic.getRange()==null){
				String[] lines=content.split("\n");
				int lastLine=lines.length-1;
				Range range=new Range();
				range.setStart(new Position(lastLine,lines[lastLine].length()));
				range.setEnd(new Position(lastLine,lines[lastLine].length()));
				diagnostic.setRange(range);
			}
			diagnostics.add(diagnostic);
		}
		// ---------- LoOsOo Lint（只产生 Warning / Information，不影响编译） ----------
		if(parsedRoot!=null&&Boolean.parseBoolean(System.getProperty("mala.lint.lsp","true"))){
			try{
				LintReport lint=LoOsOoLinter.lintLsp(p,fileName);
				for(LintIssue issue: lint.issues()){
					diagnostics.add(toLintDiagnostic(issue,content));
				}
			}catch(Throwable t){
				System.err.println("[LSP] LoOsOo Lint 跳过 "+fileName+": "+t);
			}
		}
		PublishDiagnosticsParams publishParams=new PublishDiagnosticsParams();
		publishParams.setUri(uri);
		publishParams.setDiagnostics(diagnostics);
		client.publishDiagnostics(publishParams);
	}
	private void clearDiagnostics(String uri){
		PublishDiagnosticsParams params=new PublishDiagnosticsParams();
		params.setUri(uri);
		params.setDiagnostics(Collections.emptyList());
		client.publishDiagnostics(params);
	}
	private static Diagnostic toLintDiagnostic(LintIssue issue,String content){
		Diagnostic d=new Diagnostic();
		d.setSeverity(issue.severity==LintSeverity.INFO
							  ?DiagnosticSeverity.Information:DiagnosticSeverity.Warning);
		d.setSource("LoOsOo");
		d.setCode(issue.rule.code);
		d.setMessage("["+issue.rule.title+"] "+issue.message);
		String[] lines=content==null?new String[0]:content.split("\\R",-1);
		int line=Math.max(0,Math.min(issue.line-1,Math.max(0,lines.length-1)));
		int maxCol=lines.length==0?0:lines[line].length();
		int col=Math.max(0,Math.min(issue.column-1,maxCol));
		// 高亮整个标识符/单词，而不是只亮一个字符
		int end=col+1;
		if(lines.length>0){
			String text=lines[line];
			while(end<maxCol){
				char c=text.charAt(end);
				if(!(Character.isLetterOrDigit(c)||c=='_'||c=='$')) break;
				end++;
			}
		}
		d.setRange(new Range(new Position(line,col),new Position(line,Math.min(maxCol,end))));
		return d;
	}
	private static Range getFullRange(String content){
		String[] lines=content.split("\n",-1);
		int lastLine=lines.length-1;
		int lastCol=lines[lastLine].length();
		return new Range(new Position(0,0),new Position(lastLine,lastCol));
	}
	private static Hover buildHover(SourceScope fileScope,Pair<Scope,ASTNode> pair,NiuUuLSPProjectInfo p){
		Hover hover=new Hover();
		MarkupContent markup=new MarkupContent();
		markup.setKind("markdown");
		ASTNode node=pair.second;
		Scope nodeScope=pair.first!=null?pair.first:fileScope;
		StringBuilder content=new StringBuilder();
		ToSourceConfig cfg=new ToSourceConfig();
		switch(node.getType()){
			case IDENTIFIER -> {
				Identifier id=(Identifier)node;
				// 1) 用 resolvedType 显示类型（S1 绑的）
				if(id.resolvedType!=null&&id.resolvedType.name!=null){
					content.append("**类型**: `")
						   .append(id.resolvedType.toSource(cfg,0))
						   .append("`\n\n");
				}
				// 2) 用 Scope.resolve 拿 Symbol，再拿 declaration
				Symbol sym=id.resolvedSymbol;
				if(sym!=null&&sym.declaration!=null){
					ASTNode decl=sym.declaration;
					content.append("**")
						   .append(describeKind(sym))
						   .append("** `")
						   .append(id.value)
						   .append("`\n\n");
					content.append("```mala\n").append(decl.toSource(cfg,0)).append("\n```");
				}
				else{
					content.append("标识符 `").append(id.value).append("`（未解析）");
				}
			}
			case TYPE_INFO -> {
				TypeInfo type=(TypeInfo)node;
				TypeSymbol sym=(p.projectScope!=null)?p.projectScope.findPublicType(
						type.name.value):null;
				if(sym!=null&&sym.declaration!=null){
					content.append("**类型** `").append(type.name.value).append("`\n\n");
					content.append("```mala\n")
						   .append(sym.declaration.toSource(cfg,0))
						   .append("\n```");
				}
				else{
					content.append("类型 `").append(type.name.value).append("`");
				}
			}
			case FUNC_CALL -> {
				FunctionCall call=(FunctionCall)node;
				if(call.callee instanceof Identifier){
					Identifier funcName=(Identifier)call.callee;
					Symbol sym=nodeScope.resolve(funcName.value);
					if(sym!=null&&sym.declaration instanceof FunctionDecl){
						content.append("**函数调用** `").append(funcName.value).append("`\n\n");
						content.append("```mala\n")
							   .append(sym.declaration.toSource(cfg,0))
							   .append("\n```");
					}
					else{
						content.append("函数 `").append(funcName.value).append("`（未找到定义）");
					}
				}
				else{
					content.append("函数调用（成员访问）");
				}
			}
			case LITERAL_NUMBER -> content.append("**数字字面量**\n\n`").append(((NumberLiteral)node).value).append("`");
			case LITERAL_STRING -> content.append("**字符串字面量**\n\n`\"")
										  .append(((StringLiteral)node).value)
										  .append("\"`");
			default -> content.append("```mala\n").append(node.toSource(cfg,0)).append("\n```");
		}
		markup.setValue(content.toString());
		hover.setContents(Either.forRight(markup));
		Range range=getRangeFromNode(node);
		if(range!=null) hover.setRange(range);
		return hover;
	}
	private static String describeKind(Symbol sym){
		if(sym instanceof VariableSymbol) return "变量";
		if(sym instanceof FunctionSymbol) return "函数";
		if(sym instanceof TypeSymbol){
			ASTNode decl=sym.declaration;
			if(decl instanceof ClassDecl) return "类";
			if(decl instanceof StructDecl) return "结构体";
			if(decl instanceof InterfaceDecl) return "接口";
			return "类型";
		}
		return "声明";
	}
	private static Range getRangeFromNode(ASTNode node){
		if(node.srcToken!=null){
			Token token=node.srcToken;
			Range range=new Range();
			range.setStart(new Position(token.sourceStartLine,token.sourceStartLineCol));
			range.setEnd(new Position(token.sourceEndLine,token.sourceEndLineCol));
			return range;
		}
		return null;
	}
}