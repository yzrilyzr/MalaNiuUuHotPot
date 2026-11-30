package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

import java.util.List;

// ============ 函数定义 ============
public class IRFunction extends IRInstruction{
	public final String name;
	public final String mangledName;
	//public final List<IRParameter> params;
	public final IRType returnType;
	public final List<IRInstruction> body;
	public IRFunction(String name,String mangledName,IRType returnType,List<IRInstruction> body){
		this.name=name;
		this.mangledName=mangledName;
		this.returnType=returnType;
		this.body=body;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		sb.append("fn ").append(name).append("(");
		sb.append(") : ").append(returnType).append(" {\n");
		for(IRInstruction inst: body){
			sb.append("  ").append(inst).append('\n');
		}
		sb.append("}");
		return sb.toString();
	}
}
