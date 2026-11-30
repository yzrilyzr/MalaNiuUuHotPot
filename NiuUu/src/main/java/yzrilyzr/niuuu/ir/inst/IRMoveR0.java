package yzrilyzr.niuuu.ir.inst;
/**
 * r0（异常值）与帧内槽之间的一次原子搬运。
 *
 * <p>为什么需要它：trap 分发把异常对象放进 r0 之后，cleanup / finally 里会调用
 * {@code __rel$obj} 等普通函数 —— 这些调用会把 r0（返回值寄存器）覆盖掉，
 * 于是随后的 catch 匹配读到的是垃圾指针（{@code [r0+16]} 取 ClassMeta 直接 fault，
 * 表现为跨模块/带局部变量的 throw 静默 halt）。
 *
 * <p>为什么不用 {@link IRPushR0}/{@link IRPopR0}：PUSH 会改 sp，而 cleanup 里
 * 访问局部槽全部是 sp 相对偏移，压栈会让每个槽偏移 8 字节。
 */
public class IRMoveR0 extends IRInstruction{
	/**
	 * 帧内槽操作数（{@code %l_xxx}）。
	 */
	public final String slot;
	/**
	 * true：槽 → r0；false：r0 → 槽。
	 */
	public final boolean toR0;
	public IRMoveR0(String slot,boolean toR0){
		this.slot=slot;
		this.toR0=toR0;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return toR0?("r0 <- "+slot):(slot+" <- r0");}
}
