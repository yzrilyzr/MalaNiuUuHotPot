package yzrilyzr.niuuu.semantic;
/**
 * 语义分析错误。所有 Sx 阶段共用。
 */
public class SemanticException extends RuntimeException{
	public SemanticException(String message){
		super(message);
	}
}