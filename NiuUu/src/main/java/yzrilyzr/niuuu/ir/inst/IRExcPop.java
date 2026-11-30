package yzrilyzr.niuuu.ir.inst;
/**
 * 异常链出栈：try 正常完成 / catch 匹配后 / 传播前弹出当前层。
 */
public class IRExcPop extends IRInstruction{
	public IRExcPop(){
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "exc_pop";
	}
}
