package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.ScopeBuilder;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.util.*;

/**
 * AST 级模板函数单态化。
 * <p>
 * 目标：在进入 S3/IR 之前，把模板函数实例展开成**具体 AST 函数**：
 *
 * <pre>
 * 泛型 AST（fn copyOf&lt;T&gt;(T[],int):T[]）
 *   → 深拷贝模板函数体
 *   → 递归替换 TypeInfo / templateTypeName 中的 T
 *   → 重命名成唯一具体函数（__mono_*）
 *   → 重写调用点
 *   → 具体函数重新走 ScopeBuilder/S1/S2
 * </pre>
 * <p>
 * 这样后续所有权/ARC/IR 看到的都是具体类型，不再依赖 IR 的
 * {@code currentTemplateSubst} 猜测。
 */
public class NiuUuASTMonomorphizer{
	private static final int MAX_ROUNDS=64;
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final ProjectScope projectScope;
	private final Logger logger;
	/**
	 * 实例 key → 待注册/已注册实例
	 */
	private final Map<String,PendingInstance> instances=new LinkedHashMap<>();
	/**
	 * 待注册的具体函数（flush 时统一建立新 AST root + 重跑 S1/S2）
	 */
	private final List<PendingInstance> pending=new ArrayList<>();
	private final IdentityHashMap<ASTNode,String> declSource=new IdentityHashMap<>();
	private int counter;
	private int traceCalls;
	private int traceResolvedTpl;
	private int traceNullResolved;
	private int traceShown;
	private int traceHit;
	public NiuUuASTMonomorphizer(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,
								 ProjectScope projectScope,Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.projectScope=projectScope;
		this.logger=logger;
	}
	private static String calleeName(FunctionCall fc){
		if(fc==null||fc.callee==null) return null;
		if(fc.callee instanceof Identifier id) return id.value;
		if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null) return ma.member.value;
		return null;
	}
	private static String safeSource(ASTNode n){
		try{
			return n.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0).replace('\n',' ');
		}catch(RuntimeException e){
			return "<无法打印>";
		}
	}
	/**
	 * 诊断用：模板符号登记的形参类型串。
	 */
	private static String paramTypesOf(FunctionSymbol f){
		List<String> out=new ArrayList<>();
		for(ParamSymbol p: f.params) out.add(p.typeName+(p.isVarArg?"...":""));
		return out.toString();
	}
	/**
	 * 声明是否挂在类/结构体/接口里（成员方法）。
	 */
	private static boolean isMemberDecl(ASTNode decl){
		for(ASTNode p=decl!=null?decl.parent:null;p!=null;p=p.parent){
			if(p instanceof ClassDecl||p instanceof StructDecl||p instanceof InterfaceDecl) return true;
		}
		return false;
	}
	/**
	 * 成员声明所属类型的名字（取最近的类/结构体/接口声明）。
	 */
	private static String declaringTypeName(ASTNode decl){
		for(ASTNode p=decl!=null?decl.parent:null;p!=null;p=p.parent){
			if(p instanceof ClassDecl cd&&cd.name!=null&&cd.name.name!=null){
				return cd.name.name.value;
			}
			if(p instanceof StructDecl sd&&sd.name!=null&&sd.name.name!=null){
				return sd.name.name.value;
			}
			if(p instanceof InterfaceDecl id&&id.name!=null&&id.name.name!=null){
				return id.name.name.value;
			}
		}
		return null;
	}
	/**
	 * 符号是否代表模板方法。跨模块导入的符号 {@code templateParams} 常常是空的
	 * （导出摘要只带类型串），但声明 AST 里的 {@code templateTypeName} 是权威的 ——
	 * 只看 {@code templateParams} 会把 std 的 {@code String.valueOf<T>} 漏掉。
	 */
	private static boolean isTemplateMethodSymbol(FunctionSymbol f){
		if(f==null) return false;
		if(!f.templateParams.isEmpty()) return true;
		return f.declaration instanceof FunctionDecl fd&&!fd.templateTypeName.isEmpty();
	}
	/**
	 * 自由函数模板判据：符号自带模板形参，或声明 AST 上有模板形参（摘要可能丢符号字段）。
	 */
	private static boolean isTemplateFunctionSymbol(FunctionSymbol f){
		if(f==null||f.isTemplateInstance||f.templateSubst!=null) return false;
		if(!f.templateParams.isEmpty()) return true;
		return f.declaration instanceof FunctionDecl fd&&!fd.templateTypeName.isEmpty();
	}
	/**
	 * 跨模块 owner（使用方模块里 std 的类型符号没有 declaration）是否允许 AST 单态化。
	 *
	 * <p>默认放开：IR 的 `emitForeignOwnerTemplateMethods` 会为本模块造出来的实例
	 * 发代码（C-144）。应急回退：`MALA_MONO_FOREIGN=0`；也可只放开指定 owner
	 * （`MALA_MONO_FOREIGN=String,PrintStream`）做二分排查。
	 */
	private static boolean foreignOwnerAllowed(String ownerType){
		String v=System.getenv("MALA_MONO_FOREIGN");
		if("0".equals(v)||"none".equals(v)) return false;
		if(v==null||v.isEmpty()||"1".equals(v)||"all".equals(v)) return true;
		if(ownerType==null) return false;
		for(String s: v.split(",")){
			if(ownerType.equals(s.trim())) return true;
		}
		return false;
	}
	/**
	 * 诊断用：调用点所在的最外层类型/函数声明名（区分「模板定义体」与「已具体化实例体」）。
	 */
	private static String enclosingDeclOf(ASTNode n){
		String owner=null;
		for(ASTNode p=n!=null?n.parent:null;p!=null;p=p.parent){
			if(p instanceof ClassDecl cd&&cd.name!=null&&cd.name.name!=null){
				String base=cd.name.name.value;
				boolean tpl=cd.name.templateTypeName!=null&&!cd.name.templateTypeName.isEmpty();
				return base+(tpl?"<template>":"")+(owner!=null?"#"+owner:"");
			}
			if(p instanceof StructDecl sd&&sd.name!=null&&sd.name.name!=null){
				boolean tpl=sd.name.templateTypeName!=null&&!sd.name.templateTypeName.isEmpty();
				return sd.name.name.value+(tpl?"<template>":"")+(owner!=null?"#"+owner:"");
			}
			if(p instanceof InterfaceDecl id&&id.name!=null&&id.name.name!=null){
				boolean tpl=id.name.templateTypeName!=null&&!id.name.templateTypeName.isEmpty();
				return id.name.name.value+(tpl?"<template>":"")+(owner!=null?"#"+owner:"");
			}
			if(owner==null&&p instanceof FunctionDecl fd&&fd.name!=null){
				owner=fd.name.value;
			}
		}
		return owner!=null?("自由函数#"+owner):"<顶层>";
	}
	/**
	 * 收集 AST 里 __Closure_make_* 形式的 FunctionCall callee 名。
	 */
	private static void collectClosureMakers(ASTNode n,Set<String> out){
		if(n==null) return;
		if(n instanceof FunctionCall fc&&fc.callee instanceof Identifier id
		   &&id.value!=null&&id.value.startsWith("__Closure_make_")) out.add(id.value);
		for(ASTNode c: n.getChildren()) collectClosureMakers(c,out);
	}
	/**
	 * 递归替换 AST 里所有 Identifier.value / TypeInfo.name.value 等于 oldName 的引用。
	 */
	private static void replaceClosureTypeName(ASTNode n,String oldName,String newName){
		if(n==null) return;
		if(n instanceof Identifier id&&oldName.equals(id.value)) id.value=newName;
		else if(n instanceof TypeInfo ti&&ti.name!=null&&oldName.equals(ti.name.value)) ti.name.value=newName;
		for(ASTNode c: n.getChildren()) replaceClosureTypeName(c,oldName,newName);
	}
	private static void unify(String param,String arg,Map<String,String> subst,Set<String> params){
		if(param==null||arg==null) return;
		param=stripQualifiers(param);
		arg=stripQualifiers(arg);
		if(params.contains(param)){
			String old=subst.get(param);
			if(old==null) subst.put(param,arg);
			else subst.put(param,mergeTypes(old,arg));
			return;
		}
		String pin=arrayInner(param);
		String ain=arrayInner(arg);
		if(pin!=null&&ain!=null){
			unify(pin,ain,subst,params);
			return;
		}
		int pLt=topLevelGenericStart(param);
		int aLt=topLevelGenericStart(arg);
		if(pLt>0&&aLt>0&&param.endsWith(">")&&arg.endsWith(">")
		   &&param.substring(0,pLt).equals(arg.substring(0,aLt))){
			List<String> ps=splitArgs(param.substring(pLt+1,param.length()-1));
			List<String> as=splitArgs(arg.substring(aLt+1,arg.length()-1));
			for(int i=0;i<ps.size()&&i<as.size();i++) unify(ps.get(i),as.get(i),subst,params);
		}
	}
	private static String mergeTypes(String a,String b){
		if(a.equals(b)) return a;
		String na=CodeUtil.normalizeTypeName(stripQualifiers(a));
		String nb=CodeUtil.normalizeTypeName(stripQualifiers(b));
		if(na.equals(nb)) return na;
		int ra=numericRank(na), rb=numericRank(nb);
		if(ra>=0&&rb>=0) return ra>=rb?na:nb;
		// 类/接口之间的继承关系需要符号表；这里不做猜测，保留先绑定的具体类型。
		if("auto".equals(na)||"null".equals(na)) return nb;
		if("auto".equals(nb)||"null".equals(nb)) return na;
		return a;
	}
	private static int numericRank(String t){
		return switch(t){
			case "int8" -> 1;
			case "uint8" -> 1;
			case "int16" -> 2;
			case "uint16" -> 2;
			case "int32" -> 3;
			case "uint32" -> 3;
			case "int64" -> 4;
			case "uint64" -> 4;
			case "float32" -> 5;
			case "float64" -> 6;
			default -> -1;
		};
	}
	private static String stripQualifiers(String t){
		t=t.trim();
		while(t.endsWith("&")||t.endsWith("*")) t=t.substring(0,t.length()-1).trim();
		return t;
	}
	private static String arrayInner(String t){
		// 不硬编码数组类名：任意 `Name<E>` 泛型形态都按 E 处理，E[] 同理
		int lt=t.indexOf('<');
		if(lt>0&&t.endsWith(">")) return t.substring(lt+1,t.length()-1);
		if(t.endsWith("[]")) return t.substring(0,t.length()-2);
		return null;
	}
	private static int topLevelGenericStart(String s){
		int depth=0;
		for(int i=s.length()-1;i>=0;i--){
			char c=s.charAt(i);
			if(c=='>') depth++;
			else if(c=='<'){
				depth--;
				if(depth==0) return i;
			}
		}
		return -1;
	}
	private static List<String> splitArgs(String s){
		List<String> out=new ArrayList<>();
		int depth=0, start=0;
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c=='<') depth++;
			else if(c=='>') depth--;
			else if(c==','&&depth==0){
				out.add(s.substring(start,i).trim());
				start=i+1;
			}
		}
		out.add(s.substring(start).trim());
		return out;
	}
	private static boolean mentionsAny(String t,Collection<String> names){
		for(String n: names){
			int i=t.indexOf(n);
			while(i>=0){
				boolean left=i==0||!isIdent(t.charAt(i-1));
				int end=i+n.length();
				boolean right=end==t.length()||!isIdent(t.charAt(end));
				if(left&&right) return true;
				i=t.indexOf(n,i+1);
			}
		}
		return false;
	}
	private static boolean isIdent(char c){
		return Character.isLetterOrDigit(c)||c=='_';
	}
	private static String sanitize(String s){
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			sb.append(Character.isLetterOrDigit(c)||c=='_'?c:'_');
		}
		return sb.toString();
	}
	/**
	 * 检测 AST 子树里是否已经插入过 ARC release（避免第二轮 clone 重复处理）。
	 */
	private static boolean hasArcRelease(ASTNode node){
		if(node==null) return false;
		if(node instanceof FunctionCall fc&&fc.callee instanceof Identifier id
		   &&id.value!=null&&(id.value.equals("__niuuu_release")||id.value.equals("__rel$obj"))){
			return true;
		}
		for(ASTNode c: node.getChildren()) if(hasArcRelease(c)) return true;
		return false;
	}
	public static void substituteTypes(ASTNode node,Map<String,String> subst){
		if(node==null) return;
		if(node instanceof TypeInfo ti){
			substituteTypeInfo(ti,subst);
			return;
		}
		// Identifier 的**推断类型**也要替换：clone 保留的是模板分析期的结果
		// （`a: Array<T>`），S2 重跑只做检查不回填推断 —— 留着 T 会让后续
		// AST Lowering 按 Array<T> 找 operator[]（返回 T&），重载降级漏掉。
		if(node instanceof Identifier id&&id.resolvedType!=null){
			substituteTypeInfo(id.resolvedType,subst);
		}
		if(node instanceof FunctionCall fc){
			for(TypeInfo ti: fc.templateTypeName) substituteTypeInfo(ti,subst);
			// ★ C-173：跨模块导入的模板声明体在导出摘要里已经是 C-153 去糖后的
			// `T(args)`（callee 是 Identifier，不再是 TypeInfo），通用 TypeInfo 替换
			// 够不到它。这里按模板形参名改写构造调用的 callee，否则 IR 发射 mono
			// 实例时会遇到 base=T、符号表查不到 → C-153「构造表达式解析不出类型名」。
			// 带泛型实参的替换值不动（要拆成 callee + templateTypeName，属于另一条路）。
			if(fc.c153ConstructorCall&&fc.callee instanceof Identifier cid
			   &&cid.value!=null&&subst.containsKey(cid.value)){
				String rep=subst.get(cid.value);
				if(rep!=null&&!rep.isEmpty()&&!rep.contains("<")) cid.value=rep;
			}
			// 内建类型实参是 Identifier 形式：__niuuu_sizeof(T) /
			// __niuuu_is_trivially_copyable(T)。模板实例化后必须把 T 换成具体类型，
			// 否则 IR 会按未替换的类型名生成 sizeof/平坦复制判断。
			if(fc.callee instanceof Identifier callee
			   &&("__niuuu_sizeof".equals(callee.value)
				  ||"__niuuu_is_trivially_copyable".equals(callee.value)
				  ||"__niuuu_is_obj_ref".equals(callee.value))
			   &&fc.args!=null){
				for(ASTNode a: fc.args.args){
					if(a instanceof Identifier id&&id.value!=null&&subst.containsKey(id.value)){
						id.value=subst.get(id.value);
					}
				}
			}
		}
		for(ASTNode c: node.getChildren()) substituteTypes(c,subst);
	}
	static void substituteTypeInfo(TypeInfo ti,Map<String,String> subst){
		if(ti==null) return;
		if(ti.name!=null&&ti.name.value!=null){
			if(subst.containsKey(ti.name.value)
			   &&(ti.templateTypeName==null||ti.templateTypeName.isEmpty())){
				applyParsedType(ti,parseTypeInfo(subst.get(ti.name.value)));
			}
			else if(ti.name.value.indexOf('<')>=0){
				String replaced=replaceTypeTokens(ti.name.value,subst);
				if(!replaced.equals(ti.name.value)){
					applyParsedType(ti,parseTypeInfo(replaced));
				}
			}
		}
		if(ti.templateTypeName!=null){
			for(TypeInfo a: ti.templateTypeName) substituteTypeInfo(a,subst);
		}
		if(ti.constraintGroups!=null){
			for(ArrayList<TypeInfo> g: ti.constraintGroups){
				for(TypeInfo a: g) substituteTypeInfo(a,subst);
			}
		}
		if(ti.funcType!=null){
			for(TypeInfo a: ti.funcType.paramTypes) substituteTypeInfo(a,subst);
			substituteTypeInfo(ti.funcType.returnType,subst);
		}
	}
	static void applyParsedType(TypeInfo ti,TypeInfo rep){
		boolean outerArr=ti.isArr;
		boolean outerRef=ti.isRefer;
		boolean outerRaw=ti.isRawPtr;
		int outerPtr=ti.ptrDepth;
		boolean outerExpand=ti.isExpand;
		ti.name=rep.name;
		ti.templateTypeName=rep.templateTypeName;
		ti.funcType=rep.funcType;
		ti.isArr=rep.isArr||outerArr;
		ti.arrLen=rep.isArr?rep.arrLen:ti.arrLen;
		ti.isRefer=rep.isRefer||outerRef;
		ti.isRawPtr=rep.isRawPtr||outerRaw;
		ti.ptrDepth=Math.max(rep.ptrDepth,outerPtr);
		ti.isExpand=rep.isExpand||outerExpand;
		// 类型级 const（如 T=const int 代入 `T*`）修饰的是**当前这个 TypeInfo**
		// （结果 `const int*` = [type=int,isRaw=true,mod=[const]]），不是新建一个嵌套的
		// TypeInfo 当基类型（那会变成 `(const int)*`）——只搬修饰符，不挪 name 层级。
		if(rep.isConst()){
			boolean has=false;
			for(ASTNode m: ti.modifiers){
				if(m instanceof yzrilyzr.niuuu.parser.nodes.Modifier mm
				   &&"const".equals(mm.name)){
					has=true;
					break;
				}
			}
			if(!has){
				yzrilyzr.niuuu.parser.nodes.Modifier cm=new yzrilyzr.niuuu.parser.nodes.Modifier("const");
				cm.setParent(ti);
				ti.modifiers.add(cm);
			}
		}
		ASTUtil.setParentForNodes(ti.modifiers,ti);
	}
	private static String replaceTypeTokens(String s,Map<String,String> subst){
		String out=s;
		for(Map.Entry<String,String> e: subst.entrySet()){
			out=out.replaceAll("(?<![A-Za-z0-9_])"+java.util.regex.Pattern.quote(e.getKey())
							   +"(?![A-Za-z0-9_])",
							   java.util.regex.Matcher.quoteReplacement(e.getValue()));
		}
		return out;
	}
	private static TypeInfo parseTypeInfo(String s){
		TypeInfo t=new TypeInfo();
		if(s==null||s.isBlank()){
			t.name=new Identifier("auto");
			return t;
		}
		s=s.trim();
		// 类型级 const 前缀：`const int` → TypeInfo{name=int,mod=[const]}。
		// 不把 "const int" 当成整体类型名（那会丢修饰且名字带空格）。
		while(s.startsWith("const ")||s.startsWith("const\t")){
			yzrilyzr.niuuu.parser.nodes.Modifier cm=new yzrilyzr.niuuu.parser.nodes.Modifier("const");
			t.modifiers.add(cm);
			s=s.substring(5).trim();
		}
		while(s.endsWith("&")){
			t.isRefer=true;
			s=s.substring(0,s.length()-1).trim();
		}
		while(s.endsWith("*")){
			t.isRawPtr=true;
			t.ptrDepth++;
			s=s.substring(0,s.length()-1).trim();
		}
		while(s.endsWith("[]")){
			t.isArr=true;
			s=s.substring(0,s.length()-2).trim();
		}
		int lt=topLevelGenericStart(s);
		if(lt>0&&s.endsWith(">")){
			t.name=new Identifier(CodeUtil.normalizeTypeName(s.substring(0,lt)));
			for(String a: splitArgs(s.substring(lt+1,s.length()-1))){
				t.templateTypeName.add(parseTypeInfo(a));
			}
		}
		else{
			t.name=new Identifier(CodeUtil.normalizeTypeName(s));
		}
		return t;
	}
	private static boolean isAssign(String op){
		return op.endsWith("=")&&!op.equals("==")&&!op.equals("!=")&&!op.equals("<=")&&!op.equals(">=");
	}
	public void lower(){
		collectDeclSources();
		for(int round=0;round<MAX_ROUNDS;round++){
			for(NiuUuASTRoot root: new ArrayList<>(astRoots)){
				if(root!=null) scan(root);
			}
			scanSymbolBodies();
			if(pending.isEmpty()) break;
			flushPending();
		}
		// flush 期间可能又发现新调用，继续扫描直到稳定。
		for(int round=0;round<MAX_ROUNDS&&!pending.isEmpty();round++){
			flushPending();
			for(NiuUuASTRoot root: new ArrayList<>(astRoots)){
				if(root!=null) scan(root);
			}
			scanSymbolBodies();
		}
		logger.i("模板单态化","AST 级模板函数实例: "+instances.size()
						 +(traceCalls>0?("（调用点 "+traceCalls+"，其中指向模板 "+traceResolvedTpl
										 +"，未解析 "+traceNullResolved+"，单态化接住 "+traceHit+"）"):""));
	}
	/**
	 * 扫符号表里的函数体 —— 单态化产物**不在 AST 树里**。
	 *
	 * <p>S3.0 的 {@code NiuUuASTClassSpecializer} 把类模板实例方法体深拷贝后挂在
	 * {@code TypeSymbol.methods/staticMethods}（{@code FunctionSymbol.declaration} 指向
	 * 具体 AST）；模板函数实例的 `FunctionDecl` 挂在 {@code getAllFunctions()}。
	 * 这些体里的嵌套模板调用（`Array<T>.toString` 里的 `String.valueOf(el)`）原本
	 * 只被 IR 现场实例化 —— mono 的 `scan(astRoots)` 走不到，于是审计里 `c_m_String_`
	 * 成片出现。
	 */
	private void scanSymbolBodies(){
		if("0".equals(System.getenv("MALA_MONO_BODY"))) return;
		for(yzrilyzr.niuuu.symbol.TypeSymbol ts: new ArrayList<>(symbolTable.getAllTypes())){
			if(ts==null) continue;
			for(FunctionSymbol m: new ArrayList<>(ts.methods.values())){
				scanSymbolBody(m,ts.name);
			}
			for(FunctionSymbol m: new ArrayList<>(ts.staticMethods.values())){
				scanSymbolBody(m,ts.name);
			}
		}
		for(FunctionSymbol f: new ArrayList<>(symbolTable.getAllFunctions())){
			scanSymbolBody(f,null);
		}
	}
	private void scanSymbolBody(FunctionSymbol f,String ownerType){
		if(f==null) return;
		CodeBlock body=null;
		if(f.declaration instanceof FunctionDecl fd) body=fd.code;
		else if(f.declaration instanceof ConstructorFuncDecl cd) body=cd.code;
		else if(f.declaration instanceof DestructorFuncDecl dd) body=dd.code;
		if(body==null) return;
		scanNode(body,new HashSet<>(),ownerType!=null?ownerType:f.ownerType);
	}
	// ============================================================
	// 扫描调用点
	// ============================================================
	private void scan(NiuUuASTRoot root){
		for(ASTNode n: new ArrayList<>(root.nodes)){
			scanNode(n,new HashSet<>(),null);
		}
	}
	private void scanNode(ASTNode n,Set<String> tplContext,String ownerContext){
		if(n==null) return;
		Set<String> next=tplContext;
		String nextOwner=ownerContext;
		if(n instanceof ClassDecl cd&&cd.name!=null){
			if(cd.name.templateTypeName!=null&&!cd.name.templateTypeName.isEmpty()){
				next=new HashSet<>(tplContext);
				for(TypeInfo ti: cd.name.templateTypeName){
					if(ti!=null&&ti.name!=null) next.add(ti.name.value);
				}
			}
			nextOwner=cd.name.name!=null?cd.name.name.value:null;
		}
		else if(n instanceof StructDecl sd&&sd.name!=null){
			if(sd.name.templateTypeName!=null&&!sd.name.templateTypeName.isEmpty()){
				next=new HashSet<>(tplContext);
				for(TypeInfo ti: sd.name.templateTypeName){
					if(ti!=null&&ti.name!=null) next.add(ti.name.value);
				}
			}
			nextOwner=sd.name.name!=null?sd.name.name.value:null;
		}
		else if(n instanceof InterfaceDecl id&&id.name!=null){
			if(id.name.templateTypeName!=null&&!id.name.templateTypeName.isEmpty()){
				next=new HashSet<>(tplContext);
				for(TypeInfo ti: id.name.templateTypeName){
					if(ti!=null&&ti.name!=null) next.add(ti.name.value);
				}
			}
			nextOwner=id.name.name!=null?id.name.name.value:null;
		}
		else if(n instanceof FunctionDecl fd&&!fd.templateTypeName.isEmpty()){
			next=new HashSet<>(tplContext);
			for(TypeInfo ti: fd.templateTypeName){
				if(ti!=null&&ti.name!=null) next.add(ti.name.value);
			}
		}
		if(n.getType()==ASTType.FUNC_CALL){
			assert n instanceof FunctionCall;
			FunctionCall fc=(FunctionCall)n;
			// 内存分配器（operator_new_array/operator_delete_array）是顶层泛型函数，
			// 由 IR 的 instantiateTemplateFunction 在使用方模块按需生成实例（COMDAT）。
			// 不能让 AST 单态化接管：它生成的 __mono_* 实例会继承依赖模块的
			// ownerModule，跨模块调用时链接期找不到 import 槽。
			if(fc.callee instanceof Identifier aid){
				String an=aid.value;
				if("operator_new_array".equals(an)||"operator_delete_array".equals(an)){
					for(ASTNode c: n.getChildren()) scanNode(c,next,nextOwner);
					return;
				}
			}
			FunctionSymbol tpl=calleeTemplate(fc,nextOwner);
			if("1".equals(System.getenv("MALA_MONO_TRACE"))){
				FunctionSymbol rs=null;
				if(fc.callee instanceof Identifier cid0&&cid0.resolvedSymbol instanceof FunctionSymbol f0) rs=f0;
				else if(fc.callee instanceof MemberAccessExpr ma0&&ma0.member!=null
						&&ma0.member.resolvedSymbol instanceof FunctionSymbol f1) rs=f1;
				traceCalls++;
				if(rs!=null&&!rs.templateParams.isEmpty()) traceResolvedTpl++;
				if(rs==null) traceNullResolved++;
				if(tpl!=null) traceHit++;
				String cn=calleeName(fc);
				if("1".equals(System.getenv("MALA_MONO_TRACE2"))&&cn!=null
				   &&(cn.equals("print")||cn.equals("println")||cn.equals("arraycopy")||cn.equals("toString")
					  ||cn.equals("assertEqual")||cn.equals("valueOf")||cn.equals("length"))){
					String line="[mono-trace2] "+cn+" callee="+fc.callee.getClass().getSimpleName()
								+" rs="+(rs==null?"null":(rs.name+" orig="+rs.originalName
														  +" tpl="+rs.templateParams
														  +" subst="+rs.templateSubst
														  +" decl="+(rs.declaration==null?"null"
							:rs.declaration.getClass().getSimpleName())
														  +" owner="+rs.ownerType))+" : "+safeSource(fc);
					if(traceShown++<400) System.err.println(line);
				}
				if(tpl==null&&rs!=null&&!rs.templateParams.isEmpty()){
					System.err.println("[mono-trace] 未接住 模板="+rs.originalName
									   +" owner="+rs.ownerType+" callee="+fc.callee.getClass().getSimpleName()
									   +" : "+safeSource(fc));
				}
			}
			if(tpl!=null&&tryInstantiate(fc,tpl,next)) return;
		}
		for(ASTNode c: n.getChildren()){
			scanNode(c,next,nextOwner);
		}
	}
	/**
	 * 符号表里是否存在这个类型名（忽略 `@源文件` 后缀与泛型实参）。
	 */
	private boolean typeDeclaredSomewhere(String name){
		if(name==null||name.isEmpty()) return false;
		for(yzrilyzr.niuuu.symbol.TypeSymbol t: symbolTable.getAllTypes()){
			String n=t.name;
			if(n==null) continue;
			int at=n.indexOf('@');
			if(at>0) n=n.substring(0,at);
			if(name.equals(CodeUtil.stripGenerics(n))) return true;
		}
		return false;
	}
	/**
	 * 这个名字是不是**模板形参**（`T` / `E` / `K` / `V` …）。
	 *
	 * <p>只按「符号表里有没有同名类型」判断不够：S3 具体化会把实例的字段类型
	 * 抄成 `E`，某些路径还会把 `E` 本身登记成一个占位 TypeSymbol ——
	 * 于是 `typeDeclaredSomewhere("E")` 返回 true，未替换的 `E` 被当成真类型
	 * 拿去实例化，生成 `__mono_valueOf_E_2`（参数是 int32，符号形参却是 E），
	 * IR 按名字查重载就报「没有参数类型兼容的重载」。
	 */
	private boolean isTemplateParamName(String name){
		if(name==null||name.isEmpty()) return false;
		for(yzrilyzr.niuuu.symbol.TypeSymbol t: symbolTable.getAllTypes()){
			if(t.templateParams.contains(name)) return true;
		}
		for(FunctionSymbol f: symbolTable.getAllFunctions()){
			if(f.templateParams.contains(name)) return true;
		}
		return false;
	}
	/**
	 * 符号表里是否存在 `name<...>` 形式的模板实例类型（与 IR 的同名判定同口径）。
	 */
	private boolean hasConcreteInstanceOf(String templateName){
		if(templateName==null||templateName.isEmpty()) return false;
		String prefix=templateName+"<";
		for(yzrilyzr.niuuu.symbol.TypeSymbol t: symbolTable.getAllTypes()){
			if(t.name!=null&&t.name.startsWith(prefix)) return true;
		}
		return false;
	}
	private FunctionSymbol findTemplateMethod(yzrilyzr.niuuu.symbol.TypeSymbol ot,String name){
		if(ot==null||name==null) return null;
		for(Map<String,FunctionSymbol> table: List.of(ot.methods,ot.staticMethods)){
			for(FunctionSymbol f: table.values()){
				String n=f.originalName!=null?f.originalName:f.name;
				if(name.equals(n)&&isTemplateMethodSymbol(f)) return f;
			}
		}
		return null;
	}
	private FunctionSymbol calleeTemplate(FunctionCall fc,String ownerContext){
		if(fc==null||fc.callee==null) return null;
		FunctionSymbol fs=null;
		if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f){
			fs=f;
		}
		// ★ S2 对「只能由模板实例承接」的调用**故意不绑符号**（模板实例不参与重载
		// 解析），符号留空给 IR 惰性实例化 —— 这正是 AST 单态化的最大盲区：实测
		// std 名下的 1762 个调用点里，只有 24 个能拿到模板符号，其余 `print(x)` 的
		// callee 全是 null。这里按名字补一次解析，让 AST 侧接住；推导失败会在
		// tryInstantiate 里 reject，仍然落回 IR 兜底。
		else if(fc.callee instanceof Identifier id2&&id2.resolvedSymbol==null
				&&id2.value!=null){
			for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(id2.value)){
				if(f!=null&&!f.templateParams.isEmpty()){
					fs=f;
					break;
				}
			}
		}
		// ★ C-173：跨模块 `test2(a)` 的 callee 绑的是 ImportSymbol（不是函数符号，
		// 也不是 null），上面两条分支都不进 → 模板体 `return new T()` 从未在 AST
		// 具体化，IR 惰性实例化时才撞 C-153「构造表达式解析不出类型名」。
		// 按导入原名回查，只在**唯一模板候选**时接住；多候选不猜，仍交 IR。
		else if(fc.callee instanceof Identifier id3&&id3.resolvedSymbol instanceof ImportSymbol
				&&id3.value!=null){
			ImportSymbol imp=(ImportSymbol)id3.resolvedSymbol;
			String lookup=imp.originalName!=null&&!imp.originalName.isEmpty()
					?imp.originalName:id3.value;
			for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(lookup)){
				if(!isTemplateFunctionSymbol(f)) continue;
				if(fs!=null){
					fs=null;
					break;
				}   // 重载歧义：不猜
				fs=f;
			}
		}
		else if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null){
			if(ma.member.resolvedSymbol instanceof FunctionSymbol f) fs=f;
			// 接收者静态类型上的**成员模板**：`String.valueOf(x)`（类型接收者
			// TypeInfo）、`System.arraycopy(...)`、`bx.twice<int>(5)`、
			// `b.value<String>("x")`（b: TBox<int32>）。
			// S2 有时把调用绑到**模板本体**的符号上（ownerType=TBox、templateParams 非空），
			// 那样实例化要等 S3 建出 TBox<int32>；这里按接收者具体类型再查一次，
			// 拿到实例类型上的同名模板方法（ownerType=TBox<int32>）。
			// findTemplateMethod 只返回模板方法，不会误命中普通重载。
			if(ma.object!=null&&ma.member.value!=null){
				String ownerType=inferType(ma.object);
				if(ownerType!=null){
					yzrilyzr.niuuu.symbol.TypeSymbol ot=symbolTable.getType(ownerType);
					if(ot==null&&ownerType.contains("<")){
						ot=symbolTable.getType(CodeUtil.stripGenerics(ownerType));
					}
					if(ot!=null){
						FunctionSymbol inst=findTemplateMethod(ot,ma.member.value);
						if(inst!=null) fs=inst;
					}
				}
			}
		}
		else if(fc.callee instanceof TypeInfo ti&&ti.name!=null&&ti.name.value!=null){
			for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(ti.name.value)){
				if(!f.templateParams.isEmpty()){
					fs=f;
					break;
				}
			}
			if(fs==null&&ownerContext!=null){
				yzrilyzr.niuuu.symbol.TypeSymbol ot=symbolTable.getType(ownerContext);
				if(ot!=null) fs=findTemplateMethod(ot,ti.name.value);
			}
		}
		if(fs==null&&ownerContext!=null&&fc.callee instanceof Identifier cid){
			yzrilyzr.niuuu.symbol.TypeSymbol ot=symbolTable.getType(ownerContext);
			if(ot!=null) fs=findTemplateMethod(ot,cid.value);
		}
		// ★ S2 有时给模板函数登记了一个 templateParams 为空的符号（`assertArrayEqual`
		// 就是这样：name 是源码名、originalName 是 null），mono 因此判成普通函数而
		// 跳过，实例根本不会被具体化。C-144 之后 IR 已不做任何现场替换类型
		// （C-145 把那条链路整体删了），漏在这里就是链接期的未解析符号。模板参数的
		// 权威来源是声明 AST 的 templateTypeName，这里补登一次。
		// 只补「未实例化」的符号：实例符号带 templateSubst / isTemplateInstance，
		// 它们已经具体化，再当模板会把 valueOf(String) 这类调用二次实例化。
		if(fs!=null&&fs.templateParams.isEmpty()&&!fs.isTemplateInstance&&fs.templateSubst==null&&fs.declaration instanceof FunctionDecl fdd&&!fdd.templateTypeName.isEmpty()){
			for(TypeInfo ti: fdd.templateTypeName){
				if(ti!=null&&ti.name!=null&&ti.name.value!=null) fs.templateParams.add(ti.name.value);
			}
		}
		// 同一个符号的形参表也可能漏登记（模板占位符号的 params 是空的，deduce 因此
		// 一个 T 都推不出来）。形参的权威来源是声明 AST，成员方法同样适用 ——
		// 早先只补顶层函数，是因为成员 clone 的 flush 会「脱离 owner 的独立 root
		// 重跑 S2」，`this.write(...)` 会解析不到（std 的 PrintStream.println 实例
		// 炸过）。现在成员模板走 cloneKeepSemantic + rebind（不重跑 S1/S2），
		// 不再需要 owner 上下文，可以一并补。
		if(fs!=null&&fs.params.isEmpty()&&fs.declaration instanceof FunctionDecl fdd2&&fdd2.arguments!=null){
			for(Parameter p: fdd2.arguments.params){
				if(p==null) continue;
				String pn=p.name!=null?p.name.value:null;
				String pt=p.type!=null?CodeUtil.typeNameOf(dict,p.type):null;
				fs.addParam(pn,pt,p.defVal!=null,p);
				fs.params.get(fs.params.size()-1).isVarArg=p.isVarArg;
			}
		}
		if(fs==null||fs.templateParams.isEmpty()) return tplReject("非模板符号");
		// ★ 成员模板的 ownerType 可能在跨模块导出/导入时丢失（实测 std 的
		// `PrintStream.print<T>` 在使用方拿到 ownerType=null），于是实例被当成
		// **自由函数**生成：`write(...)` / `flush()` 这些裸成员调用没有 owner 上下文，
		// IR 报「未找到函数符号 write」。声明 AST 的父链是权威来源，就地补回。
		if(fs.ownerType==null&&isMemberDecl(fs.declaration)){
			String ownerName=declaringTypeName(fs.declaration);
			if(ownerName!=null){
				fs.ownerType=ownerName;
				fs.isStatic=yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(fs.declaration,"static");
			}
		}
		// 实例成员模板也可以展开：具体 AST 方法会注册回 ownerType.methods，
		// 调用点改写成 obj.__mono_xxx(...)。成员模板的实例在本模块生成（与 IR 的
		// ensureTemplateInstanceCode 一致），不要求 owner 声明属于本模块。
		if(fs.ownerType!=null){
			yzrilyzr.niuuu.symbol.TypeSymbol owner=symbolTable.getType(fs.ownerType);
			if(owner==null) return tplReject("owner 类型查不到: "+fs.ownerType);
			boolean localOwner=isLocalOwner(fs.ownerType);
			// 跨模块 owner（std 的 String / PrintStream / System / Arrays、Iterable<E>
			// 的接口默认方法）：owner 声明来自依赖模块，declSource 里没有它，但声明 AST
			// 通过导出符号的深拷贝仍然可达 —— 实例方法照样在本模块生成（IR 的
			// ensureTemplateInstanceCode 一直这么做）。放开这条限制，让 AST 单态化接住。
			// 外部类型的 TypeSymbol 可能没有 declaration（`System`），但只要模板
			// 方法的声明 AST 在，T 就能从实参推导出来（`arraycopy(a,1,b,0,3)`），
			// 实例代码由调用点的惰性发射补上。只拦「连声明 AST 都没有」的极端情况。
			// ★ C-144：使用方模块里 std 的类型符号是**导入符号**（只有签名，
			//   `owner.declaration==null`）。早先这里一律让给 IR，因为「挂了没代码」
			//   —— IR 当时只有 `emitClassInstance`（本地 ClassDecl 模板）与
			//   `emitExternalTemplateInstanceMethods`（外部模板实例类型的接口实现）
			//   两条发射通道。现在 IR 补了 `emitForeignOwnerTemplateMethods`
			//   （按 owner 遍历 `isTemplateInstance && astSpecialized` 的方法发代码），
			//   `PrintStream.println<T>` / `System.arraycopy<T>` / `String.valueOf<T>`
			//   都能在 AST 层具体化。没有方法声明 AST 的极端情况由 tryInstantiate 首行拦。
			boolean foreignOwnerWithoutDecl=!localOwner&&owner.declaration==null;
			if(foreignOwnerWithoutDecl&&!foreignOwnerAllowed(fs.ownerType)){
				return tplReject("跨模块且无声明: "+fs.ownerType);
			}
			// 类模板本体（Box<T>）的实例方法要等 S3 建出 Box<int32>；
			// 已有实例 TypeSymbol（templateParams 为空、带 templateSubst）才展开。
			//
			// 但**裸模板接口**（`Object<T>`）是例外：它没有任何实例类型，
			// IR 生成的就是**形式体**（emitExternalTemplateInstanceMethods 最后一段
			// 按 `implementedByLocalType` 逐个方法 ensureTemplateInstanceCode）——
			// 与 S3 的实例具体化无关，也不会有 `Object<int32>` 来承载它。
			// 这类体里的调用（`Object.toString` 的 `${ hashCode() }` →
			// `String.valueOf<int32>`）只有 mono 能接住：不接就是每个源文件一次
			// IR 现场实例化（审计里 c_m_String 成片出现的主因）。
			// 判据与 IR 完全一致：接口 + 没有具体实例。
			if(!owner.templateParams.isEmpty()
			   &&(!owner.isInterface||hasConcreteInstanceOf(owner.name))) return tplReject("owner 仍是模板本体: "+fs.ownerType);
		}
		return fs;
	}
	private boolean tryInstantiate(FunctionCall fc,FunctionSymbol tpl,Set<String> tplContext){
		if(!(tpl.declaration instanceof FunctionDecl)) return reject(fc,tpl,"声明不是普通函数");
		List<String> ats=new ArrayList<>();
		if(fc.args!=null){
			for(ASTNode a: fc.args.args) ats.add(inferType(a));
		}
		List<String> targs=explicitTemplateArgs(fc);
		if(targs==null) targs=deduce(tpl,ats);
		if(targs==null||targs.size()!=tpl.templateParams.size()){
			if("1".equals(System.getenv("MALA_MONO_SCAN"))){
				System.err.println("[mono-dbg] 推导失败 实参类型="+ats+" 形参="
								   +paramTypesOf(tpl)+" 模板参数="+tpl.templateParams
								   +" : "+safeSource(fc));
			}
			return reject(fc,tpl,"实参推导失败");
		}
		// 模板体内尚未替换的 T / 类模板 E：留给该模板实例化后的 AST 再处理。
		List<String> tps=new ArrayList<>(tpl.templateParams);
		for(String t: targs){
			if(t==null||"auto".equals(t)||"null".equals(t)||"void".equals(t)){
				return reject(fc,tpl,"实参类型不可用("+t+")");
			}
			if(mentionsAny(t,tps)||mentionsAny(t,tplContext)){
				return reject(fc,tpl,"实参仍含模板参数("+t+")");
			}
			// 兜底：实参类型是**当前上下文之外**的模板形参（典型是类模板的 `E`：
			// `print(set.remove("a"))` 里 remove 声明返回 E）。符号表里查不到这个
			// 单字母类型却还拿它实例化，会生成 `f___mono_print_N_E_` 这种坏实例
			// （S2 重跑时报「未定义的类型 'E'」）。
			// 判据必须是「符号表里**根本没有**这个类型」：`getType` 对非 public 类型
			// 需要 currentSource 上下文，直接查会 null —— 实测 `AA`（2 字符、大写、
			// 声明在同文件的私有类）被误判成模板参数，`getTInstance<AA>()` /
			// `setTProperty(b)` 整条漏掉。所以按全表名比对（去掉 `@源文件` 后缀）。
			String bare=stripQualifiers(t);
			if(bare!=null&&bare.length()<=2&&Character.isUpperCase(bare.charAt(0))
			   &&(!typeDeclaredSomewhere(bare)||isTemplateParamName(bare))){
				return reject(fc,tpl,"实参是未替换的模板参数("+t+")");
			}
		}
		if(!tpl.templateConstraints.isEmpty()){
			String bad=TemplateConstraints.check(symbolTable,tpl.templateConstraints,
												 new ArrayList<>(tpl.templateParams),targs,
												 "模板函数 "+tpl.originalName+"<"+String.join(",",tpl.templateParams)+">");
			if(bad!=null) yzrilyzr.niuuu.semantic.SemanticUtil.error("[模板约束] "+bad,tpl.declaration);
		}
		// key 用声明节点身份而非符号名：同一个模板函数可能有多个 FunctionSymbol
		// （S1 占位符号 name=源码名、正式符号 name=mangled，originalName 不同），
		// 但指向同一 FunctionDecl —— 必须实例化成同一个 mono（test(&a) 与
		// test<int>(&a) 的 targs 都是 int32，只应生成一份代码）。
		String declId=tpl.declaration!=null
				?Integer.toHexString(System.identityHashCode(tpl.declaration))
				:tpl.name;
		String key=declId+"|"+String.join(",",targs);
		PendingInstance inst=instances.get(key);
		if(inst==null){
			inst=createInstance(tpl,targs);
			instances.put(key,inst);
			pending.add(inst);
		}
		inst.calls.add(fc);
		if("1".equals(System.getenv("MALA_MONO_SCAN"))){
			System.err.println("[mono-hit] 模板="
							   +(tpl.originalName!=null?tpl.originalName:tpl.name)
							   +"<"+String.join(",",targs)+"> 体="+enclosingDeclOf(fc)
							   +" : "+safeSource(fc));
		}
		// 调用点立即改名；符号/返回类型等 flush 后补上。
		rewriteCallee(fc,inst);
		return true;
	}
	private FunctionSymbol tplReject(String why){
		if("1".equals(System.getenv("MALA_MONO_TRACE3"))){
			System.err.println("[tpl-null] ["+symbolTable.getModuleName()+"] "+why);
		}
		return null;
	}
	private boolean reject(FunctionCall fc,FunctionSymbol tpl,String why){
		if("1".equals(System.getenv("MALA_MONO_SCAN"))){
			String src="";
			try{
				src=fc.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0).replace('\n',' ');
			}catch(RuntimeException ignored){
			}
			System.err.println("[mono-skip] "+why+" 模板="
							   +(tpl.originalName!=null?tpl.originalName:tpl.name)
							   +"<"+String.join(",",tpl.templateParams)+">"
							   +" 体="+enclosingDeclOf(fc)+" : "+src);
		}
		return false;
	}
	private PendingInstance createInstance(FunctionSymbol tpl,List<String> targs){
		FunctionDecl src=(FunctionDecl)tpl.declaration;
		// 成员模板（ownerType 非空）一律走 cloneKeepSemantic + rebind：方法体里全是
		// `this.write(...)` / 裸成员调用，脱离 owner 的独立 root 重跑 S1 解析不到
		// （std 的 PrintStream.println 实例实测炸「未找到函数符号 write」）。
		// 跨模块与本地一样处理 —— std 内部自己调用 PrintStream.println 时，
		// PrintStream 对 std 也不算"本地"（新建的实例 root 里没有它的声明）。
		boolean rebind=tpl.ownerType!=null;
		FunctionDecl clone=rebind?ASTCloner.cloneKeepSemantic(src):ASTCloner.clone(src);
		Map<String,String> subst=new HashMap<>();
		int i=0;
		for(String p: tpl.templateParams) subst.put(p,targs.get(i++));
		if(tpl.templateSubst!=null&&!tpl.templateSubst.isEmpty()) subst.putAll(tpl.templateSubst);
		else{
			// 类模板实例方法上的成员模板（`TBox<int32>.value<String>`）：方法级
			// subst 只有 {U=String}，类级 T 需要按接收者类型补上，否则 clone 里
			// 残留 `T` / `ident<T>(...)`，IR 只能靠已经不该存在的现场替换兜底。
			Map<String,String> cls=classSubstOf(tpl.ownerType);
			if(cls!=null) subst.putAll(cls);
		}
		substituteTypes(clone,subst);
		clone.templateTypeName.clear();
		String srcName=declSource.getOrDefault(src,tpl.sourceName);
		String name="__mono_"+sanitize(tpl.originalName!=null?tpl.originalName:tpl.name)
					+"_"+counter++;
		clone.name.value=name;
		clone.name.resolvedSymbol=null;
		clone.name.resolvedType=null;
		PendingInstance pi=new PendingInstance(name,clone,srcName,tpl.ownerType,tpl.isStatic,rebind);
		// ★ 模板函数体里的闭包 struct/make 是原 root 的顶层声明，字段/形参含 T；
		//   substituteTypes 只处理 clone 函数体，闭包节点残留 T。这里深拷贝闭包节点、
		//   按 subst 替换、重命名为实例专属，并改写 clone 里的引用。
		specializeInstanceClosures(pi,subst);
		return pi;
	}
	/**
	 * 模板函数体里闭包（__Closure_*）的特化：原闭包 struct/make 是原 root 的顶层声明，
	 * 字段/形参含模板参数 T。深拷贝它们、按 subst 替换、重命名为实例专属，改写 clone
	 * 函数体里的 make 调用与类型引用，并把新节点挂到实例的 synthesized（flush 时入 root）。
	 */
	private void specializeInstanceClosures(PendingInstance pi,Map<String,String> subst){
		if(subst==null||subst.isEmpty()) return;
		final String suffix=pi.cloneName;
		// 1. 找 clone 函数体引用的所有 __Closure_make_X 调用名
		final Set<String> makers=new LinkedHashSet<>();
		collectClosureMakers(pi.clone,makers);
		if(makers.isEmpty()) return;
		for(String maker: makers){
			// 2. 从原 root 找 make 函数和对应的 struct
			FunctionDecl makerDecl=null;
			StructDecl structDecl=null;
			String structName=null;
			for(NiuUuASTRoot root: astRoots){
				if(root==null) continue;
				for(ASTNode n: root.nodes){
					if(n instanceof FunctionDecl fd&&maker.equals(fd.name!=null?fd.name.value:null)){
						makerDecl=fd;
						if(fd.returnType!=null&&fd.returnType.name!=null)
							structName=fd.returnType.name.value;
					}
				}
			}
			if(makerDecl==null||structName==null) continue;
			for(NiuUuASTRoot root: astRoots){
				if(root==null) continue;
				for(ASTNode n: root.nodes){
					if(n instanceof StructDecl sd&&sd.name!=null&&sd.name.name!=null
					   &&structName.equals(sd.name.name.value)){
						structDecl=sd;
						break;
					}
				}
				if(structDecl!=null) break;
			}
			if(structDecl==null) continue;
			// 3. 深拷贝 + 替换 + 重命名
			String newStruct=structName+"_"+suffix;
			String newMaker=maker+"_"+suffix;
			StructDecl newSd=ASTCloner.clone(structDecl);
			FunctionDecl newMk=ASTCloner.clone(makerDecl);
			newSd.name.name.value=newStruct;
			newMk.name.value=newMaker;
			substituteTypes(newSd,subst);
			substituteTypes(newMk,subst);
			// struct 内部 __fn 函数指针签名 / __invoke 里对自身名字的引用也要改
			replaceClosureTypeName(newSd,structName,newStruct);
			replaceClosureTypeName(newMk,structName,newStruct);
			pi.synthesized.add(newSd);
			pi.synthesized.add(newMk);
			// 4. 改写 clone 函数体里的 make 调用名与类型引用
			replaceClosureTypeName(pi.clone,maker,newMaker);
			replaceClosureTypeName(pi.clone,structName,newStruct);
		}
	}
	/**
	 * owner 声明是否在当前模块的 AST 里（false = 跨模块，std 的类）。
	 */
	private boolean isLocalOwner(String ownerType){
		if(ownerType==null) return false;
		yzrilyzr.niuuu.symbol.TypeSymbol owner=symbolTable.getType(ownerType);
		if(owner==null) return false;
		if(owner.declaration!=null&&declSource.containsKey(owner.declaration)) return true;
		if(owner.name!=null&&owner.name.contains("<")){
			String base=CodeUtil.stripGenerics(owner.name);
			yzrilyzr.niuuu.symbol.TypeSymbol tpl=symbolTable.getType(base);
			return tpl!=null&&tpl.declaration!=null&&declSource.containsKey(tpl.declaration);
		}
		return false;
	}
	/**
	 * 跨模块成员模板实例：直接建具体 FunctionSymbol 注册到 owner 的方法表，
	 * **不重跑 S1/S2**（clone 已保留语义信息）。
	 */
	private void registerCrossModuleMembers(List<PendingInstance> group){
		for(PendingInstance p: group){
			yzrilyzr.niuuu.symbol.TypeSymbol owner=symbolTable.getType(p.ownerType);
			if(owner==null){
				throw new RuntimeException("[AST 单态化] 找不到跨模块模板方法 owner 类型: "+p.ownerType);
			}
			FunctionDecl clone=p.clone;
			// mangle 口径必须与 S1 一致（`mangleClassMethod(ast, runtimeName, m)`）：
			// 非 public 方法的 mangle 带 ast.sourceName 前缀，所以临时 root 只用来
			// 提供 sourceName。
			NiuUuASTRoot mangleRoot=new NiuUuASTRoot();
			mangleRoot.sourceName=p.sourceName;
			String mangled=owner.declaration instanceof StructDecl
					?MangleUtil.mangleStructMethod(dict,mangleRoot,owner.runtimeName(),clone)
					:owner.declaration instanceof InterfaceDecl
					?MangleUtil.mangleInterfaceMethod(dict,mangleRoot,owner.runtimeName(),clone)
					:MangleUtil.mangleClassMethod(dict,mangleRoot,owner.runtimeName(),clone);
			FunctionSymbol sym=new FunctionSymbol(mangled,clone);
			sym.originalName=clone.name.value;
			sym.ownerType=p.ownerType;
			sym.isStatic=p.isStatic;
			sym.isTemplateInstance=true;
			sym.ownerModule=symbolTable.getModuleName();
			// 方法体已是具体 AST（类型全替换、符号已重绑），IR 生成时不会再做任何
			// 类型替换（C-145 已删现场替换链路）—— 类型串里若还残留模板参数就会直接暴露。
			sym.astSpecialized=true;
			sym.returnType=clone.returnType!=null?CodeUtil.typeNameOf(dict,clone.returnType):"void";
			for(Parameter par: clone.arguments.params){
				if(par==null) continue;
				String pn=par.name!=null?par.name.value:null;
				String pt=par.type!=null?CodeUtil.typeNameOf(dict,par.type):null;
				sym.addParam(pn,pt,par.defVal!=null,par);
				sym.params.get(sym.params.size()-1).isVarArg=par.isVarArg;
			}
			rebindCrossMember(clone,owner,sym);
			clone.name.resolvedSymbol=sym;
			p.symbol=sym;
			if(p.isStatic) owner.staticMethods.put(mangled,sym);
			else owner.methods.put(mangled,sym);
			applyCallSymbols(p,sym);
			// C-179: rebindPath clone 直接注册进 owner.methods，不在 astRoots 中，
			// 主 ArcOwnership pass 看不到它们。必须在此 AST 阶段完成局部引用
			// 登记与释放插入，否则实例 IR 会丢失局部 ref 的 release。
			// 注意：第二轮 clone（从已处理的 clone 再克隆）可能已经带 release，
			// 此时不能重复插入，否则 double-free。
			if(!hasArcRelease(clone)){
				ArrayList<ASTNode> bodies=new ArrayList<>();
				bodies.add(clone);
				yzrilyzr.niuuu.semantic.NiuUuASTArcOwnership.lower(bodies,symbolTable,logger);
			}
			// 实例体内的模板调用（可能又推不动，留给下一轮）。
			scanNode(clone,new HashSet<>(),p.ownerType);
		}
	}
	/**
	 * 形参 → 新符号形参，字段 → owner.fields，方法 → owner 上的同名同参方法。
	 */
	private void rebindCrossMember(ASTNode clone,yzrilyzr.niuuu.symbol.TypeSymbol owner,
								   FunctionSymbol method){
		Map<String,ParamSymbol> params=new LinkedHashMap<>();
		for(ParamSymbol ps: method.params){
			if(ps!=null&&ps.name!=null) params.put(ps.name,ps);
		}
		Map<Symbol,Symbol> cache=new IdentityHashMap<>();
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		rebindNode(clone,owner,method,params,cache,seen);
	}
	private void rebindNode(ASTNode node,yzrilyzr.niuuu.symbol.TypeSymbol owner,FunctionSymbol self,
							Map<String,ParamSymbol> params,Map<Symbol,Symbol> cache,
							IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof Identifier id&&id.resolvedSymbol!=null){
			Symbol s=id.resolvedSymbol;
			Symbol rep=cache.get(s);
			if(rep==null){
				if(s instanceof ParamSymbol ps){
					rep=params.get(ps.name);
				}
				else if(s instanceof FieldSymbol fs){
					rep=owner.fields.get(fs.name);
				}
				else if(s instanceof FunctionSymbol fn){
					rep=resolveRebindMethod(owner,self,fn);
				}
				if(rep!=null&&rep!=s) cache.put(s,rep);
			}
			if(rep!=null) id.resolvedSymbol=rep;
		}
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(java.lang.reflect.Field f: c.getDeclaredFields()){
				if(java.lang.reflect.Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String name=f.getName();
				if("parent".equals(name)||"scope".equals(name)||"comments".equals(name)
				   ||"srcToken".equals(name)||"modifierFlags".equals(name)) continue;
				try{
					f.setAccessible(true);
					Object val=f.get(node);
					if(val instanceof ASTNode child){
						rebindNode(child,owner,self,params,cache,seen);
					}
					else if(val instanceof List<?> list){
						for(Object o: list){
							if(o instanceof ASTNode child){
								rebindNode(child,owner,self,params,cache,seen);
							}
						}
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("[AST 单态化] 跨模块实例符号重绑失败: "
											   +node.getClass().getName(),e);
				}
			}
		}
	}
	// ============================================================
	// 类型替换
	// ============================================================
	/**
	 * 模板方法自递归 → 本实例；其它方法 → owner 上的同名同参方法（找不到就不动）。
	 */
	private FunctionSymbol resolveRebindMethod(yzrilyzr.niuuu.symbol.TypeSymbol owner,
											   FunctionSymbol self,FunctionSymbol tpl){
		if(tpl==self) return self;
		String name=tpl.originalName!=null?tpl.originalName:tpl.name;
		if(name==null) return null;
		if(name.equals(self.originalName)&&tpl.params.size()==self.params.size()) return self;
		for(Map<String,FunctionSymbol> table: List.of(owner.methods,owner.staticMethods)){
			for(FunctionSymbol f: table.values()){
				if(f==null) continue;
				String n=f.originalName!=null?f.originalName:f.name;
				if(name.equals(n)&&f.params.size()==tpl.params.size()) return f;
			}
		}
		return null;
	}
	private void flushPending(){
		if(pending.isEmpty()) return;
		List<PendingInstance> batch=new ArrayList<>(pending);
		pending.clear();
		Map<String,List<PendingInstance>> groups=new LinkedHashMap<>();
		for(PendingInstance p: batch){
			boolean member=p.ownerType!=null;
			groups.computeIfAbsent(p.sourceName+"#"+(member?"member":"free")
								   +(p.rebindPath?"#r":""),
								   k->new ArrayList<>()).add(p);
		}
		for(Map.Entry<String,List<PendingInstance>> e: groups.entrySet()){
			List<PendingInstance> group=e.getValue();
			boolean member=group.get(0).ownerType!=null;
			// 跨模块成员模板：clone 保留了语义信息，直接建符号注册，不建独立 root
			// 重跑 S1（那样 `this.write(...)` 一定解析不到）。
			if(group.get(0).rebindPath){
				registerCrossModuleMembers(group);
				continue;
			}
			String sourceName=group.get(0).sourceName;
			NiuUuASTRoot root=new NiuUuASTRoot();
			root.sourceName=sourceName;
			for(PendingInstance p: group){
				// 闭包特化产物（struct/make）必须在函数 clone 之前入 root：
				// 重跑 S1 时 make/struct 符号要先于引用它的函数体建立。
				root.nodes.addAll(p.synthesized);
				root.nodes.add(p.clone);
			}
			root.setParent(null);
			SourceScope previous=sourceName!=null?projectScope.sources.get(sourceName):null;
			ScopeBuilder.buildScopes(dict,root,projectScope);
			new NiuUuSemanticAnalyzerS1(new ArrayList<>(List.of(root)),symbolTable,logger)
					.analyze();
			for(PendingInstance p: group){
				String mangled=MangleUtil.mangleFunction(dict,root,p.clone);
				FunctionSymbol sym=symbolTable.getFunction(mangled);
				if(sym==null){
					throw new RuntimeException("[AST 单态化] 无法注册具体函数: "+p.clone.name.value);
				}
				sym.originalName=p.clone.name.value;
				sym.templateParams.clear();
				sym.templateConstraints.clear();
				sym.templateSubst=null;
				// AST 单态化实例总在**使用方模块**生成代码（COMDAT）：ownerModule 不能
				// 继承模板原型的 ownerModule（可能来自依赖模块），否则使用方对它的调用
				// 会被当成跨模块调用，链接期报「跨模块符号未在导入表注册」。
				sym.ownerModule=symbolTable.getModuleName();
				sym.ownerType=p.ownerType;
				sym.isStatic=p.isStatic;
				sym.returnType=p.clone.returnType!=null
						?CodeUtil.typeNameOf(dict,p.clone.returnType):"void";
				p.symbol=sym;
				if(member){
					yzrilyzr.niuuu.symbol.TypeSymbol owner=symbolTable.getType(p.ownerType);
					if(owner==null){
						throw new RuntimeException("[AST 单态化] 找不到模板方法 owner 类型: "+p.ownerType);
					}
					if(p.isStatic) owner.staticMethods.put(sym.name,sym);
					else owner.methods.put(sym.name,sym);
				}
			}
			// 成员模板的 clone 已经注册进 owner.methods/staticMethods，由 emitClass
			// 生成；不再作为顶层函数重复生成。S2 对成员 clone 暂不做 owner 上下文检查
			// （clone 的 scope 是源文件，`this`/裸成员调用的 owner 由 IR 的
			// FunctionSymbol.ownerType 恢复），自由函数仍完整重跑 S2。
			if(member){
				// 成员 clone 已从 astRoots 移除，主 ArcOwnership pass 看不到它们；
				// 必须在这里就完成局部引用登记与释放插入（C-179）。
				ArrayList<ASTNode> bodies=new ArrayList<>();
				for(PendingInstance p: group) if(!hasArcRelease(p.clone)) bodies.add(p.clone);
				if(!bodies.isEmpty())
					yzrilyzr.niuuu.semantic.NiuUuASTArcOwnership.lower(bodies,symbolTable,logger);
				for(PendingInstance p: group) root.nodes.remove(p.clone);
				// 保留 source scope 供 clone body 的 Identifier.scope 使用。
				if(previous!=null) projectScope.registerSource(sourceName,previous);
			}
			else{
				new NiuUuSemanticAnalyzerS2(new ArrayList<>(List.of(root)),symbolTable).analyze();
				if(previous!=null) projectScope.registerSource(sourceName,previous);
				astRoots.add(root);
			}
			for(PendingInstance p: group) applyCallSymbols(p,p.symbol);
			// 成员 clone 不在 astRoots 里；它内部的模板调用要单独再扫一遍。
			if(member){
				for(PendingInstance p: group){
					scanNode(p.clone,new HashSet<>(),p.ownerType);
				}
			}
		}
	}
	private void applyCallSymbols(PendingInstance inst,FunctionSymbol sym){
		for(FunctionCall fc: inst.calls){
			if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null){
				// 成员实例的调用点：**必须**把实例符号回填。rewriteCallee 只改了名字、
				// 把 resolvedSymbol 清空了，而 S1/S2 只对 clone 重跑、不会回头重绑
				// 原调用点 —— 留着 null，AST Lowering 的 typeOf 就推不出返回类型，
				// `"x" + String.__mono_valueOf_N(...)` 会整条漏降级、最后在 IR 硬错。
				ma.member.value=inst.clone.name.value;
				ma.member.resolvedSymbol=sym;
				ma.member.resolvedType=CodeUtil.parseTypeString(sym.returnType);
				continue;
			}
			if(!(fc.callee instanceof Identifier id)) continue;
			id.value=inst.clone.name.value;
			id.resolvedSymbol=sym;
			id.resolvedType=CodeUtil.parseTypeString(sym.returnType);
			// ★ `var cc = makeFuncTpl(7);` 的 cc 声明类型在 S2（mono 之前）被推成
			//   模板本体的 `FuncWithTpl<T>`；调用点改写成 __mono_ 实例后，若变量声明类型
			//   还留着 T，cc() 的返回类型推断就得到 T → 后续重载匹配失败。
			//   这里把持有该调用结果的变量声明类型同步为实例的具体 returnType。
			ASTNode p=fc.parent;
			if(p instanceof ValueDeclarator vd&&sym.returnType!=null
			   &&vd.type!=null&&mentionsAny(CodeUtil.typeNameOf(dict,vd.type),
											new java.util.HashSet<>(java.util.Arrays.asList("T","E","U","K","V")))){
				TypeInfo concrete=CodeUtil.parseTypeString(sym.returnType);
				if(concrete!=null){
					vd.type=concrete;
					if(vd.name!=null){
						vd.name.resolvedType=concrete;
						// 同步 VariableSymbol.typeName，并把所有引用该变量的使用点
						// （cc() 里的 cc）的 resolvedType 换成具体类型 —— 否则使用点
						// 仍指向旧的 FuncWithTpl<T>，cc() 推成 T 导致重载匹配失败。
						String varName=vd.name.value;
						if(vd.name.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.VariableSymbol vs){
							vs.typeName=sym.returnType;
						}
						if(varName!=null){
							for(NiuUuASTRoot ar: astRoots){
								if(ar==null) continue;
								replaceIdentType(ar,varName,concrete);
							}
						}
					}
				}
			}
		}
	}
	/**
	 * 把 astRoot 里所有同名、且推断类型仍含模板参数的 Identifier 的 resolvedType 换成具体类型。
	 */
	private void replaceIdentType(ASTNode n,String varName,TypeInfo concrete){
		if(n==null) return;
		if(n instanceof Identifier id&&varName.equals(id.value)&&id.resolvedType!=null
		   &&mentionsAny(CodeUtil.typeNameOf(dict,id.resolvedType),
						 new java.util.HashSet<>(java.util.Arrays.asList("T","E","U","K","V")))){
			id.resolvedType=concrete;
		}
		for(ASTNode c: n.getChildren()) replaceIdentType(c,varName,concrete);
	}
	private void rewriteCallee(FunctionCall fc,PendingInstance inst){
		fc.templateTypeName.clear();
		fc.templateRef=false;
		String name=inst.clone.name.value;
		if(fc.callee instanceof MemberAccessExpr ma){
			ma.member.value=name;
			ma.member.resolvedSymbol=null;
			ma.member.resolvedType=null;
			return;
		}
		boolean instance=inst.ownerType!=null&&!inst.isStatic;
		if(instance){
			MemberAccessExpr ma=new MemberAccessExpr();
			ma.object=new ThisValue();
			ma.object.setParent(ma);
			ma.member=new Identifier(name);
			ma.member.setParent(ma);
			ma.setParent(fc);
			fc.callee=ma;
			return;
		}
		if(fc.callee instanceof Identifier id){
			id.value=name;
			id.resolvedSymbol=null;
			id.resolvedType=null;
		}
		else{
			Identifier id=new Identifier(name);
			id.setParent(fc);
			fc.callee=id;
		}
	}
	// ============================================================
	// 显式/隐式模板实参
	// ============================================================
	private List<String> explicitTemplateArgs(FunctionCall fc){
		if(!fc.templateTypeName.isEmpty()){
			List<String> out=new ArrayList<>();
			for(TypeInfo ti: fc.templateTypeName){out.add(symbolTable.expandEnumValueType(CodeUtil.typeNameOf(dict,ti)));}
			return out;
		}
		if(fc.callee instanceof TypeInfo ti&&!ti.templateTypeName.isEmpty()){
			List<String> out=new ArrayList<>();
			for(TypeInfo a: ti.templateTypeName){out.add(symbolTable.expandEnumValueType(CodeUtil.typeNameOf(dict,a)));}
			return out;
		}
		return null;
	}
	private List<String> deduce(FunctionSymbol tpl,List<String> callTypes){
		Map<String,String> subst=new LinkedHashMap<>();
		int va=tpl.varArgIndex();
		for(int i=0;i<tpl.params.size()&&i<callTypes.size();i++){
			// enum 实参按元素值类型推断（默认 int32）：参数是 T 时传入 Track 枚举值，
			// T 应推为 int32 —— enum 就是其值类型的别名（malabehavior「枚举」）。
			String at=symbolTable.expandEnumValueType(callTypes.get(i));
			if(at==null||"null".equals(at)||"void".equals(at)||"auto".equals(at)) continue;
			String pt=tpl.params.get(i).typeName;
			if(i==va||tpl.params.get(i).isVarArg){
				String elem=FunctionSymbol.varArgElementType(pt);
				if(elem!=null) unify(elem,at,subst,tpl.templateParams);
			}
			else{
				unify(pt,at,subst,tpl.templateParams);
			}
		}
		if(subst.size()!=tpl.templateParams.size()) return null;
		List<String> out=new ArrayList<>();
		for(String p: tpl.templateParams) out.add(subst.get(p));
		return out;
	}
	// ============================================================
	// 表达式静态类型（S2 已写入 resolvedType）
	// ============================================================
	private String inferType(ASTNode e){
		if(e==null) return null;
		switch(e.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)e;
				Symbol s=id.resolvedSymbol;
				// 优先用 VariableSymbol.typeName：auto 推导会更新它（含泛型实参），
				// 而使用点的 resolvedType 可能是 S1 早期绑定的陈旧副本（裸名无泛型），
				// 导致 print(e) 的 e 推不出元素类型 → print 未单态化。
				if(s instanceof VariableSymbol v&&v.typeName!=null
				   &&!"auto".equals(v.typeName)){
					// 函数指针变量：S2 可能把 typeName 设成**返回类型**（如 int32），
					// 而 resolvedType 才是真正的函数指针类型 "(int32)->int32"。
					// 用错的 typeName 推 f(5) 会得到 null → 外层 print 不再单态化 →
					// 未单态化的 println<T> 运行期把 int 当对象地址 → Fault Trap。
					if(id.resolvedType!=null){
						String fp=CodeUtil.typeNameOf(dict,id.resolvedType);
						if(fp!=null&&fp.startsWith("(")&&fp.contains(")->")) return fp;
					}
					return v.typeName;
				}
				if(id.resolvedType!=null&&id.resolvedType.name!=null){
					return CodeUtil.typeNameOf(dict,id.resolvedType);
				}
				if(s instanceof VariableSymbol v){
					if(v.declaration instanceof ValueDeclarator vd&&vd.type!=null){
						return CodeUtil.typeNameOf(dict,vd.type);
					}
					return v.typeName;
				}
				if(s instanceof FieldSymbol f){
					if(f.typeName!=null&&!"auto".equals(f.typeName)) return f.typeName;
					if(f.declaration instanceof ValueDeclarator vd&&vd.type!=null){
						return CodeUtil.typeNameOf(dict,vd.type);
					}
					return f.typeName;
				}
				if(s instanceof ParamSymbol p){
					if(p.typeName!=null&&!"auto".equals(p.typeName)) return p.typeName;
					if(p.declaration instanceof Parameter pa&&pa.type!=null){
						return CodeUtil.typeNameOf(dict,pa.type);
					}
					return p.typeName;
				}
				if(s instanceof FunctionSymbol f) return f.returnType;
				return null;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)e;
				if(ma.member!=null&&ma.member.resolvedType!=null){
					return CodeUtil.typeNameOf(dict,ma.member.resolvedType);
				}
				if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol f) return f.typeName;
				if(ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol f) return f.returnType;
				return null;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)e;
				FunctionSymbol fs=null;
				if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f){
					fs=f;
				}
				else if(fc.callee instanceof MemberAccessExpr ma
						&&ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol f){
					fs=f;
				}
				// S2 对「模板类实例方法调用」(h.act()，h 声明为 typealias) 不绑 member 符号，
				// resolvedSymbol=null/resolvedType=auto，导致本方法返回 null → 外层 print(h.act())
				// 的实参推导失败、print 未单态化 → IR 兜底生成未绑定调用 → VM Fault Trap。
				// 兜底：展开 ownerType 的 typealias，按成员名查实例类型上的方法符号。
				if(fs==null&&fc.callee instanceof MemberAccessExpr ma2
				   &&ma2.object!=null&&ma2.member!=null&&ma2.member.value!=null){
					String ot=inferType(ma2.object);
					for(int d=0;ot!=null&&d<8;d++){
						yzrilyzr.niuuu.symbol.TypeSymbol raw=symbolTable.getTypeRaw(ot);
						if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
						String next=raw.aliasTarget.replaceAll("\\s","");
						if(next.equals(ot)) break;
						ot=next;
					}
					yzrilyzr.niuuu.symbol.TypeSymbol ots=ot!=null?symbolTable.getType(ot):null;
					if(ots!=null){
						for(FunctionSymbol m: ots.methods.values()){
							if(ma2.member.value.equals(m.originalName)||ma2.member.value.equals(m.name)){
								fs=m;
								break;
							}
						}
					}
				}
				if(fs==null){
					// callee 不是普通函数符号 → 若其静态类型是函数指针 `(P)->R`（文档
					// A1.8/B.19：函数指针调用约定），调用返回类型就是写明的 R。
					// 例：`var f: (int)->int; f(3)` / `counterFunc` 类型变量调用。
					String ct=inferType(fc.callee);
					// 静态类型可能是 typealias（如 counterFunc = (int)->int），展开成函数指针串
					for(int d=0;ct!=null&&d<8;d++){
						yzrilyzr.niuuu.symbol.TypeSymbol raw=symbolTable.getTypeRaw(ct);
						if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
						String next=raw.aliasTarget.replaceAll("\\s","");
						if(next.equals(ct)) break;
						ct=next;
					}
					if(ct!=null&&ct.startsWith("(")){
						int arrow=ct.lastIndexOf(")->");
						if(arrow>0){
							String ret=ct.substring(arrow+3);
							if(!ret.isEmpty()&&!"void".equals(ret)) return ret;
						}
					}
					return null;
				}
				if(fs.templateParams.isEmpty()){
					// 成员调用的返回类型可能还是**类级**模板参数（`HashSet<String>.remove`
					// 声明返回 `E`）：按接收者的具体类型替换，否则
					// `print(set.remove("a"))` 会被推成 `print<E>`。
					return substituteByReceiver(fs,fc);
				}
				List<String> targs=explicitTemplateArgs(fc);
				if(targs==null){
					List<String> ats=new ArrayList<>();
					if(fc.args!=null) for(ASTNode a: fc.args.args) ats.add(inferType(a));
					targs=deduce(fs,ats);
				}
				if(targs!=null&&targs.size()==fs.templateParams.size()){
					Map<String,String> subst=new HashMap<>();
					int i=0;
					for(String p: fs.templateParams) subst.put(p,targs.get(i++));
					return SemanticUtil.substituteType(fs.returnType,subst);
				}
				return fs.returnType;
			}
			case EXPR_NEW:
				return CodeUtil.typeNameOf(dict,((NewExpr)e).type);
			case TYPE_INFO:
				// 类型接收者（`String.valueOf(x)` 的 `String`、`System.arraycopy` 的
				// `System`）：它本身就是一个类型名，直接当接收者静态类型用。
				return CodeUtil.typeNameOf(dict,(TypeInfo)e);
			case LITERAL_NUMBER:
				return CodeUtil.literalTypeOf(((NumberLiteral)e).value);
			case LITERAL_STRING:
			case LITERAL_TEMPLATE_STRING:
				return dict.req(StdTranslateDict.K_STRING_NAME);
			case LITERAL_BOOL:
				return "bool";
			case LITERAL_CHAR:
				return "char";
			case STATIC_CAST:
				return CodeUtil.typeNameOf(dict,((StaticCast)e).type);
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)e;
				String a=inferType(se.array);
				if(a==null) return null;
				// raw pointer 下标 `arr[0]`（arr: int*/byte*）是借用读取，类型是元素引用 `int&`。
				// 模板匹配时 unify→stripQualifiers 会去掉 &，T 推成 int。必须先判原始 * ——
				// 若先 stripQualifiers 会把 * 一起去掉，arrayInner 拿到裸 int 返回 null，
				// 导致 print(arr[0]) 实参推成 null → print 未单态化 → IR 未绑定调用 → Fault Trap。
				String raw=a.trim();
				if(raw.endsWith("*")) return raw.substring(0,raw.length()-1).trim()+"&";
				// ★ 元素类型从接收者类型的 operator[] **单态化返回类型**推断，不硬编码
				//   字典数组名。T[] 被降级成字典数组类（如 SharedArray<int32>），其成员
				//   operator[](i): T& 按接收者具体模板实参替换后得到 int32& → int32。
				//   这样 `print(gv1[0])` 的实参能推出具体类型 → deduce(print<T>) 成功 →
				//   调用点绑定到单态化 print<int32>，IR 不再走泛型 print<T>（泛型路径里
				//   String.valueOf 的 StringBuilder 临时对象 ARC 配对不完整 → 泄漏）。
				String opElem=subscriptElemFromOperator(a);
				if(opElem!=null) return opElem;
				return arrayInner(stripQualifiers(a));
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)e;
				String t=inferType(te.trueExpr);
				return t!=null?t:inferType(te.falseExpr);
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)e;
				if("!".equals(ue.op)) return "bool";
				return inferType(ue.operand);
			}
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)e;
				String op=be.op;
				if(op!=null&&(op.equals("==")||op.equals("!=")||op.equals("<")||op.equals(">")
							  ||op.equals("<=")||op.equals(">=")||op.equals("&&")||op.equals("||")
							  ||op.equals("instanceof"))){
					// `instanceof` 的结果是 bool —— 漏了这一条会把
					// `print(c instanceof Dog)` 推成 `print<Animal>`，实例化出只接受
					// Animal 的 `__mono_print_N`，IR 报「参数类型不兼容」。
					return "bool";
				}
				if(op!=null&&isAssign(op)) return inferType(be.left);
				String l=inferType(be.left);
				return l!=null?l:inferType(be.right);
			}
			case VALUE_NULL:
				return "null";
			case VALUE_THIS:
				return null;
			default:
				return null;
		}
	}
	/**
	 * 成员调用的返回类型按接收者的模板实参替换（`HashSet<String>.remove` 的 `E` → String）。
	 */
	private String substituteByReceiver(FunctionSymbol fs,FunctionCall fc){
		String rt=fs.returnType;
		// 跨模块导入的符号常常只带了 `void` 占位返回类型（`Object.hashCode` 就是这样，
		// 于是 `String.valueOf(hashCode())` 的实参类型被推成 void，valueOf 推导失败）。
		// 声明 AST 的 returnType 才是权威来源，返回类型不可用时回落到它。
		if(rt==null||"void".equals(CodeUtil.normalizeTypeName(rt))){
			String dr=declaredReturnType(fs);
			// declaredReturnType 对「同名具体函数 + 模板函数」重载故意 fail-closed
			// 返回 null（怕 test(5L) 被推成 int32）。这里带上调用点实参类型再解析一次：
			// 非模板重载按参数类型匹配，模板重载按实参推导 T 后替换返回类型。
			// 两者推得的返回类型一致才采用，否则仍 fail-closed。
			if(dr==null) dr=returnTypeByCallArgs(fs,fc);
			if(dr!=null) rt=dr;
		}
		if(rt==null) return null;
		if(!(fc.callee instanceof MemberAccessExpr ma)||ma.object==null) return rt;
		String ot=inferType(ma.object);
		if(ot==null) return rt;
		Map<String,String> subst=classSubstOf(ot);
		if(subst==null||subst.isEmpty()) return rt;
		return SemanticUtil.substituteType(rt,subst);
	}
	/**
	 * 按调用点实参类型在同名的具体/模板重载里推返回类型。
	 * 只在 {@link #declaredReturnType} 因同名模板重载歧义 fail-closed 后兜底：
	 * `fn test(a:int):int` + `fn test<T>(a:T):T` 并存时，test(5) 两个候选都得
	 * int32、test(5L) 只有模板候选匹配得 int64 —— 用实参就能无歧义地选对。
	 */
	private String returnTypeByCallArgs(FunctionSymbol fs,FunctionCall fc){
		if(fs==null||fc==null) return null;
		String name=fs.originalName!=null?fs.originalName:fs.name;
		if(name==null||name.isEmpty()) return null;
		List<String> ats=new ArrayList<>();
		if(fc.args!=null) for(ASTNode a: fc.args.args) ats.add(inferType(a));
		String found=null;
		boolean ambiguous=false;
		for(FunctionSymbol c: symbolTable.getAllFunctions()){
			String n=c.originalName!=null?c.originalName:c.name;
			if(!name.equals(n)) continue;
			String cr;
			if(c.templateParams.isEmpty()){
				if(!c.matches(ats,symbolTable)) continue;
				cr=c.returnType;
			}
			else{
				List<String> targs=deduce(c,ats);
				if(targs==null||targs.size()!=c.templateParams.size()) continue;
				Map<String,String> subst=new HashMap<>();
				int i=0;
				for(String tp: c.templateParams) subst.put(tp,targs.get(i++));
				cr=SemanticUtil.substituteType(c.returnType,subst);
			}
			if(cr==null||"void".equals(CodeUtil.normalizeTypeName(cr))) continue;
			if(found==null) found=cr;
			else if(!found.equals(cr)){
				ambiguous=true;
				break;
			}
		}
		return ambiguous?null:found;
	}
	/** `HashSet<String>` + 模板声明 `HashSet<E>` → `{E=String}`。 */
	/**
	 * 声明 AST 上写的返回类型（`FunctionSymbol.returnType` 不可信时的兜底）。
	 *
	 * <p>**必须 fail-closed**：同名同参数个数的重载返回类型不一致时一律返回 null。
	 * 实测 `fn test(a: int): int` 与 `fn test<T>(a: T): T` 并存时，占位符号的
	 * declaration 指向哪个重载是不确定的，按它取返回类型会把 `test(5L)` 推成 int32，
	 * 于是 `print<int32>` 实例被一个 int64 实参调用 —— 宁可推不出交回 IR。
	 */
	private String declaredReturnType(FunctionSymbol f){
		if(f==null) return null;
		String name=f.originalName!=null?f.originalName:f.name;
		if(name==null||name.isEmpty()) return null;
		int argc=f.params.size();
		String found=null;
		boolean ambiguous=false;
		// ① 先在同名同参数个数的**成员**里找（`hashCode()` 这类接口方法只挂在 owner 上，
		//    getAllFunctions 里没有）。
		java.util.List<yzrilyzr.niuuu.symbol.FunctionSymbol> cands=new ArrayList<>();
		// owner 类型：符号上的 ownerType 常常是空的（S2 的占位符号），回落到声明 AST 的父链
		// —— `Object.toString` 里裸调 `hashCode()` 就是这样，不回落就找不到任何候选。
		String ownerName=f.ownerType!=null?f.ownerType:declaringTypeName(f.declaration);
		yzrilyzr.niuuu.symbol.TypeSymbol owner=ownerName!=null?symbolTable.getType(ownerName):null;
		if(owner==null&&ownerName!=null){
			owner=symbolTable.lookupTypeModuleUnique(CodeUtil.stripGenerics(ownerName));
		}
		if(owner!=null){
			for(Map<String,FunctionSymbol> table: List.of(owner.methods,owner.staticMethods)){
				for(FunctionSymbol c: table.values()){
					String n=c.originalName!=null?c.originalName:c.name;
					if(name.equals(n)&&c.params.size()==argc) cands.add(c);
				}
			}
		}
		// ② 自由函数
		if(cands.isEmpty()){
			for(FunctionSymbol c: symbolTable.getAllFunctions()){
				String n=c.originalName!=null?c.originalName:c.name;
				if(name.equals(n)&&c.params.size()==argc) cands.add(c);
			}
		}
		for(FunctionSymbol c: cands){
			String rt=c.returnType;
			if(rt==null||"void".equals(CodeUtil.normalizeTypeName(rt))) continue;
			// 返回类型里还带模板参数（`fn test<T>(a:T):T`）= 这个候选的返回类型依赖
			// 调用点推导，**不能**拿来当「唯一答案」：`test(5L)` 的同名重载里有
			// `test(int):int` 和 `test<T>(T):T`，滤掉模板候选只剩 int32，就会把
			// int64 的调用推成 int32（`print<int32>` 被 int64 实参调用 → 硬错）。
			// 这种情况一律按「推不出」处理，交回 IR。
			if(mentionsAny(rt,new ArrayList<>(c.templateParams))){
				ambiguous=true;
				break;
			}
			if(found==null) found=rt;
			else if(!found.equals(rt)){
				ambiguous=true;
				break;
			}
		}
		if(ambiguous||found==null) return null;
		return found;
	}
	/**
	 * 从接收者类型的 operator[] 单态化实例返回类型推断下标元素类型。
	 * 不硬编码字典数组类名：类模板 operator[] 声明返回 `T&`，用接收者具体模板实参
	 * 替换得到元素引用类型（如 SharedArray&lt;int32&gt; → int32&amp;），再去掉 & 得元素类型。
	 * 跨模块 std 类型（SharedArray 等）在用户模块里 methods 已注册，可用。
	 */
	private String subscriptElemFromOperator(String arrayType){
		if(arrayType==null) return null;
		String base=CodeUtil.stripGenerics(arrayType);
		yzrilyzr.niuuu.symbol.TypeSymbol ts=symbolTable.getType(base);
		if(ts==null) return null;
		yzrilyzr.niuuu.symbol.FunctionSymbol op=null;
		for(yzrilyzr.niuuu.symbol.FunctionSymbol m: ts.methods.values()){
			if("operator[]".equals(m.originalName)){
				op=m;
				break;
			}
		}
		if(op==null) return null;
		String rt=op.returnType;
		if(rt==null||"void".equals(CodeUtil.normalizeTypeName(rt))) return null;
		Map<String,String> subst=classSubstOf(arrayType);
		if(subst!=null&&!subst.isEmpty()) rt=SemanticUtil.substituteType(rt,subst);
		// 只去引用后缀 &，保留指针 *（指针元素类型必须保留给 deduce）。
		while(rt.endsWith("&")) rt=rt.substring(0,rt.length()-1).trim();
		return rt.isEmpty()?null:rt;
	}
	private Map<String,String> classSubstOf(String typeName){
		if(typeName==null) return null;
		int lt=typeName.indexOf('<');
		int gt=typeName.lastIndexOf('>');
		if(lt<=0||gt<=lt) return null;
		String base=typeName.substring(0,lt);
		yzrilyzr.niuuu.symbol.TypeSymbol tpl=symbolTable.getType(base);
		if(tpl==null||tpl.templateParams.isEmpty()) return null;
		List<String> args=SemanticUtil.splitTopLevel(typeName.substring(lt+1,gt));
		if(args.size()!=tpl.templateParams.size()) return null;
		Map<String,String> subst=new LinkedHashMap<>();
		int i=0;
		for(String p: tpl.templateParams) subst.put(p,args.get(i++));
		return subst;
	}
	private void collectDeclSources(){
		for(NiuUuASTRoot root: astRoots){
			if(root==null) continue;
			collectDeclSources(root,root.sourceName);
		}
	}
	private void collectDeclSources(ASTNode n,String sourceName){
		if(n==null) return;
		if(n instanceof FunctionDecl||n instanceof ConstructorFuncDecl
		   ||n instanceof DestructorFuncDecl||n instanceof ClassDecl
		   ||n instanceof StructDecl||n instanceof InterfaceDecl||n instanceof EnumDecl){
			declSource.put(n,sourceName);
		}
		for(ASTNode c: n.getChildren()) collectDeclSources(c,sourceName);
	}
	private static final class PendingInstance{
		final String cloneName;
		final FunctionDecl clone;
		final String sourceName;
		final String ownerType;
		final boolean isStatic;
		/**
		 * owner 在依赖模块（std）：走 cloneKeepSemantic + rebind，不重跑 S1/S2。
		 */
		final boolean rebindPath;
		final List<FunctionCall> calls=new ArrayList<>();
		/**
		 * 模板函数体里闭包被特化后产生的 struct/make 节点，flush 时挂进实例 root。
		 */
		final List<ASTNode> synthesized=new ArrayList<>();
		FunctionSymbol symbol;
		PendingInstance(String cloneName,FunctionDecl clone,String sourceName,String ownerType,
						boolean isStatic,boolean rebindPath){
			this.cloneName=cloneName;
			this.clone=clone;
			this.sourceName=sourceName;
			this.ownerType=ownerType;
			this.isStatic=isStatic;
			this.rebindPath=rebindPath;
		}
	}
}


















