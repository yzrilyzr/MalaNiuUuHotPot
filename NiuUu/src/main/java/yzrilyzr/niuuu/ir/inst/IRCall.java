package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

import java.util.List;

// ============ 函数 ============
public class IRCall extends IRInstruction{
	public final String callee;         // 被调用函数名
	public final String mangledName;    // mangled 名
	public final List<String> args;
	public final String dest;           // 返回值
	public final IRType returnType;
	/**
	 * 跨模块调用：非 null 表示调用外部模块函数（CALL_OVER_MODULE）。
	 * 此时 mangledName 填导入符号名（= 目标模块导出表的符号名），
	 * callee 显示名用 "module::symbol"。
	 */
	public final String moduleName;
	public IRCall(String callee,String mangledName,List<String> args,String dest,IRType returnType){
		this(callee,mangledName,args,dest,returnType,null);
	}
	public IRCall(String callee,String mangledName,List<String> args,String dest,IRType returnType,
				  String moduleName){
		this.callee=callee;
		this.mangledName=mangledName;
		this.args=args;
		this.dest=dest;
		this.returnType=returnType;
		this.moduleName=moduleName;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		if(dest!=null) sb.append(dest).append(" = ");
		sb.append("call ").append(callee).append("(");
		for(int i=0;i<args.size();i++){
			if(i>0) sb.append(",");
			sb.append(args.get(i));
		}
		sb.append(")");
		if(moduleName!=null) sb.append(" [module=").append(moduleName).append("]");
		return sb.toString();
	}
}
