package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.CompletionItem;
import yzrilyzr.FAQ.utils.Lang;

public class NiuUuKeywordCompletionResolver{
	static final Lang lang=new Lang("mala.keywords");
	public static CompletionItem resolve(CompletionItem unresolved){
		String label=unresolved.getLabel();
		if(!lang.has(label+".detail")) return null;
		CompletionItem resolved=new CompletionItem(label);
		resolved.setDetail(lang.get(label+".detail"));
		resolved.setDocumentation(lang.get(label+".doc"));
		// resolve 后客户端可能重新排序：保留评分排序键
		resolved.setSortText(unresolved.getSortText());
		resolved.setKind(unresolved.getKind());
		resolved.setInsertText(unresolved.getInsertText());
		resolved.setInsertTextFormat(unresolved.getInsertTextFormat());
		return resolved;
	}
}
