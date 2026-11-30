package yzrilyzr.hotpot.module.info;
import yzrilyzr.hotpot.module.GlobalDataEntry;

/**
 * 常量的编译期辅助信息
 * 承载常量名与实际值（都不进模块文件）
 */
public class ConstantInfo{
	public final String name;
	public final Object value;    // 实际值（Double/String/Long）
	public final GlobalDataEntry entry;
	public ConstantInfo(String name,Object value,GlobalDataEntry entry){
		this.name=name;
		this.value=value;
		this.entry=entry;
	}
	@Override
	public String toString(){
		return "ConstantInfo{"+"name='"+name+'\''+", value="+value+", entry="+entry+'}';
	}
}