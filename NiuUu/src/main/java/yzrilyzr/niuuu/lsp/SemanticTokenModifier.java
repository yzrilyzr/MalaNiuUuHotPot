package yzrilyzr.niuuu.lsp;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class SemanticTokenModifier{
	// NONE 作为占位，掩码为 0，不参与列表
	public static final int NONE=0;
	public static final int DECLARATION=1;
	public static final int DEFINITION=1<<1;
	public static final int CONSTANT=1<<2;
	public static final int STATIC=1<<3;
	public static final int DEPRECATED=1<<4;
	public static final int ABSTRACT=1<<5;
	public static final int ASYNC=1<<6;
	public static final int MEMBER=1<<7;//成员
	public static final int PARAMETER=1<<8;//参数变量
	public static final int UNUSED_9=1<<9;
	public static final int UNUSED_10=1<<10;
	public static final int UNUSED_11=1<<11;
	public static final int UNUSED_12=1<<12;
	public static final int UNUSED_13=1<<13;
	public static final int UNUSED_14=1<<14;
	public static final int KEYWORD_MODIFIER=1<<15;//修饰符关键字
	public static final int KEYWORD_BUILTIN_TYPES=1<<16;//内置类型关键字
	public static final int UNUSED_17=1<<17;
	public static final int UNUSED_18=1<<18;
	public static final int DOCUMENTATION=1<<19;
	public static final int DEFAULT_LIBRARY=1<<20;
	/**
	 * 返回所有非 NONE 修饰符的名称列表，顺序与枚举声明一致。
	 * 用于设置 legend.setTokenModifiers。
	 */
	public static List<String> getModifierNames(){
		Field[] fs=SemanticTokenModifier.class.getDeclaredFields();
		int sf=Modifier.STATIC|Modifier.FINAL;
		// 收集 (bitIndex, name) 对
		List<int[]> bits=new ArrayList<>();
		List<String> names=new ArrayList<>();
		for(Field f: fs){
			int m=f.getModifiers();
			if((m&sf)!=sf) continue;
			String name=f.getName();
			if("NONE".equals(name)) continue;          // NONE = 0，不是位，必须排除
			int value;
			try{
				value=f.getInt(null);
			}catch(IllegalAccessException e){
				continue;
			}
			if(value<=0||Integer.bitCount(value)!=1) continue; // 只接受 2 的幂
			bits.add(new int[]{Integer.numberOfTrailingZeros(value)});
			names.add(name.toLowerCase());
		}
		// 按位索引排序
		Integer[] idx=new Integer[bits.size()];
		for(int i=0;i<idx.length;i++) idx[i]=i;
		java.util.Arrays.sort(idx,Comparator.comparingInt(a->bits.get(a)[0]));
		List<String> out=new ArrayList<>(idx.length);
		for(int i: idx) out.add(names.get(i));
		return out;
	}
}