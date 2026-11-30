package yzrilyzr.niuuu.parser;
import yzrilyzr.niuuu.parser.nodes.FunctionCall;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.project.StdTranslateDict;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * 编译器内建的 AST Lowering。
 * <p>
 * 内建函数不应该留到 IR 再按 {@code symbolTable.currentSource} 之类的全局状态解释；
 * 它们应该在 AST 阶段按“调用点所在的源文件/具体类型”固定下来。
 *
 * <p>当前处理：
 * <ul>
 *   <li>{@code __niuuu_current_source_name()} → {@code new String("源文件名", UTF8)}</li>
 * </ul>
 */
public final class NiuUuASTBuiltinLowering{
	private NiuUuASTBuiltinLowering(){}
	public static void lower(NiuUuASTRoot root,StdTranslateDict dict){
		if(root==null) return;
		String sourceName=root.sourceName!=null?root.sourceName:"?";
		walk(dict,root,sourceName,new IdentityHashMap<>());
	}
	private static void walk(StdTranslateDict dict,ASTNode node,String sourceName,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String name=f.getName();
				if("parent".equals(name)||"scope".equals(name)||"srcToken".equals(name)||"comments".equals(name)||"modifierFlags".equals(
						name)||"resolvedSymbol".equals(name)||"resolvedType".equals(name)){
					continue;
				}
				try{
					f.setAccessible(true);
					Object value=f.get(node);
					if(value instanceof ASTNode child){
						ASTNode rep=lowerNode(dict,child,sourceName,seen);
						if(rep!=child){
							if(!Modifier.isFinal(f.getModifiers())) f.set(node,rep);
							rep.setParent(node);
						}
					}
					else if(value instanceof List<?> list){
						@SuppressWarnings("unchecked") List<Object> raw=(List<Object>)list;
						for(int i=0;i<raw.size();i++){
							Object o=raw.get(i);
							if(!(o instanceof ASTNode child)) continue;
							ASTNode rep=lowerNode(dict,child,sourceName,seen);
							if(rep!=child){
								raw.set(i,rep);
								rep.setParent(node);
							}
						}
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("AST 内建 lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	private static ASTNode lowerNode(StdTranslateDict dict,ASTNode node,String sourceName,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null) return null;
		if(node instanceof FunctionCall fc&&isCurrentSourceName(fc)){
			ASTNode rep=NiuUuASTEarlyLowering.makeStringNew(sourceName,dict);
			rep.srcToken=node.srcToken;
			rep.comments.addAll(node.comments);
			return rep;
		}
		walk(dict,node,sourceName,seen);
		return node;
	}
	private static boolean isCurrentSourceName(FunctionCall fc){
		if(fc==null||(fc.args!=null&&fc.args.args!=null&&!fc.args.args.isEmpty())) return false;
		if(fc.callee instanceof Identifier id){
			return "__niuuu_current_source_name".equals(id.value);
		}
		return false;
	}
}
