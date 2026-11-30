package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;

import java.util.*;

/**
 * 局部、独立、按需触发的 auto 类型推断模块。
 *
 * <p>设计目标（malabehavior「AST 语法糖 / 类型推断」）：
 * <ul>
 *   <li>只要产生 auto（语法糖降级产物 / 无类型 var 声明）就能跑一次；</li>
 *   <li>支持从某个 AST 节点直接往下跑：进入嵌套 CodeBlock / 循环体，但**不越出**当前
 *       CodeBlock 边界（不往上遍历 parent）；</li>
 *   <li>逐语句、就地缓存类型：按源码顺序推断，前面的声明先定型，后面的表达式读取
 *       已缓存的类型（自底向上、逐节点独立求值的局部版本，不维护跨语句的"传播图"）；</li>
 *   <li>不依赖完整的 S2 多趟时序——可在 EarlyLowering 降级产物出现后、S2 之外单独调用。</li>
 * </ul>
 *
 * <p>典型用法：for-in 降级产生 {@code var _it = x.iterator(); const e = _it.next();} 后，
 * 本模块按顺序先推 {@code _it: Iterator<int>}，再推 {@code e: int}（按 {@code _it} 的具体
 * 类型把 {@code next(): E} 的模板参数代入）。
 */
public final class NiuUuLocalTypeInfer{
	final StdTranslateDict dict;
	private final NiuUuSymbolTable symbolTable;
	/**
	 * 当前块内已推断的变量类型（变量名 → 类型名，含模板实参）。
	 */
	private final Map<String,String> localTypes=new HashMap<>();
	private NiuUuLocalTypeInfer(NiuUuSymbolTable symbolTable){
		this.symbolTable=symbolTable;
		this.dict=symbolTable.stdDict;
	}
	/**
	 * 从 node 往下做局部类型推断（进入嵌套 CodeBlock，不越出边界）。
	 */
	public static void inferFrom(ASTNode node,NiuUuSymbolTable symbolTable){
		if(node==null||symbolTable==null) return;
		new NiuUuLocalTypeInfer(symbolTable).walk(node);
	}
	/**
	 * 把 "Iterator<int>" 拆进 TypeInfo：name=Iterator、templateTypeName=[int]。
	 */
	private static void applyType(TypeInfo ti,String inferred){
		String s=yzrilyzr.mala.CodeUtil.normalizeTypeName(inferred);
		boolean arr=false, ptr=false, ref=false;
		int depth=0;
		while(s.endsWith("[]")){
			arr=true;
			s=s.substring(0,s.length()-2);
		}
		while(s.endsWith("*")){
			ptr=true;
			depth++;
			s=s.substring(0,s.length()-1);
		}
		while(s.endsWith("&")){
			ref=true;
			s=s.substring(0,s.length()-1);
		}
		TypeInfo parsed=parseType(s);
		ti.name=parsed!=null?parsed.name:new yzrilyzr.niuuu.parser.nodes.Identifier(s);
		if(parsed!=null&&parsed.templateTypeName!=null&&!parsed.templateTypeName.isEmpty())
			ti.templateTypeName=new ArrayList<>(parsed.templateTypeName);
		if(arr) ti.isArr=true;
		if(ptr){
			ti.isRawPtr=true;
			ti.ptrDepth=depth;
		}
		if(ref) ti.isRefer=true;
	}
	private static TypeInfo parseType(String s){
		try{return yzrilyzr.mala.CodeUtil.parseTypeString(s);}catch(Throwable t){return null;}
	}
	/**
	 * walk 一层：rootCode 表示这是入口块（可进入子块），子块内部同样可再进更深的子块。
	 */
	private void walk(ASTNode n){
		if(n==null) return;
		if(n instanceof ValueDeclStatement vds){
			inferVarStmt(vds);
			return;
		}
		if(n instanceof CodeBlock cb){
			if(cb.nodes!=null) for(ASTNode c: new ArrayList<>(cb.nodes)) walk(c);
			return;
		}
		// 语句容器 / 循环体：继续往下，但可以进入其内部 CodeBlock。
		for(ASTNode c: n.getChildren()){
			if(c instanceof CodeBlock) walk(c);
			else if(c instanceof ValueDeclStatement) walk(c);
			else walk(c);
		}
	}
	private void inferVarStmt(ValueDeclStatement vds){
		if(vds.values==null) return;
		for(ValueDeclarator v: vds.values){
			if(v==null||v.name==null||v.initializer==null) continue;
			boolean isAuto=v.type==null||v.type.name==null
						   ||"auto".equals(v.type.name.value);
			if(!isAuto){
				// 显式类型也登记（供后续成员调用代入用）
				String t=yzrilyzr.mala.CodeUtil.typeNameOf(dict,v.type);
				if(t!=null) localTypes.put(v.name.value,t);
				continue;
			}
			String inferred=inferExpr(v.initializer);
			if(inferred==null||"auto".equals(inferred)||"void".equals(inferred)) continue;
			// 回填 TypeInfo：泛型实参拆进 templateTypeName（name 只留裸名）
			if(v.type==null) v.type=new TypeInfo();
			applyType(v.type,inferred);
			v.autoInferred=true;
			v.name.resolvedType=v.type;
			localTypes.put(v.name.value,inferred);
			if(v.name.resolvedSymbol instanceof VariableSymbol vs
			   &&(vs.typeName==null||"auto".equals(vs.typeName))) vs.typeName=inferred;
			if(v.scope!=null){
				Symbol s=v.scope.resolveLocal(v.name.value);
				if(s instanceof VariableSymbol vs&&(vs.typeName==null||"auto".equals(vs.typeName)))
					vs.typeName=inferred;
			}
		}
	}
	/**
	 * 推断表达式类型：先复用 S2 的静态逐节点推导，再对方法调用做 receiver 代入。
	 */
	private String inferExpr(ASTNode e){
		if(e==null) return null;
		String base=NiuUuSemanticAnalyzerS2.inferExprType(dict,e);
		if(e instanceof FunctionCall fc&&fc.callee instanceof MemberAccessExpr ma
		   &&ma.member!=null){
			// 方法调用返回类型：按 receiver 的具体类型做模板代入（E→int）。
			MethodSymbolHit hit=findMethod(ma);
			if(hit!=null){
				String rt=hit.fn.returnType;
				if(rt!=null&&!rt.isEmpty()&&!"void".equals(rt)){
					String substituted=substByReceiver(rt,ma.object,hit.owner);
					if(substituted!=null&&!substituted.isEmpty()) return substituted;
				}
			}
		}
		return base;
	}
	/**
	 * 在 receiver 静态类型的类型/接口继承链上按成员名找方法。
	 */
	private MethodSymbolHit findMethod(MemberAccessExpr ma){
		String recvName=receiverTypeName(ma.object);
		if(recvName==null) return null;
		String base=yzrilyzr.mala.CodeUtil.stripGenerics(recvName);
		return findMethodIn(base,ma.member.value,new HashSet<>());
	}
	private MethodSymbolHit findMethodIn(String typeName,String member,Set<String> seen){
		if(typeName==null||!seen.add(typeName)) return null;
		TypeSymbol ts=symbolTable.getType(typeName);
		if(ts==null) return null;
		// methods 的 key 是 mangle 名，源码方法名在 originalName —— 遍历匹配（同 S2.findMethodOf）。
		for(FunctionSymbol m: ts.methods.values()){if(member.equals(m.originalName)) return new MethodSymbolHit(m,ts);}
		for(String iface: ts.interfaces){
			MethodSymbolHit h=findMethodIn(yzrilyzr.mala.CodeUtil.stripGenerics(iface),member,seen);
			if(h!=null) return h;
		}
		return null;
	}
	/**
	 * receiver 的具体类型名：先查局部推断缓存，再读 resolvedSymbol/resolvedType。
	 */
	private String receiverTypeName(ASTNode receiver){
		if(receiver instanceof Identifier id){
			String t=localTypes.get(id.value);
			if(t!=null&&!"auto".equals(t)) return t;
			if(id.resolvedSymbol instanceof VariableSymbol vs&&vs.typeName!=null
			   &&!"auto".equals(vs.typeName)) return vs.typeName;
			if(id.resolvedType!=null&&id.resolvedType.name!=null)
				return yzrilyzr.mala.CodeUtil.typeNameOf(dict,id.resolvedType);
		}
		return NiuUuSemanticAnalyzerS2.inferExprType(dict,receiver);
	}
	/**
	 * 把 owner 的模板参数按 receiver 的泛型实参替换进返回类型（T→int）。
	 */
	private String substByReceiver(String ret,ASTNode receiver,TypeSymbol owner){
		if(owner==null||owner.templateParams.isEmpty()) return ret;
		String recv=receiverTypeName(receiver);
		if(recv==null||recv.indexOf('<')<0) return ret;
		List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(
				recv.substring(recv.indexOf('<')+1,recv.lastIndexOf('>')));
		List<String> tps=new ArrayList<>(owner.templateParams);
		Map<String,String> subst=new HashMap<>();
		for(int i=0;i<tps.size()&&i<args.size();i++){
			String a=args.get(i);
			if(a!=null&&!a.trim().isEmpty()) subst.put(tps.get(i),a.trim());
		}
		return yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(ret,subst);
	}
	private static final class MethodSymbolHit{
		final FunctionSymbol fn;
		final TypeSymbol owner;
		MethodSymbolHit(FunctionSymbol fn,TypeSymbol owner){
			this.fn=fn;
			this.owner=owner;
		}
	}
}
