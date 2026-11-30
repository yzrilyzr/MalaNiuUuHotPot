package yzrilyzr.hotpot;

import yzrilyzr.crypto.FAQCipher;
import yzrilyzr.crypto.FAQCryptoRegister;
import yzrilyzr.crypto.algorithms.asymmetric.ec.ECKeyPairGenerator;
import yzrilyzr.crypto.algorithms.asymmetric.ec.ECPrivateKey;
import yzrilyzr.crypto.algorithms.asymmetric.ec.ECPublicKey;
import yzrilyzr.crypto.algorithms.ialgorithm.FAQKeyAgreementAlgorithm;
import yzrilyzr.crypto.algorithms.ialgorithm.FAQKeyAlgorithm;
import yzrilyzr.crypto.algorithms.ialgorithm.FAQKeyDerivationFunction;
import yzrilyzr.crypto.algorithms.keyderivationfunction.HKDFParameters;
import yzrilyzr.crypto.keys.FAQKeyPair;
import yzrilyzr.crypto.keys.FAQKeyPairGenerator;
import yzrilyzr.crypto.keys.FAQSecretKey;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Serializable;
import java.security.SecureRandom;

/**
 * 版本级 vmm 密钥材料。私钥随 VM 二进制分发（写进 vm_instructions.h），
 * dataKey 用 ECDH + HKDF-SHA3-256 派生的 KEK 包装后写进 vmm 头。
 */
public class VMCryptoMaterial implements Serializable{
	private static final long serialVersionUID=1L;
	public static final int TAG_LENGTH=16;
	public static final int KEY_LENGTH=32;
	public static final byte[] WRAP_INFO="FAQ-VM-KEYWRAP-V1".getBytes(java.nio.charset.StandardCharsets.UTF_8);

	public long buildId;
	public byte[] privateKeyDer;     // K_N.priv，X.509/PKCS#8 DER，写进 VM 二进制
	public byte[] publicKeyDer;      // K_N.pub，仅构建期参考
	public byte[] ephemeralPublicDer; // E.pub，写进 vmm 头
	public byte[] wrapSalt;          // HKDF salt
	public byte[] wrapInfo;          // HKDF info
	public byte[] wrapIv;            // AES-GCM wrap IV
	public byte[] wrappedDataKey;    // AES-GCM(dataKey) || tag

	/** code/rodata 每页加密表项；页密文紧跟页表写入 vmm。 */
	public static class PageEntry implements Serializable{
		private static final long serialVersionUID=1L;
		public int plainLen;
		public byte[] iv;
		public byte[] tag;
		public PageEntry(){}
		public PageEntry(int len,byte[] iv,byte[] tag){ this.plainLen=len; this.iv=iv; this.tag=tag; }
	}
	public final java.util.List<PageEntry> codePages=new java.util.ArrayList<>();
	public final java.util.List<PageEntry> rodataPages=new java.util.ArrayList<>();

	private transient byte[] dataKeyCache;

	public static VMCryptoMaterial generate(){
		try{
			VMCryptoMaterial m=new VMCryptoMaterial();
			SecureRandom rand=new SecureRandom();
			m.buildId=rand.nextLong();
			FAQKeyPairGenerator kpg=FAQCryptoRegister.getKeyPairGenerator("EC");
			((ECKeyPairGenerator)kpg).setCurve("secp256r1");
			FAQKeyPair versionKey=kpg.generate(256);
			FAQKeyPair ephemeralKey=kpg.generate(256);
			m.privateKeyDer=versionKey.getEncodedPrikey();
			m.publicKeyDer=versionKey.getEncodedPubKey();
			m.ephemeralPublicDer=ephemeralKey.getEncodedPubKey();
			m.wrapInfo=WRAP_INFO.clone();
			m.wrapSalt=new byte[16];
			rand.nextBytes(m.wrapSalt);
			m.wrapIv=new byte[12];
			rand.nextBytes(m.wrapIv);
			byte[] dataKey=new byte[KEY_LENGTH];
			rand.nextBytes(dataKey);
			byte[] kek=deriveKek(m,versionKey.getPublicKey(),ephemeralKey.getPrivateKey());
			FAQCipher cipher=new FAQCipher();
			cipher.setIV(m.wrapIv);
			cipher.setTagLength(TAG_LENGTH);
			cipher.init("AES/GCM/NoPadding",FAQCipher.ENCRYPT_MODE,new FAQSecretKey(kek));
			cipher.updateAAD(headerAAD(m));
			m.wrappedDataKey=cipher.doFinal(dataKey);
			m.dataKeyCache=dataKey;
			java.util.Arrays.fill(kek,(byte)0);
			return m;
		}catch(Exception e){
			throw new RuntimeException("生成 vmm 密钥材料失败",e);
		}
	}

