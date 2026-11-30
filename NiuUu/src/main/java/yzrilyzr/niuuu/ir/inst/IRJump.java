package yzrilyzr.niuuu.ir.inst;
public class IRJump extends IRInstruction{
	public final String label;
	public IRJump(String label){this.label=label;}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){return "jump "+label;}
}
