package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ToSourceConfig;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * C-153：new/delete 的**纯编译期分配器选择 + 构造去糖**（AST Lowering）。
 *
 * <p>本 pass 先把"用哪个分配器"和"对象头/清零/构造调用"查好并挂到 AST 节点上：
 * <ul>
 *   <li>{@code new T(...)} → 沿 T 的继承链找 {@code static fn operator_new}，
 *       默认落 {@code Object.operator_new}；</li>
 *   <li>{@code newraw T[n]} / 数组 new → {@code operator_new_array}；</li>
 *   <li>{@code delete p} → {@code operator_delete}（默认 {@code Object.operator_delete}）。</li>
 * </ul>
 * 然后把 {@code EXPR_NEW} 改写成普通 {@code FUNC_CALL}（类型名构造表达式），
 * 分配器、对象头、清零和构造调用都挂在这个普通调用节点上。IR 之后只看到
 * 普通的 {@code FUNC_CALL} / 内存读写 / 条件跳转，不再认识 {@code EXPR_NEW}。
 */
public final class NiuUuASTAllocatorLowering{
	public static final String OP_NEW="operator_new";
	public static final String OP_NEW_ARRAY="operator_new_array";
	public static final String OP_DELETE="operator_delete";
	public static final String OP_DELETE_ARRAY="operator_delete_array";
	private static final Set<String> SKIP_FIELDS=Set.of(
			"parent","scope","srcToken","comments","modifierFlags","resolvedSymbol","resolvedType",
			"allocatorSymbol","deallocatorSymbol","classMetaSymbol","initNodes","ptrLocal",
			"c153ConstructorCall","c153DeallocatorCall","rawObjectNew","rawNew","rawLength","rawElemWidth");
	private static int ptrCounter=0;
	private NiuUuASTAllocatorLowering(){}
	public static void lower(StdTranslateDict dict,ArrayList<? extends ASTNode> roots,NiuUuSymbolTable symbolTable,Logger logger){
		if(symbolTable==null||roots==null) return;
		int[] count={0};
		int[] rewritten={0};
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		@SuppressWarnings("unchecked")
		ArrayList<ASTNode> raw=(ArrayList<ASTNode>)roots;
		// 非 public 类型按「名字@源文件」登记；S6.3 不在 IR 的 root 上下文里，
		// 必须逐 root 切 currentSource，否则私有类（TreeNode 等）查不到 TypeSymbol，
		// 对象头虽写得出，字段清零 / 构造器选择却被跳过 → C++ VM 读到 0xcc 指针。
		String savedSource=symbolTable.currentSource;
		try{
			for(int i=0;i<raw.size();i++){
				ASTNode root=raw.get(i);
				if(root instanceof yzrilyzr.niuuu.parser.NiuUuASTRoot ar&&ar.sourceName!=null){
					symbolTable.currentSource=ar.sourceName;
				}
				walk(dict,root,seen,symbolTable,count);
				ASTNode rep=rewrite(dict,root,symbolTable,rewritten);
				if(rep!=null&&rep!=root) raw.set(i,rep);
			}
		}finally{
			symbolTable.currentSource=savedSource;
		}
		if(logger!=null&&(count[0]>0||rewritten[0]>0))
			logger.i("AST Lowering","分配器选择 "+count[0]+" 处，构造去糖 "+rewritten[0]+" 处");
	}
	/**
	 * IR 阶段才实例化的模板体补跑同一 pass（幂等：已有 symbol 的节点跳过）。
	 */
	public static void lowerLate(StdTranslateDict dict,ASTNode root,NiuUuSymbolTable symbolTable){
		if(root==null||symbolTable==null) return;
		int[] count={0};
		walk(dict,root,new IdentityHashMap<>(),symbolTable,count);
		rewrite(dict,root,symbolTable,new int[1]);
	}
	/**
	 * 补齐 C-153 构造调用的初始化序列（对象头 / 字段清零 / 构造调用）。
	 *
	 * <p>背景：模板实例（如 {@code Array<bool>} / {@code Array<int64>}）在 S3
	 * 的 {@code instantiateTemplatesInBodies} 阶段才 materialize。若某个源文件
	 * 从未以具体实参写过这个实例（只在模板体里以 {@code Array<T>} 出现），
	 * 主 AST lowering 时 {@code st.getType("Array<bool>")} 还查不到 → 只生成
	 * 3 节点对象头（漏掉字段清零与构造器），IR 侧表现就是 {@code a.length=0}。
	 *
	 * <p>调用时机：IR 在真正发射该构造前已经 {@code ensureTemplateTypeInstance}，
	 * 此刻 TypeSymbol 齐备。这里仍然只做**纯 AST 变换**（重建普通 FUNC_CALL 树），
	 * IR 拿到的还是普通节点，不引入任何构造/ARC 黑盒概念。
	 */
	public static void ensureConstructInit(StdTranslateDict dict,FunctionCall fc,NiuUuSymbolTable st){
		if(fc==null||!fc.c153ConstructorCall||st==null) return;
		String tn=typeNameFullOfCall(dict,fc);
		if(tn==null) return;
		TypeSymbol ts=st.getType(tn);
		if(ts==null) return;
		// 已有完整的 initNodes（≥4：对象头3 + 字段清零/构造）就不重建，保持幂等。
		if(fc.initNodes!=null&&fc.initNodes.size()>=4&&fc.ptrLocal!=null) return;
		String[] ptr=new String[1];
		fc.initNodes=buildInit(fc.args,ts,classSize(ts),ptr);
		fc.ptrLocal=ptr[0];
	}
	private static String typeNameFullOfCall(StdTranslateDict dict,FunctionCall fc){
		if(fc==null||!(fc.callee instanceof Identifier id)||id.value==null) return null;
		if(fc.templateTypeName.isEmpty()) return id.value;
		TypeInfo ti=new TypeInfo(new Identifier(id.value));
		ti.templateTypeName.addAll(fc.templateTypeName);
		return typeNameFull(dict,ti);
	}
	/**
	 * 生成 `new T(args)` 的初始化序列（普通 AST 语句）：
	 * <pre>
	 *   *(cast&lt;int64*&gt;(p)) = 1                 // strong_ref
	 *   *(cast&lt;int64*&gt;(p) + 1) = 0               // weak_ref
	 *   *(cast&lt;byte**&gt;(p) + 2) = ClassMeta         // class_meta_ptr
	 *   *(cast&lt;int64*&gt;(p) + 3) = 0 ...            // 逐 8 字节清字段
	 *   T_constructor(p, args...)                   // 构造调用
	 * </pre>
	 * p 是 IR 在发射 operator_new 结果后绑定的局部槽（见 ptrLocal）。
	 */
	private static ArrayList<ASTNode> buildInit(ArgumentList args,TypeSymbol ts,int size,
												String[] ptrOut){
		ArrayList<ASTNode> out=new ArrayList<>();
		String ptr="__newptr$"+(ptrCounter++);
		ptrOut[0]=ptr;
		Identifier p=new Identifier(ptr);
		// 对象头：strong=1、weak=0、ClassMeta（byte** +2 = +16 字节）。
		// 地址一律先按 byte* 加字节偏移，再 cast 回 int64* 解引用：这样 IR 只看到
		// 常量加法 + 8 字节存储，不会把偏移再按 int64 宽度放大一轮。
		out.add(derefStoreAtByte(p,0,num(1)));
		out.add(derefStoreAtByte(p,8,num(0)));
		// 占位符：具体 ClassMeta 符号由 IR 的 classMetaRefForObject 按 new 类型算出
		// （跨模块 import / COMDAT 判定必须走那条路径）。
		out.add(derefStoreAtByte(p,16,new Identifier("__c153$classmeta")));
		// 字段清零：从 +24 起（对象头 24 字节），避免释放旧字段时读到 0xcc 毒值。
		for(int off=24;off+8<=size;off+=8){
			out.add(derefStoreAtByte(p,off,num(0)));
		}
		// 构造调用：AST 里是普通 FUNC_CALL（callee = 构造器 mangled name，首参 this）
		FunctionSymbol ctor=findCtor(ts,args!=null?args.args.size():0);
		if(ctor!=null){
			// 专用前缀：IR 见到它直接按 resolvedSymbol 发 CALL，不走通用重载解析
			// （构造器 mangled name 与 originalName 不一致，按名字查表必然落空）。
			FunctionCall fc=call("__c153$ctor");
			((Identifier)fc.callee).resolvedSymbol=ctor;
			fc.args.args.add(p);
			if(args!=null&&args.args!=null) fc.args.args.addAll(args.args);
			out.add(fc);
		}
		return out;
	}
	/**
	 * 与 IRGenerator.computeObjectSize 同算法的纯符号表版本（供 AST 阶段算清零范围）。
	 */
	private static int classSize(TypeSymbol ts){
		if(ts==null) return 24;
		int header=ts.typeLayout!=null&&ts.typeLayout.headerSize>0?ts.typeLayout.headerSize:24;
		int layout=ts.typeLayout!=null?ts.typeLayout.size:0;
		if(layout>header) return layout;
		if(ts.size>header) return ts.size;
		// AST lowering 早于部分类型的完整布局落盘；自引用字段（class Node{Node next;}）
		// 的 typeLayout 可能只有对象头。按实例字段数兜底，确保字段清零一定覆盖到
		// 构造体之前 —— 漏清会让未出现在初始化列表里的引用字段保留 0xcc 毒值。
		int fields=0;
		for(FieldSymbol f: ts.fields.values()){
			if(f!=null&&!f.isStatic) fields++;
		}
		return header+fields*8;
	}
	/**
	 * 与 IRGenerator.resolveInstanceTypeName 同算法：带完整模板实参的实例名。
	 */
	private static String typeNameFull(StdTranslateDict dict,TypeInfo ti){
		if(ti==null||ti.name==null||ti.name.value==null) return null;
		String base=ti.name.value;
		if(ti.templateTypeName==null||ti.templateTypeName.isEmpty()) return base;
		StringBuilder sb=new StringBuilder(base).append("<");
		for(int i=0;i<ti.templateTypeName.size();i++){
			if(i>0) sb.append(",");
			sb.append(CodeUtil.typeNameOf(dict,ti.templateTypeName.get(i)));
		}
		return sb.append(">").toString();
	}
	/**
	 * (cast<int64*>(cast<byte*>(p)+byteOffset)) = val
	 */
	private static BinaryExpr derefStoreAtByte(ASTNode p,int byteOffset,ASTNode val){
		ASTNode byteAddr=byteOffset==0?castPtr("byte",p,1)
				:binary(castPtr("byte",p,1),"+",num(byteOffset));
		return derefStore(castPtr("int64",byteAddr,1),val);
	}
	private static NumberLiteral num(int v){
		return new NumberLiteral(Integer.toString(v));
	}
	private static FunctionSymbol findCtor(TypeSymbol ts,int argc){
		if(ts==null) return null;
		FunctionSymbol fallback=null;
		for(FunctionSymbol f: ts.methods.values()){
			if(!"<init>".equals(f.originalName)) continue;
			if(f.params.size()==argc) return f;
			if(fallback==null) fallback=f;
		}
		return fallback;
	}
	private static FunctionCall call(String name,ASTNode... args){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier(name);
		fc.args=new ArgumentList();
		fc.args.args.addAll(Arrays.asList(args));
		return fc;
	}
	private static StaticCast castPtr(String base,ASTNode expr,int depth){
		TypeInfo ti=new TypeInfo(new Identifier(base));
		ti.ptrDepth=depth;
		StaticCast sc=new StaticCast();
		sc.type=ti;
		sc.expr=expr;
		return sc;
	}
	private static BinaryExpr binary(ASTNode l,String op,ASTNode r){
		return new BinaryExpr(l,op,r);
	}
	private static BinaryExpr derefStore(ASTNode addr,ASTNode val){
		return new BinaryExpr(new UnaryExpr("*",addr,true),"=",val);
	}
	private static void walk(StdTranslateDict dict,ASTNode node,IdentityHashMap<ASTNode,Boolean> seen,
							 NiuUuSymbolTable st,int[] count){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		// 跨文件顶层语句被收进同一个 _module_load_：root 只有"宿主文件"名，
		// 真正的源文件在每个 CodeBlock.sourceName 上（IR 的 BLOCK 分支也这么切）。
		// 不在这里切源，私有类（TreeNode 等按 名字@文件 登记）查不到 TypeSymbol，
		// 对象头能写但字段清零/构造器选择会被跳过 —— C++ VM 随后崩在读取字段。
		if(node instanceof CodeBlock cb&&cb.sourceName!=null){
			String saved=st.currentSource;
			st.currentSource=cb.sourceName;
			try{walkChildren(dict,node,seen,st,count);}finally{st.currentSource=saved;}
			return;
		}
		walkChildren(dict,node,seen,st,count);
	}
	private static void walkChildren(StdTranslateDict dict,ASTNode node,IdentityHashMap<ASTNode,Boolean> seen,
									 NiuUuSymbolTable st,int[] count){
		lowerNode(dict,node,st,count);
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				if(SKIP_FIELDS.contains(f.getName())) continue;
				try{
					f.setAccessible(true);
					Object value=f.get(node);
					if(value instanceof ASTNode child){
						walk(dict,child,seen,st,count);
					}
					else if(value instanceof List<?> list){
						@SuppressWarnings("unchecked")
						List<Object> raw=(List<Object>)list;
						for(Object o: raw) if(o instanceof ASTNode child) walk(dict,child,seen,st,count);
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("分配器 AST lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	/**
	 * 把 {@code EXPR_NEW} 换成普通构造 {@code FUNC_CALL}；其它节点递归改写子节点。
	 * 共享在 initNodes 里的实参不经这里（IR 用原 NewExpr.args 求值），避免重复替换。
	 */
	private static ASTNode rewrite(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st,int[] count){
		if(node==null) return null;
		if(node instanceof NewExpr ne){
			if(ne.args!=null) rewriteList(dict,ne.args.args,st,count);
			boolean raw=ne.isRaw;
			// 数组 raw 走 operator_new_array；标量 raw 走 operator_new + cast<long>
			// （spec: newraw MyClass() 返回对象头位置的 long，不写对象头/不调构造）。
			if(ne.initNodes==null&&!raw) return ne;
			ASTNode rep=raw?toRawAllocCall(ne,st):toConstructCall(ne,st);
			count[0]++;
			return rep;
		}
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);
			c=c.getSuperclass()){
			for(Field f: c.getDeclaredFields()){
				if(Modifier.isStatic(f.getModifiers())||f.isSynthetic()) continue;
				if(SKIP_FIELDS.contains(f.getName())) continue;
				try{
					f.setAccessible(true);
					Object value=f.get(node);
					if(value instanceof ASTNode child){
						ASTNode rep=rewrite(dict,child,st,count);
						if(rep!=child) f.set(node,rep);
					}
					else if(value instanceof List<?> list){
						rewriteList(dict,list,st,count);
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("构造 AST lowering 失败: "+node.getClass().getName(),e);
				}
			}
		}
		return node;
	}
	@SuppressWarnings("unchecked")
	private static void rewriteList(StdTranslateDict dict,List<?> list,NiuUuSymbolTable st,int[] count){
		List<Object> raw=(List<Object>)list;
		for(int i=0;i<raw.size();i++){
			Object o=raw.get(i);
			if(o instanceof DeleteStatement ds){
				List<ASTNode> rep=lowerDelete(dict,ds,st,count);
				if(rep!=null&&!rep.isEmpty()){
					raw.remove(i);
					raw.addAll(i,rep);
					for(ASTNode n: rep) n.setParent(ds.parent);
					i+=rep.size()-1;
					continue;
				}
			}
			if(o instanceof ASTNode child){
				ASTNode rep=rewrite(dict,child,st,count);
				if(rep!=child) raw.set(i,rep);
			}
		}
	}
	/**
	 * delete / delete[] → 普通语句序列：
	 * <pre>
	 *   var __delN: T* = expr;
	 *   if(__delN != null){ operator_delete(cast&lt;byte*&gt;(__delN)); }
	 *   expr = null;   // 仅左值原始指针
	 * </pre>
	 * 保留旧 IR 的 null 守卫与置空语义，但 IR 不再认识 DELETE_STMT。
	 */
	private static List<ASTNode> lowerDelete(StdTranslateDict dict,DeleteStatement ds,NiuUuSymbolTable st,int[] count){
		if(ds.expr==null) return null;
		List<ASTNode> out=new ArrayList<>();
		String et=inferTypeName(dict,ds.expr,st);
		// primitive 原始指针（int*/byte* 等）的 delete：这类指针由 newraw 经
		// operator_new_array 分配（返回 ptr+8、length 写在头部）。若用
		// Object.operator_delete（直接 free ptr）会 free 错位置 → 泄漏 + 堆损坏。
		// 按数组释放处理（operator_delete_array 内部 arrPtr-8 配对）。
		String etBase=et!=null&&et.endsWith("*")?et.substring(0,et.length()-1).trim():null;
		String etNorm=etBase!=null?yzrilyzr.mala.CodeUtil.normalizeTypeName(etBase):null;
		boolean primitiveDelete=!ds.isArray&&etNorm!=null
								&&yzrilyzr.mala.CodeUtil.isPrimitiveType(etNorm);
		if((ds.isArray||primitiveDelete)&&et!=null&&et.endsWith("*")){
			String tn=et.substring(0,et.length()-1).trim();
			FunctionCall call=new FunctionCall();
			// 优先用元素类型（或其接口/Object）上**自定义的** operator_delete_array
			// （如自定义 std 的 MyCustomObject<T>.operator_delete_array，非顶层泛型函数）；
			// 找不到再用 std 默认的顶层泛型 operator_delete_array<T>。
			FunctionSymbol custom=findOperator(st,tn,OP_DELETE_ARRAY);
			// 自定义 std 下分配器定义在 Object 接口（字典重命名为 MyCustomObject），
			// 不在元素类型本身：沿 stdName(Object) 再查一次。
			if(custom==null) custom=findOperator(st,
												 st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),OP_DELETE_ARRAY);
			if(custom!=null&&custom.templateParams.isEmpty()){
				// 自定义分配器（类模板成员）：走 c153DeallocatorCall，让 IR 按
				// resolvedSymbol 直接静态调用（mangle 名与源码名不同）。
				Identifier cid=new Identifier(custom.originalName!=null?custom.originalName:custom.name);
				cid.resolvedSymbol=custom;
				call.callee=cid;
				call.c153DeallocatorCall=true;
			}
			else{
				// 顶层泛型分配器存在才降级成函数调用；旧 std 没有则回退 IR 兜底释放。
				boolean hasTpl=false;
				for(FunctionSymbol f: st.findFunctionsByOriginalName("operator_delete_array")){
					if(f!=null&&f.ownerType==null&&!f.templateParams.isEmpty()){
						hasTpl=true;
						break;
					}
				}
				if(!hasTpl){
					// 规范 fail-closed：没有实现数组释放器就不能用 delete[]。
					SemanticUtil.error("使用 delete[] 需要数组释放器：未找到 operator_delete_array<T>(arrPtr)"
									   +"（请实现数组释放器，或改用带释放器的标准库）",ds);
				}
				else{
					call.callee=new Identifier("operator_delete_array");
					call.templateTypeName.add(new TypeInfo(new Identifier(tn)));
				}
			}
			call.args=new ArgumentList();
			call.args.args.add(ds.expr);
			call.setSourceIndex(ds.srcToken);
			call.setParent(ds.parent);
			out.add(call);
			// delete 后指针置空
			BinaryExpr store=new BinaryExpr(ds.expr,"=",new NullValue());
			store.setSourceIndex(ds.srcToken);
			out.add(store);
			count[0]++;
			return out;
		}
		FunctionSymbol dealloc=ds.deallocatorSymbol instanceof FunctionSymbol f?f:null;
		// 与 new 对称：没有可解析的用户 operator_delete 时让 IR 发射基础内存释放，
		// 不能因为自定义 Object 遮蔽标准库就把 DELETE_STMT 留在 IR。
		String dname=dealloc==null?"__c153$free"
				:(dealloc.originalName!=null&&!dealloc.originalName.isEmpty()
				?dealloc.originalName:dealloc.name);
		Identifier callee=ident(dname);
		callee.resolvedSymbol=dealloc;
		FunctionCall call=new FunctionCall();
		call.setSourceIndex(ds.srcToken);
		call.callee=callee;
		call.args=new ArgumentList();
		call.args.args.add(ds.expr);
		call.c153DeallocatorCall=true;
		call.setParent(ds.parent);
		out.add(call);
		// 规范：delete 后指针置空（只对能确定是原始指针的左值回写）
		if(et!=null&&et.endsWith("*")){
			BinaryExpr store=new BinaryExpr(ds.expr,"=",new NullValue());
			store.setSourceIndex(ds.srcToken);
			out.add(store);
		}
		count[0]++;
		return out;
	}
	private static Identifier ident(String name){
		return new Identifier(name);
	}
	/**
	 * 取 newraw T[n] 的元素类型 T（去掉数组外衣，保留模板实参）。
	 */
	private static TypeInfo elemTypeInfoOf(TypeInfo arrType){
		if(arrType==null) return null;
		TypeInfo elem=new TypeInfo(arrType.name);
		elem.templateTypeName.addAll(arrType.templateTypeName);
		return elem;
	}
	/**
	 * 规范「自定义内存分配器」：newraw T[n] 降级为顶层泛型函数调用
	 * {@code operator_new_array<T>(__niuuu_sizeof(T) * n, n)}。
	 * 手工构造 FunctionCall（callee=Identifier + 显式模板实参），绕开 S1 把
	 * `operator_new_array<int>` 误判成类型构造调用的问题。
	 */
	private static FunctionCall arrayAllocCall(NewExpr ne,NiuUuSymbolTable st){
		TypeInfo elem=elemTypeInfoOf(ne.type);
		// 用预计算的元素宽度数字字面量，而不是 __niuuu_sizeof(T) 调用：后者是
		// IR_EMIT 内建，AST 单态化 clone 重跑 S2 时 inferExprType 推不出类型
		// （resolvedSymbol 丢失）→ size 实参类型 null → 重载匹配失败。
		// 数字字面量让 size = <width> * n 的类型推断明确（int32）。
		NumberLiteral width=new NumberLiteral(Integer.toString(rawElemWidth(st,ne.type)));
		ASTNode len=ne.type.arrLen!=null?ne.type.arrLen:new NumberLiteral("0");
		BinaryExpr sizeExpr=new BinaryExpr(width,"*",len);
		FunctionCall call=new FunctionCall();
		// 优先用元素类型（或其接口/Object）上自定义的 operator_new_array
		// （如自定义 std 的 MyCustomObject<T>.operator_new_array，非顶层泛型函数）。
		String elemName=elem!=null&&elem.name!=null?elem.name.value:null;
		FunctionSymbol custom=findOperator(st,elemName,OP_NEW_ARRAY);
		if(custom==null) custom=findOperator(st,
											 st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),OP_NEW_ARRAY);
		if(custom!=null&&custom.templateParams.isEmpty()){
			Identifier cid=new Identifier(custom.originalName!=null?custom.originalName:custom.name);
			cid.resolvedSymbol=custom;
			call.callee=cid;
		}
		else{
			// 顶层泛型分配器（std 默认）存在才降级成函数调用；没有分配器的旧 std
			// （如自带 std 的 SingleStd）回退 IR 基础分配（保留 rawArrayNew 形态）。
			boolean hasTpl=false;
			for(FunctionSymbol f: st.findFunctionsByOriginalName("operator_new_array")){
				if(f!=null&&f.ownerType==null&&!f.templateParams.isEmpty()){
					hasTpl=true;
					break;
				}
			}
			if(!hasTpl){
				// 规范 fail-closed：没有实现数组分配器就不能用 newraw。
				SemanticUtil.error("使用 newraw 需要数组分配器：未找到 operator_new_array<T>(size, length)"
								   +"（请实现数组分配器，或改用带分配器的标准库）",ne);
			}
			call.callee=new Identifier("operator_new_array");
			call.templateTypeName.add(elem);
		}
		call.args=new ArgumentList();
		call.args.args.add(sizeExpr);
		call.args.args.add(len);
		call.setSourceIndex(ne.srcToken);
		call.setParent(ne.parent);
		return call;
	}
	private static FunctionCall toConstructCall(NewExpr ne,NiuUuSymbolTable st){
		if(ne.isRaw&&ne.type!=null&&ne.type.isArr){
			return arrayAllocCall(ne,st);   // 有分配器 → 函数调用；否则下方 rawArrayNew 走 IR 兜底
		}
		FunctionCall fc=new FunctionCall();
		fc.setSourceIndex(ne.srcToken);
		String base=ne.type!=null&&ne.type.name!=null?ne.type.name.value:null;
		Identifier callee=new Identifier(base);
		callee.resolvedType=ne.type;
		fc.callee=callee;
		if(ne.type!=null&&ne.type.templateTypeName!=null){
			fc.templateTypeName.addAll(ne.type.templateTypeName);
		}
		fc.args=ne.args!=null?ne.args:new ArgumentList();
		fc.c153ConstructorCall=true;
		fc.allocatorSymbol=ne.allocatorSymbol;
		fc.classMetaSymbol=ne.classMetaSymbol;
		fc.initNodes=ne.initNodes;
		fc.ptrLocal=ne.ptrLocal;
		fc.rawArrayNew=ne.isRaw&&ne.type!=null&&ne.type.isArr;
		fc.rawArrayLength=ne.type!=null?ne.type.arrLen:null;
		fc.rawElemWidth=rawElemWidth(st,ne.type);
		fc.setParent(ne.parent);
		return fc;
	}
	/**
	 * newraw 的公共降级：数组走 operator_new_array，标量走 operator_new + cast<long>。
	 */
	private static ASTNode toRawAllocCall(NewExpr ne,NiuUuSymbolTable st){
		if(ne.type!=null&&ne.type.isArr) return arrayAllocCall(ne,st);
		FunctionCall call=new FunctionCall();
		call.setSourceIndex(ne.srcToken);
		call.setParent(ne.parent);
		Identifier calleeId=new Identifier(ne.type!=null&&ne.type.name!=null?ne.type.name.value:"?");
		calleeId.resolvedType=ne.type;
		call.callee=calleeId;
		if(ne.type!=null) call.templateTypeName.addAll(ne.type.templateTypeName);
		call.args=ne.args!=null?ne.args:new ArgumentList();
		call.c153ConstructorCall=true;
		call.rawObjectNew=true;
		call.allocatorSymbol=ne.allocatorSymbol;
		call.classMetaSymbol="__c153$classmeta";
		call.initNodes=null;
		call.ptrLocal=null;
		return call;
	}
	/**
	 * newraw T[n] 的元素宽度：与 IRGenerator.elemWidth 的基本/struct 兜底一致。
	 */
	private static int rawElemWidth(NiuUuSymbolTable st,TypeInfo ti){
		if(ti==null||ti.name==null) return 8;
		String n=CodeUtil.normalizeTypeName(ti.name.value);
		return switch(n){
			case "int8","uint8","bool","byte" -> 1;
			case "int16","uint16","char" -> 2;
			case "int32","uint32","float32" -> 4;
			default -> {
				TypeSymbol ts=st.getType(n);
				yield ts!=null&&ts.size>0?ts.size:8;
			}
		};
	}
	private static void lowerNode(StdTranslateDict dict,ASTNode node,NiuUuSymbolTable st,int[] count){
		// 默认实参源码形态参与函数 mangling；在改写前快照一份，IR 重算符号不变。
		if(node instanceof Parameter p&&p.defVal!=null
		   &&(p.defValSourceForMangle==null||p.defValSourceForMangle.isEmpty())){
			p.defValSourceForMangle=p.defVal.toSource(new ToSourceConfig(),0);
		}
		if(node instanceof NewExpr ne){
			String tn=typeNameFull(dict,ne.type);
			// raw 只表示「不跑构造/对象头初始化」；数组与否看类型本身。
			// 否则 `newraw MyClass()` 会被误选 operator_new_array。
			boolean arr=ne.type!=null&&ne.type.isArr;
			String op=arr?OP_NEW_ARRAY:OP_NEW;
			if(ne.allocatorSymbol==null&&!arr){
				FunctionSymbol f=findOperator(st,tn,op);
				// 沿继承链找不到时落 Object（字典 interface.object.name）默认分配器。
				if(f==null) f=findOperator(st,st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),op);
				if(f!=null){
					ne.allocatorSymbol=f;
					count[0]++;
				}
				else{
					// 规范 fail-closed：class 对象的 new 需要 operator_new 分配器
					// （定义在 interface.object.name 指定的 Object 接口里）。找不到
					// 必须报错，不能用 IR 基础分配静默兜底。
					TypeSymbol ts=tn!=null?st.getType(tn):null;
					if(ts!=null&&!ts.isStruct&&!ts.isEnum&&!ts.isInterface){
						SemanticUtil.error("创建对象需要分配器：未找到 operator_new(size)"
										   +"（请在 "+st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME)
										   +" 中定义 operator_new）",ne);
					}
				}
			}
			if(ne.allocatorSymbol==null&&arr){
				FunctionSymbol f=findOperator(st,tn,op);
				if(f==null) f=findOperator(st,st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),op);
				if(f!=null){
					ne.allocatorSymbol=f;
					count[0]++;
				}
			}
			// 对象头 ClassMeta 符号：与 IR classMetaRefForObject 同一算法，
			// 但纯属符号表计算，可以放在 AST lowering（IR 不再需要认识对象头）。
			if(ne.classMetaSymbol==null&&tn!=null&&!arr&&!ne.isRaw){
				setClassMeta(v->ne.classMetaSymbol=v,st,tn);
				// 外部类型查不到 TypeSymbol 时也给占位符：IR 的 __c153$classmeta
				// 仍按当前 new 类型解析真实 ClassMeta。
				if(ne.classMetaSymbol==null) ne.classMetaSymbol="__c153$classmeta";
			}
			// C-153：对象头 / 字段清零 / 构造调用全部在这里生成普通 AST 节点。
			// operator_new 只负责拿裸内存，IR 只按顺序发射这些节点。
			if(ne.initNodes==null&&tn!=null&&!arr&&!ne.isRaw){
				TypeSymbol ts=st.getType(tn);
				String[] ptr=new String[1];
				ne.initNodes=buildInit(ne.args,ts,classSize(ts),ptr);
				ne.ptrLocal=ptr[0];
			}
		}
		else if(node instanceof FunctionCall fc&&isConstructCallee(dict,fc,st)){
			// 源码里的 `T(args)` 与 `new T(args)` 走完全相同的 C-153 路径，IR 不再
			// 保留第二套「直接 IRAlloc + 写对象头」的构造实现。
			String tn=typeNameFullOfCall(dict,fc);
			TypeSymbol ts=st.getType(tn);
			if(ts==null) return;
			if(fc.allocatorSymbol==null){
				FunctionSymbol f=findOperator(st,tn,OP_NEW);
				if(f!=null){
					fc.allocatorSymbol=f;
					count[0]++;
				}
			}
			if(fc.classMetaSymbol==null) setClassMeta(v->fc.classMetaSymbol=v,st,tn);
			if(fc.initNodes==null&&fc.classMetaSymbol!=null){
				String[] ptr=new String[1];
				fc.initNodes=buildInit(fc.args,ts,classSize(ts),ptr);
				fc.ptrLocal=ptr[0];
			}
		}
		else if(node instanceof DeleteStatement ds&&ds.deallocatorSymbol==null){
			String tn=inferTypeName(dict,ds.expr,st);
			// delete 作用在 T* 上；分配器挂在 T 上，先把尾随的 * 剥掉。
			while(tn!=null&&tn.endsWith("*")) tn=tn.substring(0,tn.length()-1).trim();
			String op=ds.isArray?OP_DELETE_ARRAY:OP_DELETE;
			FunctionSymbol f=findOperator(st,tn,op);
			// 原始指针（int*/byte* 等 primitive）的 delete：这类指针由 newraw 经
			// operator_new_array 分配（返回 ptr+8、length 写在头部）。若用
			// Object.operator_delete（直接 free ptr）会 free 错位置 → 泄漏 + 堆损坏。
			// 必须走 operator_delete_array<T>（内部 arrPtr-8 配对）。
			String tnNorm=tn!=null?yzrilyzr.mala.CodeUtil.normalizeTypeName(tn):null;
			if(!ds.isArray&&tnNorm!=null&&yzrilyzr.mala.CodeUtil.isPrimitiveType(tnNorm)){
				FunctionSymbol da=findOperator(st,tn,OP_DELETE_ARRAY);
				if(da==null) da=findOperator(st,
											 st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),OP_DELETE_ARRAY);
				if(da!=null){
					f=da;
					op=OP_DELETE_ARRAY;
				}
				else f=null;   // 没有数组释放器 → 下方 IRFree 兜底（不 free 错位置）
			}
			// 模板实例体到 IR 阶段才物化时，delete 操作数的 scope/解析类型可能已丢失；
			// 直接落 Object 默认释放器（仍可被用户类覆盖）。
			if(f==null) f=findOperator(st,st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME),op);
			if(f!=null){
				ds.deallocatorSymbol=f;
				count[0]++;
			}
			else if(!ds.isArray&&!(tnNorm!=null&&yzrilyzr.mala.CodeUtil.isPrimitiveType(tnNorm))){
				// 规范 fail-closed：class 对象的 delete 需要 operator_delete 释放器
				// （定义在 interface.object.name 指定的 Object 接口里）。
				TypeSymbol ts=tn!=null?st.getType(tn):null;
				if(ts!=null&&!ts.isStruct&&!ts.isEnum&&!ts.isInterface){
					SemanticUtil.error("释放对象需要释放器：未找到 operator_delete(ptr)"
									   +"（请在 "+st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME)
									   +" 中定义 operator_delete）",ds);
				}
			}
		}
	}
	/**
	 * 只把「会走 genConstructCall 的类型名调用」纳入 C-153 去糖。
	 */
	private static boolean isConstructCallee(StdTranslateDict dict,FunctionCall fc,NiuUuSymbolTable st){
		if(fc==null||fc.c153ConstructorCall||fc.templateRef) return false;
		if(!(fc.callee instanceof Identifier id)||id.value==null) return false;
		if(id.value.startsWith("__c153$ctor")) return false;
		String tn=typeNameFullOfCall(dict,fc);
		TypeSymbol ts=st.getType(tn);
		return ts!=null&&!ts.isStruct&&!ts.isInterface&&!ts.isEnum;
	}
	private static void setClassMeta(SymbolSetter setter,NiuUuSymbolTable st,String tn){
		TypeSymbol ts=st.getType(tn);
		if(ts!=null) setter.set("&a:"+yzrilyzr.niuuu.TypeMeta.classMetaName(ts.runtimeName()));
	}
	/**
	 * 沿 interfaces（父类与接口合并表） breadth-first 找 static operator_*。
	 */
	private static FunctionSymbol findOperator(NiuUuSymbolTable st,String typeName,String op){
		if(typeName==null||typeName.isEmpty()) return null;
		Set<String> visited=new HashSet<>();
		ArrayDeque<String> queue=new ArrayDeque<>();
		queue.add(typeName);
		queue.add(stripGenerics(typeName));
		while(!queue.isEmpty()){
			String n=queue.poll();
			if(n==null||n.isEmpty()||!visited.add(n)) continue;
			TypeSymbol ts=st.getType(n);
			if(ts==null) continue;
			for(FunctionSymbol f: ts.staticMethods.values()){
				if(op.equals(f.originalName)) return f;
			}
			for(String p: ts.interfaces){
				queue.add(p);
				queue.add(stripGenerics(p));
			}
		}
		return null;
	}
	private static String stripGenerics(String s){
		if(s==null) return null;
		int i=s.indexOf('<');
		return i<0?s:s.substring(0,i);
	}
	private static String inferTypeName(StdTranslateDict dict,ASTNode e,NiuUuSymbolTable st){
		if(e instanceof NewExpr ne&&ne.type!=null) return typeNameFull(dict,ne.type);
		if(e instanceof StaticCast sc&&sc.type!=null) return CodeUtil.typeNameOf(dict,sc.type);
		if(e instanceof Identifier id){
			// resolvedSymbol.typeName 对 `var p: T* = cast<T*>(...)` 可能仍是 "auto"
			// （S2 的回填没覆盖 cast 初始化器）；从 Scope 反查声明节点更可靠。
			if(id.scope!=null){
				var decl=id.scope.findIdentifierDecl(id);
				if(decl!=null&&decl.second instanceof ValueDeclarator vd&&vd.type!=null)
					return CodeUtil.typeNameOf(dict,vd.type);
			}
			if(id.resolvedSymbol instanceof VariableSymbol v) return v.typeName;
			if(id.resolvedSymbol instanceof FieldSymbol f) return f.typeName;
		}
		if(e instanceof MemberAccessExpr ma&&ma.member!=null){
			if(ma.member.resolvedSymbol instanceof VariableSymbol v) return v.typeName;
			if(ma.member.resolvedSymbol instanceof FieldSymbol f) return f.typeName;
		}
		return st.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
	}
	private interface SymbolSetter{
		void set(String value);
	}
}
