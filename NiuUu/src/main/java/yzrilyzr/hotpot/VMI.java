package yzrilyzr.hotpot;
/**
 * 虚拟机指令集枚举
 * <p>
 * 设计原则：
 * 1. 精简 RISC 风格：Load/Store 架构 + 三地址码 + 立即数形式
 * 2. 不含语言特性：无 GC、无对象、无接口、无异常表（异常由编译器生成）
 * 3. 编译器友好：一条 AST 节点 → 一条指令
 * 4. JIT 友好：1:1 或 1:2 映射 x86/ARM 机器码
 * <p>
 * 三条边界：
 * <p>
 * 语言无关：VM 只提供 LOAD / STORE / ADD / JUMP / CALL / ATOMIC / TLS——不知道"类"、"接口"、"异常"、"ARC"是什么——语言语义全在编译器生成的字节码里
 * <p>
 * 贴近真机：借鉴"PC 绝对地址 + 栈帧只压返回地址 + vtable 槽绝对地址 + 热路径零分支 + call rel32 / call [GOT] / call r/m64"的原则
 * <p>
 * 不照抄真机：抽象层不同——mala 用 vm_mem_base 内偏移（不是进程地址空间）、VMI 字节码（不是 x86 指令）、RELOC_ABS64 重定位表（不是 .reloc）、VMFaultGuard（不是 OS 异常）、registers[1..8] 调用约定（不是 System V ABI）
 * <p>
 * 指令总数：118 条
 */
