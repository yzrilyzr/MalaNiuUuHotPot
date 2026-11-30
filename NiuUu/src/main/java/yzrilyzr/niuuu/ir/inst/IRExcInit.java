package yzrilyzr.niuuu.ir.inst;
/**
 * 模块加载时初始化 TLS 异常链（tls[0]=0，链空）。
 * 必须最先执行一次 —— 否则 TLS 内存未初始化（debug 下 0xcc 填充）会被当成链顶，
 * IRExcPush 读到的 top、trap 段读到的链顶全是垃圾，导致分发崩溃。
 */
public class IRExcInit extends IRInstruction{
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return "exc_init_chain";}
}
