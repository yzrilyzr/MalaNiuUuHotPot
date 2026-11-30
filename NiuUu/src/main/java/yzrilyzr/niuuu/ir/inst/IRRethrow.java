package yzrilyzr.niuuu.ir.inst;
/**
 * 重抛：保留 r0（异常对象）继续向 trap_entry 传播。
 * <p>
 * popFirst=true 时先 POP r0（传播路径 finally 执行前压栈保护原异常，finally 后恢复再重抛；
 * finally 里抛出新异常时 THROW 覆盖 r0，天然实现"新异常抑制原异常"）。
 */
public class IRRethrow extends IRInstruction{
	public final boolean popFirst;
	public IRRethrow(boolean popFirst){
		this.popFirst=popFirst;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "rethrow"+(popFirst?"(pop)":"");
	}
}
