package yzrilyzr.niuuu.ir.inst;
/**
 * 原子加：old = atomic_fetch_add(mem[addr], delta)
 * <p>
 * B.12：O0 全部 retain/release 用原子指令（ATOMIC_ADD），
 * 避免多线程下引用计数被撕裂。delta 通常为 #1（retain）或 #-1（release）。
 */
public class IRAtomicAdd extends IRInstruction{
	/**
	 * 接收旧值的临时变量（release 用于判断是否减到 0）
	 */
	public final String dest;
	/**
	 * 内存地址（对象指针 + 0 偏移，如 %t5+0）
	 */
	public final String addr;
	/**
	 * 增量（#1 / #-1）
	 */
	public final String delta;
	public IRAtomicAdd(String dest,String addr,String delta){
		this.dest=dest;
		this.addr=addr;
		this.delta=delta;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "atomicAdd "+dest+", mem["+addr+"], "+delta;
	}
}
