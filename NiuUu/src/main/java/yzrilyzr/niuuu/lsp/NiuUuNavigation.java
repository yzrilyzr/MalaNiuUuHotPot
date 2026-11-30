package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.Symbol;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Pair;

import java.util.*;

import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.fileNameOf;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfDecl;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfTypeInfo;
import static yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag;

/**
 * LSP 跳转目标解析：Declaration / Definition / Implementation。
 *
 * <p>语义（与 malabehavior「面向对象 class & interface」一致）：
 * <ul>
 *   <li><b>普通函数 / 类方法 / 结构体方法</b>：声明、定义、实现完全合一，
 *       都指向同一个函数声明节点；</li>
 *   <li><b>接口纯虚方法</b>（{@code virtual fn f();}）：只有声明，没有实现。
 *       声明/定义回落到接口方法声明，实现找所有实现类/子接口里的方法体；</li>
 *   <li><b>接口默认虚方法</b>（{@code virtual fn f(){...}}）：接口自己有一份默认实现，
 *       实现类可以 {@code override}。实现返回「接口默认实现 + 所有覆盖实现」；</li>
 *   <li><b>接口 final 方法</b>（{@code fn f(){...}}，不带 virtual）：接口自己有实现，
 *       实现类不可覆盖。实现只返回接口自己的这个方法。</li>
 * </ul>
 */
