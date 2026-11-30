package yzrilyzr.hotpot;
import yzrilyzr.util.Util;

import java.io.*;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static yzrilyzr.mala.CodeUtil.generateRandomName;

public class NativeFunctionGenerator{
	Map<NatFunc,Long> nativeFuncIDs;
	public NativeFunctionGenerator(){
	}
	public void load(String javaPath) throws Exception{
		ObjectInputStream oos=new ObjectInputStream(new FileInputStream(javaPath));
		nativeFuncIDs=(Map<NatFunc,Long>)oos.readObject();
		oos.close();
	}
	public void generate(String nativeConfigPath,String headerPath,String javaPath) throws Exception{
		String[] nNames=Util.readwithN(nativeConfigPath).split("\n");
		nativeFuncIDs=new LinkedHashMap<>();
		List<Long> usedCodes=new ArrayList<>();
		SecureRandom rand=new SecureRandom();
		for(String s: nNames){
			s=s.trim();
			if(s.isEmpty()) continue;
			// 清单文件允许以 ; / # / // 开头的注释行，便于分组说明
			if(s.startsWith(";")||s.startsWith("#")||s.startsWith("//")) continue;
			String[] nameAndArg=s.split("@");
			if(nameAndArg.length!=2){
				throw new IllegalArgumentException("Invalid format: "+s);
			}
			String fName=nameAndArg[0].trim();
			long code;
			do{
				code=rand.nextLong();
			}while(code==0||usedCodes.contains(code));
			String[] argCounts=nameAndArg[1].trim().split(",");
			int[] ac=new int[argCounts.length];
			for(int i=0;i<argCounts.length;i++){
				ac[i]=Integer.parseInt(argCounts[i].trim());
			}
			nativeFuncIDs.put(new NatFunc(fName,ac),code);
			usedCodes.add(code);
		}
		// 写入C++头文件
		writeHeaderFile(headerPath,nativeFuncIDs);
		// 写入Java映射文件
		writeMappingFile(javaPath,nativeFuncIDs);
	}
	private void writeHeaderFile(String path,Map<NatFunc,Long> opcodes) throws Exception{
		PrintStream h=new PrintStream(new FileOutputStream(path+".h"));
		PrintStream asm=new PrintStream(new FileOutputStream(path+".asm"));
		h.println("//File: "+path+".h [Auto generated file. Do not modify.]");
		h.println("#pragma once");
		h.println("#ifndef _VM_NATIVES_H_");
		h.println("#define _VM_NATIVES_H_");
		h.println("#include \"HotPotVM.h\"");
		h.println();
		h.println(
				"#define NF_ARGS yzrilyzr_hotpotvm::HotPotVM *vm, yzrilyzr_hotpotvm::VMModule *modu, uint64_t *args, uint8_t arg_count, uint64_t *ret");
		h.println();
		for(Map.Entry<NatFunc,Long> e: opcodes.entrySet()){
			NatFunc p=e.getKey();
			h.print("#define ");
			h.print(p.first);
			h.print(" ");
			h.print(generateRandomName(20));
			h.println();
		}
		for(Map.Entry<NatFunc,Long> e: opcodes.entrySet()){
			NatFunc p=e.getKey();
			h.print("void ");
			h.print(p.first);
			h.print("(NF_ARGS)");
			h.println(";");
		}
		h.println("namespace yzrilyzr_hotpotvm{");
		h.println("class VMNativeFunctionRegister{");
		h.println("   public:");
		h.println("\tstatic void registerNativeFunction(HotPotVM &vm){");
		for(Map.Entry<NatFunc,Long> e: opcodes.entrySet()){
			NatFunc p=e.getKey();
			h.print("\t\tvm.registerNativeFunction(0x");
			h.print(Long.toHexString(e.getValue()));
			h.print(", &");
			h.print(p.first);
			h.println(");");
		}
		h.println("\t}");
		h.println("};");
		h.println("}");
		h.println("#endif");
		h.flush();
		h.close();
		asm.print("; file: ");
		asm.print(path);
		asm.println(".asm");
		asm.println();
		asm.println(".rodata");
		for(Map.Entry<NatFunc,Long> e: opcodes.entrySet()){
			NatFunc p=e.getKey();
			asm.print("_nfid_");
			asm.print(p.first);
			asm.print(" = 0x");
			asm.println(Long.toHexString(e.getValue()));
		}
		asm.println();
		asm.println(".text");
		for(Map.Entry<NatFunc,Long> e: opcodes.entrySet()){
			NatFunc p=e.getKey();
			for(int argCount: p.second){
				asm.print(p.first);
				if(p.second.length>1){
					asm.print("_");
					asm.print(argCount);
				}
				asm.println(":");
				asm.print("    natcall _nfid_");
				asm.print(p.first);
				asm.print(", ");
				asm.println(argCount);
				asm.println("    ret");
				asm.println();
			}
		}
		for(NatFunc e: opcodes.keySet()){
			for(int argCount: e.second){
				asm.print(".export ");
				asm.print(e.first);
				if(e.second.length>1){
					asm.print("_");
					asm.print(argCount);
				}
				asm.println();
			}
		}
		asm.flush();
		asm.close();
	}
	private void writeMappingFile(String javaPath,Map<NatFunc,Long> opcodes) throws Exception{
		ObjectOutputStream oos=new ObjectOutputStream(new FileOutputStream(javaPath));
		oos.writeObject(opcodes);
		oos.flush();
		oos.close();
	}
	/**
	 * 按 (函数名, 参数数量) 查 native ID
	 */
	public long getID(String name,int argCount){
		if(nativeFuncIDs==null) return 0;
		for(Map.Entry<NatFunc,Long> e: nativeFuncIDs.entrySet()){
			NatFunc k=e.getKey();
			for(int i: k.second){
				String withArgCountName=k.second.length>1?k.first+"_"+i:k.first;
				if(!withArgCountName.equals(name)) continue;
				if(i==argCount) return e.getValue();
			}
		}
		return 0;
	}
	/**
	 * 是否存在某个 native 函数。支持两种写法：
	 * <ul>
	 *   <li>{@code name} —— 只要该名字注册过任意参数数量就返回 true；</li>
	 *   <li>{@code name@argCount} —— 该名字且指定参数数量。</li>
	 * </ul>
	 */
	public boolean hasFunction(String spec){
		if(spec==null||nativeFuncIDs==null||nativeFuncIDs.isEmpty()) return false;
		String name=spec;
		int count=-1;
		int at=spec.indexOf('@');
		if(at>=0){
			name=spec.substring(0,at).trim();
			try{ count=Integer.parseInt(spec.substring(at+1).trim()); }
			catch(NumberFormatException e){ return false; }
		}
		for(NatFunc k:nativeFuncIDs.keySet()){
			if(k==null||!name.equals(k.first)) continue;
			if(count<0) return k.second!=null&&k.second.length>0;
			for(int i:k.second) if(i==count) return true;
		}
		return false;
	}
	static class NatFunc implements Serializable{
		String first;
		int[] second;
		public NatFunc(String first,int[] second){
			this.first=first;
			this.second=second;
		}
	}
}
