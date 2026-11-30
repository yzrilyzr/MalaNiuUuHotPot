package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.ArrayList;
import java.util.List;

public class NiuUuWorkspaceService implements WorkspaceService{
	@Override
	public void didChangeConfiguration(DidChangeConfigurationParams didChangeConfigurationParams){
	}
	@Override
	public void didChangeWatchedFiles(DidChangeWatchedFilesParams didChangeWatchedFilesParams){
	}
	/**
	 * 新工作区文件夹被加入时后台扫一遍，避免新项目要等手动打开文件才建索引。
	 */
	@Override
	public void didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams params){
		if(params==null||params.getEvent()==null) return;
		List<String> added=new ArrayList<>();
		for(WorkspaceFolder f: params.getEvent().getAdded()){
			if(f!=null&&f.getUri()!=null) added.add(f.getUri());
		}
		if(!added.isEmpty()) NiuUuTextDocumentService.preloadWorkspaceAsync(added);
	}
}
