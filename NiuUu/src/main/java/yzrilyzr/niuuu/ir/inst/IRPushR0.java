package yzrilyzr.niuuu.ir.inst;
/**
 * 将 r0（异常值）压入 VM 栈；用于 cleanup 代码调用 release 前保存异常。
 */
public class IRPushR0 extends IRInstruction{
	public IRPushR0(){}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return "push_r0";}
}
