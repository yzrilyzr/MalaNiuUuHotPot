package yzrilyzr.niuuu.ir.inst;
/**
 * 堆内存释放：free(operand)（ARC 引用计数归零后调用）
 */
public class IRFree extends IRInstruction{
	public final String operand;
	public IRFree(String operand){
		this.operand=operand;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "free "+operand;
	}
}
