package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

import java.util.List;

/**
 * 间接调用（B.16 接口分派专用）：{@code CALL_INDIRECT rs}。
 * <p>
 * {@code func} 是装载了"模块内 code 偏移"的操作数（VTable 槽的值），虚拟机直接
 * {@code pc = target} 跳过去，因此 <b>不需要任何重定位</b>。
 * 调用约定与 IRCall 相同：实参放 r1..rN，返回值在 r0。
 */
public class IRCallIndirect extends IRInstruction{
	public final String callee;         // 显示用（接口名 / 方法名）
	public final String func;           // 目标函数地址操作数
	public final List<String> args;
	public final String dest;           // 返回值
	public final IRType returnType;
	public IRCallIndirect(String callee,String func,List<String> args,String dest,
						  IRType returnType){
		this.callee=callee;
		this.func=func;
		this.args=args;
		this.dest=dest;
		this.returnType=returnType;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		if(dest!=null) sb.append(dest).append(" = ");
		sb.append("calli ").append(callee).append(" via ").append(func).append("(");
		for(int i=0;i<args.size();i++){
			if(i>0) sb.append(",");
			sb.append(args.get(i));
		}
		sb.append(")");
		return sb.toString();
	}
}
