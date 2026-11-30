package yzrilyzr.niuuu.ir.inst;
/**
 * 模块级异常分发入口（trap_entry）：读 TLS 异常链顶，
 * 有活跃 handler 则恢复其现场并跳转，链空则 HALT 退出 dispatch（不抛宿主异常）。
 */
public class IRExcDispatch extends IRInstruction{
	/**
	 * 硬件异常对象化的类型名（AccessViolationException / ArithmeticException）；类型不存在时为 null。
	 */
	public String avTypeName;
	public String divTypeName;
	public IRExcDispatch(){
	}
	public IRExcDispatch(String av,String div){
		this.avTypeName=av;
		this.divTypeName=div;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "exc_dispatch";
	}
}
