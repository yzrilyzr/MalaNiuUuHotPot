package yzrilyzr.hotpot;
// Java 复刻 CodeDispatch.hpp + CodeDebugCheck.hpp（VM_CHECK 拉满检测）
// 通用解释器：模块文件/目录等参数由调用方（测试入口等）传入，本类不写死任何路径。
// 仅用于调试字节码
import yzrilyzr.crypto.FAQCipher;
import yzrilyzr.crypto.FAQCipherInputStream;
import yzrilyzr.crypto.keys.FAQSecretKey;
import yzrilyzr.hotpot.module.*;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.util.ByteUtil;

import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class VMInterp{
	static final int REG_COUNT=28;
	static final int VM_MEM_SIZE=1<<28;        // 256MB
	static final int STACK_SIZE=1<<20;         // 1MB
	static final long CD=0xcdcdcdcdcdcdcdcdL;  // 未使用寄存器标记
	static final long CCCCCCCCCCCCCCCC_L=0xccccccccccccccccL;
	// Language-independent trap/CSR state.
	static final int TRAP_CAUSE=0;
	static final int TRAP_VALUE=1;
	static final int TRAP_PROGRAM_COUNTER=2;
	static final int TRAP_VECTOR_ADDRESS=3;
	static final int TRAP_STATUS=4;
	static final int LANGUAGE_SCRATCH=5;
	static final int TRAP_FRAME_ADDRESS=6;
	static final int TRAP_DEPTH=7;
	static final int FATAL_TRAP_VECTOR_ADDRESS=8;
	static final int VM_CONTROL_REGISTER_COUNT=16;
	static final long TRAP_STATUS_TRAPS_ENABLED=1L;
	static final long TRAP_STATUS_PREVIOUS_TRAPS_ENABLED=1L<<1;
	static final long TRAP_STATUS_IN_TRAP_HANDLER=1L<<3;
	static final long TRAP_STATUS_IN_UNWIND=1L<<4;
	static final long TRAP_STATUS_FATAL=1L<<5;
	static final int TRAP_CAUSE_MEMORY_ACCESS_VIOLATION=1;
	static final int TRAP_CAUSE_INTEGER_DIVIDE_BY_ZERO=2;
	static final int TRAP_CAUSE_ILLEGAL_INSTRUCTION=3;
	static final int TRAP_CAUSE_STACK_OVERFLOW=4;
	static final int TRAP_CAUSE_SOFTWARE_EXCEPTION=16;
	static final int TRAP_CAUSE_SOFTWARE_RERAISE=17;
	static final int TRAP_CAUSE_FATAL_NESTED_TRAP=18;
	// ===== 检测宏（CodeDebugCheck VM_CHECK 版） =====
	// ===== 硬件 trap ABI（复刻 CodeExecute.cpp VM_FAULT_RECOVER） =====
	// 除零 / 内存访问违例不直接抛 Trap，而是设置硬件 trap 寄存器后跳到模块 trap_entry
	// （编译器生成的 _trap_dispatch_）：语言级 try/catch 能捕获（转 AccessViolationException /
	// DivByZeroException，NiuUuObjectGenerator 的 catch 分发按 r0 == HW_MARKER|osCode 匹配）。
	// trap_entry 未设置（0xffffffff）才抛 Trap 立即失败（不静默）。
	private static final long HW_MARKER=1L<<63;
	private static final long HW_AV=0xC0000005L;
	private static final long HW_DIV0=0xC0000094L;
	public final Map<String,Mod> modules=new LinkedHashMap<>();
	public final Map<Long,NativeFunc> natives=new HashMap<>();
	final InstructionGenerator gen;
	final Map<Integer,VMI> rev=new HashMap<>();
	final byte[] mem=new byte[VM_MEM_SIZE];
	final long[] regs=new long[REG_COUNT];
	final long[] controlRegisters=new long[VM_CONTROL_REGISTER_COUNT];
	// pc, sp, fp, status, cause, value, r0..r27
	final long[] trapFrame=new long[6+REG_COUNT];
	public Mod cur;
	// [diag] 指令历史环形缓冲（定位 halt 前执行路径）
	public int[] histPc=new int[8192];
	public int histIdx=0;
	public long stepCount=0;
	public boolean verbose=false;
	NativeFunctionGenerator nfg;      // vm_native_functions.jo：符号名+参数数 → 哈希（registerNative 解析用）
	int pc, sp, fp;
	int lastInstStart;      // 最近一条指令的起始 pc（pcCheck 定位跳转源）
	int prevInstStart;      // 上一条已执行指令的起始 pc（unknownInst 定位跳转源）
	int heapPtr=0;
	int tlsBase;
	int unknownDiag=0;
	public VMInterp(InstructionGenerator gen){
		this.gen=gen;
		for(var e: gen.getOpCodes().entrySet()) rev.put(e.getValue(),e.getKey());
		tlsBase=VM_MEM_SIZE-STACK_SIZE-4096;
	}
	/**
	 * 从 vm_native_functions.jo 加载符号名→哈希映射并注册内置 native（print/控制台必需）
	 */
	public void loadNatives(String joPath) throws Exception{
		System.err.println("[loadNatives] begin jo="+joPath);
		nfg=new NativeFunctionGenerator();
		nfg.load(joPath);
		System.err.println("[loadNatives] jo loaded, natives.size="+natives.size());
		// 内置 native：注册"符号名 + 回调"（内部经 jo 解析出哈希，CALL_NATIVE 运行时按哈希查表）
		registerNative("_cccccccc_stdout_write",2,(args)->{
			long ptr=args[0], len=args[1];
			if(ptr<0||len<0||ptr+len>VM_MEM_SIZE) throw new Trap("native write OOB ptr=0x"+Long.toHexString(ptr)+" len="+len);
			System.out.write(mem,(int)ptr,(int)len);
			return 0;
		});
		registerNative("_cccccccc_stdout_flush",0,(args)->{
			System.out.flush();
			return 0;
		});
		registerNative("_cccccccc_stderr_write",2,(args)->{
			long ptr=args[0], len=args[1];
			if(ptr<0||len<0||ptr+len>VM_MEM_SIZE) throw new Trap("native err write OOB ptr=0x"+Long.toHexString(ptr)+" len="+len);
			System.err.write(mem,(int)ptr,(int)len);
			return 0;
		});
		registerNative("_cccccccc_stderr_flush",0,(args)->{
			System.err.flush();
			return 0;
		});
		// 计时基准（解释器无操作）；jo 中无对应符号则跳过并警告（不静默）
		registerNative("vm_set_timer",0,(args)->0L);
		registerNative("vm_print_timer",0,(args)->0L);
	}
	/**
	 * 按符号名注册 native（参考 vm_native_functions.jo 的 函数名@参数数 → 哈希 映射）
	 */
	public void registerNative(String name,int argCount,NativeFunc f){
		long id=nfg==null?0:nfg.getID(name,argCount);
		if(id==0){
			System.out.println("[native] jo 中未找到符号（跳过注册）: "+name+"@"+argCount);
			return;
		}
		natives.put(id,f);
		System.out.println("[native] registered "+name+"@"+argCount+" -> 0x"+Long.toHexString(id));
	}
	public void registerNative(long funcPtr,NativeFunc f){natives.put(funcPtr,f);}
	// 字符串池解码（u16 大端长度 + UTF8）
	String poolStr(int off){
		byte[] p=cur.stringPool;
		if(off+2>p.length) return "?";
		int len=((p[off]&0xff)<<8)|(p[off+1]&0xff);
		if(off+2+len>p.length) return "?";
		return new String(p,off+2,len,StandardCharsets.UTF_8);
	}
	// 扫描模块 code 中所有 CALL_OVER_MODULE，打印 (pc, importIdx, import 名)——用于裁决反汇编显示
	public void scanCalls(Mod m){
		for(int p=0;p<m.code.length;){
			int b=m.code[p]&0xff;
			VMI op=rev.get(b);
			if(op==null){
				System.out.println(String.format("scan %05x: ?? 0x%02x",p,b));
				break;
			}
			if(op==VMI.CALL_ABSOLUTE_64){
				// 新格式（9 字节）：op + u64。未 patch 时占位 0；已 patch 是目标绝对 pc
				long tgt=0;
				for(int i=0;i<8;i++) tgt=(tgt<<8)|(m.code[p+1+i]&0xff);
				if(tgt<m.imports.size()){
					ImportEntry imp=m.imports.get((int)tgt);
					String name=poolStr(m,imp.nameOffset);
					System.out.println(String.format("callover %05x -> importIdx=%d %s",p,tgt,name));
				}
				else{
					System.out.println(String.format("callover %05x -> target 0x%x",p,tgt));
				}
			}
			InstructionFormat f=InstructionFormatMap.get(op);
			int size=1;
			if(f!=null){for(int i=0;i<f.getOperandCount();i++) size+=OperandType.getOperandSize(f.getOperandType(i));}
			p+=size;
		}
	}
	public String poolStr(Mod m,int off){
		return CodeUtil.readEncodedString(m.stringPool,off);
	}
	private static byte[] decodePages(DataInputStream in,VMCryptoMaterial header,byte[] key,int kind,
			List<VMCryptoMaterial.PageEntry> pages) throws Exception{
		java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
		for(int i=0;i<pages.size();i++){
			VMCryptoMaterial.PageEntry e=pages.get(i);
			byte[] enc=new byte[e.plainLen+VMCryptoMaterial.TAG_LENGTH];
			in.readFully(enc);
			FAQCipher c=new FAQCipher();
			c.setIV(e.iv);
			c.setTagLength(VMCryptoMaterial.TAG_LENGTH);
			c.init("AES/GCM/NoPadding",FAQCipher.DECRYPT_MODE,new FAQSecretKey(key));
			c.updateAAD(VMCryptoMaterial.pageAAD(header,kind,i,e.plainLen));
			out.write(c.doFinal(enc));
		}
		return out.toByteArray();
	}
	public Mod loadMod(String file) throws Exception{
		return loadMod(file,null);
	}
	/**
	 * 显式模块名（别名）加载：modules 以 name 为键（兼容 HotPotVMTest 的 `file.vmm:M` 别名用法）
	 */
	public Mod loadMod(String file,String name) throws Exception{
		byte[] iv=new byte[12];
		try(InputStream in=new FileInputStream(file)){
			ByteUtil.readFully(in,iv);
			DataInputStream headerIn=new DataInputStream(in);
			VMCryptoMaterial header=VMCryptoMaterial.read(headerIn);
			byte[] key=header.getDataKey(gen.getCryptoMaterial().privateKeyDer);
			byte[] codeBytes=decodePages(headerIn,header,key,0,header.codePages);
			byte[] rodataBytes=decodePages(headerIn,header,key,1,header.rodataPages);
			FAQCipher c=new FAQCipher();
			c.setIV(iv);
			c.setTagLength(VMCryptoMaterial.TAG_LENGTH);
			c.init("AES/GCM/NoPadding",FAQCipher.DECRYPT_MODE,new FAQSecretKey(key));
			VMModule m=VMModule.readModule(new DataInputStream(new LzssInputStream(new FAQCipherInputStream(in,c))),gen,codeBytes,rodataBytes);
			Mod mod=new Mod();
			mod.name=m.moduleName;
			mod.code=m.code.toByteArray();
			mod.codeSize=mod.code.length;
			// 方案 A（pc 全局化）：code 段拷贝进共享 mem，分配绝对基址（与 CPP vm_mem 布局一致）
			mod.codeBase=heapPtr;
			System.arraycopy(mod.code,0,mem,mod.codeBase,mod.code.length);
			heapPtr+=mod.code.length+8;
			mod.entry=m.entryPoint;
			mod.trapEntry=m.trapEntry;
			mod.exports=m.exports;
			mod.imports=m.imports;
			mod.relocations=m.relocations;
			mod.stringPool=m.stringPool.toByteArray();
			// rodata/rw 拷贝到 vm_mem 独立区
			byte[] ro=m.rodata.toByteArray();
			byte[] rw=m.rwdata.toByteArray();
			mod.rodataBase=heapPtr;
			System.arraycopy(ro,0,mem,mod.rodataBase,ro.length);
			heapPtr+=ro.length+8;
			mod.rwBase=heapPtr;
			System.arraycopy(rw,0,mem,mod.rwBase,rw.length);
			heapPtr+=rw.length+8;
			applyRelocations(mod);
			// [diag] 打印 test() 区域的重定位
			if("MyMalaProject".equals(m.moduleName)){
				for(RelocationEntry r: mod.relocations){
					if(r.offset>=0x14d00&&r.offset<=0x15100){
						System.out.println(
								"[reloc] off=0x"+Integer.toHexString(r.offset)+" type="+r.type+" size="+r.size+" import="+r.importEntryIndex);
					}
				}
			}
			String keyName=name!=null?name:m.moduleName;
			mod.id=modules.size()+1;   // 1 起（诊断/导入解析用；CALL_INDIRECT 不再拆槽值高位）
			modules.put(keyName,mod);
			System.out.println("[load] "+keyName+" code="+mod.codeSize+" ro="+ro.length+" rw="+rw.length+" entry="+mod.entry+" trap="+mod.trapEntry);
			return mod;
		}
	}
	// 模拟 HotPotVM::applyRelocations：本地符号 size8 的 RODATA/RWDATA_REF 在 code 里 += base
	// 方案 A：code 段在共享 mem（codeBase 起），RELOC_ABS64 的 offset 相对 rodata 段
	void applyRelocations(Mod mod){
		for(RelocationEntry r: mod.relocations){
			if(r.importEntryIndex!=0) continue; // 导入符号：CALL_OVER_MODULE 用 import 表解析，跳过
			int off=r.offset;
			switch(r.type){
				case RelocationEntry.RELOC_ABS64:{
					// VTable 槽（rodata 段内 8 字节）：槽值（模块内 code 偏移）+= codeBase
					// 成纯绝对偏移（贴近真机 .reloc；CALL_INDIRECT 直接跳，无模块概念）。
					if(r.size!=8) continue;
					long v=readU64Abs(mod.rodataBase+off);
					writeU64Abs(mod.rodataBase+off,v+mod.codeBase);
					break;
				}
				case RelocationEntry.RELOC_RODATA_REF:
				case RelocationEntry.RELOC_RWDATA_REF:{
					if(r.size!=8) continue;
					long base=(r.type==RelocationEntry.RELOC_RODATA_REF)?mod.rodataBase:mod.rwBase;
					if(off+8>mod.code.length) continue;
					long v=0;
					for(int i=0;i<8;i++) v=(v<<8)|(mem[mod.codeBase+off+i]&0xff);
					v+=base;
					for(int i=0;i<8;i++) mem[mod.codeBase+off+i]=(byte)(v>>(56-i*8));
					break;
				}
				case RelocationEntry.RELOC_CODE_REF:{
					// 函数指针值（&c:——闭包 __fn 等）：+= codeBase 成纯绝对偏移
					if(r.size!=8) continue;
					if(off+8>mod.code.length) continue;
					long v=0;
					for(int i=0;i<8;i++) v=(v<<8)|(mem[mod.codeBase+off+i]&0xff);
					v+=mod.codeBase;
					for(int i=0;i<8;i++) mem[mod.codeBase+off+i]=(byte)(v>>(56-i*8));
					break;
				}
				case RelocationEntry.RELOC_LABEL:{
					// size=8（handlerLabel——LOAD_IMM 的 imm）：加载期 +codeBase 绝对化
					// （handler 是绝对 pc，CONTEXT_RESTORE 直接 pc=REG(1)，模块概念已删）
					if(r.size!=8) continue;
					if(off+8>mod.code.length) continue;
					long v=0;
					for(int i=0;i<8;i++) v=(v<<8)|(mem[mod.codeBase+off+i]&0xff);
					v+=mod.codeBase;
					for(int i=0;i<8;i++) mem[mod.codeBase+off+i]=(byte)(v>>(56-i*8));
					break;
				}
				default:
					break;
			}
		}
	}
	// ===== 内存读写：全部大端（与编译器写入/反汇编一致） =====
	long readU64Abs(long a){return ((long)(mem[(int)a]&0xff)<<56)|((long)(mem[(int)a+1]&0xff)<<48)|((long)(mem[(int)a+2]&0xff)<<40)|((long)(mem[(int)a+3]&0xff)<<32)|((long)(mem[(int)a+4]&0xff)<<24)|((long)(mem[(int)a+5]&0xff)<<16)|((long)(mem[(int)a+6]&0xff)<<8)|(mem[(int)a+7]&0xff);}
	void writeU64Abs(long a,long v){for(int i=0;i<8;i++) mem[(int)a+i]=(byte)(v>>(56-i*8));}
	// ===== 大端读取 =====
	int u8(int a){return codeAt(a)&0xff;}
	int u16(int a){return ((codeAt(a)&0xff)<<8)|(codeAt(a+1)&0xff);}
	long u32(int a){
		return ((long)(codeAt(a)&0xff)<<24)|((codeAt(a+1)&0xff)<<16)|((codeAt(a+2)&0xff)<<8)|(codeAt(a+3)&0xff);
	}
	long u64(int a){
		long v=0;
		for(int i=0;i<8;i++) v=(v<<8)|(codeAt(a+i)&0xff);
		return v;
	}
	byte codeAt(int a){
		// pc 是共享 mem 内绝对偏移，可跨模块（贴近 C++：取指无模块限制）
		if(a<0||a>=VM_MEM_SIZE) throw new Trap("pc out of range: "+a+" (codeBase="+cur.codeBase+" codeSize="+cur.codeSize+")");
		return mem[a];
	}
	long reg(int n){return regs[n];}
	void setReg(int n,long v){regs[n]=v;}
	long readU32Abs(long a){return ((long)(mem[(int)a]&0xff)<<24)|((long)(mem[(int)a+1]&0xff)<<16)|((long)(mem[(int)a+2]&0xff)<<8)|(mem[(int)a+3]&0xff);}
	void writeU32Abs(long a,long v){for(int i=0;i<4;i++) mem[(int)a+i]=(byte)(v>>(24-i*8));}
	long trapVector(long fallback){
		long vector=controlRegisters[TRAP_VECTOR_ADDRESS];
		if(vector!=0) return vector;
		if(cur!=null&&cur.trapEntry!=0xffffffff) return cur.codeBase+cur.trapEntry;
		return fallback;
	}
	void saveTrapFrame(int cause,int value,int nextPc){
		trapFrame[0]=pc;
		trapFrame[1]=sp;
		trapFrame[2]=fp;
		trapFrame[3]=controlRegisters[TRAP_STATUS];
		trapFrame[4]=cause;
		trapFrame[5]=value;
		for(int i=0;i<REG_COUNT;i++) trapFrame[6+i]=regs[i];
		controlRegisters[TRAP_CAUSE]=cause;
		controlRegisters[TRAP_VALUE]=value;
		controlRegisters[TRAP_PROGRAM_COUNTER]=nextPc;
		controlRegisters[TRAP_STATUS]|=TRAP_STATUS_IN_TRAP_HANDLER;
		controlRegisters[TRAP_STATUS]&=~TRAP_STATUS_TRAPS_ENABLED;
		controlRegisters[TRAP_DEPTH]+=1;
	}
	void enterTrap(int cause,int value,int nextPc){
		long vector=trapVector(-1);
		if(vector<0) throw new TrapUnhandled();
		saveTrapFrame(cause,value,nextPc);
		pc=(int)vector;
		throw new TrapDispatched();
	}
	void hardwareTrap(long r0v,long faultAddr,String why){
		setReg(0,r0v);
		setReg(1,0);
		setReg(2,faultAddr);
		setReg(3,0);
		setReg(4,0);
		setReg(5,0);
		int cause=((int)r0v==(int)HW_DIV0)?TRAP_CAUSE_INTEGER_DIVIDE_BY_ZERO:TRAP_CAUSE_MEMORY_ACCESS_VIOLATION;
		enterTrap(cause,(int)faultAddr,pc);
	}
	void memCheck(long off,long size){
		// 对齐 C++ MEMORY_CHECK：负偏移也拦截（无符号回绕语义）
		if(off<0||off+size<off||off+size>VM_MEM_SIZE){
			hardwareTrap(HW_MARKER|HW_AV,off,"Invalid memory access: offset=0x"+Long.toHexString(off)+", size="+size);
		}
	}
	void stackMemCheck(long addr,long size){
		if(addr<0||addr>STACK_SIZE||addr+size<addr||addr+size>STACK_SIZE)
			throw new Trap("Invalid stack address: "+addr+"\n"+execInfo(-1)+walkStack());
	}
	void stackOverflow(long bytes){
		if(sp<bytes) throw new Trap("Stack overflow: "+execInfo(-1)+walkStack());
	}
	void stackUnderflow(){
		if(sp>=STACK_SIZE) throw new Trap("Stack underflow: "+execInfo(-1)+walkStack());
	}
	void pcCheck(){
		// 方案 A（pc 全局化）：pc 是共享 mem 内绝对偏移，可落在任何模块 code 区间
		// （模块概念已删，反查所有已加载模块；仅诊断用，模块数极少）
		for(Mod m: modules.values()){
			if(pc>=m.codeBase&&pc<m.codeBase+m.codeSize) return;
		}
		throw new Trap("Invalid pc: "+pc+" (codeBase="+cur.codeBase+" codeSize="+cur.codeSize+" lastInst=0x"+Integer.toHexString(
				lastInstStart)+" curInstOp=0x"+Integer.toHexString(mem[lastInstStart]&0xff)+")\n"+execInfo(-1)+walkStack());
	}
	void unknownInst(int op){
		// 复刻 UNKNOWN_INST_CHECK：打印 + 继续
		System.out.println(
				"Unknown instruction: "+op+" @pc="+(pc-1)+" lastInst=0x"+Integer.toHexString(lastInstStart)+" prevInst=0x"+Integer.toHexString(
						prevInstStart)+" mod="+cur.name);
		StringBuilder sb=new StringBuilder("bytes @lastInst:");
		for(int i=0;i<16;i++) sb.append(' ').append(Integer.toHexString(mem[lastInstStart+i]&0xff));
		System.out.println(sb);
		if(prevInstStart>=0){
			StringBuilder pb=new StringBuilder("bytes @prevInst:");
			for(int i=0;i<16;i++) pb.append(' ').append(Integer.toHexString(mem[prevInstStart+i]&0xff));
			System.out.println(pb);
		}
		// [diag] 跳 0 现场：寄存器/帧/调用栈（跳 0 后垃圾执行会连续 unknown，只打前 2 次）
		if(unknownDiag<2){
			unknownDiag++;
			System.out.println("[diag] "+execInfo(-1)+walkStack());
			// [fp+0]/[fp+8] 参数快照（定位 call_indirect 前的接收者/参数）
			if(fp>0&&fp+16<STACK_SIZE){
				System.out.println(
						"[diag] frame arg0=0x"+Long.toHexString(readU64Abs(stackAbs(fp)))+" arg1=0x"+Long.toHexString(readU64Abs(stackAbs(fp+8))));
			}
			// r1（call_indirect 前的 this/参数）对象头快照：[0]refcount [8] [16]vtable [24] [32]
			long v=regs[1];
			System.out.println("[diag] codeBase=0x"+Integer.toHexString(cur.codeBase)+" codeSize=0x"+Integer.toHexString(
					cur.codeSize)+" rodataBase=0x"+Integer.toHexString(cur.rodataBase)+" retAbs=0x2e243 ->modOff=0x"+Integer.toHexString(
					0x2e243-cur.codeBase));
			if(v>0&&v+64<VM_MEM_SIZE){
				StringBuilder vb=new StringBuilder("[diag] v=0x"+Long.toHexString(v)+" bytes:");
				for(int i=0;i<64;i+=8) vb.append(" [").append(i).append("]=").append(Long.toHexString(readU64Abs(v+i)));
				System.out.println(vb);
				long cm=readU64Abs(v+16);
				if(cm>0&&cm+64<VM_MEM_SIZE){
					System.out.println("[diag] cm=0x"+Long.toHexString(cm)+" typeId="+readU64Abs(cm)+" nameOff=0x"+Long.toHexString(
							readU64Abs(cm+8))+" vtbl=0x"+Long.toHexString(readU64Abs(cm+40)));
					long vt=readU64Abs(cm+40);
					if(vt>0&&vt+152<VM_MEM_SIZE){
						System.out.println("[diag] vtbl[17]=0x"+Long.toHexString(readU64Abs(vt+144)));
					}
				}
			}
		}
	}
	// 链接期 patch（模拟 CPP applyRelocations 的 RELOC_CALL_MODULE / RELOC_IMPORT_CONSTANT）：
	// CALL_OVER_MODULE 操作数 [u64=目标模块索引, u32=目标导出地址]（CPP 是模块指针+导出地址）；
	// IMPORT_CONSTANT：u64 ← 目标模块 rodata_base + 导出段内偏移（绝对地址）
	public void patchImports(){
		for(Mod m: modules.values()){
			for(RelocationEntry r: m.relocations){
				if(r.type==RelocationEntry.RELOC_IMPORT_CONSTANT&&r.importEntryIndex>0){
					int importIdx=r.importEntryIndex-1;
					if(importIdx>=m.imports.size()) continue;
					ImportEntry imp=m.imports.get(importIdx);
					String modName=poolStr(m,imp.moduleNameOffset);
					String sym=poolStr(m,imp.nameOffset);
					Mod target=modules.get(modName);
					if(target==null) continue;
					long addr=-1;
					for(ExportEntry e: target.exports){
						if(poolStr(target,e.nameOffset).equals(sym)){
							addr=e.address;
							break;
						}
					}
					if(addr<0) continue;
					int off=r.offset;
					if(off+8>m.code.length) continue;
					long abs=target.rodataBase+addr;
					writeU64(mem,m.codeBase+off,abs);
					continue;
				}
				if(r.type!=RelocationEntry.RELOC_CALL_MODULE||r.importEntryIndex<=0) continue;
				int importIdx=r.importEntryIndex-1;
				if(importIdx>=m.imports.size()) continue;
				ImportEntry imp=m.imports.get(importIdx);
				String modName=poolStr(m,imp.moduleNameOffset);
				String sym=poolStr(m,imp.nameOffset);
				Mod target=modules.get(modName);
				if(target==null) continue;
				long addr=-1;
				for(ExportEntry e: target.exports){
					if(poolStr(target,e.nameOffset).equals(sym)){
						addr=e.address;
						break;
					}
				}
				if(addr<0) continue;
				int off=r.offset;
				if(off+8>m.code.length) continue;
				// 纯绝对偏移（对齐 C++ applyRelocations RELOC_CALL_MODULE / CodeDispatch CALL_ABSOLUTE_64）：
				// CALL_ABSOLUTE_64 = op + u64(绝对 pc)，无模块切换，槽值不带模块 id
				long abs=target.codeBase+addr;
				writeU64(mem,m.codeBase+off,abs);
			}
		}
	}
	void writeU64(byte[] arr,int off,long v){for(int i=0;i<8;i++) arr[off+i]=(byte)(v>>(56-i*8));}
	void writeU32(byte[] arr,int off,long v){for(int i=0;i<4;i++) arr[off+i]=(byte)(v>>(24-i*8));}
	long load64(long addr){
		memCheck(addr,8);
		return readU64Abs(addr);
	}
	long load32(long addr){
		memCheck(addr,4);
		return readU32Abs(addr);
	}
	long load16(long addr){
		memCheck(addr,2);
		return (mem[(int)addr]&0xff)<<8|(mem[(int)addr+1]&0xff);
	}
	long load8(long addr){
		memCheck(addr,1);
		return mem[(int)addr]&0xff;
	}
	void store64(long addr,long v){
		memCheck(addr,8);
		writeU64Abs(addr,v);
	}
	void store32(long addr,long v){
		memCheck(addr,4);
		writeU32Abs(addr,v);
	}
	void store16(long addr,long v){
		memCheck(addr,2);
		mem[(int)addr]=(byte)(v>>8);
		mem[(int)addr+1]=(byte)v;
	}
	void store8(long addr,long v){
		memCheck(addr,1);
		mem[(int)addr]=(byte)v;
	}
	long allocHeap(long size){
		if(size<=0) return 0;
		if(heapPtr+(int)size>=stackBase()) throw new Trap("heap overflow alloc="+size);
		long p=heapPtr;
		heapPtr+=(int)size;
		return p;
	}
	long resolveImport(int importIdx){
		if(importIdx<0||importIdx>=cur.imports.size()){
			throw new Trap("bad import idx "+importIdx+" mod="+cur.name+" imports="+cur.imports.size()+"\n"+execInfo(-1));
		}
		ImportEntry imp=cur.imports.get(importIdx);
		String modName=poolStr(cur,imp.moduleNameOffset);
		String sym=poolStr(cur,imp.nameOffset);
		Mod dst=modules.get(modName);
		if(dst==null) throw new Trap("import module not loaded: "+modName+" sym="+sym+"\n"+execInfo(-1));
		for(ExportEntry e: dst.exports){
			if(e.kind!=ExportEntry.KIND_FUNCTION) continue;
			String nm=poolStr(dst,e.nameOffset);
			if(nm!=null&&nm.equals(sym)) return e.address;
		}
		throw new Trap("import symbol not found: "+modName+"::"+sym+"\n"+execInfo(-1)+walkStack());
	}
	String execInfo(int op){
		StringBuilder sb=new StringBuilder();
		sb.append("op=0x")
		  .append(Integer.toHexString(op))
		  .append(", pc=0x")
		  .append(Integer.toHexString(pc))
		  .append(", fp=0x")
		  .append(Long.toHexString(fp))
		  .append(", sp=0x")
		  .append(Long.toHexString(sp))
		  .append(", mod=")
		  .append(cur.name)
		  .append("\n");
		for(int i=0;i<REG_COUNT;i++){
			sb.append("r").append(i<10?"0"+i:i).append("=");
			sb.append(regs[i]==CD?"unuse":Long.toHexString(regs[i])).append(" ");
			if(i%4==3) sb.append("\n");
		}
		return sb.toString();
	}
	String walkStack(){
		StringBuilder sb=new StringBuilder("StackFrame:\n");
		long f=fp;
		int guard=0;
		while(f!=0&&f+24<=STACK_SIZE&&guard++<200){
			long a=stackAbs(f);
			long saved=readU64Abs(a), ret=readU64Abs(a+8), modv=readU64Abs(a+16);
			if(modv==CCCCCCCCCCCCCCCC_L) break;
			sb.append(" fp=0x")
			  .append(Long.toHexString(f))
			  .append(" ret=0x")
			  .append(Long.toHexString(ret))
			  .append(" mod=")
			  .append(modv==0?"<null>":("0x"+Long.toHexString(modv)))
			  .append("\n");
			if(saved==0||saved<=f) break;
			f=saved;
		}
		return sb.toString();
	}
	long stackAbs(long off){return stackBase()+off;}
	int stackBase(){return VM_MEM_SIZE-STACK_SIZE;}
	void callNative(long funcPtr,int argc){
		if(verbose) System.out.println(
				"[native] id="+Long.toHexString(funcPtr)+" argc="+argc+" r1="+Long.toHexString(reg(1))+" r2="+Long.toHexString(reg(2)));
		NativeFunc nf=natives.get(funcPtr);
		if(nf==null){
			System.out.println("[native] unknown id=0x"+Long.toHexString(funcPtr)+" argc="+argc+" (r0=0)");
			setReg(0,0);
			return;
		}
		long[] args=new long[argc];
		for(int i=0;i<argc;i++) args[i]=reg(i+1);
		setReg(0,nf.call(args));
	}
	int modIndex(Mod m){
		int i=0;
		for(Mod x: modules.values()){
			if(x==m) return i;
			i++;
		}
		return 0;
	}
	Mod modByIndex(int i){
		int k=0;
		for(Mod x: modules.values()){
			if(k==i) return x;
			k++;
		}
		return cur;
	}
	void pushCall(int ret){
		stackOverflow(8);
		sp-=8;
		writeU64Abs(stackAbs(sp),ret);   // 只压返回地址（贴近真机 call 8 字节；fp 由 ENTER 保存）
	}
	public int run(int entry){
		// 贴近 C++ dispatchLoop 入口：sp=stack_size-1，压 HALT 返回地址（code 末字节），
		// 顶层函数可用 RETURN 弹到 HALT 结束；fp=0；pc=codeBase+entry（entry 是模块内偏移）
		fp=0;
		sp=STACK_SIZE-1;
		pushCall(cur.codeBase+cur.codeSize-1);   // HALT 返回地址（对齐 C++ PUSH_CALL）
		pc=cur.codeBase+entry;
		long limit=200_000_000_000L;
		dispatch:
		while(true){
			try{
				if(++stepCount>limit) throw new Trap("step limit "+limit+"\n"+execInfo(-1)+walkStack());
				int instStart=pc;
				lastInstStart=instStart;
				histPc[histIdx]=instStart;
				histIdx=(histIdx+1)%histPc.length;
				int op=u8(instStart);
				pc=instStart+1;
				VMI v=rev.get(op);
				if(v==null){
					unknownInst(op);
					continue;
				}
				switch(v){
					case MOVE_BETWEEN_REG:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,reg(rs));
						break;
					}
					case LOAD_IMM_64_TO_REG:{
						int rd=u8(pc++);
						long imm=u64(pc);
						pc+=8;
						setReg(rd,imm);
						break;
					}
					case LOAD_MEM_BASE:{
						// 冷路径保留 base_id：HEAP=0 / RODATA=1 / RWDATA=2 / TLS=4（STACK/FRAME 拆成独立指令）
						int rd=u8(pc++), base=u8(pc++);
						switch(base){
							case 0:
								setReg(rd,0);
								break;                     // HEAP
							case 1:
								setReg(rd,cur.rodataBase);
								break;       // RODATA
							case 2:
								setReg(rd,cur.rwBase);
								break;           // RWDATA
							case 4:
								setReg(rd,tlsBase);
								break;              // TLS
							default:
								throw new Trap("Invalid base id "+base+"\n"+execInfo(op));
						}
						break;
					}
					case LOAD_MEM_BASE_STACK:{
						int rd=u8(pc++);
						setReg(rd,stackBase());
						break;
					}
					case LOAD_MEM_BASE_FRAME:{
						int rd=u8(pc++);
						setReg(rd,stackBase()+fp);
						break;
					}
					case LOAD_SP:{
						int rd=u8(pc++);
						setReg(rd,sp);
						break;
					}
					case LOAD_FP:{
						int rd=u8(pc++);
						setReg(rd,fp);
						break;
					}
					case LOAD_EFFECTIVE_ADDRESS:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u32(pc);
						pc+=4;
						// 带符号 32 位偏移（编译器对 fp 下的帧槽发负偏移，如 fp+(off-frameSize)）
						setReg(rd,reg(rs)+(int)off);
						break;
					}
					case LOAD_MEM_TO_REG_64:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						long base=reg(rs);
						// [diag] 第 2 个断言 instanceof I2：[a+16] 读取
						if(instStart==cur.codeBase+0x14fac){
							System.out.println("[cmR] a="+Long.toHexString(base)+" cm="+Long.toHexString(load64(base+16))+" step="+stepCount);
						}
						// [diag] 接口表指针读取 [cm+48]
						if(instStart==cur.codeBase+0x14fd4){
							System.out.println("[iface] cm48="+Long.toHexString(base)+" ptr="+Long.toHexString(load64(base))+" step="+stepCount);
						}
						// [diag] instanceof 读 [a+16]（cm 指针）
						if(instStart==cur.codeBase+0x14f84){
							System.out.println("[a16] a="+Long.toHexString(base)+" cm="+Long.toHexString(load64(base+16))+" step="+stepCount);
						}
						setReg(rd,load64(base+off));
						break;
					}
					case LOAD_MEM_TO_REG_32:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						setReg(rd,load32(reg(rs)+off));
						break;
					}
					case LOAD_MEM_TO_REG_16:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						setReg(rd,load16(reg(rs)+off));
						break;
					}
					case LOAD_MEM_TO_REG_8:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						setReg(rd,load8(reg(rs)+off));
						break;
					}
					case STORE_REG_TO_MEM_64:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						// [diag] new InstanceTestClass1 写 [obj+16]=cm 处
						if(instStart==cur.codeBase+0x14dcf){
							System.out.println("[cmW] obj="+Long.toHexString(reg(rd))+" cmVal="+Long.toHexString(
									reg(rs))+" off="+off+" step="+stepCount+" codeBase="+Integer.toHexString(
									cur.codeBase)+" rodataBase="+Integer.toHexString(cur.rodataBase));
						}
						store64(reg(rd)+off,reg(rs));
						break;
					}
					case STORE_REG_TO_MEM_32:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						store32(reg(rd)+off,reg(rs));
						break;
					}
					case STORE_REG_TO_MEM_16:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						store16(reg(rd)+off,reg(rs));
						break;
					}
					case STORE_REG_TO_MEM_8:{
						int rd=u8(pc++), rs=u8(pc++);
						long off=u16(pc);
						pc+=2;
						store8(reg(rd)+off,reg(rs));
						break;
					}
					case ADD_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)+reg(r2));
						break;
					}
					case SUBTRACT_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)-reg(r2));
						break;
					}
					case MULTIPLY_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)*reg(r2));
						break;
					}
					case DIVIDE_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						long d=reg(r2);
						if(d==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"div by zero @pc="+instStart+"\n"+execInfo(op));
						setReg(rd,reg(r1)/d);
						break;
					}
					case MODULO_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						long d=reg(r2);
						if(d==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"mod by zero @pc="+instStart);
						setReg(rd,reg(r1)%d);
						break;
					}
					case BITWISE_AND:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)&reg(r2));
						break;
					}
					case BITWISE_OR:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)|reg(r2));
						break;
					}
					case BITWISE_XOR:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)^reg(r2));
						break;
					}
					case SHIFT_LEFT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)<<(reg(r2)&63));
						break;
					}
					case SHIFT_RIGHT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)>>(reg(r2)&63));
						break;
					}
					case SHIFT_RIGHT_UNSIGNED:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1) >>> (reg(r2)&63));
						break;
					}
					case SHIFT_RIGHT_UNSIGNED_IMM:{
						int rd=u8(pc++), rs=u8(pc++), imm=u8(pc++);
						setReg(rd,reg(rs) >>> (imm&63));
						break;
					}
					case COMPARE_EQUAL:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)==reg(r2)?1:0);
						break;
					}
					case COMPARE_NOT_EQUAL:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)!=reg(r2)?1:0);
						break;
					}
					case COMPARE_LESS_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)<reg(r2)?1:0);
						break;
					}
					case COMPARE_LESS_EQUAL_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)<=reg(r2)?1:0);
						break;
					}
					case COMPARE_GREATER_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)>reg(r2)?1:0);
						break;
					}
					case COMPARE_GREATER_EQUAL_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,reg(r1)>=reg(r2)?1:0);
						break;
					}
					case COMPARE_LESS_UNSIGNED:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Long.compareUnsigned(reg(r1),reg(r2))<0?1:0);
						break;
					}
					case COMPARE_LESS_EQUAL_UNSIGNED:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Long.compareUnsigned(reg(r1),reg(r2))<=0?1:0);
						break;
					}
					case COMPARE_GREATER_UNSIGNED:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Long.compareUnsigned(reg(r1),reg(r2))>0?1:0);
						break;
					}
					case COMPARE_GREATER_EQUAL_UNSIGNED:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Long.compareUnsigned(reg(r1),reg(r2))>=0?1:0);
						break;
					}
					case ADD_INT_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						setReg(rd,reg(rs)+imm);
						break;
					}
					case SUBTRACT_INT_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						setReg(rd,reg(rs)-imm);
						break;
					}
					case MULTIPLY_INT_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						setReg(rd,reg(rs)*imm);
						break;
					}
					case DIVIDE_INT_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long d=imm;
						if(d==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"div imm 0 @pc="+instStart);
						setReg(rd,reg(rs)/d);
						break;
					}
					case MODULO_INT_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long d=imm;
						if(d==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"mod imm 0 @pc="+instStart);
						setReg(rd,reg(rs)%d);
						break;
					}
					case BITWISE_AND_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						long imm=u16(pc);
						pc+=2;
						setReg(rd,reg(rs)&imm);
						break;
					}
					case BITWISE_OR_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						long imm=u16(pc);
						pc+=2;
						setReg(rd,reg(rs)|imm);
						break;
					}
					case BITWISE_XOR_IMM:{
						int rd=u8(pc++), rs=u8(pc++);
						long imm=u16(pc);
						pc+=2;
						setReg(rd,reg(rs)^imm);
						break;
					}
					case SHIFT_LEFT_IMM:{
						int rd=u8(pc++), rs=u8(pc++), imm=u8(pc++);
						setReg(rd,reg(rs)<<(imm&63));
						break;
					}
					case SHIFT_RIGHT_IMM:{
						int rd=u8(pc++), rs=u8(pc++), imm=u8(pc++);
						setReg(rd,reg(rs)>>(imm&63));
						break;
					}
					case DIVIDE_UNSIGNED_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						if(reg(r2)==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"div unsigned 0 @pc="+instStart);
						setReg(rd,Long.divideUnsigned(reg(r1),reg(r2)));
						break;
					}
					case MODULO_UNSIGNED_INT:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						if(reg(r2)==0) hardwareTrap(HW_MARKER|HW_DIV0,0,"mod unsigned 0 @pc="+instStart);
						setReg(rd,Long.remainderUnsigned(reg(r1),reg(r2)));
						break;
					}
					case CONVERT_I64_TO_I32:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(int)reg(rs));
						break;
					}
					case CONVERT_I32_TO_I64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(int)reg(rs));
						break;
					}
					case CONVERT_I64_TO_I16:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(short)reg(rs));
						break;
					}
					case CONVERT_I16_TO_I64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(short)reg(rs));
						break;
					}
					case CONVERT_I64_TO_I8:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(byte)reg(rs));
						break;
					}
					case CONVERT_I8_TO_I64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,(byte)reg(rs));
						break;
					}
					case CONVERT_I64_TO_FLOAT32:{
						int rd=u8(pc++), rs=u8(pc++);
						float f=(float)reg(rs);
						setReg(rd,Float.floatToRawIntBits(f));
						break;
					}
					case CONVERT_I32_TO_FLOAT32:{
						int rd=u8(pc++), rs=u8(pc++);
						float f=(float)(int)reg(rs);
						setReg(rd,Float.floatToRawIntBits(f));
						break;
					}
					case CONVERT_FLOAT32_TO_I64:{
						int rd=u8(pc++), rs=u8(pc++);
						float f=Float.intBitsToFloat((int)reg(rs));
						setReg(rd,(long)f);
						break;
					}
					case CONVERT_FLOAT32_TO_I32:{
						int rd=u8(pc++), rs=u8(pc++);
						float f=Float.intBitsToFloat((int)reg(rs));
						setReg(rd,(int)f);
						break;
					}
					case CONVERT_I64_TO_FLOAT64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits((double)reg(rs)));
						break;
					}
					case CONVERT_I32_TO_FLOAT64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits((int)reg(rs)));
						break;
					}
					case CONVERT_FLOAT64_TO_I64:{
						int rd=u8(pc++), rs=u8(pc++);
						double d=Double.longBitsToDouble(reg(rs));
						setReg(rd,(long)d);
						break;
					}
					case CONVERT_FLOAT64_TO_I32:{
						int rd=u8(pc++), rs=u8(pc++);
						double d=Double.longBitsToDouble(reg(rs));
						setReg(rd,(int)d);
						break;
					}
					case CONVERT_FLOAT64_TO_FLOAT32:{
						int rd=u8(pc++), rs=u8(pc++);
						float f=(float)Double.longBitsToDouble(reg(rs));
						setReg(rd,Float.floatToRawIntBits(f));
						break;
					}
					case CONVERT_FLOAT32_TO_FLOAT64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Float.intBitsToFloat((int)reg(rs))));
						break;
					}
					case ADD_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Double.longBitsToDouble(reg(r1))+Double.longBitsToDouble(reg(r2))));
						break;
					}
					case SUBTRACT_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Double.longBitsToDouble(reg(r1))-Double.longBitsToDouble(reg(r2))));
						break;
					}
					case MULTIPLY_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Double.longBitsToDouble(reg(r1))*Double.longBitsToDouble(reg(r2))));
						break;
					}
					case DIVIDE_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Double.longBitsToDouble(reg(r1))/Double.longBitsToDouble(reg(r2))));
						break;
					}
					case ADD_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						float r=Float.intBitsToFloat((int)reg(r1))+Float.intBitsToFloat((int)reg(r2));
						setReg(rd,Float.floatToRawIntBits(r));
						break;
					}
					case SUBTRACT_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						float r=Float.intBitsToFloat((int)reg(r1))-Float.intBitsToFloat((int)reg(r2));
						setReg(rd,Float.floatToRawIntBits(r));
						break;
					}
					case MULTIPLY_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						float r=Float.intBitsToFloat((int)reg(r1))*Float.intBitsToFloat((int)reg(r2));
						setReg(rd,Float.floatToRawIntBits(r));
						break;
					}
					case DIVIDE_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						float r=Float.intBitsToFloat((int)reg(r1))/Float.intBitsToFloat((int)reg(r2));
						setReg(rd,Float.floatToRawIntBits(r));
						break;
					}
					case NEGATE_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,reg(rs)^0x8000000000000000L);
						break;
					}
					case NEGATE_FLOAT_32:{
						int rd=u8(pc++), rs=u8(pc++);
						long out=(reg(rs)^0x80000000L)&0xffffffffL;
						setReg(rd,out);
						break;
					}
					case ABS_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,reg(rs)&0x7fffffffffffffffL);
						break;
					}
					case ABS_FLOAT_32:{
						int rd=u8(pc++), rs=u8(pc++);
						long out=(reg(rs)&0x7fffffffL)&0xffffffffL;
						setReg(rd,out);
						break;
					}
					case ROUND_FLOOR_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Math.floor(Double.longBitsToDouble(reg(rs)))));
						break;
					}
					case ROUND_CEIL_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Math.ceil(Double.longBitsToDouble(reg(rs)))));
						break;
					}
					case ROUND_TRUNC_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Math.rint(Double.longBitsToDouble(reg(rs)))));
						break;
					}
					case ROUND_NEAREST_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Math.rint(Double.longBitsToDouble(reg(rs)))));
						break;
					}
					case SQRT_FLOAT_64:{
						int rd=u8(pc++), rs=u8(pc++);
						setReg(rd,Double.doubleToRawLongBits(Math.sqrt(Double.longBitsToDouble(reg(rs)))));
						break;
					}
					case SQRT_FLOAT_32:{
						int rd=u8(pc++), rs=u8(pc++);
						float r=(float)Math.sqrt(Float.intBitsToFloat((int)reg(rs)));
						setReg(rd,Float.floatToRawIntBits(r));
						break;
					}
					case COMPARE_EQUAL_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))==Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_NOT_EQUAL_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))!=Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_LESS_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))<Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_LESS_EQUAL_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))<=Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_GREATER_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))>Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_GREATER_EQUAL_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Double.longBitsToDouble(reg(r1))>=Double.longBitsToDouble(reg(r2))?1:0);
						break;
					}
					case COMPARE_EQUAL_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))==Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case COMPARE_NOT_EQUAL_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))!=Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case COMPARE_LESS_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))<Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case COMPARE_LESS_EQUAL_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))<=Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case COMPARE_GREATER_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))>Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case COMPARE_GREATER_EQUAL_FLOAT_32:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						setReg(rd,Float.intBitsToFloat((int)reg(r1))>=Float.intBitsToFloat((int)reg(r2))?1:0);
						break;
					}
					case MIN_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						double fa=Double.longBitsToDouble(reg(r1)), fb=Double.longBitsToDouble(reg(r2));
						setReg(rd,Double.doubleToRawLongBits(fa<fb?fa:fb));
						break;
					}
					case MAX_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++);
						double fa=Double.longBitsToDouble(reg(r1)), fb=Double.longBitsToDouble(reg(r2));
						setReg(rd,Double.doubleToRawLongBits(fa>fb?fa:fb));
						break;
					}
					case FMA_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++), r3=u8(pc++);
						double r=Math.fma(Double.longBitsToDouble(reg(r1)),Double.longBitsToDouble(reg(r2)),Double.longBitsToDouble(reg(r3)));
						setReg(rd,Double.doubleToRawLongBits(r));
						break;
					}
					case FMSUB_FLOAT_64:{
						int rd=u8(pc++), r1=u8(pc++), r2=u8(pc++), r3=u8(pc++);
						double r=Math.fma(Double.longBitsToDouble(reg(r1)),Double.longBitsToDouble(reg(r2)),-Double.longBitsToDouble(reg(r3)));
						setReg(rd,Double.doubleToRawLongBits(r));
						break;
					}
					case JUMP:{
						long t=u32(pc);
						pc+=4;
						pc=pc+(int)t;   // rel32：相对下一条指令
						pcCheck();
						break;
					}
					case JUMP_IF_ZERO:{
						int rs=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(rs)==0){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_NON_ZERO:{
						int rs=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(rs)!=0){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_EQUAL:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)==reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_NOT_EQUAL:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)!=reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_LESS_INT:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)<reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					// ===== 浮点条件跳转（复刻 CodeDispatch.hpp，格式 rs1,rs2,target32） =====
					case JUMP_IF_EQUAL_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))==Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_NOT_EQUAL_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))!=Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_LESS_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))<Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_LESS_EQUAL_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))<=Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_GREATER_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))>Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_GREATER_EQUAL_FLOAT_64:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(Double.longBitsToDouble(reg(r1))>=Double.longBitsToDouble(reg(r2))){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_LESS_EQUAL_INT:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)<=reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_GREATER_INT:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)>reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_GREATER_EQUAL_INT:{
						int r1=u8(pc++), r2=u8(pc++);
						long t=u32(pc);
						pc+=4;
						if(reg(r1)>=reg(r2)){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_EQUAL_IMM:{
						int rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long t=u32(pc);
						pc+=4;
						if(reg(rs)==imm){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_NOT_EQUAL_IMM:{
						int rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long t=u32(pc);
						pc+=4;
						if(reg(rs)!=imm){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_LESS_INT_IMM:{
						int rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long t=u32(pc);
						pc+=4;
						if(reg(rs)<imm){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case JUMP_IF_GREATER_INT_IMM:{
						int rs=u8(pc++);
						int imm=(short)u16(pc);
						pc+=2;
						long t=u32(pc);
						pc+=4;
						if(reg(rs)>imm){
							pc=pc+(int)t;
							pcCheck();
						}
						break;
					}
					case CALL_RELATIVE_32:{
						long t=u32(pc);
						pc+=4;
						pushCall(pc);
						pc=pc+(int)t;   // rel32：相对下一条指令
						pcCheck();
						if(pc==cur.codeBase+0x5520){   // [diag] assertEqual(bool,bool) 入口：打印实参
							System.out.println("[AEbool] ret=0x"+Long.toHexString(readU64Abs(stackAbs(sp)))+" actual="+reg(1)+" expect="+reg(
									2)+" step="+stepCount);
						}
						if(verbose) System.out.println("[call] "+cur.name+"::0x"+Integer.toHexString(pc)+" step="+stepCount);
						break;
					}
					case CALL_ABSOLUTE_64:{
						long target=u64(pc);   // RELOC_ABS64：绝对偏移
						pc+=8;
						pushCall(pc);
						pc=(int)target;
						pcCheck();
						break;
					}
					case CALL_INDIRECT:{
						int rs=u8(pc++);
						long target=reg(rs);   // 纯绝对偏移（VTable 槽 / 函数指针，加载期绝对化）
						pushCall(pc);
						pc=(int)target;
						pcCheck();
						break;
					}
					case RETURN:{
						pc=(int)readU64Abs(stackAbs(sp));   // 弹 8 字节返回地址（贴近真机 ret）
						sp+=8;
						stackUnderflow();
						pcCheck();
						break;
					}
					case CALL_NATIVE:{
						long f=u64(pc);
						pc+=8;
						long nativeMod=u64(pc);   // RELOC_ABS64：目标模块指针（本 VM native 回调不需要，跳过）
						pc+=8;
						int argc=u8(pc++);
						callNative(f,argc);
						break;
					}
					case ENTER:{
						long sz=u16(pc);
						pc+=2;
						stackOverflow(sz+8);
						sp-=8;
						writeU64Abs(stackAbs(sp),fp);   // 保存旧 fp（push rbp）
						fp=sp;                          // 新 fp 指向旧 fp（mov rbp,rsp）
						sp-=sz;                         // 分配局部变量（sub rsp,N）
						break;
					}
					case LEAVE:{
						sp=fp;                          // mov rsp,rbp
						fp=(int)readU64Abs(stackAbs(sp)); // 恢复旧 fp（pop rbp）
						sp+=8;
						break;
					}
					case VM_MEM_ALLOCATE:{
						int rd=u8(pc++), rt=u8(pc++);
						setReg(rd,allocHeap(reg(rt)));
						break;
					}
					case VM_MEM_REALLOCATE:{
						int rd=u8(pc++), rs=u8(pc++), rt=u8(pc++);
						setReg(rd,allocHeap(reg(rt)));
						break;
					}
					case VM_MEM_FREE:{
						int rs=u8(pc++);
						setReg(rs,0);
						break;
					}
					case VM_MEMORY_COPY:{
						int rd=u8(pc++), rs=u8(pc++), rt=u8(pc++);
						long dst=reg(rd), src=reg(rs), sz=reg(rt);
						memCheck(dst,sz);
						memCheck(src,sz);
						System.arraycopy(mem,(int)src,mem,(int)dst,(int)sz);
						break;
					}
					case VM_MEMORY_MOVE:{
						int rd=u8(pc++), rs=u8(pc++), rt=u8(pc++);
						long dst=reg(rd), src=reg(rs), sz=reg(rt);
						memCheck(dst,sz);
						memCheck(src,sz);
						System.arraycopy(mem,(int)src,mem,(int)dst,(int)sz);
						break;
					}
					case VM_MEMORY_SET:{
						int rd=u8(pc++), rs=u8(pc++), rt=u8(pc++);
						long dst=reg(rd), sz=reg(rt);
						memCheck(dst,sz);
						java.util.Arrays.fill(mem,(int)dst,(int)(dst+sz),(byte)(reg(rs)&0xff));
						break;
					}
					case PUSH:{
						int rs=u8(pc++);
						stackOverflow(8);
						sp-=8;
						writeU64Abs(stackAbs(sp),reg(rs));
						break;
					}
					case POP:{
						int rd=u8(pc++);
						setReg(rd,readU64Abs(stackAbs(sp)));
						sp+=8;
						stackUnderflow();
						break;
					}
					case ADD_TO_STACK_POINTER:{
						long imm=u16(pc);
						pc+=2;
						sp+=imm;
						stackUnderflow();
						break;
					}
					case SUBTRACT_FROM_STACK_POINTER:{
						long imm=u16(pc);
						pc+=2;
						stackOverflow(imm);
						sp-=imm;
						break;
					}
					case LOAD_FROM_STACK_POINTER:{
						int rd=u8(pc++);
						long off=(short)u16(pc);
						pc+=2;
						long addr=sp+off;
						stackMemCheck(addr,8);
						// [diag] 第二个断言的 sp0 读取（a）
						if(instStart==cur.codeBase+0x14f80){
							System.out.println("[sp0] addr="+Long.toHexString(addr)+" val="+Long.toHexString(
									readU64Abs(stackAbs(addr)))+" sp="+sp+" step="+stepCount);
						}
						setReg(rd,readU64Abs(stackAbs(addr)));
						break;
					}
					case STORE_TO_STACK_POINTER:{
						long off=(short)u16(pc);
						pc+=2;
						int rs=u8(pc++);
						long addr=sp+off;
						stackMemCheck(addr,8);
						writeU64Abs(stackAbs(addr),reg(rs));
						break;
					}
					case LOAD_FROM_FRAME_POINTER:{
						int rd=u8(pc++);
						long off=(short)u16(pc);
						pc+=2;
						long addr=fp+off;
						stackMemCheck(addr,8);
						setReg(rd,readU64Abs(stackAbs(addr)));
						break;
					}
					case STORE_TO_FRAME_POINTER:{
						long off=(short)u16(pc);
						pc+=2;
						int rs=u8(pc++);
						long addr=fp+off;
						stackMemCheck(addr,8);
						writeU64Abs(stackAbs(addr),reg(rs));
						break;
					}
					case ATOMIC_ADD:{
						int rd=u8(pc++), ra=u8(pc++), rd2=u8(pc++);
						long addr=reg(ra);
						memCheck(addr,8);
						long old=readU64Abs(addr);
						writeU64Abs(addr,old+reg(rd2));
						setReg(rd,old);
						break;
					}
					case ATOMIC_CAS:{
						int rd=u8(pc++), ra=u8(pc++), re=u8(pc++), rn=u8(pc++);
						long addr=reg(ra);
						memCheck(addr,8);
						long exp=reg(re);
						long old=readU64Abs(addr);
						if(old==exp) writeU64Abs(addr,reg(rn));
						setReg(rd,old);
						break;
					}
					case MEMORY_FENCE:
						break;
					case NO_OPERATION:
						break;
					case THROW:{
						int rd=u8(pc++), rs=u8(pc++);
						long trap=u64(pc);   // RELOC_ABS64：绝对偏移（0xffffffffffffffff 哨兵=无捕获）
						pc+=8;
						setReg(0,reg(rs));
						setReg(1,pc-11);   // THROW op+rd+rs+imm64 = 11 字节
						setReg(2,0);
						setReg(3,sp);
						setReg(4,fp);
						setReg(5,0);
						// Legacy THROW/RETHROW ABI: r0 carries the value.
						controlRegisters[TRAP_CAUSE]=0;
						if(trap==0xffffffffffffffffL) return 0;
						pc=(int)trap;
						pcCheck();
						break;
					}
					case RETHROW:{
						long trap=u64(pc);
						pc+=8;
						setReg(1,pc-9);   // RETHROW op+imm64 = 9 字节
						setReg(2,0);
						setReg(3,sp);
						setReg(4,fp);
						setReg(5,0);
						// Legacy THROW/RETHROW ABI: r0 carries the value.
						controlRegisters[TRAP_CAUSE]=0;
						if(trap==0xffffffffffffffffL) return 0;
						pc=(int)trap;
						pcCheck();
						break;
					}
					case RAISE_SOFTWARE_EXCEPTION:{
						int rd=u8(pc++);
						int cause=u16(pc);
						pc+=2;
						enterTrap(cause,(int)reg(rd),pc);
						break;
					}
					case RAISE_BREAKPOINT_TRAP:{
						enterTrap(TRAP_CAUSE_ILLEGAL_INSTRUCTION,pc,pc);
						break;
					}
					case RETURN_FROM_TRAP:{
						if((controlRegisters[TRAP_STATUS]&TRAP_STATUS_IN_UNWIND)!=0){
							// The runtime selected a cleanup/catch target in r1/r2/r3.
							// Keep r0 (exception payload) and the other live registers.
							pc=(int)regs[1];
							sp=(int)regs[2];
							fp=(int)regs[3];
							controlRegisters[TRAP_STATUS]&=~TRAP_STATUS_IN_UNWIND;
							controlRegisters[TRAP_STATUS]&=~TRAP_STATUS_IN_TRAP_HANDLER;
							controlRegisters[TRAP_STATUS]|=TRAP_STATUS_TRAPS_ENABLED;
						}
						else{
							pc=(int)trapFrame[0];
							sp=(int)trapFrame[1];
							fp=(int)trapFrame[2];
							controlRegisters[TRAP_STATUS]=trapFrame[3];
							for(int i=0;i<REG_COUNT;i++) regs[i]=trapFrame[6+i];
							controlRegisters[TRAP_STATUS]&=~TRAP_STATUS_IN_TRAP_HANDLER;
						}
						if(controlRegisters[TRAP_DEPTH]>0) controlRegisters[TRAP_DEPTH]-=1;
						pcCheck();
						break;
					}
					case READ_WRITE_CONTROL_REGISTER:{
						int rd=u8(pc++);
						int csr=u16(pc);
						pc+=2;
						int rs=u8(pc++);
						if(csr<0||csr>=VM_CONTROL_REGISTER_COUNT) throw new Trap("bad CSR "+csr);
						long old=controlRegisters[csr];
						controlRegisters[csr]=reg(rs);
						setReg(rd,old);
						break;
					}
					case SET_CONTROL_REGISTER_BITS:{
						int rd=u8(pc++);
						int csr=u16(pc);
						pc+=2;
						int rs=u8(pc++);
						if(csr<0||csr>=VM_CONTROL_REGISTER_COUNT) throw new Trap("bad CSR "+csr);
						long old=controlRegisters[csr];
						controlRegisters[csr]=old|reg(rs);
						setReg(rd,old);
						break;
					}
					case CLEAR_CONTROL_REGISTER_BITS:{
						int rd=u8(pc++);
						int csr=u16(pc);
						pc+=2;
						int rs=u8(pc++);
						if(csr<0||csr>=VM_CONTROL_REGISTER_COUNT) throw new Trap("bad CSR "+csr);
						long old=controlRegisters[csr];
						controlRegisters[csr]=old&~reg(rs);
						setReg(rd,old);
						break;
					}
					case CONTEXT_RESTORE:{
						pc=(int)reg(1);   // 绝对偏移（编译器生成时已是绝对）
						sp=(int)reg(2);
						fp=(int)reg(3);
						pcCheck();
						break;
					}
					case HALT:{
						// [diag] halt 前指令历史（倒序，最近在前）
						System.out.println(
								"[hist] halt at modOff=0x"+Integer.toHexString(instStart-cur.codeBase)+" sp="+sp+" fp="+fp+" step="+stepCount);
						System.out.println(walkStack());
						int n=Math.min(512,histIdx);
						for(int k=1;k<=n;k++){
							int idx=(histIdx-k+histPc.length)%histPc.length;
							int h=histPc[idx];
							int mo=h-cur.codeBase;
							System.out.println("  hist["+k+"] 0x"+Integer.toHexString(mo));
						}
						return 0;
					}
					default:{
						// 复刻 default: UNKNOWN_INST_CHECK
						System.out.println("Unknown instruction: "+op+" @pc="+instStart);
						break;
					}
				}
				prevInstStart=instStart;
			}catch(TrapDispatched t){
				// 硬件 trap 已把寄存器与 pc 设好（pc=trap_entry），中断当前指令后从 trap_entry 继续
				pcCheck();   // 全模块反查（对齐 C++ PC_CHECK，pc 可跨模块）
				continue dispatch;
			}catch(TrapUnhandled t){
				// 无语言级捕获：静默结束（对齐 C++ VM_FAULT_RECOVER 的 return）
				return 0;
			}
		}
	}
	Mod resolveImportMod(int importIdx){
		ImportEntry imp=cur.imports.get(importIdx);
		String modName=poolStr(cur,imp.moduleNameOffset);
		Mod m=modules.get(modName);
		if(m==null) throw new Trap("import module not loaded: "+modName);
		return m;
	}
	/**
	 * native 回调表（复刻 HotPotVM.native_funcs）：CALL_NATIVE 按 funcPtr 查表调用
	 */
	public interface NativeFunc{
		long call(long[] args);
	}
	/**
	 * 硬件 trap 已分派到 trap_entry 的内部信号：中断当前指令（其后续读内存会再次越界），
	 * run() 的 dispatch 循环捕获后从 trap_entry 继续。
	 */
	static final class TrapDispatched extends RuntimeException{}
	/**
	 * 无语言级捕获（trap_entry 未设置）：静默结束 dispatch（对齐 C++ VM_FAULT_RECOVER 的 return）
	 */
	static final class TrapUnhandled extends RuntimeException{}
	public static class Mod{
		public int id;            // VM 运行时分配的模块 id（1 起；槽值高位编码用，0=未分配）
		public String name;
		public byte[] code;
		public int codeSize;
		public int codeBase;      // 方案 A：code 段在共享 mem 里的绝对基址（pc 全局化）
		public int entry;
		public int trapEntry;
		public int rodataBase, rwBase;
		public List<ExportEntry> exports;
		public List<ImportEntry> imports;
		public List<RelocationEntry> relocations;
		public byte[] stringPool;
	}
	public static class Trap extends RuntimeException{
		public Trap(String m){super(m);}
	}
}
