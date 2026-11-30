package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class NiuUuLanguageServer implements LanguageServer{
	private final NiuUuTextDocumentService textDocumentService;
	private final NiuUuWorkspaceService workspaceService;
	/**
	 * 客户端打开的工作区根目录（file:// URI 或绝对路径）
	 */
	private final List<String> workspaceRoots=new ArrayList<>();
	public NiuUuLanguageServer(){
		// 初始化你的服务
		this.textDocumentService=new NiuUuTextDocumentService();
		this.workspaceService=new NiuUuWorkspaceService();
	}
	@Override
	public CompletableFuture<InitializeResult> initialize(InitializeParams initializeParams){
		System.out.println("initialize");
		// 后台加载 ./res/dictionary-en.txt（约 12 万词条 / 24MB），避免第一次 didChange 卡住
		yzrilyzr.loosoo.EnglishDictionary.preloadAsync();
		collectWorkspaceRoots(initializeParams);
		SemanticTokensLegend legend=new SemanticTokensLegend();
		legend.setTokenTypes(SemanticTokenType.getTypeNames());
		legend.setTokenModifiers(SemanticTokenModifier.getModifierNames());
		SemanticTokensWithRegistrationOptions sOptions=new SemanticTokensWithRegistrationOptions();
		sOptions.setFull(true);
		sOptions.setRange(true);
		sOptions.setLegend(legend);
		TextDocumentSyncOptions syncOptions=new TextDocumentSyncOptions();
		syncOptions.setOpenClose(true);                        // 支持 didOpen / didClose
		syncOptions.setChange(TextDocumentSyncKind.Full);      // 支持 didChange（全量同步）
		syncOptions.setSave(new SaveOptions(true));            // 支持 didSave（可设置 includeText）
		// 创建能力对象
		ServerCapabilities capabilities=new ServerCapabilities();
		capabilities.setTextDocumentSync(syncOptions);        // 用 options 替代 kind
		// 补全能力（可选）
		CompletionOptions completionOptions=new CompletionOptions();
		completionOptions.setResolveProvider(true);
		completionOptions.setTriggerCharacters(Arrays.asList(".",":",">","("," "));
		capabilities.setHoverProvider(true);
		capabilities.setCompletionProvider(completionOptions);
		capabilities.setSemanticTokensProvider(sOptions);
		capabilities.setDocumentFormattingProvider(true);
		capabilities.setDefinitionProvider(true);
		capabilities.setDeclarationProvider(true);
		capabilities.setImplementationProvider(true);
		InitializeResult result=new InitializeResult(capabilities);
		return CompletableFuture.completedFuture(result);
	}
	private void collectWorkspaceRoots(InitializeParams params){
		workspaceRoots.clear();
		if(params==null) return;
		if(params.getWorkspaceFolders()!=null){
			for(WorkspaceFolder folder: params.getWorkspaceFolders()){
				if(folder!=null&&folder.getUri()!=null) workspaceRoots.add(folder.getUri());
			}
		}
		if(workspaceRoots.isEmpty()){
			if(params.getRootUri()!=null) workspaceRoots.add(params.getRootUri());
			else if(params.getRootPath()!=null) workspaceRoots.add(params.getRootPath());
		}
	}
	/**
	 * 初始化完成后后台扫描整个工作区：未打开文件里的 struct/class/interface
	 * 也立即进入符号表，避免“必须手动打开文件后才能跳转/识别”。
	 */
	@Override
	public void initialized(InitializedParams params){
		NiuUuTextDocumentService.preloadWorkspaceAsync(workspaceRoots);
	}
	@Override
	public CompletableFuture<Object> shutdown(){
		// 清理资源
		System.out.println("shutdown");
		return CompletableFuture.completedFuture(null);
	}
	@Override
	public void exit(){ // 立即退出
		System.out.println("exit");
	}
	@Override
	public TextDocumentService getTextDocumentService(){
		return this.textDocumentService;
	}
	@Override
	public WorkspaceService getWorkspaceService(){
		return this.workspaceService;
	}
	public void setLanguageClient(LanguageClient languageClient){
		textDocumentService.setLanguageClient(languageClient);
	}
}
