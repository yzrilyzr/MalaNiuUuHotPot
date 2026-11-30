package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

// ============ 三地址赋值 ============
public class IRAssign extends IRInstruction{
	public final String dest;       // 目标：临时变量名或寄存器名
	public final IRBinaryOp op;     // 操作
	public final String src1;       // 源1
	public final String src2;       // 源2（可以是常量、变量名）
	public final String src3;       // 源3（仅 FMA：src1*src2 + src3）
	public final IRType type;       // 结果类型
	public IRAssign(String dest,IRBinaryOp op,String src1,String src2,IRType type){
		this(dest,op,src1,src2,null,type);
	}
	public IRAssign(String dest,IRBinaryOp op,String src1,String src2,String src3,IRType type){
		this.dest=dest;
		this.op=op;
		this.src1=src1;
		this.src2=src2;
		this.src3=src3;
		this.type=type;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return dest+" = "+src1+" "+op+" "+src2+(src3!=null?" "+src3:"")+" : "+type;
	}
}
