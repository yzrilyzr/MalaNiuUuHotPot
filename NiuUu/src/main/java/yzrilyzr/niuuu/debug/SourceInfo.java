package yzrilyzr.niuuu.debug;
/**
 * VM PC 反查到的源码位置。line 为 1-based，-1 表示未知。
 */
public final class SourceInfo{
	public final String module;
	public final String sourceName;
	public final int line;
	public final String functionDisplayName;
	public final String functionName;
	/**
	 * 模块内 PC 偏移（泄露日志 @off）。
	 */
	public final int pcOff;
	public SourceInfo(String module,String sourceName,int line,
					  String functionDisplayName,String functionName,int pcOff){
		this.module=module;
		this.sourceName=sourceName;
		this.line=line;
		this.functionDisplayName=functionDisplayName;
		this.functionName=functionName;
		this.pcOff=pcOff;
	}
	@Override
	public String toString(){
		return stackFrame()+"  ["+(module==null?"?":module)+" pcOff=0x"
			   +Integer.toHexString(pcOff)+"]";
	}
	public String stackFrame(){
		String fn=functionDisplayName!=null?functionDisplayName:functionName;
		if(fn==null) fn="<unknown>";
		String src=sourceName!=null?sourceName:"<unknown>";
		if(!"<unknown>".equals(src)&&!src.endsWith(".mala")) src=src+".mala";
		return fn+"("+src+":"+line+")";
	}
}
