package yzrilyzr.hotpot;
import java.util.Arrays;
import java.util.List;

public class InstructionFormat{
	private final List<OperandType> operandTypes;
	private int size;
	public InstructionFormat(OperandType... types){
		this.operandTypes=Arrays.asList(types);
		this.size=1;
		for(OperandType t: types){
			size+=OperandType.getOperandSize(t);
		}
	}
	public int getSize(){return size;}
	public int getOperandCount(){return operandTypes.size();}
	public OperandType getOperandType(int idx){return operandTypes.get(idx);}
}
