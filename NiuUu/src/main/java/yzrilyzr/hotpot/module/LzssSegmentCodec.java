package yzrilyzr.hotpot.module;
public final class LzssSegmentCodec{
	public static final int HEADER=9;
	public static byte[] compress(byte[] src){
		byte[] body=LzssCodec.compress(src);
		boolean useLzss=body.length<src.length;
		byte[] data=useLzss?body:src;
		byte[] out=new byte[HEADER+data.length];
		writeInt(out,0,data.length);   // 压缩后长度
		writeInt(out,4,src.length);    // 原始长度
		out[8]=(byte)(useLzss?1:0);
		System.arraycopy(data,0,out,HEADER,data.length);
		return out;
	}
	static void writeInt(byte[] b,int off,int v){
		b[off]=(byte)(v >>> 24);
		b[off+1]=(byte)(v >>> 16);
		b[off+2]=(byte)(v >>> 8);
		b[off+3]=(byte)v;
	}
	/**
	 * 从 in[off] 开始解析一段，返回原始字节
	 */
	public static byte[] decompress(byte[] in,int off){
		int compressedLen=readInt(in,off);
		int origLen=readInt(in,off+4);
		int flag=in[off+8]&0xFF;
		byte[] data=new byte[compressedLen];
		System.arraycopy(in,off+HEADER,data,0,compressedLen);
		if(flag==0){
			if(compressedLen!=origLen) throw new IllegalStateException("bad segment");
			return data;
		}
		byte[] out=new byte[origLen];
		if(!LzssCodec.decompress(data,out)) throw new IllegalStateException("lzss fail");
		return out;
	}
	static int readInt(byte[] b,int off){
		return ((b[off]&0xFF)<<24)|((b[off+1]&0xFF)<<16)|((b[off+2]&0xFF)<<8)|(b[off+3]&0xFF);
	}
}