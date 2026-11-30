//File: C:\Temp\opencode\vm_instructions_new.h [Auto generated file. Do not modify.]
#pragma once
#ifndef _VM_INSTRUCTIONS_H_
#define _VM_INSTRUCTIONS_H_
#include "array/Array.hpp"

namespace yzrilyzr_hotpotvm{
class VMI{
   public:
		static constexpr int NEGATE_FLOAT_64 = 0x2;
		static constexpr int JUMP_IF_GREATER_EQUAL_UNSIGNED = 0x3;
		static constexpr int PUSH = 0x7;
		static constexpr int LOAD_MEM_TO_REG_64 = 0xb;
		static constexpr int COMPARE_LESS_EQUAL_FLOAT_64 = 0xc;
		static constexpr int SHIFT_RIGHT_UNSIGNED = 0xe;
		static constexpr int CONVERT_FLOAT32_TO_I64 = 0xf;
		static constexpr int COMPARE_GREATER_FLOAT_32 = 0x10;
		static constexpr int RETURN = 0x11;
		static constexpr int JUMP_IF_NOT_EQUAL = 0x13;
		static constexpr int JUMP_IF_LESS_UNSIGNED = 0x16;
		static constexpr int ABS_FLOAT_64 = 0x17;
		static constexpr int BITWISE_XOR_IMM = 0x19;
		static constexpr int CALL_NATIVE = 0x1a;
		static constexpr int JUMP_IF_GREATER_INT = 0x1b;
		static constexpr int COMPARE_NOT_EQUAL_FLOAT_32 = 0x1c;
		static constexpr int VM_MEM_ALLOCATE = 0x1d;
		static constexpr int BITWISE_OR_IMM = 0x1f;
		static constexpr int STORE_REG_TO_MEM_16 = 0x20;
		static constexpr int RAISE_SOFTWARE_EXCEPTION = 0x23;
		static constexpr int BITWISE_XOR = 0x25;
		static constexpr int SUBTRACT_INT = 0x26;
		static constexpr int FMA_FLOAT_64 = 0x27;
		static constexpr int NEGATE_FLOAT_32 = 0x29;
		static constexpr int LOAD_SP = 0x2b;
		static constexpr int MULTIPLY_FLOAT_64 = 0x2e;
		static constexpr int JUMP_IF_LESS_FLOAT_64 = 0x2f;
		static constexpr int ADD_FLOAT_32 = 0x30;
		static constexpr int COMPARE_GREATER_EQUAL_UNSIGNED = 0x32;
		static constexpr int DIVIDE_INT_IMM = 0x34;
		static constexpr int JUMP_IF_NOT_EQUAL_FLOAT_64 = 0x37;
		static constexpr int CONVERT_I8_TO_I64 = 0x38;
		static constexpr int JUMP_IF_GREATER_EQUAL_INT = 0x39;
		static constexpr int COMPARE_LESS_INT = 0x3a;
		static constexpr int HALT = 0x3b;
		static constexpr int CONVERT_I16_TO_I64 = 0x3e;
		static constexpr int JUMP_IF_GREATER_FLOAT_64 = 0x40;
		static constexpr int RETHROW = 0x41;
		static constexpr int ENTER = 0x43;
		static constexpr int CONVERT_FLOAT32_TO_I32 = 0x44;
		static constexpr int CONVERT_FLOAT64_TO_I64 = 0x45;
		static constexpr int CONVERT_I32_TO_FLOAT64 = 0x46;
		static constexpr int DIVIDE_FLOAT_64 = 0x47;
		static constexpr int RAISE_BREAKPOINT_TRAP = 0x48;
		static constexpr int COMPARE_NOT_EQUAL = 0x49;
		static constexpr int JUMP_IF_ZERO = 0x4a;
		static constexpr int ADD_FLOAT_64 = 0x4b;
		static constexpr int CONVERT_I64_TO_FLOAT64 = 0x4e;
		static constexpr int MODULO_UNSIGNED_INT = 0x51;
		static constexpr int SHIFT_LEFT = 0x52;
		static constexpr int SHIFT_LEFT_IMM = 0x53;
		static constexpr int LOAD_MEM_TO_REG_8 = 0x55;
		static constexpr int MULTIPLY_INT = 0x57;
		static constexpr int JUMP_IF_LESS_EQUAL_UNSIGNED = 0x58;
		static constexpr int LOAD_EFFECTIVE_ADDRESS = 0x59;
		static constexpr int LOAD_MEM_TO_REG_16 = 0x5b;
		static constexpr int DIVIDE_UNSIGNED_INT = 0x5c;
		static constexpr int STORE_REG_TO_MEM_8 = 0x5d;
		static constexpr int MEMORY_FENCE = 0x60;
		static constexpr int ROUND_NEAREST_FLOAT_64 = 0x62;
		static constexpr int BITWISE_AND_IMM = 0x63;
		static constexpr int SET_CONTROL_REGISTER_BITS = 0x64;
		static constexpr int MAX_FLOAT_64 = 0x66;
		static constexpr int COMPARE_GREATER_EQUAL_INT = 0x67;
		static constexpr int CONVERT_FLOAT32_TO_FLOAT64 = 0x69;
		static constexpr int ATOMIC_CAS = 0x6a;
		static constexpr int CALL_INDIRECT = 0x6b;
		static constexpr int SUBTRACT_INT_IMM = 0x6c;
		static constexpr int CALL_ABSOLUTE_64 = 0x6f;
		static constexpr int FMSUB_FLOAT_64 = 0x70;
		static constexpr int SQRT_FLOAT_32 = 0x73;
		static constexpr int CONVERT_I64_TO_I32 = 0x74;
		static constexpr int JUMP_IF_GREATER_UNSIGNED = 0x75;
		static constexpr int STORE_REG_TO_MEM_64 = 0x78;
		static constexpr int LOAD_MEM_TO_REG_32 = 0x79;
		static constexpr int ABS_FLOAT_32 = 0x7a;
		static constexpr int SHIFT_RIGHT = 0x7b;
		static constexpr int SUBTRACT_FROM_STACK_POINTER = 0x7f;
		static constexpr int ADD_TO_STACK_POINTER = 0x80;
		static constexpr int COMPARE_NOT_EQUAL_FLOAT_64 = 0x81;
		static constexpr int READ_WRITE_CONTROL_REGISTER = 0x84;
		static constexpr int LOAD_FROM_STACK_POINTER = 0x85;
		static constexpr int COMPARE_LESS_EQUAL_UNSIGNED = 0x86;
		static constexpr int COMPARE_EQUAL_FLOAT_32 = 0x88;
		static constexpr int MODULO_INT = 0x8a;
		static constexpr int JUMP_IF_NON_ZERO = 0x8c;
		static constexpr int ROUND_TRUNC_FLOAT_64 = 0x8d;
		static constexpr int LOAD_IMM_64_TO_REG = 0x8e;
		static constexpr int THROW = 0x8f;
		static constexpr int ROUND_FLOOR_FLOAT_64 = 0x91;
		static constexpr int JUMP_IF_EQUAL_FLOAT_64 = 0x93;
		static constexpr int CONVERT_I64_TO_FLOAT32 = 0x94;
		static constexpr int SHIFT_RIGHT_IMM = 0x95;
		static constexpr int ADD_INT_IMM = 0x97;
		static constexpr int COMPARE_LESS_UNSIGNED = 0x98;
		static constexpr int CONVERT_FLOAT64_TO_FLOAT32 = 0x9a;
		static constexpr int JUMP_IF_LESS_EQUAL_FLOAT_64 = 0x9e;
		static constexpr int CONVERT_I64_TO_I8 = 0xa0;
		static constexpr int JUMP_IF_LESS_INT_IMM = 0xa1;
		static constexpr int SUBTRACT_FLOAT_32 = 0xa2;
		static constexpr int JUMP_IF_GREATER_EQUAL_FLOAT_64 = 0xa6;
		static constexpr int DIVIDE_INT = 0xa8;
		static constexpr int COMPARE_GREATER_UNSIGNED = 0xab;
		static constexpr int CONVERT_I32_TO_FLOAT32 = 0xac;
		static constexpr int NO_OPERATION = 0xad;
		static constexpr int ROUND_CEIL_FLOAT_64 = 0xaf;
		static constexpr int COMPARE_GREATER_FLOAT_64 = 0xb0;
		static constexpr int ATOMIC_ADD = 0xb4;
		static constexpr int DIVIDE_FLOAT_32 = 0xb5;
		static constexpr int LOAD_MEM_BASE = 0xb7;
		static constexpr int COMPARE_LESS_EQUAL_INT = 0xb8;
		static constexpr int COMPARE_LESS_EQUAL_FLOAT_32 = 0xb9;
		static constexpr int MULTIPLY_FLOAT_32 = 0xba;
		static constexpr int POP = 0xbb;
		static constexpr int COMPARE_GREATER_EQUAL_FLOAT_32 = 0xbe;
		static constexpr int CALL_RELATIVE_32 = 0xbf;
		static constexpr int SUBTRACT_FLOAT_64 = 0xc0;
		static constexpr int JUMP_IF_EQUAL = 0xc1;
		static constexpr int STORE_TO_STACK_POINTER = 0xc2;
		static constexpr int VM_MEM_FREE = 0xc4;
		static constexpr int MODULO_INT_IMM = 0xc5;
		static constexpr int CLEAR_CONTROL_REGISTER_BITS = 0xc6;
		static constexpr int JUMP_IF_LESS_INT = 0xc7;
		static constexpr int LOAD_FP = 0xc9;
		static constexpr int COMPARE_EQUAL_FLOAT_64 = 0xca;
		static constexpr int MOVE_BETWEEN_REG = 0xcb;
		static constexpr int VM_MEMORY_COPY = 0xcc;
		static constexpr int CONVERT_I32_TO_I64 = 0xcd;
		static constexpr int STORE_TO_FRAME_POINTER = 0xcf;
		static constexpr int JUMP_IF_NOT_EQUAL_IMM = 0xd0;
		static constexpr int JUMP_IF_LESS_EQUAL_INT = 0xd1;
		static constexpr int JUMP_IF_GREATER_INT_IMM = 0xd2;
		static constexpr int COMPARE_GREATER_INT = 0xd4;
		static constexpr int MIN_FLOAT_64 = 0xd7;
		static constexpr int STORE_REG_TO_MEM_32 = 0xd8;
		static constexpr int CONVERT_I64_TO_I16 = 0xd9;
		static constexpr int VM_MEMORY_MOVE = 0xdb;
		static constexpr int CONVERT_FLOAT64_TO_I32 = 0xdd;
		static constexpr int SQRT_FLOAT_64 = 0xde;
		static constexpr int CONTEXT_RESTORE = 0xe1;
		static constexpr int VM_MEM_REALLOCATE = 0xe2;
		static constexpr int MULTIPLY_INT_IMM = 0xe3;
		static constexpr int LEAVE = 0xe5;
		static constexpr int LOAD_MEM_BASE_STACK = 0xe7;
		static constexpr int LOAD_FROM_FRAME_POINTER = 0xe8;
		static constexpr int COMPARE_LESS_FLOAT_64 = 0xe9;
		static constexpr int JUMP = 0xeb;
		static constexpr int RETURN_FROM_TRAP = 0xec;
		static constexpr int COMPARE_LESS_FLOAT_32 = 0xed;
		static constexpr int VM_MEMORY_SET = 0xf2;
		static constexpr int COMPARE_GREATER_EQUAL_FLOAT_64 = 0xf3;
		static constexpr int JUMP_IF_EQUAL_IMM = 0xf5;
		static constexpr int BITWISE_OR = 0xf6;
		static constexpr int ADD_INT = 0xf7;
		static constexpr int LOAD_MEM_BASE_FRAME = 0xf8;
		static constexpr int SHIFT_RIGHT_UNSIGNED_IMM = 0xfa;
		static constexpr int COMPARE_EQUAL = 0xfd;
		static constexpr int BITWISE_AND = 0xfe;
		static constexpr uint32_t COMPAT_HASH = 2062552914;
		static uint64_t get_secure_hash() {
			uint64_t hash = 158;
			auto mix = [&](uint64_t op) {
				hash ^= op + 0x8e3779b9ULL + (hash << 6) + (hash >> 2);
			};
			mix(NEGATE_FLOAT_64);
			mix(JUMP_IF_GREATER_EQUAL_UNSIGNED);
			mix(PUSH);
			mix(LOAD_MEM_TO_REG_64);
			mix(COMPARE_LESS_EQUAL_FLOAT_64);
			mix(SHIFT_RIGHT_UNSIGNED);
			mix(CONVERT_FLOAT32_TO_I64);
			mix(COMPARE_GREATER_FLOAT_32);
			mix(RETURN);
			mix(JUMP_IF_NOT_EQUAL);
			mix(JUMP_IF_LESS_UNSIGNED);
			mix(ABS_FLOAT_64);
			mix(BITWISE_XOR_IMM);
			mix(CALL_NATIVE);
			mix(JUMP_IF_GREATER_INT);
			mix(COMPARE_NOT_EQUAL_FLOAT_32);
			mix(VM_MEM_ALLOCATE);
			mix(BITWISE_OR_IMM);
			mix(STORE_REG_TO_MEM_16);
			mix(RAISE_SOFTWARE_EXCEPTION);
			mix(BITWISE_XOR);
			mix(SUBTRACT_INT);
			mix(FMA_FLOAT_64);
			mix(NEGATE_FLOAT_32);
			mix(LOAD_SP);
			mix(MULTIPLY_FLOAT_64);
			mix(JUMP_IF_LESS_FLOAT_64);
			mix(ADD_FLOAT_32);
			mix(COMPARE_GREATER_EQUAL_UNSIGNED);
			mix(DIVIDE_INT_IMM);
			mix(JUMP_IF_NOT_EQUAL_FLOAT_64);
			mix(CONVERT_I8_TO_I64);
			mix(JUMP_IF_GREATER_EQUAL_INT);
			mix(COMPARE_LESS_INT);
			mix(HALT);
			mix(CONVERT_I16_TO_I64);
			mix(JUMP_IF_GREATER_FLOAT_64);
			mix(RETHROW);
			mix(ENTER);
			mix(CONVERT_FLOAT32_TO_I32);
			mix(CONVERT_FLOAT64_TO_I64);
			mix(CONVERT_I32_TO_FLOAT64);
			mix(DIVIDE_FLOAT_64);
			mix(RAISE_BREAKPOINT_TRAP);
			mix(COMPARE_NOT_EQUAL);
			mix(JUMP_IF_ZERO);
			mix(ADD_FLOAT_64);
			mix(CONVERT_I64_TO_FLOAT64);
			mix(MODULO_UNSIGNED_INT);
			mix(SHIFT_LEFT);
			mix(SHIFT_LEFT_IMM);
			mix(LOAD_MEM_TO_REG_8);
			mix(MULTIPLY_INT);
			mix(JUMP_IF_LESS_EQUAL_UNSIGNED);
			mix(LOAD_EFFECTIVE_ADDRESS);
			mix(LOAD_MEM_TO_REG_16);
			mix(DIVIDE_UNSIGNED_INT);
			mix(STORE_REG_TO_MEM_8);
			mix(MEMORY_FENCE);
			mix(ROUND_NEAREST_FLOAT_64);
			mix(BITWISE_AND_IMM);
			mix(SET_CONTROL_REGISTER_BITS);
			mix(MAX_FLOAT_64);
			mix(COMPARE_GREATER_EQUAL_INT);
			mix(CONVERT_FLOAT32_TO_FLOAT64);
			mix(ATOMIC_CAS);
			mix(CALL_INDIRECT);
			mix(SUBTRACT_INT_IMM);
			mix(CALL_ABSOLUTE_64);
			mix(FMSUB_FLOAT_64);
			mix(SQRT_FLOAT_32);
			mix(CONVERT_I64_TO_I32);
			mix(JUMP_IF_GREATER_UNSIGNED);
			mix(STORE_REG_TO_MEM_64);
			mix(LOAD_MEM_TO_REG_32);
			mix(ABS_FLOAT_32);
			mix(SHIFT_RIGHT);
			mix(SUBTRACT_FROM_STACK_POINTER);
			mix(ADD_TO_STACK_POINTER);
			mix(COMPARE_NOT_EQUAL_FLOAT_64);
			mix(READ_WRITE_CONTROL_REGISTER);
			mix(LOAD_FROM_STACK_POINTER);
			mix(COMPARE_LESS_EQUAL_UNSIGNED);
			mix(COMPARE_EQUAL_FLOAT_32);
			mix(MODULO_INT);
			mix(JUMP_IF_NON_ZERO);
			mix(ROUND_TRUNC_FLOAT_64);
			mix(LOAD_IMM_64_TO_REG);
			mix(THROW);
			mix(ROUND_FLOOR_FLOAT_64);
			mix(JUMP_IF_EQUAL_FLOAT_64);
			mix(CONVERT_I64_TO_FLOAT32);
			mix(SHIFT_RIGHT_IMM);
			mix(ADD_INT_IMM);
			mix(COMPARE_LESS_UNSIGNED);
			mix(CONVERT_FLOAT64_TO_FLOAT32);
			mix(JUMP_IF_LESS_EQUAL_FLOAT_64);
			mix(CONVERT_I64_TO_I8);
			mix(JUMP_IF_LESS_INT_IMM);
			mix(SUBTRACT_FLOAT_32);
			mix(JUMP_IF_GREATER_EQUAL_FLOAT_64);
			mix(DIVIDE_INT);
			mix(COMPARE_GREATER_UNSIGNED);
			mix(CONVERT_I32_TO_FLOAT32);
			mix(NO_OPERATION);
			mix(ROUND_CEIL_FLOAT_64);
			mix(COMPARE_GREATER_FLOAT_64);
			mix(ATOMIC_ADD);
			mix(DIVIDE_FLOAT_32);
			mix(LOAD_MEM_BASE);
			mix(COMPARE_LESS_EQUAL_INT);
			mix(COMPARE_LESS_EQUAL_FLOAT_32);
			mix(MULTIPLY_FLOAT_32);
			mix(POP);
			mix(COMPARE_GREATER_EQUAL_FLOAT_32);
			mix(CALL_RELATIVE_32);
			mix(SUBTRACT_FLOAT_64);
			mix(JUMP_IF_EQUAL);
			mix(STORE_TO_STACK_POINTER);
			mix(VM_MEM_FREE);
			mix(MODULO_INT_IMM);
			mix(CLEAR_CONTROL_REGISTER_BITS);
			mix(JUMP_IF_LESS_INT);
			mix(LOAD_FP);
			mix(COMPARE_EQUAL_FLOAT_64);
			mix(MOVE_BETWEEN_REG);
			mix(VM_MEMORY_COPY);
			mix(CONVERT_I32_TO_I64);
			mix(STORE_TO_FRAME_POINTER);
			mix(JUMP_IF_NOT_EQUAL_IMM);
			mix(JUMP_IF_LESS_EQUAL_INT);
			mix(JUMP_IF_GREATER_INT_IMM);
			mix(COMPARE_GREATER_INT);
			mix(MIN_FLOAT_64);
			mix(STORE_REG_TO_MEM_32);
			mix(CONVERT_I64_TO_I16);
			mix(VM_MEMORY_MOVE);
			mix(CONVERT_FLOAT64_TO_I32);
			mix(SQRT_FLOAT_64);
			mix(CONTEXT_RESTORE);
			mix(VM_MEM_REALLOCATE);
			mix(MULTIPLY_INT_IMM);
			mix(LEAVE);
			mix(LOAD_MEM_BASE_STACK);
			mix(LOAD_FROM_FRAME_POINTER);
			mix(COMPARE_LESS_FLOAT_64);
			mix(JUMP);
			mix(RETURN_FROM_TRAP);
			mix(COMPARE_LESS_FLOAT_32);
			mix(VM_MEMORY_SET);
			mix(COMPARE_GREATER_EQUAL_FLOAT_64);
			mix(JUMP_IF_EQUAL_IMM);
			mix(BITWISE_OR);
			mix(ADD_INT);
			mix(LOAD_MEM_BASE_FRAME);
			mix(SHIFT_RIGHT_UNSIGNED_IMM);
			mix(COMPARE_EQUAL);
			mix(BITWISE_AND);
			return hash;
		}
	};
	static constexpr uint8_t VM_PRIVATE_KEY[] = {
		0x30,
		0x81,
		0x92,
		0x02,
		0x00,
		0x30,
		0x13,
		0x06,
		0x07,
		0x2a,
		0x86,
		0x48,
		0xce,
		0x3d,
		0x02,
		0x01,
		0x06,
		0x08,
		0x2a,
		0x86,
		0x48,
		0xce,
		0x3d,
		0x03,
		0x01,
		0x07,
		0x04,
		0x79,
		0x30,
		0x77,
		0x02,
		0x01,
		0x01,
		0x04,
		0x20,
		0x54,
		0x2b,
		0xfe,
		0x7e,
		0x32,
		0xaa,
		0x22,
		0x9a,
		0xe7,
		0x74,
		0xfb,
		0x69,
		0xdc,
		0xb3,
		0x15,
		0x51,
		0x41,
		0x37,
		0xc8,
		0x0b,
		0xd2,
		0x43,
		0x2d,
		0xad,
		0xf7,
		0xf7,
		0x60,
		0xd2,
		0x7d,
		0x08,
		0x2d,
		0xcf,
		0xa0,
		0x0a,
		0x06,
		0x08,
		0x2a,
		0x86,
		0x48,
		0xce,
		0x3d,
		0x03,
		0x01,
		0x07,
		0xa1,
		0x44,
		0x03,
		0x42,
		0x00,
		0x04,
		0x14,
		0xd6,
		0xf2,
		0x06,
		0xc8,
		0xfd,
		0xe5,
		0x4e,
		0x15,
		0xac,
		0x92,
		0x78,
		0xb1,
		0x29,
		0xf1,
		0x52,
		0xcf,
		0xd8,
		0x9e,
		0x51,
		0x55,
		0x85,
		0x75,
		0x50,
		0x7b,
		0x5c,
		0x46,
		0x81,
		0x12,
		0x06,
		0xe4,
		0x80,
		0xa8,
		0x34,
		0x45,
		0x8c,
		0x7b,
		0xd7,
		0xb3,
		0x87,
		0x7c,
		0x39,
		0x90,
		0xd5,
		0xc4,
		0xc0,
		0x8b,
		0x6c,
		0x42,
		0x30,
		0x63,
		0x32,
		0x0c,
		0x81,
		0xe1,
		0x82,
		0xea,
		0x51,
		0x22,
		0xb3,
		0x15,
		0x87,
		0x5a,
		0xca
	};
	enum OperandType{
		REGISTER,
		IMMEDIATE8,
		IMMEDIATE16,
		IMMEDIATE32,
		IMMEDIATE64,
		NATIVE_ID,
		ABSOLUTE_ADDRESS,
		MODULE_INTERNAL_OFFSET,
		MEM_BASE_ID,
	};
	struct OpFormat{
		uint8_t count;
		uint8_t types[4];
		uint8_t sizes[4];
		uint8_t swapMask;
	};
	static constexpr OpFormat OP_FORMATS[256]={
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)NATIVE_ID,(uint8_t)ABSOLUTE_ADDRESS,(uint8_t)IMMEDIATE8,0},{8,8,1,0},3},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0,0},{1,2,0,0},2},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{4,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER},{1,1,1,1},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{1,{(uint8_t)ABSOLUTE_ADDRESS,0,0,0},{8,0,0,0},1},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)IMMEDIATE16,0,0,0},{2,0,0,0},1},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0,0},{1,4,0,0},2},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE8,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)REGISTER,0},{1,2,1,0},2},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{4,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER},{1,1,1,1},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)ABSOLUTE_ADDRESS,0,0,0},{8,0,0,0},1},
		{4,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER},{1,1,1,1},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)IMMEDIATE16,0,0,0},{2,0,0,0},1},
		{1,{(uint8_t)IMMEDIATE16,0,0,0},{2,0,0,0},1},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)REGISTER,0},{1,2,1,0},2},
		{2,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0,0},{1,2,0,0},2},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0,0},{1,4,0,0},2},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE64,0,0},{1,8,0,0},2},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)ABSOLUTE_ADDRESS,0},{1,1,8,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE8,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,2,4,0},6},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)MEM_BASE_ID,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{1,{(uint8_t)MODULE_INTERNAL_OFFSET,0,0,0},{4,0,0,0},1},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{2,{(uint8_t)IMMEDIATE16,(uint8_t)REGISTER,0,0},{2,1,0,0},1},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)REGISTER,0},{1,2,1,0},2},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)IMMEDIATE16,(uint8_t)REGISTER,0,0},{2,1,0,0},1},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,2,4,0},6},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,1,4,0},4},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,2,4,0},6},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)REGISTER,0,0},{1,1,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0},{1,1,2,0},4},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{2,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,0,0},{1,2,0,0},2},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{1,{(uint8_t)MODULE_INTERNAL_OFFSET,0,0,0},{4,0,0,0},1},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)IMMEDIATE16,(uint8_t)MODULE_INTERNAL_OFFSET,0},{1,2,4,0},6},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{1,{(uint8_t)REGISTER,0,0,0},{1,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)IMMEDIATE8,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{0,{0,0,0,0},{0,0,0,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{3,{(uint8_t)REGISTER,(uint8_t)REGISTER,(uint8_t)REGISTER,0},{1,1,1,0},0},
		{0,{0,0,0,0},{0,0,0,0},0}
	};
class InstructionFormat{
   public:
		static constexpr uint8_t MAX_OPERANDS=4;
		static const OpFormat& get(uint8_t op){ return OP_FORMATS[op]; }
		static uint8_t getOperandTypeSize(OperandType t){
			switch(t){
				case REGISTER:
					return 1;
				case IMMEDIATE8:
					return 1;
				case IMMEDIATE16:
					return 2;
				case IMMEDIATE32:
					return 4;
				case IMMEDIATE64:
					return 8;
				case NATIVE_ID:
					return 8;
				case ABSOLUTE_ADDRESS:
					return 8;
				case MODULE_INTERNAL_OFFSET:
					return 4;
				case MEM_BASE_ID:
					return 1;
			}
		}
	};
}

#ifndef HOTPOTVM_X_MACRO_JUMP_TABLE
#define HOTPOTVM_X_MACRO_JUMP_TABLE \
static const void* op_labels[256] = { \
    [0 ... 255] = &&L_UNKNOWN, \
	[0x2] = &&L_NEGATE_FLOAT_64,\
	[0x3] = &&L_JUMP_IF_GREATER_EQUAL_UNSIGNED,\
	[0x7] = &&L_PUSH,\
	[0xb] = &&L_LOAD_MEM_TO_REG_64,\
	[0xc] = &&L_COMPARE_LESS_EQUAL_FLOAT_64,\
	[0xe] = &&L_SHIFT_RIGHT_UNSIGNED,\
	[0xf] = &&L_CONVERT_FLOAT32_TO_I64,\
	[0x10] = &&L_COMPARE_GREATER_FLOAT_32,\
	[0x11] = &&L_RETURN,\
	[0x13] = &&L_JUMP_IF_NOT_EQUAL,\
	[0x16] = &&L_JUMP_IF_LESS_UNSIGNED,\
	[0x17] = &&L_ABS_FLOAT_64,\
	[0x19] = &&L_BITWISE_XOR_IMM,\
	[0x1a] = &&L_CALL_NATIVE,\
	[0x1b] = &&L_JUMP_IF_GREATER_INT,\
	[0x1c] = &&L_COMPARE_NOT_EQUAL_FLOAT_32,\
	[0x1d] = &&L_VM_MEM_ALLOCATE,\
	[0x1f] = &&L_BITWISE_OR_IMM,\
	[0x20] = &&L_STORE_REG_TO_MEM_16,\
	[0x23] = &&L_RAISE_SOFTWARE_EXCEPTION,\
	[0x25] = &&L_BITWISE_XOR,\
	[0x26] = &&L_SUBTRACT_INT,\
	[0x27] = &&L_FMA_FLOAT_64,\
	[0x29] = &&L_NEGATE_FLOAT_32,\
	[0x2b] = &&L_LOAD_SP,\
	[0x2e] = &&L_MULTIPLY_FLOAT_64,\
	[0x2f] = &&L_JUMP_IF_LESS_FLOAT_64,\
	[0x30] = &&L_ADD_FLOAT_32,\
	[0x32] = &&L_COMPARE_GREATER_EQUAL_UNSIGNED,\
	[0x34] = &&L_DIVIDE_INT_IMM,\
	[0x37] = &&L_JUMP_IF_NOT_EQUAL_FLOAT_64,\
	[0x38] = &&L_CONVERT_I8_TO_I64,\
	[0x39] = &&L_JUMP_IF_GREATER_EQUAL_INT,\
	[0x3a] = &&L_COMPARE_LESS_INT,\
	[0x3b] = &&L_HALT,\
	[0x3e] = &&L_CONVERT_I16_TO_I64,\
	[0x40] = &&L_JUMP_IF_GREATER_FLOAT_64,\
	[0x41] = &&L_RETHROW,\
	[0x43] = &&L_ENTER,\
	[0x44] = &&L_CONVERT_FLOAT32_TO_I32,\
	[0x45] = &&L_CONVERT_FLOAT64_TO_I64,\
	[0x46] = &&L_CONVERT_I32_TO_FLOAT64,\
	[0x47] = &&L_DIVIDE_FLOAT_64,\
	[0x48] = &&L_RAISE_BREAKPOINT_TRAP,\
	[0x49] = &&L_COMPARE_NOT_EQUAL,\
	[0x4a] = &&L_JUMP_IF_ZERO,\
	[0x4b] = &&L_ADD_FLOAT_64,\
	[0x4e] = &&L_CONVERT_I64_TO_FLOAT64,\
	[0x51] = &&L_MODULO_UNSIGNED_INT,\
	[0x52] = &&L_SHIFT_LEFT,\
	[0x53] = &&L_SHIFT_LEFT_IMM,\
	[0x55] = &&L_LOAD_MEM_TO_REG_8,\
	[0x57] = &&L_MULTIPLY_INT,\
	[0x58] = &&L_JUMP_IF_LESS_EQUAL_UNSIGNED,\
	[0x59] = &&L_LOAD_EFFECTIVE_ADDRESS,\
	[0x5b] = &&L_LOAD_MEM_TO_REG_16,\
	[0x5c] = &&L_DIVIDE_UNSIGNED_INT,\
	[0x5d] = &&L_STORE_REG_TO_MEM_8,\
	[0x60] = &&L_MEMORY_FENCE,\
	[0x62] = &&L_ROUND_NEAREST_FLOAT_64,\
	[0x63] = &&L_BITWISE_AND_IMM,\
	[0x64] = &&L_SET_CONTROL_REGISTER_BITS,\
	[0x66] = &&L_MAX_FLOAT_64,\
	[0x67] = &&L_COMPARE_GREATER_EQUAL_INT,\
	[0x69] = &&L_CONVERT_FLOAT32_TO_FLOAT64,\
	[0x6a] = &&L_ATOMIC_CAS,\
	[0x6b] = &&L_CALL_INDIRECT,\
	[0x6c] = &&L_SUBTRACT_INT_IMM,\
	[0x6f] = &&L_CALL_ABSOLUTE_64,\
	[0x70] = &&L_FMSUB_FLOAT_64,\
	[0x73] = &&L_SQRT_FLOAT_32,\
	[0x74] = &&L_CONVERT_I64_TO_I32,\
	[0x75] = &&L_JUMP_IF_GREATER_UNSIGNED,\
	[0x78] = &&L_STORE_REG_TO_MEM_64,\
	[0x79] = &&L_LOAD_MEM_TO_REG_32,\
	[0x7a] = &&L_ABS_FLOAT_32,\
	[0x7b] = &&L_SHIFT_RIGHT,\
	[0x7f] = &&L_SUBTRACT_FROM_STACK_POINTER,\
	[0x80] = &&L_ADD_TO_STACK_POINTER,\
	[0x81] = &&L_COMPARE_NOT_EQUAL_FLOAT_64,\
	[0x84] = &&L_READ_WRITE_CONTROL_REGISTER,\
	[0x85] = &&L_LOAD_FROM_STACK_POINTER,\
	[0x86] = &&L_COMPARE_LESS_EQUAL_UNSIGNED,\
	[0x88] = &&L_COMPARE_EQUAL_FLOAT_32,\
	[0x8a] = &&L_MODULO_INT,\
	[0x8c] = &&L_JUMP_IF_NON_ZERO,\
	[0x8d] = &&L_ROUND_TRUNC_FLOAT_64,\
	[0x8e] = &&L_LOAD_IMM_64_TO_REG,\
	[0x8f] = &&L_THROW,\
	[0x91] = &&L_ROUND_FLOOR_FLOAT_64,\
	[0x93] = &&L_JUMP_IF_EQUAL_FLOAT_64,\
	[0x94] = &&L_CONVERT_I64_TO_FLOAT32,\
	[0x95] = &&L_SHIFT_RIGHT_IMM,\
	[0x97] = &&L_ADD_INT_IMM,\
	[0x98] = &&L_COMPARE_LESS_UNSIGNED,\
	[0x9a] = &&L_CONVERT_FLOAT64_TO_FLOAT32,\
	[0x9e] = &&L_JUMP_IF_LESS_EQUAL_FLOAT_64,\
	[0xa0] = &&L_CONVERT_I64_TO_I8,\
	[0xa1] = &&L_JUMP_IF_LESS_INT_IMM,\
	[0xa2] = &&L_SUBTRACT_FLOAT_32,\
	[0xa6] = &&L_JUMP_IF_GREATER_EQUAL_FLOAT_64,\
	[0xa8] = &&L_DIVIDE_INT,\
	[0xab] = &&L_COMPARE_GREATER_UNSIGNED,\
	[0xac] = &&L_CONVERT_I32_TO_FLOAT32,\
	[0xad] = &&L_NO_OPERATION,\
	[0xaf] = &&L_ROUND_CEIL_FLOAT_64,\
	[0xb0] = &&L_COMPARE_GREATER_FLOAT_64,\
	[0xb4] = &&L_ATOMIC_ADD,\
	[0xb5] = &&L_DIVIDE_FLOAT_32,\
	[0xb7] = &&L_LOAD_MEM_BASE,\
	[0xb8] = &&L_COMPARE_LESS_EQUAL_INT,\
	[0xb9] = &&L_COMPARE_LESS_EQUAL_FLOAT_32,\
	[0xba] = &&L_MULTIPLY_FLOAT_32,\
	[0xbb] = &&L_POP,\
	[0xbe] = &&L_COMPARE_GREATER_EQUAL_FLOAT_32,\
	[0xbf] = &&L_CALL_RELATIVE_32,\
	[0xc0] = &&L_SUBTRACT_FLOAT_64,\
	[0xc1] = &&L_JUMP_IF_EQUAL,\
	[0xc2] = &&L_STORE_TO_STACK_POINTER,\
	[0xc4] = &&L_VM_MEM_FREE,\
	[0xc5] = &&L_MODULO_INT_IMM,\
	[0xc6] = &&L_CLEAR_CONTROL_REGISTER_BITS,\
	[0xc7] = &&L_JUMP_IF_LESS_INT,\
	[0xc9] = &&L_LOAD_FP,\
	[0xca] = &&L_COMPARE_EQUAL_FLOAT_64,\
	[0xcb] = &&L_MOVE_BETWEEN_REG,\
	[0xcc] = &&L_VM_MEMORY_COPY,\
	[0xcd] = &&L_CONVERT_I32_TO_I64,\
	[0xcf] = &&L_STORE_TO_FRAME_POINTER,\
	[0xd0] = &&L_JUMP_IF_NOT_EQUAL_IMM,\
	[0xd1] = &&L_JUMP_IF_LESS_EQUAL_INT,\
	[0xd2] = &&L_JUMP_IF_GREATER_INT_IMM,\
	[0xd4] = &&L_COMPARE_GREATER_INT,\
	[0xd7] = &&L_MIN_FLOAT_64,\
	[0xd8] = &&L_STORE_REG_TO_MEM_32,\
	[0xd9] = &&L_CONVERT_I64_TO_I16,\
	[0xdb] = &&L_VM_MEMORY_MOVE,\
	[0xdd] = &&L_CONVERT_FLOAT64_TO_I32,\
	[0xde] = &&L_SQRT_FLOAT_64,\
	[0xe1] = &&L_CONTEXT_RESTORE,\
	[0xe2] = &&L_VM_MEM_REALLOCATE,\
	[0xe3] = &&L_MULTIPLY_INT_IMM,\
	[0xe5] = &&L_LEAVE,\
	[0xe7] = &&L_LOAD_MEM_BASE_STACK,\
	[0xe8] = &&L_LOAD_FROM_FRAME_POINTER,\
	[0xe9] = &&L_COMPARE_LESS_FLOAT_64,\
	[0xeb] = &&L_JUMP,\
	[0xec] = &&L_RETURN_FROM_TRAP,\
	[0xed] = &&L_COMPARE_LESS_FLOAT_32,\
	[0xf2] = &&L_VM_MEMORY_SET,\
	[0xf3] = &&L_COMPARE_GREATER_EQUAL_FLOAT_64,\
	[0xf5] = &&L_JUMP_IF_EQUAL_IMM,\
	[0xf6] = &&L_BITWISE_OR,\
	[0xf7] = &&L_ADD_INT,\
	[0xf8] = &&L_LOAD_MEM_BASE_FRAME,\
	[0xfa] = &&L_SHIFT_RIGHT_UNSIGNED_IMM,\
	[0xfd] = &&L_COMPARE_EQUAL,\
	[0xfe] = &&L_BITWISE_AND\
};
#endif // HOTPOTVM_X_MACRO_JUMP_TABLE

#endif // _VM_INSTRUCTIONS_H_
