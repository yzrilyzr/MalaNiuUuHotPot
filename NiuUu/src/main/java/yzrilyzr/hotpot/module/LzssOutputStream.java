package yzrilyzr.hotpot.module;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

public class LzssOutputStream extends OutputStream{
	private final OutputStream out;
	private final ByteArrayOutputStream buf=new ByteArrayOutputStream();
	private boolean finished=false;
	public LzssOutputStream(OutputStream out){this.out=out;}
	@Override
	public void write(int b){buf.write(b);}
	@Override
	public void write(byte[] b,int off,int len){buf.write(b,off,len);}
	@Override
	public void close() throws IOException{
		finish();
		out.close(); // 如果要多段复用底层流，请显式调用 finish() 而不是 close()
	}
	/**
	 * 把压缩后的这一段写到底层流，但不关闭底层流
	 */
	public void finish() throws IOException{
		if(finished) return;
		finished=true;
		out.write(LzssSegmentCodec.compress(buf.toByteArray()));
		out.flush();
		buf.reset();
	}
}