package yzrilyzr.hotpot.module;
import java.util.Arrays;

/**
 * 纯 LZSS：无段头、无回退判断。失败返回 false / 抛异常由上层处理。
 */
public final class LzssCodec{
	private static final int WINDOW_BITS=12;
	private static final int WINDOW_SIZE=1<<WINDOW_BITS; // 4096
	private static final int MIN_MATCH=3;
	private static final int MAX_MATCH=18;                 // 3 + 15
	private LzssCodec(){}
	/**
	 * 压缩为纯 LZSS 字节流（不含原始长度/标志）。
	 */
	public static byte[] compress(byte[] src){
		int n=src.length;
		if(n==0) return new byte[0];
		java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream(Math.max(16,n/2));
		int[] head=new int[WINDOW_SIZE];
		int[] prev=new int[n];
		Arrays.fill(head,-1);
		// 记录每个 flag 字节的位置和值
		java.util.List<int[]> flagSlots=new java.util.ArrayList<>();
		int[] curFlag=null;
		int flag=0, flagBits=0;
		int i=0;
		while(i<n){
			if(flagBits==0){
				curFlag=new int[]{out.size(),0};
				flagSlots.add(curFlag);
				out.write(0);
				flag=0;
				flagBits=8;
			}
			flagBits--;
			int bestLen=0, bestOff=0;
			if(i+MIN_MATCH<=n){
				int h=hash(src,i);
				int p=head[h];
				int limit=Math.min(MAX_MATCH,n-i);
				while(p>=0&&i-p<=WINDOW_SIZE){
					int len=0;
					while(len<limit&&src[p+len]==src[i+len]) len++;
					if(len>bestLen){
						bestLen=len;
						bestOff=i-p-1;
						if(len==limit) break;
					}
					p=prev[p];
				}
			}
			if(bestLen>=MIN_MATCH){
				flag|=1<<flagBits;
				out.write((bestOff>>4)&0xFF);
				out.write(((bestOff&0x0F)<<4)|(bestLen-MIN_MATCH));
				for(int k=0;k<bestLen;k++){
					int pos=i+k;
					if(pos+MIN_MATCH<=n){
						int h=hash(src,pos);
						prev[pos]=head[h];
						head[h]=pos;
					}
				}
				i+=bestLen;
			}
			else{
				out.write(src[i]);
				if(i+MIN_MATCH<=n){
					int h=hash(src,i);
					prev[i]=head[h];
					head[h]=i;
				}
				i++;
			}
			curFlag[1]=flag;   // 每个 token 后同步当前 flag 值
		}
		byte[] body=out.toByteArray();
		for(int[] f: flagSlots) body[f[0]]=(byte)f[1];
		return body;
	}
	private static int hash(byte[] src,int i){
		int v=(src[i]&0xFF)|((src[i+1]&0xFF)<<8)|((src[i+2]&0xFF)<<16);
		return (v*0x9E3779B1) >>> (32-WINDOW_BITS);
	}
	/**
	 * 解压纯 LZSS 字节流到 dst。
	 * 返回 true 表示恰好填满 dst；false 表示输入损坏或长度不符。
	 */
	public static boolean decompress(byte[] src,byte[] dst){
		int si=0, di=0;
		int token=0;
		while(di<dst.length){
			if(si>=src.length){
				System.out.printf("decompress fail: src exhausted at token=%d di=%d/%d%n",token,di,dst.length);
				return false;
			}
			int flag=src[si++]&0xFF;
			for(int bit=7;bit>=0&&di<dst.length;bit--){
				if((flag&(1<<bit))!=0){
					if(si+2>src.length){
						System.out.printf("decompress fail: match truncated token=%d si=%d/%d%n",token,si,src.length);
						return false;
					}
					int b0=src[si++]&0xFF;
					int b1=src[si++]&0xFF;
					int off=((b0<<4)|(b1>>4))+1;
					int len=(b1&0x0F)+3;
					if(di<off||di+len>dst.length){
						System.out.printf("decompress fail: bad match token=%d di=%d off=%d len=%d dst=%d%n",token,di,off,len,dst.length);
						return false;
					}
					int from=di-off;
					for(int k=0;k<len;k++) dst[di++]=dst[from+k];
				}
				else{
					if(si>=src.length){
						System.out.printf("decompress fail: literal truncated token=%d di=%d%n",token,di);
						return false;
					}
					dst[di++]=src[si++];
				}
				token++;
			}
		}
		return true;
	}
}
