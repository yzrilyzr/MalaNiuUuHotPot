package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.ir.inst.IRInstruction;
import yzrilyzr.niuuu.ir.inst.IRMemoryOp;
import yzrilyzr.niuuu.symbol.FieldSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.ArrayList;
import java.util.List;

/**
 * B.16：类型元数据的 <b>加载期自重定位</b> 代码生成。
 * <p>
 * 虚拟机的重定位只修补 code 段里的值（{@code patch_addr = code_base + reloc.offset}，
 * 见 HotPotVM::applyRelocations），rodata 内部的指针不会被修补。而 rodata 段本身就在
 * VM 内存里（且可写），所以这里的做法是：
 * <pre>
 *   在 _module_load_ 最前面，把 "&a:cm:T" 的绝对地址当作基址，
 *   把 "&a:cn:T" / "&a:fi:T" / "&a:vt:T" / "&a:is:T" 的绝对地址写进 ClassMeta/FieldInfo 的指针字段。
 * </pre>
 * 装载 {@code &a:标签} 时由 {@code RELOC_RODATA_REF} 自动加上 rodata_base 得到绝对地址，
 * 于是运行期读元数据不需要任何额外加法（性能最优），代价只是加载期写一遍 rodata。
 * <p>
 * 这些 STORE 直接用"立即地址 + 偏移"作地址操作数（{@code &a:cm:T+8}），
 * 不占用任何临时变量/栈槽：代码生成器会为每个立即地址分配 scratch 寄存器。
 */
public final class ClassMetaInit{
	private ClassMetaInit(){
	}
	/**
	 * 生成自重定位指令序列（顺序与 {@code NiuUuLinker.generateTypeMeta} 的枚举一致）。
	 *
	 * @param externalTypeNames 已编译依赖模块的类型名集（模块名 → 类型名集合），
	 *                          null 表示无依赖（单模块编译）
	 */
	public static List<IRInstruction> build(NiuUuSymbolTable symbolTable,
											java.util.Map<String,java.util.Set<String>> externalTypeNames){
		List<IRInstruction> out=new ArrayList<>();
		for(TypeSymbol t: TypeMeta.metaTypes(symbolTable,externalTypeNames)){
			String cm=TypeMeta.classMetaName(t.runtimeName());
			out.add(store(cm+"+"+TypeMeta.META_CLASS_NAME,TypeMeta.classNameConst(t.runtimeName())));
			out.add(store(cm+"+"+TypeMeta.META_VTABLE,TypeMeta.vtableName(t.runtimeName())));
			out.add(store(cm+"+"+TypeMeta.META_INTERFACES,TypeMeta.interfaceSlotName(t.runtimeName())));
			// 字段表：没有实例字段时链接器不生成 fi: 表，这里也不能引用
			List<FieldSymbol> fields=new ArrayList<>(t.fields.values());
			if(!fields.isEmpty()){
				String fi=TypeMeta.fieldInfoName(t.runtimeName());
				out.add(store(cm+"+"+TypeMeta.META_FIELDS,fi));
				for(int i=0;i<fields.size();i++){
					out.add(store(fi+"+"+(i*TypeMeta.FI_ENTRY_SIZE+TypeMeta.FI_NAME),
								  TypeMeta.fieldNameConst(t.runtimeName(),fields.get(i).name)));
				}
			}
		}
		return out;
	}
	private static IRInstruction store(String address,String value){
		// 地址与值都是 rodata 实体的绝对地址：装载时 RELOC_RODATA_REF 自动 +rodata_base。
		return new IRMemoryOp(IRMemoryOp.MemoryOp.STORE,"&a:"+address,"&a:"+value,
							  IRType.I64);
	}
}
