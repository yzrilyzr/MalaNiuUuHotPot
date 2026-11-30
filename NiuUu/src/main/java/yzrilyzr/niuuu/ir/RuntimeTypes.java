package yzrilyzr.niuuu.ir;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * **运行期（标准库）类型名映射表** —— IR 阶段引用标准库名字的**唯一**出口。
 * <p>
 * 架构红线（见 {@code howtodo.md}「架构红线」）：去糖必须发生在 AST Lowering，IR 只认内建名
 * （{@code __niuuu_*}）、字面量、标量运算、内存读写、调用、跳转。IR 不得在业务逻辑里写
 * {@code if ("String".equals(x))} 这种标准库类名判断。
 * <p>
 * 但有两种情况 IR 无法完全避开标准库名字，规则允许「用映射表避免写死」：
 * <ol>
 *   <li><b>字面量的运行期表示</b>：字符串字面量的语言语义就是
 *       {@code new String(rodata, StringEncoding.UTF8)}（malabehavior「字符串」），
 *       因此 IR 把 {@code "abc"} 物化成对象时必然要引用构造它的类型。这里只做**查表**，
 *       不做任何 {@code if (是某种特殊类)} 的分支判断。</li>
 *   <li><b>装箱表的类型名</b>：{@code int32 → Integer} 是语言规定的装箱映射（A1.6），
 *       本质就是一张表，这里集中成 {@link #BOX_OF} / {@link #UNBOX_OF}。</li>
 * </ol>
 * 新增条目必须在此注明「为什么不能在 Lowering 阶段消掉」，否则不允许加。
 * <p>
 * 标准库**行为**（方法体、运算符重载、容器算法）一律不进本表：那属于 Lowering 展开成普通调用。
 */
public final class RuntimeTypes{
	/* ------------------------------------------------------------------
	 * 以下条目是「硬件故障对象化」用的运行期异常类型（A5），
	 * 由 VM 的故障码静态映射而来，没有对应的源码 AST，因此 Lowering 无从展开。
	 * ------------------------------------------------------------------ */
	/**
	 * 除零等算术故障对应的运行期类型。
	 */
	public static final String ARITHMETIC_EXCEPTION="ArithmeticException";
	/**
	 * 空指针 / 越界等访存故障对应的运行期类型。
	 */
	public static final String ACCESS_VIOLATION_EXCEPTION="AccessViolationException";
	/**
	 * 装箱表：原始类型 → 装箱类名（malabehavior A1.6）。
	 */
	private static final Map<String,String> BOX_OF;
	/**
	 * 拆箱表：装箱类名 → 原始类型。
	 */
	private static final Map<String,String> UNBOX_OF;
	static{
		Map<String,String> box=new HashMap<>();
		box.put("int8","Byte");
		box.put("uint8","Byte");
		box.put("int16","Short");
		box.put("uint16","Short");
		box.put("int32","Integer");
		box.put("uint32","Integer");
		box.put("int64","Long");
		box.put("uint64","Long");
		box.put("float32","Float");
		box.put("float64","Double");
		box.put("bool","Boolean");
		BOX_OF=Collections.unmodifiableMap(box);
		Map<String,String> unbox=new HashMap<>();
		for(Map.Entry<String,String> e: box.entrySet()){
			// 同一个装箱类可能对应多个原始类型别名（int8/uint8 → Byte），
			// 拆箱取"第一个登记"的规范化类型即可（int8 与 uint8 宽度相同）。
			unbox.putIfAbsent(e.getValue(),e.getKey());
		}
		// Character 没有对应的"无符号 16 位字节"原始类型名，语言上按 int16 处理（B.13）
		unbox.put("Character","int16");
		UNBOX_OF=Collections.unmodifiableMap(unbox);
	}
	private RuntimeTypes(){
	}
	/**
	 * 原始类型 → 装箱类名；不是可装箱的原始类型时返回 null。
	 */
	public static String boxedTypeOf(String primitive){
		if(primitive==null) return null;
		return BOX_OF.get(yzrilyzr.mala.CodeUtil.normalizeTypeName(primitive));
	}
	/**
	 * 装箱类名 → 原始类型；不是装箱类型时返回 null。
	 */
	public static String unboxedTypeOf(String boxed){
		if(boxed==null) return null;
		return UNBOX_OF.get(yzrilyzr.mala.CodeUtil.normalizeTypeName(boxed));
	}
}
