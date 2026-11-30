package yzrilyzr.hotpot.module.info;
import yzrilyzr.hotpot.module.RelocationEntry;

/**
 * 重定位条目的编译期辅助信息
 * 承载 label 等不参与序列化的数据
 */
public class RelocationInfo{
	public final String label;
	public final RelocationEntry entry;
	public RelocationInfo(String label,RelocationEntry entry){
		this.label=label;
		this.entry=entry;
	}
	/**
	 * 便捷构造：一步创建 entry + info
	 */
	public RelocationInfo(int offset,String label,int type,int size){
		RelocationEntry e=new RelocationEntry();
		e.offset=offset;
		e.type=type;
		e.size=size;
		this.label=label;
		this.entry=e;
	}
	@Override
	public String toString(){
		return "RelocationInfo{"+"label='"+label+'\''+", entry="+entry+'}';
	}
}