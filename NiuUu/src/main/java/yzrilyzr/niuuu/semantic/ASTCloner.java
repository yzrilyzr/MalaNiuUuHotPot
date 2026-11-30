package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * AST 深拷贝。
 * <p>
 * 只复制“语法结构”字段；{@code parent}/{@code scope}/{@code resolvedSymbol}/
 * {@code resolvedType} 属于前一次语义分析的状态，不复制。模板实例化后的 AST 会重新
 * 走 ScopeBuilder/S1/S2，因此必须从干净状态开始。
 */
public final class ASTCloner{
	private ASTCloner(){}
	public static <T extends ASTNode> T clone(T src){
		return clone(src,false);
	}
	/**
	 * 保留 resolvedType/resolvedSymbol；类模板实例方法具体化需要它们继续做类型推断。
	 */
	public static <T extends ASTNode> T cloneKeepSemantic(T src){
		return clone(src,true);
	}
	private static <T extends ASTNode> T clone(T src,boolean keepSemantic){
		if(src==null) return null;
		@SuppressWarnings("unchecked")
		T dst=(T)cloneNode(src,new IdentityHashMap<>(),keepSemantic);
		return dst;
	}
	private static ASTNode cloneNode(ASTNode src,IdentityHashMap<Object,Object> seen,boolean keepSemantic){
		if(src==null) return null;
		Object old=seen.get(src);
		if(old!=null) return (ASTNode)old;
		try{
			ASTNode dst=instantiate(src.getClass());
			seen.put(src,dst);
			for(Class<?> c=src.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
				c=c.getSuperclass()){
				for(Field f: c.getDeclaredFields()){
					if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
					String name=f.getName();
					if("parent".equals(name)||"scope".equals(name)) continue;
					if(("resolvedSymbol".equals(name)||"resolvedType".equals(name))&&!keepSemantic){
						continue;
					}
					f.setAccessible(true);
					Object val=f.get(src);
					Object copied=copyValue(val,seen,keepSemantic);
					if(Modifier.isFinal(f.getModifiers())){
						// 容器型 final 字段（comments/modifierFlags/各 Decl 的 final List）就地清空重填，
						// 避免破坏已建立的引用；标量型 final 字段（UnaryExpr.op/isPrefix、
						// Modifier.text、字面量 value 等）必须直接反射写入——反射构造「空壳」时
						// 这些字段是默认值（op=null），replaceContents 对标量无效会让克隆节点损坏
						// （实测：模板实例体里的 UnaryExpr.op 丢失 → genUnary 报「不支持的一元运算符 null」）。
						Object target=f.get(dst);
						if(target instanceof List<?>||target instanceof Map<?,?>||target instanceof Set<?>){
							replaceContents(target,copied);
						}
						else{
							f.set(dst,copied);   // final 标量：反射强制覆盖
						}
					}
					else{
						f.set(dst,copied);
					}
				}
			}
			return dst;
		}catch(ReflectiveOperationException e){
			throw new RuntimeException("AST 深拷贝失败: "+src.getClass().getName(),e);
		}
	}
	private static ASTNode instantiate(Class<?> cls) throws ReflectiveOperationException{
		try{
			java.lang.reflect.Constructor<?> c=cls.getDeclaredConstructor();
			c.setAccessible(true);
			return (ASTNode)c.newInstance();
		}catch(NoSuchMethodException ignored){
			// Modifier(String)、BooleanLiteral(boolean)、TernaryExpr(...) 等只有带参构造。
			// 先构造一个空壳，随后逐字段拷贝覆盖即可。
			java.lang.reflect.Constructor<?> best=null;
			for(java.lang.reflect.Constructor<?> c: cls.getDeclaredConstructors()){
				if(best==null||c.getParameterCount()<best.getParameterCount()) best=c;
			}
			if(best==null) throw new NoSuchMethodException(cls.getName()+" 无可用构造函数");
			best.setAccessible(true);
			Class<?>[] pts=best.getParameterTypes();
			Object[] args=new Object[pts.length];
			for(int i=0;i<pts.length;i++){
				Class<?> p=pts[i];
				if(p==boolean.class) args[i]=false;
				else if(p==byte.class) args[i]=(byte)0;
				else if(p==short.class) args[i]=(short)0;
				else if(p==int.class) args[i]=0;
				else if(p==long.class) args[i]=0L;
				else if(p==float.class) args[i]=0f;
				else if(p==double.class) args[i]=0d;
				else if(p==char.class) args[i]=(char)0;
				else args[i]=null;
			}
			return (ASTNode)best.newInstance(args);
		}
	}
	private static Object copyValue(Object val,IdentityHashMap<Object,Object> seen,boolean keepSemantic){
		if(val==null) return null;
		if(val instanceof ASTNode n) return cloneNode(n,seen,keepSemantic);
		if(val instanceof List<?> list){
			ArrayList<Object> out=new ArrayList<>(list.size());
			for(Object o: list) out.add(copyValue(o,seen,keepSemantic));
			return out;
		}
		if(val instanceof Map<?,?> map){
			LinkedHashMap<Object,Object> out=new LinkedHashMap<>();
			for(Map.Entry<?,?> e: map.entrySet()){
				out.put(copyValue(e.getKey(),seen,keepSemantic),copyValue(e.getValue(),seen,keepSemantic));
			}
			return out;
		}
		if(val instanceof Set<?> set){
			LinkedHashSet<Object> out=new LinkedHashSet<>();
			for(Object o: set) out.add(copyValue(o,seen,keepSemantic));
			return out;
		}
		// Token / TokenReader / Symbol / Scope 等语义或词法对象不属于 AST 结构，
		// 共享引用即可（srcToken 只用于诊断定位）。
		return val;
	}
	@SuppressWarnings("unchecked")
	private static void replaceContents(Object target,Object copied){
		if(target instanceof List<?> tl&&copied instanceof List<?> cl){
			List<Object> t=(List<Object>)tl;
			t.clear();
			t.addAll(cl);
			return;
		}
		if(target instanceof Map<?,?> tm&&copied instanceof Map<?,?> cm){
			Map<Object,Object> t=(Map<Object,Object>)tm;
			t.clear();
			t.putAll(cm);
			return;
		}
		if(target instanceof Set<?> ts&&copied instanceof Set<?> cs){
			Set<Object> t=(Set<Object>)ts;
			t.clear();
			t.addAll(cs);
		}
	}
}

