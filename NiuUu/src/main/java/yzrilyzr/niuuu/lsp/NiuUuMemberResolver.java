package yzrilyzr.niuuu.lsp;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.symbol.*;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.fileNameOf;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfDecl;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfTypeInfo;

/**
 * LSP 成员访问解析兜底。
 *
 * <p>S2 正常跑完时 {@code MemberAccessExpr.member.resolvedSymbol} 已经指向字段/方法；
 * 但 LSP 打开单个文件、源码有错误、模板体延迟绑定、auto 链推断不完整时，这个字段可能为空。
 * 这时不能拿 member 名字去查顶层作用域（会被同名函数/类型截走），必须：
 * <ol>
 *   <li>区分「类型名.member」（静态访问）和「值.member」（实例访问）；</li>
 *   <li>推断接收者的类型（Identifier / this / new / 调用返回 / cast / 下标 / 字面量 / 链式成员访问）；</li>
 *   <li>在该类型（含接口继承链）里按字段/方法查找。</li>
 * </ol>
 */
public final class NiuUuMemberResolver{
	private NiuUuMemberResolver(){}
	// ============================================================
	// 入口
	// ============================================================
	/**
	 * 解析 `obj.member` / `Type.member` 指向的符号；解析不出返回 null。
	 */
	public static Symbol resolve(StdTranslateDict dict,NiuUuLSPProjectInfo p,MemberAccessExpr ma){
		if(p==null||ma==null||ma.member==null||ma.member.value==null) return null;
		// 0) S2 已绑定且声明节点可用 → 直接使用
		Symbol cached=ma.member.resolvedSymbol;
		if(cached!=null&&cached.declaration!=null) return cached;
		String name=ma.member.value;
		// 限定父接口里的 `this` 本身：`I1.this` → I1 类型
		if("this".equals(name)){
			if(ma.object instanceof Identifier qid&&qid.value!=null){
				return p.findTypeByName(qid.value,ma);
			}
			return ownerType(p,ma);
		}
		boolean callTarget=isCallTarget(ma);
		int argc=callTarget?argCount(ma):-1;
		// 1) 限定父接口调用 `I1.this.f()` / `I1.this.f`
		TypeSymbol qualified=qualifiedThisType(p,ma.object);
		if(qualified==null&&ma.qualifiedSuperIface!=null){
			qualified=p.findTypeByName(ma.qualifiedSuperIface,ma);
		}
		if(qualified!=null){
			Symbol s=findInstanceMember(p,qualified,name,argc,callTarget);
			if(s!=null) return s;
		}
		// 2) 静态访问：接收者是类型名
		TypeSymbol staticType=typeOfTypeExpression(dict,p,ma.object);
		if(staticType!=null){
			Symbol s=findStaticMember(staticType,name,argc);
			if(s!=null) return s;
			// 枚举成员/静态常量找不到时，再按实例成员兜底（某些依赖摘要只带 fields）
		}
		// 3) 实例访问：推断接收者类型
		TypeSymbol owner=inferType(dict,p,ma.object);
		if(owner==null) return null;
		return findInstanceMember(p,owner,name,argc,callTarget);
	}
	/**
	 * 推断表达式类型（只用于 LSP 跳转，不要求与编译器 S2 完全一致）。
	 */
	public static TypeSymbol inferType(StdTranslateDict dict,NiuUuLSPProjectInfo p,ASTNode expr){
		return inferType(dict,p,expr,new HashSet<>());
	}
	/**
	 * 文本补全用：`owner.name(...)` 的返回类型。
	 *
	 * @param staticReceiver true 表示 `Type.name(...)`，优先静态方法
	 */
	public static TypeSymbol methodReturnType(StdTranslateDict dict,NiuUuLSPProjectInfo p,TypeSymbol owner,String name,
											  boolean staticReceiver){
		if(p==null||owner==null||name==null) return null;
		FunctionSymbol fn=null;
		if(staticReceiver){
			fn=findMethod(owner.staticMethods,name,-1,false);
		}
		if(fn==null){
			Symbol sym=findInstanceMember(p,owner,name,-1,true);
			if(sym instanceof FunctionSymbol f) fn=f;
			else if(sym instanceof FieldSymbol fs){
				// 函数指针字段：类型名形如 `(int)->Foo`，暂不推断返回值
				return null;
			}
		}
		if(fn==null) return null;
		return typeFromName(dict,p,fn.returnType,owner.declaration);
	}
	/**
	 * 文本补全用：`owner.name` 字段/静态常量的类型。
	 */
	public static TypeSymbol fieldType(StdTranslateDict dict,NiuUuLSPProjectInfo p,TypeSymbol owner,String name){
		if(p==null||owner==null||name==null) return null;
		Symbol sym=findInstanceMember(p,owner,name,-1,false);
		if(sym instanceof FieldSymbol fs){
			return typeFromName(dict,p,fs.typeName,owner.declaration);
		}
		return null;
	}
	// ============================================================
	// 静态 / 实例成员查找
	// ============================================================
	private static Symbol findStaticMember(TypeSymbol owner,String name,int argc){
		if(owner==null) return null;
		FieldSymbol f=owner.staticFields.get(name);
		if(f!=null) return f;
		FieldSymbol c=owner.staticConsts.get(name);
		if(c!=null) return c;
		return findMethod(owner.staticMethods,name,argc,false);
	}
	private static Symbol findInstanceMember(NiuUuLSPProjectInfo p,TypeSymbol owner,String name,
											 int argc,boolean callTarget){
		if(owner==null) return null;
		FieldSymbol field=owner.fields.get(name);
		// 字段优先；调用目标时让位给方法（C-12：字段与 public 方法同名）
		if(!callTarget&&field!=null) return field;
		FunctionSymbol method=findMethod(owner.methods,name,argc,true);
		if(method!=null) return method;
		if(callTarget&&field!=null) return field;
		// 接口继承链（类接收者上的默认实现 / Object 的 equals/toString 等）
		Symbol inherited=findInInterfaces(p,owner,name,argc,callTarget,new HashSet<>());
		if(inherited!=null) return inherited;
		// this.static 兜底
		FieldSymbol sf=owner.staticFields.get(name);
		if(sf!=null) return sf;
		FieldSymbol sc=owner.staticConsts.get(name);
		if(sc!=null) return sc;
		return findMethod(owner.staticMethods,name,argc,false);
	}
	private static Symbol findInInterfaces(NiuUuLSPProjectInfo p,TypeSymbol owner,String name,
										   int argc,boolean callTarget,Set<String> visited){
		for(String ifaceName: owner.interfaces){
			String base=stripGenerics(ifaceName);
			if(base==null) continue;
			TypeSymbol iface=p.findTypeByName(base,owner.declaration);
			if(iface==null||!iface.isInterface) continue;
			if(!visited.add(typeKey(iface))) continue;
			if(!callTarget){
				FieldSymbol f=iface.fields.get(name);
				if(f!=null) return f;
			}
			FunctionSymbol m=findMethod(iface.methods,name,argc,true);
			if(m!=null) return m;
			if(callTarget){
				FieldSymbol f=iface.fields.get(name);
				if(f!=null) return f;
			}
			Symbol deep=findInInterfaces(p,iface,name,argc,callTarget,visited);
			if(deep!=null) return deep;
		}
		return null;
	}
	/**
	 * 按原始名找方法。{@code argc >= 0} 时优先参数个数相同的重载；
	 * 找不到同参数个数的再退回第一个同名方法（LSP 跳转不追求重载精确性）。
	 */
	private static FunctionSymbol findMethod(Map<String,FunctionSymbol> methods,String name,
											 int argc,boolean instanceOnly){
		if(methods==null||name==null) return null;
		FunctionSymbol loose=null;
		for(FunctionSymbol m: methods.values()){
			if(m==null||!name.equals(m.originalName)) continue;
			if(instanceOnly&&m.isStatic) continue;
			if(argc<0||m.params.size()==argc) return m;
			if(loose==null) loose=m;
		}
		return loose;
	}
	// ============================================================
	// 接收者类型
	// ============================================================
	private static TypeSymbol inferType(StdTranslateDict dict,NiuUuLSPProjectInfo p,ASTNode expr,Set<ASTNode> visiting){
		if(expr==null) return null;
		if(!visiting.add(expr)) return null;
		try{
			if(expr instanceof Identifier) return typeOfIdentifier(dict,p,(Identifier)expr,visiting);
			if(expr instanceof ThisValue) return ownerType(p,expr);
			if(expr instanceof NewExpr ne) return typeInfoToType(dict,p,ne.type,expr);
			if(expr instanceof MemberAccessExpr ma) return typeOfMemberAccess(dict,p,ma,visiting);
			if(expr instanceof FunctionCall fc) return typeOfFunctionCall(dict,p,fc);
			if(expr instanceof StaticCast sc) return typeInfoToType(dict,p,sc.type,expr);
			if(expr instanceof SubscriptExpr se) return elementTypeOf(dict,p,se.array);
			if(expr instanceof TernaryExpr te){
				TypeSymbol a=inferType(dict,p,te.trueExpr,visiting);
				if(a!=null) return a;
				return inferType(dict,p,te.falseExpr,visiting);
			}
			if(expr instanceof StringLiteral) return p.findTypeByName(dict.req(StdTranslateDict.K_STRING_NAME),expr);
			if(expr instanceof NumberLiteral nl){
				String t=numberTypeName(nl);
				return t!=null?p.findTypeByName(t,expr):null;
			}
			return null;
		}finally{
			visiting.remove(expr);
		}
	}
	private static TypeSymbol typeOfIdentifier(StdTranslateDict dict,NiuUuLSPProjectInfo p,Identifier id,Set<ASTNode> visiting){
		// `I1.this` 里的 this 不是值；调用方已单独处理限定父接口
		if(id.resolvedType!=null){
			TypeSymbol t=typeInfoToType(dict,p,id.resolvedType,id);
			if(t!=null) return t;
		}
		Symbol sym=id.resolvedSymbol;
		if(sym==null&&id.scope!=null) sym=id.scope.resolve(id.value);
		TypeSymbol t=typeOfSymbol(dict,p,sym,id,visiting);
		if(t!=null) return t;
		// 最后才猜类型名：接收者若真是类型，静态访问分支已经先处理过了
		return p.findTypeByName(id.value,id);
	}
	private static TypeSymbol typeOfMemberAccess(StdTranslateDict dict,NiuUuLSPProjectInfo p,MemberAccessExpr ma,
												 Set<ASTNode> visiting){
		// I1.this / this
		TypeSymbol qualified=qualifiedThisType(p,ma);
		if(qualified!=null) return qualified;
		if(ma.member!=null&&"this".equals(ma.member.value)) return ownerType(p,ma);
		// S2 已把方法/字段的返回类型写进 member.resolvedType
		if(ma.member!=null&&ma.member.resolvedType!=null){
			TypeSymbol t=typeInfoToType(dict,p,ma.member.resolvedType,ma);
			if(t!=null) return t;
		}
		Symbol sym=resolve(dict,p,ma);
		if(sym instanceof FieldSymbol fs){
			return typeFromDeclaredType(dict,p,fs.typeName,sym.declaration,ma,visiting);
		}
		if(sym instanceof FunctionSymbol fn) return typeFromName(dict,p,fn.returnType,ma);
		return null;
	}
	private static TypeSymbol typeOfFunctionCall(StdTranslateDict dict,NiuUuLSPProjectInfo p,FunctionCall fc){
		// 方法调用：S2 通常把返回类型写在 member.resolvedType
		if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedType!=null){
			TypeSymbol t=typeInfoToType(dict,p,ma.member.resolvedType,fc);
			if(t!=null) return t;
		}
		Symbol sym=p.extractSymbol(fc.callee);
		if(sym instanceof FunctionSymbol fn) return typeFromName(dict,p,fn.returnType,fc);
		return null;
	}
	private static TypeSymbol elementTypeOf(StdTranslateDict dict,NiuUuLSPProjectInfo p,ASTNode array){
		// 先看 TypeInfo 的 isArr / templateArgs
		TypeInfo ti=resolvedTypeInfoOf(array);
		if(ti!=null){
			if(ti.isArr){
				if(ti.templateTypeName!=null&&!ti.templateTypeName.isEmpty()){
					return typeInfoToType(dict,p,ti.templateTypeName.get(0),array);
				}
				if(ti.name!=null) return p.findTypeByName(ti.name.value,array);
			}
			String raw=typeNameOfTypeInfo(ti);
			String elem=elementTypeName(dict,raw);
			if(elem!=null) return p.findTypeByName(elem,array);
		}
		String raw=typeNameOfExpr(dict,p,array);
		String elem=elementTypeName(dict,raw);
		return elem!=null?p.findTypeByName(elem,array):null;
	}
	private static TypeInfo resolvedTypeInfoOf(ASTNode expr){
		if(expr instanceof Identifier id) return id.resolvedType;
		if(expr instanceof MemberAccessExpr ma) return ma.member!=null?ma.member.resolvedType:null;
		if(expr instanceof FunctionCall fc&&fc.callee instanceof MemberAccessExpr ma){
			return ma.member!=null?ma.member.resolvedType:null;
		}
		if(expr instanceof NewExpr ne) return ne.type;
		if(expr instanceof StaticCast sc) return sc.type;
		if(expr instanceof SubscriptExpr se) return resolvedTypeInfoOf(se.array);
		return null;
	}
	// ============================================================
	// Symbol / 声明类型
	// ============================================================
	private static TypeSymbol typeOfSymbol(StdTranslateDict dict,NiuUuLSPProjectInfo p,Symbol sym,ASTNode context,
										   Set<ASTNode> visiting){
		if(sym==null) return null;
		if(sym instanceof VariableSymbol v){
			return typeFromDeclaredType(dict,p,v.typeName,sym.declaration,context,visiting);
		}
		if(sym instanceof ParamSymbol ps){
			return typeFromName(dict,p,ps.typeName,context);
		}
		if(sym instanceof FieldSymbol fs){
			return typeFromDeclaredType(dict,p,fs.typeName,sym.declaration,context,visiting);
		}
		if(sym instanceof TypeSymbol ts){
			TypeSymbol real=p.findTypeByName(ts.name!=null?ts.name:ts.simpleName,context);
			return real!=null?real:ts;
		}
		return null;
	}
	private static TypeSymbol typeFromDeclaredType(StdTranslateDict dict,NiuUuLSPProjectInfo p,String typeName,ASTNode decl,
												   ASTNode context,Set<ASTNode> visiting){
		if(typeName!=null&&!typeName.isEmpty()&&!"auto".equals(typeName)){
			TypeSymbol t=typeFromName(dict,p,typeName,context);
			if(t!=null) return t;
		}
		if(decl instanceof ValueDeclarator vd){
			if(vd.type!=null&&vd.type.name!=null&&!"auto".equals(vd.type.name.value)){
				TypeSymbol t=typeInfoToType(dict,p,vd.type,decl);
				if(t!=null) return t;
			}
			// auto / 未回填：从初始化器推断
			if(vd.initializer!=null) return inferType(dict,p,vd.initializer,visiting);
		}
		if(decl instanceof Parameter param) return typeInfoToType(dict,p,param.type,decl);
		if(decl instanceof TypeInfo ti) return typeInfoToType(dict,p,ti,decl);
		return null;
	}
	// ============================================================
	// 类型名 / TypeInfo
	// ============================================================
	private static TypeSymbol typeFromName(StdTranslateDict dict,NiuUuLSPProjectInfo p,String raw,ASTNode context){
		String base=baseTypeName(dict,raw);
		if(base==null||base.isEmpty()) return null;
		return p.findTypeByName(base,context);
	}
	private static TypeSymbol typeInfoToType(StdTranslateDict dict,NiuUuLSPProjectInfo p,TypeInfo ti,ASTNode context){
		if(ti==null||ti.funcType!=null) return null;
		return typeFromName(dict,p,typeNameOfTypeInfo(ti),context);
	}
	/**
	 * 基础类型名：`Array<int>`→`Array`、`int[]`→`Array`、`byte*`→`byte`、`T&`→`T`。
	 */
	private static String baseTypeName(StdTranslateDict dict,String raw){
		if(raw==null) return null;
		String s=raw.trim();
		if(s.isEmpty()) return null;
		if(s.endsWith("[]")) return dict.req(StdTranslateDict.K_ARRAY_NAME);
		int cut=s.length();
		int star=s.indexOf('*');
		if(star>=0) cut=star;
		int amp=s.indexOf('&');
		if(amp>=0&&amp<cut) cut=amp;
		s=s.substring(0,cut);
		return stripGenerics(s);
	}
	/**
	 * 表达式类型名字符串（用于下标取元素类型）。
	 */
	private static String typeNameOfExpr(StdTranslateDict dict,NiuUuLSPProjectInfo p,ASTNode expr){
		if(expr==null) return null;
		if(expr instanceof Identifier id){
			if(id.resolvedType!=null){
				String t=typeNameOfTypeInfo(id.resolvedType);
				if(t!=null) return t;
			}
			Symbol sym=id.resolvedSymbol;
			if(sym==null&&id.scope!=null) sym=id.scope.resolve(id.value);
			if(sym instanceof VariableSymbol v) return v.typeName;
			if(sym instanceof ParamSymbol ps) return ps.typeName;
			if(sym instanceof FieldSymbol fs) return fs.typeName;
			return null;
		}
		if(expr instanceof MemberAccessExpr ma){
			if(ma.member!=null&&ma.member.resolvedType!=null) return typeNameOfTypeInfo(ma.member.resolvedType);
			Symbol sym=resolve(dict,p,ma);
			if(sym instanceof FieldSymbol fs) return fs.typeName;
			if(sym instanceof FunctionSymbol fn) return fn.returnType;
			return null;
		}
		if(expr instanceof FunctionCall fc){
			if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedType!=null){
				return typeNameOfTypeInfo(ma.member.resolvedType);
			}
			Symbol sym=p.extractSymbol(fc.callee);
			if(sym instanceof FunctionSymbol fn) return fn.returnType;
			return null;
		}
		if(expr instanceof NewExpr ne) return typeNameOfTypeInfo(ne.type);
		if(expr instanceof StaticCast sc) return typeNameOfTypeInfo(sc.type);
		if(expr instanceof SubscriptExpr se){
			String arr=typeNameOfExpr(dict,p,se.array);
			return elementTypeName(dict,arr);
		}
		if(expr instanceof TernaryExpr te){
			String a=typeNameOfExpr(dict,p,te.trueExpr);
			if(a!=null) return a;
			return typeNameOfExpr(dict,p,te.falseExpr);
		}
		if(expr instanceof StringLiteral) return dict.req(StdTranslateDict.K_STRING_NAME);
		if(expr instanceof NumberLiteral nl) return numberTypeName(nl);
		return null;
	}
	private static String elementTypeName(StdTranslateDict dict,String raw){
		if(raw==null) return null;
		String s=raw.trim();
		if(s.endsWith("[]")) return s.substring(0,s.length()-2);
		String arrayName=dict.req(StdTranslateDict.K_ARRAY_NAME);
		if(s.startsWith(arrayName+"<")&&s.endsWith(">")){
			return s.substring(arrayName.length()+1,s.length()-1);
		}
		return null;
	}
	private static String numberTypeName(NumberLiteral nl){
		if(nl==null) return null;
		if(nl.numberType!=null){
			return switch(nl.numberType){
				case BIG_INTEGER -> "BigInteger";
				case BIG_DECIMAL -> "BigDecimal";
				case FLOAT -> "float";
				case LONG -> "long";
				case DOUBLE -> "double";
				default -> "int";
			};
		}
		String v=nl.value==null?"":nl.value;
		if(v.endsWith("L")||v.endsWith("l")) return "long";
		if(v.endsWith("f")||v.endsWith("F")) return "float";
		if(v.contains(".")||v.contains("e")||v.contains("E")) return "double";
		if(v.endsWith("N")||v.endsWith("n")) return "BigInteger";
		if(v.endsWith("M")||v.endsWith("m")) return "BigDecimal";
		return "int";
	}
	// ============================================================
	// this / 静态接收者 / 工具
	// ============================================================
	/**
	 * `I1.this` → I1；不是限定 this 返回 null。
	 */
	private static TypeSymbol qualifiedThisType(NiuUuLSPProjectInfo p,ASTNode object){
		if(!(object instanceof MemberAccessExpr inner)) return null;
		if(inner.member==null||!"this".equals(inner.member.value)) return null;
		if(!(inner.object instanceof Identifier qid)||qid.value==null) return null;
		return p.findTypeByName(qid.value,inner);
	}
	/**
	 * 表达式是否是类型名（`System` / `MyEnum` / `Array<byte>`），是则返回类型。
	 */
	private static TypeSymbol typeOfTypeExpression(StdTranslateDict dict,NiuUuLSPProjectInfo p,ASTNode object){
		if(object==null) return null;
		if(object instanceof TypeInfo ti) return typeInfoToType(dict,p,ti,object);
		if(!(object instanceof Identifier id)) return null;
		// 作用域里有同名值 → 不是类型名
		if(id.scope!=null){
			Symbol s=id.scope.resolve(id.value);
			if(s instanceof VariableSymbol||s instanceof ParamSymbol||s instanceof FieldSymbol) return null;
			if(s instanceof TypeSymbol ts){
				TypeSymbol real=p.findTypeByName(ts.name!=null?ts.name:id.value,id);
				return real!=null?real:ts;
			}
		}
		if(id.resolvedSymbol instanceof TypeSymbol ts){
			TypeSymbol real=p.findTypeByName(ts.name!=null?ts.name:id.value,id);
			return real!=null?real:ts;
		}
		if(id.resolvedSymbol==null){
			return p.findTypeByName(id.value,id);
		}
		return null;
	}
	/**
	 * `this` 所在的类/结构体/接口。
	 */
	private static TypeSymbol ownerType(NiuUuLSPProjectInfo p,ASTNode node){
		if(node==null) return null;
		for(Scope s=node.scope;s!=null;s=s.getParent()){
			String name=typeNameOfDecl(s.scopeNode);
			if(name!=null) return p.findTypeByName(name,node);
		}
		for(ASTNode cur=node.parent;cur!=null;cur=cur.parent){
			String name=typeNameOfDecl(cur);
			if(name!=null) return p.findTypeByName(name,cur);
		}
		return null;
	}
	private static boolean isCallTarget(MemberAccessExpr ma){
		ASTNode parent=ma.parent;
		return parent instanceof FunctionCall fc&&fc.callee==ma;
	}
	private static int argCount(MemberAccessExpr ma){
		ASTNode parent=ma.parent;
		if(parent instanceof FunctionCall fc&&fc.args!=null) return fc.args.args.size();
		return -1;
	}
	private static String typeKey(TypeSymbol t){
		String file=t.declaration!=null?fileNameOf(t.declaration.scope):null;
		return (t.name!=null?t.name:"")+"@"+(file!=null?file:"");
	}
}
