package yzrilyzr.niuuu.parser.nodes;
import yzrilyzr.niuuu.parser.ToSourceConfig;

public class EmptyLine extends Trivia{
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return "\n";
	}
}
