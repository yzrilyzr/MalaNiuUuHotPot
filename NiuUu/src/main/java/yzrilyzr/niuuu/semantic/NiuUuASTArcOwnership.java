package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * C-158：ARC 两条规则的 AST 插入 + 统一作用域回收回调（用户裁定终态）。
 *
 * <p>用户裁定：ARC 语义只有两条——
 * <ol>
 *   <li><b>规则 1</b>：引用发生复制（进入新持有者槽）即 {@code retain}；出生自有的值
 *       （new / 非&amp;调用 / 装箱 / 字面量对象）的 +1 直接转交给目标槽。</li>
 *   <li><b>规则 2</b>：引用退出作用域（持有者销毁）即 {@code release}
 *       （{@code __rel$obj}：计数 -1 → 归零析构三部曲 → 弱引用归零 free）。</li>
 * </ol>
 *
 * <p>统一的作用域回收回调：每个 CodeBlock 一层登记（LIFO），块尾/return/throw/
 * break/continue 按类型分派清理——引用局部 → {@code __niuuu_release}；struct/栈数组/
 * newraw 指针的机械清理暂留 IR（见 worklog C-158 分界）。三个异常流全覆盖：
 * ① 栈展开（IR trap cleanup 从 AST 透传登记消费）；② 提前 return（return 序列
 * 先保新后杀旧再释放全部层）；③ LIFO 逆序（List 倒序遍历）。
 *
 * <p>条件位置（if/while/for 条件、三元分支、&amp;&amp;/|| 右操作数）不提取不释放
 * （对齐旧 IR 行为）。IR 端配套：{@code __niuuu_retain} 注册为 IR_EMIT 内建
 * （判空 + atomic_add(+1)）；{@code __niuuu_release} 沿用 {@code __rel$obj} 别名；
 * isOwnedExpr/emitRetain/emitRelease 调用点/scopes ref 登记/arcReleaseTemps/链式
 * 延迟释放全部删除。
 */
