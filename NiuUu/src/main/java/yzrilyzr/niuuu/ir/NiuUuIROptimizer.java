package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.ir.inst.*;

import java.util.*;

import static yzrilyzr.niuuu.ir.NiuUuIRUtils.baseOfAddr;
import static yzrilyzr.niuuu.ir.NiuUuIRUtils.instDest;
import static yzrilyzr.niuuu.ir.NiuUuIRUtils.instHasSideEffect;
import static yzrilyzr.niuuu.ir.NiuUuIRUtils.instOperands;

/**
 * IR 层优化管线（原 NiuUuIRGenerator 内的优化 pass 集合，拆分独立）：
 * <ol>
 *   <li>死代码消除（DCE）：删结果未使用且无副作用的纯算术/比较/转换/MOVE</li>
 *   <li>ARC 借用消除：只读引用的 retain/release 原子操作成对删除</li>
 *   <li>死块清理：借用消除后残留的空块条件跳转删除</li>
 *   <li>只读局部寄存器化：单/多赋值 MOVE 局部变量提升为临时（寄存器）</li>
 *   <li>循环不变量提升：安全 LOAD 提升到循环头之前</li>
 * </ol>
 * 全部为无状态静态方法；入口 {@link #optimize(NiuUuIRCodeBlock)} /
 */
