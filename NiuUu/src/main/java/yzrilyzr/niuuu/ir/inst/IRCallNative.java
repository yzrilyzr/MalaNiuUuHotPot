package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

import java.util.List;

/**
 * native 函数调用（继承 IRCall 以便统一处理参数搬移）
 */
public class IRCallNative extends IRCall{
	public IRCallNative(String callee,String mangledName,List<String> args,String dest,IRType returnType){
		super(callee,mangledName,args,dest,returnType);
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		if(dest!=null) sb.append(dest).append(" = ");
		sb.append("call_native ").append(callee).append("(");
		for(int i=0;i<args.size();i++){
			if(i>0) sb.append(",");
			sb.append(args.get(i));
		}
		sb.append(")");
		return sb.toString();
	}
}
