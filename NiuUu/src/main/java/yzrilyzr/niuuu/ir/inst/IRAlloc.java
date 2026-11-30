package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

/**
 * 堆内存分配：dest = allocate(size)
 */
public class IRAlloc extends IRInstruction{
	public final String dest;
	public final String size;   // 大小表达式（立即数或临时变量名）
	public final IRType type;
	public IRAlloc(String dest,String size,IRType type){
		this.dest=dest;
		this.size=size;
		this.type=type;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return dest+" = allocate "+size+" : "+type;
	}
}
