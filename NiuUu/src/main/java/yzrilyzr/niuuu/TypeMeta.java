package yzrilyzr.niuuu;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 类型元数据（B.16）——ClassMeta / VTable / InterfaceSlot / FieldInfo 的布局常量、命名与生成范围。
 * <p>
 * 全部 8 字节字段，放在 rodata，由链接器统一生成（{@code NiuUuLinker.generateTypeMeta}）。
 * <p>
 * <b>ClassMeta（64 字节，rodata；对象头 +16 指向它）</b>
 * <pre>
 * +0  type_id            u64   类型唯一标识（FNV-1a 63 位，由类型名稳定推导）
 * +8  class_name         string_t*  类名字符串（模块内绝对地址）
 * +16 instance_size      u64   含对象头的完整大小
 * +24 field_count        u64   实例字段个数
 * +32 fields             FieldInfo* 实例字段表（反射 / 序列化）
 * +40 vtable             VTable*    虚方法表（接口方法槽）
 * +48 interfaces         InterfaceSlot* 实现的接口列表（0 项终止）
 * +56 module             VMModule*  生成该元数据的模块（跨模块虚调用切模块用）
 * </pre>
 * <p>
 * 注意：虚拟机加载期重定位只修补 code 段内的值（{@code patch_addr = code_base + reloc.offset}），
 * 不会修补 rodata 内部的指针。而 rodata 段本身就是 VM 内存的一部分（可写），
 * 所以这四个指针字段由 <b>_module_load_ 最前面的自重定位代码</b>写入绝对地址：
 * 指令用 {@code &a:标签} 装载（装载时由 RELOC_RODATA_REF 加上 rodata_base）后回写。
 * 这样做的好处是运行期读元数据不需要任何额外加法（性能最优），代价是加载期写一次 rodata。
 * <p>
 * 在 VM 放弃 code 段消费模块内偏移（{@code CALL_INDIRECT}）的前提下，VTable 槽放的是
 * <b>模块内 code 偏移</b>，不需要任何重定位即可直接 calli。
 * <p>
 * <b>VTable</b>
 * <pre>
 * +0 slot_count   u64
 * +8 slots[]      u64 各槽的模块内 code 偏移（0 = 未实现，调用点判空返回 0）
 * </pre>
 * <b>InterfaceSlot（16 字节，interface_id==0 终止）</b>
 * <pre>
 * +0 interface_id     u64 接口的 type_id
 * +8 vtable_offset    u64 该接口方法在 VTable 中的起始槽位索引（全局统一分配）
 * </pre>
 * <b>FieldInfo（32 字节）</b>
 * <pre>
 * +0  name     string_t*  字段名
 * +8  offset   u64        对象内字节偏移
 * +16 size     u64        字段占用字节数
 * +24 type_id  u64        字段声明类型的 type_id（原生类型为 0）
 * </pre>
 */
