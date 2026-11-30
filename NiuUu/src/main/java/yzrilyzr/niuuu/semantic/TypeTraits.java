package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;

/**
 * 类型判定的统一入口——消除散落在 ArcOwnership / ModuleLoadLowering / IntrinsicLowering /
 * IRGenerator / S2 的 5 套 isRef + 2 套 isBoxed 重复实现。
 *
 * <p><b>核心贡献：{@link #resolve} 统一接 {@code getTypeAcrossSources} 跨源兜底。</b>
 * std 模板实例（如 {@code operator_delete_array<Box>}）在 {@code currentSource=std} 下物化时，
 * 用户源文件的非 public 类常规查不到 → 旧实现里只有 IntrinsicLowering 一处接了兜底，其余
 * 4 处误判非引用 → delete[] 漏 release / unload 漏释放 → 泄漏。现在所有判定统一走这里。</p>
 *
 * <p><b>刻意保留的策略差异</b>：各调用点原有的前处理（null/auto/指针/引用/数组/函数指针）
 * 与 enum 策略各不相同（有的按 enumValueType 递归、有的一刀切 false），这些是历史语义，
 * 用 {@code enumAsRef} 参数表达，避免一刀切合并行为引入回归（C-170 类）。本类只统一
 * 「解析类型 + 查 TypeSymbol + 判 struct/enum」这一段。</p>
 */
public final class TypeTraits{
	private TypeTraits(){}
	/**
	 * 核心引用判定（调用点应已做过自己的前处理：null/auto/指针/数组/函数指针等）。
	 *
	 * @param enumAsRef true = String(非数值)枚举按引用、int 枚举按值，并递归 enumValueType；
	 *                  false = 枚举一律非引用。对应各调用点原有策略。
	 */
	public static boolean isRef(NiuUuSymbolTable st,String t,boolean enumAsRef){
		TypeSymbol ts=resolve(st,t);
		if(ts==null) return false;
		if(ts.isStruct) return false;
		if(ts.isEnum){
			if(!enumAsRef) return false;
			String base=ts.enumValueType;
			if(base==null||base.isEmpty()||base.equals(t)) return false;
			return isRef(st,base,true);   // 递归：String 枚举 → String 引用
		}
		return true;   // class / interface
	}
	/**
	 * 装箱类型——走 std 字典，不硬编码 Integer/Long/...（架构红线）。
	 */
	public static boolean isBoxed(NiuUuSymbolTable st,String t){
		return st!=null&&isBoxed(st.stdDict,t);
	}
	/**
	 * 装箱类型（显式 dict 形态，供静态调用点复用）。
	 */
	public static boolean isBoxed(yzrilyzr.niuuu.project.StdTranslateDict dict,String t){
		if(dict==null||t==null||t.isEmpty()) return false;
		return CodeUtil.isBoxedType(dict,CodeUtil.normalizeTypeName(t));
	}
	/**
	 * struct 是否含显式析构。注意：S1 用 mangled 名（{@code s_dsty_X}）作 methods 的 key，
	 * 仅把 originalName 设为 {@code <destroy>}，所以按字面 key 查恒假——这里两种都认，
	 * 让 struct 数组析构分支真正生效。
	 */
	public static boolean hasDestructor(NiuUuSymbolTable st,String t){
		TypeSymbol ts=resolve(st,t);
		if(ts==null) return false;
		if(ts.isEnum) return false;
		if(!ts.isStruct) return true;   // class/interface：默认 ARC 析构
		if(ts.methods.containsKey("<destroy>")) return true;
		for(String k: ts.methods.keySet()) if(k!=null&&k.startsWith("s_dsty_")) return true;
		return false;
	}
	/**
	 * 统一类型解析：当前源可见类型 → 裸名（去泛型）→ 跨源唯一同名私有类型兜底。
	 * 返回 null 表示确实查不到（含 typealias 目标未登记）。
	 */
	public static TypeSymbol resolve(NiuUuSymbolTable st,String t){
		if(st==null||t==null||t.isEmpty()) return null;
		TypeSymbol ts=st.getType(t);
		if(ts==null){
			int lt=t.indexOf('<');
			if(lt>0) ts=st.getType(t.substring(0,lt));
		}
		if(ts==null){
			String base=CodeUtil.stripGenerics(CodeUtil.normalizeTypeName(t));
			if(base!=null&&!base.equals(t)) ts=st.getType(base);
		}
		if(ts==null){
			String base=CodeUtil.stripGenerics(CodeUtil.normalizeTypeName(t));
			if(base!=null) ts=st.getTypeAcrossSources(base);
		}
		// ★ getTypeAcrossSources 不做 typealias 展开：跨源兜底可能直接拿到 alias 本体
		// （如 `typealias Clousure = (int)->int`），其 aliasTarget 是函数指针形态字符串，
		// getType() 解析不到 → 若不处理会把函数指针 alias 误判成 class 引用 →
		// 闭包创建表达式被 ARC 提取成未绑类型的临时量 → 重载解析失败。函数指针一律返回 null（非引用）。
		for(int depth=0;ts!=null&&ts.aliasTarget!=null&&depth<8;depth++){
			String at=ts.aliasTarget.replaceAll("\\s","");
			// 函数指针 alias（()->T）与基本类型 alias（Handle=long）都不是对象引用。
			// 跨源兜底拿到 alias 本体时不展开到目标，必须在这里排除，否则 unload 会对
			// `var h: Handle = 7` 这种值发 __rel$obj(7) → 访问非法地址崩溃。
			if(at.startsWith("(")&&at.indexOf(")->")>0) return null;
			if(CodeUtil.isPrimitiveType(at)) return null;
			TypeSymbol next=st.getType(ts.aliasTarget);
			if(next==null||next==ts) break;
			ts=next;
		}
		return ts;
	}
	/**
	 * 是否平凡可拷贝：指针/基本类型/struct/enum → true；class/接口/数组 → false。
	 */
	public static boolean isTriviallyCopyable(NiuUuSymbolTable st,String t){
		if(t==null) return false;
		if(t.endsWith("*")) return true;
		String base=t;
		int star=base.indexOf('*');
		if(star>0) base=base.substring(0,star);
		base=CodeUtil.normalizeTypeName(base);
		int lt=base.indexOf('<');
		if(lt>0) base=base.substring(0,lt);
		if(CodeUtil.isPrimitiveType(base)) return true;
		TypeSymbol ts=resolve(st,base);
		return ts!=null&&(ts.isStruct||ts.isEnum);
	}
}
