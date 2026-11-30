package yzrilyzr.niuuu.codegen;
import yzrilyzr.hotpot.VMI;
import yzrilyzr.hotpot.module.RelocationEntry;
import yzrilyzr.hotpot.module.info.RelocationInfo;
import yzrilyzr.niuuu.ir.IRType;
import yzrilyzr.niuuu.ir.NiuUuIRCodeBlock;
import yzrilyzr.niuuu.ir.NiuUuIRGenerator;
import yzrilyzr.niuuu.ir.inst.*;
import yzrilyzr.niuuu.linker.NiuUuObjectFile;
import yzrilyzr.niuuu.project.MalaProjectCompiler;

import java.io.ByteArrayOutputStream;
import java.util.*;

/**
 * IR → 目标文件（VMI 字节码 + 重定位表）
 * <p>
 * 操作数约定：
 * - %tN   → 物理寄存器 16+N（避开 r0 返回值、r1.. 参数 ABI）
 * - %pN   → 物理寄存器 1+N（函数参数）
 * - %l_x  → 栈帧槽位（LOAD/STORE_TO_STACK_POINTER）
 * - #imm  → 立即数（16 位内有 *_IMM 变体，否则装载到 scratch 寄存器）
 * - @global → rw 段全局变量地址（LOAD_IMM_64_TO_REG + RELOC_RWDATA_REF）
 * - "str"  → rodata 字符串常量（RELOC_RODATA_REF）
 * <p>
 * 字节序：全部大端。
 */
