package yzrilyzr.niuuu.debug;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * NiuUu 调试文件读取器。
 * <p>
 * 文件格式（UTF-8，Tab 分隔，每行一条记录）：
 * <pre>
 * NIUUDBG1&lt;TAB&gt;module
 * F&lt;TAB&gt;startPc&lt;TAB&gt;endPc&lt;TAB&gt;mangled&lt;TAB&gt;display&lt;TAB&gt;source&lt;TAB&gt;line
 * L&lt;TAB&gt;pcOff&lt;TAB&gt;line&lt;TAB&gt;source
 * V&lt;TAB&gt;startPc&lt;TAB&gt;endPc&lt;TAB&gt;slotOffset&lt;TAB&gt;name&lt;TAB&gt;type&lt;TAB&gt;source&lt;TAB&gt;line
 * </pre>
 * pcOff 是模块内代码偏移，对应 VM 泄露日志里的 {@code @off}，不是绝对地址 {@code @pc}。
 */
public final class DebugInfo{
	public static final String MAGIC="NIUUDBG1";
	private final Map<String,ModuleInfo> modules=new LinkedHashMap<>();
	private final ArrayList<RuntimeSection> runtimeSections=new ArrayList<>();
	/**
	 * 加载一个目录（或单文件）里所有 .dbg。
	 */
	public static DebugInfo loadFromDirectory(File dir) throws IOException{
		return loadFromDirectory(dir,false);
	}
	/**
	 * recursive=true 时递归扫描子目录，适合从项目根目录一次加载全部模块。
	 */
	public static DebugInfo loadFromDirectory(File dir,boolean recursive) throws IOException{
		DebugInfo info=new DebugInfo();
		if(dir==null) return info;
		List<File> files=new ArrayList<>();
		collectDbg(dir,recursive,files);
		for(File f: files) info.load(f);
		return info;
	}
	private static void collectDbg(File f,boolean recursive,List<File> out){
		if(f==null||!f.exists()) return;
		if(f.isFile()){
			if(f.getName().endsWith(".dbg")) out.add(f);
			return;
		}
		File[] fs=f.listFiles();
		if(fs==null) return;
		List<File> sorted=new ArrayList<>();
		Collections.addAll(sorted,fs);
		sorted.sort(Comparator.comparing(File::getName));
		for(File child: sorted){
			if(recursive&&child.isDirectory()) collectDbg(child,true,out);
			else if(child.isFile()&&child.getName().endsWith(".dbg")) out.add(child);
		}
	}
	/**
	 * 从 VM 泄露日志的一行里解析 @mod / @off 并查源码。
	 */
	public static SourceInfo findFromLeakLine(String logLine,DebugInfo dbg){
		if(logLine==null||dbg==null) return null;
		String mod=valueAfter(logLine,"@mod=");
		String off=valueAfter(logLine,"@off=");
		if(mod==null||off==null) return null;
		Integer pc=parseIntAuto(off);
		return pc==null?null:dbg.findSourceByPC(mod,pc);
	}
	private static String valueAfter(String s,String key){
		int i=s.indexOf(key);
		if(i<0) return null;
		int start=i+key.length();
		int end=start;
		while(end<s.length()&&!Character.isWhitespace(s.charAt(end))&&s.charAt(end)!=',') end++;
		String v=s.substring(start,end).trim();
		return v.isEmpty()?null:v;
	}
	private static Integer parseIntAuto(String s){
		try{
			return Integer.decode(s);
		}catch(Exception e){
			return null;
		}
	}
	/**
	 * 核心接口：pc 是模块内偏移（对应泄露日志 @off）。
	 */
	public SourceInfo findSourceByPC(String module,int pc){
		if(module==null) return null;
		ModuleInfo mi=modules.get(module);
		if(mi==null) return null;
		LineEntry le=mi.lineAt(pc);
		FunctionInfo fn=mi.functionAt(pc);
		if(le==null){
			if(fn==null) return null;
			return new SourceInfo(module,fn.sourceName,fn.line,fn.displayName,fn.mangledName,pc);
		}
		return new SourceInfo(module,le.sourceName,le.line,fn==null?null:fn.displayName,fn==null?null:fn.mangledName,pc);
	}
	private static int parseInt(String s){
		try{return Integer.decode(s);}catch(Exception e){return -1;}
	}
	/**
	 * .dbg 字符串字段转义：反斜杠 / Tab / 换行。
	 */
	public static String escape(String s){
		if(s==null) return "";
		return s.replace("\\","\\\\").replace("\t","\\t").replace("\n","\\n").replace("\r","\\r");
	}
	private static String unescape(String s){
		if(s==null) return null;
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c!='\\'||i+1>=s.length()){
				sb.append(c);
				continue;
			}
			char n=s.charAt(++i);
			switch(n){
				case 't' -> sb.append('\t');
				case 'n' -> sb.append('\n');
				case 'r' -> sb.append('\r');
				case '\\' -> sb.append('\\');
				default -> {
					sb.append('\\');
					sb.append(n);
				}
			}
		}
		String v=sb.toString();
		return v.isEmpty()?null:v;
	}
	public void addRuntimeSection(String module,int codeBaseStart,int codeBaseEnd){
		runtimeSections.add(new RuntimeSection(module,codeBaseStart,codeBaseEnd));
	}
	/**
	 * 读一份 .dbg。
	 */
	public void load(File file) throws IOException{
		if(file==null||!file.isFile()) return;
		ModuleInfo cur=null;
		try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream(file),StandardCharsets.UTF_8))){
			String line;
			while((line=r.readLine())!=null){
				if(line.isEmpty()) continue;
				String[] p=line.split("\t",-1);
				if(MAGIC.equals(p[0])){
					String name=p.length>1?unescape(p[1]):file.getName();
					cur=modules.computeIfAbsent(name,ModuleInfo::new);
					continue;
				}
				if(cur==null) continue;
				if("F".equals(p[0])&&p.length>=7){
					cur.functions.add(
							new FunctionInfo(cur.name,parseInt(p[1]),parseInt(p[2]),unescape(p[3]),unescape(p[4]),unescape(p[5]),parseInt(p[6])));
				}
				else if("L".equals(p[0])&&p.length>=4){
					cur.lines.add(new LineEntry(parseInt(p[1]),parseInt(p[2]),unescape(p[3])));
				}
				else if("V".equals(p[0])&&p.length>=8){
					cur.locals.add(new LocalInfo(cur.name,parseInt(p[1]),parseInt(p[2]),parseInt(p[3]),unescape(p[4]),unescape(p[5]),unescape(p[6]),
												 parseInt(p[7])));
				}
			}
		}
		for(ModuleInfo mi: modules.values()){
			mi.lines.sort(Comparator.comparingInt(a->a.pc));
			mi.functions.sort(Comparator.comparingInt(a->a.startPc));
			mi.locals.sort(Comparator.comparingInt((LocalInfo a)->a.startPc).thenComparingInt(a->a.slotOffset));
		}
	}
	public List<String> moduleNames(){return new ArrayList<>(modules.keySet());}
	/**
	 * 与 findSourceByPC 等价，面向泄露日志 @off 的命名。
	 */
	public SourceInfo findSourceByOffset(String module,int off){return findSourceByPC(module,off);}
	public FunctionInfo findFunctionByPC(String module,int pc){
		ModuleInfo mi=module==null?null:modules.get(module);
		return mi==null?null:mi.functionAt(pc);
	}
	/**
	 * 当前 PC 可见的栈帧局部变量（尽力而为，函数级作用域）。
	 */
	public List<LocalInfo> findLocalsByPC(String module,int pc){
		List<LocalInfo> out=new ArrayList<>();
		ModuleInfo mi=module==null?null:modules.get(module);
		if(mi==null) return out;
		for(LocalInfo l: mi.locals) if(l.contains(pc)) out.add(l);
		return out;
	}
	public SourceInfo findSourceByRuntimeAbsPC(int pc){
		String moduleName=null;
		int runtimeCodebase=-1;
		for(RuntimeSection s: runtimeSections){
			if(pc>=s.codeBaseStart&&pc<s.codeBaseEnd){
				moduleName=s.module;
				runtimeCodebase=s.codeBaseStart;
			}
		}
		if(moduleName==null||runtimeCodebase==-1) return null;
		return findSourceByAbsolutePC(moduleName,pc,runtimeCodebase);
	}
	/**
	 * 若手里是绝对地址与模块 code base，先相减再查。
	 */
	public SourceInfo findSourceByAbsolutePC(String module,long absolutePc,long codeBase){
		return findSourceByPC(module,(int)(absolutePc-codeBase));
	}
	/**
	 * 函数映射表：pc ∈ [startPc,endPc)。
	 */
	public static final class FunctionInfo{
		public final String module;
		public final int startPc;
		public final int endPc;
		public final String mangledName;
		public final String displayName;
		public final String sourceName;
		public final int line;
		public FunctionInfo(String module,int startPc,int endPc,String mangledName,String displayName,String sourceName,int line){
			this.module=module;
			this.startPc=startPc;
			this.endPc=endPc;
			this.mangledName=mangledName;
			this.displayName=displayName;
			this.sourceName=sourceName;
			this.line=line;
		}
		public boolean contains(int pc){return pc>=startPc&&pc<endPc;}
		@Override
		public String toString(){
			return stackFrame()+"  [0x"+Integer.toHexString(startPc)+"..0x"+Integer.toHexString(endPc)+") "+mangledName+"]";
		}
		public String stackFrame(){
			String fn=displayName!=null?displayName:mangledName;
			if(fn==null) fn="<unknown>";
			String src=sourceName!=null?sourceName:"<unknown>";
			if(!"<unknown>".equals(src)&&!src.endsWith(".mala")) src=src+".mala";
			return fn+"("+src+":"+line+")";
		}
	}
	/**
	 * 局部变量表：pc ∈ [startPc,endPc)，slotOffset 是栈帧内字节偏移。
	 */
	public static final class LocalInfo{
		public final String module;
		public final int startPc;
		public final int endPc;
		public final int slotOffset;
		public final String name;
		public final String typeName;
		public final String sourceName;
		public final int line;
		public LocalInfo(String module,int startPc,int endPc,int slotOffset,String name,String typeName,String sourceName,int line){
			this.module=module;
			this.startPc=startPc;
			this.endPc=endPc;
			this.slotOffset=slotOffset;
			this.name=name;
			this.typeName=typeName;
			this.sourceName=sourceName;
			this.line=line;
		}
		public boolean contains(int pc){return pc>=startPc&&pc<endPc;}
		@Override
		public String toString(){
			return name+":"+typeName+" @slot+"+slotOffset+"  [0x"+Integer.toHexString(startPc)+"..0x"+Integer.toHexString(endPc)+")";
		}
	}
	private static final class LineEntry{
		final int pc;
		final int line;
		final String sourceName;
		LineEntry(int pc,int line,String sourceName){
			this.pc=pc;
			this.line=line;
			this.sourceName=sourceName;
		}
	}
	private static final class ModuleInfo{
		final String name;
		final List<LineEntry> lines=new ArrayList<>();
		final List<FunctionInfo> functions=new ArrayList<>();
		final List<LocalInfo> locals=new ArrayList<>();
		ModuleInfo(String name){this.name=name;}
		LineEntry lineAt(int pc){
			int lo=0, hi=lines.size()-1, ans=-1;
			while(lo<=hi){
				int mid=(lo+hi) >>> 1;
				if(lines.get(mid).pc<=pc){
					ans=mid;
					lo=mid+1;
				}
				else hi=mid-1;
			}
			return ans<0?null:lines.get(ans);
		}
		FunctionInfo functionAt(int pc){
			int lo=0, hi=functions.size()-1, ans=-1;
			while(lo<=hi){
				int mid=(lo+hi) >>> 1;
				if(functions.get(mid).startPc<=pc){
					ans=mid;
					lo=mid+1;
				}
				else hi=mid-1;
			}
			if(ans<0) return null;
			FunctionInfo f=functions.get(ans);
			return f.contains(pc)?f:null;
		}
	}
	private static class RuntimeSection{
		private final String module;
		private final int codeBaseStart;
		private final int codeBaseEnd;
		public RuntimeSection(String module,int codeBaseStart,int codeBaseEnd){
			this.module=module;
			this.codeBaseStart=codeBaseStart;
			this.codeBaseEnd=codeBaseEnd;
		}
	}
}
