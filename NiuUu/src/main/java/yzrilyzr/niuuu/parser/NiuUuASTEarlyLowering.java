package yzrilyzr.niuuu.parser;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * AST Early Lowering —— 纯语法糖阶段
 * <p>
 * 只做不需要语义信息的展开：
 * <ul>
 *   <li>"abc" → new String(&lt;bytes&gt;, len, StringEncoding.UTF8)</li>
 *   <li>[a,b,c] 同构字面量 → new Array&lt;T&gt;(&lt;literal&gt;, len, true)</li>
 *   <li>[1, new Foo()] 混合字面量 → 展开为 Array&lt;Object&gt; + 逐元素赋值（基本类型装箱）</li>
 *   <li>new T[N] / new T*[N] → new Array&lt;T'&gt;(N)</li>
 *   <li>显式引用类型 + 数字字面量 → 装箱</li>
 * </ul>
 * <p>
 * 不做（留给后续阶段）：
 * <ul>
 *   <li>auto 类型推断（语义分析）</li>
 *   <li>拆箱（语义分析）</li>
 *   <li>var c = 123 → 推断 int（语义分析）</li>
 *   <li>a = 456（a 已是 Object）的自动装箱（语义分析）</li>
 *   <li>[556,2,e] 这种含未知类型的数组字面量 → 保留（语义分析）</li>
 *   <li>retain / release 插入（Drop Elaboration）</li>
 * </ul>
 */