public enum VMI{
	// ==================== 数据传送（11 条）====================
	MOVE_BETWEEN_REG, // rd, rs: rd = rs，寄存器间直接搬移
	LOAD_MEM_BASE, // rd, base_id: rd = 基址绝对地址（冷路径保留：HEAP=0 / RODATA / RWDATA / TLS）
	LOAD_MEM_BASE_STACK, // rd: rd = 线程栈基址绝对偏移（热路径拆出，贴近真机 lea rax,[rsp]）
	LOAD_MEM_BASE_FRAME, // rd: rd = 帧基址绝对偏移 = stack_base + fp（热路径拆出，贴近真机 lea rax,[rbp]）
	LOAD_EFFECTIVE_ADDRESS, // rd, rs, offset     → rd = REG(rs) + offset（不解引用）
	LOAD_MEM_TO_REG_64,// rd, rs, offset16: rd = *(uint64_t*)(vm_mem + rs + offset)，从堆内存读 64 位
	LOAD_MEM_TO_REG_32,// rd, rs, offset16: rd = *(uint32_t*)(vm_mem + rs + offset)，读 32 位并零扩展到 64 位
	LOAD_MEM_TO_REG_16,// rd, rs, offset16: rd = *(uint16_t*)(vm_mem + rs + offset)，读 16 位并零扩展到 64 位
	LOAD_MEM_TO_REG_8,// rd, rs, offset16: rd = *(uint8_t*)(vm_mem + rs + offset)，读 8 位并零扩展到 64 位
	STORE_REG_TO_MEM_64, // rd(基址), rs(源), offset16: *(uint64_t*)(vm_mem + rd + offset) = rs，写 64 位
	STORE_REG_TO_MEM_32, // rd(基址), rs(源), offset16: *(uint32_t*)(vm_mem + rd + offset) = rs 低 32 位
	STORE_REG_TO_MEM_16, // rd(基址), rs(源), offset16: *(uint16_t*)(vm_mem + rd + offset) = rs 低 16 位
	STORE_REG_TO_MEM_8, // rd(基址), rs(源), offset16: *(uint8_t*)(vm_mem + rd + offset) = rs 低 8 位
	LOAD_IMM_64_TO_REG, // rd, imm64: rd = imm64，加载 64 位立即数到寄存器，也可以是标签地址
	LOAD_SP, // rd: rd = sp（当前栈偏移，异常现场快照用）
	LOAD_FP, // rd: rd = fp（当前帧指针，异常现场快照用）
	// ==================== 整数算术（12 条）====================
	ADD_INT, // rd, rs1, rs2: rd = (int64)rs1 + (int64)rs2，有符号整数加
	SUBTRACT_INT, // rd, rs1, rs2: rd = (int64)rs1 - (int64)rs2，有符号整数减
	MULTIPLY_INT, // rd, rs1, rs2: rd = (int64)rs1 * (int64)rs2，有符号整数乘
	DIVIDE_INT, // rd, rs1, rs2: rd = (int64)rs1 / (int64)rs2，有符号整数除；除零受检查
	DIVIDE_UNSIGNED_INT, // rd, rs1, rs2: rd = (uint64)rs1 / (uint64)rs2，无符号整数除；除零受检查
	MODULO_INT, // rd, rs1, rs2: rd = (int64)rs1 % (int64)rs2，有符号整数取模；除零受检查
	MODULO_UNSIGNED_INT, // rd, rs1, rs2: rd = (uint64)rs1 % (uint64)rs2，无符号整数取模；除零受检查
	ADD_INT_IMM, // rd, rs, imm16: rd = (int64)rs + (int64)imm16，有符号立即数加
	SUBTRACT_INT_IMM, // rd, rs, imm16: rd = (int64)rs - (int64)imm16，有符号立即数减
	MULTIPLY_INT_IMM, // rd, rs, imm16: rd = (int64)rs * (int64)imm16，有符号立即数乘
	DIVIDE_INT_IMM, // rd, rs, imm16: rd = (int64)rs / (int64)imm16，有符号立即数除；除零受检查
	MODULO_INT_IMM, // rd, rs, imm16: rd = (int64)rs % (int64)imm16，有符号立即数取模；除零受检查
	// ==================== 浮点算术（8 条）====================
	ADD_FLOAT_64, // rd, rs1, rs2: rd = double(rs1) + double(rs2)，64 位浮点加
	SUBTRACT_FLOAT_64, // rd, rs1, rs2: rd = double(rs1) - double(rs2)，64 位浮点减
	MULTIPLY_FLOAT_64, // rd, rs1, rs2: rd = double(rs1) * double(rs2)，64 位浮点乘
	DIVIDE_FLOAT_64, // rd, rs1, rs2: rd = double(rs1) / double(rs2)，64 位浮点除
	ADD_FLOAT_32, // rd, rs1, rs2: rd = float(rs1 低32位) + float(rs2 低32位)，32 位浮点加
	SUBTRACT_FLOAT_32, // rd, rs1, rs2: rd = float(rs1 低32位) - float(rs2 低32位)，32 位浮点减
	MULTIPLY_FLOAT_32, // rd, rs1, rs2: rd = float(rs1 低32位) * float(rs2 低32位)，32 位浮点乘
	DIVIDE_FLOAT_32, // rd, rs1, rs2: rd = float(rs1 低32位) / float(rs2 低32位)，32 位浮点除
	// ==================== 浮点一元（3 字节：op + rd + rs）====================
	SQRT_FLOAT_64,
	SQRT_FLOAT_32,
	NEGATE_FLOAT_64,
	NEGATE_FLOAT_32,
	ABS_FLOAT_64,
	ABS_FLOAT_32,
	ROUND_FLOOR_FLOAT_64,
	ROUND_CEIL_FLOAT_64,
	ROUND_TRUNC_FLOAT_64,
	ROUND_NEAREST_FLOAT_64,
	// ==================== 浮点二元（4 字节：op + rd + rs1 + rs2）====================
	MIN_FLOAT_64,
	MAX_FLOAT_64,
	CONVERT_I64_TO_FLOAT32,
	CONVERT_FLOAT32_TO_I64,
	CONVERT_I32_TO_FLOAT64,
	CONVERT_FLOAT64_TO_I32,
	CONVERT_I32_TO_FLOAT32,
	CONVERT_FLOAT32_TO_I32,
	COMPARE_EQUAL_FLOAT_64,
	COMPARE_NOT_EQUAL_FLOAT_64,
	COMPARE_EQUAL_FLOAT_32,
	COMPARE_NOT_EQUAL_FLOAT_32,
	// ==================== 浮点三元（5 字节：op + rd + rs1 + rs2 + rs3）====================
	FMA_FLOAT_64,
	FMSUB_FLOAT_64,
	// ==================== 位运算（12 条）====================
	BITWISE_AND, // rd, rs1, rs2: rd = rs1 & rs2，按位与
	BITWISE_OR, // rd, rs1, rs2: rd = rs1 | rs2，按位或
	BITWISE_XOR, // rd, rs1, rs2: rd = rs1 ^ rs2，按位异或
	SHIFT_LEFT, // rd, rs1, rs2: rd = rs1 << (rs2 & 63)，逻辑左移
	SHIFT_RIGHT, // rd, rs1, rs2: rd = (int64)rs1 >> (rs2 & 63)，算术右移
	SHIFT_RIGHT_UNSIGNED, // rd, rs1, rs2: rd = (uint64)rs1 >> (rs2 & 63)，逻辑右移
	BITWISE_AND_IMM, // rd, rs, imm16: rd = rs & (uint64)imm16，按位与立即数
	BITWISE_OR_IMM, // rd, rs, imm16: rd = rs | (uint64)imm16，按位或立即数
	BITWISE_XOR_IMM, // rd, rs, imm16: rd = rs ^ (uint64)imm16，按位异或立即数
	SHIFT_LEFT_IMM, // rd, rs, imm8: rd = rs << (imm8 & 63)，立即数逻辑左移
	SHIFT_RIGHT_IMM, // rd, rs, imm8: rd = (int64)rs >> (imm8 & 63)，立即数算术右移
	SHIFT_RIGHT_UNSIGNED_IMM, // rd, rs, imm8: rd = (uint64)rs >> (imm8 & 63)，立即数逻辑右移
	// ==================== 比较（18 条）====================
	COMPARE_EQUAL, // rd, rs1, rs2: rd = (rs1 == rs2) ? 1 : 0，相等比较
	COMPARE_NOT_EQUAL, // rd, rs1, rs2: rd = (rs1 != rs2) ? 1 : 0，不等比较
	COMPARE_LESS_INT, // rd, rs1, rs2: rd = ((int64)rs1 < (int64)rs2) ? 1 : 0，有符号小于
	COMPARE_LESS_EQUAL_INT, // rd, rs1, rs2: rd = ((int64)rs1 <= (int64)rs2) ? 1 : 0，有符号小于等于
	COMPARE_GREATER_INT, // rd, rs1, rs2: rd = ((int64)rs1 > (int64)rs2) ? 1 : 0，有符号大于
	COMPARE_GREATER_EQUAL_INT, // rd, rs1, rs2: rd = ((int64)rs1 >= (int64)rs2) ? 1 : 0，有符号大于等于
	COMPARE_LESS_UNSIGNED, // rd, rs1, rs2: rd = ((uint64)rs1 < (uint64)rs2) ? 1 : 0，无符号小于
	COMPARE_LESS_EQUAL_UNSIGNED, // rd, rs1, rs2: rd = ((uint64)rs1 <= (uint64)rs2) ? 1 : 0，无符号小于等于
	COMPARE_GREATER_UNSIGNED, // rd, rs1, rs2: rd = ((uint64)rs1 > (uint64)rs2) ? 1 : 0，无符号大于
	COMPARE_GREATER_EQUAL_UNSIGNED, // rd, rs1, rs2: rd = ((uint64)rs1 >= (uint64)rs2) ? 1 : 0，无符号大于等于
	COMPARE_LESS_FLOAT_64, // rd, rs1, rs2: rd = (double(rs1) < double(rs2)) ? 1 : 0，64 位浮点小于
	COMPARE_LESS_EQUAL_FLOAT_64, // rd, rs1, rs2: rd = (double(rs1) <= double(rs2)) ? 1 : 0，64 位浮点小于等于
	COMPARE_GREATER_FLOAT_64, // rd, rs1, rs2: rd = (double(rs1) > double(rs2)) ? 1 : 0，64 位浮点大于
	COMPARE_GREATER_EQUAL_FLOAT_64, // rd, rs1, rs2: rd = (double(rs1) >= double(rs2)) ? 1 : 0，64 位浮点大于等于
	COMPARE_LESS_FLOAT_32, // rd, rs1, rs2: rd = (float(rs1低32位) < float(rs2低32位)) ? 1 : 0，32 位浮点小于
	COMPARE_LESS_EQUAL_FLOAT_32, // rd, rs1, rs2: rd = (float(rs1低32位) <= float(rs2低32位)) ? 1 : 0，32 位浮点小于等于
	COMPARE_GREATER_FLOAT_32, // rd, rs1, rs2: rd = (float(rs1低32位) > float(rs2低32位)) ? 1 : 0，32 位浮点大于
	COMPARE_GREATER_EQUAL_FLOAT_32, // rd, rs1, rs2: rd = (float(rs1低32位) >= float(rs2低32位)) ? 1 : 0，32 位浮点大于等于
	// ==================== 类型转换（10 条）====================
	CONVERT_I64_TO_I32, // rd, rs: 取 rs 低 32 位，按 int32 解释并符号扩展为 64 位寄存器值
	CONVERT_I32_TO_I64, // rd, rs: 取 rs 低 32 位，按 int32 解释并符号扩展为 int64
	CONVERT_I64_TO_I16, // rd, rs: 取 rs 低 16 位，按 int16 解释并符号扩展为 64 位寄存器值
	CONVERT_I16_TO_I64, // rd, rs: 取 rs 低 16 位，按 int16 解释并符号扩展为 int64
	CONVERT_I64_TO_I8, // rd, rs: 取 rs 低 8 位，按 int8 解释并符号扩展为 64 位寄存器值
	CONVERT_I8_TO_I64, // rd, rs: 取 rs 低 8 位，按 int8 解释并符号扩展为 int64
	CONVERT_I64_TO_FLOAT64, // rd, rs: 将 int64 转换为 double，并以位模式写入 rd
	CONVERT_FLOAT64_TO_I64, // rd, rs: 将 double 转换为 int64，结果写入 rd
	CONVERT_FLOAT64_TO_FLOAT32, // rd, rs: 将 double 转换为 float，低 32 位写 float 位模式到 rd
	CONVERT_FLOAT32_TO_FLOAT64, // rd, rs: 将 float 转换为 double，并以位模式写入 rd
	// ==================== 控制流（24 条）====================
	JUMP, // target32: pc = target32，无条件跳转
	JUMP_IF_ZERO, // rs, target32: if (rs == 0) pc = target32
	JUMP_IF_NON_ZERO, // rs, target32: if (rs != 0) pc = target32
	// 直接比较跳转（14 条）
	JUMP_IF_EQUAL, // rs1, rs2, target32: if (rs1 == rs2) pc = target32
	JUMP_IF_NOT_EQUAL, // rs1, rs2, target32: if (rs1 != rs2) pc = target32
	JUMP_IF_LESS_INT, // rs1, rs2, target32: if ((int64)rs1 < (int64)rs2) pc = target32
	JUMP_IF_LESS_EQUAL_INT, // rs1, rs2, target32: if ((int64)rs1 <= (int64)rs2) pc = target32
	JUMP_IF_GREATER_INT, // rs1, rs2, target32: if ((int64)rs1 > (int64)rs2) pc = target32
	JUMP_IF_GREATER_EQUAL_INT, // rs1, rs2, target32: if ((int64)rs1 >= (int64)rs2) pc = target32
	JUMP_IF_LESS_UNSIGNED, // rs1, rs2, target32: if ((uint64)rs1 < (uint64)rs2) pc = target32
	JUMP_IF_LESS_EQUAL_UNSIGNED, // rs1, rs2, target32: if ((uint64)rs1 <= (uint64)rs2) pc = target32
	JUMP_IF_GREATER_UNSIGNED, // rs1, rs2, target32: if ((uint64)rs1 > (uint64)rs2) pc = target32
	JUMP_IF_GREATER_EQUAL_UNSIGNED, // rs1, rs2, target32: if ((uint64)rs1 >= (uint64)rs2) pc = target32
	JUMP_IF_LESS_FLOAT_64, // rs1, rs2, target32: if (double(rs1) < double(rs2)) pc = target32
	JUMP_IF_LESS_EQUAL_FLOAT_64, // rs1, rs2, target32: if (double(rs1) <= double(rs2)) pc = target32
	JUMP_IF_GREATER_FLOAT_64, // rs1, rs2, target32: if (double(rs1) > double(rs2)) pc = target32
	JUMP_IF_GREATER_EQUAL_FLOAT_64, // rs1, rs2, target32: if (double(rs1) >= double(rs2)) pc = target32
	// 立即数比较跳转（4 条）
	JUMP_IF_EQUAL_IMM, // rs, imm16, target32: if ((int64)rs == (int64)imm16) pc = target32
	JUMP_IF_NOT_EQUAL_IMM, // rs, imm16, target32: if ((int64)rs != (int64)imm16) pc = target32
	JUMP_IF_LESS_INT_IMM, // rs, imm16, target32: if ((int64)rs < (int64)imm16) pc = target32
	JUMP_IF_GREATER_INT_IMM, // rs, imm16, target32: if ((int64)rs > (int64)imm16) pc = target32
	JUMP_IF_EQUAL_FLOAT_64,
	JUMP_IF_NOT_EQUAL_FLOAT_64,
	// 函数调用（3 条）
	CALL_RELATIVE_32, // target32(rel32): 压入返回地址，pc = 下一条 + offset，同模块内调用（贴近真机 call rel32）
	CALL_ABSOLUTE_64, // target64(RELOC_ABS64 绝对偏移): 压入返回地址，pc = target，跨模块调用（贴近真机 call [GOT]）
	CALL_INDIRECT, // rs: 目标地址 = rs（绝对偏移，VTable 槽/函数指针），压入返回地址，pc = target（贴近真机 call r/m64）
	// ==================== 栈帧（11 条）====================
	RETURN, // 弹 8 字节返回地址，sp += 8，返回调用者（贴近真机 ret；fp 由 LEAVE 恢复）
	ENTER, // frame_size16: 压旧 fp、fp = sp、sp -= frame_size（贴近真机 push rbp; mov rbp,rsp; sub rsp,N）
	LEAVE, // sp = fp；fp = [fp]（旧 fp）；sp += 8（贴近真机 mov rsp,rbp; pop rbp）
	PUSH, // rs: sp -= 8，将 rs 压入线程栈
	POP, // rd: 从线程栈弹出 64 位到 rd，sp += 8
	ADD_TO_STACK_POINTER, // imm16: sp += imm16，抬高栈指针
	SUBTRACT_FROM_STACK_POINTER, // imm16: sp -= imm16，压低栈指针
	LOAD_FROM_STACK_POINTER, // rd, offset16: rd = *(uint64_t*)(stack + sp + (int16)offset16)
	STORE_TO_STACK_POINTER, // offset16, rs: *(uint64_t*)(stack + sp + (int16)offset16) = rs
	LOAD_FROM_FRAME_POINTER, // rd, offset16: rd = *(uint64_t*)(stack + fp + (int16)offset16)
	STORE_TO_FRAME_POINTER, // offset16, rs: *(uint64_t*)(stack + fp + (int16)offset16) = rs
	// ==================== Native ====================
	CALL_NATIVE, // func_ptr64, module64(RELOC_ABS64), arg_count8: 调用 native 函数，参数从 r1 开始，返回值写入 r0
	//
	THROW, // rd, rs, trap_entry64(RELOC_ABS64): r0 = rs；trap_entry 为 0xffffffffffffffff 时结束执行，否则 pc = trap_entry
	RETHROW, // trap_entry64(RELOC_ABS64): 保留 r0 向上传播；trap_entry 为 0xffffffffffffffff 时结束执行，否则 pc = trap_entry
	CONTEXT_RESTORE, // pc = r1(绝对偏移), sp = r2, fp = r3，恢复执行上下文（模块概念已删）
	// ==================== 裸机式 trap / 控制寄存器（6 条）====================
	RAISE_SOFTWARE_EXCEPTION, // rd, cause16: 软件异常；TRAP_VALUE=rd，TRAP_CAUSE=cause，TRAP_PROGRAM_COUNTER=下一条
	RAISE_BREAKPOINT_TRAP, // 断点 trap；TRAP_CAUSE=BREAKPOINT，TRAP_PROGRAM_COUNTER=当前指令
	RETURN_FROM_TRAP, // 从 trap frame 恢复寄存器/sp/fp/pc/status
	READ_WRITE_CONTROL_REGISTER, // rd, csr16, rs: rd=旧 CSR 值；CSR=rs
	SET_CONTROL_REGISTER_BITS, // rd, csr16, rs: rd=旧 CSR 值；CSR|=rs
	CLEAR_CONTROL_REGISTER_BITS, // rd, csr16, rs: rd=旧 CSR 值；CSR&=~rs
	// ==================== 原子（3 条）====================
	ATOMIC_ADD, // rd, rs_addr, rs_delta: 对内存地址原子加，旧值写入 rd
	ATOMIC_CAS, // rd, rs_addr, rs_expect, rs_new: 原子比较交换，rd 写入旧值/实际值
	MEMORY_FENCE, // 顺序一致性内存屏障
	// ==================== 内存管理（2 条）====================
	VM_MEM_ALLOCATE, // rd, rt: 按 rt 指定大小分配 VM 堆内存，地址写入 rd
	VM_MEM_REALLOCATE, // rd, rs, rt: 按 rt 指定大小重新分配位于 vm_mem + rs 的 VM 堆内存，地址写入 rd
	VM_MEM_FREE, // rs: 释放 rs 指向的 VM 堆内存，并将 rs 置 0
	VM_MEMORY_COPY, // rd, rs, rt: 从 vm_mem + rs 复制 rt 字节到 vm_mem + rd
	VM_MEMORY_MOVE, // rd, rs, rt: 从 vm_mem + rs 移动 rt 字节到 vm_mem + rd，不能重叠
	VM_MEMORY_SET, // rd, rs, rt: 从 vm_mem + rd 开始填充值为 rs 字节，长度为 rt
	// ==================== 辅助（2 条）====================
	NO_OPERATION, // 空操作；调试模式下可打印换行
	HALT, // 停机：结束 execCode 执行并返回
}