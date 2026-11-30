package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模板参数约束检查（malabehavior「模板泛型」）。
 * <p>
 * 语法与语义：
 * <ul>
 *   <li>{@code fn test<T: SomeInterface>(val: T){}} —— T 必须实现 SomeInterface；</li>
 *   <li>{@code T: A &amp; B} —— 必须**同时**实现 A 与 B；</li>
 *   <li>{@code T: A | B} —— 至少实现其中一个（文档注明"较危险"，但仍是合法写法）；</li>
 *   <li>约束也可以是基本类型：{@code class C&lt;T: int | long&gt;}。</li>
 * </ul>
 * 约束是**宏式单态化**的编译期检查：只在真正拿到具体实参时（显式 `f&lt;int&gt;(...)`、
 * 调用点推导、模板类型物化）才有意义 —— 模板本体语义无法分析，所以不在声明处校验。
 */
public final class TemplateConstraints{
	private TemplateConstraints(){}
	/**
	 * 校验一组模板实参是否满足模板参数约束。
	 *
	 * @param table       符号表（按它解析类型、查接口实现关系）
	 * @param constraints 参数名 → OR 分支列表（每个分支是 AND 类型名列表）
	 * @param params      模板参数名（有序，与 args 一一对应）
	 * @param args        具体类型实参
	 * @param context     诊断用上下文（如 "fn test&lt;T&gt;" / "class Box&lt;T&gt;"）
	 * @return null 表示通过；否则返回错误消息（调用方决定抛异常还是记编译错误）
	 */
	public static String check(NiuUuSymbolTable table,
							   Map<String,List<List<String>>> constraints,
							   List<String> params,
							   List<String> args,
							   String context){
		if(constraints==null||constraints.isEmpty()||params==null||args==null) return null;
		for(Map.Entry<String,List<List<String>>> e: constraints.entrySet()){
			String paramName=e.getKey();
			int idx=params.indexOf(paramName);
			if(idx<0||idx>=args.size()) continue;
			String arg=args.get(idx);
			if(arg==null||arg.isEmpty()) continue;
			if(satisfiesAny(table,arg,e.getValue())) continue;
			return "模板实参 '"+arg+"' 不满足模板参数 '"+paramName+"' 的约束（要求 "
				   +describe(e.getValue())+"）"+(context!=null&&!context.isEmpty()?"："+context:"");
		}
		return null;
	}
	/**
	 * OR 分支：任一分支全部满足即可
	 */
	private static boolean satisfiesAny(NiuUuSymbolTable table,String arg,List<List<String>> groups){
		if(groups==null||groups.isEmpty()) return true;
		for(List<String> and: groups){
			if(satisfiesAll(table,arg,and)) return true;
		}
		return false;
	}
	private static boolean satisfiesAll(NiuUuSymbolTable table,String arg,List<String> and){
		if(and==null||and.isEmpty()) return true;
		for(String c: and){
			if(!satisfies(table,arg,c)) return false;
		}
		return true;
	}
	/**
	 * 单个约束：基本类型按名相等；类型/接口按"等于或实现了它"判断
	 */
	private static boolean satisfies(NiuUuSymbolTable table,String arg,String constraint){
		if(constraint==null||constraint.isEmpty()) return true;
		String a=CodeUtil.normalizeTypeName(arg);
		String c=CodeUtil.normalizeTypeName(constraint);
		if(a.equals(c)) return true;
		// 任何引用类型都实现 Object（隐式根接口）
		if(table.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME).equals(CodeUtil.stripGenerics(c))) return true;
		String base=CodeUtil.stripGenerics(a);
		// 基本类型约束（`T: int | long`）：只按名字相等（上面已判过）
		if(CodeUtil.isPrimitiveType(base)) return false;
		TypeSymbol ts=lookup(table,a);
		if(ts==null) ts=lookup(table,base);
		if(ts==null) return false;
		return implementsInterface(table,ts,CodeUtil.stripGenerics(c),new HashSet<>());
	}
	private static TypeSymbol lookup(NiuUuSymbolTable table,String name){
		if(name==null||name.isEmpty()) return null;
		TypeSymbol t=table.getType(name);
		if(t!=null) return t;
		return table.lookupTypeModuleUnique(CodeUtil.stripGenerics(name));
	}
	/**
	 * 沿继承/实现子句递归判断（接口名按去掉模板实参比较）
	 */
	private static boolean implementsInterface(NiuUuSymbolTable table,TypeSymbol ts,String iface,
											   Set<String> seen){
		if(ts==null||iface==null) return false;
		if(!seen.add(ts.name)) return false;
		for(String raw: ts.interfaces){
			if(raw==null) continue;
			String n=CodeUtil.stripGenerics(raw);
			if(iface.equals(CodeUtil.normalizeTypeName(n))) return true;
			TypeSymbol it=lookup(table,raw);
			if(implementsInterface(table,it,iface,seen)) return true;
		}
		return false;
	}
	private static String describe(List<List<String>> groups){
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<groups.size();i++){
			if(i>0) sb.append(" | ");
			List<String> and=groups.get(i);
			for(int j=0;j<and.size();j++){
				if(j>0) sb.append(" & ");
				sb.append(and.get(j));
			}
		}
		return sb.toString();
	}
}