public final class TypeMeta{
	// ---------------- ClassMeta ----------------
	public static final int META_SIZE=56;
	public static final int META_TYPE_ID=0;
	public static final int META_CLASS_NAME=8;
	public static final int META_INSTANCE_SIZE=16;
	public static final int META_FIELD_COUNT=24;
	public static final int META_FIELDS=32;
	public static final int META_VTABLE=40;
	public static final int META_INTERFACES=48;
	// ---------------- VTable ----------------
	public static final int VT_SLOT_COUNT=0;
	public static final int VT_SLOTS=8;
	// ---------------- InterfaceSlot ----------------
	public static final int IS_ENTRY_SIZE=16;
	public static final int IS_IFACE_ID=0;
	public static final int IS_VTABLE_OFFSET=8;
	// ---------------- FieldInfo ----------------
	public static final int FI_ENTRY_SIZE=32;
	public static final int FI_NAME=0;
	public static final int FI_OFFSET=8;
	public static final int FI_SIZE=16;
	public static final int FI_TYPE_ID=24;
	private TypeMeta(){
	}
	/**
	 * 类型唯一 id（B.16）：由类型名稳定推导（FNV-1a 64 位去掉符号位）。
	 * <p>
	 * 不能每生成器自增：每个源文件各 new 一个 IR 生成器，自增计数器会让同一类型
	 * 在不同文件里 id 不一致，接口分派 / 反射全错。链接器与 IR 生成器都用这一个实现。
	 */
	public static long typeId(String typeName){
		if(typeName==null) return 0;
		long h=0xcbf29ce484222325L;
		for(int i=0;i<typeName.length();i++){
			h^=typeName.charAt(i);
			h*=0x100000001b3L;
		}
		return h&0x7fffffffffffffffL;
	}
	// ---------------- rodata 常量 / 标签命名 ----------------
	/**
	 * rodata 实体标签（relocation label 与 rodata 常量名统一带 "a:" 前缀）
	 */
	public static String rodataLabel(String constName){return "a:"+constName;}
	/**
	 * ClassMeta blob（对象头 +16 指向它）
	 */
	public static String classMetaName(String typeName){return "cm:"+typeName;}
	/**
	 * VTable blob
	 */
	public static String vtableName(String typeName){return "vt:"+typeName;}
	/**
	 * 释放桩函数名（C-146）：按**对象的实际类型**执行用户析构 + 释放引用型实例字段。
	 *
	 * <p>地址放在该类型 VTable **末尾**的隐藏槽里（位置 = {@code VT_SLOTS + slot_count*8}），
	 * **不计入** {@code slot_count} —— VM 的虚调用只按 slot_count 索引，多出来的这一格
	 * 它对不上任何槽，因此不会破坏既有分派；ARC release 靠它做动态析构派发。
	 */
	public static String releaseStubName(String typeName){return "__rel$"+typeName;}
	/**
	 * InterfaceSlot 数组 blob
	 */
	public static String interfaceSlotName(String typeName){return "is:"+typeName;}
	/**
	 * FieldInfo 数组 blob
	 */
	public static String fieldInfoName(String typeName){return "fi:"+typeName;}
	/**
	 * 类名字符串常量（string_t）
	 */
	public static String classNameConst(String typeName){return "cn:"+typeName;}
	/**
	 * 字段名字符串常量（string_t）
	 */
	public static String fieldNameConst(String typeName,String fieldName){
		return "fn:"+typeName+":"+fieldName;
	}
	/**
	 * 需要生成 ClassMeta 的类型：全部非模板、非 typealias 的类型（类 / 接口 / 结构体 / 枚举），
	 * 按类型名排序保证链接器与 IR 生成器枚举顺序一致。
	 * <p>
	 * 结构体 / 枚举没有对象头，但它们的元数据一样有用（{@code __niuuu_sizeof} / 反射），
	 * 生成成本只是几十字节 rodata。
	 * <p>
	 * 外部依赖类型（{@code fromModule != null} 且非本模块）是否跳过，取决于<b>定义模块是否
	 * 真的生成该类型</b>（malabehavior「模板的字节码谁用就生成到那里 COMDAT」：模板实例化的
	 * 字节码副本生成在使用模块，但元数据归属要看定义模块自己有没有实例化它）：
	 * <ul>
	 *   <li>定义模块的已编译导出类型集（{@code externalTypeNames}）包含它（如 std 也实例化了
	 *       {@code Array<int32>}）→ 元数据主副本在定义模块，本模块跳过，对象头 ClassMeta 引用
	 *       走跨模块 rodata 引用（RELOC_IMPORT_CONSTANT），否则虚调用（{@code std.String.valueOf
	 *       → v.toString()}）在 std 执行时用本模块 VTable 槽偏移（模块内偏移）解释会跳到错误地址。</li>
	 *   <li>定义模块没有它（如 std 不认识 {@code CopyBox}，不可能实例化 {@code Array<CopyBox>}）
	 *       → 本模块生成自己的副本（COMDAT），对象头指向本模块副本；这种情况下不产生跨模块
	 *       import，避免「Failed to resolve import」。</li>
	 * </ul>
	 * {@code Object} 是语言根类型（{@code interface Object<T>} 带模板参数但本体就是类型），
	 * 需要 ClassMeta，模板参数过滤对它豁免。
	 *
	 * @param externalTypeNames 已编译依赖模块的类型名集（模块名 → 类型名集合），可为 null
	 */
	public static List<TypeSymbol> metaTypes(NiuUuSymbolTable symbolTable,
											 java.util.Map<String,java.util.Set<String>> externalTypeNames){
		List<TypeSymbol> list=new ArrayList<>();
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t==null||t.name==null) continue;
			if(!t.templateParams.isEmpty()&&!"HardEncoded55vtt y5r33v6".equals(t.name)) continue;
			if(t.aliasTarget!=null) continue;
			if(isExternallyOwned(t,symbolTable,externalTypeNames)) continue;
			list.add(t);
		}
		list.sort(Comparator.comparing(t->t.name));
		return list;
	}
	/**
	 * 类型是否由外部模块生成（本模块跳过）：fromModule 非空且非本模块，
	 * 且定义模块的导出类型集确实包含该类型（否则本模块要生成 COMDAT 副本）。
	 */
	public static boolean isExternallyOwned(TypeSymbol t,NiuUuSymbolTable symbolTable,
											java.util.Map<String,java.util.Set<String>> externalTypeNames){
		if(t.fromModule==null||t.fromModule.equals(symbolTable.getModuleName())) return false;
		if(externalTypeNames==null) return false;
		java.util.Set<String> names=externalTypeNames.get(t.fromModule);
		return names!=null&&names.contains(t.name);
	}
}
