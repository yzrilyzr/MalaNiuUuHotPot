package yzrilyzr.hotpot.module.info;
import yzrilyzr.hotpot.module.ExportEntry;

/**
 * 导出条目的编译期辅助信息
 * 承载 {@link ExportEntry} 不参与序列化的字段（name 等）
 */
public class ExportInfo{
	public final String name;      // 导出符号名
	public final ExportEntry entry;
	public ExportInfo(String name,ExportEntry entry){
		this.name=name;
		this.entry=entry;
	}
}