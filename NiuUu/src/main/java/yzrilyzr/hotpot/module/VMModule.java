package yzrilyzr.hotpot.module;
import yzrilyzr.crypto.FAQCipher;
import yzrilyzr.crypto.FAQCipherOutputStream;
import yzrilyzr.crypto.keys.FAQSecretKey;
import yzrilyzr.hotpot.InstructionGenerator;
import yzrilyzr.hotpot.VMCryptoMaterial;
import yzrilyzr.hotpot.VMI;
import yzrilyzr.util.ResetableBAOSWithDOS;
import yzrilyzr.util.Util;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

import static yzrilyzr.niuuu.asm.ASMCompiler.printResult;

public class VMModule{
	// 导出/导入表
	public final List<ExportEntry> exports=new ArrayList<>();
	public final List<ImportEntry> imports=new ArrayList<>();
	// 最终重定位表（给运行时动态链接器用）
	public final List<RelocationEntry> relocations=new ArrayList<>();
	// 合并后的段
	public final ResetableBAOSWithDOS code=ResetableBAOSWithDOS.get();
	public final ResetableBAOSWithDOS rodata=ResetableBAOSWithDOS.get();
	public final ResetableBAOSWithDOS rwdata=ResetableBAOSWithDOS.get();
	public final ResetableBAOSWithDOS stringPool=ResetableBAOSWithDOS.get();
	// 常量池元数据（用于 .vmm 的 rodata_map 段）
	public final List<GlobalDataEntry> roEntries=new ArrayList<>();
	// rw 段元数据（用于 .vmm 的 rwdata_map 段，供 VM 加载时做字节序转换）
	public final List<GlobalDataEntry> rwEntries=new ArrayList<>();
	public String moduleName;
	public int entryPoint=-1;
	/**
	 * 模块卸载入口（_module_unload_ 的 code 偏移）；-1 表示没有。VM 卸载模块前调用。紧跟 entryPoint。
	 */
	public int unloadEntryPoint=-1;
	public int trapEntry=-1;
	// ===== Header 字段（默认值与 toByte 历史行为一致）=====
	public int version=1;
	public int flags=0;
	public int ziSize=0;
	public VMModule(){}
	/**
	 * 从<b>已解密</b>的输入流中读取一个完整的 VMModule。
	 * <p>
	 * 字节布局严格对应 {@link #toByte(InstructionGenerator)}：
	 * <pre>
	 *   magic(int), version(int), flags(int),
	 *   entryPoint(int), unloadEntryPoint(int), trapEntry(int), moduleName(UTF),
	 *   code[len+bytes], rodata[len+bytes], rw[len+bytes], zi(int),
	 *   exports[n + (int,int,byte)],
	 *   imports[n + (int,int)],
	 *   stringPool[len+bytes],
	 *   rodataMap[n + (byte,int,int)],
	 *   rwdataMap[n + (byte,int,int)],
	 *   relocations[n + (int,byte,byte,int)]
	 * </pre>
	 *
	 * @param dis       已解密的输入流（IV 与密文应在调用前处理完）
	 * @param generator 指令生成器（用于校验 magic）
	 * @return 读回的 VMModule
	 */
	public static VMModule readModule(DataInputStream dis,InstructionGenerator generator) throws IOException{
		return readModule(dis,generator,null,null);
	}
	/** codeBytes/rodataBytes 为页表单独解密后的段；为 null 时沿用旧的整包流布局。 */
	public static VMModule readModule(DataInputStream dis,InstructionGenerator generator,
			byte[] codeBytes,byte[] rodataBytes) throws IOException{
		int magic=dis.readInt();
		if(magic!=generator.hashCode()){
			throw new IOException("不是有效的 .vmm 文件（magic 不匹配：0x"+Integer.toHexString(magic)+" 期望 0x"+Integer.toHexString(generator.hashCode())+"）");
		}
		VMModule m=new VMModule();
		m.version=dis.readInt();
		m.flags=dis.readInt();
		m.entryPoint=dis.readInt();
		m.unloadEntryPoint=dis.readInt();
		m.trapEntry=dis.readInt();
		m.moduleName=dis.readUTF();
		// code
		int codeSize=dis.readInt();
		if(codeBytes!=null){
			m.code.write(codeBytes,0,codeBytes.length);
		}
		else if(codeSize>0){
			byte[] tmp=new byte[codeSize];
			dis.readFully(tmp);
			m.code.write(tmp,0,tmp.length);
		}
		// rodata
		int rodataSize=dis.readInt();
		if(rodataBytes!=null){
			m.rodata.write(rodataBytes,0,rodataBytes.length);
		}
		else if(rodataSize>0){
			byte[] tmp=new byte[rodataSize];
			dis.readFully(tmp);
			m.rodata.write(tmp,0,tmp.length);
		}
		// rw
		int rwSize=dis.readInt();
		byte[] rwBytes=new byte[rwSize];
		dis.readFully(rwBytes);
		m.rwdata.write(rwBytes,0,rwBytes.length);
		// zi
		m.ziSize=dis.readInt();
		// exports
		int exportCount=dis.readInt();
		for(int i=0;i<exportCount;i++){
			ExportEntry e=new ExportEntry();
			e.nameOffset=dis.readInt();
			e.address=dis.readInt();
			e.kind=dis.readByte();
			m.exports.add(e);
		}
		// imports
		int importCount=dis.readInt();
		for(int i=0;i<importCount;i++){
			ImportEntry e=new ImportEntry();
			e.nameOffset=dis.readInt();
			e.moduleNameOffset=dis.readInt();
			m.imports.add(e);
		}
		// string pool
		int stringSize=dis.readInt();
		byte[] stringBytes=new byte[stringSize];
		dis.readFully(stringBytes);
		m.stringPool.write(stringBytes,0,stringBytes.length);
		// rodata map
		int mapCount=dis.readInt();
		for(int i=0;i<mapCount;i++){
			GlobalDataEntry e=new GlobalDataEntry();
			e.type=dis.readByte();
			e.offset=dis.readInt();
			e.length=dis.readInt();
			m.roEntries.add(e);
		}
		// rwdata map
		int rwMapCount=dis.readInt();
		for(int i=0;i<rwMapCount;i++){
			GlobalDataEntry e=new GlobalDataEntry();
			e.type=dis.readByte();
			e.offset=dis.readInt();
			e.length=dis.readInt();
			m.rwEntries.add(e);
		}
		// relocations
		int relocCount=dis.readInt();
		for(int i=0;i<relocCount;i++){
			RelocationEntry e=new RelocationEntry();
			e.offset=dis.readInt();
			e.size=dis.readByte();
			e.type=dis.readByte();
			e.importEntryIndex=dis.readInt();
			m.relocations.add(e);
		}
		return m;
	}
	public static final int PAGE_SIZE=4096;
	private static List<byte[]> splitPages(byte[] data){
		List<byte[]> pages=new ArrayList<>();
		for(int off=0;off<data.length;off+=PAGE_SIZE){
			int len=Math.min(PAGE_SIZE,data.length-off);
			byte[] page=new byte[len];
			System.arraycopy(data,off,page,0,len);
			pages.add(page);
		}
		return pages;
	}
	private static List<VMCryptoMaterial.PageEntry> encryptPages(byte[] data,int kind,VMCryptoMaterial crypto,
			byte[] dataKey,java.io.ByteArrayOutputStream blobOut) throws IOException{
		List<byte[]> pages=splitPages(data);
		List<VMCryptoMaterial.PageEntry> entries=new ArrayList<>();
		SecureRandom rand=new SecureRandom();
		for(int i=0;i<pages.size();i++){
			byte[] page=pages.get(i);
			byte[] iv=new byte[12];
			rand.nextBytes(iv);
			FAQCipher c=new FAQCipher();
			c.setIV(iv);
			c.setTagLength(VMCryptoMaterial.TAG_LENGTH);
			c.init("AES/GCM/NoPadding",FAQCipher.ENCRYPT_MODE,new FAQSecretKey(dataKey));
			c.updateAAD(VMCryptoMaterial.pageAAD(crypto,kind,i,page.length));
			byte[] enc=c.doFinal(page);
			byte[] tag=new byte[VMCryptoMaterial.TAG_LENGTH];
			System.arraycopy(enc,enc.length-VMCryptoMaterial.TAG_LENGTH,tag,0,tag.length);
			blobOut.write(enc,0,enc.length);
			entries.add(new VMCryptoMaterial.PageEntry(page.length,iv,tag));
		}
		return entries;
	}
	private static void writePageEntry(DataOutputStream out,VMCryptoMaterial.PageEntry e) throws IOException{
		out.writeInt(e.plainLen);
		out.write(e.iv);
		out.write(e.tag);
	}
	// ============================================================
	// 反序列化：与 toByte 严格对应的静态工厂
	// ============================================================

