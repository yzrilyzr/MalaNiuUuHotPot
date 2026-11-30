package yzrilyzr.hotpot;
import java.util.HashMap;
import java.util.Map;

/**
 * 指令格式映射表
 * 定义每条虚拟机指令的操作数类型和顺序
 * 用于汇编器验证指令语法并生成正确的字节码
 */
public class InstructionFormatMap{
	private static final Map<VMI,InstructionFormat> formatMap=new HashMap<>();
	static{
		// ==================== 数据传送（11 条）====================
		formatMap.put(VMI.MOVE_BETWEEN_REG,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.LOAD_MEM_BASE,new InstructionFormat(OperandType.REGISTER,OperandType.MEM_BASE_ID));
		formatMap.put(VMI.LOAD_MEM_BASE_STACK,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.LOAD_MEM_BASE_FRAME,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.LOAD_EFFECTIVE_ADDRESS,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.LOAD_MEM_TO_REG_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.LOAD_MEM_TO_REG_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.LOAD_MEM_TO_REG_16,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.LOAD_MEM_TO_REG_8,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_REG_TO_MEM_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_REG_TO_MEM_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_REG_TO_MEM_16,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_REG_TO_MEM_8,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.LOAD_IMM_64_TO_REG,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE64));
		formatMap.put(VMI.LOAD_SP,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.LOAD_FP,new InstructionFormat(OperandType.REGISTER));
		// ==================== 整数算术（12 条）====================
		formatMap.put(VMI.ADD_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SUBTRACT_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MULTIPLY_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.DIVIDE_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.DIVIDE_UNSIGNED_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MODULO_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MODULO_UNSIGNED_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ADD_INT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.SUBTRACT_INT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.MULTIPLY_INT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.DIVIDE_INT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.MODULO_INT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		// ==================== 浮点算术（8 条）====================
		formatMap.put(VMI.ADD_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SUBTRACT_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MULTIPLY_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.DIVIDE_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ADD_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SUBTRACT_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MULTIPLY_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.DIVIDE_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 浮点一元（10 条）====================
		// 格式：op + rd + rs（3 字节）
		formatMap.put(VMI.SQRT_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SQRT_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.NEGATE_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.NEGATE_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ABS_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ABS_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ROUND_FLOOR_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ROUND_CEIL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ROUND_TRUNC_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ROUND_NEAREST_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 浮点二元（8 条）====================
		// 格式：op + rd + rs1 + rs2（4 字节）
		formatMap.put(VMI.MIN_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MAX_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// 格式：op + rd + rs（3 字节，单源单目标）
		formatMap.put(VMI.CONVERT_I64_TO_FLOAT32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT32_TO_I64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I32_TO_FLOAT64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT64_TO_I32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I32_TO_FLOAT32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT32_TO_I32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 浮点三元（1 条）====================
		// 格式：op + rd + rs1 + rs2 + rs3（5 字节）
		formatMap.put(VMI.FMA_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 浮点相等比较（4 条）====================
		// 格式：op + rd + rs1 + rs2（4 字节）
		formatMap.put(VMI.COMPARE_EQUAL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_NOT_EQUAL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_EQUAL_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_NOT_EQUAL_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 浮点 FMSUB（1 条）====================
		// 格式：op + rd + rs1 + rs2 + rs3（5 字节）
		formatMap.put(VMI.FMSUB_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 位运算（12 条）====================
		formatMap.put(VMI.BITWISE_AND,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.BITWISE_OR,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.BITWISE_XOR,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SHIFT_LEFT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SHIFT_RIGHT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.SHIFT_RIGHT_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.BITWISE_AND_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.BITWISE_OR_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.BITWISE_XOR_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.SHIFT_LEFT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE8));
		formatMap.put(VMI.SHIFT_RIGHT_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE8));
		formatMap.put(VMI.SHIFT_RIGHT_UNSIGNED_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.IMMEDIATE8));
		// ==================== 比较（18 条）====================
		formatMap.put(VMI.COMPARE_EQUAL,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_NOT_EQUAL,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_EQUAL_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_EQUAL_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_EQUAL_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_EQUAL_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_EQUAL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_EQUAL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_LESS_EQUAL_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.COMPARE_GREATER_EQUAL_FLOAT_32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 类型转换（10 条）====================
		formatMap.put(VMI.CONVERT_I64_TO_I32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I32_TO_I64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I64_TO_I16,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I16_TO_I64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I64_TO_I8,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I8_TO_I64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_I64_TO_FLOAT64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT64_TO_I64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT64_TO_FLOAT32,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.CONVERT_FLOAT32_TO_FLOAT64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 控制流（24 条）====================
		formatMap.put(VMI.JUMP,new InstructionFormat(OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_ZERO,new InstructionFormat(OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_NON_ZERO,new InstructionFormat(OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		// 直接比较跳转（14 条）
		formatMap.put(VMI.JUMP_IF_EQUAL,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_NOT_EQUAL,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_EQUAL_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_INT,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_EQUAL_INT,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_UNSIGNED,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_EQUAL_UNSIGNED,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_UNSIGNED,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_EQUAL_UNSIGNED,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_EQUAL_FLOAT_64,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_FLOAT_64,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_EQUAL_FLOAT_64,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_EQUAL_FLOAT_64,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_NOT_EQUAL_FLOAT_64,
					  new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.MODULE_INTERNAL_OFFSET));
		// 立即数比较跳转（4 条）
		formatMap.put(VMI.JUMP_IF_EQUAL_IMM,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_NOT_EQUAL_IMM,
					  new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_LESS_INT_IMM,
					  new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.JUMP_IF_GREATER_INT_IMM,
					  new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.MODULE_INTERNAL_OFFSET));
		// 函数调用（3 条）
		formatMap.put(VMI.CALL_RELATIVE_32,new InstructionFormat(OperandType.MODULE_INTERNAL_OFFSET));
		formatMap.put(VMI.CALL_ABSOLUTE_64,new InstructionFormat(OperandType.ABSOLUTE_ADDRESS));
		formatMap.put(VMI.CALL_INDIRECT,new InstructionFormat(OperandType.REGISTER));
		// ==================== 栈帧（11 条）====================
		formatMap.put(VMI.RETURN,new InstructionFormat());
		formatMap.put(VMI.ENTER,new InstructionFormat(OperandType.IMMEDIATE16));
		formatMap.put(VMI.LEAVE,new InstructionFormat());
		formatMap.put(VMI.PUSH,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.POP,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.ADD_TO_STACK_POINTER,new InstructionFormat(OperandType.IMMEDIATE16));
		formatMap.put(VMI.SUBTRACT_FROM_STACK_POINTER,new InstructionFormat(OperandType.IMMEDIATE16));
		formatMap.put(VMI.LOAD_FROM_STACK_POINTER,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_TO_STACK_POINTER,new InstructionFormat(OperandType.IMMEDIATE16,OperandType.REGISTER));
		formatMap.put(VMI.LOAD_FROM_FRAME_POINTER,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.STORE_TO_FRAME_POINTER,new InstructionFormat(OperandType.IMMEDIATE16,OperandType.REGISTER));
		// ==================== Native / 异常（5 条）====================
		formatMap.put(VMI.CALL_NATIVE,new InstructionFormat(OperandType.NATIVE_ID,OperandType.ABSOLUTE_ADDRESS,OperandType.IMMEDIATE8));
		formatMap.put(VMI.THROW,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.ABSOLUTE_ADDRESS));
		formatMap.put(VMI.RETHROW,new InstructionFormat(OperandType.ABSOLUTE_ADDRESS));
		formatMap.put(VMI.CONTEXT_RESTORE,new InstructionFormat());
		// ==================== 裸机式 trap / 控制寄存器 ====================
		formatMap.put(VMI.RAISE_SOFTWARE_EXCEPTION,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16));
		formatMap.put(VMI.RAISE_BREAKPOINT_TRAP,new InstructionFormat());
		formatMap.put(VMI.RETURN_FROM_TRAP,new InstructionFormat());
		formatMap.put(VMI.READ_WRITE_CONTROL_REGISTER,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.REGISTER));
		formatMap.put(VMI.SET_CONTROL_REGISTER_BITS,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.REGISTER));
		formatMap.put(VMI.CLEAR_CONTROL_REGISTER_BITS,new InstructionFormat(OperandType.REGISTER,OperandType.IMMEDIATE16,OperandType.REGISTER));
		// ==================== 原子（3 条）====================
		formatMap.put(VMI.ATOMIC_ADD,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.ATOMIC_CAS,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.MEMORY_FENCE,new InstructionFormat());
		// ==================== 内存管理（2 条）====================
		formatMap.put(VMI.VM_MEM_ALLOCATE,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.VM_MEM_FREE,new InstructionFormat(OperandType.REGISTER));
		formatMap.put(VMI.VM_MEM_REALLOCATE,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.VM_MEMORY_COPY,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.VM_MEMORY_MOVE,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		formatMap.put(VMI.VM_MEMORY_SET,new InstructionFormat(OperandType.REGISTER,OperandType.REGISTER,OperandType.REGISTER));
		// ==================== 辅助（2 条）====================
		formatMap.put(VMI.NO_OPERATION,new InstructionFormat());
		formatMap.put(VMI.HALT,new InstructionFormat());
		// ==================== 完整性校验 ====================
		for(VMI op: VMI.values()){
			if(!formatMap.containsKey(op)){
				System.err.println("[InstructionFormatMap] ⚠️ 缺少格式定义: "+op);
			}
		}
	}
	/**
	 * 根据虚拟机指令获取其格式定义
	 *
	 * @param instruction 虚拟机指令枚举
	 * @return 指令格式
	 */
	public static InstructionFormat get(VMI instruction){
		if(!formatMap.containsKey(instruction)){
			throw new RuntimeException("Instruction format not found: "+instruction);
		}
		return formatMap.get(instruction);
	}
	/**
	 * 检查指令是否有格式定义
	 */
	public static boolean contains(VMI instruction){
		return formatMap.containsKey(instruction);
	}
}