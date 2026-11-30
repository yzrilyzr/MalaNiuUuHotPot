package yzrilyzr.niuuu.symbol;
import java.util.Map;

public class TypeLayout implements java.io.Serializable{
	public int size;
	public int alignment;
	public int headerSize;                    // 0 或 24
	public Map<String,Integer> fieldOffsets;
	public boolean isComplete;
}