	public byte[] toByte(InstructionGenerator generator) throws IOException{
		ResetableBAOSWithDOS bout=ResetableBAOSWithDOS.get();
		VMCryptoMaterial crypto=generator.getCryptoMaterial();
		if(crypto==null) throw new IOException("缺少 vmm 密钥材料，请重新生成 vm_instructions");
		byte[] AES_KEY=crypto.getDataKey();
		byte[] GCM_IV=new byte[12];
		new SecureRandom().nextBytes(GCM_IV);
		bout.write(GCM_IV);
		// 明文 crypto 头
		DataOutputStream headerOut=new DataOutputStream(bout);
		headerOut.writeLong(crypto.buildId);
		headerOut.writeByte(crypto.wrapSalt.length);
		headerOut.write(crypto.wrapSalt);
		byte[] info=crypto.wrapInfo!=null?crypto.wrapInfo:VMCryptoMaterial.WRAP_INFO;
		headerOut.writeByte(info.length);
		headerOut.write(info);
		headerOut.write(crypto.wrapIv);
		headerOut.writeShort(crypto.ephemeralPublicDer.length);
		headerOut.write(crypto.ephemeralPublicDer);
		headerOut.writeShort(crypto.wrappedDataKey.length);
		headerOut.write(crypto.wrappedDataKey);

		// code / rodata 每页单独加密；页密文先写明文区，后面仍是整包加密的其余段
		byte[] rawCode=code.toByteArray();
		byte[] codeBytes=Util.concat(rawCode,new byte[]{generator.getOpCodes().get(VMI.HALT).byteValue()});
		byte[] rodataBytes=rodata.toByteArray();
		java.io.ByteArrayOutputStream pageBlobs=new java.io.ByteArrayOutputStream();
		crypto.codePages.clear();
		crypto.rodataPages.clear();
		crypto.codePages.addAll(encryptPages(codeBytes,0,crypto,AES_KEY,pageBlobs));
		crypto.rodataPages.addAll(encryptPages(rodataBytes,1,crypto,AES_KEY,pageBlobs));
		headerOut.writeShort(crypto.codePages.size());
		headerOut.writeShort(crypto.rodataPages.size());
		for(VMCryptoMaterial.PageEntry e: crypto.codePages) writePageEntry(headerOut,e);
		for(VMCryptoMaterial.PageEntry e: crypto.rodataPages) writePageEntry(headerOut,e);
		headerOut.flush();
		bout.write(pageBlobs.toByteArray());

		FAQSecretKey secretKey=new FAQSecretKey(AES_KEY);
		FAQCipher cipher=new FAQCipher();
		cipher.setIV(GCM_IV);
		cipher.setTagLength(VMCryptoMaterial.TAG_LENGTH);
		cipher.init("AES/GCM/NoPadding",FAQCipher.ENCRYPT_MODE,secretKey);
		FAQCipherOutputStream cp=new FAQCipherOutputStream(bout,cipher);
		LzssOutputStream lz=new LzssOutputStream(cp);
		DataOutputStream out=new DataOutputStream(lz);
		// ===== Header =====
		out.writeInt(generator.hashCode());
		out.writeInt(version);
		out.writeInt(flags);
		out.writeInt(entryPoint);
		out.writeInt(unloadEntryPoint);
		out.writeInt(trapEntry);
		out.writeUTF(moduleName);
		// code/rodata 已作为独立页密文写入，这里只写长度 0
		out.writeInt(0);
		out.writeInt(0);
		printResult("code",codeBytes);
		printResult("rodata",rodataBytes);
		// ===== RW =====
		byte[] rwdataBytes=rwdata.toByteArray();
		out.writeInt(rwdataBytes.length);
		out.write(rwdataBytes);
		printResult("rwdata",rwdataBytes);
		// ===== ZI =====
		out.writeInt(ziSize);
		out.writeInt(exports.size());
		for(ExportEntry e: exports){
			out.writeInt(e.nameOffset);
			out.writeInt(e.address);
			out.writeByte(e.kind);
		}
		out.writeInt(imports.size());
		for(ImportEntry e: imports){
			out.writeInt(e.nameOffset);
			out.writeInt(e.moduleNameOffset);
		}
		byte[] stringPoolBytes=stringPool.toByteArray();
		out.writeInt(stringPoolBytes.length);
		out.write(stringPoolBytes);
		printResult("stringpool",stringPoolBytes);
		out.writeInt(roEntries.size());
		for(GlobalDataEntry c: roEntries){
			out.writeByte(c.type);
			out.writeInt(c.offset);
			out.writeInt(c.length);
		}
		out.writeInt(rwEntries.size());
		for(GlobalDataEntry c: rwEntries){
			out.writeByte(c.type);
			out.writeInt(c.offset);
			out.writeInt(c.length);
		}
		out.writeInt(relocations.size());
		for(RelocationEntry r: relocations){
			out.writeInt(r.offset);
			out.writeByte(r.size);
			out.writeByte(r.type);
			out.writeInt(r.importEntryIndex);
		}
		out.flush();
		out.close();
		return bout.toByteArray();
	}


}
