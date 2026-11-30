package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * 类模板实例的**方法体 AST 具体化**。
 *
 * <p>流水线要求：泛型 AST → AST 单态化（T 换成具体类型，深拷贝一份 AST）→ 具体 AST
 * 语义分析 → 具体 AST 所有权/ARC → AST Lowering → IR（不应出现模板参数）。
 *
 * <p>模板**函数**实例由 {@link NiuUuASTMonomorphizer} 完成（调用点扫描 + 深拷贝 +
 * 重跑 S1/S2）。类模板的实例方法走的是另一条路：S3 只复制**符号**（mangle 带实例名、
 * 参数/返回类型已替换），{@code declaration} 仍指向模板的泛型方法体 —— 历史上靠 IR 的
 * 现场替换补上这一半（C-145 已删除该链路，现在只剩本 pass 这一条路）。
 *
 * <p>本 pass 补上 AST 这一半：对每个类模板实例（{@code templateSubst} 非空）的
 * 实例方法/静态方法，深拷贝方法体、替换所有类型、把 Identifier 的符号重绑到实例
 * 类型的字段/方法/形参上，然后把 {@code FunctionSymbol.declaration} 指向具体 AST。
 * 之后 IR 看到的都是具体类型。
 *
 * <p>成员模板方法（方法级 {@code <U>}）不在这里处理：它们由 S3.1 的
 * {@link NiuUuASTMonomorphizer} 按调用点实例化（类级 subst 会被一并带入）。
 */
