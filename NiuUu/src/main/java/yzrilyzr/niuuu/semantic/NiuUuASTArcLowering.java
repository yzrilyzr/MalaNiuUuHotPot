package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * ARC 的 AST Lowering 阶段（用户红线 2026-11-16）。
 *
 * <p>本 pass 只做一件事：把**源级 ARC 复合动作**拆成最终 AST 里的普通节点——
 * 普通 {@code FUNC_CALL}（全部指向符号表打了 {@code IR_EMIT} 标签的基础内建）
 * 加普通的指针加法 / 一元解引用。IR 生成器看不到任何 ARC 语义：
 * <ul>
 *   <li>{@code __niuuu_release(x)} → {@code __rel$obj(x)}
 *       —— 编译器合成的**普通函数**（不是内建），其函数体由 ARC 阶段生成的
 *       基础指令序列实现；</li>
 * </ul>
 * 不新增任何 ASTType；不把 retain/release 塞给 IR。
 */
public final class NiuUuASTArcLowering{
	/**
	 * 编译器合成的释放函数（普通函数，非内建；IR 只发 CALL）。
	 */
	public static final String RELEASE_FUNC="__rel$obj";
	private NiuUuASTArcLowering(){}
	public static void lower(ArrayList<? extends ASTNode> roots,NiuUuSymbolTable symbolTable,Logger logger){
		registerSymbols(symbolTable);
		if(roots==null) return;
		int[] count={0};
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		for(ASTNode root: roots) walk(root,seen,count);
		if(logger!=null&&count[0]>0) logger.i("AST Lowering","ARC 展开 "+count[0]+" 处");
	}
	/**
	 * 对 IR 阶段才实例化的模板方法体补跑同一套 AST Lowering（幂等）。
	 */
	public static void lowerLate(ASTNode root,NiuUuSymbolTable symbolTable){
		registerSymbols(symbolTable);
		if(root==null||symbolTable==null) return;
		walk(root,new IdentityHashMap<>(),new int[1]);
		// C-159：mono 实例体是 std 泛型编译期处理过的深拷贝——泛型返回（T/E/V）的
		// return 所有权转交 retain 当时被跳过（isRefType("T")==false），拷贝带来后
		// 再也不会有人补。调用方按值语义 release 一个没 +1 的指针 → 强计数变负 →
		// WeakRef.alive() 恒真 / get() 返回悬空（实测 LinkedListTest）。
		// 这里只补「具体引用返回类型的 return 缺 retain」，不动块尾/杀旧（已随拷贝）。
		yzrilyzr.niuuu.semantic.NiuUuASTArcOwnership.lowerLateReturn(root,symbolTable);
	}
	private static void registerSymbols(NiuUuSymbolTable symbolTable){
		if(symbolTable==null) return;
		symbolTable.registerCompilerFunction(RELEASE_FUNC,"void",symbolTable.stdDict.req(StdTranslateDict.K_OBJECT_NAME));
		// IR 阶段才实例化的模板体可能仍带着源级 __niuuu_release；用符号别名兜住，
		// 让它解析成普通 __rel$obj 调用，而不是在 IR 里重新解释 ARC 语义。
		symbolTable.registerCompilerFunctionAlias("__niuuu_release",RELEASE_FUNC,"void",
												  symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME));
	}
	private static void walk(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen,int[] count){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String name=f.getName();
				if("parent".equals(name)||"scope".equals(name)||"srcToken".equals(name)
				   ||"comments".equals(name)||"modifierFlags".equals(name)
				   ||"resolvedSymbol".equals(name)||"resolvedType".equals(name)) continue;
				try{
					f.setAccessible(true);
					Object value=f.get(node);
					if(value instanceof ASTNode child){
						ASTNode rep=lowerNode(child,seen,count);
						if(rep!=child){
							if(!Modifier.isFinal(f.getModifiers())) f.set(node,rep);
							rep.setParent(node);
						}
					}
					else if(value instanceof List<?> list){
						@SuppressWarnings("unchecked")
						List<Object> raw=(List<Object>)list;
						for(int i=0;i<raw.size();i++){
							Object o=raw.get(i);
							if(!(o instanceof ASTNode child)) continue;
							ASTNode rep=lowerNode(child,seen,count);
							if(rep!=child){
								raw.set(i,rep);
								rep.setParent(node);
							}
						}
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("ARC AST lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	private static ASTNode lowerNode(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen,int[] count){
		if(node==null) return null;
		if(node instanceof FunctionCall fc&&fc.callee instanceof Identifier id&&id.value!=null){
			ASTNode rep=null;
			switch(id.value){
				case "__niuuu_strong_ref","__niuuu_weak_ref","__niuuu_class_meta" -> {
					if(fc.args!=null&&fc.args.args.size()==1){
						// 指针加法按元素宽度缩放：int64* +1 = +8 字节，byte* +16 = +16 字节。
						int off=switch(id.value){
							case "__niuuu_strong_ref" -> 0;
							case "__niuuu_weak_ref" -> 1;
							default -> 16;
						};
						rep=headerPtr(id.value.equals("__niuuu_class_meta")?"byte":"int64",
									  fc.args.args.get(0),off);
					}
				}
				case "__niuuu_release" -> {
					if(fc.args!=null&&fc.args.args.size()==1){
						ASTNode arg=fc.args.args.get(0);
						// __niuuu_release(obj: T*) 的规范用法是 `__niuuu_release(arrPtr + i)`：
						// arrPtr+i 是 T*（指向第 i 个对象引用槽的地址），要释放的是槽里的
						// 对象引用 *(arrPtr+i)。而 MalaStd 的 `__niuuu_release(arr[i])`
						// 参数已是下标（返回元素引用值），直接用即可。
						// 区分：二元 + （指针运算）→ 解引用；下标/其它 → 直接用。
						if(arg instanceof yzrilyzr.niuuu.parser.nodes.BinaryExpr be
						   &&"+".equals(be.op))
							arg=new yzrilyzr.niuuu.parser.nodes.UnaryExpr("*",arg,true);
						rep=call(RELEASE_FUNC,arg);
					}
				}
				default -> {}
			}
			if(rep!=null){
				rep.srcToken=node.srcToken;
				rep.comments.addAll(node.comments);
				count[0]++;
				return rep;
			}
		}
		walk(node,seen,count);
		return node;
	}
	/**
	 * 对象头字段指针（AST 阶段替换，IR 只看到普通指针加法）：
	 * <pre>
	 *   __niuuu_strong_ref(obj) → cast<int64*>(obj) + 0
	 *   __niuuu_weak_ref(obj)   → cast<int64*>(obj) + 1   // 指针按元素宽度缩放 = +8 字节
	 *   __niuuu_class_meta(obj) → cast<byte*>(obj) + 16
	 * </pre>
	 */
	private static ASTNode headerPtr(String pointee,ASTNode obj,int offset){
		StaticCast cast=new StaticCast();
		cast.type=ptrType(pointee);
		cast.expr=obj;
		return new BinaryExpr(cast,"+",new NumberLiteral(Integer.toString(offset)));
	}
	private static TypeInfo ptrType(String base){
		TypeInfo ti=new TypeInfo(new Identifier(base));
		ti.ptrDepth=1;
		return ti;
	}
	private static FunctionCall call(String name,ASTNode... args){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier(name);
		fc.args=new ArgumentList();
		fc.args.args.addAll(Arrays.asList(args));
		return fc;
	}
}
