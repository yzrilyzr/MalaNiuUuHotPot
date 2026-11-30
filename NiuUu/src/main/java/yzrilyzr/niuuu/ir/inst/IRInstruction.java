package yzrilyzr.niuuu.ir.inst;

/**
 * IR 指令基类。
 * <p>
 * 调试信息支持：每条指令携带其来源源码位置（sourceName + line）。
 * 源码位置由 {@code NiuUuIRCodeBlock.emit} 在指令加入代码块时按「块当前源码位置」打标，
 * 完全显式传递（无 ThreadLocal）——IRGenerator 在语句级设置块的源码位置，该语句期间
 * emit 的所有指令自动带上行号，无需修改散落各处的 new IR... 调用点。
 * <p>
 * 行号最终由 Codegen 配对到函数内 PC，再由 Linker 写成绝对 pcOff 到 .dbg 文件，
 * 供 DebugInfo.findSourceByPC(module,pc) 反查。
 */
public abstract class IRInstruction{
	/**
	 * 来源源文件（相对项目路径，如 core/String.mala）；null 表示编译器合成、无对应源码。
	 */
	public String sourceName=null;
	/**
	 * 来源源码行号（1-based）；-1 表示未知/合成指令。
	 */
	public int line=-1;
	public abstract void accept(IRVisitor visitor);
}
