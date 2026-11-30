package yzrilyzr.niuuu.ir.inst;
/**
 * 异常链入栈：try 入口把 {handler 分发入口, sp, fp} 快照压入 TLS 异常链。
 * <p>
 * 按 C++/真实机器模型：运行时异常分发沿"活跃 handler 链"查找，编译器负责维护链。
 */
public class IRExcPush extends IRInstruction{
	public final String handlerLabel;   // catch 分发入口（模块内标签）
	public IRExcPush(String handlerLabel){
		this.handlerLabel=handlerLabel;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "exc_push "+handlerLabel;
	}
}
