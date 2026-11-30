package yzrilyzr.niuuu.ir.inst;
/**
 * 内存块填充：memset(dst, value, size)（VM_MEMORY_SET）。
 * <p>
 * value 只用低 8 位（与 C {@code memset} 一致）；用于 {@code newraw T[n]} 的零初始化、
 * {@code __niuuu_memory_set(addr, value, len)} 内建。
 */
public class IRMemSet extends IRInstruction{
	public final String dst;
	public final String value;
	public final String size;
	public IRMemSet(String dst,String value,String size){
		this.dst=dst;
		this.value=value;
		this.size=size;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "memset "+dst+", "+value+", "+size;
	}
}
