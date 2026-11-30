package yzrilyzr.niuuu.ir.inst;
// ============ 控制流 ============
public class IRLabel extends IRInstruction{
	public final String name;
	public IRLabel(String name){this.name=name;}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return name+":";}
}
