package yzrilyzr.niuuu.ir.inst;
/**
 * 内存块拷贝：memcpy(dst, src, size)（System.arraycopy 平凡类型的快速路径）
 * move=true 时使用 memmove（允许重叠，__niuuu_memory_move）
 */
public class IRMemCopy extends IRInstruction{
	public final String dst;
	public final String src;
	public final String size;
	public final boolean move;
	public IRMemCopy(String dst,String src,String size){
		this(dst,src,size,false);
	}
	public IRMemCopy(String dst,String src,String size,boolean move){
		this.dst=dst;
		this.src=src;
		this.size=size;
		this.move=move;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return (move?"memmove ":"memcpy ")+dst+", "+src+", "+size;
	}
}
