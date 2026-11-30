package yzrilyzr.hotpot.module;
import yzrilyzr.util.ByteUtil;

import java.io.IOException;
import java.io.InputStream;

public class LzssInputStream extends InputStream{
	private final InputStream in;
	private byte[] data;
	private int pos=0;
	public LzssInputStream(InputStream in){this.in=in;}
	@Override
	public int read() throws IOException{
		init();
		return pos<data.length?(data[pos++]&0xFF):-1;
	}
	private void init() throws IOException{
		if(data!=null) return;
		byte[] header=new byte[LzssSegmentCodec.HEADER];
		ByteUtil.readFully(in,header);
		int compressedLen=LzssSegmentCodec.readInt(header,0);
		int origLen=LzssSegmentCodec.readInt(header,4);
		int flag=header[8]&0xFF;
		if(compressedLen<0||origLen<0||compressedLen>(1<<26)||origLen>(1<<26)){
			throw new IOException("bad segment header: comp="+compressedLen+" orig="+origLen);
		}
		byte[] body=new byte[compressedLen];
		ByteUtil.readFully(in,body);
		if(flag==0){
			if(compressedLen!=origLen) throw new IOException("bad segment");
			data=body;
		}
		else{
			data=new byte[origLen];
			if(!LzssCodec.decompress(body,data)) throw new IOException("lzss fail");
		}
	}
	@Override
	public int read(byte[] b,int off,int len) throws IOException{
		init();
		if(pos>=data.length) return -1;
		int n=Math.min(len,data.length-pos);
		System.arraycopy(data,pos,b,off,n);
		pos+=n;
		return n;
	}
	@Override
	public int available() throws IOException{
		init();
		return data.length-pos;
	}
	/**
	 * 不关闭底层流，方便多段复用
	 */
	@Override
	public void close(){ /* no-op */ }
}