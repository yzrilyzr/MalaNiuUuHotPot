package yzrilyzr.hotpot;
import java.io.*;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class InstructionGenerator{
	Map<VMI,Integer> opcodes;
	private VMCryptoMaterial cryptoMaterial;
	public void load(String javaPath) throws Exception{
		ObjectInputStream oos=new ObjectInputStream(new FileInputStream(javaPath));
		opcodes=(Map<VMI,Integer>)oos.readObject();
		oos.close();
		File cf=new File(cryptoPath(javaPath));
		if(!cf.isFile()) throw new FileNotFoundException("缺少 vmm 密钥材料文件: "+cf.getAbsolutePath());
		ObjectInputStream cos=new ObjectInputStream(new FileInputStream(cf));
		cryptoMaterial=(VMCryptoMaterial)cos.readObject();
		cos.close();
	}
	public String cryptoPath(String javaPath){
		if(javaPath==null) return null;
		return javaPath.endsWith(".jo")?javaPath.substring(0,javaPath.length()-3)+"_crypto.jo":javaPath+"_crypto";
	}
	public void generate(String headerPath,String javaPath) throws Exception{
		// 随机化指令名称和编码
		opcodes=new LinkedHashMap<>();
		List<Integer> usedCodes=new ArrayList<>();
		SecureRandom rand=new SecureRandom();
		for(VMI op: VMI.values()){
			int code;
			do{
				code=rand.nextInt(256);
			}while(code==0||usedCodes.contains(code));
			opcodes.put(op,code);
			usedCodes.add(code);
		}
		// 按操作码值排序
		List<Map.Entry<VMI,Integer>> entries=new ArrayList<>(opcodes.entrySet());
		entries.sort(Map.Entry.comparingByValue());
		Map<VMI,Integer> sorted=new LinkedHashMap<>();
		for(Map.Entry<VMI,Integer> entry: entries){
			sorted.put(entry.getKey(),entry.getValue());
		}
		opcodes=sorted;
		cryptoMaterial=VMCryptoMaterial.generate();
		// 写入C++头文件
		writeHeaderFile(headerPath,opcodes,cryptoMaterial);
		// 写入Java映射文件
		writeMappingFile(javaPath,opcodes);
		writeCryptoFile(cryptoPath(javaPath),cryptoMaterial);
	}
	private void writeHeaderFile(String path,Map<VMI,Integer> opcodes,VMCryptoMaterial crypto) throws Exception{
		PrintStream ps=new PrintStream(new FileOutputStream(path+".h"));
		ps.println("//File: "+path+".h [Auto generated file. Do not modify.]");
		ps.println("#pragma once");
		ps.println("#ifndef _VM_INSTRUCTIONS_H_");
		ps.println("#define _VM_INSTRUCTIONS_H_");
		ps.println("#include \"array/Array.hpp\"");
		ps.println();
		ps.println("namespace yzrilyzr_hotpotvm{");
		ps.println("class VMI{");
		ps.println("   public:");
		for(Map.Entry<VMI,Integer> e: opcodes.entrySet()){
			ps.print("\t\tstatic constexpr int ");
			ps.print(e.getKey().name());
			ps.print(" = 0x");
			ps.print(Integer.toHexString(e.getValue()));
			ps.println(";");
		}
		ps.print("\t\tstatic constexpr uint32_t COMPAT_HASH = ");
		ps.print(hashCode()&0xffffffffL);
		ps.println(";");
		ps.println("\t\tstatic uint64_t get_secure_hash() {");
		ps.println("\t\t\tuint64_t hash = "+opcodes.size()+";");
		ps.println("\t\t\tauto mix = [&](uint64_t op) {");
		ps.println("\t\t\t\thash ^= op + 0x8e3779b9ULL + (hash << 6) + (hash >> 2);");
		ps.println("\t\t\t};");
		for(Map.Entry<VMI,Integer> e: opcodes.entrySet()){
			ps.println("\t\t\tmix("+e.getKey().name()+");");
		}
		ps.println("\t\t\treturn hash;");
		ps.println("\t\t}");
		ps.println("\t};");
		// 版本私钥（X.509/PKCS#8 DER），随 VM 二进制分发
		ps.println("\tstatic constexpr uint8_t VM_PRIVATE_KEY[] = {");
		byte[] der=crypto.privateKeyDer;
		for(int i=0;i<der.length;i++){
			ps.print("\t\t0x"+String.format("%02x",der[i]&0xff));
			ps.println(i==der.length-1?"":",");
		}
		ps.println("\t};");
		//格式导出
		ps.println("\tenum OperandType{");
		for(OperandType e: OperandType.values()){
			ps.print("\t\t");
			ps.print(e.name());
			ps.println(",");
		}
		ps.println("\t};");
		// 常量格式表：操作码到操作数类型/宽度/字节序转换位的直接映射，零堆分配。
		ps.println("\tstruct OpFormat{");
		ps.println("\t\tuint8_t count;");
		ps.println("\t\tuint8_t types[4];");
		ps.println("\t\tuint8_t sizes[4];");
		ps.println("\t\tuint8_t swapMask;");
		ps.println("\t};");
		Map<Integer,VMI> byCode=new LinkedHashMap<>();
		for(Map.Entry<VMI,Integer> e: opcodes.entrySet()) byCode.put(e.getValue(),e.getKey());
		ps.println("\tstatic constexpr OpFormat OP_FORMATS[256]={");
		for(int code=0;code<256;code++){
			VMI op=byCode.get(code);
			InstructionFormat format=op==null?null:InstructionFormatMap.get(op);
			int cnt=format==null?0:format.getOperandCount();
			if(cnt>4) throw new IllegalStateException("InstructionFormat exceeds 4 operands: "+op);
			StringBuilder types=new StringBuilder();
			StringBuilder sizes=new StringBuilder();
			int mask=0;
			for(int i=0;i<4;i++){
				OperandType t=i<cnt?format.getOperandType(i):null;
				if(i>0){types.append(',');sizes.append(',');}
				types.append(t==null?"0":"(uint8_t)"+t.name());
				int sz=t==null?0:OperandType.getOperandSize(t);
				sizes.append(sz);
				if(t!=null&&needsByteSwap(t)) mask|=1<<i;
			}
			ps.print("\t\t{"+cnt+",{"+types+"},{"+sizes+"},"+mask+"}");
			ps.println(code==255?"":",");
		}
		ps.println("\t};");
		ps.println("class InstructionFormat{");
		ps.println("   public:");
		ps.println("\t\tstatic constexpr uint8_t MAX_OPERANDS=4;");
		ps.println("\t\tstatic const OpFormat& get(uint8_t op){ return OP_FORMATS[op]; }");
		ps.println("\t\tstatic uint8_t getOperandTypeSize(OperandType t){");
		ps.println("\t\t\tswitch(t){");
		for(OperandType t: OperandType.values()){
			ps.print("\t\t\t\tcase ");
			ps.print(t.name());
			ps.println(":");
			ps.print("\t\t\t\t\treturn ");
			ps.print(OperandType.getOperandSize(t));
			ps.println(";");
		}
		ps.println("\t\t\t}");
		ps.println("\t\t}");
		ps.println("\t};");
		ps.println("}");
		// ====== 导出跳转表 ======
		ps.println();
		ps.println("#ifndef HOTPOTVM_X_MACRO_JUMP_TABLE");
		ps.println("#define HOTPOTVM_X_MACRO_JUMP_TABLE \\");
		ps.println("static const void* op_labels[256] = { \\");
		ps.println("    [0 ... 255] = &&L_UNKNOWN, \\");
		int count=0;
		for(Map.Entry<VMI,Integer> e: opcodes.entrySet()){
			ps.print("\t[0x");
			ps.print(Integer.toHexString(e.getValue()));
			ps.print("] = &&L_");
			ps.print(e.getKey().name());
			count++;
			if(count<opcodes.size()){
				ps.println(",\\");
			}
			else{
				ps.println("\\");
			}
		}
		ps.println("};");
		ps.println("#endif // HOTPOTVM_X_MACRO_JUMP_TABLE");
		ps.println();
		ps.println("#endif // _VM_INSTRUCTIONS_H_");
		ps.flush();
		ps.close();
	}
	private void writeMappingFile(String javaPath,Map<VMI,Integer> opcodes) throws Exception{
		ObjectOutputStream oos=new ObjectOutputStream(new FileOutputStream(javaPath));
		oos.writeObject(opcodes);
		oos.flush();
		oos.close();
	}
	private void writeCryptoFile(String path,VMCryptoMaterial crypto) throws Exception{
		ObjectOutputStream oos=new ObjectOutputStream(new FileOutputStream(path));
		oos.writeObject(crypto);
		oos.flush();
		oos.close();
	}
	private static boolean needsByteSwap(OperandType t){
		switch(t){
			case IMMEDIATE16:
			case IMMEDIATE32:
			case IMMEDIATE64:
			case NATIVE_ID:
			case ABSOLUTE_ADDRESS:
			case MODULE_INTERNAL_OFFSET:
				return true;
			default:
				return false;
		}
	}
	@Override
	public int hashCode(){
		int hash=opcodes.size();
		for(int op: opcodes.values()){
			hash^=op+0x9e3779b9+(hash<<6)+(hash >>> 2);
		}
		return hash;
	}
	public byte[] key(){
		return cryptoMaterial!=null?cryptoMaterial.getDataKey():null;
	}
	public VMCryptoMaterial getCryptoMaterial(){
		return cryptoMaterial;
	}
	public Map<VMI,Integer> getOpCodes(){
		return opcodes;
	}
}
