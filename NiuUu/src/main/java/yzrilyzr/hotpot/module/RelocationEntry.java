package yzrilyzr.hotpot.module;
public class RelocationEntry{
	public static final int RELOC_LABEL=-1;       // 本地标签（仅对象文件使用）
	public static final int RELOC_NONE=0;
	public static final int RELOC_RODATA_REF=1;   // rodata 引用
	public static final int RELOC_RWDATA_REF=2;       // rw 引用
	public static final int RELOC_CODE_REF=3;     // 代码引用（函数调用）
	public static final int RELOC_CALL_MODULE=5;  // 导入函数调用
	public static final int RELOC_IMPORT_CONSTANT=6;  // 导入常量调用
	public static final int RELOC_CALL_NATIVE=7;  // native调用
	public static final int RELOC_RODATA_ADDR=8;  //
	public static final int RELOC_ABS64=9;        // VTable 槽（rodata 段内偏移，8 字节）：
	// 加载期 patch_addr = rodata_base + offset，*ptr += 目标模块 code_base。
	// pc 全局化后 CALL_INDIRECT 直接跳绝对偏移，跨模块分派不需要切模块。
	public int size;
	public int offset;
	public int type;
	public int importEntryIndex;// 0为自身，1以上为导入表索引
	@Override
	public String toString(){
		return "RelocationEntry{"+
			   "size="+size+
			   ", offset="+offset+
			   ", type="+type+
			   ", importEntryIndex="+importEntryIndex+
			   '}';
	}
}