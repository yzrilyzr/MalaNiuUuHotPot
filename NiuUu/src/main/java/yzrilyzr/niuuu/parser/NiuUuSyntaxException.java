package yzrilyzr.niuuu.parser;
import yzrilyzr.ast.Token;
import yzrilyzr.ast.TokenReader;

public class NiuUuSyntaxException extends RuntimeException{
	public final TokenReader tokens;
	public final Token token;
	public NiuUuSyntaxException(TokenReader tokens,Token token,String msg){
		super(msg);
		this.tokens=tokens;
		this.token=token;
	}
}
