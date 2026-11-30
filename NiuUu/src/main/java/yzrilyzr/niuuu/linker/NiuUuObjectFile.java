package yzrilyzr.niuuu.linker;
import yzrilyzr.hotpot.module.info.RelocationInfo;

import java.util.*;

/**
 * 编译目标文件 —— 一个函数编译后的产物
 * 链接器把多个 NiuUuObjectFile 合并成一个 .vmm
 */
public class NiuUuObjectFile{
	public final Map<String,Integer> labels=new HashMap<>();   // 本地标签偏移
	public final List<RelocationInfo> relocations=new ArrayList<>();
	/**
	 * 调试行号表：每项 {函数内pc偏移, 源码行号, 源文件}。由 Codegen 第一遍发射时按 IR 指令记录，
	 * 按 pc 升序。链接期加上函数绝对偏移后写入 .dbg 的行号表。
	 */
	public final List<LineEntry> lineMap=new ArrayList<>();
	/**
	 * 栈帧局部变量槽偏移（IR 名 → 帧内字节偏移），由 Codegen 分配后回填，供 .dbg 的 V 表使用。
	 */
	public final Map<String,Integer> localSlots=new LinkedHashMap<>();
	/**
	 * IR 局部名对应的源码声明类型（尽力而为；块恢复后只保留函数级可见项）。
	 */
	public final Map<String,String> localTypes=new LinkedHashMap<>();
	public String functionName;              // mangled 名
	public byte[] code=new byte[0];        // 字节码
	/**
	 * 本函数主要来源源文件（取第一条带行号指令的 sourceName）。
	 */
	public String sourceName;
	public void addRelocation(RelocationInfo r){relocations.add(r);}
	/**
	 * 一条 PC→源码位置记录；line=-1 表示函数末尾哨兵，不写入 .dbg。
	 */
	public static final class LineEntry{
		public final int pc;
		public final int line;
		public final String sourceName;
		public LineEntry(int pc,int line,String sourceName){
			this.pc=pc;
			this.line=line;
			this.sourceName=sourceName;
		}
	}
}