public class NiuUuASTEarlyLowering{
	/**
	 * 全局已用的文件名标签（跨线程唯一，保证闭包结构体名不撞）
	 */
	private static final java.util.Set<String> cloUsedTags=java.util.Collections.synchronizedSet(new java.util.HashSet<>());
	/**
	 * `lhs = [ ... ]` → `var __arrlit_N = new Array<E>(len); __arrlit_N[i]=expr; lhs = __arrlit_N;`
	 * 数组缓冲区走标准库分配（Object.operator_new_array），不留裸 allocate 的未跟踪块。
	 */
	private static int arrLitSeq=0;
	/**
	 * 本次编译的 stdTranslate 词典（显式构造传入，无 ThreadLocal）。
	 */
	private final StdTranslateDict d;
	/**
	 * 本实例的闭包 lowering 状态（替代原 cloTL ThreadLocal）。
	 */
	private final CloState cloState=new CloState();
	public NiuUuASTEarlyLowering(StdTranslateDict dict){
		this.d=dict;
	}
	/**
	 * 静态入口：用本次项目的词典跑早期 lowering。
	 */
	public static void lower(NiuUuASTRoot root,yzrilyzr.niuuu.project.StdTranslateDict dict){
		if(root==null) return;
		new NiuUuASTEarlyLowering(dict).lower0(root);
	}
	/**
	 * 补跑「栈上定长数组」降级：顶层代码块在 S6 被收进 {@code _module_load_}
	 * 函数体后才有合法栈帧，此时把这些块里的 {@code var a: T[N];} 展开成
	 * {@code stack_allocate + Array<T>.wrap_ref}（与普通函数体内完全相同的序列）。
	 *
	 * <p>只处理目标形态（无初始化器 + isArr + arrLen），其余节点原样保留；
	 * 已展开的产物不再是该形态，因此天然幂等。
	 */
	public static void lowerStackArraysIn(StdTranslateDict dict,List<ASTNode> nodes){
		if(nodes==null) return;
		new NiuUuASTEarlyLowering(dict).lowerStackArraysIn0(nodes);
	}
	/**
	 * 静态工厂：在本次项目词典内合成字符串常量。
	 */
	public static NewExpr makeStringNew(String text,yzrilyzr.niuuu.project.StdTranslateDict dict){
		return new NiuUuASTEarlyLowering(dict).lowerStringLiteral(new StringLiteral(text));
	}
	private CloState clo(){
		return cloState;
	}
	private java.util.Set<String> cloVars(){
		return clo().vars;
	}
	private void lower0(NiuUuASTRoot root){
		CloState st=clo();
		st.scopes.clear();
		st.synth.clear();
		st.vars.clear();
		st.fnRet.clear();
		st.fnCloVars.clear();
		st.asyncPools.clear();
		st.structTypes.clear();
		st.typeAliases.clear();
		st.fileFns.clear();
		st.seq=0;
		st.prefix="__Closure_"+closureFileTag(root)+"_";
		st.scopes.push(new java.util.LinkedHashMap<>());
		// 预扫描 async 函数声明（`await f()` 的 lower 需要知道 f 的池名；
		// 顶层语句顺序无关，避免 await 出现在声明之前时拿不到池名）
		for(ASTNode n: root.nodes){
			if(n==null) continue;
			if(n.getType()==ASTType.FUNC_DECL){
				recordAsyncPool((FunctionDecl)n);
				// 函数指针包装用：记录本文件顶层函数签名
				FunctionDecl fd=(FunctionDecl)n;
				if(fd.name!=null) st.fileFns.put(fd.name.value,fd);
			}
			else if(n.getType()==ASTType.STRUCT_DECL&&((StructDecl)n).name!=null){
				st.structTypes.add(CodeUtil.typeNameOf(d,((StructDecl)n).name));
			}
			else if(n.getType()==ASTType.TYPE_ALIAS){
				TypeAlias ta=(TypeAlias)n;
				if(ta.source!=null&&ta.source.name!=null&&ta.target!=null){
					st.typeAliases.put(ta.source.name.value,CodeUtil.typeNameOf(d,ta.target));
				}
			}
		}
		// 预扫描所有 var 声明的类型（含函数体内局部），供数组字面量的非字面量元素
		// （如函数指针变量 f1ptr）推断元素类型——不再静默降级成 Object。
		collectDeclaredTypes(root,st.declaredTypes);
		st.varArrayElems.clear();
		// 顶层**代码块**内的 `var a: T[N];` 必须在这里就展开，不能留给 S6
		// （ModuleLoadLowering.buildFunction 的补跑）：那时 S1/S2 已经结束，
		// 新合成的 `Array<T>.wrap_ref(...)` 调用不会被语义分析绑定类型，
		// ARC 的 typeNameOfExpr 得到 null → isBirthOwned 保守判"借用右值"，
		// 对包装对象多补一次 retain（块尾只 release 一次 → SRef=1 泄漏）。
		// 注意只展开块内的：根级 `var a: T[N];` 是全局对象，栈帧指针出函数即失效。
		for(ASTNode topN: root.nodes){
			if(topN!=null&&topN.getType()==ASTType.BLOCK)
				lowerStackArraysIn(d,((CodeBlock)topN).nodes);
		}
		root.nodes=lowerStmtList(root.nodes);
		st.scopes.clear();
		if(!st.synth.isEmpty()){
			// 注意：必须**原地**追加。调用方持有的是解析时那个 list 对象，
			// 换一个新 list 赋给 root.nodes 的话合成声明会被丢掉（表现为"闭包没生成、类型找不到"）。
			if(root.nodes!=null) root.nodes.addAll(st.synth);
			st.synth.clear();
		}
	}
	private void lowerStackArraysIn0(List<ASTNode> nodes){
		if(nodes==null) return;
		for(int i=0;i<nodes.size();i++){
			ASTNode n=nodes.get(i);
			if(n==null) continue;
			if(n.getType()==ASTType.BLOCK){
				lowerStackArraysIn(d,((CodeBlock)n).nodes);
				continue;
			}
			if(n.getType()!=ASTType.VAR_STMT) continue;
			ValueDeclStatement stmt=(ValueDeclStatement)n;
			if(stmt.values.size()!=1) continue;
			ValueDeclarator decl=stmt.values.get(0);
			if(decl.initializer!=null||decl.type==null||!decl.type.isArr||decl.type.arrLen==null||decl.type.isRawPtr||decl.type.name==null||decl.type.name.value==null)
				continue;
			List<ASTNode> rep=expandStackArray(decl);
			nodes.remove(i);
			nodes.addAll(i,rep);
			i+=rep.size()-1;
		}
	}
	// (removed stray duplicate dict field; use d)
	private void scanArrLits(ASTNode node,java.util.List<ASTNode> pre){
		if(node==null) return;
		if(node.getType()==ASTType.FUNC_CALL){
			FunctionCall fc=(FunctionCall)node;
			if(fc.args!=null){
				for(int i=0;i<fc.args.args.size();i++){
					ASTNode a=fc.args.args.get(i);
					if(a instanceof ArrayLiteral al){
						String elem=inferStaticElementType(al.array);
						if(elem==null)
							throw new yzrilyzr.niuuu.parser.NiuUuTypeError("数组字面量作为实参时元素类型无法静态推断；"+"请给数组显式元素类型（如 cast 或声明变量）后再传参，IR 不再兜底数组字面量");
						String tmp="__arrlit_"+(arrLitSeq++);
						pre.addAll(buildArrayLiteralInit(tmp,al,elem));
						Identifier ref=new Identifier(tmp);
						fc.args.args.set(i,ref);
					}
				}
			}
		}
		for(ASTNode c: node.getChildren()) scanArrLits(c,pre);
	}
	/**
	 * 生成 var __arrlit: Array<E> = new Array<E>(len); __arrlit[i]=elem; ...
	 */
	private java.util.List<ASTNode> buildArrayLiteralInit(String tmp,ArrayLiteral lit,String elemTypeName){
		java.util.List<ASTNode> out=new java.util.ArrayList<>();
		elemTypeName=CodeUtil.normalizeTypeName(elemTypeName);
		TypeInfo elemType=makeType(elemTypeName);
		TypeInfo arrayType=makeType(CLS_ARRAY());
		arrayType.templateTypeName=new java.util.ArrayList<>();
		arrayType.templateTypeName.add(elemType);
		ValueDeclarator vd=new ValueDeclarator();
		vd.name=new Identifier(tmp);
		vd.type=arrayType;
		NewExpr arrayNew=new NewExpr();
		arrayNew.type=arrayType;
		arrayNew.isRaw=false;
		ArgumentList ctorArgs=new ArgumentList();
		ctorArgs.args=new java.util.ArrayList<>();
		ctorArgs.args.add(new NumberLiteral(String.valueOf(lit.array.size())));
		arrayNew.args=ctorArgs;
		vd.initializer=arrayNew;
		ValueDeclStatement declStmt=new ValueDeclStatement();
		declStmt.values=new java.util.ArrayList<>();
		declStmt.values.add(vd);
		out.add(declStmt);
		boolean boxed=CodeUtil.isBoxedType(d,elemTypeName)||CLS_OBJECT().equals(elemTypeName)||CLS_STRING().equals(elemTypeName);
		for(int i=0;i<lit.array.size();i++){
			ASTNode elem=lit.array.get(i);
			SubscriptExpr sub=new SubscriptExpr();
			sub.array=new Identifier(tmp);
			sub.index=new NumberLiteral(String.valueOf(i));
			ASTNode rhs;
			if(elem instanceof NumberLiteral) rhs=boxed?makeBox((NumberLiteral)elem):elem;
			else if(elem instanceof BooleanLiteral) rhs=boxed?makeBoxBool((BooleanLiteral)elem):elem;
			else if(elem instanceof StringLiteral) rhs=lowerStringLiteral((StringLiteral)elem);
			else rhs=elem;
			BinaryExpr assign=new BinaryExpr(sub,"=",rhs);
			sub.setParent(assign);
			if(rhs!=null) rhs.setParent(assign);
			out.add(assign);
		}
		return out;
	}
	/**
	 * 闭包结构体名里的文件标签。`root.sourceName` 是解析**之后**才回填的，
	 * 这里退化成"第一个顶层声明的名字"；再撞就加序号（必须唯一，否则语义阶段找不到类型）。
	 */
	private String closureFileTag(NiuUuASTRoot root){
		String tag=root.sourceName!=null&&!root.sourceName.isEmpty()?sanitizeName(root.sourceName):sanitizeName(firstTopLevelName(root.nodes));
		if(tag==null||tag.isEmpty()) tag="file";
		String cand=tag;
		int n=1;
		while(!cloUsedTags.add(cand)) cand=tag+"_"+sanitizeName(String.valueOf(n++));
		return cand;
	}
	private String firstTopLevelName(List<ASTNode> nodes){
		if(nodes==null) return null;
		for(ASTNode n: nodes){
			if(n==null) continue;
			ASTType t=n.getType();
			if(t==ASTType.CLASS_DECL&&((ClassDecl)n).name!=null) return CodeUtil.typeNameOf(d,((ClassDecl)n).name);
			if(t==ASTType.STRUCT_DECL&&((StructDecl)n).name!=null) return CodeUtil.typeNameOf(d,((StructDecl)n).name);
			if(t==ASTType.FUNC_DECL&&((FunctionDecl)n).name!=null) return ((FunctionDecl)n).name.value;
			if(t==ASTType.INTERFACE_DECL&&((InterfaceDecl)n).name!=null) return CodeUtil.typeNameOf(d,((InterfaceDecl)n).name);
		}
		return null;
	}
	/**
	 * 类型名/文件名 → 合法标识符片段
	 */
	private String sanitizeName(String s){
		if(s==null) return null;
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			sb.append(Character.isLetterOrDigit(c)?c:'_');
		}
		return sb.toString();
	}
	// ============================================================
	// 语句列表处理（负责展开多语句）
	// ============================================================
	private List<ASTNode> lowerStmtList(List<ASTNode> nodes){
		if(nodes==null) return null;
		List<ASTNode> result=new ArrayList<>();
		for(ASTNode node: nodes){
			if(node==null) continue;
			List<ASTNode> expanded=tryExpandVarStmt(node);
			if(expanded==null) expanded=tryExpandArrayAssign(node);
			if(expanded!=null){
				for(ASTNode e: expanded) lowerNode(e);
				result.addAll(expanded);
			}
			else{
				// 用 lowerNode 的返回值替换节点：for-in 等语法糖会在此降级成
				// 全新的 ForStatement（不是就地改写），必须接住返回值。
				ASTNode lowered=lowerNode(node);
				if(lowered!=null) node=lowered;
				// 扫描语句里 FUNC_CALL 的数组字面量实参，展开成 Array<E>(len)+逐元素赋值
				java.util.List<ASTNode> argPre=new java.util.ArrayList<>();
				scanArrLits(node,argPre);
				result.addAll(argPre);
				result.add(node);
			}
		}
		return result;
	}
	// ============================================================
	// 尝试展开：var x = [1, new Foo()] → 多条语句
	// ============================================================
	private List<ASTNode> tryExpandVarStmt(ASTNode node){
		if(node==null||node.getType()!=ASTType.VAR_STMT) return null;
		ValueDeclStatement stmt=(ValueDeclStatement)node;
		if(stmt.values.size()!=1) return null;
		ValueDeclarator decl=stmt.values.get(0);
		// 栈上定长数组 `var a: T[N];`（malabehavior「数组」）：
		//   var _a: T* = cast<T*>(__niuuu_stack_allocate(__niuuu_sizeof(T) * N));
		//   var a: T[] = Array<T>.wrap_ref(_a, N);
		// 展开后 IR 只看到"一个内建分配 + 一次普通静态方法调用"，不再需要 wrap_ref 特判。
		if(decl.initializer==null&&decl.type!=null&&decl.type.isArr&&decl.type.arrLen!=null&&!decl.type.isRawPtr&&decl.type.name!=null&&decl.type.name.value!=null&&clo().fnDepth>0){
			// 顶层 `var a: T[N];` 是全局对象，不在这里展开（栈帧指针出函数即失效）
			return expandStackArray(decl);
		}
		if(!(decl.initializer instanceof ArrayLiteral)) return null;
		// const 数组 = 槽位不能重绑定（引用不可变），数组内容本身可变 —— 语义与普通数组
		// 完全一致，只是 decl.isConst 标记槽位只读。因此 const 数组同样走逐元素赋值降级，
		// IR 不再看到 ArrayLiteral。元素级 const（Array<const T>）同理。
		ArrayLiteral lit=(ArrayLiteral)decl.initializer;
		// 所有 var 声明的数组字面量都走运行期路径：new Array<E>(len) + arr[n]=expr。
		// 这样数组缓冲区由标准库分配（Object.operator_new_array），不会留下
		// 裸 allocate 的未跟踪块（EmptyArrayByteProbe 的 `var mag: byte[] = []`）。
		return expandArrayInit(stmt,decl,lit);
	}
	private List<ASTNode> tryExpandArrayAssign(ASTNode node){
		if(!(node instanceof BinaryExpr be)||!"=".equals(be.op)) return null;
		if(!(be.right instanceof ArrayLiteral lit)) return null;
		String elemTypeName=inferStaticElementType(lit.array);
		if(elemTypeName==null) elemTypeName=CLS_OBJECT();
		String tmp="__arrlit_"+(arrLitSeq++);
		TypeInfo elemType=makeType(elemTypeName);
		TypeInfo arrayType=makeType(CLS_ARRAY());
		arrayType.templateTypeName=new ArrayList<>();
		arrayType.templateTypeName.add(elemType);
		// var __arrlit_N: Array<E> = new Array<E>(len);
		ValueDeclarator vd=new ValueDeclarator();
		vd.name=new Identifier(tmp);
		vd.type=arrayType;
		NewExpr arrayNew=new NewExpr();
		arrayNew.type=arrayType;
		arrayNew.isRaw=false;
		ArgumentList ctorArgs=new ArgumentList();
		ctorArgs.args=new ArrayList<>();
		ctorArgs.args.add(new NumberLiteral(String.valueOf(lit.array.size())));
		arrayNew.args=ctorArgs;
		vd.initializer=arrayNew;
		ValueDeclStatement declStmt=new ValueDeclStatement();
		declStmt.values=new ArrayList<>();
		declStmt.values.add(vd);
		List<ASTNode> out=new ArrayList<>();
		out.add(declStmt);
		boolean boxed=CodeUtil.isBoxedType(d,elemTypeName)||CLS_OBJECT().equals(elemTypeName)||CLS_STRING().equals(elemTypeName);
		for(int i=0;i<lit.array.size();i++){
			ASTNode elem=lit.array.get(i);
			SubscriptExpr sub=new SubscriptExpr();
			sub.array=new Identifier(tmp);
			sub.index=new NumberLiteral(String.valueOf(i));
			ASTNode rhs;
			if(elem instanceof NumberLiteral){
				rhs=boxed?makeBox((NumberLiteral)elem):elem;
			}
			else if(elem instanceof BooleanLiteral){
				rhs=boxed?makeBoxBool((BooleanLiteral)elem):elem;
			}
			else if(elem instanceof StringLiteral){
				rhs=lowerStringLiteral((StringLiteral)elem);
			}
			else{
				rhs=elem;
			}
			out.add(new BinaryExpr(sub,"=",rhs));
		}
		be.right=new Identifier(tmp);
		out.add(be);
		return out;
	}
	private List<ASTNode> expandArrayInit(ValueDeclStatement stmt,ValueDeclarator decl,ArrayLiteral lit){
		validateArrayLiteralValueTypes(lit);
		int len=lit.array.size();
		// 1. 元素类型：优先用声明的类型（`var a: byte[] = []` → byte），否则静态推断，
		//    再退化为 Object。全部走标准库 new Array<E>(len)，元素在 IR 之前由普通
		//    赋值语句填入（运行期字面量；编译期 rodata 是另行优化，不影响语义）。
		String elemTypeName=null;
		if(decl.type!=null&&decl.type.isArr&&decl.type.name!=null&&decl.type.name.value!=null){
			String raw=decl.type.name.value;
			if(!raw.isEmpty()&&!"auto".equals(raw)&&!"null".equals(raw)) elemTypeName=raw;
		}
		// Array<T>（模板类形式，isArr=false）声明：元素类型就是模板实参 T。
		if(elemTypeName==null&&decl.type!=null&&decl.type.name!=null&&CLS_ARRAY().equals(
				decl.type.name.value)&&decl.type.templateTypeName!=null&&!decl.type.templateTypeName.isEmpty()&&decl.type.templateTypeName.get(
				0)!=null&&decl.type.templateTypeName.get(0).name!=null) elemTypeName=decl.type.templateTypeName.get(0).name.value;
		boolean explicitElem=elemTypeName!=null&&!CLS_OBJECT().equals(elemTypeName);
		if(elemTypeName==null) elemTypeName=inferStaticElementType(lit.array);
		if(elemTypeName==null){
			// 有显式元素类型声明却推不出统一元素类型 → 函数指针/lambda 混存等非法场景，
			// 报编译错误（不能静默降级 Object：函数指针/lambda 不能装箱、不能与 Object 混存）。
			elemTypeName=CLS_OBJECT();
		}
		// 有显式元素类型时，逐元素校验类型一致性（非字面量元素按声明类型表）。
		if(explicitElem) checkArrayElemTypes(lit.array,elemTypeName);
		TypeInfo elemType=makeType(elemTypeName);
		TypeInfo arrayType=makeType(CLS_ARRAY());
		arrayType.templateTypeName=new ArrayList<>();
		arrayType.templateTypeName.add(elemType);
		decl.type=arrayType;
		if(decl.name!=null&&decl.name.value!=null) clo().varArrayElems.put(decl.name.value,elemTypeName);
		// 2. initializer：new Array<E>(N)（标准库分配，走 Object.operator_new_array）
		NewExpr arrayNew=new NewExpr();
		arrayNew.type=arrayType;
		arrayNew.isRaw=false;
		ArgumentList args=new ArgumentList();
		args.args=new ArrayList<>();
		args.args.add(new NumberLiteral(String.valueOf(len)));
		arrayNew.args=args;
		decl.initializer=arrayNew;
		// 3. 逐元素赋值语句 arr[n] = expr（expr 按元素类型装箱/转换）
		boolean boxed=CodeUtil.isBoxedType(d,elemTypeName)||CLS_OBJECT().equals(elemTypeName)||CLS_STRING().equals(elemTypeName);
		List<ASTNode> result=new ArrayList<>();
		result.add(stmt);
		for(int i=0;i<len;i++){
			ASTNode elem=lit.array.get(i);
			SubscriptExpr sub=new SubscriptExpr();
			sub.array=new Identifier(decl.name.value);
			sub.index=new NumberLiteral(String.valueOf(i));
			ASTNode rhs;
			if(elem instanceof NumberLiteral){
				rhs=boxed?makeBox((NumberLiteral)elem):elem;
			}
			else if(elem instanceof BooleanLiteral){
				rhs=boxed?makeBoxBool((BooleanLiteral)elem):elem;
			}
			else if(elem instanceof StringLiteral){
				rhs=lowerStringLiteral((StringLiteral)elem);
			}
			else{
				rhs=elem;   // NewExpr / NullValue 保持不变
			}
			result.add(new BinaryExpr(sub,"=",rhs));
		}
		return result;
	}
	// ============================================================
	// 节点分发（就地降级）
	// ============================================================
	private ASTNode lowerNode(ASTNode node){
		if(node==null) return null;
		ASTType type=node.getType();
		if(type==null) return node;
		switch(type){
			case BLOCK:{
				CodeBlock blk=(CodeBlock)node;
				clo().scopes.push(new java.util.LinkedHashMap<>());
				blk.nodes=lowerStmtList(blk.nodes);
				clo().scopes.pop();
				return node;
			}
			case CLASS_DECL:{
				ClassDecl cd=(ClassDecl)node;
				cd.fields.replaceAll(valueDeclStatement->(ValueDeclStatement)lowerNode(valueDeclStatement));
				for(int i=0;i<cd.constructors.size();i++) lowerNode(cd.constructors.get(i));
				for(int i=0;i<cd.methods.size();i++) lowerNode(cd.methods.get(i));
				if(cd.destructor!=null) lowerNode(cd.destructor);
				return node;
			}
			case STRUCT_DECL:{
				StructDecl sd=(StructDecl)node;
				sd.fields.replaceAll(this::lowerNode);
				for(int i=0;i<sd.constructors.size();i++) lowerNode(sd.constructors.get(i));
				for(int i=0;i<sd.methods.size();i++) lowerNode(sd.methods.get(i));
				if(sd.destructor!=null) lowerNode(sd.destructor);
				return node;
			}
			case INTERFACE_DECL:{
				InterfaceDecl id=(InterfaceDecl)node;
				for(int i=0;i<id.methods.size();i++) lowerNode(id.methods.get(i));
				return node;
			}
			case FUNC_DECL:{
				FunctionDecl fd=(FunctionDecl)node;
				// 每个函数独立统计"函数体里的闭包局部变量"，避免串到别的函数
				clo().fnCloVars.clear();
				// async 是纯语法糖（规范 L666-698）：修饰符摘掉后变成普通同步函数；
				// 池名已由预扫描 recordAsyncPool 记入 asyncPools，await 调用点据此生成
				// AsyncTask.getPool("Pool").post(f)/getGlobalPool().post(f).get()。
				if(fd.name!=null){
					for(int i=fd.modifiers.size()-1;i>=0;i--){
						if(fd.modifiers.get(i)!=null&&fd.modifiers.get(i).getType()==ASTType.ASYNC_MODIFIER){
							fd.modifiers.remove(i);
						}
					}
				}
				clo().scopes.push(new java.util.LinkedHashMap<>());
				clo().fnDepth++;
				if(fd.arguments!=null) lowerNode(fd.arguments);
				if(fd.code!=null) lowerNode(fd.code);
				clo().fnDepth--;
				clo().scopes.pop();
				// item 20：没有写返回类型的函数，如果它 return 的是闭包创建调用，
				// 就把返回类型补成闭包结构体 —— 规范原例
				// `fn makeCounter(){ ... return [count]() -> {...}; }` 依赖这一点。
				if(fd.name!=null){
					if(fd.returnType==null){
						String rt=closureReturnOfBody(fd.code);
						if(rt!=null) fd.returnType=makeType(rt);
					}
					if(fd.returnType!=null) clo().fnRet.put(fd.name.value,CodeUtil.typeNameOf(d,fd.returnType));
				}
				return node;
			}
			case CONSTRUCTOR_DECL:{
				ConstructorFuncDecl cd=(ConstructorFuncDecl)node;
				clo().scopes.push(new java.util.LinkedHashMap<>());
				clo().fnDepth++;
				if(cd.arguments!=null) lowerNode(cd.arguments);
				for(int i=0;i<cd.initializers.size();i++) lowerNode(cd.initializers.get(i));
				if(cd.code!=null) lowerNode(cd.code);
				clo().fnDepth--;
				clo().scopes.pop();
				return node;
			}
			case DESTRUCTOR_DECL:{
				DestructorFuncDecl dd=(DestructorFuncDecl)node;
				clo().scopes.push(new java.util.LinkedHashMap<>());
				clo().fnDepth++;
				if(dd.code!=null) lowerNode(dd.code);
				clo().fnDepth--;
				clo().scopes.pop();
				return node;
			}
			case LAMBDA_EXPR:{
				LambdaExpr le=(LambdaExpr)node;
				if(le.parameterList!=null) lowerNode(le.parameterList);
				if(le.body!=null) le.body=lowerNode(le.body);
				// item 20：带捕获列表的闭包降级成「匿名结构体 + 创建函数」
				ASTNode cl=lowerClosure(le);
				if(cl==null){
					// 只有 async lambda 会走到这里（同步 lambda 一定会被降级）。
					// LAMBDA_EXPR 是 IR 的非法节点（NiuUuASTToIRChecker 会拒），
					// 所以这里必须给明确诊断，而不是让它漏到 IR 前置才炸。
					throw new RuntimeException("[IR] async lambda 尚未支持语法糖降级：IR 不认识 LAMBDA_EXPR");
				}
				return cl;
			}
			case PARAM_LIST:{
				ParameterList pl=(ParameterList)node;
				for(int i=0;i<pl.params.size();i++){
					lowerNode(pl.params.get(i));
					Parameter p=pl.params.get(i);
					if(p!=null&&p.name!=null){
						cloDefine(p.name.value,p.type!=null?CodeUtil.typeNameOf(d,p.type):"int");
					}
				}
				return node;
			}
			case PARAMETER:{
				Parameter p=(Parameter)node;
				if(p.defVal instanceof StringLiteral){
					p.defVal=lowerStringLiteral((StringLiteral)p.defVal);
				}
				else if(p.defVal!=null){
					p.defVal=lowerNode(p.defVal);
				}
				return node;
			}
			case INITIALIZER_ENTRY:{
				InitializerEntry ie=(InitializerEntry)node;
				if(ie.args!=null&&ie.args.args!=null){
					ie.args.args.replaceAll(this::lowerNode);
					if(ie.args.args.size()==1) ie.expr=ie.args.args.get(0);
				}
				else if(ie.expr instanceof StringLiteral){
					ie.expr=lowerStringLiteral((StringLiteral)ie.expr);
				}
				else if(ie.expr!=null){
					ie.expr=lowerNode(ie.expr);
				}
				return node;
			}
			case VAR_STMT:{
				ValueDeclStatement vds=(ValueDeclStatement)node;
				for(ValueDeclarator d: vds.values){
					lowerNode(d);
					if(d!=null&&d.name!=null){
						String cloTn=null;
						boolean fnTypedDecl=d.type!=null&&isFuncTypeName(CodeUtil.typeNameOf(this.d,d.type));
						if(d.type!=null){
							String tn=CodeUtil.typeNameOf(this.d,d.type);
							// item 20：登记变量（闭包捕获时要拿它的类型）
							cloDefine(d.name.value,tn);
							if(tn.startsWith("__Closure_")) cloTn=tn;
						}
						// 函数指针类型声明 + `&fn` / 裸函数名初始化 → 包装成无捕获闭包
						// （函数指针统一用闭包对象表示，见 lowerWrapClosure）
						if(fnTypedDecl&&d.initializer!=null){
							ASTNode wrapped=tryWrapFnRef(d.initializer);
							if(wrapped!=null) d.initializer=wrapped;
						}
						// 初始值是闭包创建调用 / 返回闭包的函数 → 也是闭包变量
						if(cloTn==null&&d.initializer instanceof FunctionCall){
							ASTNode cal=((FunctionCall)d.initializer).callee;
							if(cal instanceof Identifier){
								String fv=((Identifier)cal).value;
								if(fv.startsWith("__Closure_make_")){
									cloTn="__Closure_"+fv.substring("__Closure_make_".length());
								}
								else{
									// `const counter = makeCounter();` —— 看本文件里该函数的返回类型
									String rt=clo().fnRet.get(fv);
									if(rt!=null&&rt.startsWith("__Closure_")) cloTn=rt;
								}
							}
						}
						if(cloTn!=null){
							// 规范原例 `const counter = makeCounter();` 没写类型：把合成类型**补进 AST**。
							// 否则符号表里是 auto，IR 期查不到 __fn 字段（表现为打印无声消失）。
							if(d.type==null){
								d.type=makeType(cloTn);
								cloDefine(d.name.value,cloTn);
							}
							// 声明类型是函数指针类型时**不**登记闭包变量：调用不改写成
							// `x.__fn(x,...)`（那要求 x 是具体闭包结构体类型），保持
							// `x(args)` 走 IR 的函数指针统一调用约定（load [x+__fn] 注入 x）。
							if(!fnTypedDecl){
								cloVars().add(d.name.value);
								// `return cl;` 需要据此给函数补闭包返回类型
								clo().fnCloVars.put(d.name.value,cloTn);
							}
						}
					}
				}
				return node;
			}
			case VAR_DECL:{
				lowerVarDecl((ValueDeclarator)node);
				return node;
			}
			case LITERAL_STRING:{
				// 字符串字面量 = "String 对象"语义 → new String(<lit>, StringEncoding.UTF8)。
				// IR 阶段对 StringLiteral 直接生成 string_t*（rodata 文本地址），
				// 所以这里必须包一层 String 构造（例外：`new String("x", UTF8)` 的第一
				// 实参由 lowerNewExpr 保持字面量，作为 byte* 传给构造）。
				return lowerStringLiteral((StringLiteral)node);
			}
			case LITERAL_REGEXP:{
				// 正则字面量是语法糖（规范 L652-664）：/expr/flags →
				// Pattern.compile("expr", flags)。Pattern 标准库未实现时编译期即报错（非静默）。
				return lowerRegexp((RegularExpressionLiteral)node);
			}
			case EXPR_NEW:{
				return lowerNewExpr((NewExpr)node);
			}
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)node;
				be.left=lowerNode(be.left);
				// 赋值/复合赋值的右侧 String 字面量也要 materialize 成真正的 String 对象：
				// 否则存进字段/全局/数组元素的是 rodata 里的 string_t 指针，
				// 之后读 String.length 会读到垃圾（`p.s = "ok"` 崩溃就是这个原因）。
				if(be.right instanceof StringLiteral&&("+=".equals(be.op)||"=".equals(be.op))){
					be.right=lowerStringLiteral((StringLiteral)be.right);
				}
				else{
					be.right=lowerNode(be.right);
				}
				return node;
			}
			case LITERAL_TEMPLATE_STRING:{
				// 模板字符串是语法糖：`a${x}b` → new String("a",UTF8) + String.valueOf(x)
				// + new String("b",UTF8)。String.valueOf 是标准库静态方法、+ 走 String 的
				// operator+ 重载 —— 语义降级全在 AST Lowering，IR 不特判类名/内建。
				return lowerTemplateString((TemplateStringLiteral)node);
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)node;
				ue.operand=lowerNode(ue.operand);
				// await 是语法糖（规范 L666-698）：await f() →
				// AsyncTask.getGlobalPool().post(f).get() / getPool("Pool").post(f).get()
				if("await".equals(ue.op)){
					return lowerAwait(ue);
				}
				return node;
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)node;
				te.condition=lowerNode(te.condition);
				te.trueExpr=lowerNode(te.trueExpr);
				te.falseExpr=lowerNode(te.falseExpr);
				return node;
			}
			case MATCH_EXPR:{
				MatchExpr me=(MatchExpr)node;
				me.subject=lowerNode(me.subject);
				for(MatchCase c: me.cases){
					if(c==null) continue;
					c.pattern=lowerNode(c.pattern);
					c.guard=lowerNode(c.guard);
					c.value=lowerNode(c.value);
				}
				me.defaultValue=lowerNode(me.defaultValue);
				return node;
			}
			case STRUCT_LITERAL:{
				StructLiteral sl=(StructLiteral)node;
				for(StructLiteralEntry e: sl.entries){
					if(e!=null) e.value=lowerNode(e.value);
				}
				return node;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)node;
				if(fc.callee!=null) fc.callee=lowerNode(fc.callee);
				if(fc.args!=null) lowerNode(fc.args);
				// item 20：`counter(args)` —— counter 是已知的闭包变量时，
				// 就地改写成 `counter.__fn(counter, args)`，走已验证的函数指针字段间接调用。
				// 这样完全不依赖 IR 阶段的符号表/类型推断。
				if(fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER){
					String cn=((Identifier)fc.callee).value;
					if(cloVars().contains(cn)){
						MemberAccessExpr fp=new MemberAccessExpr();
						fp.object=new Identifier(cn);
						fp.member=new Identifier("__fn");
						ArgumentList na=new ArgumentList();
						na.args.add(new Identifier(cn));
						if(fc.args!=null) na.args.addAll(fc.args.args);
						fc.callee=fp;
						fc.args=na;
					}
				}
				return node;
			}
			case ARG_LIST:{
				ArgumentList al=(ArgumentList)node;
				for(int i=0;i<al.args.size();i++){
					ASTNode a=al.args.get(i);
					if(a instanceof StringLiteral){
						al.args.set(i,lowerStringLiteral((StringLiteral)a));
					}
					else if(a instanceof ArrayLiteral){
						// 数组字面量实参保留为 ArrayLiteral：由 lowerStmtList 的
						// expandArrayLiteralArgs 统一展开成 Array<E>(len)+逐元素赋值，
						// 不再走 lowerArrayLiteral 的 3 参数内部构造器（签名会变）。
						for(ASTNode e: ((ArrayLiteral)a).array) lowerNode(e);
					}
					else{
						al.args.set(i,lowerNode(a));
					}
				}
				return node;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)node;
				if(ma.object!=null) ma.object=lowerNode(ma.object);
				return node;
			}
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)node;
				se.array=lowerNode(se.array);
				se.index=lowerNode(se.index);
				return node;
			}
			case STATIC_CAST:{
				StaticCast sc=(StaticCast)node;
				if(sc.expr!=null) sc.expr=lowerNode(sc.expr);
				return node;
			}
			case FOR_STMT:{
				ForStatement fs=(ForStatement)node;
				clo().scopes.push(new java.util.LinkedHashMap<>());
				if(fs.initializer!=null) fs.initializer=lowerNode(fs.initializer);
				if(fs.condition!=null) fs.condition=lowerNode(fs.condition);
				if(fs.increment!=null) fs.increment=lowerNode(fs.increment);
				if(fs.body!=null) fs.body=lowerNode(fs.body);
				clo().scopes.pop();
				return node;
			}
			case WHILE_STMT:{
				WhileStatement ws=(WhileStatement)node;
				if(ws.condition!=null) ws.condition=lowerNode(ws.condition);
				if(ws.body!=null) ws.body=lowerNode(ws.body);
				return node;
			}
			case IF_STMT:{
				IfStatement is=(IfStatement)node;
				if(is.condition!=null) is.condition=lowerNode(is.condition);
				if(is.thenPart!=null) is.thenPart=lowerNode(is.thenPart);
				if(is.elsePart!=null) is.elsePart=lowerNode(is.elsePart);
				return node;
			}
			case TRY_STMT:{
				TryStatement ts=(TryStatement)node;
				if(ts.tryBlock!=null) ts.tryBlock=(CodeBlock)lowerNode(ts.tryBlock);
				for(int i=0;i<ts.catchCauses.size();i++) lowerNode(ts.catchCauses.get(i));
				if(ts.finallyBlock!=null) ts.finallyBlock=(CodeBlock)lowerNode(ts.finallyBlock);
				return node;
			}
			case CATCH_CAUSE:{
				CatchCause cc=(CatchCause)node;
				if(cc.args!=null) lowerNode(cc.args);
				if(cc.block!=null) cc.block=(CodeBlock)lowerNode(cc.block);
				return node;
			}
			case RETURN_STMT:{
				ReturnStatement rs=(ReturnStatement)node;
				if(rs.expr instanceof StringLiteral){
					// return "abc"; → return new String(rodata_string_t*, StringEncoding.UTF8);
					rs.expr=lowerStringLiteral((StringLiteral)rs.expr);
				}
				else if(rs.expr!=null){
					rs.expr=lowerNode(rs.expr);
				}
				return node;
			}
			case THROW_STMT:{
				// `throw new XxxException("msg")`：异常对象本身不改，但它的实参里的
				// 字符串字面量必须在这里展开成 new String(rodata, UTF8)。
				// 漏掉这一支时 IR 会收到裸字面量实参（String 形参）→ 运行期读文本偏移崩溃。
				ThrowStatement ths=(ThrowStatement)node;
				if(ths.expr!=null) ths.expr=lowerNode(ths.expr);
				return node;
			}
			case FOR_EACH_STMT:{
				// for-in 是 AST 语法糖（malabehavior「迭代器for循环」），在本 EarlyLowering
				// 阶段直接降级，产物是普通 for / 语句序列，后续 S0/S1/S2 正常绑定与推断。
				// 判定只用语法信息：iterable 是 T[]（isArr）或 Array<T>（字典 class.array.name）
				// → 索引 for；其余 → 迭代器形态（iterator()/hasNext()/next()）。
				// 循环变量**不写类型注解**——元素类型由后续 S1/S2 推断。
				ForEachStatement fes=(ForEachStatement)node;
				if(fes.varDecl!=null) fes.varDecl=(ValueDeclStatement)lowerNode(fes.varDecl);
				if(fes.iterableTarget!=null) fes.iterableTarget=lowerNode(fes.iterableTarget);
				if(fes.body!=null) fes.body=lowerNode(fes.body);
				return lowerForEach(fes);
			}
			case DELETE_STMT:{
				DeleteStatement ds=(DeleteStatement)node;
				if(ds.expr!=null) ds.expr=lowerNode(ds.expr);
				return node;
			}
			case LITERAL_NUMBER:{
				// 大整数 / 大十进制字面量是语法糖（规范「大整数与大十进制数」）：
				//   123456789...N → BigInteger.valueOf("123456789...")
				//   1.5M          → BigDecimal.valueOf("1.5")
				// 号码表/IR 常量池没有大数表示，必须在这里换成标准库构造调用。
				NumberLiteral num=(NumberLiteral)node;
				if(num.numberType==NumberLiteral.NumberType.BIG_INTEGER){
					return lowerBigNumber(num,std(yzrilyzr.niuuu.project.StdTranslateDict.K_BIG_INTEGER_NAME),
										  std(yzrilyzr.niuuu.project.StdTranslateDict.K_BIG_INTEGER_VALUE_OF));
				}
				if(num.numberType==NumberLiteral.NumberType.BIG_DECIMAL){
					return lowerBigNumber(num,std(yzrilyzr.niuuu.project.StdTranslateDict.K_BIG_DECIMAL_NAME),
										  std(yzrilyzr.niuuu.project.StdTranslateDict.K_BIG_DECIMAL_VALUE_OF));
				}
				return node;
			}
			case LITERAL_JSON:
				// JSON 字面量是语法糖（规范「JSON 字面量」）：这里展开成普通的
				// new + 链式方法调用，IR 阶段不再认识 JSON（不认识 JSONObject 这个类名）。
				return lowerJsonLiteral((JSONLiteral)node);
			case LITERAL_ARRAY:{
				ArrayLiteral al=(ArrayLiteral)node;
				al.array.replaceAll(this::lowerNode);
				return node;
			}
			default:
				return node;
		}
	}
	// ============================================================
	// VAR_DECL 降级
	// ============================================================'
	// ============================================================
	// item 20：闭包 lowering 实现
	// ============================================================
	private void cloDefine(String name,String type){
		if(name==null||type==null) return;
		if(clo().scopes.isEmpty()) clo().scopes.push(new java.util.LinkedHashMap<>());
		assert clo().scopes.peek()!=null;
		clo().scopes.peek().put(name,type);
	}
	/**
	 * 函数体里第一个「返回闭包」的 return 对应的闭包结构体名；没有则 null。
	 * 两种形态：
	 * <ul>
	 *   <li>{@code return __Closure_make_X(...);} —— 直接 return lambda / 带捕获闭包</li>
	 *   <li>{@code return cl;} —— 先 {@code var cl = []() -> {...};} 再返回局部变量</li>
	 * </ul>
	 * 后者必须补出函数返回类型，否则 `var cc = makeCounter();` 在顶层拿不到类型，
	 * `cc()` 不会被改写成 `cc.__fn(cc)` → IR 报「未找到函数符号: cc」。
	 * 递归进 if/while/for/try 子块，避免只认函数体最外层的 return。
	 */
	private String closureReturnOfBody(ASTNode code){
		return findClosureReturn(code);
	}
	private String findClosureReturn(ASTNode n){
		if(n==null||n.getType()==null) return null;
		ASTType t=n.getType();
		if(t==ASTType.BLOCK){
			List<ASTNode> nodes=((CodeBlock)n).nodes;
			if(nodes==null) return null;
			for(ASTNode c: nodes){
				String r=findClosureReturn(c);
				if(r!=null) return r;
			}
			return null;
		}
		if(t==ASTType.RETURN_STMT){
			ASTNode e=((ReturnStatement)n).expr;
			if(e instanceof FunctionCall){
				ASTNode cal=((FunctionCall)e).callee;
				if(cal instanceof Identifier){
					String v=((Identifier)cal).value;
					if(v.startsWith("__Closure_make_")) return "__Closure_"+v.substring("__Closure_make_".length());
				}
			}
			if(e instanceof Identifier){
				return clo().fnCloVars.get(((Identifier)e).value);
			}
			return null;
		}
		if(t==ASTType.IF_STMT){
			IfStatement is=(IfStatement)n;
			String r=findClosureReturn(is.thenPart);
			return r!=null?r:findClosureReturn(is.elsePart);
		}
		if(t==ASTType.WHILE_STMT) return findClosureReturn(((WhileStatement)n).body);
		if(t==ASTType.FOR_STMT) return findClosureReturn(((ForStatement)n).body);
		if(t==ASTType.TRY_STMT){
			TryStatement ts=(TryStatement)n;
			String r=findClosureReturn(ts.tryBlock);
			if(r!=null) return r;
			for(ASTNode c: ts.catchCauses){
				r=findClosureReturn(c);
				if(r!=null) return r;
			}
			return findClosureReturn(ts.finallyBlock);
		}
		if(t==ASTType.CATCH_CAUSE) return findClosureReturn(((CatchCause)n).block);
		return null;
	}
	/**
	 * 有显式元素类型的数组字面量：校验所有元素的底层具体类型一致。
	 * 函数指针/lambda 是值类型，不同闭包 struct / 函数指针底层类型不同，不能混存，
	 * 也不能装箱成 Object。f1ptr=闭包A、f2ptr=闭包B、f4ptr=推断闭包C 混在一个数组 → 报错。
	 */
	private void checkArrayElemTypes(List<ASTNode> elements,String elemTypeName){
		String concrete=null;
		for(ASTNode e: elements){
			if(e==null||e instanceof NullValue||e instanceof NumberLiteral||e instanceof StringLiteral||e instanceof BooleanLiteral) continue;
			String t=null;
			if(e instanceof Identifier id){
				t=clo().declaredTypes.get(id.value);
				// 无类型 lambda 变量（如 f4ptr = v -> ...）：其底层是独立闭包 struct，
				// 与其它元素类型不同 → 用哨兵标记。
				if(t==null||"auto".equals(t)) t="<lambda:"+id.value+">";
			}
			else if(e instanceof FunctionCall fc&&fc.callee instanceof Identifier cid&&cid.value!=null&&cid.value.startsWith("__Closure_make_")){
				t=cid.value;   // 直接内联的 lambda 创建调用：maker 名即具体类型标识
			}
			if(t==null) continue;
			if(concrete==null) concrete=t;
			else if(!concrete.equals(t)) throw new NiuUuTypeError(
					"数组字面量元素类型不一致：元素 '"+t+"' 与 '"+concrete+"' 底层类型不同（函数指针/lambda 闭包是值类型，不能混存，"+"声明的元素类型 "+elemTypeName+" 要求所有元素同一具体类型）");
		}
	}
	/**
	 * 递归收集所有 var 声明的名字→类型名（供数组字面量元素类型推断）。
	 */
	private void collectDeclaredTypes(ASTNode n,java.util.Map<String,String> out){
		if(n==null) return;
		if(n instanceof ValueDeclStatement vds&&vds.values!=null){
			for(ValueDeclarator d: vds.values){
				if(d!=null&&d.name!=null&&d.name.value!=null&&d.type!=null&&d.type.name!=null&&d.type.name.value!=null&&!"auto".equals(
						d.type.name.value)) out.put(d.name.value,CodeUtil.typeNameOf(this.d,d.type));  // 完整类型名（含模板实参，供元素推断）
			}
		}
		for(ASTNode c: n.getChildren()) collectDeclaredTypes(c,out);
	}
	private String cloLookup(String name){
		for(java.util.Map<String,String> m: clo().scopes){
			String t=m.get(name);
			if(t!=null) return t;
		}
		return null;
	}
	/**
	 * 类型名是不是**函数指针类型**（形如 `(int32)->int32`）。
	 * typealias 透明展开（本文件预扫描的 typeAliases，链式展开最多 8 层）。
	 * 函数指针统一用闭包对象表示（见 howtodo 函数指针章节）：
	 * 声明为函数指针类型的变量/字段/形参是 8 字节槽，存闭包对象指针。
	 */
	private boolean isFuncTypeName(String t){
		if(t==null) return false;
		for(int depth=0;depth<8&&!t.startsWith("(");depth++){
			String target=clo().typeAliases.get(t);
			if(target==null&&t.indexOf('<')>0&&t.endsWith(">")){
				// 带泛型实参的嵌套别名（CallableWithResult = Callable<long>）：
				// 按裸名查到别名本体，把实参替换进 target（Callable<T>=()->T → ()->long）。
				String base=t.substring(0,t.indexOf('<'));
				String tpl=clo().typeAliases.get(base);
				if(tpl!=null){
					String args=t.substring(t.indexOf('<')+1,t.length()-1);
					// 别名左侧的模板形参名从 target 里出现的单字母形参推断（T/E/R...）：
					// 简单起见按位置替换 target 里的每个模板形参占位。
					java.util.List<String> actual=splitTopLevelArgs(args);
					for(String a: actual){
						// 找 target 里形如 <单大写字母> 的形参并替换第一个未替换的
						String replaced=replaceFirstTypeParam(tpl,a);
						if(!replaced.equals(tpl)){
							tpl=replaced;
						}
					}
					target=tpl;
				}
			}
			if(target==null) return false;
			t=target;
		}
		return t.startsWith("(")&&t.contains("->");
	}
	/**
	 * 把字符串里第一个独立的单字母大写类型形参（T/E/R...）替换成 actual。
	 */
	private String replaceFirstTypeParam(String s,String actual){
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c>='A'&&c<='Z'&&(i==0||!Character.isLetterOrDigit(s.charAt(i-1)))&&(i+1==s.length()||!Character.isLetterOrDigit(s.charAt(i+1)))){
				return s.substring(0,i)+actual+s.substring(i+1);
			}
		}
		return s;
	}
	/**
	 * 展开为：
	 * var x: Array<Object> = new Array<Object>(N);
	 * x[0] = <装箱后的元素>;
	 * x[1] = <装箱后的元素>;
	 * ...
	 */
	private java.util.List<String> splitTopLevelArgs(String s){
		java.util.List<String> out=new java.util.ArrayList<>();
		int depth=0, start=0;
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c=='<'||c=='('||c=='[') depth++;
			else if(c=='>'||c==')'||c==']') depth--;
			else if(c==','&&depth==0){
				out.add(s.substring(start,i).trim());
				start=i+1;
			}
		}
		out.add(s.substring(start).trim());
		return out;
	}
	private ValueDeclStatement makeFieldDecl(String name,String type){
		ValueDeclStatement f=new ValueDeclStatement();
		ValueDeclarator d=new ValueDeclarator();
		d.name=new Identifier(name);
		d.type=makeType(type);
		f.values.add(d);
		return f;
	}
	private ParameterList makeParamList(List<String> names,List<String> types){
		ParameterList pl=new ParameterList();
		for(int i=0;i<names.size();i++){
			Parameter p=new Parameter();
			p.name=new Identifier(names.get(i));
			p.type=makeType(types.get(i));
			pl.params.add(p);
		}
		return pl;
	}
	private CodeBlock closureBody(ASTNode body,String ret){
		if(body!=null&&body.getType()==ASTType.BLOCK) return (CodeBlock)body;
		CodeBlock cb=new CodeBlock();
		if(body!=null){
			if("void".equals(ret)){
				cb.nodes.add(body);
			}
			else{
				ReturnStatement rs=new ReturnStatement();
				rs.expr=body;
				cb.nodes.add(rs);
			}
		}
		return cb;
	}
	private ReturnStatement findFirstReturn(ASTNode body){
		if(body==null||body.getType()!=ASTType.BLOCK) return null;
		for(ASTNode n: ((CodeBlock)body).nodes){
			if(n!=null&&n.getType()==ASTType.RETURN_STMT) return (ReturnStatement)n;
		}
		return null;
	}
	private String inferClosureExprType(ASTNode e,List<String> capNames,List<String> capTypes,List<String> pNames,List<String> pTypes){
		if(e==null) return null;
		ASTType t=e.getType();
		if(t==ASTType.IDENTIFIER){
			String n=((Identifier)e).value;
			for(int i=0;i<pNames.size();i++) if(pNames.get(i).equals(n)) return pTypes.get(i);
			for(int i=0;i<capNames.size();i++) if(capNames.get(i).equals(n)) return capTypes.get(i);
			return null;
		}
		if(t==ASTType.LITERAL_NUMBER) return "int";
		if(t==ASTType.LITERAL_BOOL) return "boolean";
		if(t==ASTType.LITERAL_STRING) return CLS_STRING();
		if(t==ASTType.EXPR_BINARY){
			String l=inferClosureExprType(((BinaryExpr)e).left,capNames,capTypes,pNames,pTypes);
			return l!=null?l:inferClosureExprType(((BinaryExpr)e).right,capNames,capTypes,pNames,pTypes);
		}
		return null;
	}
	private String inferClosureReturn(LambdaExpr le,List<String> capNames,List<String> capTypes,List<String> pNames,List<String> pTypes){
		// 表达式体 lambda（`v -> v + 4`，body 不是 BLOCK）：整个 body 就是返回值。
		// 缺了这步会被当成 void —— __fn 字段类型变成 (...)->void，函数指针统一
		// 调用约定下该闭包存进 fnptr 槽后调用返回类型推断为 null，外层重载解析失败；
		// 且 closureBody 对 void 表达式体不包 return，运行期返回垃圾值。
		if(le.body!=null&&le.body.getType()!=ASTType.BLOCK){
			String t=inferClosureExprType(le.body,capNames,capTypes,pNames,pTypes);
			if(t==null){
				throw new RuntimeException("[IR] 闭包返回类型推断不出"+"（建议写成 `[..](..): 类型 -> ..` 显式声明返回类型）");
			}
			return t;
		}
		ReturnStatement rs=findFirstReturn(le.body);
		if(rs==null||rs.expr==null) return "void";
		String t=inferClosureExprType(rs.expr,capNames,capTypes,pNames,pTypes);
		if(t==null){
			// #12：闭包返回类型推断不出 = 语义错误（应显式写返回类型），硬错误不再按 int 降级
			throw new RuntimeException("[IR] 闭包返回类型推断不出"+"（建议写成 `[..](..): 类型 -> ..` 显式声明返回类型）");
		}
		return t;
	}
	/**
	 * lambda → 匿名闭包结构体 + 创建函数，返回创建调用。
	 * <ul>
	 *   <li>带捕获列表 {@code [a]() -> {...}}：捕获值拷进结构体字段</li>
	 *   <li>不带捕获列表 {@code () -> {...}}：等价于空捕获 {@code []() -> {...}}，结构体只有 __fn</li>
	 * </ul>
	 * IR 生成器不支持 LAMBDA_EXPR（genLambda 直接抛「暂不支持 lambda 表达式」），
	 * 所以所有同步 lambda 统一在这里降级；async lambda 保持原状（另有 async/await 语义）。
	 */
	private ASTNode lowerClosure(LambdaExpr le){
		if(le==null||le.isAsync) return null;
		List<String> capNames=new ArrayList<>();
		List<String> capTypes=new ArrayList<>();
		if(le.captures!=null){
			for(Identifier c: le.captures){
				String t=cloLookup(c.value);
				if(t==null){
					// #12：捕获引用未声明变量 = 语义错误，硬错误不再按 int 降级
					throw new RuntimeException("[IR] 闭包捕获 `"+c.value+"` 未找到声明");
				}
				capNames.add(c.value);
				capTypes.add(t);
			}
		}
		List<String> pNames=new ArrayList<>();
		List<String> pTypes=new ArrayList<>();
		if(le.parameterList!=null){
			for(Parameter p: le.parameterList.params){
				pNames.add(p.name!=null?p.name.value:("p"+pNames.size()));
				pTypes.add(p.type!=null?CodeUtil.typeNameOf(d,p.type):"int");
			}
		}
		String ret=le.returnType!=null?CodeUtil.typeNameOf(d,le.returnType):inferClosureReturn(le,capNames,capTypes,pNames,pTypes);
		String base=clo().prefix+(clo().seq++);
		String maker="__Closure_make_"+base.substring("__Closure_".length());
		// 1. 匿名结构体：捕获字段 + __fn 函数指针 + __invoke 实例方法
		StructDecl sd=new StructDecl();
		sd.name=makeType(base);
		// 注意：不要设 isPublic —— Modifier 节点在 AST 的 toJson 里序列化不了，
		// __fn 必须是**第一个字段**（偏移固定为 0）：函数指针统一调用约定是
		// `fp=[v+0]; call fp(v, 实参...)`（见 howtodo 函数指针章节），所有闭包结构体
		// 的 __fn 偏移必须一致，否则存进函数指针类型槽的闭包会调到错地址。
		StringBuilder fpt=new StringBuilder("(").append(base);
		for(String pt: pTypes) fpt.append(",").append(pt);
		fpt.append(")->").append(ret);
		sd.fields.add(makeFieldDecl("__fn",fpt.toString()));
		for(int i=0;i<capNames.size();i++){
			sd.fields.add(makeFieldDecl(capNames.get(i),capTypes.get(i)));
		}
		FunctionDecl inv=new FunctionDecl();
		inv.name=new Identifier("__invoke");
		inv.returnType=makeType(ret);
		inv.arguments=makeParamList(pNames,pTypes);
		inv.code=closureBody(le.body,ret);
		sd.methods.add(inv);
		clo().synth.add(sd);
		// 2. 创建函数（值语义：捕获时立即拷贝进字段）
		FunctionDecl mk=new FunctionDecl();
		mk.name=new Identifier(maker);
		mk.returnType=makeType(base);
		mk.arguments=makeParamList(capNames,capTypes);
		CodeBlock body=new CodeBlock();
		// 合成临时对象名必须**唯一**：创建函数的形参名就是捕获变量名，若临时对象也叫
		// 同名（以前硬编码 "c"），形参会遮蔽它（genIdentifier 形参优先），`c.__fn=...`
		// 与 `c.字段=c` 全部错绑到形参（捕获值）上 → 把值当地址写 → 运行期 trap
		//（`[c](add:int)->{...}` 且作用域里真有 c 时必现）。
		String tmpVar="__clotmp"+base.substring("__Closure_".length());
		while(capNames.contains(tmpVar)) tmpVar+="_";
		ValueDeclStatement vd=new ValueDeclStatement();
		ValueDeclarator d=new ValueDeclarator();
		d.name=new Identifier(tmpVar);
		d.type=makeType(base);
		vd.values.add(d);
		body.nodes.add(vd);
		for(String cn: capNames){
			MemberAccessExpr ma=new MemberAccessExpr();
			ma.object=new Identifier(tmpVar);
			ma.member=new Identifier(cn);
			body.nodes.add(new BinaryExpr(ma,"=",new Identifier(cn)));
		}
		MemberAccessExpr mf=new MemberAccessExpr();
		mf.object=new Identifier(tmpVar);
		mf.member=new Identifier("__fn");
		MemberAccessExpr ref=new MemberAccessExpr();
		ref.object=new Identifier(base);
		ref.member=new Identifier("__invoke");
		body.nodes.add(new BinaryExpr(mf,"=",ref));
		ReturnStatement rs=new ReturnStatement();
		rs.expr=new Identifier(tmpVar);
		body.nodes.add(rs);
		mk.code=body;
		clo().synth.add(mk);
		// 3. 创建点：__Closure_make_<..>(捕获...)
		FunctionCall call=new FunctionCall();
		call.callee=new Identifier(maker);
		ArgumentList al=new ArgumentList();
		for(String cn: capNames) al.args.add(new Identifier(cn));
		call.args=al;
		return call;
	}
	/**
	 * 函数指针上下文里的 `&fn` / 裸函数名初始化 → 包装成无捕获闭包。
	 * <p>
	 * 函数指针统一用闭包对象表示（值 = 闭包结构体地址，[v+0] = 代码引用）。
	 * 顶层函数本身没有捕获状态，包一层「__invoke 忽略 self、转调目标函数」的
	 * 无捕获闭包，让 `var p: FnType = &f;` 与 lambda 走同一条调用约定。
	 * <p>
	 * 只支持**本文件**顶层函数（lowering 期没有符号表，跨文件/方法引用无法在此
	 * 确定签名 —— 保持原样交给 IR 层，按 A1.8 裸函数指针处理）。
	 * 返回 null 表示不包装（保持原表达式）。
	 */
	private ASTNode tryWrapFnRef(ASTNode init){
		if(init==null) return null;
		String fnName=null;
		if(init.getType()==ASTType.EXPR_UNARY){
			UnaryExpr ue=(UnaryExpr)init;
			if("&".equals(ue.op)&&ue.operand instanceof Identifier){
				fnName=((Identifier)ue.operand).value;
			}
		}
		else if(init.getType()==ASTType.IDENTIFIER){
			// 裸名字可能是变量（同名遮蔽场景极少见，函数名优先级低：fileFns 里没有就保持原样）
			fnName=((Identifier)init).value;
		}
		if(fnName==null) return null;
		FunctionDecl fd=clo().fileFns.get(fnName);
		if(fd==null) return null;
		return lowerWrapClosure(fd);
	}
	/**
	 * 为顶层函数 fn 合成无捕获包装闭包（结构体 + 创建函数），返回创建调用。
	 * 生成的结构体：`__Closure_W<seq>`，唯一字段 __fn（第一个字段，偏移 0），
	 * 方法 `__invoke(与 fn 相同的形参): 与 fn 相同的返回类型 { return fn(实参...); }`。
	 */
	private ASTNode lowerWrapClosure(FunctionDecl fn){
		List<String> pNames=new ArrayList<>();
		List<String> pTypes=new ArrayList<>();
		if(fn.arguments!=null){
			for(Parameter p: fn.arguments.params){
				pNames.add(p.name!=null?p.name.value:("p"+pNames.size()));
				pTypes.add(p.type!=null?CodeUtil.typeNameOf(d,p.type):"int");
			}
		}
		String ret=fn.returnType!=null?CodeUtil.typeNameOf(d,fn.returnType):"void";
		String base=clo().prefix+"W"+(clo().seq++);
		String maker="__Closure_make_"+base.substring("__Closure_".length());
		// 1. 包装结构体：__fn 是第一个字段（偏移 0，统一调用约定）
		StructDecl sd=new StructDecl();
		sd.name=makeType(base);
		StringBuilder fpt=new StringBuilder("(").append(base);
		for(String pt: pTypes) fpt.append(",").append(pt);
		fpt.append(")->").append(ret);
		sd.fields.add(makeFieldDecl("__fn",fpt.toString()));
		FunctionDecl inv=new FunctionDecl();
		inv.name=new Identifier("__invoke");
		inv.returnType=makeType(ret);
		inv.arguments=makeParamList(pNames,pTypes);
		CodeBlock invBody=new CodeBlock();
		FunctionCall target=new FunctionCall();
		target.callee=new Identifier(fn.name.value);
		ArgumentList tal=new ArgumentList();
		for(String pn: pNames) tal.args.add(new Identifier(pn));
		target.args=tal;
		if("void".equals(ret)){
			invBody.nodes.add(target);
		}
		else{
			ReturnStatement rs=new ReturnStatement();
			rs.expr=target;
			invBody.nodes.add(rs);
		}
		inv.code=invBody;
		sd.methods.add(inv);
		clo().synth.add(sd);
		// 2. 创建函数：var <tmp>; <tmp>.__fn = __invoke; return <tmp>;
		FunctionDecl mk=new FunctionDecl();
		mk.name=new Identifier(maker);
		mk.returnType=makeType(base);
		mk.arguments=new ParameterList();
		CodeBlock body=new CodeBlock();
		// 临时对象名唯一（与 lowerClosure 同理：不能与形参名撞车）
		String tmpVar="__clotmp"+base.substring("__Closure_".length());
		while(pNames.contains(tmpVar)) tmpVar+="_";
		ValueDeclStatement vd=new ValueDeclStatement();
		ValueDeclarator d=new ValueDeclarator();
		d.name=new Identifier(tmpVar);
		d.type=makeType(base);
		vd.values.add(d);
		body.nodes.add(vd);
		MemberAccessExpr mf=new MemberAccessExpr();
		mf.object=new Identifier(tmpVar);
		mf.member=new Identifier("__fn");
		MemberAccessExpr ref=new MemberAccessExpr();
		ref.object=new Identifier(base);
		ref.member=new Identifier("__invoke");
		body.nodes.add(new BinaryExpr(mf,"=",ref));
		ReturnStatement rs2=new ReturnStatement();
		rs2.expr=new Identifier(tmpVar);
		body.nodes.add(rs2);
		mk.code=body;
		clo().synth.add(mk);
		// 3. 创建点：__Closure_make_W<seq>()
		FunctionCall call=new FunctionCall();
		call.callee=new Identifier(maker);
		call.args=new ArgumentList();
		return call;
	}
	private void lowerVarDecl(ValueDeclarator decl){
		if(decl==null) return;
		ASTNode init=decl.initializer;
		if(init instanceof StringLiteral){
			decl.initializer=lowerStringLiteral((StringLiteral)init);
			if(decl.type==null) decl.type=makeType(CLS_STRING());
		}
		else if(init instanceof ArrayLiteral){
			// 所有 var 声明的数组字面量都由 tryExpandVarStmt → expandArrayInit 降级为
			// new Array<E>(len)+逐元素赋值；走到这里说明是 tryExpandVarStmt 未覆盖的形态。
			// IR 不再处理 ArrayLiteral → fail-closed 报错，要求显式类型或调整写法。
			throw new yzrilyzr.niuuu.parser.NiuUuTypeError("数组字面量在此位置无法降级："+"请用显式元素类型声明变量（如 var a: int[] = [..]），IR 不再兜底数组字面量");
		}
		else if(init instanceof NewExpr){
			NewExpr ne=(NewExpr)init;
			ASTNode lowered=lowerNewExpr(ne);
			decl.initializer=lowered;
			if(decl.type==null&&lowered instanceof NewExpr){
				NewExpr loweredNe=(NewExpr)lowered;
				if(loweredNe.isRaw){
					decl.type=inferRawTypeForNew(loweredNe.type);
				}
				else{
					decl.type=loweredNe.type;
				}
			}
		}
		else if(init!=null){
			decl.initializer=lowerNode(init);
		}
		// 显式引用类型 + 数字字面量 → 装箱
		if(decl.type!=null&&decl.type.name!=null&&decl.type.name.value!=null&&decl.initializer instanceof NumberLiteral){
			String targetType=decl.type.name.value;
			if(isBoxTarget(targetType)){
				decl.initializer=makeBoxForTarget((NumberLiteral)decl.initializer,targetType);
			}
		}
	}
	// ============================================================
	// EXPR_NEW 降级
	// ============================================================
	private ASTNode lowerNewExpr(NewExpr exprNew){
		if(exprNew==null||exprNew.type==null) return exprNew;
		// 【已移除】`new String(x)`（1 个实参）自动补 StringEncoding.UTF8 的糖：
		// 它把"没有匹配签名"的调用静默变成合法调用（`new String(Array<byte>)` 被悄悄当成
		// `new String(Array<byte>, UTF8)`），违反 fail-closed —— 源码读起来是错的、编译器
		// 却接受。现在 1 个实参的 String 构造由 S2 `validateConstructorCalls` 报
		// 「类型 String 没有匹配的构造函数」，必须显式写 encoding（String 只有
		// (byte*, StringEncoding) / (Array<byte>, StringEncoding) / (_StringData, int) 三个构造）。
		// 递归处理 args 里的字符串 / 数组
		if(exprNew.args!=null&&exprNew.args.args!=null){
			for(int i=0;i<exprNew.args.args.size();i++){
				ASTNode a=exprNew.args.args.get(i);
				if(a instanceof StringLiteral){
					// `new String("x", UTF8)` 的第一个实参保持字面量本身：IR 阶段对
					// StringLiteral 直接生成 string_t*（byte* 形参，String 构造读长度前缀）。
					// 其余位置的 StringLiteral 是"String 对象"语义 → new String(...)。
					if(i==0&&exprNew.type.name!=null&&CLS_STRING().equals(exprNew.type.name.value)){
						continue;
					}
					exprNew.args.args.set(i,lowerStringLiteral((StringLiteral)a));
				}
				else{
					exprNew.args.args.set(i,lowerNode(a));
				}
			}
		}
		TypeInfo t=exprNew.type;
		if(t.isArr&&!exprNew.isRaw){
			// fail-closed：数组长度只能写在方括号里（`new int[10]`）。
			// `new int[](10)` 会把 `(10)` 解析成构造实参，旧代码静默丢弃它、用长度 0
			// 生成零长度数组 → 后续 arr[i] 越界写破坏 VM 堆（实测 EditDistanceTest 崩溃）。
			if(t.arrLen==null&&exprNew.args!=null&&exprNew.args.args!=null
			   &&!exprNew.args.args.isEmpty()){
				throw new RuntimeException("[语法错误] 数组长度必须写在方括号内："
										   +"`new T[n]`，不支持 `new T[](n)`");
			}
			TypeInfo elemType=cloneAsElementType(t);
			TypeInfo arrayType=makeType(CLS_ARRAY());
			arrayType.templateTypeName=new ArrayList<>();
			arrayType.templateTypeName.add(elemType);
			ASTNode arrLen=t.arrLen;
			exprNew.type=arrayType;
			ArgumentList args=new ArgumentList();
			args.args=new ArrayList<>();
			args.args.add(arrLen!=null?arrLen:new NumberLiteral("0"));
			exprNew.args=args;
			exprNew.isRaw=false;
		}
		return exprNew;
	}
	/**
	 * Compiler-synthesized string constants (const fields, enum values,
	 * current_source_name) must go through the same AST form as source literals.
	 */
	/** 数组字面量里的 struct 值元素类型；非 struct 返回 null。 */
	private String structElementType(ASTNode e){
		TypeInfo ti=null;
		if(e instanceof FunctionCall fc&&fc.callee instanceof Identifier id&&clo().structTypes.contains(id.value)){
			return id.value;
		}
		if(e instanceof FunctionCall fc&&fc.callee instanceof TypeInfo ti0&&ti0.name!=null){
			String t0=CodeUtil.typeNameOf(d,ti0);
			String bare0=CodeUtil.stripGenerics(t0);
			if(clo().structTypes.contains(bare0)) return t0;
		}
		if(e instanceof NewExpr ne) ti=ne.type;
		else if(e instanceof StructLiteral sl) ti=sl.type;
		if(ti==null||ti.name==null) return null;
		String t=CodeUtil.typeNameOf(d,ti);
		String bare=CodeUtil.stripGenerics(t);
		return clo().structTypes.contains(bare)?t:null;
	}
	/** malabehavior「数组字面量」：不可装箱的 struct 值不能与其它类型混存。 */
	private void validateArrayLiteralValueTypes(ArrayLiteral lit){
		if(lit==null||lit.array==null||lit.array.size()<2) return;
		String structType=null;
		for(ASTNode e: lit.array){
			String t=structElementType(e);
			if(t==null) continue;
			if(structType==null) structType=t;
			else if(!structType.equals(t)){
				throw new NiuUuSyntaxException(null,e.srcToken,
						"数组字面量值类型不一致：'"+structType+"' 与 '"+t+"'（值类型必须一致）");
			}
		}
		if(structType==null) return;
		for(ASTNode e: lit.array){
			String t=structElementType(e);
			if(t==null||!t.equals(structType)){
				throw new NiuUuSyntaxException(null,e.srcToken,
						"数组字面量值类型不一致：值类型 '"+structType+"' 不能与其它类型混存");
			}
		}
	}
	/**
	 * 静态推断数组元素类型。
	 * 返回 null 表示无法静态确定 —— 应保留 ArrayLiteral。
	 * <p>
	 * 全部 NumberLiteral（无小数点） → "int"
	 * 全部 NumberLiteral（有小数点） → "double"
	 * 全部 StringLiteral           → "String"
	 * 全部 BooleanLiteral          → "bool"
	 * 其它                          → null
	 */
	private String inferStaticElementType(List<ASTNode> elements){
		if(elements==null||elements.isEmpty()) return "int";
		boolean allNum=true;
		boolean allStr=true;
		boolean allBool=true;
		boolean hasDot=false;
		int nonNullCount=0;
		String nonElemType=null;   // 非字面量元素的统一类型（函数指针/lambda）
		for(ASTNode e: elements){
			if(e instanceof NullValue){
				// null 是可空引用，不参与类型判断：["a", null] → String
				// （全部元素都是 null 时无法定类型，走 Object 字面量路径）
				continue;
			}
			nonNullCount++;
			if(e instanceof NumberLiteral){
				allStr=false;
				allBool=false;
				if(((NumberLiteral)e).value.contains(".")) hasDot=true;
			}
			else if(e instanceof StringLiteral){
				allNum=false;
				allBool=false;
			}
			else if(e instanceof BooleanLiteral){
				allNum=false;
				allStr=false;
			}
			else if(e instanceof Identifier id){
				// 非字面量元素（如函数指针变量 f1ptr）：从本文件声明类型表拿类型。
				// 函数指针/lambda 不能降级成 Object——若能确定所有元素同一类型，
				// 就返回该类型（如 TestFuncPtrType / __Closure_*）。
				allNum=false;
				allStr=false;
				allBool=false;
				String dt=clo().declaredTypes.get(id.value);
				if(dt==null||dt.isEmpty()) return null;
				if(nonElemType==null) nonElemType=dt;
				else if(!nonElemType.equals(dt)) return null;   // 元素类型不同 → 不能混存
			}
			else if(e instanceof SubscriptExpr se){
				// 数组下标元素（如 [c[0], c[1]]）：从被下标数组变量的声明类型 Array<E> 取 E。
				allNum=false;
				allStr=false;
				allBool=false;
				String elem=null;
				if(se.array instanceof Identifier arrId){
					String dt=clo().declaredTypes.get(arrId.value);
					String an=CLS_ARRAY();
					if(dt!=null&&dt.startsWith(an+"<")&&dt.endsWith(">")) elem=dt.substring(an.length()+1,dt.length()-1);
				}
				if(elem==null||elem.isEmpty()) return null;
				if(nonElemType==null) nonElemType=elem;
				else if(!nonElemType.equals(elem)) return null;
			}
			else{
				return null;
			}
		}
		if(nonNullCount==0) return null;
		if(allNum) return hasDot?"double":"int";
		if(allStr) return CLS_STRING();
		if(allBool) return "bool";
		return nonElemType;   // 非字面量单一类型（函数指针/lambda）
	}
	private NewExpr lowerStringLiteral(StringLiteral lit){
		NewExpr exprNew=new NewExpr();
		exprNew.type=makeType(CLS_STRING());
		exprNew.isRaw=false;
		ArgumentList args=new ArgumentList();
		args.args=new ArrayList<>();
		// malabehavior：var a="123" → new String(_rodata_string_pool_0, StringEncoding.UTF8)
		// 第一个实参保持字面量本身：IR 阶段对 StringLiteral 直接生成 string_t*（rodata 文本
		// 地址），String 构造函数从 string_t 头部读长度。IR 只认识内建名/字面量，不认识
		// String 类（特判语义降级只发生在 AST Lowering）。
		args.args.add(lit);
		args.args.add(makeEnumAccess(CLS_STRING_ENCODING(),ENUM_UTF8()));
		exprNew.args=args;
		return exprNew;
	}
	/**
	 * 模板字符串 → {@code new StringBuilder().append(...)...toString()} 链（Java API 形态）：
	 * 纯字面量模板合并成一个 rodata 常量（不构造对象）。
	 * 片段：字面量 → new String(lit,UTF8)；表达式 → String.valueOf(expr)（标准库静态方法）。
	 * StringBuilder 是标准库类，构造/append/toString 都是普通方法调用，IR 不需要任何特判。
	 * append 返回 `&` 借用（Java API return this）：调用点 +1/-1 抵消，链式中间值不泄漏。
	 */
	private ASTNode lowerTemplateString(TemplateStringLiteral tsl){
		if(tsl.nodes.isEmpty()) return lowerStringLiteral(new StringLiteral(""));
		boolean pure=true;
		for(ASTNode n: tsl.nodes){
			if(!(n instanceof StringLiteral)){
				pure=false;
				break;
			}
		}
		if(pure){
			java.lang.StringBuilder sb=new java.lang.StringBuilder();
			for(ASTNode n: tsl.nodes) sb.append(((StringLiteral)n).value);
			return lowerStringLiteral(new StringLiteral(sb.toString()));
		}
		NewExpr sb=new NewExpr();
		sb.type=makeType(std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_BUILDER_NAME));
		ArgumentList sbArgs=new ArgumentList();
		sbArgs.args=new ArrayList<>();
		sb.args=sbArgs;
		ASTNode cur=sb;
		for(ASTNode n: tsl.nodes){
			ASTNode piece=(n instanceof StringLiteral)?lowerStringLiteral((StringLiteral)n):makeStringValueOfCall(n);
			FunctionCall app=new FunctionCall();
			MemberAccessExpr ma=new MemberAccessExpr();
			ma.object=cur;
			ma.member=new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_BUILDER_APPEND));
			app.callee=ma;
			ArgumentList al=new ArgumentList();
			al.args=new ArrayList<>();
			al.args.add(piece);
			app.args=al;
			cur=app;
		}
		FunctionCall res=new FunctionCall();
		MemberAccessExpr ma2=new MemberAccessExpr();
		ma2.object=cur;
		ma2.member=new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_TO_STRING));
		res.callee=ma2;
		ArgumentList al2=new ArgumentList();
		al2.args=new ArrayList<>();
		res.args=al2;
		return res;
	}
	/**
	 * {@code String.valueOf(expr)}：数字/布尔/对象 → 字符串（标准库静态方法，
	 * 不经过任何编译器特判）
	 */
	private ASTNode makeStringValueOfCall(ASTNode n){
		MemberAccessExpr ma=new MemberAccessExpr();
		ma.object=new Identifier(CLS_STRING());
		ma.member=new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_VALUE_OF));
		FunctionCall vof=new FunctionCall();
		vof.callee=ma;
		ArgumentList al=new ArgumentList();
		al.args=new ArrayList<>();
		al.args.add(n);
		vof.args=al;
		return vof;
	}
	// ============================================================
	// 装箱
	// ============================================================
	private boolean isBoxTarget(String typeName){
		if(typeName==null) return false;
		if(CLS_OBJECT().equals(typeName)) return true;
		return CodeUtil.isBoxedType(d,typeName);
	}
	private NewExpr makeBox(NumberLiteral num){
		String boxClass=num.value.contains(".")?std(yzrilyzr.niuuu.project.StdTranslateDict.K_BOX_DOUBLE):std(
				yzrilyzr.niuuu.project.StdTranslateDict.K_BOX_INTEGER);
		return makeBoxWithClass(num,boxClass);
	}
	private NewExpr makeBoxForTarget(NumberLiteral num,String targetType){
		if(CodeUtil.isBoxedType(d,targetType)){
			return makeBoxWithClass(num,targetType);
		}
		return makeBox(num);
	}
	private NewExpr makeBoxWithClass(NumberLiteral num,String boxClass){
		NewExpr exprNew=new NewExpr();
		exprNew.type=makeType(boxClass);
		exprNew.isRaw=false;
		ArgumentList args=new ArgumentList();
		args.args=new ArrayList<>();
		args.args.add(num);
		exprNew.args=args;
		return exprNew;
	}
	private NewExpr makeBoxBool(BooleanLiteral b){
		NewExpr exprNew=new NewExpr();
		exprNew.type=makeType(std(yzrilyzr.niuuu.project.StdTranslateDict.K_BOX_BOOLEAN));
		exprNew.isRaw=false;
		ArgumentList args=new ArgumentList();
		args.args=new ArrayList<>();
		args.args.add(b);
		exprNew.args=args;
		return exprNew;
	}
	// ============================================================
	// newraw 类型推导
	// ============================================================
	private TypeInfo inferRawTypeForNew(TypeInfo src){
		TypeInfo t=new TypeInfo();
		t.name=src.name;
		t.templateTypeName=src.templateTypeName;
		t.isRefer=false;
		if(src.isArr){
			t.isArr=true;
			t.isRawPtr=src.isRawPtr;
			t.arrLen=src.arrLen;
		}
		else{
			t.isArr=false;
			t.isRawPtr=true;
			t.arrLen=null;
		}
		return t;
	}
	// ============================================================
	// 字符串字面量降级
	// ============================================================
	// ============================================================
	// AST 构造辅助
	// ============================================================
	private TypeInfo makeType(String name){
		TypeInfo t=new TypeInfo();
		t.name=new Identifier(name);
		return t;
	}
	private TypeInfo cloneAsElementType(TypeInfo src){
		TypeInfo t=new TypeInfo();
		t.name=src.name;
		t.templateTypeName=src.templateTypeName;
		t.isArr=false;
		t.isRawPtr=src.isRawPtr;
		t.isRefer=false;
		t.arrLen=null;
		return t;
	}
	/**
	 * 栈上定长数组展开（见 {@link #tryExpandVarStmt}）。
	 * <p>
	 * 语言语义：栈帧里分配 {@code N * sizeof(T)} 字节并整块清零，再按
	 * {@code Array.wrap_ref} 包成 {@code Array<T>}（{@code canDelete=false}：包装不接管生命周期，
	 * 缓冲区仍归栈帧）。这样 {@code a.length} / {@code a[i]} / 把 {@code a} 传给 {@code T[]}
	 * 形参全部走普通 Array 语义，IR 阶段不需要任何特判。
	 */
	private List<ASTNode> expandStackArray(ValueDeclarator decl){
		String elemName=decl.type.name.value;
		TypeInfo elemType=cloneAsElementType(decl.type);
		elemType.isRawPtr=false;
		elemType.ptrDepth=0;
		String hidden="__sa_"+decl.name.value;
		// var _a: T* = cast<T*>(__niuuu_stack_allocate(__niuuu_sizeof(T) * N));
		TypeInfo ptrType=new TypeInfo();
		ptrType.name=decl.type.name;
		ptrType.templateTypeName=decl.type.templateTypeName;
		ptrType.isRawPtr=true;
		ptrType.ptrDepth=1;
		ValueDeclarator ptrDecl=new ValueDeclarator();
		ptrDecl.name=new Identifier(hidden);
		ptrDecl.type=ptrType;
		FunctionCall sizeof=makeCall("__niuuu_sizeof",new Identifier(elemName));
		BinaryExpr byteCount=new BinaryExpr(sizeof,"*",decl.type.arrLen);
		FunctionCall alloc=makeCall("__niuuu_stack_allocate",byteCount);
		TypeInfo castType=new TypeInfo();
		castType.name=decl.type.name;
		castType.templateTypeName=decl.type.templateTypeName;
		castType.isRawPtr=true;
		castType.ptrDepth=1;
		StaticCast cast=new StaticCast();
		cast.type=castType;
		cast.expr=alloc;
		ptrDecl.initializer=cast;
		ValueDeclStatement ptrStmt=new ValueDeclStatement();
		ptrStmt.values.add(ptrDecl);
		// var a: Array<T> = Array<T>.wrap_ref(_a, N);
		TypeInfo arrType=makeType(CLS_ARRAY());
		arrType.templateTypeName=new ArrayList<>();
		arrType.templateTypeName.add(elemType);
		MemberAccessExpr callee=new MemberAccessExpr();
		TypeInfo receiver=makeType(CLS_ARRAY());
		receiver.templateTypeName=new ArrayList<>();
		receiver.templateTypeName.add(cloneAsElementType(decl.type));
		callee.object=receiver;
		callee.member=new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_WRAP_REF));
		FunctionCall wrap=new FunctionCall();
		wrap.callee=callee;
		wrap.args=new ArgumentList();
		wrap.args.args=new ArrayList<>();
		wrap.args.args.add(new Identifier(hidden));
		wrap.args.args.add(decl.type.arrLen);
		// 原声明就地改写成 `var a: Array<T> = ...`（保持 decl 对象/名字/父子关系不变）
		decl.type=arrType;
		decl.initializer=wrap;
		List<ASTNode> result=new ArrayList<>();
		result.add(ptrStmt);
		result.add(stmtOf(decl));
		return result;
	}
	// ============================================================
	// for-in 语法糖降级（malabehavior「迭代器for循环」）
	//   数组（T[] / Array<T>）→ 索引 for；其余 → 迭代器 for。
	//   循环变量不带类型注解，元素类型由后续 S1/S2 推断。
	// ============================================================
	private Identifier feIdent(String name,ASTNode src){
		Identifier id=new Identifier();
		id.value=name;
		id.setSourceIndex(src);
		return id;
	}
	private NumberLiteral feNum(String v,ASTNode src){
		NumberLiteral n=new NumberLiteral();
		n.value=v;
		n.setSourceIndex(src);
		return n;
	}
	private TypeInfo feType(String name,ASTNode src){
		TypeInfo t=new TypeInfo();
		t.name=feIdent(name,src);
		t.setSourceIndex(src);
		return t;
	}
	/**
	 * iterableTarget 是否为数组（语法 isArr / ArrayLiteral / 字典 class.array.name）。
	 */
	private boolean feIsArray(ASTNode target){
		if(target==null) return false;
		if(target instanceof ArrayLiteral) return true;
		if(target instanceof NewExpr ne&&ne.type!=null&&ne.type.name!=null&&CLS_ARRAY().equals(ne.type.name.value)) return true;
		if(target instanceof Identifier id){
			if(id.resolvedType!=null&&id.resolvedType.isArr) return true;
			// EarlyLowering 阶段局部变量还没绑定 resolvedType，查本文件变量类型表：
			// typeNameOf 对 int[] 登记为字典数组名（class.array.name，默认 SharedArray）
			// 的泛型形式，对栈数组 T[N] 保留 "[]"。不能硬编码 "Array<"。
			String vt=cloLookup(id.value);
			if(vt!=null&&(vt.startsWith(CLS_ARRAY()+"<")||vt.endsWith("[]"))) return true;
		}
		return target instanceof TypeInfo ti&&(ti.isArr||(ti.name!=null&&CLS_ARRAY().equals(ti.name.value)));
	}
	/**
	 * 把循环变量声明（eds）插到 body 前，组成一个新 CodeBlock。
	 */
	private CodeBlock feWrapBody(ASTNode body,ValueDeclStatement eds,ASTNode src){
		CodeBlock cb=new CodeBlock();
		cb.nodes=new ArrayList<>();
		cb.setSourceIndex(src);
		cb.nodes.add(eds);
		if(body instanceof CodeBlock){cb.nodes.addAll(((CodeBlock)body).nodes);}
		else if(body!=null){cb.nodes.add(body);}
		return cb;
	}
	private ASTNode lowerForEach(ForEachStatement fe){
		ValueDeclStatement vds=fe.varDecl;
		ValueDeclarator vd=(vds!=null&&vds.values!=null&&!vds.values.isEmpty())?vds.values.get(0):null;
		if(vd==null||vd.name==null){return fe;}
		boolean isArray=feIsArray(fe.iterableTarget);
		String tmp=(isArray?"_fi":"_fit")+(clo().seq++);
		ForStatement f=new ForStatement();
		f.setSourceIndex(fe);
		if(isArray){
			// var _i: int = 0, _j: int = arr.length; for(; _i<_j; _i++){ <vd> = arr[_i]; body }
			String jv="_fj"+clo().seq;
			ValueDeclStatement init=new ValueDeclStatement();
			init.setSourceIndex(fe);
			ValueDeclarator di=new ValueDeclarator();
			di.name=feIdent(tmp,fe);
			di.type=feType("int",fe);
			di.initializer=feNum("0",fe);
			init.values.add(di);
			ValueDeclarator dj=new ValueDeclarator();
			dj.name=feIdent(jv,fe);
			dj.type=feType("int",fe);
			MemberAccessExpr len=new MemberAccessExpr();
			len.object=fe.iterableTarget;
			len.member=feIdent("length",fe);
			dj.initializer=len;
			init.values.add(dj);
			f.initializer=init;
			f.condition=new BinaryExpr(feIdent(tmp,fe),"<",feIdent(jv,fe));
			f.increment=new UnaryExpr("++",feIdent(tmp,fe),false);
			// 循环变量：复用用户声明名/const，**不写类型**（后续推断）
			ValueDeclStatement eds=new ValueDeclStatement();
			eds.setSourceIndex(fe);
			eds.isConst=vds.isConst;
			ValueDeclarator de=new ValueDeclarator();
			de.setSourceIndex(fe);
			// 克隆循环变量名/类型，避免与 for-in 原节点共享 Identifier/TypeInfo 对象：
			// 共享对象会让 S1/S2 的语义绑定污染到原节点或其它引用，导致类型错乱。
			de.name=yzrilyzr.niuuu.semantic.ASTCloner.clone(vd.name);
			de.type=vd.type!=null?yzrilyzr.niuuu.semantic.ASTCloner.clone(vd.type):null;
			// for-in 数组路径：从数组变量的元素类型给循环变量补类型（独立 TypeInfo，
			// 不与数组声明/其它节点共享对象，避免类型回填污染）。这样 OperatorLowering
			// 才能把 `joined + s` 降级为 operator+。
			if(de.type==null&&fe.iterableTarget instanceof Identifier aid){
				String elemT=clo().varArrayElems.get(aid.value);
				// varArrayElems 只在数组字面量（[1,2,3]）路径登记；`new T[n]` 语法糖
				// 不进那条路径。此时从变量声明类型（字典数组名<元素>，如 SharedArray<int32>）
				// 提取元素类型，否则循环变量退化成 auto/Object（print(i) 解析成 Object 版本）。
				if(elemT==null){
					String vt=cloLookup(aid.value);
					String arrPrefix=CLS_ARRAY()+"<";
					if(vt!=null&&vt.startsWith(arrPrefix)&&vt.endsWith(">")) elemT=vt.substring(arrPrefix.length(),vt.length()-1);
				}
				if(elemT!=null){
					de.type=feType(elemT,fe);
					de.name.resolvedType=de.type;
				}
			}
			SubscriptExpr sub=new SubscriptExpr();
			sub.array=fe.iterableTarget;
			sub.index=feIdent(tmp,fe);
			de.initializer=sub;
			eds.values.add(de);
			f.body=feWrapBody(fe.body,eds,fe);
		}
		else{
			// var _it = X.iterator(); for(; _it.hasNext();){ <vd> = _it.next(); body }
			ValueDeclStatement init=new ValueDeclStatement();
			init.setSourceIndex(fe);
			ValueDeclarator di=new ValueDeclarator();
			di.name=feIdent(tmp,fe);
			MemberAccessExpr itCall=new MemberAccessExpr();
			itCall.object=fe.iterableTarget;
			itCall.member=feIdent(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR),fe);
			FunctionCall itFc=new FunctionCall();
			itFc.callee=itCall;
			itFc.args=new ArgumentList();
			di.initializer=itFc;
			init.values.add(di);
			f.initializer=init;
			MemberAccessExpr hn=new MemberAccessExpr();
			hn.object=feIdent(tmp,fe);
			hn.member=feIdent(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_HAS_NEXT),fe);
			FunctionCall hnFc=new FunctionCall();
			hnFc.callee=hn;
			hnFc.args=new ArgumentList();
			f.condition=hnFc;
			ValueDeclStatement eds=new ValueDeclStatement();
			eds.setSourceIndex(fe);
			eds.isConst=vds.isConst;
			ValueDeclarator de=new ValueDeclarator();
			de.setSourceIndex(fe);
			// 克隆循环变量名/类型：避免与原 for-in 节点共享语义绑定对象（污染）。
			de.name=yzrilyzr.niuuu.semantic.ASTCloner.clone(vd.name);
			de.type=vd.type!=null?yzrilyzr.niuuu.semantic.ASTCloner.clone(vd.type):null;
			MemberAccessExpr nx=new MemberAccessExpr();
			nx.object=feIdent(tmp,fe);
			nx.member=feIdent(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_NEXT),fe);
			FunctionCall nxFc=new FunctionCall();
			nxFc.callee=nx;
			nxFc.args=new ArgumentList();
			de.initializer=nxFc;
			eds.values.add(de);
			f.body=feWrapBody(fe.body,eds,fe);
		}
		if(fe.parent!=null) ASTUtil.setParentForNode(f,fe.parent);
		return f;
	}
	/**
	 * 把（已改写的）单个声明包回语句节点：lowerStmtList 只接受语句。
	 */
	private ValueDeclStatement stmtOf(ValueDeclarator decl){
		ValueDeclStatement st=new ValueDeclStatement();
		st.values.add(decl);
		return st;
	}
	/**
	 * 构造单实参的普通函数调用（lowering 内部用）。
	 */
	private FunctionCall makeCall(String name,ASTNode arg){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier(name);
		fc.args=new ArgumentList();
		fc.args.args=new ArrayList<>();
		fc.args.args.add(arg);
		return fc;
	}
	private MemberAccessExpr makeEnumAccess(String enumName,String member){
		MemberAccessExpr acc=new MemberAccessExpr();
		acc.object=new Identifier(enumName);
		acc.member=new Identifier(member);
		return acc;
	}
	// ============================================================
	// async/await lowering（规范 malabehavior L666-698）
	// ============================================================
	private void recordAsyncPool(FunctionDecl fd){
		if(fd==null||fd.name==null) return;
		for(ASTNode m: fd.modifiers){
			if(m!=null&&m.getType()==ASTType.ASYNC_MODIFIER){
				AsyncModifier am=(AsyncModifier)m;
				clo().asyncPools.put(fd.name.value,am.poolName!=null?am.poolName.value:null);
			}
		}
	}
	/**
	 * `await f()` → `AsyncTask.getGlobalPool().post(f).get()`
	 * `await f()`（f 声明为 async("Pool")）→ `AsyncTask.getPool("Pool").post(f).get()`
	 * <p>
	 * post 接收的是函数引用（规范示例传函数名 myFunc）；函数引用类型未实现，
	 * 且 AsyncTask 标准库未实现，故 lower 后的调用在编译期必然硬报错（非静默）。
	 */
	private ASTNode lowerAwait(UnaryExpr ue){
		ASTNode fnRef=ue.operand;
		String pool=null;
		if(ue.operand!=null&&ue.operand.getType()==ASTType.FUNC_CALL){
			FunctionCall fc=(FunctionCall)ue.operand;
			if(fc.callee!=null&&fc.callee.getType()==ASTType.IDENTIFIER){
				String fnName=((Identifier)fc.callee).value;
				pool=clo().asyncPools.get(fnName);
				// 传裸函数名时 IR 无法从函数引用推导 post<T> 的 T。改成无捕获
				// lambda `() -> f()`：原始函数类型 ()->R 可直接推导 T=R。
				LambdaExpr le=new LambdaExpr();
				le.parameterList=new ParameterList();
				le.body=ue.operand;
				// 用被 await 函数的声明返回类型作显式返回类型，否则闭包降级推不出
				// post 接受 () -> long：被 await 函数的返回值按 long 取回，避免闭包内装箱
				le.returnType=CodeUtil.parseTypeString("long");
				fnRef=lowerNode(le);   // 同步 lambda 必须在此降级，IR 不认 LAMBDA_EXPR
			}
		}
		ASTNode poolGetter;
		if(pool!=null){
			poolGetter=makeCall(new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_TASK_MANAGER_NAME)),
								std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_GET_POOL),
								java.util.Collections.singletonList(new StringLiteral(pool)));
		}
		else{
			poolGetter=makeCall(new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_TASK_MANAGER_NAME)),
								std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_GET_GLOBAL),java.util.Collections.emptyList());
		}
		ASTNode post=makeCall(poolGetter,std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_POST),java.util.Collections.singletonList(fnRef));
		return makeCall(post,std(yzrilyzr.niuuu.project.StdTranslateDict.K_ASYNC_FUTURE_GET),java.util.Collections.emptyList());
	}
	/**
	 * `/expr/flags` → `Pattern.compile("expr", "flags")`
	 * <p>
	 * flags 是修饰符字符组成的 String（标准库 Pattern.compile(regex, flags) 第二参为 String，
	 * 见 MalaStd util/regex/Pattern.mala）；无修饰符传 ""。Pattern 标准库未实现时编译期即报错（非静默）。
	 */
	private ASTNode lowerRegexp(RegularExpressionLiteral re){
		String expr=re!=null?re.value:"";
		String flags=re!=null&&re.flags!=null?re.flags.value:"";
		// 两个实参都是 String 形参：必须物化成 `new String(<lit>, UTF8)`，
		// 裸 LITERAL_STRING 只能当 rodata/byte*，IR 到实参位置会报
		// 「String 形参收到未降级的字符串字面量」（与 JSON 键同理）。
		java.util.List<ASTNode> args=new ArrayList<>(2);
		args.add(lowerStringLiteral(new StringLiteral(expr)));
		args.add(lowerStringLiteral(new StringLiteral(flags)));
		return makeCall(new Identifier(std(yzrilyzr.niuuu.project.StdTranslateDict.K_REGEX_PATTERN_NAME)),
						std(yzrilyzr.niuuu.project.StdTranslateDict.K_REGEX_PATTERN_COMPILE),args);
	}
	/**
	 * 构造方法调用：recv.member(args)（recv 可以是标识符或任意表达式）。
	 */
	private FunctionCall makeCall(ASTNode recv,String member,java.util.List<ASTNode> args){
		MemberAccessExpr ma=new MemberAccessExpr();
		ma.object=recv;
		ma.member=new Identifier(member);
		FunctionCall fc=new FunctionCall();
		fc.callee=ma;
		fc.args=new ArgumentList();
		if(args!=null) fc.args.args.addAll(args);
		return fc;
	}
	// ============================================================
	// JSON 字面量降级（规范 malabehavior「JSON 字面量」）
	//
	//   {a: true, "a-1": 1234.0, b: {c: [1,2,3]}}
	//     →
	//   new JSONObject()
	//       .put("a", new Boolean(true))
	//       .put("a-1", new Double(1234.0))
	//       .put("b", new JSONObject()
	//                     .put("c", new JSONArray()
	//                                   .add(new Integer(1))
	//                                   .add(new Integer(2))
	//                                   .add(new Integer(3))))
	//
	// 关键点：这里产出的是**普通 AST 节点**（EXPR_NEW + FUNC_CALL + 字符串字面量），
	// IR 阶段只按普通调用生成代码，完全不知道 JSONObject/JSONArray 的存在，
	// 也不知道"JSON 字面量"这个概念。值一律走 Object 形参：
	// 基本类型在这里显式装箱（与数组字面量 → Array&lt;Object&gt; 的展开一致），
	// String 在这里物化成 String 对象，嵌套对象/数组递归展开。
	// ============================================================
	private ASTNode lowerJsonLiteral(JSONLiteral jl){
		ASTNode acc=newInstance(CLS_JSON_OBJECT());
		if(jl==null) return acc;
		for(java.util.Map.Entry<Identifier,ASTNode> e: jl.map.entrySet()){
			String key=e.getKey()!=null&&e.getKey().value!=null?e.getKey().value:"";
			// 键是 String 形参：与其它字符串字面量同样是"String 对象"语义，必须在这里物化
			// （裸字面量只能当 rodata/byte* 用，传给 String 形参会让 IR 直接报未降级）。
			ASTNode keyLit=lowerStringLiteral(new StringLiteral(key));
			acc=jsonFluentCall(acc,M_JSON_PUT(),keyLit,lowerJsonValue(e.getValue()));
		}
		return acc;
	}
	/**
	 * 大数字面量 → 标准库静态工厂：{@code BigInteger.valueOf(new String("<digits>", UTF8))}
	 * （{@code BigDecimal.valueOf(...)} 同理）。后缀 N/M 去掉后的数字文本作为字符串常量。
	 */
	private ASTNode lowerBigNumber(NumberLiteral num,String cls,String method){
		String text=num.value;
		if(!text.isEmpty()){
			char last=text.charAt(text.length()-1);
			if(last=='N'||last=='n'||last=='M'||last=='m') text=text.substring(0,text.length()-1);
		}
		FunctionCall call=new FunctionCall();
		MemberAccessExpr callee=new MemberAccessExpr();
		callee.object=new Identifier(cls);
		callee.member=new Identifier(method);
		call.callee=callee;
		call.args=new ArgumentList();
		call.args.args.add(lowerStringLiteral(new StringLiteral(text)));
		return call;
	}
	/**
	 * 内层数组 → JSONArray（规范：JSON 里的 `[...]` 是 JSONArray，不是 Array&lt;T&gt;）。
	 */
	private ASTNode lowerJsonArray(ArrayLiteral lit){
		ASTNode acc=newInstance(CLS_JSON_ARRAY());
		if(lit==null||lit.array==null) return acc;
		for(ASTNode e: lit.array){
			acc=jsonFluentCall(acc,M_JSON_ADD(),lowerJsonValue(e));
		}
		return acc;
	}
	/**
	 * JSON 值统一成「可以放进 Object 形参的表达式」。
	 */
	private ASTNode lowerJsonValue(ASTNode val){
		if(val==null) return new NullValue();
		if(val instanceof JSONLiteral) return lowerJsonLiteral((JSONLiteral)val);
		if(val instanceof ArrayLiteral) return lowerJsonArray((ArrayLiteral)val);
		if(val instanceof StringLiteral) return lowerStringLiteral((StringLiteral)val);
		// 基本类型 → 装箱对象（1 → new Integer(1)、1.5 → new Double(1.5)、true → new Boolean(true)）
		if(val instanceof NumberLiteral) return makeBox((NumberLiteral)val);
		if(val instanceof BooleanLiteral) return makeBoxBool((BooleanLiteral)val);
		// 变量 / 表达式 / null：原样交给后续阶段（类型已知，语义阶段按 Object 形参适配）
		return lowerNode(val);
	}
	/**
	 * `new <cls>()`
	 */
	private ASTNode newInstance(String cls){
		NewExpr ne=new NewExpr();
		ne.type=makeType(cls);
		ne.isRaw=false;
		ArgumentList args=new ArgumentList();
		args.args=new ArrayList<>();
		ne.args=args;
		return ne;
	}
	/**
	 * `recv.member(args...)`，返回值作为下一次链式调用的接收者。
	 */
	private ASTNode jsonFluentCall(ASTNode recv,String member,ASTNode... args){
		java.util.List<ASTNode> list=new ArrayList<>(args.length);
		list.addAll(Arrays.asList(args));
		return makeCall(recv,member,list);
	}
	// ============================================================
	// 标准库翻译词典（per-compile ThreadLocal 桥）
	// ============================================================
	// 本类的 lowering 是静态的且早于符号表创建，词典由 MalaProjectCompiler 从
	// mala.json 的 stdTranslate 读出后传入，用完即恢复；并发编译互不串扰。
	// 词典的**规范存放处**仍是本次编译的 NiuUuSymbolTable。
	private yzrilyzr.niuuu.project.StdTranslateDict dict(){
		if(d==null) throw new yzrilyzr.niuuu.project.StdTranslateDict.StdTranslateException("AST 早期 lowering 缺少 stdTranslate 词典");
		return d;
	}
	private String std(String key){return dict().req(key);}
	// 语法糖落地目标（全部来自词典，不再硬编码）
	private String CLS_STRING(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_NAME);}
	private String CLS_ARRAY(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);}
	private String CLS_OBJECT(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);}
	private String CLS_STRING_ENCODING(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_ENCODING_NAME);}
	private String ENUM_UTF8(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_STRING_ENCODING_UTF8);}
	private String CLS_JSON_OBJECT(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_JSON_OBJECT_NAME);}
	private String CLS_JSON_ARRAY(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_JSON_ARRAY_NAME);}
	private String M_JSON_PUT(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_JSON_OBJECT_PUT);}
	private String M_JSON_ADD(){return std(yzrilyzr.niuuu.project.StdTranslateDict.K_JSON_ARRAY_ADD);}
	// ============================================================
	// item 20：闭包 lowering 状态（每线程一份：解析是线程池并发的）
	// ============================================================
	private static final class CloState{
		final java.util.ArrayDeque<java.util.Map<String,String>> scopes=new java.util.ArrayDeque<>();
		final List<ASTNode> synth=new ArrayList<>();
		/**
		 * 已知是闭包（__Closure_*）类型的变量名，用于把 `f(args)` 改写成 `f.__fn(f, args)`
		 */
		final java.util.Set<String> vars=new java.util.HashSet<>();
		/**
		 * 本文件函数名 → 返回类型名（用于 `const x = f();` 判断 x 是不是闭包）
		 */
		final java.util.Map<String,String> fnRet=new java.util.HashMap<>();
		/**
		 * 本文件所有 var 声明（含全局）的名字 → 类型名，供数组字面量元素类型推断。
		 */
		final java.util.Map<String,String> declaredTypes=new java.util.HashMap<>();
		/**
		 * 数组字面量变量 → 元素类型（var arr=[...] 无注解时，从降级产物 Array&lt;E&gt; 记录）。
		 */
		final java.util.Map<String,String> varArrayElems=new java.util.HashMap<>();
		/**
		 * 当前正在 lower 的函数体内，局部变量名 → 闭包结构体类型名。
		 * 用于 `var cl = []() -> {...}; return cl;` 给函数补返回类型：
		 * 函数体的局部 scope 在 closureReturnOfBody 执行前已经 pop，
		 * 所以这里单独记一份（每个 FUNC_DECL 开头清空，避免跨函数串号）。
		 */
		final java.util.Map<String,String> fnCloVars=new java.util.HashMap<>();
		/**
		 * async 函数名 → 池名（null 表示全局池）。
		 * `async("Pool") fn f(){}` 记录 "f"→"Pool"；`async fn f(){}` 记录 "f"→null。
		 * await f() 按此生成 AsyncTask.getPool/getGlobalPool 调用（规范 malabehavior L666-698）。
		 */
		final java.util.Map<String,String> asyncPools=new java.util.HashMap<>();
		/** 本文件 struct 类型名，数组字面量值类型一致性检查用。 */
		final java.util.Set<String> structTypes=new java.util.HashSet<>();
		/**
		 * 本文件 typealias 名 → 目标类型名（typeNameOf 形式）。
		 * 用于判断「声明的变量类型是不是函数指针类型」：typealias TestFuncPtrType = (int)->int
		 * 声明的变量不能登记成闭包变量（调用不能改写成 x.__fn(...)，要走 IR 的
		 * 函数指针统一调用约定），这里在 lowering 期透明展开。
		 */
		final java.util.Map<String,String> typeAliases=new java.util.HashMap<>();
		/**
		 * 本文件顶层函数名 → 声明。`&f2func` / 裸函数名赋给函数指针类型变量时，
		 * 按目标函数签名合成无捕获包装闭包（函数指针统一用闭包对象表示）。
		 */
		final java.util.Map<String,FunctionDecl> fileFns=new java.util.HashMap<>();
		/**
		 * 当前是否在函数体（含构造/析构）内部。栈上定长数组只能在函数帧里展开：
		 * 顶层 `var a: T[N];` 是全局，展开成 `__niuuu_stack_allocate` 会得到悬垂指针。
		 */
		int fnDepth=0;
		int seq=0;
		String prefix="__Closure_";
	}
}
