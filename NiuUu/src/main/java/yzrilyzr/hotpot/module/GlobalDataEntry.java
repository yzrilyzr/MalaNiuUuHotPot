package yzrilyzr.hotpot.module;
public class GlobalDataEntry{
	public static final byte TYPE_INT=0;
	public static final byte TYPE_FLOAT=1;
	public static final byte TYPE_STRING=2;
	public static final int TYPE_ADDR=4;   // 8 字节，指向代码/常量
	public int type;
	public int offset;      // rodata 中的偏移
	public int length;      // 长度信息（字符串字符长度等）
	@Override
	public String toString(){
		return "GlobalDataEntry{"+
			   "type="+type+
			   ", offset="+offset+
			   ", length="+length+
			   '}';
	}
}