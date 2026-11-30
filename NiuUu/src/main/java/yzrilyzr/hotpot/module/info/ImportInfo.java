package yzrilyzr.hotpot.module.info;
import yzrilyzr.hotpot.module.ImportEntry;

/**
 * 导入条目的编译期辅助信息
 */
public class ImportInfo{
	public final String name;
	public final String moduleName;
	public final ImportEntry entry;
	public ImportInfo(String name,String moduleName,ImportEntry entry){
		this.name=name;
		this.moduleName=moduleName;
		this.entry=entry;
	}
}