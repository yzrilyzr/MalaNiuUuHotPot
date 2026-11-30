package yzrilyzr.niuuu.disasm;
import yzrilyzr.crypto.FAQCipher;
import yzrilyzr.crypto.FAQCipherInputStream;
import yzrilyzr.crypto.keys.FAQSecretKey;
import yzrilyzr.hotpot.*;
import yzrilyzr.hotpot.module.*;
import yzrilyzr.util.ByteUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * .vmm 反汇编器 —— 把加密的 .vmm 模块还原为可读的 .oa 汇编
 * <p>
 * 修复项：
 * 1. call_over_module 第二个操作数显示导入表符号名
 * 2. 栈帧/栈指针偏移按有符号 16 位显示
 * 3. 入口点 -1 显示为“(无，纯库模块)”
 * 4. [重构] readModule 已移入 {@link VMModule#readModule(DataInputStream,InstructionGenerator)}，
 * 本类只负责解密 / 读 .vsym / 输出文本
 */
public class VMMDisassembler{
	private static byte[] decodePages(DataInputStream in,VMCryptoMaterial header,byte[] key,int kind,
			List<VMCryptoMaterial.PageEntry> pages) throws Exception{
		ByteArrayOutputStream out=new ByteArrayOutputStream();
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
	private final InstructionGenerator generator;
	private final Map<Integer,VMI> reverseOpcode=new HashMap<>();
	public VMMDisassembler(InstructionGenerator generator){
		this.generator=generator;
		for(Map.Entry<VMI,Integer> e: generator.getOpCodes().entrySet()){
			reverseOpcode.put(e.getValue(),e.getKey());
		}
	}
	public String decompile(byte[] encryptedBytes) throws Exception{
		return decompile(new ByteArrayInputStream(encryptedBytes));
	}
	// ============================================================
	// 入口
	// ============================================================
	public String decompile(InputStream encrypted) throws Exception{
		return decompile(encrypted,null);
	}
	public String decompile(InputStream encrypted,InputStream vsymIn) throws Exception{
		byte[] GCM_IV=new byte[12];
		ByteUtil.readFully(encrypted,GCM_IV);
		DataInputStream headerIn=new DataInputStream(encrypted);
		VMCryptoMaterial header=VMCryptoMaterial.read(headerIn);
		byte[] AES_KEY=header.getDataKey(generator.getCryptoMaterial().privateKeyDer);
		byte[] codeBytes=decodePages(headerIn,header,AES_KEY,0,header.codePages);
		byte[] rodataBytes=decodePages(headerIn,header,AES_KEY,1,header.rodataPages);
		FAQSecretKey secretKey=new FAQSecretKey(AES_KEY);
		FAQCipher cipher=new FAQCipher();
		cipher.setIV(GCM_IV);
		cipher.setTagLength(VMCryptoMaterial.TAG_LENGTH);
		cipher.init("AES/GCM/NoPadding",FAQCipher.DECRYPT_MODE,secretKey);
		FAQCipherInputStream cipherIn=new FAQCipherInputStream(encrypted,cipher);
		LzssInputStream lz=new LzssInputStream(cipherIn);
		DataInputStream dis=new DataInputStream(lz);
		// ★ 模块解析委托给 VMModule
		VMModule module=VMModule.readModule(dis,generator,codeBytes,rodataBytes);
		DisasmModule m=new DisasmModule(module);
		if(vsymIn!=null){
			readSymFile(module.moduleName,m.localLabels,m.rwVariables,vsymIn);
		}
		return disassemble(m);
	}
	/**
	 * 读取 .vsym 符号文件
	 * <p>
	 * 格式（全部大端序）：
	 * [4]   magic       = "VSYM"
	 * [4]   version     = 1 或 2
	 * [UTF] moduleName
	 * [4]   labelCount
	 * foreach: [4] offset, [UTF] name
	 * version >= 2 时追加：
	 * [4]   rwVarCount
	 * foreach: [4] offset, [UTF] name
	 */
	private void readSymFile(String moduleName,List<LocalLabelEntry> localLabels,List<RwVarEntry> rwVariables,InputStream vsymIn) throws IOException{
		DataInputStream dis=new DataInputStream(vsymIn);
		byte[] magic=new byte[4];
		dis.readFully(magic);
		if(!"VSYM".equals(new String(magic,StandardCharsets.US_ASCII))){
			throw new IOException("无效的 .vsym 文件");
		}
		int version=dis.readInt();
		if(version!=1&&version!=2){
			throw new IOException("不支持的 .vsym 版本: "+version);
		}
		String symModuleName=dis.readUTF();
		if(!symModuleName.equals(moduleName)){
			System.err.println("[VMMDisassembler] 警告: .vsym 模块名不匹配");
		}
		// local labels
		int count=dis.readInt();
		for(int i=0;i<count;i++){
			int offset=dis.readInt();
			String name=dis.readUTF();
			localLabels.add(new LocalLabelEntry(offset,name));
		}
		// rw variables（version >= 2）
		if(version>=2){
			int rwCount=dis.readInt();
			for(int i=0;i<rwCount;i++){
				int offset=dis.readInt();
				String name=dis.readUTF();
				rwVariables.add(new RwVarEntry(offset,name));
			}
		}
	}
	// ============================================================
	// 反汇编
	// ============================================================
	private String disassemble(DisasmModule m){
		StringBuilder sb=new StringBuilder();
		// ========== Header 注释 ==========
		sb.append("; ============================================\n");
		sb.append("; 模块名  : ").append(m.name).append("\n");
		sb.append("; 版本    : ").append(m.version).append("\n");
		if(m.entryPoint<0){
			sb.append("; 入口点  : (无，纯库模块)\n");
		}
		else{
			sb.append("; 入口点  : 0x").append(Integer.toHexString(m.entryPoint)).append("\n");
		}
		sb.append("; 代码大小: ").append(m.code.length).append(" 字节\n");
		sb.append("; rodata  : ").append(m.rodata.length).append(" 字节\n");
		sb.append("; rw      : ").append(m.rw.length).append(" 字节\n");
		sb.append("; ============================================\n\n");
		// ========== Imports ==========
		for(ImportEntry imp: m.imports){
			String symName=readStringFromPool(m.stringPool,imp.nameOffset);
			String modName=readStringFromPool(m.stringPool,imp.moduleNameOffset);
			sb.append(".import ").append(modName).append(" { ").append(symName).append(" }\n");
		}
		if(!m.imports.isEmpty()) sb.append("\n");
		// ========== Exports ==========
		for(ExportEntry exp: m.exports){
			String name=readStringFromPool(m.stringPool,exp.nameOffset);
			String kind=kindName(exp.kind);
			sb.append(".export ").append(kind).append(": ").append(name).append("\n");
		}
		if(!m.exports.isEmpty()) sb.append("\n");
		// ========== rodata ==========
		sb.append(".rodata:\n");
		for(GlobalDataEntry e: m.rodataEntries){
			sb.append("    ").append(formatRodataEntry(m,e)).append("\n");
		}
		sb.append("\n");
		// ========== rwdata ==========
		sb.append(".rwdata:\n");
		Set<Integer> printedOffsets=new HashSet<>();
		// 1. 先输出 .vsym 里的 rw 变量
		for(RwVarEntry rv: m.rwVariables){
			sb.append("    ").append(rv.name).append("    8    ; @0x").append(Integer.toHexString(rv.offset)).append("\n");
			printedOffsets.add(rv.offset);
		}
		// 2. 再补充 exports 里的 rw 变量（未在 .vsym 中的）
		for(ExportEntry exp: m.exports){
			if(exp.kind!=ExportEntry.KIND_RW_DATA) continue;
			if(printedOffsets.contains(exp.address)) continue;
			String name=readStringFromPool(m.stringPool,exp.nameOffset);
			sb.append("    ").append(name).append("    8    ; @0x").append(Integer.toHexString(exp.address)).append("\n");
		}
		sb.append("\n");
		// ========== 收集跳转目标作为标签 ==========
		Map<Integer,String> labels=collectLabels(m);
		// ========== text ==========
		sb.append(".text\n");
		disassembleCode(m,labels,sb);
		return sb.toString();
	}
	// ============================================================
	// 字符串池读取
	// ============================================================
	private String readStringFromPool(byte[] pool,int offset){
		try{
			return yzrilyzr.mala.CodeUtil.readEncodedString(pool,offset);
		}catch(RuntimeException e){
			return "<invalid>";
		}
	}
	private String kindName(byte kind){
		switch(kind){
			case ExportEntry.KIND_FUNCTION:
				return "fn";
			case ExportEntry.KIND_CONSTANT:
				return "rodata";
			case ExportEntry.KIND_RW_DATA:
				return "rwdata";
			case ExportEntry.KIND_VTABLE:
				return "vtable";
			default:
				return "unknown";
		}
	}
	// ============================================================
	// rodata 条目格式化
	// ============================================================
	private String formatRodataEntry(DisasmModule m,GlobalDataEntry e){
		int offset=e.offset;
		switch(e.type){
			case GlobalDataEntry.TYPE_INT:{
				if(offset+8>m.rodata.length) return "int_?? <越界>";
				long v=readLongBE(m.rodata,offset);
				return "int_0x"+Integer.toHexString(offset)+" = "+v+"L";
			}
			case GlobalDataEntry.TYPE_FLOAT:{
				if(offset+8>m.rodata.length) return "float_?? <越界>";
				long bits=readLongBE(m.rodata,offset);
				double d=Double.longBitsToDouble(bits);
				return "float_0x"+Integer.toHexString(offset)+" = "+d;
			}
			case GlobalDataEntry.TYPE_STRING:{
				if(offset+2>m.rodata.length) return "str_?? <越界>";
				int len=((m.rodata[offset]&0xFF)<<8)|(m.rodata[offset+1]&0xFF);
				if(offset+2+len>m.rodata.length) return "str_?? <越界>";
				String s=new String(m.rodata,offset+2,len,StandardCharsets.UTF_8);
				String escaped=s.replace("\\","\\\\").replace("\"","\\\"");
				return "str_0x"+Integer.toHexString(offset)+" = \""+escaped+"\"";
			}
			default:
				return "unknown_type_"+e.type+" @0x"+Integer.toHexString(offset);
		}
	}
	// ============================================================
	// 标签收集：Pass 1
	// ============================================================
	private Map<Integer,String> collectLabels(DisasmModule m){
		Map<Integer,String> labels=new TreeMap<>();
		// 1. 入口点
		if(m.entryPoint>=0&&m.entryPoint<m.code.length){
			labels.put(m.entryPoint,"_module_load_");
		}
		// 2. 导出函数
		for(ExportEntry exp: m.exports){
			if(exp.kind!=ExportEntry.KIND_FUNCTION) continue;
			String name=readStringFromPool(m.stringPool,exp.nameOffset);
			labels.put(exp.address,name);
		}
		for(LocalLabelEntry ll: m.localLabels){
			labels.putIfAbsent(ll.offset,ll.name);
		}
		// 3. 扫描代码，收集跳转/调用目标
		int pc=0;
		while(pc<m.code.length){
			int opByte=m.code[pc]&0xFF;
			VMI op=reverseOpcode.get(opByte);
			if(op==null){
				pc++;
				continue;
			}
			pc++;
			InstructionFormat fmt=InstructionFormatMap.get(op);
			if(fmt==null) continue;
			for(int i=0;i<fmt.getOperandCount();i++){
				OperandType t=fmt.getOperandType(i);
				int size=OperandType.getOperandSize(t);
				if(t==OperandType.MODULE_INTERNAL_OFFSET&&isJumpOp(op)){
					int target=readIntBE(m.code,pc);
					labels.putIfAbsent(target,"L_"+target);
				}
				pc+=size;
			}
		}
		return labels;
	}
	// ============================================================
	// 反汇编代码主体：Pass 2
	// ============================================================
	private void disassembleCode(DisasmModule m,Map<Integer,String> labels,StringBuilder sb){
		int pc=0;
		while(pc<m.code.length-1){
			String label=labels.get(pc);
			if(label!=null){
				sb.append(label).append(":\n");
			}
			int instStart=pc;
			int opByte=m.code[pc]&0xFF;
			pc++;
			VMI op=reverseOpcode.get(opByte);
			if(op==null){
				sb.append("    ; 未知操作码 0x").append(Integer.toHexString(opByte)).append(" @0x").append(Integer.toHexString(instStart)).append("\n");
				continue;
			}
			InstructionFormat fmt=InstructionFormatMap.get(op);
			if(fmt==null){
				sb.append("    ; 无格式定义: ").append(op.name()).append("\n");
				continue;
			}
			sb.append(String.format("%08x: ",instStart)).append(op.name().toLowerCase());
			// ============================================================
			// 特判 CALL_ABSOLUTE_64：新格式 op + u64(绝对偏移占位 0)，
			// 经重定位表（RELOC_CALL_MODULE，offset 指向操作数位置）显示为 (模块名, 函数名)
			// ============================================================
			if(op==VMI.CALL_ABSOLUTE_64){
				long target=readLongBE(m.code,pc);
				pc+=8;
				RelocationEntry rel=null;
				for(RelocationEntry r: m.relocations){
					if(r.type==RelocationEntry.RELOC_CALL_MODULE&&r.offset==instStart+1){
						rel=r;
						break;
					}
				}
				if(rel!=null&&rel.importEntryIndex>0&&rel.importEntryIndex-1<m.imports.size()){
					ImportEntry imp=m.imports.get(rel.importEntryIndex-1);
					String moduleName=readStringFromPool(m.stringPool,imp.moduleNameOffset);
					String funcName=readStringFromPool(m.stringPool,imp.nameOffset);
					sb.append(" ").append(moduleName).append(", ").append(funcName);
				}
				else{
					sb.append(" 0x").append(Long.toHexString(target));
				}
			}
			else{
				for(int i=0;i<fmt.getOperandCount();i++){
					sb.append(i==0?" ":", ");
					OperandType t=fmt.getOperandType(i);
					pc=readOperand(m,pc,t,op,i,labels,sb);
				}
			}
			sb.append("\n");
		}
	}
	private long readLongBE(byte[] data,int offset){
		long v=0;
		for(int i=0;i<8;i++){
			v=(v<<8)|(data[offset+i]&0xFF);
		}
		return v;
	}
	private boolean isJumpOp(VMI op){
		switch(op){
			case JUMP:
			case JUMP_IF_ZERO:
			case JUMP_IF_NON_ZERO:
			case CALL_RELATIVE_32:
				return true;
			default:
				return false;
		}
	}
	// ============================================================
	// 大端读取工具
	// ============================================================
	private int readIntBE(byte[] data,int offset){
		return ((data[offset]&0xFF)<<24)|((data[offset+1]&0xFF)<<16)|((data[offset+2]&0xFF)<<8)|(data[offset+3]&0xFF);
	}
	// ============================================================
	// 读取并格式化单个操作数
	// ============================================================
	private int readOperand(DisasmModule m,int pc,OperandType t,VMI op,int operandIndex,Map<Integer,String> labels,StringBuilder sb){
		byte[] code=m.code;
		switch(t){
			case REGISTER -> {
				int r=code[pc++]&0xFF;
				sb.append("r").append(r);
				return pc;
			}
			case IMMEDIATE8 -> {
				int v=code[pc++]&0xFF;
				sb.append(v);
				return pc;
			}
			case IMMEDIATE16 -> {
				int v=((code[pc]&0xFF)<<8)|(code[pc+1]&0xFF);
				pc+=2;
				if(isSignedOffsetOperand(op)){
					sb.append((short)v);
				}
				else{
					sb.append(v);
				}
				return pc;
			}
			case IMMEDIATE32 -> {
				int v=readIntBE(code,pc);
				pc+=4;
				sb.append(v);
				return pc;
			}
			case IMMEDIATE64 -> {
				long v=readLongBE(code,pc);
				pc+=8;
				sb.append(v).append("L");
				return pc;
			}
			case MODULE_INTERNAL_OFFSET -> {
				int target=readIntBE(code,pc);
				pc+=4;
				if(isJumpOp(op)&&labels.containsKey(target)){
					sb.append(labels.get(target));
				}
				else{
					sb.append("0x").append(Integer.toHexString(target));
				}
				return pc;
			}
			case MEM_BASE_ID -> {
				// 基址空间 ID（1 字节，与 HotPotVM.h 的 BaseId 一致）
				int baseId=code[pc++]&0xFF;
				switch(baseId){
					case 0 -> sb.append("HEAP");
					case 1 -> sb.append("RODATA");
					case 2 -> sb.append("RWDATA");
					case 3 -> sb.append("STACK");
					case 4 -> sb.append("TLS");
					case 5 -> sb.append("FRAME");
					default -> sb.append("BASE_").append(baseId);
				}
				return pc;
			}
			case ABSOLUTE_ADDRESS -> {
				long v=readLongBE(code,pc);
				pc+=8;
				sb.append("0x").append(Long.toHexString(v));
				return pc;
			}
			case NATIVE_ID -> {
				long v=readLongBE(code,pc);
				pc+=8;
				sb.append("native_").append(Long.toHexString(v));
				return pc;
			}
			default -> {
				sb.append("<?").append(t).append(">");
				return pc;
			}
		}
	}
	private boolean isSignedOffsetOperand(VMI op){
		switch(op){
			case LOAD_FROM_FRAME_POINTER:
			case STORE_TO_FRAME_POINTER:
			case LOAD_FROM_STACK_POINTER:
			case STORE_TO_STACK_POINTER:
				return true;
			default:
				return false;
		}
	}
	private String findRwVarName(DisasmModule m,int offset){
		for(RwVarEntry rv: m.rwVariables){
			if(rv.offset==offset) return rv.name;
		}
		return null;
	}
	public String decompile(byte[] vmmBytes,byte[] vsymBytes) throws Exception{
		InputStream vmmIn=new ByteArrayInputStream(vmmBytes);
		InputStream vsymIn=(vsymBytes!=null)?new ByteArrayInputStream(vsymBytes):null;
		return decompile(vmmIn,vsymIn);
	}
	// ============================================================
	// 内部数据结构
	// ============================================================
	/**
	 * 反汇编上下文：把 VMModule 的段数据 + .vsym 的符号数据放在一起，
	 * 以免向每个方法都传一堆独立参数。
	 */
	private static class DisasmModule{
		final VMModule module;
		final int version;
		final int entryPoint;
		final String name;
		final byte[] code;
		final byte[] rodata;
		final byte[] rw;
		final byte[] stringPool;
		final List<ExportEntry> exports;
		final List<ImportEntry> imports;
		final List<GlobalDataEntry> rodataEntries;
		final List<RelocationEntry> relocations;
		final List<LocalLabelEntry> localLabels=new ArrayList<>();
		final List<RwVarEntry> rwVariables=new ArrayList<>();
		DisasmModule(VMModule m){
			this.module=m;
			this.version=m.version;
			this.entryPoint=m.entryPoint;
			this.name=m.moduleName;
			this.code=m.code.toByteArray();
			this.rodata=m.rodata.toByteArray();
			this.rw=m.rwdata.toByteArray();
			this.stringPool=m.stringPool.toByteArray();
			this.exports=m.exports;
			this.imports=m.imports;
			this.rodataEntries=m.roEntries;
			this.relocations=m.relocations;
		}
	}
	private static class RwVarEntry{
		final int offset;
		final String name;
		RwVarEntry(int offset,String name){
			this.offset=offset;
			this.name=name;
		}
	}
	private static class LocalLabelEntry{
		final int offset;
		final String name;
		LocalLabelEntry(int offset,String name){
			this.offset=offset;
			this.name=name;
		}
	}
}