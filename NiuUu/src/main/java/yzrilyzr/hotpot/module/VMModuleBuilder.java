package yzrilyzr.hotpot.module;
import yzrilyzr.hotpot.InstructionGenerator;
import yzrilyzr.hotpot.module.info.ConstantInfo;
import yzrilyzr.hotpot.module.info.ExportInfo;
import yzrilyzr.hotpot.module.info.ImportInfo;
import yzrilyzr.hotpot.module.info.RelocationInfo;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.util.ResetableBAOSWithDOS;

import java.io.IOException;
import java.util.*;
import java.util.function.Function;

/**
 * VMModule 构建工具类
 * <p>
 * 职责：
 * 1. 持有底层 {@link VMModule} 实例，负责其所有数据填充
 * 2. 维护编译期辅助信息（name/value/label 等 @NotInModuleFile 字段），
 * 与 VMModule 中的纯条目一一关联
 * 3. 对外暴露语义化 API，供 ASMCompiler 等前端调用
 * 4. 序列化委托给 {@link VMModule#toByte(InstructionGenerator)}
 * <p>
 * {@link VMModule} 本身保持“纯序列化”职责，不参与任何写入逻辑。
 */
public class VMModuleBuilder{
	// ==================== 符号表（段内偏移）====================
	/**
	 * 函数名 → code 段偏移
	 */
	public final Map<String,Integer> functionOffsets=new LinkedHashMap<>();
	/**
	 * 全局变量名 → rw 段偏移
	 */
	public final Map<String,Integer> globalOffsets=new LinkedHashMap<>();
	/**
	 * 常量名 → rodata 段偏移
	 */
	public final Map<String,Integer> constantOffsets=new LinkedHashMap<>();
	/**
	 * 字符串 → stringPool 偏移
	 */
	public final Map<String,Integer> stringOffsets=new HashMap<>();
	// ==================== 底层模块 ====================
	private final InstructionGenerator generator;
	private final VMModule vmModule=new VMModule();
	// ==================== 辅助信息（不进模块文件）====================
	private final List<ExportInfo> exportInfos=new ArrayList<>();
	private final Map<String,ExportInfo> exportMap=new LinkedHashMap<>();
	private final List<ImportInfo> importInfos=new ArrayList<>();
	private final List<ConstantInfo> constantInfos=new ArrayList<>();
	private final Map<String,ConstantInfo> constantMap=new LinkedHashMap<>();
	private final List<RelocationInfo> relocationInfos=new ArrayList<>();
	private final Map<String,Long> rwSymbolMap=new HashMap<>();
	private final Map<Integer,String> rodataAddrRelocLabels=new HashMap<>();
	// ==================== 内部状态 ====================
	private int currentCodePc=0;
	private long currentRwOffset=0;
	public VMModuleBuilder(InstructionGenerator generator){
		this.generator=generator;
	}
	public InstructionGenerator getGenerator(){return generator;}
	public String getModuleName(){return vmModule.moduleName;}
	public void setModuleName(String name){vmModule.moduleName=name;}
	public int getEntryPoint(){return vmModule.entryPoint;}
	public void setEntryPoint(int pc){vmModule.entryPoint=pc;}
	public int getTrapEntry(){return vmModule.trapEntry;}
	public void setTrapEntry(int pc){vmModule.trapEntry=pc;}
	public int getUnloadEntryPoint(){return vmModule.unloadEntryPoint;}
	public void setUnloadEntryPoint(int pc){vmModule.unloadEntryPoint=pc;}
	public int getCurrentCodePc(){return currentCodePc;}
	// ============================================================
	// code 段写入
	// ============================================================
	public void writeByte(int b) throws IOException{
		vmModule.code.writeByte(b);
		currentCodePc+=1;
	}
	public void writeShort(int v) throws IOException{
		vmModule.code.writeShort(v);
		currentCodePc+=2;
	}
	public void writeInt(int v) throws IOException{
		vmModule.code.writeInt(v);
		currentCodePc+=4;
	}
	public void writeLong(long v) throws IOException{
		vmModule.code.writeLong(v);
		currentCodePc+=8;
	}
	public void resetCode(){
		vmModule.code.reset();
		currentCodePc=0;
	}
	public byte[] getCodeBytes(){return vmModule.code.toByteArray();}
	public void setCodeBytes(byte[] data){
		vmModule.code.reset();
		vmModule.code.write(data,0,data.length);
	}
	/**
	 * 明文 rodata 段（未加密；toByte 序列化时整文件才做 AES-GCM 加密）
	 */
	public byte[] getRodataBytes(){return vmModule.rodata.toByteArray();}
	/**
	 * 明文 rwdata 段（未加密）
	 */
	public byte[] getRwdataBytes(){return vmModule.rwdata.toByteArray();}
	// ============================================================
	// stringPool
	// ============================================================
	/**
	 * 段文件插入：把 byte_arr_t 原始字节直接追加到 rodata（不做大端/字符串转换）。
	 */
	public int addRawRodataBlob(String label,byte[] data){
		Integer existing=constantOffsets.get(label);
		if(existing!=null) return existing;
		int offset=vmModule.rodata.size();
		vmModule.rodata.write(data,0,data.length);
		constantOffsets.put(label,offset);
		return offset;
	}
	/**
	 * 段文件插入：把 byte_arr_t 原始字节直接追加到 rwdata（8 字节对齐，不做大端转换）。
	 */
	public int addRawRwdataBlob(String label,byte[] data){
		Integer existing=globalOffsets.get(label);
		if(existing!=null) return existing;
		if(currentRwOffset%8!=0){
			int pad=8-(int)(currentRwOffset%8);
			for(int i=0;i<pad;i++) vmModule.rwdata.write(0);
			currentRwOffset+=pad;
		}
		int offset=(int)currentRwOffset;
		vmModule.rwdata.write(data,0,data.length);
		currentRwOffset+=data.length;
		if(currentRwOffset%8!=0){
			int pad=8-(int)(currentRwOffset%8);
			for(int i=0;i<pad;i++) vmModule.rwdata.write(0);
			currentRwOffset+=pad;
		}
		globalOffsets.put(label,offset);
		rwSymbolMap.put(label,(long)offset);
		return offset;
	}
	public int addStringToPool(String str){
		if(str==null) str="";
		Integer existing=stringOffsets.get(str);
		if(existing!=null) return existing;
		ResetableBAOSWithDOS sp=vmModule.stringPool;
		int offset=sp.size();
		CodeUtil.writeEncodedString(sp,str);
		stringOffsets.put(str,offset);
		return offset;
	}
	// ============================================================
	// rodata / 常量
	// ============================================================
	/**
	 * 添加常量（若同名已存在，直接复用）
	 *
	 * @param type {@link GlobalDataEntry#TYPE_INT} / {@link GlobalDataEntry#TYPE_FLOAT} / {@link GlobalDataEntry#TYPE_STRING}
	 */
	public ConstantInfo addConstant(String name,int type,Object value){
		ConstantInfo existing=constantMap.get(name);
		if(existing!=null) return existing;
		int offset=vmModule.rodata.size();
		switch(type){
			case GlobalDataEntry.TYPE_FLOAT:{
				double d=(Double)value;
				long bits=Double.doubleToLongBits(d);
				for(int i=7;i>=0;i--){
					vmModule.rodata.write((int)((bits>>(i*8))&0xFF));
				}
				break;
			}
			case GlobalDataEntry.TYPE_STRING:{
				String s=(String)value;
				CodeUtil.writeEncodedString(vmModule.rodata,s);
				break;
			}
			case GlobalDataEntry.TYPE_INT:{
				long l=(Long)value;
				for(int i=7;i>=0;i--){
					vmModule.rodata.write((int)((l>>(i*8))&0xFF));
				}
				break;
			}
			case GlobalDataEntry.TYPE_ADDR:{
				// value 是目标 label 字符串
				String label=(String)value;
				// 在 rodata 里占 8 字节
				for(int i=0;i<8;i++) vmModule.rodata.write(0);
				addRelocation(offset,label,RelocationEntry.RELOC_RODATA_ADDR,8);
				rodataAddrRelocLabels.put(offset,label);
				break;
			}
			default:
				throw new RuntimeException("Unknown constant type: "+type);
		}
		GlobalDataEntry entry=new GlobalDataEntry();
		entry.type=type;
		entry.offset=offset;
		vmModule.roEntries.add(entry);
		ConstantInfo info=new ConstantInfo(name,value,entry);
		constantMap.put(name,info);
		constantInfos.add(info);
		constantOffsets.put(name,offset);
		return info;
	}
	// ============================================================
	// 重定位
	// ============================================================
	public RelocationInfo addRelocation(int offset,String label,int type,int size){
		RelocationEntry entry=new RelocationEntry();
		entry.offset=offset;
		entry.type=type;
		entry.size=size;
		vmModule.relocations.add(entry);
		RelocationInfo info=new RelocationInfo(label,entry);
		relocationInfos.add(info);
		return info;
	}
	/**
	 * 追加一段 8 字节字段表到 rodata（B.16：ClassMeta / VTable / InterfaceSlot / FieldInfo）。
	 * <p>
	 * 每个字段单独注册一条 TYPE_INT 映射项：VM 加载时按映射表把大端转成本地序。
	 * 一个偏移只能注册一次（重复注册会把已转好的本地序再当大端转一次，值就错了）。
	 * 值为 0 的字段是"加载期自重定位"的占位，运行时由 _module_load_ 写入绝对地址/槽位。
	 *
	 * @param name   常量名（rodata 标签用，如 "cm:MyClass"）
	 * @param values 各字段值（大端写入）
	 * @return 该 blob 在 rodata 中的起始偏移
	 */
	public int addFieldsConstant(String name,long[] values){
		ConstantInfo existing=constantMap.get(name);
		if(existing!=null) return existing.entry.offset;
		if(values==null||values.length==0) throw new RuntimeException("空的字段表: "+name);
		while(vmModule.rodata.size()%8!=0) vmModule.rodata.write(0);
		int offset=vmModule.rodata.size();
		GlobalDataEntry first=null;
		for(int i=0;i<values.length;i++){
			long v=values[i];
			for(int b=7;b>=0;b--) vmModule.rodata.write((int)((v>>(b*8))&0xFF));
			GlobalDataEntry e=new GlobalDataEntry();
			e.type=GlobalDataEntry.TYPE_INT;
			e.offset=offset+i*8;
			e.length=8;
			vmModule.roEntries.add(e);
			if(first==null) first=e;
		}
		ConstantInfo info=new ConstantInfo(name,values,first);
		constantMap.put(name,info);
		constantInfos.add(info);
		constantOffsets.put(name,offset);
		return offset;
	}
	public ConstantInfo getConstant(String name){return constantMap.get(name);}
	public boolean hasConstant(String name){return constantMap.containsKey(name);}
	public List<ConstantInfo> getConstants(){return constantInfos;}
	/**
	 * 添加一个 rw 符号（自动 8 字节对齐）
	 *
	 * @return 该符号在 rw 段中的偏移
	 */
	public long addRwSymbol(String name,int size,long initialValue) throws IOException{
		if(currentRwOffset%8!=0){
			int padding=8-(int)(currentRwOffset%8);
			for(int i=0;i<padding;i++) vmModule.rwdata.write(0);
			currentRwOffset+=padding;
		}
		long offset=currentRwOffset;
		rwSymbolMap.put(name,offset);
		globalOffsets.put(name,(int)offset);
		if(size==1){
			vmModule.rwdata.writeByte((int)initialValue);
		}
		else if(size==2){
			vmModule.rwdata.writeShort((int)initialValue);
		}
		else if(size==4){
			vmModule.rwdata.writeInt((int)initialValue);
		}
		else if(size==8){
			vmModule.rwdata.writeLong(initialValue);
		}
		else{
			for(int i=0;i<size;i++) vmModule.rwdata.write(0);
		}
		currentRwOffset+=size;
		// 记录 rwdata map（供 VM 加载时按大端→native 转换）
		GlobalDataEntry entry=new GlobalDataEntry();
		entry.type=GlobalDataEntry.TYPE_INT;
		entry.offset=(int)offset;
		entry.length=size;
		vmModule.rwEntries.add(entry);
		return offset;
	}
	public boolean hasRwSymbol(String name){return rwSymbolMap.containsKey(name);}
	// ============================================================
	// 导出表
	// ============================================================
	public ExportInfo addExport(String name,byte kind){
		ExportEntry entry=new ExportEntry();
		entry.kind=kind;
		vmModule.exports.add(entry);
		ExportInfo info=new ExportInfo(name,entry);
		exportInfos.add(info);
		exportMap.put(name,info);
		return info;
	}
	public List<ExportInfo> getExports(){return exportInfos;}
	public ExportInfo findExport(String name){return exportMap.get(name);}
	// ============================================================
	// 导入表
	// ============================================================
	public ImportInfo addImport(String name,String moduleName){
		ImportEntry entry=new ImportEntry();
		vmModule.imports.add(entry);
		ImportInfo info=new ImportInfo(name,moduleName,entry);
		importInfos.add(info);
		return info;
	}
	public List<ImportInfo> getImports(){return importInfos;}
	public boolean isImportSymbol(String name){return findImportIndex(name)>=0;}
	/**
	 * 仅按符号名查找导入表索引
	 */
	public int findImportIndex(String symbolName){
		for(int i=0;i<importInfos.size();i++){
			if(importInfos.get(i).name.equals(symbolName)){
				return i;
			}
		}
		return -1;
	}
	/**
	 * 只保留被重定位实际引用的导入表条目（项目依赖场景）：
	 * 语义分析会注册大量"潜在"跨模块符号（外部类型全部方法、通配 import），
	 * 其中大部分没有实际 CALL_OVER_MODULE 引用。VM 加载时会逐一解析导入表，
	 * 未导出的残留条目会直接导致 resolveImports 失败。
	 * <p>
	 * 按原表顺序保留 used 条目并重映射 reloc 的 importEntryIndex（1-based）。
	 */
	public void pruneImports(Set<Integer> usedImportIdx){
		if(usedImportIdx==null||usedImportIdx.isEmpty()||importInfos.size()<=1) return;
		Map<Integer,Integer> remap=new HashMap<>();
		List<ImportInfo> kept=new ArrayList<>();
		List<ImportEntry> keptEntries=new ArrayList<>();
		for(int i=0;i<importInfos.size();i++){
			if(usedImportIdx.contains(i)){
				remap.put(i,kept.size());
				kept.add(importInfos.get(i));
				keptEntries.add(vmModule.imports.get(i));
			}
		}
		importInfos.clear();
		importInfos.addAll(kept);
		vmModule.imports.clear();
		vmModule.imports.addAll(keptEntries);
		for(RelocationInfo info: relocationInfos){
			int old=info.entry.importEntryIndex;
			if(old>0){
				Integer n=remap.get(old-1);
				info.entry.importEntryIndex=n!=null?n+1:0;
			}
		}
	}
	/**
	 * 使用当前 code PC 作为 offset
	 */
	public RelocationInfo addRelocation(String label,int type,int size){
		return addRelocation(currentCodePc,label,type,size);
	}
	public void clearRelocations(){
		vmModule.relocations.removeIf(
				r->r.type==RelocationEntry.RELOC_CODE_REF||r.type==RelocationEntry.RELOC_CALL_MODULE||r.type==RelocationEntry.RELOC_CALL_NATIVE||r.type==RelocationEntry.RELOC_IMPORT_CONSTANT);
		relocationInfos.removeIf(
				info->info.entry.type==RelocationEntry.RELOC_CODE_REF||info.entry.type==RelocationEntry.RELOC_CALL_MODULE||info.entry.type==RelocationEntry.RELOC_CALL_NATIVE||info.entry.type==RelocationEntry.RELOC_IMPORT_CONSTANT);
	}
	public List<RelocationInfo> getRelocations(){return relocationInfos;}
	/**
	 * 应用全部重定位
	 *
	 * @param labelResolver 标签名 → 目标地址（code 段），返回 null 表示未解析
	 */
	public void applyRelocations(Function<String,Integer> labelResolver) throws IOException{
		byte[] codeData=vmModule.code.toByteArray();
		byte[] rodata=vmModule.rodata.toByteArray();
		for(RelocationInfo info: relocationInfos){
			RelocationEntry reloc=info.entry;
			switch(reloc.type){
				case RelocationEntry.RELOC_CALL_NATIVE:{
					// native 调用操作数已由 parseOperand 直接写入，无需补丁
					//System.out.println(byte2Hex(Arrays.copyOfRange(codeData,reloc.offset,reloc.offset+8)));
					break;
				}
				case RelocationEntry.RELOC_LABEL:{
					Integer target=labelResolver.apply(info.label);
					if(target==null){
						System.err.println("Warning: Unresolved label: "+info.label);
						continue;
					}
					// rel32：VM 按“下一条指令 + 偏移”解释跳转
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,target-(reloc.offset+4));
					else writeLongAt(codeData,reloc.offset,target.longValue());
					break;
				}
				case RelocationEntry.RELOC_CODE_REF:{
					//生成模块时将标签地址写入
					Integer targetAddr=labelResolver.apply(info.label);
					if(targetAddr==null){
						System.err.println("Warning: Unresolved label: "+info.label);
						continue;
					}
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,targetAddr);
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,targetAddr.longValue());
					break;
				}
				case RelocationEntry.RELOC_RODATA_REF:{
					long offset=getConstantOffset(info.label);
					if(offset<0){
						System.err.println("Warning: Unresolved constant: "+info.label);
						continue;
					}
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,(int)offset);
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,offset);
					break;
				}
				case RelocationEntry.RELOC_RWDATA_REF:{
					Long offset=getRwSymbolOffset(info.label);
					if(offset==null){
						System.err.println("Warning: Unresolved rw symbol: "+info.label);
						continue;
					}
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,offset.intValue());
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,offset);
					break;
				}
				case RelocationEntry.RELOC_CALL_MODULE:{
					String[] parts=info.label.split("::");
					if(parts.length!=2){
						throw new RuntimeException("Invalid call_module symbol: "+info.label);
					}
					int importIdx=findImportIndex(parts[0],parts[1]);
					if(importIdx<0){
						throw new RuntimeException("Import not found: "+info.label);
					}
					reloc.importEntryIndex=importIdx+1;
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,importIdx);
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,importIdx);
					break;
				}
				case RelocationEntry.RELOC_IMPORT_CONSTANT:{
					int importIdx=findImportIndex(info.label);
					if(importIdx<0){
						throw new RuntimeException("Import constant not found: "+info.label);
					}
					reloc.importEntryIndex=importIdx+1;
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,importIdx);
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,importIdx);
					break;
				}
				case RelocationEntry.RELOC_RODATA_ADDR:{
					String label=rodataAddrRelocLabels.get(reloc.offset);
					Integer target=labelResolver.apply(label);   // labelMap 里的 code 偏移
					if(target==null){
						System.err.println("Warning: Unresolved rodata addr label: "+label);
						continue;
					}
					writeLongAt(rodata,reloc.offset,target.longValue());
					break;
				}
				default:
					if(reloc.size==4) writeIntAt(codeData,reloc.offset,0);
					else if(reloc.size==8) writeLongAt(codeData,reloc.offset,0L);
					break;
			}
		}
		setCodeBytes(codeData);
		setRODataBytes(rodata);
	}
	private static void writeIntAt(byte[] data,int offset,int value){
		data[offset]=(byte)((value>>24)&0xFF);
		data[offset+1]=(byte)((value>>16)&0xFF);
		data[offset+2]=(byte)((value>>8)&0xFF);
		data[offset+3]=(byte)(value&0xFF);
	}
	private static void writeLongAt(byte[] data,int offset,long value){
		data[offset]=(byte)((value>>56)&0xFF);
		data[offset+1]=(byte)((value>>48)&0xFF);
		data[offset+2]=(byte)((value>>40)&0xFF);
		data[offset+3]=(byte)((value>>32)&0xFF);
		data[offset+4]=(byte)((value>>24)&0xFF);
		data[offset+5]=(byte)((value>>16)&0xFF);
		data[offset+6]=(byte)((value>>8)&0xFF);
		data[offset+7]=(byte)(value&0xFF);
	}
	public long getConstantOffset(String name){
		ConstantInfo info=constantMap.get(name);
		return info==null?-1:info.entry.offset;
	}
	// ============================================================
	// rw 段
	// ============================================================
	public Long getRwSymbolOffset(String name){return rwSymbolMap.get(name);}
	/**
	 * 按 (模块名, 符号名) 查找导入表索引
	 */
	public int findImportIndex(String moduleName,String symbolName){
		for(int i=0;i<importInfos.size();i++){
			ImportInfo info=importInfos.get(i);
			if(info.name.equals(symbolName)&&Objects.equals(info.moduleName,moduleName)){
				return i;
			}
		}
		return -1;
	}
	private void setRODataBytes(byte[] data){
		vmModule.rodata.reset();
		vmModule.rodata.write(data,0,data.length);
	}
	// ============================================================
	// 序列化
	// ============================================================
	public byte[] build() throws IOException{
		return vmModule.toByte(generator);
	}
	/**
	 * 批量写入 code 段（用于对象文件合并）
	 */
	public void writeBytes(byte[] data){
		vmModule.code.write(data,0,data.length);
		currentCodePc+=data.length;
	}
}