public final class NiuUuASTArcOwnership{
	public static final String RETAIN="__niuuu_retain";
	public static final String RELEASE="__niuuu_release";
	// ============================================================
	// C-159：mono 模板实例的 return 所有权补跑
	// ============================================================
	// 实例体是定义模块泛型编译期处理过的深拷贝：返回类型为泛型（T/E/V）时
	// isRefType 判否 → return 的借用值 retain 被跳过，拷贝到使用方模块后
	// 再也没人补。调用方按「值返回 = +1 转交」契约 release 结果 → 强计数变负。
	// 这里只补「返回类型是具体引用类型 && 返回表达式是借用」的 return，
	// 不做块尾/杀旧（拷贝里已带着泛型期能判定的那部分插入）。
	private static final java.util.Set<ASTNode> LATE_RET_DONE=java.util.Collections.synchronizedSet(
			java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
	private final List<List<RefLocal>> scopes=new ArrayList<>();
	/**
	 * C-160b：无初始化器 ref 局部（`var w: WeakRef<T>;`）的**声明层**索引。
	 * 首次赋值登记必须落回声明层——曾一律登记进赋值时的**当前层**：在内层块里
	 * `w = new WeakRef(c)` 会把外层声明的 w 登记进内块层 → 块尾 releasePair(w)
	 * 提前把 w 释放+置 null，外层继续 `w.alive()` 读到 [null+24] 堆垃圾 →
	 * atomic_add 打非法地址（实测 WeakRefTest.test_weak_dead）。
	 * 块结束时移除本层记录（变量出了声明层就不能再被外层赋值登记）。
	 */
	private final java.util.Map<String,Integer> uninitDeclLayer=new java.util.HashMap<>();
	/**
	 * C-170：无显式类型槽（如 `var objFromModule;` 跨模块调用赋值）从首次赋值右值
	 * 推断出的引用类型，供后续 `x = null` 等无法从右值推断的赋值走杀旧。
	 */
	private final java.util.Map<String,String> inferredSlotType=new java.util.HashMap<>();
	private final Deque<Integer> loopDepths=new ArrayDeque<>();
	/**
	 * 当前函数的形参名（借用槽：赋值是重新绑定，无计数动作）。
	 */
	private final java.util.Set<String> paramNames=new java.util.HashSet<>();
	/**
	 * 形参名 → 类型名（用于给形参的隐藏持有槽声明类型）
	 */
	private final java.util.Map<String,String> paramTypes=new java.util.HashMap<>();
	/**
	 * 形参名 → 隐藏持有槽名。形参本体是借用槽，重新赋值时把新值存进这里，
	 * 函数退出（含 return 前 releaseAllLayers）由它负责释放；未赋值时它是 null。
	 */
	private final java.util.Map<String,String> paramHidden=new java.util.HashMap<>();
	StdTranslateDict dict;
	private NiuUuSymbolTable st;
	private int seq=0;
	private String lateFnName;
	/**
	 * 当前函数返回类型（T& 借用返回的配对 retain 由 IR 端 T& 路径承担，AST 不插）。
	 */
	private String currentFnRetType;
	private NiuUuASTArcOwnership(NiuUuSymbolTable st){
		this.st=st;
		this.dict=st!=null?st.stdDict:null;
	}
	// BISECT-C159 开关（-Darc.tail=0 等）：定位 main 套件崩溃来自哪一类插入
	static boolean enTail(){return !"0".equals(System.getProperty("arc.tail","1"));}
	static boolean enKillOld(){return !"0".equals(System.getProperty("arc.killold","1"));}
	static boolean enRet(){return !"0".equals(System.getProperty("arc.ret","1"));}
	static boolean enRetain(){return !"0".equals(System.getProperty("arc.retain","1"));}
	static boolean enUninit(){return !"0".equals(System.getProperty("arc.uninit","1"));}
	static boolean enToplv(){return !"0".equals(System.getProperty("arc.toplv","1"));}
	static boolean enFirstas(){return !"0".equals(System.getProperty("arc.firstas","1"));}
	static boolean arcDbg(){return "1".equals(System.getProperty("arc.dbg"));}
	static void dbgLog(String m){
		if(!arcDbg()) return;
		System.out.println(m);
		try(java.io.FileWriter w=new java.io.FileWriter("C:/Temp/arcdbg2.log",true)){
			w.write(m+"\n");
		}catch(Exception e){}
	}
	// ============================================================
	// 入口
	// ============================================================
	public static void lower(ArrayList<? extends ASTNode> roots,NiuUuSymbolTable symbolTable,Logger logger){
		if(symbolTable==null||roots==null) return;
		symbolTable.registerIntrinsic(RETAIN,yzrilyzr.niuuu.symbol.IntrinsicTag.IR_EMIT,"void",
									  symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME));
		int[] count={0};
		String saved=symbolTable.currentSource;
		try{
			for(ASTNode root: roots){
				if(root instanceof yzrilyzr.niuuu.parser.NiuUuASTRoot ar&&ar.sourceName!=null){
					symbolTable.currentSource=ar.sourceName;
				}
				new NiuUuASTArcOwnership(symbolTable).walkRoot(root,count);
			}
		}finally{
			symbolTable.currentSource=saved;
		}
		if(logger!=null&&count[0]>0) logger.i("AST Lowering","ARC 两规则插入 "+count[0]+" 条");
	}
	/**
	 * mono 实例体 return retain 补跑。幂等（同一 declaration 可能被多个 IR
	 * 发射通道传入；用 WeakHashMap 记已处理的 ReturnStatement）。
	 */
	public static void lowerLateReturn(ASTNode root,NiuUuSymbolTable symbolTable){
		if(root==null||symbolTable==null) return;
		if("0".equals(System.getProperty("arc.lateret","1"))) return;
		symbolTable.registerIntrinsic(RETAIN,yzrilyzr.niuuu.symbol.IntrinsicTag.IR_EMIT,"void",
									  symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME));
		new NiuUuASTArcOwnership(symbolTable).walkLateReturn(root,new java.util.IdentityHashMap<>());
	}
	private void walkLateReturn(ASTNode node,java.util.IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof FunctionDecl){
			FunctionDecl fd=(FunctionDecl)node;
			String saved=currentFnRetType;
			currentFnRetType=fd.returnType!=null?typeInfoName(fd.returnType):null;
			String savedFn=lateFnName;
			lateFnName=fd.name!=null&&fd.name.value!=null?fd.name.value:"?";
			patchLateReturns(fd.code);
			lateFnName=savedFn;
			currentFnRetType=saved;
			return;
		}
		for(ASTNode child: childrenOf(node)) walkLateReturn(child,seen);
	}
	/**
	 * 递归找 ReturnStatement：借用返回值 + 具体引用返回类型 → 前插 retain。
	 */
	private void patchLateReturns(CodeBlock cb){
		if(cb==null||cb.nodes==null) return;
		for(int i=0;i<cb.nodes.size();i++){
			ASTNode n=cb.nodes.get(i);
			if(n==null) continue;
			if(n instanceof CodeBlock){
				patchLateReturns((CodeBlock)n);
				continue;
			}
			if(n instanceof ReturnStatement rs&&rs.expr!=null&&!(rs.expr instanceof NullValue)&&LATE_RET_DONE.add(rs)){
				// 主 pass(RETURN_STMT) 已把返回表达式提取进 __arc_ret_N 并按
				// isBirthOwned 决定是否 retain。此处 rs.expr 若已是该隐藏局部，
				// 再补一次 retain 就是多一份引用 → 出生自有返回值永远释放不掉（泄露）。
				// 典型：CPTestLeakProbe 的 `return new Holder(...)`，主 pass 正确不 retain，
				// lowerLateReturn 却对 Identifier(__arc_ret_N) 补 retain → Holder 泄露。
				if(rs.expr instanceof Identifier rid&&rid.value!=null&&rid.value.startsWith("__arc_ret_")) continue;
				boolean refRet=isRefType(currentFnRetType)&&!currentFnRetType.endsWith("*")&&!currentFnRetType.endsWith("&");
				// ★ retain(expr) 会**二次求值** expr——只允许纯读表达式
				//   （Identifier/字段读/下标读/this）。复杂表达式（构造调用等）
				//   必须先算进隐藏局部再 retain，否则构造跑两遍（实测 wrap_ref）。
				boolean pureRead=rs.expr instanceof Identifier||rs.expr instanceof ThisValue||rs.expr instanceof MemberAccessExpr||rs.expr instanceof SubscriptExpr;
				if(refRet&&!isBirthOwned(rs.expr)&&!unresolvedBirthCall(rs.expr)){
					if(pureRead){
						if(arcDbg()) dbgLog("[arcdbg] LATE_RET fn="+lateFnName+" ret "+currentFnRetType+" et="+typeNameOfExpr(rs.expr));
						cb.nodes.add(i,retainStmt(rs.expr));
						i++;
					}
					else{
						if(arcDbg()) dbgLog("[arcdbg] LATE_RET tmp fn="+lateFnName+" ret "+currentFnRetType+" et="+typeNameOfExpr(rs.expr));
						ArrayList<ASTNode> temps=new ArrayList<>();
						ArrayList<ASTNode> tmpRel=new ArrayList<>();
						rs.expr=extractBirths(rs.expr,temps,tmpRel,true);
						for(ASTNode t: temps) cb.nodes.add(i++,t);
						String rt=currentFnRetType;
						String rn="__arc_ret_"+(seq++);
						ValueDeclarator rv=new ValueDeclarator();
						rv.name=new Identifier(rn);
						rv.type=typeInfoOf(rt);
						rv.initializer=rs.expr;
						rv.arcManaged=false;
						ValueDeclStatement rvs=new ValueDeclStatement();
						rvs.values=new ArrayList<>();
						rvs.values.add(rv);
						rvs.setSourceIndex(rs.srcToken);
						cb.nodes.add(i++,rvs);
						if(enRetain()&&!isBirthOwned(rs.expr)){
							cb.nodes.add(i++,retainStmt(ident(rn)));
						}
						rs.expr=ident(rn);
					}
				}
			}
			// 嵌套块（if/while/for/try 的 body 也是 CodeBlock，经 childrenOf 递归）
			for(ASTNode child: childrenOf(n)){
				if(child instanceof CodeBlock) patchLateReturns((CodeBlock)child);
				else walkLateReturn(child,new java.util.IdentityHashMap<>());
			}
		}
	}
	// ============================================================
	// 根遍历：发现所有函数体
	// ============================================================
	private void walkRoot(ASTNode node,int[] count){
		if(node==null) return;
		if(node instanceof CodeBlock cb){
			// 顶层/宿主块 = 模块加载函数体（ModuleLoadLowering 之后顶层语句在 root.nodes）
			collectParams(null);
			processBody(cb,count);
			return;
		}
		if(node instanceof FunctionDecl){
			FunctionDecl fd=(FunctionDecl)node;
			collectParams(fd.arguments);
			String saved=currentFnRetType;
			currentFnRetType=fd.returnType!=null?typeInfoName(fd.returnType):null;
			processBody(fd.code,count);
			currentFnRetType=saved;
			return;
		}
		if(node instanceof ConstructorFuncDecl){
			collectParams(((ConstructorFuncDecl)node).arguments);
			processBody(((ConstructorFuncDecl)node).code,count);
			return;
		}
		if(node instanceof DestructorFuncDecl){
			collectParams(null);
			processBody(((DestructorFuncDecl)node).code,count);
			return;
		}
		// 模板类/接口的方法体（含伪类型 T）不在主 pass 做 ARC：模板本体不会被执行，
		// 只有 ClassSpecializer 替换类型后的实例体才需要 ARC（那由 clone 时的
		// ArcOwnership.lower 负责）。主 pass 按伪类型判 isRefType 会误插 retain/release，
		// 值类型实例化（如 AbsProbe 的 Sphere）会把槽内容当对象计数写坏 → VM 崩溃。
		if(node instanceof yzrilyzr.niuuu.parser.nodes.ClassDecl cd&&cd.name!=null&&cd.name.templateTypeName!=null&&!cd.name.templateTypeName.isEmpty()){
			return;
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.InterfaceDecl id&&id.name!=null&&id.name.templateTypeName!=null&&!id.name.templateTypeName.isEmpty()){
			return;
		}
		List<ASTNode> children=childrenOf(node);
		for(ASTNode child: children) walkRoot(child,count);
	}
	/**
	 * 反射收集直接子 AST 节点（跳过元字段；List 里的逐个收集）。
	 */
	private List<ASTNode> childrenOf(ASTNode node){
		List<ASTNode> out=new ArrayList<>();
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				String name=f.getName();
				if("parent".equals(name)||"scope".equals(name)||"srcToken".equals(name)||"comments".equals(name)||"modifierFlags".equals(
						name)||"resolvedSymbol".equals(name)||"resolvedType".equals(name)) continue;
				try{
					f.setAccessible(true);
					Object value=f.get(node);
					if(value instanceof ASTNode child) out.add(child);
					else if(value instanceof List<?> list){
						for(Object o: list) if(o instanceof ASTNode child) out.add(child);
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("ARC 两规则插入遍历失败: "+node.getClass().getName(),e);
				}
			}
		}
		return out;
	}
	// ============================================================
	// 函数体处理（一个 body = 一条作用域层链）
	// ============================================================
	private void processBody(CodeBlock body,int[] count){
		if(body==null) return;
		scopes.clear();
		loopDepths.clear();
		// paramNames 由 collectParams 在进入本函数体前填好，processBody 不能清空，
		// 否则形参赋值被当成普通局部走杀旧/块尾清理（DefaultArg/test123 返回 null bug）。
		// 给每个引用形参预置一个函数级隐藏持有槽（初值 null）：形参本体仍保持借用
		// 语义；只有实际被重新赋值时隐藏槽才持有新对象，未赋值路径 release 空槽无副作用。
		if(!paramHidden.isEmpty()&&body.nodes!=null){
			java.util.List<ASTNode> prelude=new ArrayList<>();
			for(Map.Entry<String,String> e: paramHidden.entrySet()){
				String hidden=e.getValue();
				boolean exists=false;
				for(ASTNode n: body.nodes){
					if(n instanceof ValueDeclStatement vds&&vds.values!=null){
						for(ValueDeclarator vd: vds.values){
							if(vd!=null&&vd.name!=null&&hidden.equals(vd.name.value)) exists=true;
						}
					}
				}
				if(exists) continue;
				ValueDeclarator vd=new ValueDeclarator();
				vd.name=new Identifier(hidden);
				vd.type=typeInfoOf(paramTypes.get(e.getKey()));
				vd.initializer=new NullValue();
				ValueDeclStatement vs=new ValueDeclStatement();
				vs.values=new ArrayList<>();
				vs.values.add(vd);
				prelude.add(vs);
			}
			body.nodes.addAll(0,prelude);
		}
		processBlock(body,count);
	}
	private void collectParams(ParameterList pl){
		paramNames.clear();
		paramTypes.clear();
		paramHidden.clear();
		if(pl==null) return;
		for(Parameter p: pl.params){
			if(p==null||p.name==null||p.name.value==null) continue;
			paramNames.add(p.name.value);
			String pt=p.type!=null?typeInfoName(p.type):null;
			paramTypes.put(p.name.value,pt);
			if(pt!=null&&!pt.endsWith("*")&&!pt.endsWith("&")&&isRefType(pt)){
				paramHidden.put(p.name.value,"__arc_param_"+p.name.value);
			}
		}
	}
	/**
	 * 处理一个块：新作用域层 → 逐语句 → 块尾 LIFO 逆序 release（规则 2）。
	 */
	private void processBlock(CodeBlock cb,int[] count){
		if(cb==null) return;
		// 跨文件合成的 _module_load_ 里每个文件的顶层语句包一层带 sourceName 的块。
		// 必须按块切 currentSource，否则处理 z7 的 `g = new G1()` 时仍用第一个文件的
		// 上下文 → isRefType("IGreet")（z7 私有接口）查不到 → 判否 → 全局赋值漏杀旧
		// → 旧对象永久泄漏（实测 FAR14 的 G1 SRef=1）。IR 进块时已有同款切换。
		String savedSource=st.currentSource;
		if(cb.sourceName!=null) st.currentSource=cb.sourceName;
		try{
			scopes.add(new ArrayList<>());
			ArrayList<ASTNode> out=new ArrayList<>();
			if(cb.nodes!=null){
				for(ASTNode n: cb.nodes){
					if(n==null) continue;
					if(n instanceof CodeBlock){
						out.add(n);
						processBlock((CodeBlock)n,count);
						continue;
					}
					out.addAll(processStmt(n,count));
				}
			}
			// 块尾：逆序 release 本层引用局部（统一回收回调：ref → release；
			// struct/栈数组由 IR 端既有机械清理负责，见登记标记）
			List<RefLocal> layer=scopes.get(scopes.size()-1);
			if(enTail()) for(int i=layer.size()-1;i>=0;i--){out.addAll(destroySlot(layer.get(i)));}
			scopes.remove(scopes.size()-1);
			// 出层的「无初始化器声明」记录一并移除（变量出了声明层就失效）
			final int popped=scopes.size();
			uninitDeclLayer.values().removeIf(idx->idx>=popped);
			cb.nodes=out;
			count[0]+=1;
		}finally{
			st.currentSource=savedSource;
		}
	}
	// ============================================================
	// 语句处理
	// ============================================================
	/**
	 * `if(c) stmt;` / `while(c) stmt;` / `for(;;) stmt;` 的**无花括号**语句体（C-189）。
	 * <p>
	 * 旧实现只对 {@code CodeBlock} 类型的体递归，裸语句体被整条跳过 ——
	 * 体内的 {@code return} / {@code var} 都不做 ARC 清理。实测
	 * {@code testalg/GraphBFSTest.mala} 的 `if(u == target) return dist[u];`
	 * 早退路径不释放函数顶层的 3 个 `int[]`（SRef 停在 1，泄漏 6 个对象）。
	 * <p>
	 * 处理方式：把裸语句包成一个隐式块再按块处理（块自带作用域层，体里声明的
	 * 引用局部在体尾就 release，而不是拖到外层块尾）。`else if` 链是 IF_STMT 节点，
	 * 交给 {@link #processStmt} 递归，避免多包一层。
	 */
	private ASTNode processTail(ASTNode body,int[] count){
		if(body==null) return null;
		if(body instanceof CodeBlock) return body;
		if(body instanceof IfStatement){
			ArrayList<ASTNode> r=new ArrayList<>(processStmt(body,count));
			if(r.size()==1) return r.get(0);
			CodeBlock w=new CodeBlock();
			w.nodes=r;
			w.setSourceIndex(body);
			return w;
		}
		CodeBlock wrap=new CodeBlock();
		wrap.nodes=new ArrayList<>();
		wrap.nodes.add(body);
		wrap.setSourceIndex(body);
		processBlock(wrap,count);
		return wrap;
	}
	private List<ASTNode> processStmt(ASTNode n,int[] count){
		ArrayList<ASTNode> out=new ArrayList<>();
		if(n==null) return out;
		switch(n.getType()){
			case VAR_STMT -> {
				ValueDeclStatement vds=(ValueDeclStatement)n;
				ArrayList<String> retains=new ArrayList<>();
				// initializer 里 birth-owned 的**子节点**（如 `var c: R = C().r` 的 C()）
				// 必须提取成临时量并在声明后释放 —— 与 RETURN_STMT 的 core().r 同理。
				// 否则 new C() 的 +1 随 .r 取字段后无人配对 → 泄漏（SretIfaceProbe）。
				ArrayList<ASTNode> initTemps=new ArrayList<>();
				ArrayList<ASTNode> initRel=new ArrayList<>();
				// C-168：同一层重复 `var c = ...` —— 若仍按原变量名登记两次 RefLocal，
				// 块尾会生成两条 releasePair(c)，但它们是同一个栈槽：第一条 release
				// 后立刻把 c 置 null，第二条 release(null) 空转。结果**第一个 c 的
				// 对象永久泄漏**（counter 多 1）且借用返回的 `var d=test3(a)` 第二个
				// d 没释放（a 的强引用多 1）。修法：重复声明时，先用一个唯一隐藏槽
				// `__arc_dup_N` 接住旧值并登记该槽，再正常写新声明；块尾两个不同的槽
				// 各释放各的。注意不能改成「杀旧」——测试与规范都要求同名重复声明的
				// 两个值各自活到块尾（var 重复声明不是赋值）。
				List<RefLocal> curLayer=scopes.get(scopes.size()-1);
				for(ValueDeclarator vd: vds.values){
					if(vd==null) continue;
					String dn=vd.name!=null?vd.name.value:null;
					String dt=typeNameOfDecl(vd.type);
					// C-170：局部 `var x = test2(a)` 无显式类型且 S2 auto 推断失败时
					//   dt=null → 不登记作用域层 → 块尾不 release、`x = null` 不杀旧。
					//   从初始化器回查跨模块函数真实返回类型。
					// C-172：模板函数单态化 `var c = test2(a)` 的 vd.type 被 S2 回填成
					//   未替换的模板形参名 `T`（伪类型，isRefType 判否）→ ref=false →
					//   同样不登记。伪类型与 null 一样走初始化器回查（callReturnTypeOf
					//   对 __mono_test2_1 能拿到真实返回类型 MyClassAA）。
					if((!isKnownTypeName(dt))&&vd.initializer!=null) dt=callReturnTypeOf(vd.initializer);
					// 堆数组（有初始化器的 T[] / Array<T>）也是 ARC 对象，整体槽要登记；
					// 固定长栈数组（无初始化器的 T[n]，IR genStackAllocate 帧内内存，
					// 没有对象头）绝不能 release —— 对栈内存 atomic_add 会写坏栈。
					boolean heapArray=dt!=null&&dt.endsWith("]")&&vd.initializer!=null&&!(vd.initializer instanceof NullValue);
					// ★ 只有**确定已初始化**的引用槽才登记/释放：`var x: T;`（无初始化器）
					// 的槽从未写入，块尾 releasePair(x) 会把垃圾值当对象指针 → atomic_add
					// 打非法内存 → C++ AV / Java 静默腐蚀栈（C-159 main 套件崩溃根因）。
					// 未初始化局部改由「首次赋值登记」（processAssign）接管。
					// bisect 开关 arc.uninit=0：恢复 C-158 行为（无初始化器也登记）
					boolean ref=dn!=null&&dt!=null&&(vd.initializer!=null||!enUninit())&&!dt.endsWith("*")&&!dt.endsWith("&")&&(isRefType(
							dt)||heapArray);
					if(ref){
						// 引用局部：登记本作用域层，块尾 LIFO release（规则 2）
						vd.arcManaged=true;
						boolean dup=false;
						for(RefLocal r: curLayer){
							if("ref".equals(r.kind)&&dn.equals(r.name)){
								dup=true;
								break;
							}
						}
						if(dup){
							// 同层同名重复声明：把旧值搬进唯一隐藏槽，登记隐藏槽本身
							String on="__arc_dup_"+(seq++);
							ValueDeclarator ov=new ValueDeclarator();
							ov.name=new Identifier(on);
							ov.type=vd.type;
							ov.initializer=ident(dn);
							ov.arcManaged=true;
							ValueDeclStatement os=new ValueDeclStatement();
							os.values=new ArrayList<>();
							os.values.add(ov);
							os.setSourceIndex(vds.srcToken);
							out.add(os);
							curLayer.add(new RefLocal(on,dt,"ref"));
							if(arcDbg()) dbgLog("[arcdbg] VAR_DUP "+dn+" -> "+on+" dt="+dt);
						}
						else{
							curLayer.add(new RefLocal(dn,dt,"ref"));
							if(arcDbg()) dbgLog("[arcdbg] VAR_REG "+dn+" dt="+dt+" layer="+scopes.size());
						}
						if(vd.initializer!=null&&!(vd.initializer instanceof NullValue)&&!isBirthOwned(vd.initializer)){
							// 借用右值：复制即 retain —— 声明后对槽 +1
							//（出生右值 +1 随初始化转交，不 retain）
							retains.add(dn);
						}
					}
					else if(dn!=null&&dt!=null&&vd.initializer==null&&!dt.endsWith("*")&&!dt.endsWith("&")&&isRefType(dt)&&enUninit()){
						// C-160b：无初始化器 ref 局部——记录声明层，首次赋值登记回这里
						uninitDeclLayer.put(dn,scopes.size()-1);
					}
					// struct 局部：纳入统一生命周期回调（构造由 T(args)/默认构造完成，
					// 析构由 destroySlot → __niuuu_destroy_struct 统一发出）。
					else if(dn!=null&&isStructType(dt)){
						vd.arcManaged=false;   // struct 不走 ref 的 retain/release
						vd.astManagedDestroy=true;  // AST 统一析构，IR 跳过重复登记
						curLayer.add(new RefLocal(dn,dt,"struct"));
						if(arcDbg()) dbgLog("[arcdbg] VAR_STRUCT "+dn+" dt="+dt);
					}
					// 指针/栈数组/其他：值语义，不参与 ARC 生命周期
					else{
						vd.arcManaged=false;
					}
					// 在类型判定（用原始 initializer）完成后，再提取 birth-owned 子节点。
					if(vd.initializer!=null) vd.initializer=extractBirths(vd.initializer,initTemps,initRel,true);
				}
				out.addAll(0,initTemps);   // 临时量声明必须在 VAR_STMT 之前
				out.add(n);
				if(enRetain()) for(String rn: retains) out.add(retainStmt(ident(rn)));
				out.addAll(releaseTemps(initRel));   // 取完字段后释放临时量
				return out;
			}
			case IF_STMT -> {
				IfStatement is=(IfStatement)n;
				if(is.thenPart instanceof CodeBlock) processBlock((CodeBlock)is.thenPart,count);
				else if(is.thenPart!=null) is.thenPart=processTail(is.thenPart,count);
				if(is.elsePart instanceof CodeBlock) processBlock((CodeBlock)is.elsePart,count);
				else if(is.elsePart!=null) is.elsePart=processTail(is.elsePart,count);
				out.add(n);
				return out;
			}
			case WHILE_STMT -> {
				WhileStatement ws=(WhileStatement)n;
				loopDepths.push(scopes.size());
				if(ws.body instanceof CodeBlock) processBlock((CodeBlock)ws.body,count);
				else if(ws.body!=null) ws.body=processTail(ws.body,count);
				loopDepths.pop();
				out.add(n);
				return out;
			}
			case FOR_STMT -> {
				ForStatement fs=(ForStatement)n;
				// C-160c：for 初始化器也要走 ARC（开放项「for-init 不登记」关闭）。
				// 把初始化器**移出** for 节点单独发射（否则 IR 会发两遍），登记进
				// for 专属作用域层：break/continue 由 BREAK/CONTINUE 分支清到
				// loopDepths 记录层（含本层），正常退出由层尾 LIFO releasePair 清理。
				// releasePair 释放后槽置 null → continue 后正常退出路径二次清理是空操作。
				loopDepths.push(scopes.size());
				scopes.add(new ArrayList<>());
				ArrayList<ASTNode> outInit=new ArrayList<>();
				ASTNode init=fs.initializer;
				fs.initializer=null;
				if(init!=null) outInit.addAll(processStmt(init,count));
				if(fs.body instanceof CodeBlock) processBlock((CodeBlock)fs.body,count);
				else if(fs.body!=null) fs.body=processTail(fs.body,count);
				loopDepths.pop();
				ArrayList<ASTNode> tailRel=new ArrayList<>();
				List<RefLocal> flayer=scopes.get(scopes.size()-1);
				if(enTail()) for(int i=flayer.size()-1;i>=0;i--){
					RefLocal r=flayer.get(i);
					if("ref".equals(r.kind)) tailRel.addAll(releasePair(ident(r.name)));
				}
				scopes.remove(scopes.size()-1);
				out.addAll(outInit);
				out.add(n);
				out.addAll(tailRel);
				return out;
			}
			case BREAK_STMT,CONTINUE_STMT -> {
				// 被跳出的层（scopes 顶 → loopDepth）LIFO 逆序 release
				int depth=loopDepths.isEmpty()?0:loopDepths.peek();
				for(int li=scopes.size()-1;li>=depth&&li>=0;li--){
					List<RefLocal> layer=scopes.get(li);
					for(int i=layer.size()-1;i>=0;i--){
						RefLocal r=layer.get(i);
						if("ref".equals(r.kind)) out.addAll(releasePair(ident(r.name)));
					}
				}
				out.add(n);
				return out;
			}
			case RETURN_STMT -> {
				ReturnStatement rs=(ReturnStatement)n;
				if(arcDbg())
					dbgLog("[arcdbg] RET rt="+typeNameOfExpr(rs.expr)+" fnret="+currentFnRetType+" isref="+isRefType(typeNameOfExpr(rs.expr)));
				// 借用返回（T&）必须走下面 line ~590 的专门分支（不建 __arc_ret_N）：
				// T& 返回的是接收者/字段的**地址**，提取进临时槽后 lvalueAddressOf
				// 拿到的是临时槽地址而非真实字段地址 → 调用方读到垃圾。
				boolean retIsBorrowHere=currentFnRetType!=null&&currentFnRetType.endsWith("&");
				if(rs.expr!=null&&!retIsBorrowHere&&isRefType(typeNameOfExpr(rs.expr))&&!(rs.expr instanceof NullValue)){
					ArrayList<ASTNode> temps=new ArrayList<>();
					ArrayList<ASTNode> tmpRel=new ArrayList<>();
					rs.expr=extractBirths(rs.expr,temps,tmpRel,true);
					out.addAll(temps);
					// ★ 必须先把返回值**算进隐藏局部**再清理。曾直接在 return 前
					//   releaseTemps/releaseAllLayers：① 嵌套出生临时量（如
					//   `return new String(list.toArray())` 的 toArray 结果）被先释放、
					//   return 表达式再用 → 从已 free 的数组构造 String（实测
					//   StringBuilder.toString 全部产出垃圾）；② return 的已登记局部
					//   被先 release+置 null → 调用方拿到空/悬空（实测 decodeEncodeString）。
					//   IR 端旧实现的 return 路径清理发射在 IRReturn **之后**（死代码），
					//   AST 插入在 return **之前**是真执行，顺序必须重排：
					//   var __arc_ret_N = expr → [先保新 retain] → [后杀旧清理] → return。
					String rt=typeNameOfExpr(rs.expr);
					String rn="__arc_ret_"+(seq++);
					ValueDeclarator rv=new ValueDeclarator();
					rv.name=new Identifier(rn);
					rv.type=typeInfoOf(rt);
					rv.initializer=rs.expr;
					// 所有权已转进 __arc_ret_N（出生 +1 转交 / retain 由下面补），
					// 不进 functionCleanupLocals（返回即转交，无需 trap 清理）
					rv.arcManaged=false;
					ValueDeclStatement rvs=new ValueDeclStatement();
					rvs.values=new ArrayList<>();
					rvs.values.add(rv);
					rvs.setSourceIndex(rs.srcToken);
					out.add(rvs);
					// 先保新：借用返回 → retain 一份给返回槽（出生/局部自有 +1 已就位）。
					// ★ 函数返回类型是 T&（借用返回）时**不插**：IR 端 T& 借用返回路径
					//   已有配对 retain（C-150），AST 再插就是 +2 → append 链全泄露。
					boolean retIsBorrow=currentFnRetType!=null&&currentFnRetType.endsWith("&");
					if(!retIsBorrow&&enRetain()&&!isBirthOwned(rs.expr)&&!unresolvedBirthCall(rs.expr)&&!(currentFnRetType!=null&&isImplicitBoxing(
							rs.expr,currentFnRetType))) out.add(retainStmt(ident(rn)));
					// 后杀旧：释放全部活动作用域层（__arc_ret_N 不在作用域层，天然豁免）
					if(enRet()) out.addAll(releaseAllLayers());
					out.addAll(releaseTemps(tmpRel));
					rs.expr=new Identifier(rn);
				}
				else if(rs.expr!=null&&currentFnRetType!=null&&currentFnRetType.endsWith(
						"&")&&(rs.expr instanceof ThisValue||rs.expr instanceof MemberAccessExpr||rs.expr instanceof SubscriptExpr
							   // 隐式字段访问：`return val;` 里 val 的 resolvedSymbol 是 FieldSymbol，
							   // AST 节点仍是 Identifier。不识别会走 __arc_ret_N 临时槽 →
							   // IR 的 lvalueAddressOf 拿到临时槽地址而非字段地址 → T& 返回错值。
							   ||(rs.expr instanceof Identifier rid&&rid.resolvedSymbol instanceof FieldSymbol))){
					// C-163：借用返回（T&）不走 __arc_ret_N，过去函数尾部的
					// release(data) 排在 return 之后成了死代码 —— `StringBuilder.append(String)`
					// 里 String.data() 的 retain 永远不配对，每次 print 漏一份 codePoints。
					// 返回表达式不是局部槽（this/字段/下标），提前释放作用域层不会
					// 把返回值置 null；IR 的 T& 路径自己给返回值补 retain。
					if(enRet()) out.addAll(releaseAllLayers());
				}
				else if(enRet()){
					// ★ C-174/C-176：值/void 返回。① 有活动引用槽时，块尾 release 必须先搬到
					//   return 之前（先把返回值求值进隐藏槽），否则成死代码（ArcCopyProbe）。
					//   ② 无活动引用槽但返回表达式含 birth-owned 调用（如 `return core().r`
					//   的 core() 返回一份 +1 引用）时也必须提取临时量并在 return 前释放 ——
					//   旧的 `&&hasActiveRef()` 准入把这种值返回整个跳过，那份 +1 永不配对
					//   （AliasMain：HolderImpl.h SRef=2、析构不触发，少一个 dtor）。
					ArrayList<ASTNode> temps=new ArrayList<>();
					ArrayList<ASTNode> tmpRel=new ArrayList<>();
					if(rs.expr!=null) rs.expr=extractBirths(rs.expr,temps,tmpRel,true);
					if(rs.expr==null){
						out.addAll(releaseAllLayers());
					}
					else if(hasActiveRef()||hasActiveStruct()||!tmpRel.isEmpty()){
						String vt=typeNameOfExpr(rs.expr);
						if(vt==null||vt.isEmpty()||"auto".equals(vt)) vt=currentFnRetType;
						if(vt==null||vt.isEmpty()||"void".equals(vt)) vt="auto";
						String vn="__arc_val_"+(seq++);
						ValueDeclarator vv=new ValueDeclarator();
						vv.name=new Identifier(vn);
						vv.type=typeInfoOf(vt);
						vv.initializer=rs.expr;
						vv.arcManaged=false;   // 值槽不进作用域层，避免多一次 release
						ValueDeclStatement vs=new ValueDeclStatement();
						vs.values=new ArrayList<>();
						vs.values.add(vv);
						vs.setSourceIndex(rs.srcToken);
						out.addAll(temps);
						out.add(vs);
						out.addAll(releaseAllLayers());
						out.addAll(releaseTemps(tmpRel));
						rs.expr=ident(vn);
					}
					else{
						out.addAll(temps);
					}
				}
				out.add(n);
				return out;
			}
			case THROW_STMT -> {
				ThrowStatement ts=(ThrowStatement)n;
				if(ts.expr!=null&&isRefType(typeNameOfExpr(ts.expr))&&!(ts.expr instanceof NullValue)){
					ArrayList<ASTNode> temps=new ArrayList<>();
					ArrayList<ASTNode> tmpRel=new ArrayList<>();
					ts.expr=extractBirths(ts.expr,temps,tmpRel,true);
					out.addAll(temps);
					// 同 return：先落隐藏局部（异常链 +1 已就位/retain 补），再清理，最后 throw
					String tt=typeNameOfExpr(ts.expr);
					String tn="__arc_throw_"+(seq++);
					ValueDeclarator tv=new ValueDeclarator();
					tv.name=new Identifier(tn);
					tv.type=typeInfoOf(tt);
					tv.initializer=ts.expr;
					tv.arcManaged=false;
					ValueDeclStatement tvs=new ValueDeclStatement();
					tvs.values=new ArrayList<>();
					tvs.values.add(tv);
					tvs.setSourceIndex(ts.srcToken);
					out.add(tvs);
					if(enRetain()&&!isBirthOwned(ts.expr)) out.add(retainStmt(ident(tn)));
					if(enRet()) out.addAll(releaseAllLayers());
					out.addAll(releaseTemps(tmpRel));
					ts.expr=new Identifier(tn);
				}
				out.add(n);
				return out;
			}
			case TRY_STMT -> {
				TryStatement ts=(TryStatement)n;
				if(ts.tryBlock!=null) processBlock(ts.tryBlock,count);
				for(int ci=0;ci<ts.catchCauses.size();ci++){
					ASTNode c=ts.catchCauses.get(ci);
					if(!(c instanceof CatchCause)) continue;
					processCatch((CatchCause)c,count);
				}
				if(ts.finallyBlock!=null) processBlock(ts.finallyBlock,count);
				out.add(n);
				return out;
			}
			case EXPR_BINARY -> {
				if(n instanceof BinaryExpr be&&"=".equals(be.op)){
					out.addAll(processAssign(be));
					return out;
				}
				out.addAll(processExprStmt(n));
				return out;
			}
			default -> {
				out.addAll(processExprStmt(n));
				return out;
			}
		}
	}
	/**
	 * catch 块：catch 变量登记 + 块尾 release（规则 2）。
	 */
	private void processCatch(CatchCause cause,int[] count){
		CodeBlock ccb=cause.block;
		if(ccb==null) return;
		String cn=null, ct=null;
		if(cause.args!=null&&!cause.args.params.isEmpty()){
			Parameter p=cause.args.params.get(0);
			if(p!=null&&p.name!=null){
				cn=p.name.value;
				ct=typeNameOfDecl(p.type);
			}
		}
		scopes.add(new ArrayList<>());
		boolean refCatch=cn!=null&&isRefType(ct);
		if(refCatch) scopes.get(scopes.size()-1).add(new RefLocal(cn,ct,"ref"));
		ArrayList<ASTNode> cout=new ArrayList<>();
		if(ccb.nodes!=null){
			for(ASTNode s: ccb.nodes){
				if(s==null) continue;
				if(s instanceof CodeBlock){
					cout.add(s);
					processBlock((CodeBlock)s,count);
					continue;
				}
				cout.addAll(processStmt(s,count));
			}
		}
		if(refCatch) cout.addAll(releasePair(ident(cn)));
		scopes.remove(scopes.size()-1);
		ccb.nodes=cout;
	}
	// ============================================================
	// 表达式语句 / 赋值
	// ============================================================
	private List<ASTNode> processExprStmt(ASTNode n){
		ArrayList<ASTNode> temps=new ArrayList<>();
		ArrayList<ASTNode> tmpRel=new ArrayList<>();
		ASTNode rewritten=extractBirths(n,temps,tmpRel,false);
		ArrayList<ASTNode> out=new ArrayList<>(temps);
		out.add(rewritten);
		if(isRefType(typeNameOfExpr(rewritten))&&isBirthOwned(rewritten)){
			// 出生自有且未消费 → 语句尾释放（临时持有者销毁）
			out.addAll(releasePair(rewritten));
		}
		// 临时释放（语句尾，逆序）
		out.addAll(releaseTemps(tmpRel));
		return out;
	}
	/**
	 * 赋值语句 `slot = rhs`（引用槽）：读旧值 → 写槽 → 先保新后杀旧。
	 */
	private List<ASTNode> processAssign(BinaryExpr be){
		// 形参是借用槽：重新赋值时把新值存进函数级隐藏持有槽，再同步回形参本体。
		// 这样 return 前 releaseAllLayers 释放的是隐藏槽（未赋值时为 null），
		// 不会误释放调用方传入的、仍然借用的原对象。
		String syncBack=null;
		if(be.left instanceof Identifier pid&&paramHidden.containsKey(pid.value)){
			String hidden=paramHidden.get(pid.value);
			Identifier hid=ident(hidden);
			hid.resolvedSymbol=new VariableSymbol(hidden,paramTypes.get(pid.value));
			be.left=hid;
			syncBack=pid.value;
		}
		List<ASTNode> out=processAssignInner(be);
		if(syncBack!=null){
			BinaryExpr sync=new BinaryExpr(ident(syncBack),"=",ident(paramHidden.get(syncBack)));
			if(be.srcToken!=null) sync.setSourceIndex(be.srcToken);
			out.add(sync);
		}
		return out;
	}
	private List<ASTNode> processAssignInner(BinaryExpr be){
		ArrayList<ASTNode> out=new ArrayList<>();
		String lt=slotTypeOf(be.left);
		Identifier leftId=be.left instanceof Identifier lid0?lid0:null;
		// C-170：无显式类型的槽（var x; 或跨模块调用初始化），首次从右值推断类型记下，
		//   后续 `x = null` 无法从右值推断时复用 → 走杀旧。
		if(leftId!=null&&!isRefType(lt)){
			String memo=inferredSlotType.get(leftId.value);
			if(memo!=null) lt=memo;
			// C-173：`var x = crossModuleFn()` 推断类型只在 VAR_DECL 登记进 RefLocal，
			//   未回填到符号的 typeName → slotTypeOf 仍为 null；`x = null` 右值是 null
			//   也推不出类型 → lt=null → refSlot=false → 漏杀旧（x 持有的对象不 release，
			//   ARCDoubleFreeTestAsLib 的 lFromMod=null 实测 counter 不回 1）。
			//   从已登记的 RefLocal 回查声明时确定的类型。
			if(!isRefType(lt)){
				RefLocal reg=findRegistered(leftId.value);
				if(reg!=null&&reg.type!=null) lt=reg.type;
			}
		}
		if(arcDbg()&&be.left instanceof Identifier){
			Identifier id=(Identifier)be.left;
			dbgLog("[arcdbg] ASSIGN0 "+((Identifier)be.left).value+" lt="+lt+" sym="+(id.resolvedSymbol!=null?id.resolvedSymbol.getClass()
																															   .getSimpleName():"null"));
		}
		// 右值推断（extractBirths 会改写 rhs，必须在之前取原始类型）
		// 只有左值类型未知（null/auto）时才从右值推断；显式类型（尤其原始指针 T*）
		// 不能被右值 null 覆盖——`delete p` 降级出的 `p = null`（p: T*）若被覆盖成
		// Object 引用，就会插入"读旧值 + release"的杀旧逻辑，对已 operator_delete 的
		// 内存二次 release → double free（实测 AllocatorProbe/DuckProbe6 等）。
		if(leftId!=null&&!isRefType(lt)&&(lt==null||"auto".equals(lt))&&be.right!=null){
			String rt=typeNameOfExpr(be.right);
			if(!isRefType(rt)&&be.right instanceof FunctionCall) rt=callReturnTypeOf(be.right);
			if(isRefType(rt)){
				lt=rt;
				inferredSlotType.put(leftId.value,rt);
			}
		}
		ArrayList<ASTNode> temps=new ArrayList<>();
		ArrayList<ASTNode> tmpRel=new ArrayList<>();
		// 右值顶层按 topLevel=true 提取：出生自有的右值（new/非&调用/装箱）
		// **不建临时量**——出生 +1 直接转交目标槽，retain 无需插入。曾用 topLevel=false
		// 把顶层出生也提取成 var __arc_t_N，模块加载体里 EXPR_NEW 初始化的临时量槽
		// 被 IR 别名成构造求值寄存器（%tP*），retain 却解析到从未写入的 %l___arc_t_N
		// 空槽 → atomic_add 打未初始化栈内存 → C++ VM std init 段错误（实测 MalaStd）。
		ASTNode rhs=extractBirths(be.right,temps,tmpRel,enToplv());
		out.addAll(temps);
		if(isAliasSlot(be.left)){
			// C++ `shared_ptr<T>& t; t = make_shared<T>();` 会释放旧对象。
			// Mala 的 T& 别名槽同理：被引用者拥有引用，重新绑定必须 retain 新、release 旧。
			// 必须放在 refSlot 判定之前 —— `T&` 因结尾带 & 会被判成非引用槽提前返回。
			String aliasType=slotTypeOf(be.left);
			String oldType=aliasType!=null&&aliasType.endsWith("&")?aliasType.substring(0,aliasType.length()-1):aliasType;
			boolean aliasOwnsRef=isRefType(oldType);
			if(aliasOwnsRef&&enKillOld()){
				// 杀旧直接对别名表达式发 release：别名的 genExpr 已解引用一次拿到
				// 被引用槽里的对象指针；若先读进 T 临时变量会再解引用一次，把
				// strong_ref 当对象指针 release（实测 ThreadTest pc=0x25 fault）。
				// 不在这里 retain 新值：`var r: T& = borrow` 本身已由声明侧登记生命周期，
				// 这里再 retain 会让 CastBorrowPtrProbe 的别名多出一份引用（泄漏）。
				// `t = new T()` 的右值出生自带 +1，也不需要额外 retain。
				out.add(releaseStmt(be.left));
			}
			be.right=rhs;
			out.add(be);
			out.addAll(releaseTemps(tmpRel));
			return out;
		}
		// 引用槽：class/interface 引用 + 整块堆数组（T[] 槽）；栈数组/struct/指针除外
		// ★ unload 的 `g = null`（NiuUuModuleLoadLowering 标记）由 collectRefGlobals
		//   确认过是引用类型，必须走杀旧。跨文件私有类型在 host source 下 isRefType
		//   判否会漏 release → 全局泄漏（实测 DuckTypeTest 的 Duck/RobotDuck2）。
		boolean unloadRelease=be.modifierFlags!=null&&be.modifierFlags.contains("__niuuu_unload_release");
		boolean refSlot=lt!=null&&!lt.endsWith("*")&&!lt.endsWith("&")&&(unloadRelease||isRefType(lt)||lt.endsWith("]"));
		if(!refSlot){
			be.right=rhs;
			out.add(be);
			out.addAll(releaseTemps(tmpRel));
			return out;
		}
		if(isAliasSlot(be.left)){
			// T& 别名槽不拥有引用：retain 新值（借用时），旧值归被引用者
			if(enRetain()&&!isBirthOwned(rhs)&&!(rhs instanceof NullValue)) out.add(retainStmt(rhs));
			be.right=rhs;
			out.add(be);
			out.addAll(releaseTemps(tmpRel));
			return out;
		}
		// ★ 杀旧只对「确定已初始化」的槽生效：
		//   - 成员字段 / 全局 / 下标元素：对象创建时清零，旧值恒为合法指针或 0 → 安全；
		//   - 局部（Identifier）：只有声明时带初始化器（已登记作用域层）才杀旧；
		//     `var x: T; x = f();` 的首次赋值槽里是垃圾 → 杀旧会 release 非法指针。
		//     首次赋值时把局部登记进当前层（此后块尾 release、再次赋值杀旧接管）。
		Identifier lid=be.left instanceof Identifier id?id:null;
		// ★ 裸 Identifier 左值可能是**隐式 this 的字段**（`codePoints = ...` 写
		//   String.codePoints）：S1 把它绑成 FieldSymbol。字段绝不登记作用域层——
		//   登记会让块尾 releasePair 读**字段**（而非局部槽），把刚赋进去的新对象
		//   release 掉再 store null → use-after-free + 字段被清空（实测 std
		//   String.<init>：codePoints 在块尾被杀，decodeUTF8ToCodePoint 结果丢失）。
		//   字段对象创建时清零、旧值恒合法 → 直接走杀旧分支即可。
		boolean fieldIdent=lid!=null&&lid.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.FieldSymbol;
		if(arcDbg()&&lid!=null) dbgLog("[arcdbg] ASSIGN "+lid.value+" lt="+lt+" field="+fieldIdent+" reg="+(findRegistered(
				lid.value)!=null)+" firstas="+enFirstas()+" layer="+scopes.size());
		boolean localInit=false;
		boolean globalLhs=isGlobalLhs(be.left);
		if(lid!=null&&!fieldIdent&&!globalLhs){
			localInit=findRegistered(lid.value)!=null;
			if(!localInit){
				// C-160b：首次赋值登记回**声明层**（无初始化器声明的变量可能是在
				// 内层块里被赋值——登记进当前层会被块尾提前释放）。
				// ★ 形参是函数级槽：哪怕第一次赋值发生在 if/for 的深层块里，也
				//   必须登记到函数最外层（scopes.get(0)），否则块尾就 release 掉
				//   刚赋进去的新对象，函数返回得到 null（DefaultArg/test123  bug）。
				if(paramNames.contains(lid.value)){
					// 形参槽的 release 交给 RETURN_STMT 的 releaseAllLayers，
					// 不能留在赋值所在的内层块（否则刚赋进去的新对象在块尾就被释放）。
					scopes.get(0).add(new RefLocal(lid.value,lt,"ref"));
				}
				else{
					Integer dl=uninitDeclLayer.get(lid.value);
					if(dl!=null&&dl<scopes.size()) scopes.get(dl).add(new RefLocal(lid.value,lt,"ref"));
					else scopes.get(scopes.size()-1).add(new RefLocal(lid.value,lt,"ref"));
				}
			}
		}
		// C-169：全局槽与字段一样，对象创建时清零、旧值恒为合法指针或 0 → 必须走杀旧。
		//   曾漏掉 globalLhs → 全局 `a = new AA()` 因 localInit=false 被误判为「首次赋值」
		//   走 else 分支跳过杀旧，旧对象不 release（实测 ARCDoubleFreeTest：counter 不回 1、
		//   strong_ref 不为 1）。全局槽不登记作用域层，故 globalLhs 要显式纳入本条件。
		if(lid==null||fieldIdent||globalLhs||localInit||!enFirstas()){
			// ★ 借用右值需要 retain：先把右值**求值一次**进隐藏局部（store 前）。
			//   曾把 retain(rhs) 直接插在 store **之后**——rhs 若读取被赋值的槽本身
			//   （`head = head.next`），store 后槽已变成新值 → 重新求值拿到的是
			//   新槽的派生值而非存的值：第三次 pop 时 head.next 已是 null，
			//   retain([null+28]) 读 VM 低地址堆垃圾 → atomic_add 打非法地址
			//   （实测 LinkedListTest pc=0x53a2 / Java HWTRAP 0x18a30110f6000009）。
			ASTNode stored=rhs;
			String rhn=null;
			if(enRetain()&&!isBirthOwned(rhs)&&!(rhs instanceof NullValue)&&!isImplicitBoxing(rhs,lt)){
				rhn="__arc_rhs_"+(seq++);
				ValueDeclarator vd=new ValueDeclarator();
				vd.name=new Identifier(rhn);
				vd.type=typeInfoOf(lt);
				vd.initializer=rhs;
				// 隐藏局部不拥有引用（借用值）：retain 的 +1 归目标槽，本身不 release
				vd.arcManaged=false;
				ValueDeclStatement vs=new ValueDeclStatement();
				vs.values=new ArrayList<>();
				vs.values.add(vd);
				vs.setSourceIndex(be.srcToken);
				out.add(vs);
				stored=ident(rhn);
			}
			// 读旧值（持有者销毁预登记；异常路径由 try cleanup 兜底 → arcManaged=true）
			String on="__arc_old_"+(seq++);
			// 给 IR 阶段模板实例兜底留标记：本次赋值的杀旧由 AST 负责，IR 不得重复。
			be.arcKillOldInserted=true;
			ValueDeclarator ov=new ValueDeclarator();
			ov.name=new Identifier(on);
			ov.type=typeInfoOf(lt);
			ov.initializer=be.left;
			ov.arcManaged=true;
			ValueDeclStatement os=new ValueDeclStatement();
			os.values=new ArrayList<>();
			os.values.add(ov);
			os.setSourceIndex(be.srcToken);
			out.add(os);
			// 写槽
			be.right=stored;
			out.add(be);
			// 先保新后杀旧：借用右值 retain（出生 +1 已转交）→ release 旧值
			if(rhn!=null) out.add(retainStmt(ident(rhn)));
			if(enKillOld()) out.addAll(releasePair(ident(on)));
		}
		else{
			// 首次赋值：只写槽，无杀旧（借用右值同样先求值一次再 retain）
			ASTNode stored=rhs;
			String rhn=null;
			if(enRetain()&&!isBirthOwned(rhs)&&!(rhs instanceof NullValue)&&!isImplicitBoxing(rhs,lt)){
				rhn="__arc_rhs_"+(seq++);
				ValueDeclarator vd=new ValueDeclarator();
				vd.name=new Identifier(rhn);
				vd.type=typeInfoOf(lt);
				vd.initializer=rhs;
				vd.arcManaged=false;
				ValueDeclStatement vs=new ValueDeclStatement();
				vs.values=new ArrayList<>();
				vs.values.add(vd);
				vs.setSourceIndex(be.srcToken);
				out.add(vs);
				stored=ident(rhn);
			}
			be.right=stored;
			out.add(be);
			if(rhn!=null) out.add(retainStmt(ident(rhn)));
		}
		out.addAll(releaseTemps(tmpRel));
		return out;
	}
	/**
	 * 在所有活动作用域层里找已登记的引用局部（确定已初始化）。
	 */
	private RefLocal findRegistered(String name){
		for(int li=scopes.size()-1;li>=0;li--){
			for(RefLocal r: scopes.get(li)){
				if(r.name.equals(name)) return r;
			}
		}
		return null;
	}
	// ============================================================
	// 出生子表达式提取（非顶层 → 隐藏局部；release 在语句尾逆序）
	// ============================================================
	private ASTNode extractBirths(ASTNode e,List<ASTNode> temps,List<ASTNode> tmpRel,boolean topLevel){
		if(e==null) return null;
		boolean birth=isBirthOwned(e);
		// 先递归子节点（无论本节点是否 birth-owned）：子节点里可能有借用返回调用
		// （如 w.get() 嵌在 w.get()!=null 里），它们的 +1 必须单独提取并释放。
		// 子节点的临时必须先于本节点的临时定义，故递归必须在 add 本节点 temp 之前。
		recurseBirthChildren(e,temps,tmpRel);
		if(birth&&!topLevel){
			String tn=typeNameOfExpr(e);
			if(tn==null) return e;
			String h="__arc_t_"+(seq++);
			ValueDeclarator vd=new ValueDeclarator();
			vd.name=new Identifier(h);
			vd.type=typeInfoOf(tn);
			vd.initializer=e;   // e 的子节点引用已被递归替换成临时名
			vd.arcManaged=true;
			ValueDeclStatement hs=new ValueDeclStatement();
			hs.values=new ArrayList<>();
			hs.values.add(vd);
			hs.setSourceIndex(e.srcToken);
			temps.add(hs);
			tmpRel.add(ident(h));
			return ident(h);
		}
		return e;
	}
	/**
	 * 递归子节点，替换其中 birth-owned 表达式为临时名。
	 */
	private void recurseBirthChildren(ASTNode e,List<ASTNode> temps,List<ASTNode> tmpRel){
		if(e instanceof FunctionCall fc){
			if(fc.args!=null&&fc.args.args!=null){
				fc.args.args.replaceAll(astNode->extractBirths(astNode,temps,tmpRel,false));
			}
			if(fc.callee instanceof MemberAccessExpr ma) ma.object=extractBirths(ma.object,temps,tmpRel,false);
			return;
		}
		if(e instanceof MemberAccessExpr ma){
			ma.object=extractBirths(ma.object,temps,tmpRel,false);
			return;
		}
		if(e instanceof SubscriptExpr se){
			se.array=extractBirths(se.array,temps,tmpRel,false);
			se.index=extractBirths(se.index,temps,tmpRel,false);
			return;
		}
		if(e instanceof UnaryExpr ue){
			ue.operand=extractBirths(ue.operand,temps,tmpRel,false);
			return;
		}
		if(e instanceof BinaryExpr be){
			if("&&".equals(be.op)||"||".equals(be.op)) return;
			be.left=extractBirths(be.left,temps,tmpRel,false);
			be.right=extractBirths(be.right,temps,tmpRel,false);
			return;
		}
		if(e instanceof TernaryExpr te){
			te.condition=extractBirths(te.condition,temps,tmpRel,false);
			return;
		}
		if(e instanceof ArrayLiteral al&&al.array!=null){
			al.array.replaceAll(astNode->extractBirths(astNode,temps,tmpRel,false));
		}
	}
	// ============================================================
	// 判定
	// ============================================================
	/**
	 * 类型名是否"真实可解析"——排除被模板单态化残留 / S2 误填进来的形参名
	 * （`T` / `E`）。这些伪名 st.getType 查不到，当真实类型用会让 isRefType 判否。
	 * 内建 / 符号表已注册类型（含 typealias 展开）/ 数组 / 模板实例 / 指针引用都算已知。
	 */
	private boolean isKnownTypeName(String tn){
		if(tn==null||tn.isEmpty()) return false;
		if("void".equals(tn)||"auto".equals(tn)||"null".equals(tn)) return false;
		String base=tn;
		while(base.endsWith("[]")) base=base.substring(0,base.length()-2);
		while(base.endsWith("*")||base.endsWith("&")) base=base.substring(0,base.length()-1);
		int lt=base.indexOf('<');
		if(lt>0&&base.endsWith(">")) base=base.substring(0,lt);
		if(isNumeric(base)||"bool".equals(base)||"boolean".equals(base)||st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME)
																		   .equals(base)) return true;
		return st.getType(base)!=null;
	}
	/**
	 * 类型是否为 struct（统一生命周期回调的构造/析构分派依据）。
	 */
	private boolean isStructType(String tn){
		if(tn==null||tn.isEmpty()) return false;
		if(tn.endsWith("*")||tn.endsWith("&")||tn.endsWith("[]")) return false;
		TypeSymbol ts=st.getType(tn);
		if(ts==null){
			int lt=tn.indexOf('<');
			if(lt>0) ts=st.getType(tn.substring(0,lt));
		}
		return ts!=null&&ts.isStruct;
	}
	private boolean isRefType(String tn){
		if(tn==null||tn.isEmpty()) return false;
		if("null".equals(tn)||"auto".equals(tn)) return false;
		if(tn.endsWith("*")||tn.endsWith("&")) return false;
		// T[] / T[][] 是引用类型（AST 的 Array<T> 语法糖）——即使 T 是模板参数，
		// 数组本身是堆上的 Array 对象，必须按引用参与 ARC。缺这条会让
		// `var copy: T[] = Array<T>(n)` 不被登记进作用域层 → return 时不 release
		// → birth +1 永久泄漏（Arrays.copyOfRange 的 byte[] 缓冲）。
		if(tn.endsWith("[]")) return true;
		// C-160：String 枚举（enum E: String）运行期是堆上的 String 对象，必须按引用参与 ARC；
		// int 枚举按值。enumAsRef=true 保留该递归语义（统一到 TypeTraits，含跨源兜底）。
		// 曾按 isEnum 一刀切判否 → `takeStr(v: StrEnum): String` 的 return 缺 retain →
		// 对象提前析构、equals 读 [null+28] 堆垃圾崩溃（EnumTest.testStr）。
		return TypeTraits.isRef(st,tn,true);
	}
	/**
	 * 调用表达式的静态返回类型兜底。mono 实例体在 IR 阶段才具体化，S2 的
	 * inferExprType 对 `Arrays.copyOf<T>` 这类调用会返回 null（实例化的
	 * resolvedSymbol 已带具体返回类型，但表达式本身没回填）。此时若直接判
	 * 非引用 → 返回路径误以为"借用返回"补 retain，出生自有 +1 变成 +2，
	 * 调用方只释放一次 → 永久 SRef=1 泄露（C-163：ArrayList.toArray）。
	 */
	private String callReturnTypeOf(ASTNode e){
		if(!(e instanceof FunctionCall fc)||fc.callee==null) return null;
		Symbol s=null;
		String callName=null;
		if(fc.callee instanceof Identifier id){
			s=id.resolvedSymbol;
			callName=id.value;
		}
		else if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null){
			s=ma.member.resolvedSymbol;
			callName=ma.member.value;
		}
		if(s instanceof FunctionSymbol fs&&fs.returnType!=null&&!"void".equals(fs.returnType)) return fs.returnType;
		// C-170：跨模块 import 调用点只绑 ImportSymbol / 占位符号（returnType=void），
		//   S2 推断也可能给出 callee 名而非真实类型。按 originalName 回查外部函数声明
		//   （registerExternalFunction 保留 returnType），同名多重载不猜。
		if(callName!=null){
			int argc=fc.args==null||fc.args.args==null?0:fc.args.args.size();
			FunctionSymbol hit=null;
			for(FunctionSymbol f: st.findFunctionsByOriginalName(callName)){
				if(f==null||f.isTemplateInstance||f.returnType==null||"void".equals(f.returnType)) continue;
				if(f.params.size()<argc) continue;
				if(hit!=null) return null;
				hit=f;
			}
			if(hit!=null) return hit.returnType;
		}
		return null;
	}
	/**
	 * 表达式类型没回填、但形态明确是"调用产生新对象"：不补 return retain。
	 * mono 实例体里 S2 inferExprType 对 `__mono_copyOf_8(...)` 返回 null，
	 * 静态类型只能从 resolvedSymbol 拿；符号也被清掉时按非 & 调用即出生自有处理。
	 */
	private boolean unresolvedBirthCall(ASTNode e){
		return e instanceof FunctionCall&&typeNameOfExpr(e)==null&&!borrowedCall(e);
	}
	/**
	 * 出生自有：求值产生新对象（+1 随值转移）。借用白名单：Identifier / this /
	 * 下标读 / 字段读 / T&amp; 调用 / rodata 字符串残留。
	 */
	/**
	 * primitive 字面量赋给引用类型槽（如 `Object b = 3`）会隐式装箱出 Integer/Double 等
	 * 新对象（rc=1，birth-owned）。若仍按「借用右值」生成隐藏局部 + retain，装箱对象
	 * rc 变 2、但只有目标槽 release 一次 → 泄漏（MatchProbe 的 mix() 装箱分支）。
	 */
	private boolean isImplicitBoxing(ASTNode rhs,String targetType){
		if(rhs==null||!isRefType(targetType)) return false;
		String rt=typeNameOfExpr(rhs);
		// 只有**确认为 primitive**的源才走隐式装箱：模板实例里 `T`/`E` 这类
		// 未替换的形参伪名、`T&` 借用读（降级后的 `*arr.operator[](i)`）都不是
		// primitive，不能靠「!isRefType」把它当装箱跳过 retain。否则 ArcOwnership
		// 只插 `__arc_old_N` 杀旧、不插 `__arc_rhs_N` 的 retain，而 IR 阶段模板
		// 实例兜底（NiuUuIRGen `*p = v`）又补一整套「读旧 + retain 新 + release
		// 旧」→ 旧值 release 两次（ArrayList.add(index,e) 的搬移循环
		// `elements[i] = elements[i-1]` 实测 double-free）。
		if(rt!=null&&(rt.endsWith("&")||rt.endsWith("*"))) return false;
		// 源是 primitive、目标是引用类型 → 运行期会隐式装箱出新对象（birth-owned），
		// 不能再按借用右值 retain。源可以是字面量 / 字段读取 / 下标 / 调用返回等
		// （SafeChainProbe 的 __te7.v: int → Object 赋值）。
		return rt!=null&&isKnownTypeName(rt)&&!isRefType(rt)&&!"null".equals(rt)&&!"auto".equals(rt);
	}
	private boolean isBirthOwned(ASTNode e){
		if(e==null) return false;
		// `cast<Boxed>(primitive)` 会 new 出一个装箱对象（rc=1），属于 birth-owned。
		// 必须先于下面的 isRefType(et) 闸门判断：__niuuu_cast 是 IR_EMIT intrinsic，
		// 其 inferred returnType 可能是 void/null，会让 isRefType(et) 判否 → 误加
		// retain（rc=2），局部只 release 一次 → 泄漏（CastBoxProbe 的 cast<Integer>(7)）。
		if(e instanceof FunctionCall fcb){
			TypeInfo cti=castTargetOf(fcb);
			if(cti!=null&&cti.name!=null&&fcb.args!=null&&fcb.args.args.size()>=2){
				String cto=cti.name.value;
				String cfrom=typeNameOfExpr(fcb.args.args.get(1));
				if(cto!=null&&cfrom!=null&&TypeTraits.isBoxed(st,cto)&&isNumeric(cfrom)) return true;
			}
		}
		String et=typeNameOfExpr(e);
		// C-170：跨模块 import 调用点 S2 可能推断出 callee 名（伪类型，isRefType 判否），
		//   此时用符号表回查的真实返回类型覆盖。
		if(e instanceof FunctionCall&&(!isRefType(et))){
			String ctr=callReturnTypeOf(e);
			if(ctr!=null) et=ctr;
		}
		if(!isRefType(et)) return false;
		if(e instanceof Identifier) return false;
		if(e instanceof ThisValue) return false;
		if(e instanceof SubscriptExpr) return false;
		if(e instanceof MemberAccessExpr ma) return isStaticConstString(ma);
		if(e instanceof FunctionCall fc){
			TypeInfo castTo=castTargetOf(fc);
			if(castTo!=null){
				String cto=castTo.name!=null?castTo.name.value:null;
				if(fc.args==null||fc.args.args.size()<2) return false;
				String cfrom=typeNameOfExpr(fc.args.args.get(1));
				if(cto!=null&&cfrom!=null){
					if(TypeTraits.isBoxed(st,cto)) return isNumeric(cfrom);
					if(st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME).equals(cto)) return isNumeric(cfrom);
				}
				return false;
			}
			// C-153 构造调用：callee 携带 resolvedType（类型名）/ c153ConstructorCall
			if(fc.c153ConstructorCall) return true;
			if(fc.callee instanceof Identifier id&&id.resolvedType!=null) return true;
			return !borrowedCall(fc);
		}
		if(e instanceof StaticCast sc){
			String to=sc.type!=null&&sc.type.name!=null?sc.type.name.value:null;
			String from=typeNameOfExpr(sc.expr);
			if(to!=null&&from!=null){
				if(TypeTraits.isBoxed(st,to)) return isNumeric(from);
				if(st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME).equals(to)) return isNumeric(from);
			}
			return false;
		}
		// 运算符重载表达式（`return x + y`）在模板实例体里到 IR 阶段才降级成
		// operator+ 调用；此刻仍是 EXPR_BINARY。若判否，lowerLateReturn 会误认为
		// 借用返回而补 retain → operator+ 已自带 +1，多出一份永不释放（实测
		// TplVec<String>.sum() 每次泄漏 String+codePoints+数据块）。
		// 赋值类运算符不产生新对象；其余运算符（+ - * 等重载）产出新引用 → birth-owned。
		if(e instanceof BinaryExpr be){
			String op=be.op;
			if(op!=null&&(op.equals("=")||op.endsWith("=")&&!"==".equals(op)&&!"!=".equals(op)&&!"<=".equals(op)&&!">=".equals(op))) return false;
			return true;
		}
		if(e instanceof TernaryExpr) return true;
		if(e instanceof NewExpr) return true;
		if(e instanceof ArrayLiteral) return true;
		if(e instanceof JSONLiteral) return true;
		if(e instanceof TemplateStringLiteral) return true;
		return e instanceof MatchExpr;
	}
	private boolean borrowedCall(ASTNode e){
		if(!(e instanceof FunctionCall fc)||fc.callee==null) return false;
		if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null&&ma.member.resolvedSymbol instanceof FunctionSymbol){
			String rt=((FunctionSymbol)ma.member.resolvedSymbol).returnType;
			return rt!=null&&rt.endsWith("&");
		}
		if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol){
			String rt=((FunctionSymbol)id.resolvedSymbol).returnType;
			return rt!=null&&rt.endsWith("&");
		}
		return false;
	}
	/**
	 * C-151：静态 const String 成员（每次求值一个新 String 对象）。
	 */
	private boolean isStaticConstString(MemberAccessExpr ma){
		if(ma.object==null||ma.object.getType()!=ASTType.IDENTIFIER) return false;
		TypeSymbol ts=st.getType(((Identifier)ma.object).value);
		if(ts==null||ma.member==null||ma.member.value==null) return false;
		FieldSymbol sf=ts.staticFields.get(ma.member.value);
		return sf!=null&&sf.hasConstString;
	}
	private TypeInfo castTargetOf(FunctionCall fc){
		if(fc.callee instanceof Identifier id&&"__niuuu_cast".equals(id.value)&&fc.args!=null&&fc.args.args.size()==2&&fc.args.args.get(
				0) instanceof TypeInfo ti){
			return ti;
		}
		return null;
	}
	private boolean isNumeric(String tn){
		return tn.equals("int")||tn.equals("int32")||tn.equals("int64")||tn.equals("long")||tn.equals("double")||tn.equals("float")||tn.equals(
				"short")||tn.equals("byte")||tn.equals("char")||tn.equals("bool")||tn.equals("boolean")
			   // 标准化类型名（AST Lowering 把 byte→int8 等归一）：
			   // 缺这些会让 isKnownTypeName("int8[]") 判否 → auto 数组局部变量
			   // 的 dt 被 callReturnTypeOf 覆盖成 null → 不登记作用域 → 不 release 泄漏。
			   ||tn.equals("int8")||tn.equals("int16")||tn.equals("uint8")||tn.equals("uint16")||tn.equals("uint32")||tn.equals("uint64")||tn.equals(
				"float32")||tn.equals("float64");
	}
	// ============================================================
	// 类型与槽
	// ============================================================
	/**
	 * TypeInfo → 类型名（含模板实参与引用标记）。
	 */
	private String typeInfoName(TypeInfo ti){
		return typeNameOfDecl(ti);
	}
	private String typeNameOfDecl(TypeInfo ti){
		if(ti==null||ti.name==null) return null;
		StringBuilder sb=new StringBuilder(ti.name.value);
		if(ti.templateTypeName!=null&&!ti.templateTypeName.isEmpty()){
			sb.append("<");
			for(int i=0;i<ti.templateTypeName.size();i++){
				if(i>0) sb.append(",");
				TypeInfo a=ti.templateTypeName.get(i);
				sb.append(a!=null&&a.name!=null?a.name.value:"?");
			}
			sb.append(">");
		}
		if(ti.isArr) sb.append("[]");
		for(int i=0;i<ti.ptrDepth;i++) sb.append("*");
		if(ti.isRefer) sb.append("&");
		return sb.toString();
	}
	private String typeNameOfExpr(ASTNode e){
		if(e==null) return null;
		String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,e);
		if(t!=null) return t;
		// C-153 构造调用兜底：callee 携带 resolvedType
		if(e instanceof FunctionCall fc&&fc.callee instanceof Identifier id&&id.resolvedType!=null){
			String rt=typeNameOfDecl(id.resolvedType);
			// ★ 函数指针变量调用 `c()`：callee 是 VariableSymbol，其 resolvedType 是函数指针
			//   别名（CallableWithResult=()->long），resolvedType.funcType 常为 null（别名未展开），
			//   旧兜底把函数指针类型本身当调用结果 → ARC 把 `c()` 当引用 birth-owned 提取成
			//   `__arc_t_N: CallableWithResult` → 重载解析失败。函数指针调用结果类型无法从
			//   别名可靠推断，返回 null 让调用点按实参原样求值（不提取临时量）。
			if(id.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.VariableSymbol){
				yzrilyzr.niuuu.symbol.TypeSymbol ts=st.getType(rt);
				if(ts==null) ts=st.getTypeAcrossSources(rt);
				if(ts!=null&&ts.aliasTarget!=null) return null;   // 函数指针 alias 变量
			}
			return rt;
		}
		return null;
	}
	private String slotTypeOf(ASTNode left){
		if(left instanceof Identifier id){
			Symbol sym=id.resolvedSymbol;
			if(sym instanceof VariableSymbol vs){
				// ★ ScopeBuilder 建局部符号时 typeName 一律先填 "auto"（S2 只对
				//   **无类型** `var x = ...` 回填）；显式类型 `var n: Node = ...`
				//   的符号 typeName 永远是 "auto" 残留 → refSlot 判否 → 杀旧分支
				//   整体跳过 → `n = null` 不 release 旧值 → WeakRef.alive() 为 true
				//   （实测 LinkedListTest）。这里从声明节点取显式类型兜底。
				if(vs.typeName!=null&&!"auto".equals(vs.typeName)) return vs.typeName;
				if(vs.declaration instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator vd&&vd.type!=null) return typeNameOfDecl(vd.type);
				return typeNameOfExpr(left);
			}
			if(sym instanceof FieldSymbol fs) return fs.typeName;
			return typeNameOfExpr(left);
		}
		if(left instanceof MemberAccessExpr ma){
			if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol fs){
				return fs.typeName;
			}
			return typeNameOfExpr(left);
		}
		if(left instanceof SubscriptExpr se){
			// 通用路径：下标的元素类型就是被下标类型的元素类型（T[]→T），
			// 或从 operator[] 返回类型取。不再按 "Array<...>" 硬编码判断。
			String at=typeNameOfExpr(se.array);
			if(at!=null&&at.endsWith("[]")) return at.substring(0,at.length()-2);
			// 类/泛型容器下标：`elements[count]` 的槽类型应来自 operator[] 的
			// 单态化返回类型（T& → 元素类型），不能用字典数组名猜。S2 的类型名
			// 是 `SharedArray<String>`，这里按真实 operator[] 符号代入实参。
			if(at!=null&&st!=null){
				String et=elementTypeFromOperator(at);
				if(et!=null) return et;
			}
			// class 的 T* 是句柄指针（shared_ptr<T>*）：arr[i] 解引用为引用类型 T，
			// 赋值按 shared_ptr::operator= 走 retain 新值 + release 旧值。
			// 值类型裸指针（int*/byte*）解引用得基本值，不参与 ARC → isRefType 判否返回 null。
			if(at!=null&&at.endsWith("*")){
				String elem=at.substring(0,at.length()-1);
				if(isRefType(elem)) return elem;
			}
			return null;
		}
		// 解引用 `*p`（arr[i]=v 已降级成 *arr.operator[](i)=v）：取操作数的元素类型。
		// 通用路径：operator[] 是一个普通方法，其返回类型 T& 才是权威来源——
		// 不再从 receiver 的 "Array<...>"/字典数组名硬取元素（那既硬编码又不通用）。
		if(left instanceof UnaryExpr ue&&"*".equals(ue.op)){
			String et=typeNameOfExpr(ue.operand);
			if(et!=null&&!isKnownTypeName(et)) et=null;
			if(et==null&&ue.operand instanceof FunctionCall){
				// 从 operator[] 方法符号的返回类型取（如 int& → int）
				et=callReturnTypeOf(ue.operand);
			}
			if(et!=null){
				if(et.endsWith("&")) return et.substring(0,et.length()-1);
				if(et.endsWith("*")) return et.substring(0,et.length()-1);
				return et;
			}
			return null;
		}
		return typeNameOfExpr(left);
	}
	/**
	 * 从接收者类型的 `operator[]` 单态化返回类型推元素类型（不依赖 std 字典）
	 */
	private String elementTypeFromOperator(String arrayType){
		String base=yzrilyzr.mala.CodeUtil.stripGenerics(arrayType);
		TypeSymbol ts=st.getType(base);
		if(ts==null) ts=st.lookupTypeModuleUnique(base);
		if(ts==null) return null;
		FunctionSymbol op=null;
		for(FunctionSymbol m: ts.methods.values()){
			if(m!=null&&"operator[]".equals(m.originalName)){
				op=m;
				break;
			}
		}
		if(op==null||op.returnType==null||"void".equals(yzrilyzr.mala.CodeUtil.normalizeTypeName(op.returnType))) return null;
		String rt=op.returnType;
		Map<String,String> subst=new java.util.LinkedHashMap<>();
		int lt=arrayType.indexOf('<'), gt=arrayType.lastIndexOf('>');
		if(lt>0&&gt>lt){
			List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(arrayType.substring(lt+1,gt));
			int i=0;
			for(String p: ts.templateParams) if(i<args.size()) subst.put(p,args.get(i++));
		}
		if(!subst.isEmpty()) rt=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(rt,subst);
		while(rt.endsWith("&")) rt=rt.substring(0,rt.length()-1).trim();
		return rt.isEmpty()?null:rt;
	}
	private boolean isAliasSlot(ASTNode left){
		String t=slotTypeOf(left);
		return t!=null&&t.endsWith("&");
	}
	private TypeInfo typeInfoOf(String tn){
		TypeInfo ti=new TypeInfo(new Identifier(stripGenericBase(tn)));
		if(tn!=null&&tn.endsWith("[]")) ti.isArr=true;
		assert tn!=null;
		int lt=tn.indexOf('<');
		if(lt>0&&tn.endsWith(">")){
			String inner=tn.substring(lt+1,tn.length()-1);
			for(String part: inner.split(",")){
				ti.templateTypeName.add(new TypeInfo(new Identifier(part.trim())));
			}
		}
		return ti;
	}
	private String stripGenericBase(String tn){
		if(tn==null) return st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		int lt=tn.indexOf('<');
		if(lt>0) return tn.substring(0,lt);
		if(tn.endsWith("[]")) return tn.substring(0,tn.length()-2);
		return tn;
	}
	// ============================================================
	// AST 构造辅助
	// ============================================================
	private Identifier ident(String name){
		return new Identifier(name);
	}
	private boolean isGlobalLhs(ASTNode left){
		if(!(left instanceof Identifier id)) return false;
		if(id.resolvedSymbol instanceof VariableSymbol v){
			if(v.originalName!=null||v.name!=null&&v.name.startsWith("g_v_")) return true;
		}
		// C-182：禁止 catch(Throwable) 吞异常 —— 以前符号表查询抛任何异常都被
		// 当成"非全局左值"，导致该杀旧的引用不 release（静默泄露）。
		if(!st.findVariablesByOriginalName(id.value).isEmpty()) return true;
		if(st.getGlobal("g_v_"+st.currentSource+"_"+id.value)!=null) return true;
		if(st.getGlobal("g_v__"+id.value)!=null) return true;
		return st.getGlobal(id.value)!=null;
	}
	private ASTNode retainStmt(ASTNode expr){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier(RETAIN);
		fc.args=new ArgumentList();
		fc.args.args=new ArrayList<>();
		fc.args.args.add(expr);
		return fc;
	}
	private ASTNode releaseStmt(ASTNode expr){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier(RELEASE);
		fc.args=new ArgumentList();
		fc.args.args=new ArrayList<>();
		fc.args.args.add(expr);
		return fc;
	}
	/**
	 * 统一生命周期析构回调：按槽类型分派，所有退出点（块尾 / return / break /
	 * continue / throw / 异常展开）都走这里，杜绝「按类型分别处理导致遗漏」。
	 * <ul>
	 *   <li>{@code ref}    → release + 置 null（retain/release 计数归零析构）；</li>
	 *   <li>{@code struct} → __niuuu_destroy_struct(slot, T)：调 &lt;destroy&gt; + 递归释放引用字段；</li>
	 *   <li>{@code value}  → 值类型无操作（显式登记只为统一，不产生指令）。</li>
	 * </ul>
	 */
	private List<ASTNode> destroySlot(RefLocal r){
		ArrayList<ASTNode> out=new ArrayList<>();
		if(r==null) return out;
		if("ref".equals(r.kind)) out.addAll(releasePair(ident(r.name)));
		else if("struct".equals(r.kind)){
			FunctionCall fc=new FunctionCall();
			fc.callee=new Identifier("__niuuu_destroy_struct");
			fc.args=new ArgumentList();
			fc.args.args=new ArrayList<>();
			fc.args.args.add(ident(r.name));
			fc.args.args.add(new StringLiteral(r.type));
			out.add(fc);
		}
		// "value"：无操作
		return out;
	}
	/**
	 * release 一个表达式；命名槽（Identifier）随后置 null —— 槽失效后，
	 * 异常路径的重复释放（try cleanup / trap 展开）变成空操作。
	 */
	private List<ASTNode> releasePair(ASTNode e){
		ArrayList<ASTNode> out=new ArrayList<>();
		out.add(releaseStmt(e));
		if(e instanceof Identifier id&&id.value!=null){
			BinaryExpr na=new BinaryExpr(ident(id.value),"=",new NullValue());
			na.setSourceIndex(id.srcToken);
			out.add(na);
		}
		return out;
	}
	/**
	 * 语句尾逆序释放出生临时量（tmpRel 里是 Identifier 节点）。
	 */
	private List<ASTNode> releaseTemps(List<ASTNode> tmpRel){
		ArrayList<ASTNode> out=new ArrayList<>();
		for(int i=tmpRel.size()-1;i>=0;i--) out.addAll(releasePair(tmpRel.get(i)));
		return out;
	}
	private List<ASTNode> releaseAllLayers(){
		return releaseAllLayers(null);
	}
	/**
	 * 当前是否存在活动引用槽（值/void return 只在有槽需要清时才插隐藏中转）。
	 */
	private boolean hasActiveRef(){
		for(List<RefLocal> layer: scopes){
			for(RefLocal r: layer) if("ref".equals(r.kind)) return true;
		}
		return false;
	}
	/**
	 * 作用域层里是否有需要退出析构的 struct（含闭包 box 的 clotmp）。
	 * 值/void 返回时若只查 hasActiveRef() 会漏掉 struct 局部：块尾的
	 * __niuuu_destroy_struct 留在 return 之后成死代码（实测 __Closure_make 返回
	 * 闭包 struct 时捕获字段的 retain 永不 release → 每次闭包泄漏一份引用对象）。
	 */
	private boolean hasActiveStruct(){
		for(List<RefLocal> layer: scopes){
			for(RefLocal r: layer) if(!"ref".equals(r.kind)) return true;
		}
		return false;
	}
	/**
	 * 释放全部活动作用域层；{@code exclude} 非 null 时跳过该名字的局部
	 * （return/throw 把该局部的自有 +1 转交出去，不能再释放）。
	 */
	private List<ASTNode> releaseAllLayers(String exclude){
		ArrayList<ASTNode> out=new ArrayList<>();
		for(int li=scopes.size()-1;li>=0;li--){
			List<RefLocal> layer=scopes.get(li);
			for(int i=layer.size()-1;i>=0;i--){
				RefLocal r=layer.get(i);
				if(exclude!=null&&exclude.equals(r.name)) continue;
				out.addAll(destroySlot(r));
			}
		}
		return out;
	}
	/**
	 * 作用域层里的一条登记项（统一回调队列：引用 / struct / 栈数组）。
	 */
	private static final class RefLocal{
		final String name;
		final String type;
		final String kind;   // "ref" | "struct"
		RefLocal(String name,String type,String kind){
			this.name=name;
			this.type=type;
			this.kind=kind;
		}
	}
}