public class NiuUuObjectGenerator implements NiuUuCodeGenerator{
	/**
	 * VM 的 {@code BaseId::BASE_FRAME}：当前帧基址（stack_base + fp 的 vm_mem 偏移，
	 * 贴近真机 lea rax,[rbp]；fp 指向 ENTER 压的旧 fp 槽）
	 */
	private static final int BASE_FRAME_ID=5;
	// ============================================================
	// 异常机制（TLS 链 + trap 分发）
	// ============================================================
	private static final java.util.concurrent.atomic.AtomicInteger EXC_SEQ=
			new java.util.concurrent.atomic.AtomicInteger();
	private static final long HW_MARKER=1L<<63;
	private static final long HW_AV=0xC0000005L;
	private static final long HW_DIV0=0xC0000094L;
	// Language-independent control registers (see VMControlRegisters.h).
	private static final int TRAP_CAUSE=0;
	private static final int TRAP_VALUE=1;
	private static final int TRAP_PROGRAM_COUNTER=2;
	private static final int LANGUAGE_SCRATCH=5;
	private static final long TRAP_STATUS_IN_UNWIND=1L<<4;
	private static final int TRAP_CAUSE_SOFTWARE_EXCEPTION=16;
	private static final int TRAP_CAUSE_SOFTWARE_RERAISE=17;
	/**
	 * TLS 异常链布局（编译器约定，tls 区域首 4096 字节内）：
	 * <pre>
	 * tls+0            top（u64）
	 * tls+8+i*24       {handler_pc(u64), sp(u64), fp(u64)}
	 * </pre>
	 * 模块概念已删：链帧不再存 module 字段（CONTEXT_RESTORE 直接用绝对 pc，无模块切换）。
	 * handler_pc 由 RELOC_LABEL size8 在加载期绝对化（绝对偏移）。
	 */
	private static final int EXC_TLS_OFF=0;
	private static final int EXC_CHAIN_BASE=8;
	private static final int EXC_FRAME_SIZE=24;
	private final MalaProjectCompiler compiler;
	private int scratchIdx;
	/**
	 * 线性扫描结果：%tN → 物理寄存器（r16..r27，caller-saved 临时寄存器池）
	 */
	private Map<String,Integer> tempRegs=new HashMap<>();
	/**
	 * 活跃区间跨调用（或被挤出寄存器池）的临时变量 → 溢出到栈槽（callee-saved）
	 */
	private Set<String> spilledTemps=new HashSet<>();
	/**
	 * 帧内 struct（A2.14 栈布局）：名字 → 帧内字节偏移。
	 * <p>
	 * 约定：{@code IRAlloc} 的目标不是 {@code %tN} 临时寄存器，而是 {@code %l_*}/{@code %s*}
	 * 这类「槽名」时，表示**在栈帧里就地存放**一个 struct 值（不 malloc）：
	 * <ul>
	 *   <li>{@code regOf(名字)} 不再是「从槽加载指针」，而是算地址
	 *       （{@code LOAD_MEM_BASE BASE_FRAME} + {@code LOAD_EFFECTIVE_ADDRESS}）；</li>
	 *   <li>大小由 {@code IRAlloc.size} 给出（{@code #size}），偏移按 8 字节对齐；</li>
	 *   <li>{@code IRFree} 对帧内 struct 是空操作（随函数返回自动回收）。</li>
	 * </ul>
	 */
	private Map<String,Integer> frameStructs=new HashMap<>();
	/**
	 * 帧内 struct 的字节大小（名字 → size），由 {@code IRAlloc} 预扫描得到
	 */
	private Map<String,Integer> frameStructSizes=new HashMap<>();
	/**
	 * 当前函数的帧大小（ENTER 的立即数）。ENTER 后 sp=fp-frameSize，
	 * 局部/struct 槽在 fp 之下（带符号 LEA 偏移 off-frameSize）。
	 */
	private int frameSize=0;
	// ============================================================
	// 入口：两遍编码
	// ============================================================
	// 当前正在生成的函数（供栈槽缺失时报错带上下文）
	private NiuUuIRCodeBlock curFunc;
	// ============================================================
	// 线性扫描寄存器分配（临时变量）
	// ============================================================
	public NiuUuObjectGenerator(MalaProjectCompiler compiler){
		this.compiler=compiler;
	}
	private static int alignFrameSize(int size){
		return (size+7)&~7;
	}
	@Override
	public NiuUuObjectFile generate(NiuUuIRCodeBlock func){
		curFunc=func;
		NiuUuObjectFile objFile=new NiuUuObjectFile();
		objFile.functionName=func.functionName;
		scratchIdx=0;
		// 线性扫描分配临时变量寄存器（跨调用存活的 → 溢出到栈槽，
		// 短命的 → r16..r27 caller-saved 池，跨调用安全）
		tempRegs=new HashMap<>();
		spilledTemps=new HashSet<>();
		allocateTemps(func);
		// 帧内 struct 预扫描：IRAlloc 的目标不是 %tN（临时寄存器）而是槽名 → 帧内就地存放
		frameStructSizes=new HashMap<>();
		for(IRInstruction inst: func.irInstructions){
			if(inst instanceof IRAlloc a&&!a.dest.startsWith("%t")){
				frameStructSizes.put(a.dest,alignFrameSize(parseAllocSize(a.size)));
			}
		}
		// 局部变量 + 参数 + 溢出临时变量 → 栈槽位偏移（参数跨调用易失，必须存槽）；
		// 帧内 struct 按自己的字节大小占连续空间（8 字节对齐）
		frameStructs=new HashMap<>();
		Map<String,Integer> localSlots=new HashMap<>();
		int slotOff=0;
		for(IRInstruction inst: func.irInstructions){
			for(String op: collectOperands(inst)){
				// 剥掉 +偏移 后缀，只存基名（如 %p0+32 → %p0）
				String base=op;
				int plus=base.indexOf('+');
				if(plus>0) base=base.substring(0,plus);
				Integer structSize=frameStructSizes.get(base);
				if(structSize!=null){
					if(!frameStructs.containsKey(base)){
						frameStructs.put(base,slotOff);
						slotOff+=structSize;
					}
					continue;
				}
				// 局部变量/参数 → 槽；跨调用（溢出）临时变量也进槽
				if(!localSlots.containsKey(base)&&
				   (base.startsWith("%l_")||base.startsWith("%p")||isSpilledTemp(base))){
					localSlots.put(base,slotOff);
					slotOff+=8;
				}
			}
		}
		frameSize=slotOff;
		// 调试信息：帧槽偏移与源码声明类型回填到 ObjectFile，链接期写 .dbg 的 V 表。
		objFile.localSlots.putAll(localSlots);
		objFile.localTypes.putAll(func.localTypes);
		// ---------- 第一遍：收集标签偏移 ----------
		CountingSink counter=new CountingSink();
		emitPrologue(counter,frameSize,localSlots);
		for(int ix=0;ix<func.irInstructions.size();ix++){
			IRInstruction inst=func.irInstructions.get(ix);
			if(inst instanceof IRLabel){
				objFile.labels.put(((IRLabel)inst).name,counter.size);
				continue;
			}
			// 调试信息：记录本条指令发射前的函数内 PC 与其源码行号。
			// 该 PC 到下一条件 PC 之间的字节码都归属此行（区间语义）。
			if(inst.line>=0){
				objFile.lineMap.add(new NiuUuObjectFile.LineEntry(counter.size,inst.line,inst.sourceName));
				if(objFile.sourceName==null&&inst.sourceName!=null) objFile.sourceName=inst.sourceName;
			}
			scratchIdx=0;   // scratch 活跃区间=单条指令，逐指令重置
			IRInstruction next=ix+1<func.irInstructions.size()?func.irInstructions.get(ix+1):null;
			emitInst(inst,objFile,counter,localSlots,next);
		}
		// 收尾哨兵：函数末尾 PC → -1，标记最后一条行号区间的结束
		if(!objFile.lineMap.isEmpty()) objFile.lineMap.add(new NiuUuObjectFile.LineEntry(counter.size,-1,null));
		// ---------- 第二遍：编码 ----------
		objFile.relocations.clear();   // 第一遍只计大小，重定位在第二遍统一收集
		ByteSink out=new ByteSink();
		emitPrologue(out,frameSize,localSlots);
		for(int ix=0;ix<func.irInstructions.size();ix++){
			IRInstruction inst=func.irInstructions.get(ix);
			if(inst instanceof IRLabel) continue;
			scratchIdx=0;   // scratch 活跃区间=单条指令，逐指令重置
			IRInstruction next=ix+1<func.irInstructions.size()?func.irInstructions.get(ix+1):null;
			emitInst(inst,objFile,out,localSlots,next);
		}
		objFile.code=out.toByteArray();
		return objFile;
	}
	private void emitPrologue(Sink out,int frameSize,Map<String,Integer> localSlots){
		out.u8(opcodeByte(VMI.ENTER));
		out.s16(frameSize);
		// 参数寄存器在调用约定中是易失的：入口处保存到栈槽，引用参数时从槽加载
		for(Map.Entry<String,Integer> e: localSlots.entrySet()){
			if(e.getKey().startsWith("%p")){
				out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
				out.s16(e.getValue());
				out.u8(paramReg(e.getKey()));
			}
		}
	}
	// ============================================================
	// 操作数收集（找局部变量）
	// ============================================================
	private List<String> collectOperands(IRInstruction inst){
		List<String> list=new ArrayList<>();
		if(inst instanceof IRAssign a){
			list.add(a.dest);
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
			if(c.dest!=null) list.add(c.dest);
			list.addAll(c.args);
		}
		else if(inst instanceof IRCallIndirect ci){
			if(ci.dest!=null) list.add(ci.dest);
			if(ci.func!=null) list.add(ci.func);
			list.addAll(ci.args);
		}
		else{
			if(inst instanceof IRConditionalJump j){
				// 浮点直接比较跳转版（cmpOp 模式）：condition 为 null，操作数是 cmpLhs/cmpRhs
				if(j.condition!=null) list.add(j.condition);
				if(j.cmpLhs!=null) list.add(j.cmpLhs);
				if(j.cmpRhs!=null) list.add(j.cmpRhs);
			}
			else if(inst instanceof IRReturn r){
				if(r.value!=null) list.add(r.value);
			}
			else if(inst instanceof IRAlloc a){
				list.add(a.dest);
				list.add(a.size);
			}
			else if(inst instanceof IRFree f){
				list.add(f.operand);
			}
			else if(inst instanceof IRMemCopy m){
				list.add(m.dst);
				list.add(m.src);
				list.add(m.size);
			}
			else if(inst instanceof IRMemSet m){
				list.add(m.dst);
				list.add(m.value);
				list.add(m.size);
			}
			else if(inst instanceof IRAtomicAdd a){
				list.add(a.dest);
				list.add(a.addr);
				list.add(a.delta);
			}
			else if(inst instanceof IRThrow t){
				if(t.value!=null) list.add(t.value);
			}
			else if(inst instanceof IRMoveR0 mr){
				list.add(mr.slot);
			}
			else if(inst instanceof IRExcHandler eh){
				for(IRExcHandler.CatchInfo ci: eh.catches){
					if(ci.varOperand!=null) list.add(ci.varOperand);
					// C-149：catch(e: int) 的原始 r0（装箱对象）另存槽也要占帧位
					if(ci.rawOperand!=null) list.add(ci.rawOperand);
				}
			}
			else if(inst instanceof IRAddrOf ao){
				list.add(ao.dest);
				list.add(ao.src);
			}
		}
		return list;
	}
	// ============================================================
	// 指令编码
	// ============================================================
	private void emitInst(IRInstruction inst,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots,
						  IRInstruction nextInst){
		if(inst instanceof IRAssign a){
			emitAssign(a,obj,out,localSlots);
		}
		else if(inst instanceof IRMemoryOp m){
			emitMemoryOp(m,obj,out,localSlots);
		}
		else if(inst instanceof IRCallNative cn){
			emitCall(cn,obj,out,localSlots,true);
		}
		else if(inst instanceof IRCall c){
			emitCall(c,obj,out,localSlots,false);
		}
		else if(inst instanceof IRCallIndirect ci){
			emitCallIndirect(ci,obj,out,localSlots);
		}
		else if(inst instanceof IRConditionalJump j){
			// ★ 2026-11-04：labelTrue 的标签紧跟本指令时，真路径直接 fall-through，
			// 省略多余的无条件 JUMP（emitIf 的 then 块紧跟在条件跳转后，fib 每层省 1 条）。
			// 仅当存在假分支跳转（labelFalse!=null）时省略才语义安全。
			boolean trueFollows=j.labelFalse!=null
								&&nextInst instanceof IRLabel lb&&j.labelTrue.equals(lb.name);
			emitCondJump(j,obj,out,localSlots,trueFollows);
		}
		else if(inst instanceof IRJump j){
			emitJump(j,obj,out);
		}
		else if(inst instanceof IRReturn r){
			emitReturn(r,obj,out,localSlots);
		}
		else if(inst instanceof IRAlloc al){
			emitAlloc(al,obj,out,localSlots);
		}
		else if(inst instanceof IRFree fr){
			emitFree(fr,obj,out,localSlots);
		}
		else if(inst instanceof IRMemCopy mc){
			int d=regOf(mc.dst,obj,out,localSlots);
			int s=regOf(mc.src,obj,out,localSlots);
			int n=regOf(mc.size,obj,out,localSlots);
			out.u8(opcodeByte(mc.move?VMI.VM_MEMORY_MOVE:VMI.VM_MEMORY_COPY));
			out.u8(d);
			out.u8(s);
			out.u8(n);
		}
		else if(inst instanceof IRMemSet ms){
			int d=regOf(ms.dst,obj,out,localSlots);
			int v=regOf(ms.value,obj,out,localSlots);
			int n=regOf(ms.size,obj,out,localSlots);
			// VM_MEMORY_SET：rd=dst, rs=填充值（低 8 位）, rt=字节长度
			out.u8(opcodeByte(VMI.VM_MEMORY_SET));
			out.u8(d);
			out.u8(v);
			out.u8(n);
		}
		else if(inst instanceof IRAtomicAdd aa){
			emitAtomicAdd(aa,obj,out,localSlots);
		}
		else if(inst instanceof IRAddrOf ao){
			emitAddrOf(ao,obj,out,localSlots);
		}
		else if(inst instanceof IRThrow th){
			int v=regOf(th.value,obj,out,localSlots);
			out.u8(opcodeByte(VMI.RAISE_SOFTWARE_EXCEPTION));
			out.u8(v);
			out.u16(TRAP_CAUSE_SOFTWARE_EXCEPTION);
		}
		else if(inst instanceof IRExcPush ep){
			emitExcPush(ep,obj,out);
		}
		else if(inst instanceof IRExcInit ei){
			emitExcInit(out);
		}
		else if(inst instanceof IRExcPop ep){
			emitExcPop(out);
		}
		else if(inst instanceof IRExcDispatch ed){
			emitExcDispatch(ed,obj,out);
		}
		else if(inst instanceof IRExcHandler eh){
			emitExcHandler(eh,obj,out,localSlots);
		}
		else if(inst instanceof IRRethrow rr){
			emitRethrow(rr,out);
		}
		else if(inst instanceof IRMoveR0 mr){
			// 槽 ← r0 / r0 ← 槽：走 sp 相对槽存取，不动 sp（不能换成 PUSH/POP，
			// 否则 cleanup 里所有 %l_* 槽偏移整体错 8 字节）。
			int off=localSlots.get(mr.slot);
			if(mr.toR0){
				out.u8(opcodeByte(VMI.LOAD_FROM_STACK_POINTER));
				out.u8(0);
				out.s16(off);
			}
			else{
				out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
				out.s16(off);
				out.u8(0);
			}
		}
		else if(inst instanceof IRPushR0){
			out.u8(opcodeByte(VMI.PUSH));
			out.u8(0);
		}
		else if(inst instanceof IRPopR0){
			out.u8(opcodeByte(VMI.POP));
			out.u8(0);
		}
		else{
			throw new RuntimeException("代码生成器不支持的 IR 指令: "+inst.getClass().getSimpleName());
		}
	}
	/**
	 * free(operand)：VM_MEM_FREE 会把该寄存器置 0
	 */
	private void emitFree(IRFree fr,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		// 帧内 struct 随函数返回自动回收（没有堆块可 free）
		if(isFrameStruct(fr.operand)) return;
		int r=regOf(fr.operand,obj,out,localSlots);
		out.u8(opcodeByte(VMI.VM_MEM_FREE));
		out.u8(r);
	}
	/**
	 * 原子加：old = atomic_fetch_add(mem[addr], delta)（B.12 retain/release 用）
	 */
	private void emitAtomicAdd(IRAtomicAdd a,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		// ATOMIC_ADD rd, rs_addr, rs_delta
		boolean spill=isSpilledTemp(a.dest);
		int dest=spill?scratchReg():regOf(a.dest,obj,out,localSlots);
		Addr addr=parseAddr(a.addr,obj,out,localSlots);
		int base=addr.base;
		// ATOMIC_ADD 的操作数是 (REGISTER,REGISTER,REGISTER)，**没有偏移字段**：
		// `atomic_add [obj+8]` 这类非零偏移必须先 `add_int_imm r_addr, obj, 8` 把地址算出来，
		// 否则偏移被静默丢弃 → 原子操作作用到 [obj+0]（实测弱引用的 +8 全加到 strong_ref 上，
		// `c = null` 后 alive() 仍然 true、WeakRef.get() 仍返回对象）。
		if(addr.offset!=0){
			int addrReg=scratchReg();
			out.u8(opcodeByte(VMI.ADD_INT_IMM));
			out.u8(addrReg);
			out.u8(base);
			out.s16(addr.offset);
			base=addrReg;
		}
		int delta=regOf(a.delta,obj,out,localSlots);
		out.u8(opcodeByte(VMI.ATOMIC_ADD));
		out.u8(dest);
		out.u8(base);
		out.u8(delta);
		storeToSlotIfSpilled(a.dest,dest,out,localSlots);
	}
	// ============================================================
	// 寄存器 / 操作数
	// ============================================================
	private int scratchReg(){
		// VM 寄存器文件只有 28 个（r0-r27），原 63-i 会越界写坏 execCode 栈帧。
		// 改为低寄存器区 r15..r1：参数已入栈槽、调用点只写 r1..rN 目标，
		// r16+ 留给临时变量，互不冲突。
		int reg=15-scratchIdx++;
		if(reg<1){
			throw new RuntimeException("物理寄存器不足（scratch 耗尽）");
		}
		return reg;
	}
	/**
	 * 溢出到栈槽的临时变量（跨调用存活 或 寄存器池挤爆）
	 */
	private boolean isSpilledTemp(String op){
		return spilledTemps.contains(op);
	}
	/**
	 * 溢出的临时变量 → 存回栈槽
	 */
	private void storeToSlotIfSpilled(String dest,int reg,Sink out,Map<String,Integer> localSlots){
		if(isSpilledTemp(dest)){
			out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
			out.s16(localSlots.get(dest));
			out.u8(reg);
		}
	}
	/**
	 * 为函数内的临时变量 %tN 分配物理寄存器（r16..r27，共 12 个）。
	 * <p>
	 * 策略（混合 caller/callee-saved 思想）：
	 * - 活跃区间跨调用 → 溢出到栈槽（栈槽 = 天然 callee-saved，跨调用安全）；
	 * - 短命（区间内无调用）→ 分配 r16..r27（caller-saved 池，跨指令可复用）。
	 * <p>
	 * 线性扫描：按首次出现顺序扫描，维护活跃集合，区间结束后释放寄存器复用。
	 * 非 SSA（同一 %tN 多次赋值，如三元/分支合并）时按 首def..末use 保守处理。
	 */
	private void allocateTemps(NiuUuIRCodeBlock func){
		List<IRInstruction> insts=func.irInstructions;
		Map<String,Integer> first=new HashMap<>();
		Map<String,Integer> lastUse=new HashMap<>();
		for(int i=0;i<insts.size();i++){
			IRInstruction inst=insts.get(i);
			String dest=destOf(inst);
			if(dest!=null&&dest.startsWith("%t")&&!first.containsKey(dest)) first.put(dest,i);
			for(String op: collectOperands(inst)){
				String t=tempBaseOf(op);
				if(t==null) continue;
				if(!first.containsKey(t)) first.put(t,i);
				lastUse.put(t,i);
			}
		}
		// 循环感知：跨迭代活跃的临时（定义在循环头之前、最后使用在循环内）
		// 必须活跃到循环尾（回跳点），否则循环尾临时会复用其寄存器 →
		// 下一轮迭代读到被覆盖的值（提升/循环变量场景）→ 错值/崩溃。
		List<int[]> loops=new ArrayList<>();
		for(int i=0;i<insts.size();i++){
			IRInstruction inst=insts.get(i);
			int t=-1;
			if(inst instanceof IRJump j){
				t=labelIndex(insts,j.label);
			}
			else if(inst instanceof IRConditionalJump j){
				t=labelIndex(insts,j.labelTrue);
			}
			if(t>=0&&t<i) loops.add(new int[]{t,i});
		}
		if(!loops.isEmpty()){
			for(String t: new ArrayList<>(first.keySet())){
				int s=first.get(t);
				int e=lastUse.getOrDefault(t,s);
				for(int[] loop: loops){
					if(s<loop[0]&&e>loop[0]&&e<=loop[1]){
						e=loop[1];
					}
				}
				if(e!=lastUse.getOrDefault(t,s)) lastUse.put(t,e);
			}
		}
		List<String> temps=new ArrayList<>(first.keySet());
		temps.sort(Comparator.comparingInt(first::get));
		boolean[] used=new boolean[12];           // r16+i 是否被活跃区间占用
		List<String[]> active=new ArrayList<>(); // {name, lastUseIndex}
		for(String t: temps){
			int s=first.get(t);
			int e=lastUse.getOrDefault(t,s);
			active.removeIf(a->{
				if(Integer.parseInt(a[1])<s){
					used[tempRegs.get(a[0])-16]=false;
					return true;
				}
				return false;
			});
			// 跨调用（(s,e) 半开区间内有 call_module）→ 溢出到栈槽
			if(crossesCall(s,e,insts)){
				spilledTemps.add(t);
				continue;
			}
			int reg=-1;
			for(int k=0;k<12;k++){
				if(!used[k]){
					used[k]=true;
					reg=16+k;
					break;
				}
			}
			if(reg<0){
				spilledTemps.add(t);
				continue;
			}
			tempRegs.put(t,reg);
			active.add(new String[]{t,String.valueOf(e)});
		}
	}
	/**
	 * 指令列表中标签的位置（IRLabel 的索引），找不到返回 -1
	 */
	private int labelIndex(List<IRInstruction> insts,String name){
		for(int i=0;i<insts.size();i++){
			if(insts.get(i) instanceof IRLabel l&&l.name.equals(name)) return i;
		}
		return -1;
	}
	/**
	 * 取操作数里的临时变量名（去掉 "+偏移" 后缀：{@code %t12+28} → {@code %t12}）。
	 * <p>
	 * 活跃区间分析必须按「基址临时量」计数：{@code arr[i]} 的地址操作数是
	 * {@code %t_arr+偏移}，如果整串拿去查表，{@code %t_arr} 的活跃区间会在定义处就结束，
	 * 寄存器被后续临时量复用 → 地址基址被覆盖（读到垃圾指针 / 写坏内存）。
	 *
	 * @return 临时量名；不是 {@code %tN} 时返回 null
	 */
	private String tempBaseOf(String op){
		if(op==null||!op.startsWith("%t")) return null;
		int plus=op.indexOf('+');
		return plus>0?op.substring(0,plus):op;
	}
	/**
	 * 指令的"定义"操作数（写入目标）
	 */
	private String destOf(IRInstruction inst){
		if(inst instanceof IRAssign a) return a.dest;
		if(inst instanceof IRMemoryOp m) return m.dest;   // STORE 时为 null
		if(inst instanceof IRCall c) return c.dest;
		if(inst instanceof IRCallIndirect c) return c.dest;
		if(inst instanceof IRAlloc a) return a.dest;
		if(inst instanceof IRAtomicAdd a) return a.dest;
		if(inst instanceof IRAddrOf a) return a.dest;
		return null;
	}
	/**
	 * 半开区间 (start, end) 内是否存在 call_module（会覆盖 caller 临时寄存器）
	 */
	private boolean crossesCall(int start,int end,List<IRInstruction> insts){
		for(int i=start+1;i<end;i++){
			IRInstruction inst=insts.get(i);
			if(inst instanceof IRCall||inst instanceof IRCallIndirect) return true;
		}
		return false;
	}
	/**
	 * 把 IRAssign 的运算结果算进 dest 寄存器（不含栈槽/全局目标的搬运）
	 */
	/**
	 * 临时变量 %tN → 线性扫描分配的物理寄存器（16+N 区间；未分配=溢出，走栈槽）
	 */
	private int tempReg(String op){
		Integer reg=tempRegs.get(op);
		if(reg==null){
			throw new RuntimeException("临时变量未分配寄存器: "+op);
		}
		return reg;
	}
	/**
	 * 参数 %pN → 1+N
	 */
	private int paramReg(String op){
		return 1+Integer.parseInt(op.substring(2));
	}
	/**
	 * 操作数 → 物理寄存器（必要时发出装载指令）
	 */
	private int regOf(String operand,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		if(operand==null) return 0;
		// 帧内 struct（%l_*/%s*）：操作数本身就是地址，取 &帧[off]
		//（不是「从槽里加载指针」——栈上的 struct 值没有堆指针）
		int fplus=operand.indexOf('+');
		String fbase=fplus>0?operand.substring(0,fplus):operand;
		if(frameStructSizes.containsKey(fbase)){
			int off=frameStructs.getOrDefault(fbase,0);
			if(fplus>0) off+=Integer.parseInt(operand.substring(fplus+1));
			int r=scratchReg();
			// 贴近真机：BASE_FRAME 已拆成独立指令（2 字节 op+rd，无 base 字节）；
			// LOAD_MEM_BASE_FRAME = stack_base + fp（lea rax,[rbp]），fp 指向 ENTER 压的旧 fp，
			// 局部/struct 槽在 fp 之下 → LEA 偏移 = off - frameSize（带符号，VM 符号扩展）
			out.u8(opcodeByte(VMI.LOAD_MEM_BASE_FRAME));
			out.u8(r);
			out.u8(opcodeByte(VMI.LOAD_EFFECTIVE_ADDRESS));
			out.u8(r);
			out.u8(r);
			out.u32(off-frameSize);
			return r;
		}
		if(operand.startsWith("%t")){
			if(isSpilledTemp(operand)){
				int off=localSlots.get(operand);
				int r=scratchReg();
				out.u8(opcodeByte(VMI.LOAD_FROM_STACK_POINTER));
				out.u8(r);
				out.s16(off);
				return r;
			}
			return tempReg(operand);
		}
		if(operand.startsWith("%p")){
			// 参数在入口已保存到栈槽（跨调用易失），引用时从槽加载
			int off=localSlots.get(operand);
			int r=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_FROM_STACK_POINTER));
			out.u8(r);
			out.s16(off);
			return r;
		}
		if(operand.startsWith("%l_")){
			int off=localSlots.get(operand);
			int r=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_FROM_STACK_POINTER));
			out.u8(r);
			out.s16(off);
			return r;
		}
		if(operand.startsWith("b:")){
			// 段文件插入：rodata 原始字节数组（byte_arr_t）的地址
			int r=scratchReg();
			emitLoadRoDataAddr(operand,r,obj,out);
			return r;
		}
		if(operand.startsWith("B:")){
			// 段文件插入：rwdata 原始字节数组（byte_arr_t）的地址
			int r=scratchReg();
			emitLoadGlobalAddr(operand,r,obj,out);
			return r;
		}
		if(operand.startsWith("#")){
			long v=parseImm(operand);
			int r=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
			out.u8(r);
			out.u64(v);
			return r;
		}
		if(operand.startsWith("@")){
			int r=scratchReg();
			emitLoadGlobalAddr(operand.substring(1),r,obj,out);
			return r;
		}
		if(operand.startsWith("&v:")){
			// enum 值：rodata 里的 8 字节 int 常量 → 寄存器（读值）
			return emitLoadEnumValue(operand.substring(3),obj,out);
		}
		if(operand.startsWith("&a:")){
			// ClassMeta：rodata 里 8 字节 int 常量（type_id）的地址 → 寄存器
			int r=scratchReg();
			emitLoadRoDataAddr("a:"+operand.substring(3),r,obj,out);
			return r;
		}
		if(operand.startsWith("&c:")){
			// A1.8/B.19：函数地址（函数指针值）→ 寄存器。RELOC_CODE_REF 由链接器填成
			// 模块内 code 偏移，正好是 VM CALL_INDIRECT 直接赋给 pc 的形式。
			int r=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
			out.u8(r);
			int pos=out.size;
			out.u64(0);
			obj.addRelocation(new RelocationInfo(pos,operand.substring(3),
												 RelocationEntry.RELOC_CODE_REF,8));
			return r;
		}
		if(operand.startsWith("\"")&&operand.endsWith("\"")){
			int r=scratchReg();
			emitLoadStringAddr(operand.substring(1,operand.length()-1),r,obj,out);
			return r;
		}
		throw new RuntimeException("未知操作数: "+operand);
	}
	/**
	 * 是否是帧内 struct 操作数（可带 +偏移 后缀）
	 */
	private boolean isFrameStruct(String operand){
		if(operand==null) return false;
		int plus=operand.indexOf('+');
		return frameStructSizes.containsKey(plus>0?operand.substring(0,plus):operand);
	}
	/**
	 * IRAlloc.size 的立即数（"#32" → 32），非法/缺失时按 8 字节
	 */
	private int parseAllocSize(String size){
		if(size==null) return 8;
		String s=size.startsWith("#")?size.substring(1):size;
		try{
			return Math.max(8,(int)parseImm("#"+s));
		}catch(RuntimeException e){
			return 8;
		}
	}
	private long parseImm(String op){
		String s=op.substring(1);
		try{
			// A1.5/B.13：数字字面量的取值统一走 CodeUtil（支持 0x/0b 进制与 l/L/f/F/d/D 后缀、
			// 负号、科学计数法；float32 存单精度位模式、float64 存双精度位模式）。
			// 原先这里手写解析，漏了 0b 前缀，且 `0xffL` 会掉进 Long.parseLong 而抛异常。
			return yzrilyzr.mala.CodeUtil.literalBits(s);
		}catch(NumberFormatException e){
			throw new RuntimeException("无效立即数: "+op,e);
		}
	}
	/**
	 * @global 地址 → 寄存器（rw 段偏移，重定位）
	 */
	private void emitLoadGlobalAddr(String mangled,int reg,NiuUuObjectFile obj,Sink out){
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(reg);
		int pos=out.size;
		out.u64(0);
		obj.addRelocation(new RelocationInfo(pos,mangled,RelocationEntry.RELOC_RWDATA_REF,8));
	}
	/**
	 * "str" → rodata 里的 string_t 常量地址 → 寄存器。
	 * 重定位 size=8：加载时 patch 处偏移 += rodata_base，得到 rodata 绝对地址
	 * （VM 的 RELOC_RODATA_REF 只支持 size 8/4，不支持 2）。
	 */
	private void emitLoadStringAddr(String text,int reg,NiuUuObjectFile obj,Sink out){
		emitLoadRoDataAddr("s:"+text,reg,obj,out);
	}
	/**
	 * 任意 rodata 常量地址 → 寄存器（size 8：加载时 patch 处 += rodata_base）。
	 */
	private void emitLoadRoDataAddr(String label,int reg,NiuUuObjectFile obj,Sink out){
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(reg);
		int pos=out.size;
		out.u64(0);
		obj.addRelocation(new RelocationInfo(pos,label,RelocationEntry.RELOC_RODATA_REF,8));
	}
	/**
	 * "&v:值" → rodata 里的 8 字节 int 常量 → 寄存器（读值，非地址）
	 * 重定位 size=8：加载时 patch 处偏移 += rodata_base，得到 rodata 绝对地址。
	 */
	private int emitLoadEnumValue(String value,NiuUuObjectFile obj,Sink out){
		int base=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(base);
		int pos=out.size;
		out.u64(0);
		obj.addRelocation(new RelocationInfo(pos,"v:"+value,RelocationEntry.RELOC_RODATA_REF,8));
		int val=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(val);
		out.u8(base);
		out.s16(0);
		return val;
	}
	// ============================================================
	// IRAssign
	// ============================================================
	private void emitAssign(IRAssign a,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		// 目标在栈槽位：算进 scratch 再 STORE_TO_STACK_POINTER
		// （注意：不能只处理 MOVE——`%l_x = %l_x + 8` 这类循环自增必须真的做加法）
		// %pN 参数槽与 %l_ 一样必须写回栈槽：读取 %pN 永远从栈槽 LOAD（跨调用易失），
		// 以前 %pN 目标落空走 regOf → 只写 scratch 寄存器，参数值永不更新 → 循环死锁。
		if(a.dest.startsWith("%l_")||a.dest.startsWith("%p")){
			Integer off=localSlots.get(a.dest);
			if(off==null){
				// 无槽位诊断：dest 未在预扫描中出现（frameStruct 误判/槽名冲突等），带函数与相关指令上下文
				StringBuilder ctx=new StringBuilder();
				int found=0;
				for(IRInstruction ii: curFunc.irInstructions){
					String s=String.valueOf(ii);
					if(s.contains(a.dest)){
						if(++found<=15) ctx.append("\n    ").append(s);
					}
				}
				throw new RuntimeException("[codegen] localSlots 无槽位: dest="+a.dest
										   +" func="+(obj!=null?obj.functionName:"?")
										   +" op="+a.op+" 出现"+found+"处"+ctx);
			}
			if(a.op==IRBinaryOp.MOVE){
				int r=regOf(a.src1,obj,out,localSlots);
				out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
				out.s16(off);
				out.u8(r);
				return;
			}
			int r=scratchReg();
			emitAssignToReg(a,r,obj,out,localSlots);
			out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
			out.s16(off);
			out.u8(r);
			return;
		}
		// 目标在 rw 全局：STORE [@g], value
		if(a.dest.startsWith("@")){
			String mangled=a.dest.substring(1);
			int addrReg=scratchReg();
			emitLoadGlobalAddr(mangled,addrReg,obj,out);
			int vReg=regOf(a.src1,obj,out,localSlots);
			out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
			out.u8(addrReg);
			out.u8(vReg);
			out.s16(0);
			return;
		}
		// 溢出的临时变量：结果先算进 scratch 容器，末尾统一存回栈槽
		boolean spillDest=isSpilledTemp(a.dest);
		int dest=spillDest?scratchReg():regOf(a.dest,obj,out,localSlots);
		emitAssignToReg(a,dest,obj,out,localSlots);
	}
	/**
	 * IRAddrOf：把 src 的**地址**算进寄存器（局部/形参槽发 LEA，全局走 RWDATA_REF，
	 * 其它操作数（临时量/已是地址的表达式）直接取值），再写进 dest。
	 * <p>
	 * 局部槽为什么必须走 LEA：槽里放的是**值**，`regOf` 会先 LOAD 一次；
	 * 引用语义要的是槽本身的地址（`T&` 形参、`var r: T& = a`、`&a`）。
	 */
	private void emitAddrOf(IRAddrOf a,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		int r=scratchReg();
		emitAddressOf(a.src,r,obj,out,localSlots);
		if(a.dest.startsWith("%t")){
			// 地址临时量也可能因跨调用/寄存器不足被溢出到栈槽；不能无条件 tempReg。
			int d=isSpilledTemp(a.dest)?scratchReg():tempReg(a.dest);
			out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
			out.u8(d);
			out.u8(r);
			storeToSlotIfSpilled(a.dest,d,out,localSlots);
			return;
		}
		Integer off=localSlots.get(a.dest);
		if(off==null){
			throw new RuntimeException("[codegen] addrOf 目标无槽位: "+a.dest
									   +" func="+(obj!=null?obj.functionName:"?"));
		}
		out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
		out.s16(off);
		out.u8(r);
	}
	/**
	 * 操作数的地址 → 寄存器（LEA / 全局重定位 / 直接取值）
	 */
	private void emitAddressOf(String src,int dst,NiuUuObjectFile obj,Sink out,
							   Map<String,Integer> localSlots){
		if(src==null) throw new RuntimeException("[codegen] addrOf 缺少操作数");
		int plus=src.indexOf('+');
		String base=plus>0?src.substring(0,plus):src;
		// 帧内 struct：操作数本身就是地址
		if(frameStructSizes.containsKey(base)){
			int off=frameStructs.getOrDefault(base,0);
			if(plus>0) off+=Integer.parseInt(src.substring(plus+1));
			emitFrameLEA(dst,off,out);
			return;
		}
		if(base.startsWith("%l_")||base.startsWith("%p")){
			Integer off=localSlots.get(base);
			if(off==null) throw new RuntimeException("[codegen] addrOf 无槽位: "+base);
			if(plus>0) off+=Integer.parseInt(src.substring(plus+1));
			emitFrameLEA(dst,off,out);
			return;
		}
		if(base.startsWith("@")){
			emitLoadGlobalAddr(base.substring(1),dst,obj,out);
			return;
		}
		// 其它（临时量 / 函数地址 / 字符串常量等）：其值就是地址
		int s=regOf(src,obj,out,localSlots);
		if(s!=dst){
			out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
			out.u8(dst);
			out.u8(s);
		}
	}
	/**
	 * 帧槽（sp 相对偏移 off）的地址 → dst（fp 相对，带符号 off-frameSize）
	 */
	private void emitFrameLEA(int dst,int off,Sink out){
		out.u8(opcodeByte(VMI.LOAD_MEM_BASE_FRAME));
		out.u8(dst);
		out.u8(opcodeByte(VMI.LOAD_EFFECTIVE_ADDRESS));
		out.u8(dst);
		out.u8(dst);
		out.u32(off-frameSize);
	}
	private void emitAssignToReg(IRAssign a,int dest,NiuUuObjectFile obj,Sink out,
								 Map<String,Integer> localSlots){
		IRBinaryOp op=a.op;
		if(op==IRBinaryOp.MOVE){
			// 立即数直接装载
			if(a.src1!=null&&a.src1.startsWith("#")){
				out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
				out.u8(dest);
				out.u64(parseImm(a.src1));
				storeToSlotIfSpilled(a.dest,dest,out,localSlots);
				return;
			}
			int src=regOf(a.src1,obj,out,localSlots);
			out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
			out.u8(dest);
			out.u8(src);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// NEG：dest = 0 - src
		if(op==IRBinaryOp.NEG){
			int src=regOf(a.src1,obj,out,localSlots);
			int zero=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
			out.u8(zero);
			out.u64(0);
			out.u8(opcodeByte(VMI.SUBTRACT_INT));
			out.u8(dest);
			out.u8(zero);
			out.u8(src);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// FNEG：NEGATE_FLOAT_64/32（新指令集，1 条指令替代 0-x 的 3 条；
		// 浮点取负 = 符号位翻转，不能用整数 0-x 的补码运算）
		if(op==IRBinaryOp.FNEG){
			VMI neg=a.type==IRType.F32?VMI.NEGATE_FLOAT_32:VMI.NEGATE_FLOAT_64;
			int src=regOf(a.src1,obj,out,localSlots);
			out.u8(opcodeByte(neg));
			out.u8(dest);
			out.u8(src);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// 浮点一元（新指令集：op + rd + rs）——SQRT/ABS/ROUND_*
		VMI fun=floatUnaryVmi(op,a.type);
		if(fun!=null){
			int src=regOf(a.src1,obj,out,localSlots);
			out.u8(opcodeByte(fun));
			out.u8(dest);
			out.u8(src);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// 浮点二元 MIN/MAX（新指令集：op + rd + rs1 + rs2）
		if(op==IRBinaryOp.FMIN||op==IRBinaryOp.FMAX){
			VMI mm=op==IRBinaryOp.FMIN?VMI.MIN_FLOAT_64:VMI.MAX_FLOAT_64;
			int src1=regOf(a.src1,obj,out,localSlots);
			int src2=regOf(a.src2,obj,out,localSlots);
			out.u8(opcodeByte(mm));
			out.u8(dest);
			out.u8(src1);
			out.u8(src2);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// 浮点三元 FMA（新指令集：op + rd + rs1 + rs2 + rs3，rd = rs1*rs2 + rs3）
		if(op==IRBinaryOp.FMA){
			int src1=regOf(a.src1,obj,out,localSlots);
			int src2=regOf(a.src2,obj,out,localSlots);
			int src3=regOf(a.src3,obj,out,localSlots);
			out.u8(opcodeByte(VMI.FMA_FLOAT_64));
			out.u8(dest);
			out.u8(src1);
			out.u8(src2);
			out.u8(src3);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// ============ 浮点算术（A1.5：F32/F64 按 IRAssign.type 选择） ============
		VMI fbin=floatBinVmi(op,a.type);
		if(fbin!=null){
			int src1=regOf(a.src1,obj,out,localSlots);
			int src2=regOf(a.src2,obj,out,localSlots);
			out.u8(opcodeByte(fbin));
			out.u8(dest);
			out.u8(src1);
			out.u8(src2);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// ============ 数值转换（A1.5/B.14） ============
		VMI conv=convertVmi(op,a.type);
		if(conv!=null){
			int src=regOf(a.src1,obj,out,localSlots);
			out.u8(opcodeByte(conv));
			out.u8(dest);
			out.u8(src);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// 比较指令（三个寄存器）
		VMI cmpOp=compareVmi(op,a.type);
		if(cmpOp!=null){
			int src1=regOf(a.src1,obj,out,localSlots);
			int src2=regOf(a.src2,obj,out,localSlots);
			out.u8(opcodeByte(cmpOp));
			out.u8(dest);
			out.u8(src1);
			out.u8(src2);
			storeToSlotIfSpilled(a.dest,dest,out,localSlots);
			return;
		}
		// 算术 / 位运算
		boolean imm1=a.src1!=null&&a.src1.startsWith("#");
		boolean imm2=a.src2!=null&&a.src2.startsWith("#");
		// 立即数在 16 位有符号范围内 → *_IMM 变体（rd, rs, imm16；移位指令为 imm8）
		VMI immVmi=immVmiOf(op);
		// 立即数在**左侧**时，只有交换律运算才能用 `rd = rs OP imm` 形式（imm OP rs == rs OP imm）。
		// 非交换律（SUB/DIV/MOD/移位）必须让立即数真的当左操作数 —— 否则 `0 - x` 会被算成 `x - 0`
		// （实测 `operator-(){ return Vec(0 - this.x); }` 返回了 +3 而不是 -3）。
		boolean immUsable=imm2||(imm1&&isCommutativeBinary(op));
		if(immVmi!=null&&(imm1^imm2)&&immUsable){
			String immOp=imm1?a.src1:a.src2;
			String regOp=imm1?a.src2:a.src1;
			long v=parseImm(immOp);
			boolean shiftImm=immVmi==VMI.SHIFT_LEFT_IMM||immVmi==VMI.SHIFT_RIGHT_IMM||immVmi==VMI.SHIFT_RIGHT_UNSIGNED_IMM;
			long max=shiftImm?255:Short.MAX_VALUE;
			long min=shiftImm?0:Short.MIN_VALUE;
			if(v>=min&&v<=max){
				int rs=regOf(regOp,obj,out,localSlots);
				out.u8(opcodeByte(immVmi));
				out.u8(dest);
				out.u8(rs);
				if(shiftImm){
					out.u8((int)(v&0xFF));
				}
				else{
					out.s16((int)v);
				}
				storeToSlotIfSpilled(a.dest,dest,out,localSlots);
				return;
			}
		}
		int src1=regOf(a.src1,obj,out,localSlots);
		int src2=regOf(a.src2,obj,out,localSlots);
		VMI binOp=binVmi(op);
		out.u8(opcodeByte(binOp));
		out.u8(dest);
		out.u8(src1);
		out.u8(src2);
		storeToSlotIfSpilled(a.dest,dest,out,localSlots);
	}
	private VMI compareVmi(IRBinaryOp op,IRType type){
		boolean f=type==IRType.F32||type==IRType.F64;
		boolean f32=type==IRType.F32;
		return switch(op){
			case CEQ -> VMI.COMPARE_EQUAL;
			case CNE -> VMI.COMPARE_NOT_EQUAL;
			case CLT -> f?(f32?VMI.COMPARE_LESS_FLOAT_32:VMI.COMPARE_LESS_FLOAT_64)
					:VMI.COMPARE_LESS_INT;
			case CLE -> f?(f32?VMI.COMPARE_LESS_EQUAL_FLOAT_32:VMI.COMPARE_LESS_EQUAL_FLOAT_64)
					:VMI.COMPARE_LESS_EQUAL_INT;
			case CGT -> f?(f32?VMI.COMPARE_GREATER_FLOAT_32:VMI.COMPARE_GREATER_FLOAT_64)
					:VMI.COMPARE_GREATER_INT;
			case CGE -> f?(f32?VMI.COMPARE_GREATER_EQUAL_FLOAT_32:VMI.COMPARE_GREATER_EQUAL_FLOAT_64)
					:VMI.COMPARE_GREATER_EQUAL_INT;
			default -> null;
		};
	}
	/**
	 * 浮点二元运算 → VMI（无浮点运算返回 null）
	 */
	private VMI floatBinVmi(IRBinaryOp op,IRType type){
		boolean f32=type==IRType.F32;
		return switch(op){
			case FADD -> f32?VMI.ADD_FLOAT_32:VMI.ADD_FLOAT_64;
			case FSUB -> f32?VMI.SUBTRACT_FLOAT_32:VMI.SUBTRACT_FLOAT_64;
			case FMUL -> f32?VMI.MULTIPLY_FLOAT_32:VMI.MULTIPLY_FLOAT_64;
			case FDIV -> f32?VMI.DIVIDE_FLOAT_32:VMI.DIVIDE_FLOAT_64;
			default -> null;
		};
	}
	/**
	 * 浮点一元运算 → VMI（新指令集：op + rd + rs，无对应返回 null）。
	 * ROUND_* 只有 F64 版（IR 层内置识别只生成 F64，F32 不会走到这里）。
	 */
	private VMI floatUnaryVmi(IRBinaryOp op,IRType type){
		boolean f32=type==IRType.F32;
		return switch(op){
			case FSQRT -> f32?VMI.SQRT_FLOAT_32:VMI.SQRT_FLOAT_64;
			case FABS -> f32?VMI.ABS_FLOAT_32:VMI.ABS_FLOAT_64;
			case FFLOOR -> VMI.ROUND_FLOOR_FLOAT_64;
			case FCEIL -> VMI.ROUND_CEIL_FLOAT_64;
			case FTRUNC -> VMI.ROUND_TRUNC_FLOAT_64;
			default -> null;
		};
	}
	/**
	 * 数值转换 IR → VMI（A1.5/B.14）。
	 * 约定：IRBinaryOp 语义见 IRBinaryOp 注释；TRUNC 的 type = 目标宽度，
	 * SEXT 的 type = 源宽度（VM 的 CONVERT_*_TO_* 自带符号扩展）。
	 */
	private VMI convertVmi(IRBinaryOp op,IRType type){
		switch(op){
			case I2F:
				return VMI.CONVERT_I64_TO_FLOAT64;
			case I2F32:
				return VMI.CONVERT_I32_TO_FLOAT64;
			case F2I:
				return VMI.CONVERT_FLOAT64_TO_I64;
			case F2I32:
				return VMI.CONVERT_FLOAT64_TO_I32;
			case F2F32:
				return VMI.CONVERT_FLOAT64_TO_FLOAT32;
			case F2F64:
				return VMI.CONVERT_FLOAT32_TO_FLOAT64;
			case TRUNC:
				return switch(type){
					case I8 -> VMI.CONVERT_I64_TO_I8;
					case I16 -> VMI.CONVERT_I64_TO_I16;
					case I32 -> VMI.CONVERT_I64_TO_I32;
					default -> null;
				};
			case SEXT:
				return switch(type){
					case I8 -> VMI.CONVERT_I8_TO_I64;
					case I16 -> VMI.CONVERT_I16_TO_I64;
					case I32 -> VMI.CONVERT_I32_TO_I64;
					default -> null;
				};
			default:
				return null;
		}
	}
	private VMI binVmi(IRBinaryOp op){
		return switch(op){
			case ADD -> VMI.ADD_INT;
			case SUB -> VMI.SUBTRACT_INT;
			case MUL -> VMI.MULTIPLY_INT;
			case DIV -> VMI.DIVIDE_INT;
			case DIVU -> VMI.DIVIDE_UNSIGNED_INT;
			case MOD -> VMI.MODULO_INT;
			case MODU -> VMI.MODULO_UNSIGNED_INT;
			case AND -> VMI.BITWISE_AND;
			case OR -> VMI.BITWISE_OR;
			case XOR -> VMI.BITWISE_XOR;
			case SHL -> VMI.SHIFT_LEFT;
			case SAR -> VMI.SHIFT_RIGHT;
			case SHR -> VMI.SHIFT_RIGHT_UNSIGNED;
			default -> throw new RuntimeException("没有对应的 VMI 二元指令: "+op);
		};
	}
	private VMI immVmiOf(IRBinaryOp op){
		return switch(op){
			case ADD -> VMI.ADD_INT_IMM;
			case SUB -> VMI.SUBTRACT_INT_IMM;
			case MUL -> VMI.MULTIPLY_INT_IMM;
			case DIV -> VMI.DIVIDE_INT_IMM;
			case MOD -> VMI.MODULO_INT_IMM;
			case AND -> VMI.BITWISE_AND_IMM;
			case OR -> VMI.BITWISE_OR_IMM;
			case XOR -> VMI.BITWISE_XOR_IMM;
			case SHL -> VMI.SHIFT_LEFT_IMM;
			case SAR -> VMI.SHIFT_RIGHT_IMM;
			case SHR -> VMI.SHIFT_RIGHT_UNSIGNED_IMM;
			default -> null;
		};
	}
	/**
	 * 交换律运算：立即数在左侧时 `imm OP rs` 与 `rs OP imm` 结果相同，可安全用 `*_IMM` 变体。
	 * SUB / DIV / MOD / 移位不满足，必须走三寄存器路径把立即数放到左操作数。
	 */
	private boolean isCommutativeBinary(IRBinaryOp op){
		return switch(op){
			case ADD,MUL,AND,OR,XOR -> true;
			default -> false;
		};
	}
	// ============================================================
	// IRMemoryOp
	// ============================================================
	private void emitMemoryOp(IRMemoryOp m,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		switch(m.op){
			case ADDR -> {
				boolean spill=isSpilledTemp(m.dest);
				int dest=spill?scratchReg():regOf(m.dest,obj,out,localSlots);
				if(m.address.startsWith("@")){
					emitLoadGlobalAddr(m.address.substring(1),dest,obj,out);
				}
				else{
					int base=regOf(m.address,obj,out,localSlots);
					out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
					out.u8(dest);
					out.u8(base);
				}
				storeToSlotIfSpilled(m.dest,dest,out,localSlots);
			}
			case LOAD_CONST -> {
				boolean spill=isSpilledTemp(m.dest);
				int dest=spill?scratchReg():regOf(m.dest,obj,out,localSlots);
				if(m.address.startsWith("#")){
					out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
					out.u8(dest);
					out.u64(parseImm(m.address));
				}
				else if(m.address.startsWith("\"")&&m.address.endsWith("\"")){
					emitLoadStringAddr(m.address.substring(1,m.address.length()-1),dest,obj,out);
				}
				else{
					int src=regOf(m.address,obj,out,localSlots);
					out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
					out.u8(dest);
					out.u8(src);
				}
				storeToSlotIfSpilled(m.dest,dest,out,localSlots);
			}
			case LOAD -> {
				boolean spill=isSpilledTemp(m.dest);
				int dest=spill?scratchReg():regOf(m.dest,obj,out,localSlots);
				Addr a=parseAddr(m.address,obj,out,localSlots);
				out.u8(opcodeByte(memLoadOp(m.type)));
				out.u8(dest);
				out.u8(a.base);
				out.s16(a.offset);
				// Mala 的 int 在寄存器里是"符号扩展过的 32 位值"，所以读 int 字段必须补一条
				// 符号扩展 —— 否则负值会被零扩展成正数（实测 `print(e.x)` 把 -3 打成 4294967293，
				// 标准库里 `if(str.length < 0)` 这类检查也永远不会成立）。
				// I8/I16 保持零扩展：Array<byte> 的紧凑字节缓冲依赖它（见 memLoadOp 注释）。
				if(m.type==IRType.I32){
					out.u8(opcodeByte(VMI.CONVERT_I32_TO_I64));
					out.u8(dest);
					out.u8(dest);
				}
				storeToSlotIfSpilled(m.dest,dest,out,localSlots);
			}
			case STORE -> {
				Addr a=parseAddr(m.address,obj,out,localSlots);
				int vReg=regOf(m.value,obj,out,localSlots);
				out.u8(opcodeByte(memStoreOp(m.type)));
				out.u8(a.base);
				out.u8(vReg);
				out.s16(a.offset);
			}
			default -> throw new RuntimeException("未知内存操作: "+m.op);
		}
	}
	/**
	 * 按 IRType 选择装载指令宽度（I8/I16/I32 零扩展，I64 全宽）。
	 * byte[] 元素访问依赖这个：Array&lt;byte&gt; 是紧凑字节缓冲。
	 */
	private VMI memLoadOp(IRType t){
		if(t==null) return VMI.LOAD_MEM_TO_REG_64;
		return switch(t){
			case I8 -> VMI.LOAD_MEM_TO_REG_8;
			case I16 -> VMI.LOAD_MEM_TO_REG_16;
			case I32 -> VMI.LOAD_MEM_TO_REG_32;
			default -> VMI.LOAD_MEM_TO_REG_64;
		};
	}
	private VMI memStoreOp(IRType t){
		if(t==null) return VMI.STORE_REG_TO_MEM_64;
		return switch(t){
			case I8 -> VMI.STORE_REG_TO_MEM_8;
			case I16 -> VMI.STORE_REG_TO_MEM_16;
			case I32 -> VMI.STORE_REG_TO_MEM_32;
			default -> VMI.STORE_REG_TO_MEM_64;
		};
	}
	/**
	 * 地址表达式 → {基址寄存器, 偏移}
	 */
	private Addr parseAddr(String address,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		if(address==null) address="";
		address=address.trim();
		// @global 前缀
		if(address.startsWith("@")){
			int at=1;
			int plus=address.indexOf('+');
			String mangled=plus<0?address.substring(at):address.substring(at,plus);
			int off=0;
			if(plus>=0){
				try{
					off=Integer.parseInt(address.substring(plus+1).trim());
				}catch(NumberFormatException ignored){
				}
			}
			int base=scratchReg();
			emitLoadGlobalAddr(mangled,base,obj,out);
			return new Addr(base,off);
		}
		// %tN[+off]
		int plus=address.indexOf('+');
		String baseOp=plus<0?address:address.substring(0,plus).trim();
		int off=0;
		if(plus>=0){
			try{
				off=Integer.parseInt(address.substring(plus+1).trim());
			}catch(NumberFormatException ignored){
			}
		}
		int base=regOf(baseOp,obj,out,localSlots);
		return new Addr(base,off);
	}
	// ============================================================
	// 函数调用
	// ============================================================
	private void emitCall(IRCall c,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots,boolean isNative){
		int idx=1;
		for(String arg: c.args){
			int r=regOf(arg,obj,out,localSlots);
			out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
			out.u8(idx);
			out.u8(r);
			idx++;
		}
		if(isNative){
			IRCallNative cn=(IRCallNative)c;
			out.u8(opcodeByte(VMI.CALL_NATIVE));
			int pos=out.size;
			long nativeId=compiler.getNativeFunctionID(cn.callee,c.args.size());
			if(nativeId==0){
				throw new RuntimeException("在项目的 FFI 注册表内未找到 native 函数: "+cn.callee+" 参数数量: "+c.args.size());
			}
			out.u64(nativeId);
			// imm64 module：贴近真机 18 字节格式（func_ptr u64 + module u64 + argc u8）。
			// 值语义待定（C++ 收 (VMModule*)——加载期填模块对象指针，需新 reloc 类型），先填 0。
			out.u64(0);
			out.u8(c.args.size());
			obj.addRelocation(
					new RelocationInfo(pos,cn.callee,RelocationEntry.RELOC_CALL_NATIVE,8));
		}
		else if(c.moduleName!=null){
			// 跨模块调用（贴近真机 7 改动）：CALL_ABSOLUTE_64 = op + u64(绝对偏移)，共 9 字节。
			// 生成期占位 0，VM 链接期按导入槽 patch（module::symbol → 目标模块 code_base+导出地址），
			// 无模块切换、槽值不带模块 id（对齐 CodeDispatch.hpp CALL_ABSOLUTE_64）。
			out.u8(opcodeByte(VMI.CALL_ABSOLUTE_64));
			int pos=out.size;
			out.u64(0);
			obj.addRelocation(
					new RelocationInfo(pos,c.moduleName+"::"+c.mangledName,
									   RelocationEntry.RELOC_CALL_MODULE,8));
		}
		else{
			out.u8(opcodeByte(VMI.CALL_RELATIVE_32));
			int pos=out.size;
			out.u32(0);
			obj.addRelocation(
					new RelocationInfo(pos,c.mangledName,RelocationEntry.RELOC_CODE_REF,4));
		}
		if(c.dest!=null&&c.dest.startsWith("%t")){
			if(isSpilledTemp(c.dest)){
				int dest=scratchReg();
				out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
				out.u8(dest);
				out.u8(0);   // r0 = 返回值
				storeToSlotIfSpilled(c.dest,dest,out,localSlots);
			}
			else{
				int dest=tempReg(c.dest);
				out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
				out.u8(dest);
				out.u8(0);   // r0 = 返回值
			}
		}
	}
	/**
	 * 间接调用（B.16 接口分派）：实参先放 r1..rN，再求目标地址，最后 CALL_INDIRECT rs。
	 * <p>
	 * 目标地址必须在实参搬移之后求值：实参求值会占用 scratch 寄存器（r15 往下），
	 * 若先求目标地址，它可能正好在 scratch 区被实参求值覆盖。
	 * <p>
	 * {@code c.mod} 非空（跨模块虚调用，COMDAT 副本类型对象被依赖模块代码分派）：
	 * 求值目标模块指针后发 {@code CALL_INDIRECT_MOD rs_mod, rs_fn}，先切换模块再跳。
	 */
	private void emitCallIndirect(IRCallIndirect c,NiuUuObjectFile obj,Sink out,
								  Map<String,Integer> localSlots){
		int idx=1;
		for(String arg: c.args){
			int r=regOf(arg,obj,out,localSlots);
			out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
			out.u8(idx);
			out.u8(r);
			idx++;
		}
		int fn=regOf(c.func,obj,out,localSlots);
		out.u8(opcodeByte(VMI.CALL_INDIRECT));
		out.u8(fn);
		if(c.dest!=null&&c.dest.startsWith("%t")){
			if(isSpilledTemp(c.dest)){
				int dest=scratchReg();
				out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
				out.u8(dest);
				out.u8(0);   // r0 = 返回值
				storeToSlotIfSpilled(c.dest,dest,out,localSlots);
			}
			else{
				int dest=tempReg(c.dest);
				out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
				out.u8(dest);
				out.u8(0);   // r0 = 返回值
			}
		}
	}
	// ============================================================
	// 控制流
	// ============================================================
	private void emitJump(IRJump j,NiuUuObjectFile obj,Sink out){
		out.u8(opcodeByte(VMI.JUMP));
		int pos=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(pos,j.label,RelocationEntry.RELOC_LABEL,4));
	}
	private void emitCondJump(IRConditionalJump j,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots,
							  boolean trueFollows){
		// labelFalse 为空时上面的分支不发条件跳转；如果 labelTrue 也不紧跟，
		// 这里会退化成无条件 JUMP，守卫条件被静默吞掉。直接硬报错，别让新 IR 节点踩坑。
		if(j.labelFalse==null&&!trueFollows){
			throw new RuntimeException("[CodeGen] IRConditionalJump 的 labelFalse 为 null，"
									   +"且 labelTrue 不紧跟：条件会被静默丢弃 "+j);
		}
		// 浮点直接比较跳转（新指令集：JUMP_IF_*_FLOAT_64，rs1, rs2, target32 ——
		// 命中跳 labelTrue，否则无条件跳 labelFalse）。cmpOp 复用 IRBinaryOp 比较枚举，
		// 仅在 emitCondJumpFrom 识别出浮点比较时使用（FCEQ/FCNE/CLT/CLE/CGT/CGE → 浮点跳转）。
		if(j.cmpOp!=null&&j.cmpLhs!=null&&j.cmpRhs!=null){
			VMI fj=switch(j.cmpOp){
				case FCEQ -> VMI.JUMP_IF_EQUAL_FLOAT_64;
				case FCNE -> VMI.JUMP_IF_NOT_EQUAL_FLOAT_64;
				case CLT -> VMI.JUMP_IF_LESS_FLOAT_64;
				case CLE -> VMI.JUMP_IF_LESS_EQUAL_FLOAT_64;
				case CGT -> VMI.JUMP_IF_GREATER_FLOAT_64;
				case CGE -> VMI.JUMP_IF_GREATER_EQUAL_FLOAT_64;
				default -> throw new RuntimeException("不支持的浮点比较跳转: "+j.cmpOp);
			};
			int lhs=regOf(j.cmpLhs,obj,out,localSlots);
			int rhs=regOf(j.cmpRhs,obj,out,localSlots);
			out.u8(opcodeByte(fj));
			out.u8(lhs);
			out.u8(rhs);
			int pos=out.size;
			out.u32(0);
			obj.addRelocation(new RelocationInfo(pos,j.labelTrue,RelocationEntry.RELOC_LABEL,4));
			if(j.labelFalse!=null){
				out.u8(opcodeByte(VMI.JUMP));
				int posF=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(posF,j.labelFalse,RelocationEntry.RELOC_LABEL,4));
			}
			return;
		}
		int cond=regOf(j.condition,obj,out,localSlots);
		if(j.labelFalse!=null){
			out.u8(opcodeByte(VMI.JUMP_IF_ZERO));
			out.u8(cond);
			int posF=out.size;
			out.u32(0);
			obj.addRelocation(new RelocationInfo(posF,j.labelFalse,RelocationEntry.RELOC_LABEL,4));
		}
		if(!trueFollows){
			out.u8(opcodeByte(VMI.JUMP));
			int posT=out.size;
			out.u32(0);
			obj.addRelocation(new RelocationInfo(posT,j.labelTrue,RelocationEntry.RELOC_LABEL,4));
		}
	}
	// ============================================================
	// 返回
	// ============================================================
	private void emitReturn(IRReturn r,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		if(r.value!=null){
			if(r.value.startsWith("#")){
				out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
				out.u8(0);
				out.u64(parseImm(r.value));
			}
			else if(r.value.startsWith("@")){
				int addrReg=scratchReg();
				emitLoadGlobalAddr(r.value.substring(1),addrReg,obj,out);
				out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
				out.u8(0);
				out.u8(addrReg);
				out.s16(0);
			}
			else{
				int v=regOf(r.value,obj,out,localSlots);
				out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
				out.u8(0);
				out.u8(v);
			}
		}
		// 新 ENTER 语义（贴近真机）总是压旧 fp（sp-=8; [sp]=fp; fp=sp; sp-=frame_size），
		// 即使 frameSize=0 sp 也指向旧 fp 槽 → RETURN 前必须无条件 LEAVE（sp=fp; fp=[sp]; sp+=8），
		// 否则 RETURN 会把旧 fp 当返回地址弹出（frameSize=0 时曾跳进栈区，pc=0xFFB47）
		if(curFunc!=null&&curFunc.functionExc){
			emitExcPop(out);
		}
		out.u8(opcodeByte(VMI.LEAVE));
		out.u8(opcodeByte(VMI.RETURN));
	}
	// ============================================================
	// 堆分配
	// ============================================================
	private void emitAlloc(IRAlloc a,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		// 帧内 struct：空间已在编译期算进栈帧（frameStructs），不做堆分配
		if(frameStructSizes.containsKey(a.dest)) return;
		boolean spill=isSpilledTemp(a.dest);
		int dest=spill?scratchReg():regOf(a.dest,obj,out,localSlots);
		if(a.size.startsWith("#")){
			int sizeReg=scratchReg();
			out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
			out.u8(sizeReg);
			out.u64(parseImm(a.size));
			out.u8(opcodeByte(VMI.VM_MEM_ALLOCATE));
			out.u8(dest);
			out.u8(sizeReg);
		}
		else{
			int sizeReg=regOf(a.size,obj,out,localSlots);
			out.u8(opcodeByte(VMI.VM_MEM_ALLOCATE));
			out.u8(dest);
			out.u8(sizeReg);
		}
		storeToSlotIfSpilled(a.dest,dest,out,localSlots);
	}
	/**
	 * 模块加载时初始化 TLS 异常链：tls[0]=0（链空）。
	 * 必须先于任何 IRExcPush/THROW，否则 TLS 内存未初始化（debug 0xcc）会被当成链顶。
	 */
	private void emitExcInit(Sink out){
		// The language runtime owns the unwind chain. Its head lives in the
		// VM's LANGUAGE_SCRATCH control register, not in VM-internal state.
		int zero=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(zero);
		out.u64(0);
		int old=scratchReg();
		out.u8(opcodeByte(VMI.READ_WRITE_CONTROL_REGISTER));
		out.u8(old);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(zero);
	}
	private void emitExcPush(IRExcPush e,NiuUuObjectFile obj,Sink out){
		int fpR=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_FP));
		out.u8(fpR);
		int spR=scratchReg();
		// ENTER may leave sp below fp-frameSize (it pushes the old fp first),
		// so save the exact sp at the try entry point.
		out.u8(opcodeByte(VMI.LOAD_SP));
		out.u8(spR);
		int tls=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_BASE));
		out.u8(tls);
		out.u8(4);              // BASE_TLS
		// Head of the compiler-owned unwind chain. Read it with a zero
		// source so the CSR is not modified by the read.
		int zero=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(zero);
		out.u64(0);
		int top=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(top);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(zero);
		int base=scratchReg();
		out.u8(opcodeByte(VMI.MULTIPLY_INT_IMM));
		out.u8(base);
		out.u8(top);
		out.s16(EXC_FRAME_SIZE);
		out.u8(opcodeByte(VMI.ADD_INT_IMM));
		out.u8(base);
		out.u8(base);
		out.s16(EXC_CHAIN_BASE);
		out.u8(opcodeByte(VMI.ADD_INT));
		out.u8(base);
		out.u8(base);
		out.u8(tls);
		int hpc=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(hpc);
		int pos=out.size;
		out.u64(0);
		obj.addRelocation(new RelocationInfo(pos,e.handlerLabel,RelocationEntry.RELOC_LABEL,8));
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(base);
		out.u8(hpc);
		out.u16(0);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(base);
		out.u8(spR);
		out.u16(8);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(base);
		out.u8(fpR);
		out.u16(16);
		out.u8(opcodeByte(VMI.ADD_INT_IMM));
		out.u8(top);
		out.u8(top);
		out.s16(1);
		out.u8(opcodeByte(VMI.READ_WRITE_CONTROL_REGISTER));
		out.u8(zero);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(top);
	}
	/**
	 * try 正常完成 / 分发匹配后弹出当前层
	 */
	private void emitExcPop(Sink out){
		int zero=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(zero);
		out.u64(0);
		int top=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(top);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(zero);
		out.u8(opcodeByte(VMI.SUBTRACT_INT_IMM));
		out.u8(top);
		out.u8(top);
		out.s16(1);
		out.u8(opcodeByte(VMI.READ_WRITE_CONTROL_REGISTER));
		out.u8(zero);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(top);
	}
	private void emitExcDispatch(IRExcDispatch d,NiuUuObjectFile obj,Sink out){
		int seq=EXC_SEQ.getAndIncrement();
		String empty="L_exc_empty_"+seq;
		String hwav="L_exc_hwav_"+seq;
		String hwdiv="L_exc_hwdiv_"+seq;
		String sw="L_exc_sw_"+seq;
		String setup="L_exc_setup_"+seq;
		int tls=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_BASE));
		out.u8(tls);
		out.u8(4);              // BASE_TLS
		int zero=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(zero);
		out.u64(0);
		int top=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(top);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(zero);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(top);
		out.s16(0);
		int p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,empty,RelocationEntry.RELOC_LABEL,4));
		int idx=scratchReg();
		out.u8(opcodeByte(VMI.SUBTRACT_INT_IMM));
		out.u8(idx);
		out.u8(top);
		out.s16(1);
		out.u8(opcodeByte(VMI.READ_WRITE_CONTROL_REGISTER));
		out.u8(zero);
		out.u16(LANGUAGE_SCRATCH);
		out.u8(idx);
		int base=scratchReg();
		out.u8(opcodeByte(VMI.MULTIPLY_INT_IMM));
		out.u8(base);
		out.u8(idx);
		out.s16(EXC_FRAME_SIZE);
		out.u8(opcodeByte(VMI.ADD_INT_IMM));
		out.u8(base);
		out.u8(base);
		out.s16(EXC_CHAIN_BASE);
		out.u8(opcodeByte(VMI.ADD_INT));
		out.u8(base);
		out.u8(base);
		out.u8(tls);
		int hpc=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(hpc);
		out.u8(base);
		out.u16(0);
		int sp2=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(sp2);
		out.u8(base);
		out.u16(8);
		int fp2=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(fp2);
		out.u8(base);
		out.u16(16);
		// The VM filled the trap CSRs; the language dispatcher turns them
		// back into the legacy r0 exception ABI used by catch matching.
		int cause=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(cause);
		out.u16(TRAP_CAUSE);
		out.u8(zero);
		int value=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(value);
		out.u16(TRAP_VALUE);
		out.u8(zero);
		int pcCsr=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(pcCsr);
		out.u16(TRAP_PROGRAM_COUNTER);
		out.u8(zero);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(cause);
		out.s16(1);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,hwav,RelocationEntry.RELOC_LABEL,4));
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(cause);
		out.s16(2);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,hwdiv,RelocationEntry.RELOC_LABEL,4));
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(cause);
		out.s16(TRAP_CAUSE_SOFTWARE_EXCEPTION);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,sw,RelocationEntry.RELOC_LABEL,4));
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(cause);
		out.s16(TRAP_CAUSE_SOFTWARE_RERAISE);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,sw,RelocationEntry.RELOC_LABEL,4));
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,setup,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(hwav,out.size);
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(0);
		out.u64(HW_MARKER|HW_AV);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,setup,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(hwdiv,out.size);
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(0);
		out.u64(HW_MARKER|HW_DIV0);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,setup,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(sw,out.size);
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(0);
		out.u8(value);
		obj.labels.put(setup,out.size);
		int mask=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(mask);
		out.u64(TRAP_STATUS_IN_UNWIND);
		int dummy=scratchReg();
		out.u8(opcodeByte(VMI.SET_CONTROL_REGISTER_BITS));
		out.u8(dummy);
		out.u16(4);              // TRAP_STATUS
		out.u8(mask);
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(1);
		out.u8(hpc);
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(2);
		out.u8(sp2);
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(3);
		out.u8(fp2);
		out.u8(opcodeByte(VMI.RETURN_FROM_TRAP));
		obj.labels.put(empty,out.size);
		// 无匹配 catch：模块级 uncaught handler。r0 可能是硬件打包值（HW_MARKER|code）
		// 或软件异常对象；先统一成真异常对象，再间接调用模块注册的 handler，最后 HALT。
		emitUncaughtHandlerCall(d,obj,out);
	}
	/**
	 * try 入口：把 {handler 分发入口, 恢复 sp, fp} 快照压入 TLS 异常链。
	 * 恢复 sp 取 fp - frameSize（帧槽按 ENTER 后 sp 约定，catch 块以 sp+off 访问槽）。
	 */
	/**
	 * 模块级 uncaught handler：把 r0 的异常载荷转成对象（硬件故障 new 对应异常类，
	 * 软件异常 r0 已是对象），然后读模块全局槽，非空则 CALL_INDIRECT(r1=异常对象)，
	 * 最后 HALT。对象化逻辑复用 catch 的"硬件对象化 stub"（header + meta + message=null）。
	 * 类型不存在（库工程/自定义 std）时跳过对象化，handler 收到原始 HW_MARKER 打包值。
	 */
	private void emitUncaughtHandlerCall(IRExcDispatch d,NiuUuObjectFile obj,Sink out){
		int seq=EXC_SEQ.getAndIncrement();
		String objPath="L_uncaught_obj_"+seq;
		String av="L_uncaught_av_"+seq;
		String div="L_uncaught_div_"+seq;
		String call="L_uncaught_call_"+seq;
		String halt="L_uncaught_halt_"+seq;
		// ★ 先查 handler 槽：未注册时直接 HALT，与改动前行为完全一致。
		//   必须先查再构造异常对象——否则每个未捕获硬件故障都会 new 一个异常对象
		//   （泄漏），且在堆损坏时 VM_MEM_ALLOCATE 反复 fault → 递归 trap 死循环。
		//   用 r15（首个 scratch 寄存器）保存 handler，后续不再重置 scratchIdx，
		//   对象化只用 r14 及以下，不会覆盖 handler。
		scratchIdx=0;
		final int H=scratchReg();
		emitLoadGlobalAddr(NiuUuIRGenerator.UNCAUGHT_HANDLER_GLOBAL,H,obj,out);
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(H);
		out.u8(H);
		out.u16(0);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(H);
		out.s16(0);
		int p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,halt,RelocationEntry.RELOC_LABEL,4));
		// 已注册：把 r0 载荷转成异常对象（硬件 new，软件 r0 已是对象）。
		// 对象化逻辑与 catch 的硬件 stub 一致：scratch 逐段重置，避免累计耗尽。
		scratchIdx=0;
		int t=scratchReg();
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(t);
		out.u8(0);
		int marker=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(marker);
		out.u64(HW_MARKER);
		int masked=scratchReg();
		out.u8(opcodeByte(VMI.BITWISE_AND));
		out.u8(masked);
		out.u8(t);
		out.u8(marker);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
		out.u8(masked);
		out.s16(0);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,objPath,RelocationEntry.RELOC_LABEL,4));
		scratchIdx=0;
		int avv=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(avv);
		out.u64(HW_MARKER|HW_AV);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
		out.u8(0);
		out.u8(avv);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,av,RelocationEntry.RELOC_LABEL,4));
		int dv=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(dv);
		out.u64(HW_MARKER|HW_DIV0);
		out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
		out.u8(0);
		out.u8(dv);
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,div,RelocationEntry.RELOC_LABEL,4));
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,av,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(objPath,out.size);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,call,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(av,out.size);
		if(d.avTypeName!=null) emitNewExceptionObject(d.avTypeName,obj,out);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,call,RelocationEntry.RELOC_LABEL,4));
		obj.labels.put(div,out.size);
		if(d.divTypeName!=null) emitNewExceptionObject(d.divTypeName,obj,out);
		obj.labels.put(call,out.size);
		// 读 handler 槽（实际存的是编译器生成的 wrapper：它调用用户 handler 后 release
		// 异常对象，且有自己的栈帧）。trap 上下文没有有效栈帧，不能在这里直接 CALL
		// __rel$obj——wrapper 是普通函数，codegen 会为它生成 ENTER/LEAVE。
		scratchIdx=0;
		int h=scratchReg();
		emitLoadGlobalAddr(NiuUuIRGenerator.UNCAUGHT_HANDLER_GLOBAL,h,obj,out);
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(h);
		out.u8(h);
		out.u16(0);
		// r1 = 异常对象（r0），间接调用 wrapper（签名 (Object)->void）
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(1);
		out.u8(0);
		out.u8(opcodeByte(VMI.CALL_INDIRECT));
		out.u8(h);
		obj.labels.put(halt,out.size);
		out.u8(opcodeByte(VMI.HALT));
	}
	/**
	 * new 一个硬件异常对象（header + meta + message=null），结果放 r0。
	 */
	private void emitNewExceptionObject(String typeName,NiuUuObjectFile obj,Sink out){
		int metaReg=regOf("&a:cm:"+typeName,obj,out,java.util.Collections.emptyMap());
		int sizeReg=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(sizeReg);
		out.u64(32);
		int objReg=scratchReg();
		out.u8(opcodeByte(VMI.VM_MEM_ALLOCATE));
		out.u8(objReg);
		out.u8(sizeReg);
		int one=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(one);
		out.u64(1);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(objReg);
		out.u8(one);
		out.u16(0);
		int zero=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(zero);
		out.u64(0);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(objReg);
		out.u8(zero);
		out.u16(8);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(objReg);
		out.u8(metaReg);
		out.u16(16);
		out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
		out.u8(objReg);
		out.u8(zero);
		out.u16(24);
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(0);
		out.u8(objReg);
	}
	/**
	 * catch 分发：r0 按顺序匹配（硬件 → AV/除零映射；对象 → typeId + 接口表）。
	 * 匹配成功跳转绑定 stub（绑定异常变量）再跳 catch 块；全不匹配跳 propagateLabel。
	 */
	private void emitExcHandler(IRExcHandler h,NiuUuObjectFile obj,Sink out,Map<String,Integer> localSlots){
		int seq=EXC_SEQ.getAndIncrement();
		String L_hw="L_exhw_"+seq;
		String L_end="L_exend_"+seq;
		String L_prop="L_exprop_"+seq;
		// 硬件检测：t = r0 & MARKER，非零 → 硬件路径（对象指针地址 < 2^63，高位恒 0，安全）
		int t0=scratchReg();
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(t0);
		out.u8(0);
		int marker=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
		out.u8(marker);
		out.u64(HW_MARKER);
		int t1=scratchReg();
		out.u8(opcodeByte(VMI.BITWISE_AND));
		out.u8(t1);
		out.u8(t0);
		out.u8(marker);
		out.u8(opcodeByte(VMI.JUMP_IF_NON_ZERO));
		out.u8(t1);
		int p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,L_hw,RelocationEntry.RELOC_LABEL,4));
		// ===== 对象路径：cm = [r0+16] ClassMeta；tid = [cm+0] type_id =====
		int cm=scratchReg();
		out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
		out.u8(cm);
		out.u8(0);
		out.u8(opcodeByte(VMI.ADD_INT_IMM));
		out.u8(cm);
		out.u8(cm);
		out.s16(16);
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(cm);
		out.u8(cm);
		out.u16(0);
		int tid=scratchReg();
		out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
		out.u8(tid);
		out.u8(cm);
		out.u16(0);
		for(int i=0;i<h.catches.size();i++){
			IRExcHandler.CatchInfo ci=h.catches.get(i);
			String ck="L_exck_"+seq+"_"+i;
			obj.labels.put(ck,out.size);
			String ckNext=i+1<h.catches.size()?"L_exck_"+seq+"_"+(i+1):L_prop;
			// ★ 2026-11-04：对象路径跳"对象绑定 stub"（r0 已是异常对象，直接绑变量，
			// 不再走硬件对象化）；硬件路径跳"硬件对象化 stub"。原共享 stub 会让
			// throw 的对象异常（如 AAE）被 catch(Exception) 匹配后错误地 new 一个
			// message=null 的新对象覆盖 r0（getMessage 变 null，原对象 ARC 失衡 → double free）。
			String stub="L_exstub_obj_"+seq+"_"+i;
			if(ci.typeName==null||ci.matchesObject){
				// catch-all / catch(Object)：总是匹配
				out.u8(opcodeByte(VMI.JUMP));
				p=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
			}
			else{
				int ttype=scratchReg();
				out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
				out.u8(ttype);
				out.u64(ci.typeId);
				out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
				out.u8(tid);
				out.u8(ttype);
				p=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
				if(ci.isInterface){
					// 接口表遍历：[cm+48] interfaces 数组，interface_id 0 终止
					String loop="L_exif_"+seq+"_"+i;
					int ifp=scratchReg();
					out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
					out.u8(ifp);
					out.u8(cm);
					out.u8(opcodeByte(VMI.ADD_INT_IMM));
					out.u8(ifp);
					out.u8(ifp);
					out.s16(48);
					out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
					out.u8(ifp);
					out.u8(ifp);
					out.u16(0);
					obj.labels.put(loop,out.size);
					int id=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
					out.u8(id);
					out.u8(ifp);
					out.u16(0);
					out.u8(opcodeByte(VMI.JUMP_IF_EQUAL_IMM));
					out.u8(id);
					out.s16(0);
					p=out.size;
					out.u32(0);
					obj.addRelocation(new RelocationInfo(p,ckNext,RelocationEntry.RELOC_LABEL,4));
					out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
					out.u8(id);
					out.u8(ttype);
					p=out.size;
					out.u32(0);
					obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
					out.u8(opcodeByte(VMI.ADD_INT_IMM));
					out.u8(ifp);
					out.u8(ifp);
					out.s16(16);
					out.u8(opcodeByte(VMI.JUMP));
					p=out.size;
					out.u32(0);
					obj.addRelocation(new RelocationInfo(p,loop,RelocationEntry.RELOC_LABEL,4));
				}
			}
		}
		// 对象路径全不匹配 → 传播
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,L_prop,RelocationEntry.RELOC_LABEL,4));
		// ===== 硬件路径 =====
		obj.labels.put(L_hw,out.size);
		// 硬件路径与对象路径互斥（marker 检测已分流），重置 scratch 编号避免累计耗尽
		scratchIdx=0;
		for(int i=0;i<h.catches.size();i++){
			IRExcHandler.CatchInfo ci=h.catches.get(i);
			String stub="L_exstub_hw_"+seq+"_"+i;
			if(ci.typeName==null||ci.matchesObject){
				out.u8(opcodeByte(VMI.JUMP));
				p=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
				// ★ 2026-11-04：总是匹配的 catch 匹配一切硬件故障，后续 AV/DIV0 检查不生成
				// （原 else-if 结构此处自然短路；改独立 if 后需显式 continue）。
				continue;
			}
			if(ci.matchesAV){
				int av=scratchReg();
				out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
				out.u8(av);
				out.u64(HW_MARKER|HW_AV);
				out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
				out.u8(0);
				out.u8(av);
				p=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
			}
			if(ci.matchesDiv0){
				// ★ 2026-11-04：独立 if（原 else-if 链）：catch(Exception) 这类祖先接口
				// mAV 与 mDiv 同时为真，else-if 只生成 AV 匹配，除零（DIV0）被短路漏配，
				// 导致 catch(Exception) 捕获不到 divide(1,0)。改独立 if 后两种硬件故障都匹配。
				int dv=scratchReg();
				out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
				out.u8(dv);
				out.u64(HW_MARKER|HW_DIV0);
				out.u8(opcodeByte(VMI.JUMP_IF_EQUAL));
				out.u8(0);
				out.u8(dv);
				p=out.size;
				out.u32(0);
				obj.addRelocation(new RelocationInfo(p,stub,RelocationEntry.RELOC_LABEL,4));
			}
			// 具体类型 catch（非 AV/div0/兜底）不匹配硬件，落空到下一个
		}
		// 硬件路径全不匹配 → 传播
		obj.labels.put(L_end,out.size);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,L_prop,RelocationEntry.RELOC_LABEL,4));
		// ===== 传播汇聚 =====
		// 这里**不能** PUSH r0：传播路径随后要跑 finally 与作用域释放，全是 sp 相对槽
		// 访问，压栈会让每个槽偏移 8 字节（释放到错位的地址）。异常值改由 IR 侧用
		// IRMoveR0 存进专用槽（不动 sp），重抛前再取回 r0。
		obj.labels.put(L_prop,out.size);
		out.u8(opcodeByte(VMI.JUMP));
		p=out.size;
		out.u32(0);
		obj.addRelocation(new RelocationInfo(p,h.propagateLabel,RelocationEntry.RELOC_LABEL,4));
		// ===== 对象绑定 stub（对象异常：r0 已是异常对象，直接绑变量）=====
		for(int i=0;i<h.catches.size();i++){
			IRExcHandler.CatchInfo ci=h.catches.get(i);
			obj.labels.put("L_exstub_obj_"+seq+"_"+i,out.size);
			// 各 stub 是互斥入口（匹配 JUMP 直达），重置 scratch 编号避免累计耗尽
			scratchIdx=0;
			if(ci.rawOperand!=null){
				// C-149：先把原始 r0（装箱对象）存进隐藏槽 —— 拆箱会读 [r0+off]，
				// 但 r0 本身随后会被后面的调用覆盖，所以必须先留一份给块尾释放。
				out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
				out.s16(localSlots.get(ci.rawOperand));
				out.u8(0);
			}
			if(ci.varOperand!=null){
				int off=localSlots.get(ci.varOperand);
				if(ci.unboxOffset>=0){
					// 拆箱：t = [r0 + unboxOffset] → 槽
					int t=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
					out.u8(t);
					out.u8(0);
					out.u16(ci.unboxOffset);
					out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
					out.s16(off);
					out.u8(t);
				}
				else{
					out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
					out.s16(off);
					out.u8(0);       // [sp+off] = r0
				}
			}
			out.u8(opcodeByte(VMI.JUMP));
			p=out.size;
			out.u32(0);
			obj.addRelocation(new RelocationInfo(p,ci.catchLabel,RelocationEntry.RELOC_LABEL,4));
		}
		// ===== 硬件对象化 stub（硬件故障：MARKER → 真异常对象）=====
		for(int i=0;i<h.catches.size();i++){
			IRExcHandler.CatchInfo ci=h.catches.get(i);
			obj.labels.put("L_exstub_hw_"+seq+"_"+i,out.size);
			// 各 stub 是互斥入口（匹配 JUMP 直达），重置 scratch 编号避免累计耗尽
			scratchIdx=0;
			if(ci.varOperand!=null){
				int off=localSlots.get(ci.varOperand);
				if(ci.hwTypeName!=null){
					// A5：硬件故障对象化——新建异常对象（头 + meta + message=null）作为 r0，
					// catch 变量绑定真对象（字段/方法可访问），不再是 HW_MARKER|code 打包值。
					int metaReg=regOf("&a:cm:"+ci.hwTypeName,obj,out,localSlots);
					int sizeReg=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
					out.u8(sizeReg);
					out.u64(ci.hwSize>0?ci.hwSize:24);
					int objReg=scratchReg();
					out.u8(opcodeByte(VMI.VM_MEM_ALLOCATE));
					out.u8(objReg);
					out.u8(sizeReg);
					int one=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
					out.u8(one);
					out.u64(1);
					out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
					out.u8(objReg);
					out.u8(one);
					out.u16(0);        // refcount
					int zero=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_IMM_64_TO_REG));
					out.u8(zero);
					out.u64(0);
					out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
					out.u8(objReg);
					out.u8(zero);
					out.u16(8);        // 保留
					out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
					out.u8(objReg);
					out.u8(metaReg);
					out.u16(16);       // meta
					out.u8(opcodeByte(VMI.STORE_REG_TO_MEM_64));
					out.u8(objReg);
					out.u8(zero);
					out.u16(24);       // message=null（AV/Arithmetic 首个字段）
					out.u8(opcodeByte(VMI.MOVE_BETWEEN_REG));
					out.u8(0);
					out.u8(objReg);    // r0 = 异常对象
					out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
					out.s16(off);
					out.u8(0);
				}
				else if(ci.unboxOffset>=0){
					// 拆箱：t = [r0 + unboxOffset] → 槽
					int t=scratchReg();
					out.u8(opcodeByte(VMI.LOAD_MEM_TO_REG_64));
					out.u8(t);
					out.u8(0);
					out.u16(ci.unboxOffset);
					out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
					out.s16(off);
					out.u8(t);
				}
				else{
					// 旧行为：hwTypeName 缺失（std 未编译）时绑 HW_MARKER|code 打包值
					out.u8(opcodeByte(VMI.STORE_TO_STACK_POINTER));
					out.s16(off);
					out.u8(0);       // [sp+off] = r0
				}
			}
			out.u8(opcodeByte(VMI.JUMP));
			p=out.size;
			out.u32(0);
			obj.addRelocation(new RelocationInfo(p,ci.catchLabel,RelocationEntry.RELOC_LABEL,4));
		}
	}
	/**
	 * 重抛：popFirst 时先 POP r0（传播路径 finally 前的保护压栈），再 RETHROW 向 trap_entry 传播
	 */
	private void emitRethrow(IRRethrow r,Sink out){
		if(r.popFirst){
			out.u8(opcodeByte(VMI.POP));
			out.u8(0);
		}
		// RETHROW keeps the exception payload in r0 and raises it again
		// through the normal software-trap path.
		out.u8(opcodeByte(VMI.RAISE_SOFTWARE_EXCEPTION));
		out.u8(0);
		out.u16(TRAP_CAUSE_SOFTWARE_RERAISE);
	}
	private int opcodeByte(VMI op){
		Map<VMI,Integer> opcodes=compiler.instruction.getOpCodes();
		if(opcodes==null){
			throw new RuntimeException("指令映射表未加载");
		}
		Integer code=opcodes.get(op);
		if(code==null){
			throw new RuntimeException("未找到操作码: "+op);
		}
		return code;
	}
	// ============================================================
	// 字节流
	// ============================================================
	private abstract static class Sink{
		int size;
		void u8(int v){raw(v&0xFF);}
		abstract void raw(int b);
		void s16(int v){u16(v&0xFFFF);}
		void u16(int v){
			raw((v>>8)&0xFF);
			raw(v&0xFF);
		}
		void u32(int v){
			raw((v>>24)&0xFF);
			raw((v>>16)&0xFF);
			raw((v>>8)&0xFF);
			raw(v&0xFF);
		}
		void u64(long v){for(int i=7;i>=0;i--) raw((int)((v>>(i*8))&0xFF));}
	}
	private static class CountingSink extends Sink{
		@Override
		void raw(int b){size++;}
	}
	private static class ByteSink extends Sink{
		final ByteArrayOutputStream baos=new ByteArrayOutputStream();
		@Override
		void raw(int b){
			baos.write(b);
			size++;
		}
		byte[] toByteArray(){return baos.toByteArray();}
	}
	private static class Addr{
		final int base;
		final int offset;
		Addr(int base,int offset){
			this.base=base;
			this.offset=offset;
		}
	}
}
