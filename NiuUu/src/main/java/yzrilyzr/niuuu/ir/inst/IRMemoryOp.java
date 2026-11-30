package yzrilyzr.niuuu.ir.inst;
import yzrilyzr.niuuu.ir.IRType;

// ============ 内存操作 ============
public class IRMemoryOp extends IRInstruction{
	public final MemoryOp op;
	public final String address;    // 地址表达式
	public final String value;      // 要存储的值（STORE 时用）
	public final String dest;       // 目标（LOAD 时用）
	public final IRType type;
	/**
	 * 便捷构造：STORE 时 b 为要存储的值，LOAD/LOAD_CONST/ADDR 时 b 为目标寄存器
	 */
	public IRMemoryOp(MemoryOp op,String address,String b,IRType type){
		this(op,address,op==MemoryOp.STORE?b:null,op==MemoryOp.STORE?null:b,type);
	}
	public IRMemoryOp(MemoryOp op,String address,String value,String dest,IRType type){
		this.op=op;
		this.address=address;
		this.value=value;
		this.dest=dest;
		this.type=type;
	}
	@Override
	public void accept(IRVisitor visitor){visitor.visit(this);}
	@Override
	public String toString(){
		return switch(op){
			case STORE -> "store ["+address+"], "+value+" : "+type;
			case LOAD -> dest+" = load ["+address+"] : "+type;
			case LOAD_CONST -> dest+" = const "+address+" : "+type;
			case ADDR -> dest+" = addr "+address+" : "+type;
		};
	}
	public enum MemoryOp{
		LOAD,
		STORE,
		LOAD_CONST,
		ADDR
	}
}
