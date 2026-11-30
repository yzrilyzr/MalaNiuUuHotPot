package yzrilyzr.niuuu.ir.inst;
// ============ 二进制操作枚举 ============
public enum IRBinaryOp{
	// 整数
	ADD,
	SUB,
	MUL,
	DIV,
	DIVU,
	MOD,
	MODU,
	NEG,
	// 位运算
	AND,
	OR,
	XOR,
	SHL,
	SAR,
	SHR,
	// 比较
	CEQ,
	CNE,
	CLT,
	CLE,
	CGT,
	CGE,
	// 浮点
	FADD,
	FSUB,
	FMUL,
	FDIV,
	FNEG,
	FCMP,
	// 浮点一元（新指令集：SQRT / ABS / ROUND_*，单源单目标）
	FSQRT,
	FABS,
	FFLOOR,
	FCEIL,
	FTRUNC,
	// 浮点二元（新指令集：MIN / MAX）
	FMIN,
	FMAX,
	// 浮点三元（新指令集：FMA，rd = rs1*rs2 + rs3）
	FMA,
	// 浮点比较跳转模式（对象生成器编成 JUMP_IF_EQUAL/NOT_EQUAL_FLOAT_64；
	// 仅作为 IRConditionalJump.cmpOp 使用，不用于普通赋值）
	FCEQ,
	FCNE,
	// 类型转换
	ZEXT,
	SEXT,
	TRUNC,
	I2F,
	I2F32,
	F2I,
	F2I32,
	F2F32,
	F2F64,
	// 寄存器搬移
	MOVE
}
