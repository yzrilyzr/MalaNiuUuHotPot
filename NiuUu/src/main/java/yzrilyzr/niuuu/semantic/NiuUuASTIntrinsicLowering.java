package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.BooleanLiteral;
import yzrilyzr.niuuu.parser.nodes.FunctionCall;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.parser.nodes.TypeInfo;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 编译期常量内建的 AST 就地替换（malabehavior「编译器内建函数」）：
 * <ul>
 *   <li>{@code __niuuu_is_obj_ref(T)} —— T 是否为对象引用（class/interface，含 String/数组）；</li>
 *   <li>{@code __niuuu_has_destructor(T)} —— T 是否含析构（默认的也算）。</li>
 * </ul>
 * 直接把调用节点替换成 {@link BooleanLiteral}，让死分支消除生效（运行期 0 开销）。
 */
public final class NiuUuASTIntrinsicLowering{
	private static final java.util.Set<String> SKIP_FIELDS=java.util.Set.of(
			"parent","scope","srcToken","comments","modifierFlags","resolvedSymbol","resolvedType",
			"allocatorSymbol","deallocatorSymbol","classMetaSymbol","initNodes","ptrLocal",
			"c153ConstructorCall","c153DeallocatorCall","rawNew","rawLength","rawElemWidth");
	private static final String __niuuu_is_obj_ref="__niuuu_is_obj_ref";
	private static final String __niuuu_has_destructor="__niuuu_has_destructor";
	private NiuUuASTIntrinsicLowering(){}
	/**
	 * 模板实例体（IR 阶段发射前）补跑：单节点就地替换。subst 可为 null。
	 */
	public static void lowerLate(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st){
		lowerLate(dict,node,st,null);
	}
	public static void lowerLate(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st,Map<String,String> subst){
		if(node==null||st==null) return;
		rewrite(dict,node,st,subst);
	}
	private static ASTNode rewrite(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st,Map<String,String> subst){
		if(node==null) return null;
		// 自底向上：先替换子节点，再判断当前节点
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				if(SKIP_FIELDS.contains(f.getName())) continue;
				try{
					f.setAccessible(true);
					Object v=f.get(node);
					if(v instanceof ASTNode child){
						ASTNode rep=rewrite(dict,child,st,subst);
						if(rep!=child) f.set(node,rep);
					}
					else if(v instanceof List<?> list){
						rewriteList(dict,list,st,subst);
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("intrinsic lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
		Boolean val=evalIntrinsic(dict,node,st,subst);
		if(val!=null){
			BooleanLiteral lit=new BooleanLiteral(val);
			if(node.parent!=null) lit.setParent(node.parent);
			return lit;
		}
		return node;
	}
	@SuppressWarnings("unchecked")
	private static void rewriteList(StdTranslateDict dict,List<?> list,NiuUuSymbolTable st,Map<String,String> subst){
		List<Object> raw=(List<Object>)list;
		for(int i=0;i<raw.size();i++){
			Object o=raw.get(i);
			if(o instanceof ASTNode node){
				ASTNode rep=rewrite(dict,node,st,subst);
				if(rep!=node) raw.set(i,rep);
			}
		}
	}
	/**
	 * 返回 null 表示不是常量内建调用；否则返回其编译期布尔值。
	 */
	private static Boolean evalIntrinsic(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st,Map<String,String> subst){
		if(!(node instanceof FunctionCall fc)||!(fc.callee instanceof Identifier id)) return null;
		String name=id.value;
		if(!__niuuu_is_obj_ref.equals(name)&&!__niuuu_has_destructor.equals(name)) return null;
		String t=argType(dict,fc,subst);
		if(t==null) return null;
		if(__niuuu_is_obj_ref.equals(name)) return isObjRef(t,st);
		return hasDestructor(t,st);
	}
	private static String argType(StdTranslateDict dict,FunctionCall fc,Map<String,String> subst){
		ASTNode a=fc.args!=null&&fc.args.args!=null&&!fc.args.args.isEmpty()?fc.args.args.get(0):null;
		if(a==null) return null;
		String t;
		if(a instanceof TypeInfo ti) t=CodeUtil.typeNameOf(dict,ti);
		else if(a instanceof Identifier id) t=id.value;
		else return null;
		return applySubst(t,subst);
	}
	/**
	 * 模板实例体里 T 是模板参数名，用 templateSubst 替换成具体类型。
	 */
	private static String applySubst(String t,Map<String,String> subst){
		if(t==null||subst==null||subst.isEmpty()) return t;
		String s=t.trim();
		// 指针后缀保留：T* → int32*
		int star=s.indexOf('*');
		String base=star>0?s.substring(0,star).trim():s;
		String suffix=star>0?s.substring(star):"";
		String rep=subst.get(base);
		return rep!=null?rep+suffix:s;
	}
	/**
	 * 对象引用：class/interface（含 String / 字典数组类）→ true；struct/enum/primitive/指针/引用 → false。
	 */
	private static boolean isObjRef(String t,NiuUuSymbolTable st){
		if(t==null||t.isEmpty()) return false;
		if(t.endsWith("*")||t.endsWith("&")) return false;
		String n=CodeUtil.normalizeTypeName(t);
		int lt=n.indexOf('<');
		String base=lt>0?n.substring(0,lt):n;
		if(CodeUtil.isPrimitiveType(base)) return false;
		// 统一到 TypeTraits（内部 resolve 已接 getTypeAcrossSources 跨源兜底）；enumAsRef=false。
		return TypeTraits.isRef(st,base,false);
	}
	/**
	 * 含析构（默认的也算）：class/interface 有 ARC 默认析构 → true；struct 有 <destroy> → true。
	 */
	private static boolean hasDestructor(String t,NiuUuSymbolTable st){
		if(t==null||t.isEmpty()) return false;
		if(t.endsWith("*")||t.endsWith("&")) return false;
		String n=CodeUtil.normalizeTypeName(t);
		int lt=n.indexOf('<');
		String base=lt>0?n.substring(0,lt):n;
		if(CodeUtil.isPrimitiveType(base)) return false;
		// 统一到 TypeTraits；同时修掉旧实现「struct 析构恒假」：S1 用 s_dsty_X 作 key，
		// 按 "<destroy>" 字面查恒 false → struct 数组析构分支永不执行（现两种 key 都认）。
		return TypeTraits.hasDestructor(st,base);
	}
}