public final class NiuUuIROptimizer{
	// ============================================================
	// 只读局部引用寄存器化：把「MOVE 定义、只读使用、不逃逸」的 %l_X（局部变量）
	// 重命名为新临时 %t（寄存器），消除对象生成器每次使用时的栈槽 LOAD。
	// 命中如 `var s: Sphere = spheres[si];` 后只读 s.cx/s.cy/... 的模式：
	// 字段访问从 [槽LOAD + 内存LOAD] 两条变为 [内存LOAD] 一条。
	// 多赋值（循环变量/累加器）也可提升：NiuUuObjectGenerator.allocateTemps 已做
	// 循环感知（跨迭代活跃扩展），多赋值临时可安全寄存器化。
	// ============================================================
	// 并行编译（同 JVM 内多个项目同时跑）会同时自增，必须是原子的：
	// 名字重复只影响可读性不影响正确性，但非原子的 ++ 会丢更新、极端情况下让
	// 调试输出对不上号。
	private static final java.util.concurrent.atomic.AtomicInteger promoteCounter=
			new java.util.concurrent.atomic.AtomicInteger();
	private NiuUuIROptimizer(){}
	// ============================================================
	// 入口
	// ============================================================
	public static void optimize(NiuUuIRCodeBlock f){
		f.irInstructions=deadCodeEliminate(f.irInstructions);
		eliminateBorrowedRetains(f.irInstructions);
		eliminateDeadEmptyBranches(f.irInstructions);
		mergeTailReturns(f.irInstructions);
		promoteReadonlyLocals(f);
		hoistLoopInvariants(f.irInstructions);
	}
	// ============================================================
	// 死代码消除（DCE）：临时变量 %tN 单次赋值，反向一遍即可收敛；
	// 有副作用/跳转/标签/返回的指令一律保留。
	// 循环尾缺陷：反向单遍不传播跳转目标的活跃性，循环体末尾定义的值
	// 若只在循环头使用（如接口表遍历 p=p+16 → load [p]），会被误删，
	// 随后 LICM 把 load 当循环不变量提升 → 死循环。保守修复：jump 之前的
	// 指令（到上一个标签为止）全部保留（只是少删死代码，不引入错误）。
	// ============================================================
	private static ArrayList<IRInstruction> deadCodeEliminate(List<IRInstruction> insts){
		Set<String> live=new HashSet<>();
		ArrayList<IRInstruction> out=new ArrayList<>(insts.size());
		boolean keepAll=false;   // 反向扫描遇到 jump 后：保留直到上一个标签的所有指令
		for(int i=insts.size()-1;i>=0;i--){
			IRInstruction inst=insts.get(i);
			if(inst instanceof IRJump||inst instanceof IRConditionalJump) keepAll=true;
			if(inst instanceof IRLabel) keepAll=false;
			boolean keep=instHasSideEffect(inst);
			if(keepAll) keep=true;
			String dest=instDest(inst);
			if(dest!=null&&live.contains(dest)) keep=true;
			// 目标为变量/参数/全局（%l_/%p/@）的赋值保留：存储语义 + 可多次赋值/跨块活跃
			if(inst instanceof IRAssign a&&a.dest!=null&&!a.dest.startsWith("%t")) keep=true;
			if(keep){
				out.add(inst);
				for(String op: instOperands(inst)){
					if(op==null) continue;
					String b=op;
					int plus=b.indexOf('+');
					if(plus>0) b=b.substring(0,plus);
					live.add(b);
				}
			}
		}
		Collections.reverse(out);
		return out;
	}
	// ============================================================
	// ARC 借用消除：从数组元素/函数返回读出的引用若只被只读使用（字段读/纯运算/MOVE），
	// 删除其 retain/release 的 atomicAdd（引用计数不增不减，安全借用，省 2 次原子操作/处）。
	// 只删成对的 atomicAdd 指令；同时清理 release 链残留（空块落到 free 链会误 free）。
	// ============================================================
	private static void eliminateBorrowedRetains(ArrayList<IRInstruction> insts){
		// 收集 retain（#1）与 release（#-1）的引用基址
		Set<String> retained=new HashSet<>();
		Set<String> released=new HashSet<>();
		for(IRInstruction inst: insts){
			if(inst instanceof IRAtomicAdd aa){
				String base=baseOfAddr(aa.addr);
				if(base!=null){
					if("#1".equals(aa.delta)) retained.add(base);
					else if("#-1".equals(aa.delta)) released.add(base);
				}
			}
		}
		if(retained.isEmpty()||released.isEmpty()) return;
		// 预扫描：release 块标签 → 外层跳转（labelTrue==release 块）的 labelFalse（rels 块）。
		// 删除 release 的 CEQ/跳转后，空 release 块会直接落到 free 链（对象被误 free），
		// 需要在空块处插入 jump rels 跳过 free 链。
		Map<String,String> relBlockToRels=new HashMap<>();
		String lastLabel=null;
		for(IRInstruction it: insts){
			if(it instanceof IRLabel l){
				lastLabel=l.name;
			}
			else if(it instanceof IRAtomicAdd aa&&"#-1".equals(aa.delta)&&lastLabel!=null){
				for(IRInstruction jt: insts){
					if(jt instanceof IRConditionalJump j&&lastLabel.equals(j.labelTrue)&&j.labelFalse!=null){
						relBlockToRels.put(lastLabel,j.labelFalse);
						break;
					}
				}
			}
		}
		// 已被判定可借用的值集（避免重复遍历）
		Set<Set<String>> done=new HashSet<>();
		for(String v: retained){
			Set<String> closure=sameValueClosure(v,insts);
			// 同值集里必须同时有 retain 和 release 才成对可删
			boolean hasRet=false, hasRel=false;
			for(String n: closure){
				if(retained.contains(n)) hasRet=true;
				if(released.contains(n)) hasRel=true;
			}
			if(!hasRet||!hasRel) continue;
			if(done.contains(closure)) continue;
			done.add(closure);
			if(!borrowSafe(closure,insts)) continue;
			// 删除闭包内的 retain/release atomicAdd；release 后紧跟的
			// CEQ（IRAssign）与条件跳转（IRConditionalJump）也删（引用已删的旧值，
			// 残留会让 VM 用垃圾值判断 → 可能误 free）。
			for(int i=0;i<insts.size();i++){
				IRInstruction inst=insts.get(i);
				if(inst instanceof IRAtomicAdd aa){
					String base=baseOfAddr(aa.addr);
					if(base==null||!closure.contains(base)) continue;
					if("#1".equals(aa.delta)){
						insts.remove(i);
						i--;
					}
					else if("#-1".equals(aa.delta)){
						insts.remove(i);   // atomicAdd
						int removed=0;
						while(i<insts.size()&&removed<2){
							IRInstruction n=insts.get(i);
							if(n instanceof IRAssign||n instanceof IRConditionalJump){
								insts.remove(i);
								removed++;
							}
							else{
								break;
							}
						}
						// 空 release 块会落到 free 链 → 插入 jump 到 rels 块跳过 free 链，
						// 并删除孤立的 free 链（jump 后到 rels 标签之间的指令，无入口不可达）
						String relBlock=null;
						for(int k=i-1;k>=0;k--){
							if(insts.get(k) instanceof IRLabel l){
								relBlock=l.name;
								break;
							}
						}
						String rels=relBlockToRels.get(relBlock);
						if(rels!=null){
							insts.add(i,new IRJump(rels));
							i++;
							int k=i;
							while(k<insts.size()){
								IRInstruction n=insts.get(k);
								if(n instanceof IRLabel l&&l.name.equals(rels)) break;
								insts.remove(k);
							}
							i=k-1;
						}
						// 删除外层检查（if cond goto relBlock else rels —— release 已删，检查无意义）
						// 与只被它使用的条件计算（CNE #0）
						for(int m=0;m<insts.size();m++){
							IRInstruction it=insts.get(m);
							if(it instanceof IRConditionalJump j&&relBlock!=null&&relBlock.equals(j.labelTrue)){
								String cond=j.condition;
								insts.remove(m);
								if(cond!=null){
									for(int n=0;n<insts.size();n++){
										IRInstruction nn=insts.get(n);
										if(nn instanceof IRAssign a&&cond.equals(a.dest)){
											insts.remove(n);
											break;
										}
									}
								}
								break;
							}
						}
						i--;
					}
				}
			}
		}
	}
	// ============================================================
	// 死块清理：ARC 借用消除后残留的「空块条件跳转」——
	// 条件跳转两个分支等效（labelTrue 是空标签，紧随 labelFalse）且 labelTrue 无其他引用
	// → 删除跳转、空标签与只被该跳转使用的条件计算（如 CNE #0 null 检查）。
	// ============================================================
	private static void eliminateDeadEmptyBranches(ArrayList<IRInstruction> insts){
		boolean changed=true;
		while(changed){
			changed=false;
			Map<String,Integer> refs=new HashMap<>();
			for(IRInstruction inst: insts){
				if(inst instanceof IRConditionalJump j){
					refs.merge(j.labelTrue,1,Integer::sum);
					if(j.labelFalse!=null) refs.merge(j.labelFalse,1,Integer::sum);
				}
				else if(inst instanceof IRJump j){
					refs.merge(j.label,1,Integer::sum);
				}
			}
			Map<String,Integer> pos=new HashMap<>();
			for(int i=0;i<insts.size();i++){
				if(insts.get(i) instanceof IRLabel l) pos.put(l.name,i);
			}
			for(int i=0;i<insts.size();i++){
				IRInstruction inst=insts.get(i);
				if(!(inst instanceof IRConditionalJump j)||j.labelFalse==null) continue;
				Integer pt=pos.get(j.labelTrue);
				Integer pf=pos.get(j.labelFalse);
				if(pt==null||pf==null||pt>=pf) continue;
				// labelTrue 与 labelFalse 之间全是标签（空块）
				boolean empty=true;
				for(int k=pt+1;k<pf;k++){
					if(!(insts.get(k) instanceof IRLabel)){
						empty=false;
						break;
					}
				}
				if(!empty) continue;
				if(refs.getOrDefault(j.labelTrue,0)!=1) continue;
				// 删除空标签（refs==1 已保证只被本跳转引用；标签在跳转之后，删除不影响 i）
				for(int k=0;k<insts.size();k++){
					if(insts.get(k) instanceof IRLabel l&&l.name.equals(j.labelTrue)){
						insts.remove(k);
						break;
					}
				}
				// 删除跳转
				insts.remove(i);
				// 删除死条件：cond 只被本跳转使用 → 删其定义
				String cond=j.condition;
				if(cond!=null&&cond.startsWith("%t")){
					int uses=0;
					for(IRInstruction it: insts){
						for(String op: instOperands(it)){
							if(op!=null&&cond.equals(baseOfAddr(op))) uses++;
						}
					}
					if(uses==0){
						for(int k=0;k<insts.size();k++){
							IRInstruction it=insts.get(k);
							if(it instanceof IRAssign a&&cond.equals(a.dest)){
								insts.remove(k);
								break;
							}
						}
					}
				}
				changed=true;
				break;   // 位置变化，重算
			}
		}
	}
	// ============================================================
	// MOVE-return 下沉（尾返回直通）：
	// 形态：`L_ret: return %t`（块仅含标签与 return，无 ARC），%t 由各前驱
	//   末尾的 MOVE 定义：
	//     - jump 前驱：`%t = %src MOVE; jump L_ret`   → `return %src`
	//     - fall-through 前驱：`%t = %src MOVE` 紧跟 L_ret → 删 MOVE，
	//       块 return 改 `return %src`（fall-through 执行流不变）
	//   全部前驱处理后 L_ret 无引用则删块。
	// 省去结果临时量经栈槽中转的 store+load 与合并块的 jump/load
	// （fib 递归每层省 ~3 条）。保守：块含 atomicAdd（ARC）、%t 有其他 use、
	// 前驱形态不匹配时跳过。
	// ============================================================
	private static void mergeTailReturns(ArrayList<IRInstruction> insts){
		boolean changed=true;
		while(changed){
			changed=false;
			for(int i=insts.size()-1;i>=0;i--){
				if(!(insts.get(i) instanceof IRReturn r)||r.value==null) continue;
				String v=baseOfAddr(r.value);
				if(v==null) continue;
				// 当前块标签（i 前最近 IRLabel）与块首
				String curLabel=null;
				int i0=-1;
				for(int k=i;k>=0;k--){
					if(insts.get(k) instanceof IRLabel lb){
						curLabel=lb.name;
						i0=k;
						break;
					}
				}
				if(curLabel==null||i0<0) continue;
				// 块仅含"标签 + return"（标签后紧跟 return，无其他指令）
				if(i0+1!=i) continue;
				// %t 无其他 use（定义与当前 return 之外）
				boolean safeUse=true;
				for(int j=0;j<insts.size();j++){
					if(j==i) continue;
					IRInstruction t=insts.get(j);
					if(t instanceof IRAssign a&&a.op==IRBinaryOp.MOVE&&v.equals(a.dest)) continue;
					for(String op: instOperands(t)){
						if(v.equals(baseOfAddr(op))){
							safeUse=false;
							break;
						}
					}
					if(!safeUse) break;
				}
				if(!safeUse) continue;
				// 收集 %t 的定义与前驱：
				//  - jumpDefs：MOVE 且紧跟 jump 到 curLabel
				//  - fallDefs：MOVE 且是 curLabel 标签的前一条（fall-through）
				//  - jumpsTo：所有跳到 curLabel 的 jump
				List<Integer> jumpDefs=new ArrayList<>();
				List<Integer> fallDefs=new ArrayList<>();
				List<Integer> jumpsTo=new ArrayList<>();
				boolean allOk=true;
				for(int j=0;j<insts.size();j++){
					IRInstruction t=insts.get(j);
					if(t instanceof IRJump jj&&curLabel.equals(jj.label)) jumpsTo.add(j);
					if(t instanceof IRAssign a&&a.op==IRBinaryOp.MOVE&&v.equals(a.dest)){
						if(j+1<insts.size()&&insts.get(j+1) instanceof IRJump jj
						   &&curLabel.equals(jj.label)){jumpDefs.add(j);}
						else if(j+1==i0){fallDefs.add(j);}
						else{
							allOk=false;
							break;
						}
					}
				}
				if(!allOk||(jumpDefs.isEmpty()&&fallDefs.isEmpty())) continue;
				// jumpDefs 的 jump 必须恰好等于所有跳到 curLabel 的 jump（无其他引用）
				if(jumpsTo.size()!=jumpDefs.size()) continue;
				boolean match=true;
				for(int dj: jumpDefs){
					if(!jumpsTo.contains(dj+1)){
						match=false;
						break;
					}
				}
				if(!match) continue;
				// 执行（索引大的先）：
				// 1) fall-through 前驱：删 MOVE（i0-1），块 return 值改 src
				String fallSrc=null;
				if(!fallDefs.isEmpty()){
					int fd=fallDefs.get(0);
					IRAssign fa=(IRAssign)insts.get(fd);
					fallSrc=fa.src1;
					insts.set(i,new IRReturn(fallSrc));
					insts.remove(fd);
					// 注意：fd==i0-1，remove 后 i0 索引不变（fd < i0）
				}
				// 2) jump 前驱：删 MOVE、jump → return src（dj < i0，索引未变，从大到小）
				Collections.sort(jumpDefs,Collections.reverseOrder());
				for(int dj: jumpDefs){
					IRAssign a=(IRAssign)insts.get(dj);
					insts.set(dj+1,new IRReturn(a.src1));
					insts.remove(dj);
				}
				// 3) 无 fall-through 前驱时 L_ret 无前驱（jump 全下沉），删块
				if(fallDefs.isEmpty()){
					// 此时 i 的索引可能已变（jumpDefs 处理在 i0 之前，不影响 i/i0）
					insts.remove(i);
					insts.remove(i0);
				}
				changed=true;
				break;   // 一次处理一个 return，重新扫描
			}
		}
	}
	private static void promoteReadonlyLocals(NiuUuIRCodeBlock f){
		List<IRInstruction> insts=f.irInstructions;
		Map<String,Integer> defCount=new HashMap<>();
		Set<String> unsafe=new HashSet<>();
		for(IRInstruction inst: insts){
			if(inst instanceof IRAssign a&&a.dest!=null&&a.dest.startsWith("%l_")){
				defCount.merge(a.dest,1,Integer::sum);
			}
			if(inst instanceof IRMemoryOp m&&m.op==IRMemoryOp.MemoryOp.STORE){
				String b=baseOfAddr(m.address);
				if(b!=null&&b.startsWith("%l_")) unsafe.add(b);   // 写对象 → 保守不提升
			}
			if(inst instanceof IRCall c){
				for(String a: c.args){
					String b=baseOfAddr(a);
					if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
				}
			}
			if(inst instanceof IRCallNative c){
				for(String a: c.args){
					String b=baseOfAddr(a);
					if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
				}
			}
			if(inst instanceof IRCallIndirect c){
				for(String a: c.args){
					String b=baseOfAddr(a);
					if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
				}
			}
			if(inst instanceof IRReturn r){
				if(r.value!=null){
					String b=baseOfAddr(r.value);
					if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
				}
			}
			if(inst instanceof IRFree fr){
				String b=baseOfAddr(fr.operand);
				if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
			}
			// throw / r0↔槽搬运 / 取地址 的操作数是**内存槽**语义（代码生成按 sp 偏移
			// 直接存取），提升成寄存器临时（%tP*）会让定义与使用脱钩：
			// `throw %l_x` 由 IRThrow 读槽，若前面的 `%l_x = ... MOVE` 被改名成 %tP，
			// 槽永不被写 → 抛出去的是垃圾指针（跨模块 throw 静默 halt 的直接原因）。
			if(inst instanceof IRThrow th){
				String b=baseOfAddr(th.value);
				if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
			}
			if(inst instanceof IRMoveR0 mr){
				String b=baseOfAddr(mr.slot);
				if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
			}
			if(inst instanceof IRAddrOf ao){
				String b=baseOfAddr(ao.src);
				if(b!=null&&b.startsWith("%l_")) unsafe.add(b);
			}
			if(inst instanceof IRMemCopy mc){
				String db=baseOfAddr(mc.dst);
				String sb=baseOfAddr(mc.src);
				if(db!=null&&db.startsWith("%l_")) unsafe.add(db);
				if(sb!=null&&sb.startsWith("%l_")) unsafe.add(sb);
			}
			if(inst instanceof IRMemSet ms){
				String db=baseOfAddr(ms.dst);
				if(db!=null&&db.startsWith("%l_")) unsafe.add(db);
				// value/size 也保守不提升：promoteReadonlyLocals 不会重写 IRMemSet 的操作数
				String vb=baseOfAddr(ms.value);
				if(vb!=null&&vb.startsWith("%l_")) unsafe.add(vb);
				String sb=baseOfAddr(ms.size);
				if(sb!=null&&sb.startsWith("%l_")) unsafe.add(sb);
			}
			// ★ IRAtomicAdd 的 addr 是**槽值当指针**（retain/release 的对象头地址）：
			//   提升成 %tP 后下面的改名清单不覆盖 IRAtomicAdd → 槽永不被写，
			//   atomic_add 打未初始化帧槽的垃圾值（实测 WeakRef 内建 + __arc_rhs
			//   隐藏局部 → LinkedListTest 崩溃）。保守不提升。
			if(inst instanceof IRAtomicAdd aa){
				String ab=baseOfAddr(aa.addr);
				if(ab!=null&&ab.startsWith("%l_")) unsafe.add(ab);
				String db=baseOfAddr(aa.delta);
				if(db!=null&&db.startsWith("%l_")) unsafe.add(db);
			}
			if(inst instanceof IRAlloc al){
				String sb=baseOfAddr(al.size);
				if(sb!=null&&sb.startsWith("%l_")) unsafe.add(sb);
			}
		}
		for(Map.Entry<String,Integer> e: defCount.entrySet()){
			String v=e.getKey();
			if(e.getValue()==0||unsafe.contains(v)) continue;
			// 所有定义必须是 MOVE（循环变量/累加器/引用别名：%l_X = 值 MOVE）
			boolean allMove=true;
			for(IRInstruction inst: insts){
				if(inst instanceof IRAssign a&&v.equals(a.dest)&&a.op!=IRBinaryOp.MOVE){
					allMove=false;
					break;
				}
			}
			if(!allMove) continue;
			String t="%tP"+(promoteCounter.getAndIncrement());
			for(int i=0;i<insts.size();i++){
				IRInstruction inst=insts.get(i);
				if(inst instanceof IRAssign a&&v.equals(a.dest)){
					// 不能直接改 final 字段 → 替换整条指令
					IRAssign na=new IRAssign(t,a.op,a.src1,a.src2,a.src3,a.type);
					insts.set(i,na);
				}
				else if(inst instanceof IRMemoryOp m){
					String ab=renameOperand(m.address,v,t);
					String vb=renameOperand(m.value,v,t);
					String db=renameOperand(m.dest,v,t);
					if(!equalsOrNull(ab,m.address)||!equalsOrNull(vb,m.value)||!equalsOrNull(db,m.dest)){
						insts.set(i,new IRMemoryOp(m.op,ab,vb,db,m.type));
					}
				}
				else if(inst instanceof IRConditionalJump j){
					String c=renameOperand(j.condition,v,t);
					String l=renameOperand(j.cmpLhs,v,t);
					String r=renameOperand(j.cmpRhs,v,t);
					if(!equalsOrNull(c,j.condition)||!equalsOrNull(l,j.cmpLhs)||!equalsOrNull(r,j.cmpRhs)){
						insts.set(i,new IRConditionalJump(c,j.labelTrue,j.labelFalse,j.cmpOp,l,r));
					}
				}
				else if(inst instanceof IRAssign a){
					String s1=renameOperand(a.src1,v,t);
					String s2=renameOperand(a.src2,v,t);
					String s3=renameOperand(a.src3,v,t);
					if(!equalsOrNull(s1,a.src1)||!equalsOrNull(s2,a.src2)||!equalsOrNull(s3,a.src3)){
						insts.set(i,new IRAssign(a.dest,a.op,s1,s2,s3,a.type));
					}
				}
				else if(inst instanceof IRReturn r){
					String val=renameOperand(r.value,v,t);
					if(!equalsOrNull(val,r.value)) insts.set(i,new IRReturn(val));
				}
			}
		}
	}
	private static void hoistLoopInvariants(ArrayList<IRInstruction> insts){
		int total=0;
		boolean changed=true;
		while(changed){
			changed=false;
			for(int i=0;i<insts.size();i++){
				IRInstruction inst=insts.get(i);
				int header=-1;
				if(inst instanceof IRJump j){
					int t=labelPos(insts,j.label);
					if(t>=0&&t<i) header=t;
				}
				else if(inst instanceof IRConditionalJump j){
					int t=labelPos(insts,j.labelTrue);
					if(t>=0&&t<i) header=t;
				}
				if(header>=0){
					int n=hoistBody(insts,header,i);
					if(n>0){
						total+=n;
						changed=true;
						break;
					}
				}
			}
		}
	}
	/**
	 * 沿 MOVE 链收集同一引用值的所有名字（%tN ↔ %l_ 互连）
	 */
	private static Set<String> sameValueClosure(String v,List<IRInstruction> insts){
		Set<String> s=new HashSet<>();
		s.add(v);
		boolean changed=true;
		while(changed){
			changed=false;
			for(IRInstruction inst: insts){
				if(inst instanceof IRAssign a&&a.op==IRBinaryOp.MOVE){
					String sb=baseOfAddr(a.src1);
					if(a.dest!=null&&sb!=null&&s.contains(sb)
					   &&(a.dest.startsWith("%t")||a.dest.startsWith("%l_"))){
						if(s.add(a.dest)) changed=true;
					}
					if(a.dest!=null&&s.contains(a.dest)&&sb!=null){
						if(s.add(sb)) changed=true;
					}
				}
			}
		}
		return s;
	}
	/**
	 * 同值集内任一名字被写入/逃逸（store 写、传参、返回、free、memcopy）→ 不能借用
	 */
	private static boolean borrowSafe(Set<String> s,List<IRInstruction> insts){
		// release 链内的 free（对象同时有 atomicAdd #-1）可豁免：
		// 成对删除 retain/release 后引用计数不变，free 分支永不执行。
		Set<String> released=new HashSet<>();
		for(IRInstruction it: insts){
			if(it instanceof IRAtomicAdd aa&&"#-1".equals(aa.delta)){
				String b=baseOfAddr(aa.addr);
				if(b!=null) released.add(b);
			}
		}
		for(IRInstruction inst: insts){
			if(inst instanceof IRMemoryOp m){
				String ab=baseOfAddr(m.address);
				if(ab!=null&&s.contains(ab)&&m.op==IRMemoryOp.MemoryOp.STORE) return false;
			}
			else if(inst instanceof IRCall c){
				if(c.dest!=null&&s.contains(baseOfAddr(c.dest))) return false;   // 返回值=所有权
				for(String a: c.args){
					String ab=baseOfAddr(a);
					if(ab!=null&&s.contains(ab)) return false;                   // 传参逃逸
				}
			}
			else{
				if(inst instanceof IRCallIndirect c){
					if(c.dest!=null&&s.contains(baseOfAddr(c.dest))) return false;
					for(String a: c.args){
						String ab=baseOfAddr(a);
						if(ab!=null&&s.contains(ab)) return false;
					}
				}
				else if(inst instanceof IRReturn r){
					if(r.value!=null){
						String ab=baseOfAddr(r.value);
						if(ab!=null&&s.contains(ab)) return false;                   // 返回逃逸
					}
				}
				else if(inst instanceof IRFree f){
					String ab=baseOfAddr(f.operand);
					if(ab!=null&&s.contains(ab)&&!released.contains(ab)) return false; // 豁免 release 链
				}
				else if(inst instanceof IRMemCopy mc){
					String db=baseOfAddr(mc.dst);
					String sb=baseOfAddr(mc.src);
					if(db!=null&&s.contains(db)) return false;
					if(sb!=null&&s.contains(sb)) return false;
				}
				else if(inst instanceof IRMemSet ms){
					String db=baseOfAddr(ms.dst);
					if(db!=null&&s.contains(db)) return false;
				}
				else if(inst instanceof IRAlloc al){
					if(al.dest!=null&&s.contains(baseOfAddr(al.dest))) return false; // 分配=所有权
				}
			}
		}
		return true;
	}
	private static String renameOperand(String op,String from,String to){
		if(op==null) return null;
		int plus=op.indexOf('+');
		String b=plus>0?op.substring(0,plus):op;
		if(!b.equals(from)) return op;
		return plus>0?to+op.substring(plus):to;
	}
	private static boolean equalsOrNull(String a,String b){
		return Objects.equals(a,b);
	}
	// ============================================================
	// 受限循环不变量提升：把循环体内「无副作用且不依赖循环内定义」的
	// 安全 LOAD（循环内无任何 STORE、无调用，地址基址不依赖循环内定义）移到循环头之前。
	// 保守：只处理结构化循环（跳转到更早标签），一次提升一层（链式依赖逐轮收敛）。
	// ============================================================
	private static int labelPos(ArrayList<IRInstruction> insts,String name){
		for(int i=0;i<insts.size();i++){
			if(insts.get(i) instanceof IRLabel l&&l.name.equals(name)) return i;
		}
		return -1;
	}
	private static int hoistBody(ArrayList<IRInstruction> insts,int header,int back){
		// 循环体内定义集（IRAssign dest + LOAD dest）与 STORE/调用检测；
		// defCount：dest 定义次数 >1 表示循环内被重定义（如 si=0 与 si=si+1），
		// 提升会把后续赋值丢失 → 不提升（这是循环可变状态，不是循环不变量）。
		Set<String> defs=new HashSet<>();
		Map<String,Integer> defCount=new HashMap<>();
		boolean hasStore=false, hasCall=false;
		for(int k=header+1;k<back;k++){
			IRInstruction it=insts.get(k);
			String d=null;
			if(it instanceof IRAssign a&&a.dest!=null) d=a.dest;
			else if(it instanceof IRMemoryOp m&&m.dest!=null) d=m.dest;
			else if(it instanceof IRAtomicAdd aa&&aa.dest!=null) d=aa.dest;
			else if(it instanceof IRAlloc al&&al.dest!=null) d=al.dest;
			else if(it instanceof IRCall c&&c.dest!=null) d=c.dest;
			else if(it instanceof IRCallNative c&&c.dest!=null) d=c.dest;
			else if(it instanceof IRCallIndirect c&&c.dest!=null) d=c.dest;
			if(d!=null){
				defs.add(d);
				defCount.merge(d,1,Integer::sum);
			}
			if(it instanceof IRMemoryOp m&&m.op==IRMemoryOp.MemoryOp.STORE) hasStore=true;
			if(it instanceof IRMemCopy||it instanceof IRMemSet) hasStore=true;
			if(it instanceof IRCall||it instanceof IRCallIndirect) hasCall=true;
		}
		List<IRInstruction> hoisted=new ArrayList<>();
		List<Integer> positions=new ArrayList<>();
		for(int k=header+1;k<back;k++){
			IRInstruction it=insts.get(k);
			boolean inv=false;
			if(it instanceof IRMemoryOp m&&m.op==IRMemoryOp.MemoryOp.LOAD){
				if(m.dest==null||defCount.getOrDefault(m.dest,0)!=1){
				}
				else{
					String ab=baseOfAddr(m.address);
					if(ab==null||!defs.contains(ab)){
						inv=!hasStore&&!hasCall;
					}
				}
			}
			if(inv){
				hoisted.add(it);
				positions.add(k);
			}
		}
		if(hoisted.isEmpty()) return 0;
		for(int j=positions.size()-1;j>=0;j--){
			insts.remove((int)positions.get(j));
		}
		for(int j=0;j<hoisted.size();j++){
			insts.add(header+j,hoisted.get(j));
		}
		return hoisted.size();
	}
}
