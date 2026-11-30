package yzrilyzr.niuuu.semantic;
import yzrilyzr.hotpot.NativeFunctionGenerator;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.BooleanLiteral;
import yzrilyzr.niuuu.parser.nodes.FunctionCall;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.parser.nodes.StringLiteral;

import java.util.IdentityHashMap;
import java.util.List;

/**
 * 编译期 __niuuu_has_native 求值：按模块 NativeFunctionGenerator 的注册表判断
 * native 是否存在，并就地替换成 BooleanLiteral（后续分支消除走常量路径）。
 * <p>
 * 支持 {@code "name"} 与 {@code "name@参数数量"} 两种写法；也兼容
 * {@code __niuuu_has_native("name", 类型1, 类型2)}（参数个数由实参列表给出）。
 */
public final class NiuUuASTHasNativeLowering{
	public static final String NAME="__niuuu_has_native";
	private final NativeFunctionGenerator natives;
	private NiuUuASTHasNativeLowering(NativeFunctionGenerator natives){this.natives=natives;}
	public static void lower(List<NiuUuASTRoot> roots,NativeFunctionGenerator natives){
		if(roots==null||natives==null) return;
		NiuUuASTHasNativeLowering p=new NiuUuASTHasNativeLowering(natives);
		for(NiuUuASTRoot root:roots) if(root!=null) p.walk(root,new IdentityHashMap<>());
	}
	private void walk(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof FunctionCall fc&&fc.callee instanceof Identifier id&&NAME.equals(id.value)){
			BooleanLiteral rep=fold(fc);
			if(rep!=null) return;
		}
		for(ASTNode child:childrenOf(node)) walk(child,seen);
	}
	private BooleanLiteral fold(FunctionCall fc){
		if(fc.args==null||fc.args.args.isEmpty()) return null;
		ASTNode a0=fc.args.args.get(0);
		if(!(a0 instanceof StringLiteral sl)) return null;
		String spec=CodeUtil.unescapeJava(sl.value);
		int count=-1;
		if(fc.args.args.size()>1){
			// __niuuu_has_native("name", 类型1, 类型2) → 参数数量 = 额外实参数
			count=fc.args.args.size()-1;
			if(spec.indexOf('@')>=0) spec=spec.substring(0,spec.indexOf('@'));
		}
		String query=count>=0?(spec+"@"+count):spec;
		boolean has=natives.hasFunction(query);
		BooleanLiteral lit=new BooleanLiteral(has);
		lit.srcToken=fc.srcToken;
		lit.comments.addAll(fc.comments);
		ASTNode parent=fc.parent;
		if(parent==null) return null;
		for(Class<?> c=parent.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(java.lang.reflect.Field f:c.getDeclaredFields()){
				if(java.lang.reflect.Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				try{
					f.setAccessible(true);
					Object v=f.get(parent);
					if(v==fc){ f.set(parent,lit); lit.setParent(parent); return lit; }
					if(v instanceof List<?> list){
						List<Object> raw=(List<Object>)list;
						for(int i=0;i<raw.size();i++) if(raw.get(i)==fc){
							raw.set(i,lit); lit.setParent(parent); return lit;
						}
					}
				}catch(IllegalAccessException ignored){}
			}
		}
		return null;
	}
	private static java.util.List<ASTNode> childrenOf(ASTNode node){
		java.util.List<ASTNode> out=new java.util.ArrayList<>();
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(java.lang.reflect.Field f:c.getDeclaredFields()){
				if(java.lang.reflect.Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String n=f.getName();
				if("parent".equals(n)||"scope".equals(n)||"comments".equals(n)||"srcToken".equals(n)) continue;
				try{
					f.setAccessible(true);
					Object v=f.get(node);
					if(v instanceof ASTNode child) out.add(child);
					else if(v instanceof List<?> list){
						for(Object o:list) if(o instanceof ASTNode child) out.add(child);
					}
				}catch(IllegalAccessException ignored){}
			}
		}
		return out;
	}
}
