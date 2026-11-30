package yzrilyzr.niuuu.symbol;
// ============================================================
// 参数
// ============================================================
public class ParamSymbol extends Symbol{
	public final String typeName;
	public final boolean hasDefault;
	public boolean isVarArg;
	public ParamSymbol(String name,String typeName,boolean hasDefault){
		super(name,"param");
		this.typeName=typeName;
		this.hasDefault=hasDefault;
	}
}
