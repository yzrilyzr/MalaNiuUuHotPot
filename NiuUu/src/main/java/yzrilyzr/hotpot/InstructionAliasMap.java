package yzrilyzr.hotpot;
import java.util.HashMap;
import java.util.Map;

/**
 * 指令别名映射表
 * <p>
 * 用途：
 * 1. 手写 .oa 汇编时可用简写（如 mov、load、add）
 * 2. 兼容 RISC-V 风格助记符（如 addi、blt）
 * 3. 反汇编器输出的完整枚举名由 resolveVMI 兜底，无需别名
 * <p>
 * 查找优先级：
 * 1. 手工别名（本表）
 * 2. VMI 枚举名自动匹配（大小写不敏感）
 */
public class InstructionAliasMap{
	private static final Map<String,VMI> aliasMap=new HashMap<>();
	static{
		// ==================== 数据传送（11 条）====================
		aliasMap.put("mov",VMI.MOVE_BETWEEN_REG);
		aliasMap.put("move",VMI.MOVE_BETWEEN_REG);
		aliasMap.put("mv",VMI.MOVE_BETWEEN_REG);
		aliasMap.put("ldb",VMI.LOAD_MEM_BASE);
		aliasMap.put("lea",VMI.LOAD_EFFECTIVE_ADDRESS);
		aliasMap.put("load",VMI.LOAD_MEM_TO_REG_64);
		aliasMap.put("load64",VMI.LOAD_MEM_TO_REG_64);
		aliasMap.put("ld",VMI.LOAD_MEM_TO_REG_64);
		aliasMap.put("load32",VMI.LOAD_MEM_TO_REG_32);
		aliasMap.put("lw",VMI.LOAD_MEM_TO_REG_32);
		aliasMap.put("load16",VMI.LOAD_MEM_TO_REG_16);
		aliasMap.put("lh",VMI.LOAD_MEM_TO_REG_16);
		aliasMap.put("load8",VMI.LOAD_MEM_TO_REG_8);
		aliasMap.put("lb",VMI.LOAD_MEM_TO_REG_8);
		aliasMap.put("store",VMI.STORE_REG_TO_MEM_64);
		aliasMap.put("store64",VMI.STORE_REG_TO_MEM_64);
		aliasMap.put("st",VMI.STORE_REG_TO_MEM_64);
		aliasMap.put("store32",VMI.STORE_REG_TO_MEM_32);
		aliasMap.put("sw",VMI.STORE_REG_TO_MEM_32);
		aliasMap.put("store16",VMI.STORE_REG_TO_MEM_16);
		aliasMap.put("sh",VMI.STORE_REG_TO_MEM_16);
		aliasMap.put("store8",VMI.STORE_REG_TO_MEM_8);
		aliasMap.put("sb",VMI.STORE_REG_TO_MEM_8);
		aliasMap.put("loadi",VMI.LOAD_IMM_64_TO_REG);
		aliasMap.put("li",VMI.LOAD_IMM_64_TO_REG);
		aliasMap.put("loadimm",VMI.LOAD_IMM_64_TO_REG);
		// ==================== 整数算术（12 条）====================
		aliasMap.put("add",VMI.ADD_INT);
		aliasMap.put("add_i",VMI.ADD_INT);
		aliasMap.put("sub",VMI.SUBTRACT_INT);
		aliasMap.put("sub_i",VMI.SUBTRACT_INT);
		aliasMap.put("mul",VMI.MULTIPLY_INT);
		aliasMap.put("mul_i",VMI.MULTIPLY_INT);
		aliasMap.put("div",VMI.DIVIDE_INT);
		aliasMap.put("div_i",VMI.DIVIDE_INT);
		aliasMap.put("divu",VMI.DIVIDE_UNSIGNED_INT);
		aliasMap.put("div_u",VMI.DIVIDE_UNSIGNED_INT);
		aliasMap.put("mod",VMI.MODULO_INT);
		aliasMap.put("mod_i",VMI.MODULO_INT);
		aliasMap.put("modu",VMI.MODULO_UNSIGNED_INT);
		aliasMap.put("rem",VMI.MODULO_INT);
		aliasMap.put("remu",VMI.MODULO_UNSIGNED_INT);
		// 立即数形式（RISC-V 风格）
		aliasMap.put("addi",VMI.ADD_INT_IMM);
		aliasMap.put("subi",VMI.SUBTRACT_INT_IMM);
		aliasMap.put("muli",VMI.MULTIPLY_INT_IMM);
		aliasMap.put("divi",VMI.DIVIDE_INT_IMM);
		aliasMap.put("modi",VMI.MODULO_INT_IMM);
		// ==================== 浮点算术（8 条）====================
		aliasMap.put("addf",VMI.ADD_FLOAT_64);
		aliasMap.put("addf64",VMI.ADD_FLOAT_64);
		aliasMap.put("add_f",VMI.ADD_FLOAT_64);
		aliasMap.put("subf",VMI.SUBTRACT_FLOAT_64);
		aliasMap.put("subf64",VMI.SUBTRACT_FLOAT_64);
		aliasMap.put("sub_f",VMI.SUBTRACT_FLOAT_64);
		aliasMap.put("mulf",VMI.MULTIPLY_FLOAT_64);
		aliasMap.put("mulf64",VMI.MULTIPLY_FLOAT_64);
		aliasMap.put("mul_f",VMI.MULTIPLY_FLOAT_64);
		aliasMap.put("divf",VMI.DIVIDE_FLOAT_64);
		aliasMap.put("divf64",VMI.DIVIDE_FLOAT_64);
		aliasMap.put("div_f",VMI.DIVIDE_FLOAT_64);
		aliasMap.put("addf32",VMI.ADD_FLOAT_32);
		aliasMap.put("subf32",VMI.SUBTRACT_FLOAT_32);
		aliasMap.put("mulf32",VMI.MULTIPLY_FLOAT_32);
		aliasMap.put("divf32",VMI.DIVIDE_FLOAT_32);
		// ==================== 位运算（12 条）====================
		aliasMap.put("and",VMI.BITWISE_AND);
		aliasMap.put("or",VMI.BITWISE_OR);
		aliasMap.put("xor",VMI.BITWISE_XOR);
		aliasMap.put("shl",VMI.SHIFT_LEFT);
		aliasMap.put("sll",VMI.SHIFT_LEFT);
		aliasMap.put("shr",VMI.SHIFT_RIGHT);
		aliasMap.put("sra",VMI.SHIFT_RIGHT);
		aliasMap.put("shru",VMI.SHIFT_RIGHT_UNSIGNED);
		aliasMap.put("srl",VMI.SHIFT_RIGHT_UNSIGNED);
		// 立即数位运算（RISC-V 风格）
		aliasMap.put("andi",VMI.BITWISE_AND_IMM);
		aliasMap.put("ori",VMI.BITWISE_OR_IMM);
		aliasMap.put("xori",VMI.BITWISE_XOR_IMM);
		aliasMap.put("shli",VMI.SHIFT_LEFT_IMM);
		aliasMap.put("slli",VMI.SHIFT_LEFT_IMM);
		aliasMap.put("shri",VMI.SHIFT_RIGHT_IMM);
		aliasMap.put("srai",VMI.SHIFT_RIGHT_IMM);
		aliasMap.put("shrui",VMI.SHIFT_RIGHT_UNSIGNED_IMM);
		aliasMap.put("srli",VMI.SHIFT_RIGHT_UNSIGNED_IMM);
		// ==================== 比较（18 条）====================
		aliasMap.put("cmp_eq",VMI.COMPARE_EQUAL);
		aliasMap.put("eq",VMI.COMPARE_EQUAL);
		aliasMap.put("seq",VMI.COMPARE_EQUAL);
		aliasMap.put("cmp_ne",VMI.COMPARE_NOT_EQUAL);
		aliasMap.put("ne",VMI.COMPARE_NOT_EQUAL);
		aliasMap.put("sne",VMI.COMPARE_NOT_EQUAL);
		aliasMap.put("lt",VMI.COMPARE_LESS_INT);
		aliasMap.put("slt",VMI.COMPARE_LESS_INT);
		aliasMap.put("le",VMI.COMPARE_LESS_EQUAL_INT);
		aliasMap.put("sle",VMI.COMPARE_LESS_EQUAL_INT);
		aliasMap.put("gt",VMI.COMPARE_GREATER_INT);
		aliasMap.put("sgt",VMI.COMPARE_GREATER_INT);
		aliasMap.put("ge",VMI.COMPARE_GREATER_EQUAL_INT);
		aliasMap.put("sge",VMI.COMPARE_GREATER_EQUAL_INT);
		aliasMap.put("ltu",VMI.COMPARE_LESS_UNSIGNED);
		aliasMap.put("leu",VMI.COMPARE_LESS_EQUAL_UNSIGNED);
		aliasMap.put("gtu",VMI.COMPARE_GREATER_UNSIGNED);
		aliasMap.put("geu",VMI.COMPARE_GREATER_EQUAL_UNSIGNED);
		aliasMap.put("ltf",VMI.COMPARE_LESS_FLOAT_64);
		aliasMap.put("ltf64",VMI.COMPARE_LESS_FLOAT_64);
		aliasMap.put("lef",VMI.COMPARE_LESS_EQUAL_FLOAT_64);
		aliasMap.put("lef64",VMI.COMPARE_LESS_EQUAL_FLOAT_64);
		aliasMap.put("gtf",VMI.COMPARE_GREATER_FLOAT_64);
		aliasMap.put("gtf64",VMI.COMPARE_GREATER_FLOAT_64);
		aliasMap.put("gef",VMI.COMPARE_GREATER_EQUAL_FLOAT_64);
		aliasMap.put("gef64",VMI.COMPARE_GREATER_EQUAL_FLOAT_64);
		aliasMap.put("ltf32",VMI.COMPARE_LESS_FLOAT_32);
		aliasMap.put("lef32",VMI.COMPARE_LESS_EQUAL_FLOAT_32);
		aliasMap.put("gtf32",VMI.COMPARE_GREATER_FLOAT_32);
		aliasMap.put("gef32",VMI.COMPARE_GREATER_EQUAL_FLOAT_32);
		// ==================== 类型转换（10 条）====================
		aliasMap.put("i64_to_i32",VMI.CONVERT_I64_TO_I32);
		aliasMap.put("i32_to_i64",VMI.CONVERT_I32_TO_I64);
		aliasMap.put("i64_to_i16",VMI.CONVERT_I64_TO_I16);
		aliasMap.put("i16_to_i64",VMI.CONVERT_I16_TO_I64);
		aliasMap.put("i64_to_i8",VMI.CONVERT_I64_TO_I8);
		aliasMap.put("i8_to_i64",VMI.CONVERT_I8_TO_I64);
		aliasMap.put("i64_to_f64",VMI.CONVERT_I64_TO_FLOAT64);
		aliasMap.put("f64_to_i64",VMI.CONVERT_FLOAT64_TO_I64);
		aliasMap.put("f64_to_f32",VMI.CONVERT_FLOAT64_TO_FLOAT32);
		aliasMap.put("f32_to_f64",VMI.CONVERT_FLOAT32_TO_FLOAT64);
		aliasMap.put("sext32",VMI.CONVERT_I32_TO_I64);
		aliasMap.put("sext16",VMI.CONVERT_I16_TO_I64);
		aliasMap.put("sext8",VMI.CONVERT_I8_TO_I64);
		aliasMap.put("trunc32",VMI.CONVERT_I64_TO_I32);
		aliasMap.put("trunc16",VMI.CONVERT_I64_TO_I16);
		aliasMap.put("trunc8",VMI.CONVERT_I64_TO_I8);
		// ==================== 控制流（24 条）====================
		aliasMap.put("jmp",VMI.JUMP);
		aliasMap.put("j",VMI.JUMP);
		aliasMap.put("jz",VMI.JUMP_IF_ZERO);
		aliasMap.put("beqz",VMI.JUMP_IF_ZERO);
		aliasMap.put("jnz",VMI.JUMP_IF_NON_ZERO);
		aliasMap.put("bnez",VMI.JUMP_IF_NON_ZERO);
		// 直接比较跳转（RISC-V 风格）
		aliasMap.put("je",VMI.JUMP_IF_EQUAL);
		aliasMap.put("beq",VMI.JUMP_IF_EQUAL);
		aliasMap.put("jne",VMI.JUMP_IF_NOT_EQUAL);
		aliasMap.put("bne",VMI.JUMP_IF_NOT_EQUAL);
		aliasMap.put("jl",VMI.JUMP_IF_LESS_INT);
		aliasMap.put("blt",VMI.JUMP_IF_LESS_INT);
		aliasMap.put("jle",VMI.JUMP_IF_LESS_EQUAL_INT);
		aliasMap.put("ble",VMI.JUMP_IF_LESS_EQUAL_INT);
		aliasMap.put("jg",VMI.JUMP_IF_GREATER_INT);
		aliasMap.put("bgt",VMI.JUMP_IF_GREATER_INT);
		aliasMap.put("jge",VMI.JUMP_IF_GREATER_EQUAL_INT);
		aliasMap.put("bge",VMI.JUMP_IF_GREATER_EQUAL_INT);
		aliasMap.put("jltu",VMI.JUMP_IF_LESS_UNSIGNED);
		aliasMap.put("bltu",VMI.JUMP_IF_LESS_UNSIGNED);
		aliasMap.put("jleu",VMI.JUMP_IF_LESS_EQUAL_UNSIGNED);
		aliasMap.put("bleu",VMI.JUMP_IF_LESS_EQUAL_UNSIGNED);
		aliasMap.put("jgtu",VMI.JUMP_IF_GREATER_UNSIGNED);
		aliasMap.put("bgtu",VMI.JUMP_IF_GREATER_UNSIGNED);
		aliasMap.put("jgeu",VMI.JUMP_IF_GREATER_EQUAL_UNSIGNED);
		aliasMap.put("bgeu",VMI.JUMP_IF_GREATER_EQUAL_UNSIGNED);
		aliasMap.put("jltf",VMI.JUMP_IF_LESS_FLOAT_64);
		aliasMap.put("jlef",VMI.JUMP_IF_LESS_EQUAL_FLOAT_64);
		aliasMap.put("jgtf",VMI.JUMP_IF_GREATER_FLOAT_64);
		aliasMap.put("jgef",VMI.JUMP_IF_GREATER_EQUAL_FLOAT_64);
		// 立即数比较跳转
		aliasMap.put("jeqi",VMI.JUMP_IF_EQUAL_IMM);
		aliasMap.put("bnezi",VMI.JUMP_IF_NOT_EQUAL_IMM);
		aliasMap.put("jnei",VMI.JUMP_IF_NOT_EQUAL_IMM);
		aliasMap.put("jlti",VMI.JUMP_IF_LESS_INT_IMM);
		aliasMap.put("blti",VMI.JUMP_IF_LESS_INT_IMM);
		aliasMap.put("jgti",VMI.JUMP_IF_GREATER_INT_IMM);
		aliasMap.put("bgti",VMI.JUMP_IF_GREATER_INT_IMM);
		// 函数调用
		aliasMap.put("call",VMI.CALL_RELATIVE_32);
		aliasMap.put("calli",VMI.CALL_INDIRECT);
		aliasMap.put("call_ind",VMI.CALL_INDIRECT);
		aliasMap.put("call_module",VMI.CALL_ABSOLUTE_64);
		aliasMap.put("callm",VMI.CALL_ABSOLUTE_64);
		// ==================== 栈帧（11 条）====================
		aliasMap.put("ret",VMI.RETURN);
		aliasMap.put("return",VMI.RETURN);
		aliasMap.put("enter",VMI.ENTER);
		aliasMap.put("leave",VMI.LEAVE);
		aliasMap.put("push",VMI.PUSH);
		aliasMap.put("pop",VMI.POP);
		aliasMap.put("addi_sp",VMI.ADD_TO_STACK_POINTER);
		aliasMap.put("add_sp",VMI.ADD_TO_STACK_POINTER);
		aliasMap.put("subi_sp",VMI.SUBTRACT_FROM_STACK_POINTER);
		aliasMap.put("sub_sp",VMI.SUBTRACT_FROM_STACK_POINTER);
		aliasMap.put("load_sp",VMI.LOAD_FROM_STACK_POINTER);
		aliasMap.put("lsp",VMI.LOAD_FROM_STACK_POINTER);
		aliasMap.put("store_sp",VMI.STORE_TO_STACK_POINTER);
		aliasMap.put("ssp",VMI.STORE_TO_STACK_POINTER);
		aliasMap.put("load_fp",VMI.LOAD_FROM_FRAME_POINTER);
		aliasMap.put("lfp",VMI.LOAD_FROM_FRAME_POINTER);
		aliasMap.put("store_fp",VMI.STORE_TO_FRAME_POINTER);
		aliasMap.put("sfp",VMI.STORE_TO_FRAME_POINTER);
		// ==================== Native / 异常（5 条）====================
		aliasMap.put("natcall",VMI.CALL_NATIVE);
		aliasMap.put("call_native",VMI.CALL_NATIVE);
		aliasMap.put("throw",VMI.THROW);
		aliasMap.put("rethrow",VMI.RETHROW);
		aliasMap.put("context_restore",VMI.CONTEXT_RESTORE);
		// ==================== 原子（3 条）====================
		aliasMap.put("atomic_add",VMI.ATOMIC_ADD);
		aliasMap.put("atadd",VMI.ATOMIC_ADD);
		aliasMap.put("atomic_cas",VMI.ATOMIC_CAS);
		aliasMap.put("cas",VMI.ATOMIC_CAS);
		aliasMap.put("memory_fence",VMI.MEMORY_FENCE);
		aliasMap.put("fence",VMI.MEMORY_FENCE);
		aliasMap.put("mfence",VMI.MEMORY_FENCE);
		// ==================== 内存管理（2 条）====================
		aliasMap.put("alloc",VMI.VM_MEM_ALLOCATE);
		aliasMap.put("mem_alloc",VMI.VM_MEM_ALLOCATE);
		aliasMap.put("free",VMI.VM_MEM_FREE);
		aliasMap.put("mem_free",VMI.VM_MEM_FREE);
		aliasMap.put("memcpy",VMI.VM_MEMORY_COPY);
		aliasMap.put("mem_copy",VMI.VM_MEMORY_COPY);
		aliasMap.put("vm_mem_copy",VMI.VM_MEMORY_COPY);
		aliasMap.put("copy",VMI.VM_MEMORY_COPY);
		// ==================== 辅助（2 条）====================
		aliasMap.put("nop",VMI.NO_OPERATION);
		aliasMap.put("noop",VMI.NO_OPERATION);
		aliasMap.put("halt",VMI.HALT);
		aliasMap.put("hlt",VMI.HALT);
	}
	/**
	 * 是否包含某助记符
	 */
	public static boolean contains(String mnemonic){
		return get(mnemonic)!=null;
	}
	/**
	 * 按助记符查找 VMI
	 * <p>
	 * 查找顺序：
	 * 1. 手工别名（本表）
	 * 2. VMI 枚举名自动匹配（大小写不敏感）
	 * 3. null（未找到）
	 */
	public static VMI get(String mnemonic){
		if(mnemonic==null) return null;
		String key=mnemonic.trim().toLowerCase();
		// 1. 手工别名
		VMI alias=aliasMap.get(key);
		if(alias!=null) return alias;
		// 2. 枚举名自动匹配（如 load_imm_64_to_reg / LOAD_IMM_64_TO_REG）
		try{
			return VMI.valueOf(key.toUpperCase());
		}catch(IllegalArgumentException e){
			return null;
		}
	}
}