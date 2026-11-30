package yzrilyzr.niuuu.ir;
import java.util.HashMap;

/**
 * IR Object —— 一个 .mala 源文件编译后的 IR
 */
public class NiuUuIRObject{
	public final HashMap<String,NiuUuIRCodeBlock> codes=new HashMap<>();
	public final HashMap<String,NiuUuIRGlobal> globals=new HashMap<>();
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		sb.append("===== IR =====\n");
		sb.append("--- Globals ---\n");
		for(var e: globals.entrySet()){
			sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
		}
		sb.append("--- Functions ---\n");
		for(var e: codes.entrySet()){
			sb.append(e.getKey()).append(":\n").append(e.getValue());
		}
		return sb.toString();
	}
}