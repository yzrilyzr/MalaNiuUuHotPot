package yzrilyzr.niuuu.ir.inst;
public class IRReturn extends IRInstruction{
	public final String value;
	public IRReturn(String value){this.value=value;}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return "return "+value;}
}