	/** 从 wrapped blob 解出 dataKey；VM 侧用私钥+头部 E.pub 走同一条链。 */
	public byte[] getDataKey(){
		return getDataKey(privateKeyDer);
	}
	public byte[] getDataKey(byte[] versionPrivateDer){
		if(dataKeyCache!=null) return dataKeyCache;
		try{
			if(versionPrivateDer==null) throw new IllegalStateException("缺少版本私钥");
			ECPrivateKey pri=new ECPrivateKey(versionPrivateDer);
			ECPublicKey eph=new ECPublicKey(ephemeralPublicDer);
			byte[] kek=deriveKek(this,eph,pri);
			FAQCipher cipher=new FAQCipher();
			cipher.setIV(wrapIv);
			cipher.setTagLength(TAG_LENGTH);
			cipher.init("AES/GCM/NoPadding",FAQCipher.DECRYPT_MODE,new FAQSecretKey(kek));
			cipher.updateAAD(headerAAD(this));
			dataKeyCache=cipher.doFinal(wrappedDataKey);
			java.util.Arrays.fill(kek,(byte)0);
			return dataKeyCache;
		}catch(Exception e){
			throw new RuntimeException("解包 vmm dataKey 失败",e);
		}
	}

	/** 从 vmm 明文 crypto 头读取（调用方先读完 12B 模块 IV）。 */
	public static VMCryptoMaterial read(DataInputStream in) throws IOException{
		VMCryptoMaterial m=new VMCryptoMaterial();
		m.buildId=in.readLong();
		int saltLen=in.readUnsignedByte();
		m.wrapSalt=new byte[saltLen];
		in.readFully(m.wrapSalt);
		int infoLen=in.readUnsignedByte();
		m.wrapInfo=new byte[infoLen];
		in.readFully(m.wrapInfo);
		m.wrapIv=new byte[12];
		in.readFully(m.wrapIv);
		int pubLen=in.readUnsignedShort();
		m.ephemeralPublicDer=new byte[pubLen];
		in.readFully(m.ephemeralPublicDer);
		int wrappedLen=in.readUnsignedShort();
		m.wrappedDataKey=new byte[wrappedLen];
		in.readFully(m.wrappedDataKey);
		int codePageCount=in.readUnsignedShort();
		int rodataPageCount=in.readUnsignedShort();
		for(int i=0;i<codePageCount;i++) m.codePages.add(readPageEntry(in));
		for(int i=0;i<rodataPageCount;i++) m.rodataPages.add(readPageEntry(in));
		return m;
	}

	private static PageEntry readPageEntry(DataInputStream in) throws IOException{
		int plainLen=in.readInt();
		byte[] iv=new byte[12];
		in.readFully(iv);
		byte[] tag=new byte[TAG_LENGTH];
		in.readFully(tag);
		return new PageEntry(plainLen,iv,tag);
	}
	/** 每页独立 AES-GCM 的 AAD：头部字段 + 页类型 + 页序号 + 明文长度。 */
	public static byte[] pageAAD(VMCryptoMaterial m,int kind,int index,int plainLen) throws IOException{
		ByteArrayOutputStream bos=new ByteArrayOutputStream();
		DataOutputStream out=new DataOutputStream(bos);
		out.write(headerAAD(m));
		out.writeInt(kind);
		out.writeInt(index);
		out.writeInt(plainLen);
		out.flush();
		return bos.toByteArray();
	}

	private static byte[] deriveKek(VMCryptoMaterial m,Object publicKey,Object privateKey) throws Exception{
		FAQKeyAgreementAlgorithm kx=FAQCryptoRegister.getKeyAgreement("ECDH");
		((FAQKeyAlgorithm)kx).setKey((yzrilyzr.crypto.keys.FAQKey)privateKey);
		byte[] secret=kx.generateSecret((yzrilyzr.crypto.keys.FAQPublicKey)publicKey);
		FAQKeyDerivationFunction kdf=FAQCryptoRegister.getKdf("HKDFSHA3-256");
		kdf.init(new HKDFParameters(secret,KEY_LENGTH,m.wrapInfo!=null?m.wrapInfo:WRAP_INFO));
		byte[] kek=kdf.generate(m.wrapSalt);
		java.util.Arrays.fill(secret,(byte)0);
		return kek;
	}

	/** AAD 覆盖所有明文头部字段，任何篡改都会让 unwrap 的 GCM tag 校验失败。 */
	public static byte[] headerAAD(VMCryptoMaterial m) throws IOException{
		ByteArrayOutputStream bos=new ByteArrayOutputStream();
		DataOutputStream out=new DataOutputStream(bos);
		out.writeLong(m.buildId);
		out.writeByte(m.wrapSalt.length);
		out.write(m.wrapSalt);
		byte[] info=m.wrapInfo!=null?m.wrapInfo:WRAP_INFO;
		out.writeByte(info.length);
		out.write(info);
		out.write(m.wrapIv);
		out.writeShort(m.ephemeralPublicDer.length);
		out.write(m.ephemeralPublicDer);
		out.flush();
		return bos.toByteArray();
	}
}