public final class NiuUuASTClassSpecializer{
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	private int specialized;
	private NiuUuASTClassSpecializer(NiuUuSymbolTable symbolTable,Logger logger){
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	/**
	 * 对所有类模板实例做方法体具体化；返回本次处理的方法数（幂等，可多次调用）。
	 */
	public static void lower(NiuUuSymbolTable symbolTable,Logger logger){
		NiuUuASTClassSpecializer p=new NiuUuASTClassSpecializer(symbolTable,logger);
		for(TypeSymbol inst: new ArrayList<>(symbolTable.getAllTypes())){
			p.specializeInstance(inst);
		}
		if(p.specialized>0){
			logger.i("类模板具体化","实例方法体 AST 具体化: "+p.specialized+" 个");
		}
	}
	private void specializeInstance(TypeSymbol inst){
		if(inst==null||inst.name==null||!inst.name.contains("<")) return;
		Map<String,String> subst=substOf(inst);
		if(subst==null||subst.isEmpty()) return;
		// ★ 实例字段的符号类型可能仍是 `E[]` / `SharedArray<E>`（S3 只复制了符号，
		// 没保证所有 FieldSymbol.typeName 都已代入）。ArcOwnership 的 slotTypeOf
		// 读它推元素类型；不替换会得 null → `elements[count] = e` 不插 retain，
		// 容器里留下悬垂引用。先按类实参替换字段类型，再做方法体 ARC。
		for(FieldSymbol f: inst.fields.values()){
			if(f!=null&&f.typeName!=null){
				String ft=SemanticUtil.substituteType(f.typeName,subst);
				if(ft!=null) f.typeName=ft;
			}
		}
		specializeTable(inst,inst.methods,subst);
		specializeTable(inst,inst.staticMethods,subst);
	}
	/**
	 * 实例名 {@code Array<int32>} → 类级替换表 {@code {T=int32}}。
	 * 从模板声明的形参顺序与实例名的实参顺序配对。
	 */
	private Map<String,String> substOf(TypeSymbol inst){
		int lt=inst.name.indexOf('<');
		int gt=inst.name.lastIndexOf('>');
		if(lt<0||gt<=lt) return null;
		String base=inst.name.substring(0,lt);
		TypeSymbol tpl=symbolTable.getType(base);
		if(tpl==null) tpl=symbolTable.lookupTypeModuleUnique(base);
		if(tpl==null||tpl.templateParams.isEmpty()) return null;
		List<String> args=SemanticUtil.splitTopLevel(inst.name.substring(lt+1,gt));
		if(args.size()!=tpl.templateParams.size()) return null;
		Map<String,String> subst=new LinkedHashMap<>();
		int i=0;
		for(String p: tpl.templateParams) subst.put(p,symbolTable.expandEnumValueType(args.get(i++)));
		return subst;
	}
	private void specializeTable(TypeSymbol inst,Map<String,FunctionSymbol> table,
								 Map<String,String> subst){
		if(table==null||table.isEmpty()) return;
		for(FunctionSymbol m: new ArrayList<>(table.values())){
			if(m==null||m.astSpecialized||m.isNative) continue;
			// 方法级模板参数非空 = 成员模板，交给 S3.1 按调用点单态化
			if(!m.templateParams.isEmpty()) continue;
			// 普通方法 / 构造函数 / 析构函数都要具体化：后两者的体里同样有 T 的
			// 字段访问与 Array<T> 下标，留在 IR 侧替换就是双轨（审计里 c_dsty_/c_init_
			// 成片出现的原因）。
			CodeBlock body;
			if(m.declaration instanceof FunctionDecl fd) body=fd.code;
			else if(m.declaration instanceof ConstructorFuncDecl cd) body=cd.code;
			else if(m.declaration instanceof DestructorFuncDecl dd) body=dd.code;
			else continue;
			if(body==null) continue;
			ASTNode clone=ASTCloner.cloneKeepSemantic(m.declaration);
			NiuUuASTMonomorphizer.substituteTypes(clone,subst);
			rebind(clone,inst,m,subst);
			// C-179b: 类模板实例方法在 ArcOwnership 主 pass 之前克隆，且不在 astRoots 中，
			// 主 pass 看不到它们。必须在此 AST 阶段补做所有权处理（字段旧值释放、
			// 局部 ref 释放等），否则实例 IR 会泄漏（如 ArrayList.ensureCapacity）。
			// 克隆自原始泛型声明，正常情况下尚无 release；仍做幂等保护。
			// 模板本体在主 ARC pass 里被跳过（伪类型 T 无法正确判 isRefType），
			// 所以 clone 实例体**必须**按替换后的具体类型做 ARC。不再用 hasArcRelease
			// 跳过——实例体里任何 ARC 节点都来自本次 lower（幂等由 LATE_RET_DONE 等保证）。
			ArrayList<ASTNode> bodies=new ArrayList<>();
			bodies.add(clone);
			NiuUuASTArcOwnership.lower(bodies,symbolTable,logger);
			// 符号自身的类型也要实例化：AST 体里的 T 已替换，但 FunctionSymbol.returnType
			// 仍可能是模板形参名（WeakRef<T>.get() 的 "T"）。isRefType("T")==false 会让
			// ArcOwnership 认不出 birth-owned 返回值 → 调用点漏 release（CtorProbe 1 块 Box）。
			if(m.returnType!=null){
				String rt=SemanticUtil.substituteType(m.returnType,subst);
				if(rt!=null) m.returnType=rt;
			}
			m.declaration=clone;
			m.astSpecialized=true;
			specialized++;
		}
	}
	// ============================================================
	// 符号重绑：模板符号 → 实例符号（字段 offset/类型已由 S3 替换）
	// ============================================================
	private void rebind(ASTNode clone,TypeSymbol inst,FunctionSymbol m,
						Map<String,String> subst){
		Map<Symbol,Symbol> cache=new IdentityHashMap<>();
		Map<String,ParamSymbol> params=new LinkedHashMap<>();
		for(ParamSymbol p: m.params){
			if(p!=null&&p.name!=null) params.put(p.name,p);
		}
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		rebindNode(clone,inst,params,subst,cache,seen);
	}
	private void rebindNode(ASTNode node,TypeSymbol inst,Map<String,ParamSymbol> params,
							Map<String,String> subst,Map<Symbol,Symbol> cache,
							IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof Identifier id){
			if(id.resolvedSymbol!=null){
				Symbol rep=mapSymbol(id.resolvedSymbol,inst,params,cache);
				if(rep!=null) id.resolvedSymbol=rep;
			}
			if(id.resolvedType!=null){
				NiuUuASTMonomorphizer.substituteTypeInfo(id.resolvedType,subst);
			}
		}
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String name=f.getName();
				if("parent".equals(name)||"scope".equals(name)||"comments".equals(name)
				   ||"srcToken".equals(name)||"modifierFlags".equals(name)) continue;
				try{
					f.setAccessible(true);
					Object val=f.get(node);
					if(val instanceof ASTNode child){
						rebindNode(child,inst,params,subst,cache,seen);
					}
					else if(val instanceof List<?> list){
						for(Object o: list){
							if(o instanceof ASTNode child){
								rebindNode(child,inst,params,subst,cache,seen);
							}
						}
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("类模板具体化失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	private Symbol mapSymbol(Symbol s,TypeSymbol inst,Map<String,ParamSymbol> params,
							 Map<Symbol,Symbol> cache){
		if(s==null) return null;
		Symbol cached=cache.get(s);
		if(cached!=null) return cached;
		Symbol rep=null;
		if(s instanceof ParamSymbol p){
			rep=params.get(p.name);
		}
		else if(s instanceof FieldSymbol f){
			FieldSymbol nf=inst.fields.get(f.name);
			if(nf!=null) rep=nf;
		}
		else if(s instanceof FunctionSymbol fn){
			rep=findInstanceMethod(inst,fn);
		}
		// VariableSymbol（全局变量）/ TypeSymbol：符号本身跨实例共享，不改名不复制
		if(rep!=null&&rep!=s) cache.put(s,rep);
		return rep;
	}
	/**
	 * 模板方法 → 实例类型上的同名方法（参数个数相同；找不到则不重绑）。
	 */
	private FunctionSymbol findInstanceMethod(TypeSymbol inst,FunctionSymbol tpl){
		String name=tpl.originalName!=null?tpl.originalName:tpl.name;
		if(name==null) return null;
		for(Map<String,FunctionSymbol> table: List.of(inst.methods,inst.staticMethods)){
			for(FunctionSymbol f: table.values()){
				if(f==null) continue;
				String n=f.originalName!=null?f.originalName:f.name;
				if(name.equals(n)&&f.params.size()==tpl.params.size()) return f;
			}
		}
		return null;
	}
}