public final class NiuUuNavigation{
	private NiuUuNavigation(){}
	// ============================================================
	// 对外入口
	// ============================================================
	/**
	 * textDocument/declaration：跳到声明。
	 * 对普通函数/类方法与 definition 完全一致；对接口方法也落在接口声明上。
	 */
	public static List<Location> declaration(NiuUuLSPProjectInfo p,SourceScope fileScope,
											 String fileName,Position position){
		List<Location> results=new ArrayList<>();
		ASTNode node=nodeAt(fileScope,position);
		if(node==null) return results;
		addLocation(p,p.resolveDeclaration(node),results,fileName);
		return results;
	}
	// ============================================================
	// 符号 / 类型解析
	// ============================================================
	private static ASTNode nodeAt(SourceScope fileScope,Position position){
		if(fileScope==null||position==null) return null;
		Pair<Scope,ASTNode> pair=fileScope.findNodeInSource(position.getLine(),
															position.getCharacter());
		return pair.second;
	}
	// ============================================================
	// Location
	// ============================================================
	private static void addLocation(NiuUuLSPProjectInfo p,ASTNode decl,List<Location> results,
									String fallbackFile){
		Location loc=buildLocation(decl,fallbackFile);
		if(loc==null) return;
		for(Location existing: results){
			if(existing.getUri().equals(loc.getUri())
			   &&existing.getRange().getStart().equals(loc.getRange().getStart())
			   &&existing.getRange().getEnd().equals(loc.getRange().getEnd())) return;
		}
		results.add(loc);
	}
	// ============================================================
	// 函数实现
	// ============================================================
	private static Location buildLocation(ASTNode decl,String fallbackFile){
		if(decl==null) return null;
		Token token=decl.srcToken;
		if(token==null) return null;
		Range range=new Range(new Position(token.sourceStartLine,token.sourceStartLineCol),
							  new Position(token.sourceEndLine,token.sourceEndLineCol));
		String declFile=fileNameOf(decl.scope);
		if(declFile==null) declFile=fallbackFile;
		return new Location(toFileUri(declFile+".mala"),range);
	}
	/**
	 * 把文件路径转成 file:// URI。
	 */
	private static String toFileUri(String path){
		if(path==null) return "";
		if(path.startsWith("file://")) return path;
		String normalized=path.replace('\\','/');
		if(normalized.startsWith("/")) return "file://"+normalized;
		return "file:///"+normalized;
	}
	/**
	 * textDocument/definition：跳到定义。
	 * 纯虚接口方法没有函数体，此时与 declaration 一样回落到接口声明。
	 */
	public static List<Location> definition(NiuUuLSPProjectInfo p,SourceScope fileScope,
											String fileName,Position position){
		List<Location> results=new ArrayList<>();
		ASTNode node=nodeAt(fileScope,position);
		if(node==null) return results;
		addLocation(p,p.resolveDeclaration(node),results,fileName);
		return results;
	}
	/**
	 * textDocument/implementation：跳到实现。
	 */
	public static List<Location> implementation(NiuUuLSPProjectInfo p,SourceScope fileScope,
												String fileName,Position position){
		List<Location> results=new ArrayList<>();
		ASTNode node=nodeAt(fileScope,position);
		if(node==null) return results;
		FunctionSymbol fn=functionSymbolAt(p,node);
		if(fn!=null){
			collectFunctionImplementations(p,fn,node,results,fileName);
			return results;
		}
		TypeSymbol ts=typeSymbolAt(p,node);
		if(ts!=null) collectTypeImplementations(p,ts,results,fileName);
		return results;
	}
	/**
	 * 普通函数 / 类方法：完全合一（只返回自己）。
	 * 接口方法：按纯虚 / 默认虚 / final 三种形态区分。
	 */
	private static void collectFunctionImplementations(NiuUuLSPProjectInfo p,FunctionSymbol fn,
													   ASTNode context,List<Location> results,
													   String fallbackFile){
		TypeSymbol owner=ownerTypeOf(p,fn,context);
		if(owner==null||!owner.isInterface){
			// 普通函数 / 类方法 / 结构体方法：声明、定义、实现是同一个位置
			addLocation(p,fn.declaration,results,fallbackFile);
			return;
		}
		FunctionDecl fd=fn.declaration instanceof FunctionDecl d?d:null;
		if(fd==null){
			addLocation(p,fn.declaration,results,fallbackFile);
			return;
		}
		boolean pure=fd.code==null;
		boolean virtual=hasModifierFlag(fd,"virtual");
		if(pure){
			// 纯虚：接口自己只有声明，实现分布在实现类 / 子接口里
			collectOverrideBodies(p,owner,fn,results,fallbackFile);
			return;
		}
		if(!virtual){
			// final（接口里不带 virtual 且有方法体）：实现类不可覆盖
			addLocation(p,fd,results,fallbackFile);
			return;
		}
		// 默认虚：接口自己有一份默认实现，同时允许实现类覆盖
		addLocation(p,fd,results,fallbackFile);
		collectOverrideBodies(p,owner,fn,results,fallbackFile);
	}
	/**
	 * 收集所有「实现了 target 接口」的类型里的同签名方法体。
	 * <p>纯虚方法、默认虚方法都走这里；纯虚的重声明（无方法体）不会被当成实现。
	 */
	private static void collectOverrideBodies(NiuUuLSPProjectInfo p,TypeSymbol owner,
											  FunctionSymbol fn,List<Location> results,
											  String fallbackFile){
		// 泛型接口 `Box<T>{ fn set(v: T); }` 与实现类 `IntBox: Box<int>{ fn set(v: int); }`
		// 的声明文本不同（T vs int），但仍是同一个方法。只在接口带模板参数时放宽，
		// 避免把普通重载（`f(String)` / `f(int)`）误当成同一方法。
		boolean loose=owner!=null&&!owner.templateParams.isEmpty();
		for(TypeSymbol ts: p.allTypes()){
			if(sameTypeSymbol(ts,owner)) continue;
			if(!typeImplements(p,ts,owner,new HashSet<>())) continue;
			for(FunctionSymbol m: ts.methods.values()){
				if(m.isStatic||!sameSignature(m,fn,loose)) continue;
				// 只收**显式 override** 的实现：Mala 规定实现/覆盖接口方法必须写 override，
				// 同签名的普通方法（编译错误 / 恰好同名）不算实现。
				if(!isOverride(m)) continue;
				if(!hasBody(m)) continue;
				addLocation(p,m.declaration,results,fallbackFile);
			}
		}
	}
	// ============================================================
	// 类型实现
	// ============================================================
	private static void collectTypeImplementations(NiuUuLSPProjectInfo p,TypeSymbol ts,
												   List<Location> results,String fallbackFile){
		if(ts.isInterface){
			// 接口声明 → 所有实现它的类 / 结构体（结构体不能实现接口，实际只有类）
			for(TypeSymbol t: p.allTypes()){
				if(t.isInterface||t.isEnum) continue;
				if(!typeImplements(p,t,ts,new HashSet<>())) continue;
				addLocation(p,t.declaration,results,fallbackFile);
			}
			// 接口声明 → 该接口（含父接口）所有方法的 override 实现位置
			collectInterfaceMethodImplementations(p,ts,results,fallbackFile,new HashSet<>());
			return;
		}
		// 类 / 结构体 → 它实现（含祖先）的所有接口
		collectImplementedInterfaces(p,ts,results,fallbackFile,new HashSet<>());
	}
	/**
	 * 接口类型级的「查找所有实现」：遍历该接口（含父接口）声明的每个方法，
	 * 把同签名 override 的实现位置全部收进来。
	 * <p>纯虚方法只收实现类/子接口的方法体；默认虚方法再带上接口自己的默认实现；
	 * final 方法没有 override，只保留接口自身（{@link #collectFunctionImplementations} 已处理）。
	 */
	private static void collectInterfaceMethodImplementations(NiuUuLSPProjectInfo p,TypeSymbol iface,
															  List<Location> results,String fallbackFile,
															  Set<String> visited){
		if(iface==null||!iface.isInterface) return;
		if(!visited.add(typeKey(iface))) return;
		for(FunctionSymbol m: iface.methods.values()){
			if(m.isStatic) continue;
			collectFunctionImplementations(p,m,iface.declaration,results,fallbackFile);
		}
		for(String parentName: iface.interfaces){
			String base=stripGenerics(parentName);
			if(base==null) continue;
			TypeSymbol parent=p.findTypeByName(base,iface.declaration);
			if(parent!=null&&parent.isInterface){
				collectInterfaceMethodImplementations(p,parent,results,fallbackFile,visited);
			}
		}
	}
	private static void collectImplementedInterfaces(NiuUuLSPProjectInfo p,TypeSymbol ts,
													 List<Location> results,String fallbackFile,
													 Set<String> visited){
		for(String ifaceName: ts.interfaces){
			String base=stripGenerics(ifaceName);
			if(base==null) continue;
			TypeSymbol iface=p.findTypeByName(base,ts.declaration);
			if(iface==null||!iface.isInterface) continue;
			if(!visited.add(typeKey(iface))) continue;
			addLocation(p,iface.declaration,results,fallbackFile);
			collectImplementedInterfaces(p,iface,results,fallbackFile,visited);
		}
	}
	/**
	 * 当前位置对应的函数符号。除了调用点，也处理「光标停在方法声明的名字上」——
	 * 方法名 Identifier 不一定在 S1 里绑定到 TypeSymbol.methods 的符号，需要按声明节点反查。
	 */
	private static FunctionSymbol functionSymbolAt(NiuUuLSPProjectInfo p,ASTNode node){
		if(node==null) return null;
		Symbol sym=p.extractSymbol(node);
		if(sym instanceof FunctionSymbol fn) return canonicalFunction(p,fn);
		if(node instanceof FunctionDecl fd) return functionByDeclaration(p,fd);
		if(node instanceof ConstructorFuncDecl cd) return functionByDeclaration(p,cd);
		if(node instanceof DestructorFuncDecl dd) return functionByDeclaration(p,dd);
		if(node instanceof Identifier id){
			if(id.parent instanceof FunctionDecl fd&&fd.name==id){
				return functionByDeclaration(p,fd);
			}
			if(id.parent instanceof ConstructorFuncDecl cd&&cd.name==id){
				return functionByDeclaration(p,cd);
			}
			if(id.parent instanceof DestructorFuncDecl dd&&dd.name==id){
				return functionByDeclaration(p,dd);
			}
		}
		return null;
	}
	/**
	 * 按声明节点找**符号表里的那个** FunctionSymbol。
	 * ScopeBuilder 建作用域时会造一份只有名字/声明的临时 FunctionSymbol（ownerType/params 为空），
	 * 光标停在声明名字上时拿到的可能是它；这里统一换成 S1 收集的正式符号。
	 */
	private static FunctionSymbol canonicalFunction(NiuUuLSPProjectInfo p,FunctionSymbol fn){
		if(fn==null) return null;
		FunctionSymbol byDecl=functionByDeclaration(p,fn.declaration);
		return byDecl!=null?byDecl:fn;
	}
	// ============================================================
	// 接口 / 签名判断
	// ============================================================
	private static FunctionSymbol functionByDeclaration(NiuUuLSPProjectInfo p,ASTNode decl){
		if(decl==null) return null;
		for(TypeSymbol ts: p.allTypes()){
			for(FunctionSymbol m: ts.methods.values()){
				if(m.declaration==decl) return m;
			}
			for(FunctionSymbol m: ts.staticMethods.values()){
				if(m.declaration==decl) return m;
			}
		}
		NiuUuSymbolTable st=p.symbolTableFor(fileNameOf(decl.scope));
		if(st!=null){
			for(FunctionSymbol f: st.getAllFunctions()){
				if(f.declaration==decl) return f;
			}
		}
		return null;
	}
	/**
	 * 当前位置对应的类型符号。
	 */
	private static TypeSymbol typeSymbolAt(NiuUuLSPProjectInfo p,ASTNode node){
		if(node==null) return null;
		Symbol sym=p.extractSymbol(node);
		if(sym instanceof TypeSymbol ts){
			// ScopeBuilder / ProjectScope 里的类型可能只有名字（没有 isInterface/成员），
			// 统一换成 S1 的正式符号。
			return p.findTypeByName(ts.name!=null?ts.name:ts.simpleName,node);
		}
		if(node instanceof TypeInfo ti&&ti.name!=null){
			return p.findTypeByName(typeNameOfTypeInfo(ti),node);
		}
		if(node instanceof ClassDecl cd) return p.findTypeByName(cd.name.name.value,node);
		if(node instanceof StructDecl sd) return p.findTypeByName(sd.name.name.value,node);
		if(node instanceof InterfaceDecl id) return p.findTypeByName(id.name.name.value,node);
		if(node instanceof EnumDecl ed) return p.findTypeByName(ed.name.value,node);
		if(node instanceof Identifier id){
			String name=null;
			ASTNode parent=id.parent;
			if(parent instanceof ClassDecl cd&&cd.name!=null&&cd.name.name==id) name=cd.name.name.value;
			else if(parent instanceof StructDecl sd&&sd.name!=null&&sd.name.name==id) name=sd.name.name.value;
			else if(parent instanceof InterfaceDecl itf&&itf.name!=null&&itf.name.name==id) name=itf.name.name.value;
			else if(parent instanceof EnumDecl en&&en.name==id) name=en.name.value;
			if(name!=null) return p.findTypeByName(name,node);
		}
		return null;
	}
	/**
	 * 函数符号所属的类型。优先按 ownerType 查，查不到再从声明的父链上找类型声明。
	 */
	private static TypeSymbol ownerTypeOf(NiuUuLSPProjectInfo p,FunctionSymbol fn,ASTNode context){
		if(fn==null) return null;
		if(fn.ownerType!=null){
			String base=stripGenerics(fn.ownerType);
			// 必须用 findTypeByName：symbolTableGetType 跨文件时可能拿到 ScopeBuilder 空壳
			TypeSymbol t=p.findTypeByName(base,context);
			if(t==null) t=p.symbolTableGetType(base,context);
			if(t!=null) return t;
		}
		ASTNode decl=fn.declaration;
		if(decl!=null){
			for(ASTNode cur=decl.parent;cur!=null;cur=cur.parent){
				String name=typeNameOfDecl(cur);
				if(name==null) continue;
				TypeSymbol t=p.findTypeByName(name,cur);
				if(t==null) t=p.symbolTableGetType(name,cur);
				if(t!=null) return t;
			}
		}
		return null;
	}
	/**
	 * 类型是否（直接或间接）实现了目标接口。
	 */
	private static boolean typeImplements(NiuUuLSPProjectInfo p,TypeSymbol type,TypeSymbol target,
										  Set<String> visited){
		if(type==null||target==null) return false;
		if(sameTypeSymbol(type,target)) return true;
		if(!visited.add(typeKey(type))) return false;
		for(String ifaceName: type.interfaces){
			String base=stripGenerics(ifaceName);
			if(base==null) continue;
			TypeSymbol iface=p.findTypeByName(base,type.declaration);
			if(iface==null) continue;
			if(sameTypeSymbol(iface,target)) return true;
			if(iface.isInterface&&typeImplements(p,iface,target,visited)) return true;
		}
		return false;
	}
	private static boolean sameTypeSymbol(TypeSymbol a,TypeSymbol b){
		if(a==null||b==null) return false;
		if(a==b) return true;
		if(a.declaration!=null&&a.declaration==b.declaration) return true;
		String fa=a.declaration!=null?fileNameOf(a.declaration.scope):null;
		String fb=b.declaration!=null?fileNameOf(b.declaration.scope):null;
		return Objects.equals(a.name,b.name)&&Objects.equals(fa,fb);
	}
	private static String typeKey(TypeSymbol t){
		String file=t.declaration!=null?fileNameOf(t.declaration.scope):null;
		return (t.name!=null?t.name:"")+"@"+(file!=null?file:"");
	}
	/**
	 * 方法名 + 形参类型（规范化）相同即视为同一方法；返回类型不参与。
	 *
	 * @param loose 泛型接口的宽松匹配：只比名字与参数个数（`T` vs `int` 视为同一方法）
	 */
	private static boolean sameSignature(FunctionSymbol a,FunctionSymbol b,boolean loose){
		if(a==null||b==null) return false;
		if(a.originalName==null||!a.originalName.equals(b.originalName)) return false;
		if(a.params.size()!=b.params.size()) return false;
		for(int i=0;i<a.params.size();i++){
			String ta=normalizeTypeName(a.params.get(i).typeName);
			String tb=normalizeTypeName(b.params.get(i).typeName);
			if(!Objects.equals(ta,tb)) return loose;
		}
		return true;
	}
	/**
	 * 是否显式标了 `override`（接口实现/覆盖的唯一合法标记）。
	 */
	private static boolean isOverride(FunctionSymbol fn){
		return fn!=null&&fn.declaration instanceof FunctionDecl fd
			   &&hasModifierFlag(fd,"override");
	}
	/**
	 * 有没有实现（方法体；native 由外部实现，也算有实现）。
	 */
	private static boolean hasBody(FunctionSymbol fn){
		if(fn==null) return false;
		if(fn.isNative) return true;
		return fn.declaration instanceof FunctionDecl fd&&fd.code!=null;
	}
}
