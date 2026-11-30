package yzrilyzr.niuuu.asm;
/**
 * 汇编结果：可执行模块 + 符号表
 */
public class ASMResult{
	/**
	 * 可执行模块字节（发布用）
	 */
	public final byte[] vmm;
	/**
	 * 符号表字节（开发用，不发布）
	 */
	public final byte[] vsym;
	public ASMResult(byte[] vmm,byte[] vsym){
		this.vmm=vmm;
		this.vsym=vsym;
	}
}