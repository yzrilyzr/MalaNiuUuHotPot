package yzrilyzr.hotpot.module;
public class ExportEntry{
	// 导出类型常量
	public static final byte KIND_FUNCTION=1;      // 函数
	public static final byte KIND_CONSTANT=2;      // 常量（rodata）
	public static final byte KIND_RW_DATA=3;       // 可读写数据
	public static final byte KIND_VTABLE=4;        // 虚函数表
	public int nameOffset;        // 字符串池偏移
	public int address;           // 模块内偏移（code/rodata/rw 中的位置）
	public byte kind;             // 导出类型
}