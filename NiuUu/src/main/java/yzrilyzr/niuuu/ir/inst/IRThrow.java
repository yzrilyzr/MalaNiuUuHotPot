package yzrilyzr.niuuu.ir.inst;
/**
 * 抛出异常：THROW rd, rs（rd 为临时占位，携带异常对象）。
 * <p>
 * 当前实现为最小可用：把异常对象放进寄存器后跳到模块 trap_entry；
 * trap_entry 未设置（=0）时直接结束执行。异常捕获（try/catch）后续完善。
 */
public class IRThrow extends IRInstruction{
	public final String value;
	public IRThrow(String value){
		this.value=value;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "throw "+value;
	}
}
