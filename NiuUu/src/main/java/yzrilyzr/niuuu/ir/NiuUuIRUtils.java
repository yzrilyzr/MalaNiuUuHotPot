package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.ir.inst.*;

import java.util.ArrayList;
import java.util.List;

/**
 * IR 指令层公共工具：操作数/地址基址解析、副作用与定义判定。
 * <p>
 * 供 NiuUuIRGenerator（生成期）与 NiuUuIROptimizer（优化 pass）共用，
 * 避免两处重复实现。
 */
public final class NiuUuIRUtils{
	private NiuUuIRUtils(){}
	/**
	 * 取地址操作数里的基址（{@code %t12+28} → {@code %t12}）。
	 * 仅识别临时变量/局部变量/参数（%t / %l_ / %p）；立即数/全局/常量返回 null。
	 */
	public static String baseOfAddr(String addr){
		if(addr==null) return null;
		int plus=addr.indexOf('+');
		String b=plus>0?addr.substring(0,plus):addr;
		return b.startsWith("%t")||b.startsWith("%l_")||b.startsWith("%p")?b:null;
	}
	/**
	 * 指令是否有副作用（DCE 保留依据）。
	 * 只有纯三地址赋值（算术/比较/转换/MOVE/FMA 等）无副作用；其余全部保留
	 * （load/store 可能 trap、call/atomic/free/alloc/跳转/返回是控制流或内存效应）。
	 */
	public static boolean instHasSideEffect(IRInstruction inst){
		return !(inst instanceof IRAssign);
	}
	/**
	 * 指令的"定义"（仅 SSA 临时变量 %tN，单次赋值，反向扫描可靠）。
	 * %l_/%p/@ 等变量/参数/全局可多次赋值且跨块活跃（循环后向边），不做 DCE。
	 */
	public static String instDest(IRInstruction inst){
		if(inst instanceof IRAssign a&&a.dest!=null&&a.dest.startsWith("%t")){
			return a.dest;
		}
		return null;
	}
	/**
	 * 指令的所有操作数（含立即数/标签无关字段；地址类操作数原样返回）
	 */
	public static List<String> instOperands(IRInstruction inst){
		List<String> list=new ArrayList<>();
		if(inst instanceof IRAssign a){
			if(a.src1!=null) list.add(a.src1);
			if(a.src2!=null) list.add(a.src2);
			if(a.src3!=null) list.add(a.src3);
		}
		else if(inst instanceof IRMemoryOp m){
			if(m.address!=null) list.add(m.address);
			if(m.value!=null) list.add(m.value);
			if(m.dest!=null) list.add(m.dest);
		}
		else if(inst instanceof IRCall c){
			list.addAll(c.args);
		}
		else if(inst instanceof IRCallIndirect ci){
			if(ci.func!=null) list.add(ci.func);
			list.addAll(ci.args);
		}
		else{
			if(inst instanceof IRConditionalJump j){
				if(j.condition!=null) list.add(j.condition);
				if(j.cmpLhs!=null) list.add(j.cmpLhs);
				if(j.cmpRhs!=null) list.add(j.cmpRhs);
			}
			else if(inst instanceof IRReturn r){
				if(r.value!=null) list.add(r.value);
			}
			else if(inst instanceof IRFree f){
				if(f.operand!=null) list.add(f.operand);
			}
			else if(inst instanceof IRAtomicAdd aa){
				if(aa.addr!=null) list.add(aa.addr);
				if(aa.delta!=null) list.add(aa.delta);
				if(aa.dest!=null) list.add(aa.dest);
			}
			else if(inst instanceof IRMemCopy mc){
				if(mc.dst!=null) list.add(mc.dst);
				if(mc.src!=null) list.add(mc.src);
				if(mc.size!=null) list.add(mc.size);
			}
			else if(inst instanceof IRMemSet ms){
				if(ms.dst!=null) list.add(ms.dst);
				if(ms.value!=null) list.add(ms.value);
				if(ms.size!=null) list.add(ms.size);
			}
			else if(inst instanceof IRAlloc al){
				if(al.size!=null) list.add(al.size);
			}
			else if(inst instanceof IRAddrOf ao){
				if(ao.dest!=null) list.add(ao.dest);
				if(ao.src!=null) list.add(ao.src);
			}
			else if(inst instanceof IRMoveR0 mr){
				if(mr.slot!=null) list.add(mr.slot);
			}
		}
		return list;
	}
}
