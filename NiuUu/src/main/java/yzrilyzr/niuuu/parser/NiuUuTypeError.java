package yzrilyzr.niuuu.parser;
/**
 * AST lowering 阶段发现的**类型错误**（非语法错误）。
 * 用于在编译驱动里把这类错误与真正的解析/语法错误区分开，给出准确的报错前缀。
 */
public class NiuUuTypeError extends RuntimeException{
	public NiuUuTypeError(String message){super(message);}
}
