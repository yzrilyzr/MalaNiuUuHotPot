package yzrilyzr.niuuu.ir.inst;
/**
 * 从 VM 栈恢复 r0（异常值）。
 */
public class IRPopR0 extends IRInstruction{
	public IRPopR0(){}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return "pop_r0";}
}
