package yzrilyzr.niuuu.parser.nodes;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public abstract class Trivia implements java.io.Serializable{
	public transient Token srcToken;
	public final void setSourceIndex(Token token){
		this.srcToken=token;
	}
	public abstract String toSource(ToSourceConfig cfg,int depth);
}
