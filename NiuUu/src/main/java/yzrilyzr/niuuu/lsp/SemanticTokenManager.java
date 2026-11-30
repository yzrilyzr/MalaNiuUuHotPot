package yzrilyzr.niuuu.lsp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 管理语义令牌的收集与生成。
 * 使用绝对位置添加条目，在生成时自动排序并转换为 LSP 增量编码。
 */
public class SemanticTokenManager{
	private final List<Entry> entries=new ArrayList<>();
	/**
	 * 添加一个语义令牌条目（使用绝对位置）。
	 *
	 * @param absLine        绝对行号（从0开始）
	 * @param absStart       绝对列号（从0开始）
	 * @param length         令牌长度
	 * @param tokenType      类型索引（与 legend 中的顺序对应）
	 * @param tokenModifiers 修饰符位掩码（按位组合）
	 */
	public void add(int absLine,int absStart,int length,int tokenType,int tokenModifiers){
		entries.add(new Entry(absLine,absStart,length,tokenType,tokenModifiers));
	}
	/**
	 * 生成 LSP 标准语义令牌数据（增量编码）。
	 * 会先按位置排序，再转换为相对偏移。
	 *
	 * @return 编码后的整数列表，可直接用于 SemanticTokens
	 */
	public List<Integer> generate(){
		if(entries.isEmpty()){
			return new ArrayList<>();
		}
		// 1. 按绝对位置排序（行优先，列次之）
		entries.sort(Comparator.comparingInt((Entry e)->e.line).thenComparingInt(e->e.start));
		// 2. 转换为增量编码
		List<Integer> data=new ArrayList<>(entries.size()*5);
		int prevLine=0;
		int prevStart=0;
		boolean first=true;
		for(Entry e: entries){
			int deltaLine, deltaStart;
			if(first){
				deltaLine=e.line;
				deltaStart=e.start;
				first=false;
			}
			else{
				deltaLine=e.line-prevLine;
				if(deltaLine==0){
					// 同一行，计算列偏移
					deltaStart=e.start-prevStart;
				}
				else{
					// 换行，重置列偏移为绝对列
					deltaStart=e.start;
				}
			}
			data.add(deltaLine);
			data.add(deltaStart);
			data.add(e.length);
			data.add(e.type);
			data.add(e.modifiers);
			prevLine=e.line;
			prevStart=e.start;
		}
		return data;
	}
	/**
	 * 清空所有已添加的条目（可选）。
	 */
	public void clear(){
		entries.clear();
	}
	/**
	 * 返回当前已收集的条目数量。
	 */
	public int size(){
		return entries.size();
	}
	private static class Entry{
		final int line;        // 绝对行号（0‑based）
		final int start;       // 绝对列号（0‑based）
		final int length;
		final int type;        // 语义类型索引
		final int modifiers;   // 位掩码组合
		Entry(int line,int start,int length,int type,int modifiers){
			this.line=line;
			this.start=start;
			this.length=length;
			this.type=type;
			this.modifiers=modifiers;
		}
	}
}