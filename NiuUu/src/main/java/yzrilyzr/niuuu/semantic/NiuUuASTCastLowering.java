package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.ArgumentList;
import yzrilyzr.niuuu.parser.nodes.FunctionCall;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.parser.nodes.StaticCast;
import yzrilyzr.niuuu.symbol.IntrinsicTag;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * 显式类型转换（{@code cast<T>(e)}）的 AST Lowering。
 *
 * <p>目标：IR 的输入里不再出现 {@code STATIC_CAST} 节点（
 * {@link yzrilyzr.niuuu.ir.NiuUuASTToIRChecker} 会直接判非法）。转换是**语义动作**
 * 而不是纯语法糖，所以不能像三元/foreach 那样就地展开成控制流 —— 按项目既定的
 * 「AST 解析语法，IR 发射物理指令」分层，把它降级成一次**内建调用**：
 *
 * <pre>
 *   cast&lt;T&gt;(e)  →  __niuuu_cast(TYPE_INFO(T), e)
 * </pre>
 *
 * <ul>
 *   <li>第一个实参是**类型算子**（{@code TYPE_INFO}，携带 {@code ptrDepth}）——
 *       IR 侧本来就允许 {@code TYPE_INFO}（模板约束、{@code &f} 的物理大小都用它）；</li>
 *   <li>第二个实参是被转换的表达式，原样保留；</li>
 *   <li>内建打 {@link IntrinsicTag#IR_EMIT} 标签：AST 只决定「转到哪个类型」，
 *       IR 一对一发射宽度转换 / 装箱 / 拆箱 / 恒等（引用与指针）这四类物理操作，
 *       与 DELETE_STMT → {@code __niuuu_memory_free} 的分层同一套规矩。</li>
 * </ul>
 *
 * <p>顺序要求：必须在 {@link NiuUuASTArcLowering} / {@link NiuUuASTAllocatorLowering}
 * **之后** —— ARC lowering 自己会**生成** {@code cast<int64*>(obj)} 这类对象头指针
 * （见 {@code NiuUuASTArcLowering.headerPtr}），分配器 lowering 也会为对象头/字段清零
 * 生成同形态的转换；本 pass 必须最后跑，才能把它们的产物一起收掉。
 */
public final class NiuUuASTCastLowering{
	/**
	 * 降级后的内建名：`__niuuu_cast(TYPE_INFO, value)`
	 */
	public static final String CAST_FUNC="__niuuu_cast";
	private NiuUuASTCastLowering(){}
	public static void lower(ArrayList<? extends ASTNode> roots,NiuUuSymbolTable symbolTable,Logger logger){
		registerSymbols(symbolTable);
		if(roots==null) return;
		int[] count={0};
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		for(ASTNode root: roots) walk(root,seen,count);
		if(logger!=null&&count[0]>0) logger.i("AST Lowering","显式转换展开 "+count[0]+" 处");
	}
	/**
	 * 对 IR 阶段才实例化的模板方法体补跑同一套 AST Lowering（幂等）。
	 */
	public static void lowerLate(ASTNode root,NiuUuSymbolTable symbolTable){
		registerSymbols(symbolTable);
		if(root==null) return;
		walk(root,new IdentityHashMap<>(),new int[1]);
	}
	/**
	 * 登记内建符号：IR 侧按名分派（名字兜底路径），签名只用于「这确实是个内建」的识别。
	 * 返回类型故意留 {@code Object} —— 真实目标类型由第一个实参 {@code TYPE_INFO} 决定，
	 * IR 的类型推断/所有权判定都从实参读，不读这个占位返回类型。
	 */
	private static void registerSymbols(NiuUuSymbolTable symbolTable){
		if(symbolTable==null) return;
		if(symbolTable.getIntrinsic(CAST_FUNC)!=null) return;
		symbolTable.registerIntrinsic(CAST_FUNC,IntrinsicTag.IR_EMIT,symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),"T",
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
					throw new RuntimeException("cast AST lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	private static ASTNode lowerNode(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen,int[] count){
		if(node==null) return null;
		if(node instanceof StaticCast sc&&sc.type!=null){
			// 先降内层（`cast<int>(cast<NumEnum>(x))` 这种嵌套）：内层替换后 sc.expr 指向新节点。
			ASTNode inner=lowerNode(sc.expr,seen,count);
			sc.expr=inner;
			FunctionCall fc=new FunctionCall();
			fc.callee=new Identifier(CAST_FUNC);
			fc.args=new ArgumentList();
			fc.args.args.add(sc.type);   // TYPE_INFO：目标类型（含 ptrDepth）
			fc.args.args.add(inner);     // 被转换的表达式
			fc.srcToken=node.srcToken;
			fc.comments.addAll(node.comments);
			count[0]++;
			return fc;
		}
		walk(node,seen,count);
		return node;
	}
}
