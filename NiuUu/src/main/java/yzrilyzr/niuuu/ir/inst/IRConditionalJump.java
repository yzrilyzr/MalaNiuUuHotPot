package yzrilyzr.niuuu.ir.inst;
public class IRConditionalJump extends IRInstruction{
	public final String condition;  // 条件变量
	public final String labelTrue;
	public final String labelFalse; // null 表示没有 else
	// 浮点直接比较跳转（新指令集 JUMP_IF_EQUAL/NOT_EQUAL_FLOAT_64）：
	// cmpOp=FCEQ/FCNE 时不再求值 condition（为 null），直接对 cmpLhs/cmpRhs 做浮点比较，
	// 相等/不等跳转 labelTrue，否则无条件跳 labelFalse（labelFalse 为 null 则落到下一条）。
	public final IRBinaryOp cmpOp;
	public final String cmpLhs;
	public final String cmpRhs;
	public IRConditionalJump(String condition,String labelTrue,String labelFalse){
		this(condition,labelTrue,labelFalse,null,null,null);
	}
	public IRConditionalJump(String condition,String labelTrue,String labelFalse,
							 IRBinaryOp cmpOp,String cmpLhs,String cmpRhs){
		this.condition=condition;
		this.labelTrue=labelTrue;
		this.labelFalse=labelFalse;
		this.cmpOp=cmpOp;
		this.cmpLhs=cmpLhs;
		this.cmpRhs=cmpRhs;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		if(cmpOp!=null){
			if(labelFalse!=null) return "if "+cmpOp+"("+cmpLhs+","+cmpRhs+") goto "+labelTrue+" else "+labelFalse;
			return "if "+cmpOp+"("+cmpLhs+","+cmpRhs+") goto "+labelTrue;
		}
		if(labelFalse!=null) return "if "+condition+" goto "+labelTrue+" else "+labelFalse;
		return "if "+condition+" goto "+labelTrue;
	}
}
