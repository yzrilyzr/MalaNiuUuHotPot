package yzrilyzr.niuuu;
import yzrilyzr.niuuu.parser.nodes.FunctionDecl;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.*;

import static yzrilyzr.mala.CodeUtil.normalizeTypeName;

/**
 * 接口槽位表（B.16）——把每个接口的方法映射到 <b>全局统一</b> 的 VTable 槽位。
 * <p>
 * 分配规则：所有接口按类型名排序，依次分配连续的一段槽位；
 * 一个接口的槽位顺序 = 先父接口（按声明顺序、深度优先、按签名去重），再本接口自己的方法。
 * <p>
 * 因为分配只依赖符号表（全项目编译），链接器（生成 VTable）与 IR 生成器（生成调用点）
 * 各算一遍结果必然一致。任何类的 VTable 都按这套全局槽号填写，于是接口调用点变成
 * 常量槽号：{@code vt = [meta+40]; fn = [vt + 8 + 槽号*8]; calli fn}
 * —— 无循环、无 type_id 比较链，O(1) 分派。
 * <p>
 * 多个接口签名冲突（同名同参数个数）按规范"合并看做一个方法"：这里每个接口各占自己的槽位，
 * 但同一个实现函数会被填进多个槽，语义一致。
 */
public final class InterfaceSlotTable{
	private final NiuUuSymbolTable symbolTable;
	/**
	 * 接口名 → 全局槽位基址
	 */
	private final Map<String,Integer> bases=new LinkedHashMap<>();
	/**
	 * 接口名 → 有序签名列表（签名 = 方法名 + "/" + 参数个数）
	 */
	private final Map<String,List<String>> slots=new LinkedHashMap<>();
	public InterfaceSlotTable(NiuUuSymbolTable symbolTable){
		this.symbolTable=symbolTable;
		// 1) 继承依赖模块的槽位表：跨模块虚调用（依赖代码分派本模块对象）槽号必须一致，
		//    否则依赖用它的槽号读本模块 VTable 会错位（如 Array<String>.toString 被
		//    std.String.valueOf 分派：std 槽 17 vs 本模块槽 24 → 静默跳错/崩）。
		Map<String,Integer> extBases=symbolTable.externalInterfaceBases();
		Map<String,List<String>> extSlots=symbolTable.externalInterfaceSlots();
		int nextBase=0;
		for(java.util.Map.Entry<String,Integer> e: extBases.entrySet()){
			bases.put(e.getKey(),e.getValue());
			List<String> sigs=extSlots.get(e.getKey());
			if(sigs!=null){
				slots.put(e.getKey(),new ArrayList<>(sigs));
				int end=e.getValue()+sigs.size();
				if(end>nextBase) nextBase=end;
			}
		}
		// 2) 本模块自己的接口（不在继承表里的）：按类型名排序，从依赖之后连续分配。
		List<TypeSymbol> ifaces=new ArrayList<>();
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t==null||!t.isInterface) continue;
			// 泛型接口**也要占槽位**：槽签名只有"方法名 + 参数个数"，与模板参数无关，
			// 所以 `interface Map<K, V>{}` 可以被 `class HashMap<K, V>:Map<K, V>` 正常实现。
			// 以前这里直接跳过泛型接口，导致继承 `Map<K, V>` 的类找不到槽位基址
			// → base 兜底成 0 → 静默填槽 0（本轮 26 改成显式报错）。
			if(bases.containsKey(t.name)) continue;   // 已继承（依赖导出）
			ifaces.add(t);
		}
		ifaces.sort(Comparator.comparing(t->t.name));
		int base=nextBase;
		for(TypeSymbol t: ifaces){
			List<String> sigs=flatten(t,new LinkedHashSet<>(),new HashSet<>());
			slots.put(t.name,sigs);
			bases.put(t.name,base);
			base+=sigs.size();
		}
	}
	/**
	 * 签名：方法名 + "/" + 参数个数 + ":" + 归一化形参类型（用 ';' 分隔）。
	 * <p>
	 * 早期只用 name/argCount，导致 `OutputStream.write(int)` 与 `write(byte[])` 共用一个槽；
	 * VTable 只能填其中一份实现，另一路虚调用跳错函数（write(65) 跳进 write(byte[])）。
	 * 现在槽签名带形参类型，同名同参个数的重载各占独立槽。
	 */
	public static String signature(String methodName,List<String> argTypes){
		int n=argTypes==null?0:argTypes.size();
		StringBuilder sb=new StringBuilder(methodName).append('/').append(n);
		if(n>0){
			sb.append(':');
			for(int i=0;i<n;i++) sb.append(norm(argTypes.get(i))).append(';');
		}
		return sb.toString();
	}
	private static String norm(String t){
		return t==null?"null":normalizeTypeName(t);
	}
	/**
	 * 类型名是否引用类型（数组/泛型容器/普通大写开头的类名）；基本值是小写名。
	 */
	private static boolean isReferenceTypeName(String t){
		if(t==null||t.isEmpty()||"null".equals(t)) return false;
		if(t.endsWith("[]")||t.endsWith("*")||t.endsWith("&")||t.indexOf('<')>=0) return true;
		char c=t.charAt(0);
		return Character.isUpperCase(c);   // String / Array / ArrayList 等类名首字母大写
	}
	private static boolean looksTemplateType(String t){
		if(t==null||t.isEmpty()) return false;
		return java.util.regex.Pattern.compile("\\b[A-Z]\\b").matcher(t).find();
	}
	/**
	 * from（实参类型）是否可赋给 to（声明形参类型）：同型或沿 interfaces 继承链是 to 的后代。
	 */
	private boolean isAssignableType(String from,String to){
		if(from==null||to==null) return false;
		String f=stripGenerics(normExpanded(from)), t=stripGenerics(normExpanded(to));
		if(f.equals(t)) return true;
		// 函数指针统一表示（malabehavior）：闭包 struct（__Closure_*）是函数指针值，
		// 可赋给函数指针 typealias 形参（展开含 `->`）。
		if(f.startsWith("__Closure_")&&t.contains("->")) return true;
		return isSubtypeOf(f,t,new HashSet<>());
	}
	private boolean isSubtypeOf(String typeName,String target,Set<String> seen){
		if(typeName==null||!seen.add(typeName)) return false;
		TypeSymbol ts=symbolTable.getType(typeName);
		if(ts==null) return false;
		for(String iface: ts.interfaces){
			String base=stripGenerics(iface);
			if(base.equals(target)||isSubtypeOf(base,target,seen)) return true;
		}
		return false;
	}
	/**
	 * 归一化并展开 typealias：Rect（=RectStruct&lt;int&gt;）与 RectStruct&lt;int32&gt; 视为同类型。
	 */
	private String normExpanded(String t){
		if(t==null) return "null";
		String n=normalizeTypeName(t);
		// typealias（如 Rect=RectStruct<int>）：取 aliasTarget 展开。
		TypeSymbol raw=symbolTable.getTypeRaw(n);
		if(raw!=null&&raw.aliasTarget!=null&&!raw.aliasTarget.isEmpty())
			return normalizeTypeName(raw.aliasTarget);
		return n;
	}
	/**
	 * 接口（含父接口）的方法列表：父接口在前、深度优先、按签名去重
	 * <p>
	 * 顶层可见性：`t.interfaces` 里存的是源码名，非 public 父接口只在其声明文件可见。
	 * 解析父接口必须按 **t 的声明位置** 切上下文（{@code enterDeclaration}），否则在别的
	 * 源文件里算这张表时父接口解析失败 → 该接口少算几个槽位 → 后续所有接口的槽基址整体
	 * 前移，IR 调用点与链接器填的 VTable 槽号对不上（虚调用静默返回 0）。
	 */
	private List<String> flatten(TypeSymbol t,Set<String> ordered,Set<String> visited){
		if(t==null) return new ArrayList<>(ordered);
		String savedSource=symbolTable.currentSource;
		symbolTable.enterDeclaration(t.declaration);
		try{
			if(!visited.add(t.runtimeName())) return new ArrayList<>(ordered);
			for(String parent: t.interfaces){
				String p=stripGenerics(parent);
				if(p==null||p.isEmpty()) continue;
				flatten(symbolTable.getType(p),ordered,visited);
			}
			for(FunctionSymbol m: t.methods.values()){
				if(m==null||m.originalName==null) continue;
				ordered.add(signature(m.originalName,m.argTypes()));
			}
		}finally{
			symbolTable.currentSource=savedSource;
		}
		return new ArrayList<>(ordered);
	}
	/**
	 * 接口方法在全局 VTable 中的槽位索引；-1 = 该接口没有这个方法
	 */
	public int slotIndexOf(String ifaceName,String methodName,List<String> argTypes){
		String decl=declaringInterface(ifaceName,methodName,argTypes,new HashSet<>());
		if(decl==null) return -1;
		String n=stripGenerics(decl);
		List<String> list=slots.get(n);
		if(list==null) return -1;
		int idx=-1;
		for(int i=0;i<list.size();i++){
			if(signatureMatches(list.get(i),methodName,argTypes)){
				idx=i;
				break;
			}
		}
		if(idx<0) return -1;
		return base(n)+idx;
	}
	private boolean signatureMatches(String sig,String methodName,List<String> argTypes){
		String[] p=splitSignature(sig);
		if(p.length<2||!methodName.equals(p[0])) return false;
		if(parseCount(p[1])!=(argTypes==null?0:argTypes.size())) return false;
		for(int i=0;i<(argTypes==null?0:argTypes.size());i++){
			String declared=p.length>i+2?p[i+2]:"";
			String a=normExpanded(declared), b=normExpanded(argTypes.get(i));
			if(a.equals(b)) continue;
			// 实参是声明类型的子接口/子类（协变）：IView 实现 DrawableCallback →
			// setCallback(IView) 可匹配槽 setCallback(DrawableCallback)。
			if(isAssignableType(b,a)) continue;
			// null 实参可传给任意引用类型（class/interface/数组/泛型容器），
			// 但不能传给基本值类型。f(x, null) 调 f(int, T[]) 应能匹配槽位。
			if("null".equals(b)&&isReferenceTypeName(a)) continue;
			if("null".equals(a)&&isReferenceTypeName(b)) continue;
			if(looksTemplateType(a)||looksTemplateType(b)) continue;
			return false;
		}
		return true;
	}
	/**
	 * 方法签名实际声明在哪个接口（含父接口递归）；找不到返回 null。
	 */
	private String declaringInterface(String ifaceName,String methodName,List<String> argTypes,
									  Set<String> visited){
		String n=stripGenerics(ifaceName);
		if(n==null||!visited.add(n)) return null;
		TypeSymbol t=symbolTable.getType(n);
		if(t==null) return null;
		for(FunctionSymbol m: t.methods.values()){
			if(m!=null&&methodName.equals(m.originalName)&&sameArgTypes(m,argTypes)) return n;
		}
		for(String parent: t.interfaces){
			String d=declaringInterface(parent,methodName,argTypes,visited);
			if(d!=null) return d;
		}
		return null;
	}
	private boolean sameArgTypes(FunctionSymbol m,List<String> argTypes){
		if(m==null||argTypes==null||m.params.size()!=argTypes.size()) return false;
		for(int i=0;i<argTypes.size();i++){
			String a=m.params.get(i).typeName;
			String na=normExpanded(a), nb=normExpanded(argTypes.get(i));
			if(na.equals(nb)) continue;
			if(isAssignableType(nb,na)) continue;
			if("null".equals(nb)&&isReferenceTypeName(na)) continue;
			if("null".equals(na)&&isReferenceTypeName(nb)) continue;
			if(looksTemplateType(na)||looksTemplateType(nb)) continue;
			return false;
		}
		return true;
	}
	/**
	 * 仅知参数个数时的槽位查询（C-182：fail-closed）。
	 * 以前"取第一个同名同 argc 的槽"，同名同参个数的不同类型重载会被静默绑错。
	 * 现在要求唯一候选；无法区分时抛错，要求调用方提供参数类型。
	 */
	public int slotIndexOf(String ifaceName,String methodName,int argCount){
		String n=stripGenerics(ifaceName);
		List<String> list=n==null?null:slots.get(n);
		if(list==null) return -1;
		int found=-1;
		for(int i=0;i<list.size();i++){
			String[] p=splitSignature(list.get(i));
			if(p.length>=2&&methodName.equals(p[0])&&parseCount(p[1])==argCount){
				if(found>=0){
					throw new RuntimeException("[接口槽] 接口 "+ifaceName+" 的 "
											   +methodName+"/"+argCount+" 有多个重载，调用点缺少参数类型，"
											   +"无法确定槽位（禁止取第一个兜底）");
				}
				found=base(n)+i;
			}
		}
		return found;
	}
	/**
	 * 剥掉类型名尾部的模板实参：`Map<K, V>` → `Map`；没有实参时原样返回。
	 */
	static String stripGenerics(String typeName){
		if(typeName==null) return null;
		int lt=typeName.indexOf('<');
		if(lt<0) return typeName.trim();
		return typeName.substring(0,lt).trim();
	}
	/**
	 * 拆签名 "name/count:t1;t2" → [name, count, t1, t2]；旧格式 "name/count" 只返回前两项。
	 */
	public static String[] splitSignature(String sig){
		int slash=sig.lastIndexOf('/');
		if(slash<0) return new String[]{sig,"0"};
		String name=sig.substring(0,slash);
		String rest=sig.substring(slash+1);
		int colon=rest.indexOf(':');
		if(colon<0) return new String[]{name,rest};
		String count=rest.substring(0,colon);
		String types=rest.substring(colon+1);
		List<String> out=new ArrayList<>();
		out.add(name);
		out.add(count);
		if(!types.isEmpty()){
			for(String t: types.split(";",-1)) if(!t.isEmpty()) out.add(t);
		}
		return out.toArray(new String[0]);
	}
	private static int parseCount(String s){
		try{return Integer.parseInt(s);}catch(Exception e){return -1;}
	}
	/**
	 * 接口名 → 全局槽位基址
	 */
	public int base(String ifaceName){
		String n=stripGenerics(ifaceName);
		Integer b=bases.get(n);
		if(b==null){
			// 以前 getOrDefault(...,0)：接口没登记槽位基址时**静默按 0**，
			// 于是"继承了一个没被支持的接口"会变成"调用被分派到全局槽 0 的方法"。
			throw new RuntimeException("[Linker] 接口 `"+ifaceName+"` 没有槽位基址"
									   +"（继承/实现的接口必须先声明；泛型接口按接口名登记）");
		}
		return b;
	}
	/**
	 * 全部接口（排序后的名字）
	 */
	public List<String> interfaceNames(){
		return new ArrayList<>(slots.keySet());
	}
	/**
	 * 该接口（含父接口）有序签名列表；未登记的空列表
	 */
	public List<String> signatures(String ifaceName){
		List<String> list=slots.get(stripGenerics(ifaceName));
		return list==null?new ArrayList<>():new ArrayList<>(list);
	}
	/**
	 * 类（或接口）实现/继承的全部接口（含传递父接口），按声明顺序、深度优先、去重。
	 */
	public LinkedHashSet<String> implementedInterfaces(TypeSymbol t){
		LinkedHashSet<String> out=new LinkedHashSet<>();
		collectInterfaces(t,out,new HashSet<>());
		return out;
	}
	private void collectInterfaces(TypeSymbol t,LinkedHashSet<String> out,Set<String> visited){
		if(t==null||!visited.add(t.name)) return;
		// 顶层可见性：`t.interfaces` 里存的是源码里的名字，非 public 接口只在其声明文件可见
		// —— 按 t 的声明位置切上下文，否则在别的文件生成 IR 时同名/私有接口会解析失败
		String savedSource=symbolTable.currentSource;
		symbolTable.enterDeclaration(t.declaration);
		try{
			for(String raw: t.interfaces){
				// 继承子句允许写模板实参（`Map<K, V>` / `Iterator<E>`，本轮 26 放行），
				// 但槽表是按**接口名**建的 → 必须先剥掉实参。
				// 不剥的话 `symbolTable.getType("Map<K, V>")` 是 null、`base()` 兜底成 0，
				// 于是"继承泛型接口"这条路**静默变成槽位 0**。这里改成显式报错，不静默降级。
				String i=stripGenerics(raw);
				if(i==null||i.isEmpty()) continue;
				TypeSymbol it=symbolTable.getType(i);
				if(it==null){
					// 跨文件继承同模块的非 public 接口（std：Range: Iterable、
					// ArrayList: List）—— 顶层可见性按文件隔离解析不到，用
					// 「模块内唯一同名」兜底；仍有歧义才报错
					it=symbolTable.lookupTypeModuleUnique(i);
				}
				if(it==null){
					throw new RuntimeException("[Linker] 继承/实现的接口 `"+raw+"`（解析为 `"+i
											   +"`）在符号表里不存在：泛型接口继承目前只支持"
											   +"「接口名 + 模板实参」形式，且接口本身必须已声明");
				}
				if(!it.isInterface){
					// malabehavior「类不允许继承类，可以实现多个接口」：继承/实现子句的目标
					// 必须是接口。静默接受会把它当接口处理（槽位 0 兜底），显式编译错误。
					throw new RuntimeException("[Linker] 类型 `"+t.name+"` 的继承/实现子句 `"+raw
											   +"` 的目标 `"+i+"` 是类，不是接口：语言不支持类继承"
											   +"（malabehavior：类不允许继承类、可以实现多个接口），"
											   +"请改用组合或实现接口");
				}
				out.add(i);
				collectInterfaces(it,out,visited);
			}
		}finally{
			symbolTable.currentSource=savedSource;
		}
	}
	/**
	 * 接口里该方法的默认实现（带非空方法体的 virtual，A1.12）；没有则 null。
	 */
	public FunctionSymbol defaultImpl(String ifaceName,String methodName,List<String> argTypes){
		return defaultImpl(ifaceName,methodName,argTypes,new HashSet<>());
	}
	private FunctionSymbol defaultImpl(String ifaceName,String methodName,List<String> argTypes,
									   Set<String> visited){
		ifaceName=stripGenerics(ifaceName);
		if(ifaceName==null||!visited.add(ifaceName)) return null;
		TypeSymbol t=symbolTable.getType(ifaceName);
		if(t==null) return null;
		boolean anyTypes=argTypes!=null&&!argTypes.isEmpty()&&"?".equals(argTypes.get(0));
		for(FunctionSymbol m: t.methods.values()){
			boolean match=anyTypes?m.params.size()==argTypes.size():sameArgTypes(m,argTypes);
			if(methodName.equals(m.originalName)&&match){
				if(m.declaration instanceof FunctionDecl fd&&fd.code!=null
				   &&!fd.code.nodes.isEmpty()){
					return m;
				}
				return null;
			}
		}
		for(String parent: t.interfaces){
			FunctionSymbol d=defaultImpl(parent,methodName,argTypes,visited);
			if(d!=null) return d;
		}
		return null;
	}
}
