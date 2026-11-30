package yzrilyzr.hotpot;
/**
 * 操作数类型枚举
 */
public enum OperandType{
	/**
	 * 寄存器操作数 (0-63)
	 */
	REGISTER,
	/**
	 * 8位立即数
	 */
	IMMEDIATE8,
	/**
	 * 16位立即数
	 */
	IMMEDIATE16,
	/**
	 * 32位立即数
	 */
	IMMEDIATE32,
	/**
	 * 64位立即数
	 */
	IMMEDIATE64,
	/**
	 * 原生函数ID（64位）
	 */
	NATIVE_ID,
	/**
	 * 运行时绝对地址（64位）
	 */
	ABSOLUTE_ADDRESS,
	/**
	 * 模块内部偏移 32位
	 */
	MODULE_INTERNAL_OFFSET,
	/**
	 * 基址类型 8位
	 */
	MEM_BASE_ID;
	public static int getOperandSize(OperandType t){
		switch(t){
			case REGISTER:
			case IMMEDIATE8:
			case MEM_BASE_ID:
				return 1;
			case IMMEDIATE16:
				return 2;
			case IMMEDIATE32:
			case MODULE_INTERNAL_OFFSET:
				return 4;
			case IMMEDIATE64:
			case NATIVE_ID:
			case ABSOLUTE_ADDRESS:
				return 8;
			default:
				throw new RuntimeException();
		}
	}
}