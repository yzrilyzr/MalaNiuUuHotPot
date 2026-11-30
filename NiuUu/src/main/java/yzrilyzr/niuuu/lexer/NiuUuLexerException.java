package yzrilyzr.niuuu.lexer;
import yzrilyzr.ast.CharReader;

public class NiuUuLexerException extends RuntimeException{
	public final CharReader charReader;
	public NiuUuLexerException(CharReader charReader,String msg){
		super(msg);
		this.charReader=charReader;
	}
}
