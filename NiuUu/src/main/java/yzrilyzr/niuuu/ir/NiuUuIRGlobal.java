package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.parser.ASTNode;

public class NiuUuIRGlobal{
	public boolean isConst;
	public String label;
	public ASTNode initializer;
	@Override
	public String toString(){
		return "global{label="+label+",isConst="+isConst+",initializer="+(initializer!=null?initializer.getType():"null")+"}";
	}
}
