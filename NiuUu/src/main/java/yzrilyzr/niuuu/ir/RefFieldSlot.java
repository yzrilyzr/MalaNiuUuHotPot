package yzrilyzr.niuuu.ir;
/**
 * 引用型字段的**绝对偏移**（嵌套 struct 的偏移已逐层累加）。
 * <p>
 * 以前这里直接把内层 {@code FieldSymbol} 收进来，而布局偏移是**每个类型各自从
 * headerSize 起算**的（见 S3 的布局计算），所以嵌套 struct 的引用字段会在**错误偏移**
 * 上 retain/release —— 可能加到相邻槽、甚至加到别的对象上。
 */
final class RefFieldSlot{
	final int offset;
	final String typeName;
	RefFieldSlot(int offset,String typeName){
		this.offset=offset;
		this.typeName=typeName;
	}
}
