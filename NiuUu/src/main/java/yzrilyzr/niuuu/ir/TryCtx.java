package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.parser.nodes.CodeBlock;

final class TryCtx{
	final CodeBlock finallyBlock;
	final boolean caught;
	TryCtx(CodeBlock finallyBlock,boolean caught){
		this.finallyBlock=finallyBlock;
		this.caught=caught;
	}
}
