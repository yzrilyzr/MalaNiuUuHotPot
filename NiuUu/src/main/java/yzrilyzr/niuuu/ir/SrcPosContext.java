package yzrilyzr.niuuu.ir;

/**
 * 源码位置上下文（显式传递，无 ThreadLocal）。
 * <p>
 * 一个 IRGenerator 实例持有唯一一个 context，它创建的所有 NiuUuIRCodeBlock 共享它。
 * IRGenerator 在语句级设置当前位置（emitToCodeBlock），该语句期间 emit 到**任意** block
 * 的指令都会被打上位置——包括模板实例切换到的另一个 block。这替代了原先靠
 * IRInstruction 的 ThreadLocal 栈隐式传递位置的方案。
 */
public final class SrcPosContext{
	public String sourceName=null;
	public int line=-1;
	/** 设置当前位置，返回旧值供嵌套语句恢复。 */
	public String[] set(String sourceName,int line){
		String[] old={this.sourceName,Integer.toString(this.line)};
		this.sourceName=sourceName;
		this.line=line;
		return old;
	}
	public void restore(String[] old){
		if(old==null||old.length<2) return;
		this.sourceName=old[0];
		try{this.line=Integer.parseInt(old[1]);}catch(Exception e){this.line=-1;}
	}
}
