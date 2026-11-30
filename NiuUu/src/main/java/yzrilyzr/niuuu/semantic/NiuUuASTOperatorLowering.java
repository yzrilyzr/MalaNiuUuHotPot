package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * 运算符重载的 AST Lowering。
 *
 * <p>IR 只能看到普通函数调用 / 内建标量运算；不能再看到 {@code a + b} 这种
 * 需要查 {@code operator+} 的 AST。所有重载解析都在这里完成：
 *
 * <pre>
 *   "a" + 1
 *     → operator+("a", 1)
 *   obj == other
 *     → operator==(obj, other) 或 obj.operator==(other)
 * </pre>
 */
public final class NiuUuASTOperatorLowering{
	final StdTranslateDict dict;
	private final NiuUuSymbolTable symbolTable;
	private int lowered;
	/**
	 * 当前函数体里「名字 → 声明类型」。
	 * <p>
	 * AST Lowering 处理的不只是 S2 检查过的原树：for-each 降级（S2.5）、三元降级
	 * （S2.6）、可变参数降级（S2.7）、单态化深拷贝都会新建变量，这些新 Identifier
	 * 没有 {@code resolvedSymbol}，类型推不出来 → 重载降级被跳过 → 又漏回 IR。
	 * 这里按声明（形参 + {@code var}）建一张兜底表。
	 */
	private java.util.Map<String,String> localDeclTypes=new java.util.HashMap<>();
	/**
	 * `var a = [1,2,3]` 这类 **auto 变量**的初始化器。
	 * <p>
	 * 声明类型是 {@code auto}，{@link #localDeclTypes} 里没有它 → {@code a[i]} 的
	 * 接收者类型推不出来 → 下标不降级，`operator[]` 一路漏到 IR（审计里
	 * TryCatchTest 的 3 条残余命中就是这么来的）。这里按初始化器现推一次。
	 */
	private java.util.Map<String,ASTNode> localDeclInits=new java.util.HashMap<>();
	private NiuUuASTOperatorLowering(NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict;
		this.symbolTable=symbolTable;
	}
	public static void lower(List<NiuUuASTRoot> roots,NiuUuSymbolTable symbolTable,Logger logger){
		NiuUuASTOperatorLowering p=new NiuUuASTOperatorLowering(symbolTable);
		// 一次 lower() 内共用 seen：方法体可能同时挂在 AST 树和 TypeSymbol.methods 上
		IdentityHashMap<ASTNode,Boolean> seen=new IdentityHashMap<>();
		for(NiuUuASTRoot root: roots){
			if(root==null) continue;
			String saved=symbolTable.currentSource;
			symbolTable.currentSource=root.sourceName;
			try{
				p.walk(root,seen);
			}finally{
				symbolTable.currentSource=saved;
			}
		}
		// 排查开关：mala.op.symbody=0 关闭符号表函数体补遍历
		if(!"0".equals(System.getProperty("mala.op.symbody"))) p.walkSymbolMethodBodies(seen);
		if(p.lowered>0) logger.i("运算符 AST Lowering","重载运算展开: "+p.lowered+" 个");
	}
	/**
	 * 排查用：MALA_OP_SCAN=1 时打印"本应降级却没降级"的表达式及原因。
	 */
	private static void scanSkip(String why,ASTNode at,String lt,String rt){
		if(!"1".equals(System.getenv("MALA_OP_SCAN"))) return;
		String src="";
		try{
			src=at.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0).replace('\n',' ');
		}catch(RuntimeException ignored){
		}
		System.err.println("[op-scan] 未降级("+why+") lt="+lt+" rt="+rt+" : "+src);
	}
	/**
	 * 从已构建的调用里取被调运算符的返回类型（成员调用看 member，全局调用看 callee）。
	 */
	private static String operatorReturnTypeOf(FunctionCall call){
		FunctionSymbol f=null;
		if(call.callee instanceof MemberAccessExpr ma&&ma.member!=null
		   &&ma.member.resolvedSymbol instanceof FunctionSymbol m){
			f=m;
		}
		else if(call.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol m){
			f=m;
		}
		return f==null?null:f.returnType;
	}
	private static boolean isAssignOp(String op){
		return op.endsWith("=")&&!op.equals("==")&&!op.equals("!=")&&!op.equals("<=")
			   &&!op.equals(">=")&&!op.equals("&&")&&!op.equals("||");
	}
	/**
	 * 类型名是否可用于重载解析：null / 空 / `auto` / `null` 都不算。
	 */
	private static boolean usableType(String t){
		return t!=null&&!t.isEmpty()&&!"auto".equals(t)&&!"null".equals(t);
	}
	/** 形如 T/E/Element 的未解析模板参数：符号表里查不到，也不是内建类型。 */
	private boolean isUnresolvedTemplateParam(String t){
		if(!usableType(t)) return false;
		String base=t;
		int idx=base.length()-1;
		while(idx>=0&&(base.charAt(idx)=='&'||base.charAt(idx)=='*')) idx--;
		base=idx>=0?base.substring(0,idx+1):"";
		if(base.isEmpty()) return false;
		int lt=base.indexOf('<');
		if(lt>=0) base=base.substring(0,lt);
		if(base.endsWith("[]")) base=base.substring(0,base.length()-2);
		if(base.isEmpty()||Character.isLowerCase(base.charAt(0))) return false;
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(base)) return false;
		// 单/双大写字母按模板参数处理（T/E/V/P/K/U/A…）。符号表里可能恰好
		// 登记过同名 TypeSymbol，不能作为“已具体化”的判据。
		if(base.length()<=2){
			for(int i=0;i<base.length();i++) if(!Character.isUpperCase(base.charAt(i))) return false;
			return true;
		}
		return symbolTable.getType(base)==null;
	}
	/** 是否存在 explicit operator==(T,T)：有就必须走运算符重载，不能当内建相等跳过。 */
	private boolean hasExactEqualityOperator(String t){
		for(FunctionSymbol f: symbolTable.getAllFunctions()){
			if(f==null||!"operator==".equals(f.originalName)||f.params.size()!=2) continue;
			String a=f.params.get(0).typeName;
			String b=f.params.get(1).typeName;
			if(t.equals(a)&&t.equals(b)) return true;
		}
		return false;
	}
	/**
	 * 符号上登记的类型名（变量 / 字段 / 形参 / 函数返回类型）。
	 */
	private static String typeNameOfSymbol(yzrilyzr.niuuu.symbol.Symbol s){
		if(s instanceof yzrilyzr.niuuu.symbol.VariableSymbol v) return v.typeName;
		if(s instanceof yzrilyzr.niuuu.symbol.FieldSymbol f) return f.typeName;
		if(s instanceof yzrilyzr.niuuu.symbol.ParamSymbol p) return p.typeName;
		if(s instanceof FunctionSymbol f) return f.returnType;
		return null;
	}
	/**
	 * 整数类型名（下标语义统一按 int32 匹配）。
	 */
	private static boolean isIntegerTypeName(String t){
		if(t==null) return false;
		String n=CodeUtil.normalizeTypeName(t);
		return "int8".equals(n)||"int16".equals(n)||"int32".equals(n)||"int64".equals(n)
			   ||"uint8".equals(n)||"uint16".equals(n)||"uint32".equals(n)||"uint64".equals(n)
			   ||"int".equals(n)||"long".equals(n)||"short".equals(n)||"byte".equals(n)
			   ||"char".equals(n);
	}
	/**
	 * 把下标包成 `cast<int>(x)`：IR 的调用点不做数值收窄，必须在这里显式转。
	 */
	private static ASTNode castToInt32(ASTNode e){
		TypeInfo t=new TypeInfo();
		t.name=new Identifier("int32");
		StaticCast cast=new StaticCast();
		cast.type=t;
		cast.expr=e;
		cast.setSourceIndex(e);
		t.setParent(cast);
		e.setParent(cast);
		return cast;
	}
	/**
	 * 调用的目标符号：顶层调用看 callee 标识符，成员调用看 member。
	 */
	private static FunctionSymbol calledSymbol(FunctionCall fc){
		if(fc==null) return null;
		if(fc.callee instanceof Identifier id&&id.resolvedSymbol instanceof FunctionSymbol f) return f;
		if(fc.callee instanceof MemberAccessExpr ma&&ma.member!=null
		   &&ma.member.resolvedSymbol instanceof FunctionSymbol f) return f;
		return null;
	}
	/**
	 * 二元运算的结果类型：数值取较宽者，一侧是引用（String 等）时取它。
	 */
	private static String mixOperandType(String l,String r){
		if(!usableType(l)) return r;
		if(!usableType(r)) return l;
		String w=CodeUtil.numericWider(CodeUtil.normalizeTypeName(l),CodeUtil.normalizeTypeName(r));
		if(w!=null) return w;
		boolean lp=CodeUtil.isPrimitiveType(CodeUtil.normalizeTypeName(l));
		boolean rp=CodeUtil.isPrimitiveType(CodeUtil.normalizeTypeName(r));
		if(!lp&&rp) return l;
		if(lp&&!rp) return r;
		return l;
	}
	/**
	 * 补遍历**符号表里的函数体**。
	 * <p>
	 * 单态化产物的 AST 只挂在符号上，**不在 ASTRoot 树里**，上面的 walk(root)
	 * 走不到它们，里面的 {@code arr[i]} / {@code a + b} 会原样漏进 IR：
	 * <ul>
	 *   <li>模板函数实例（{@code copyOfRange<int32>}）→ {@code symbolTable.getAllFunctions()}</li>
	 *   <li>类/接口模板实例方法 → {@code TypeSymbol.methods}</li>
	 * </ul>
	 * 审计里 operator[] / operator+ 的残余命中全部来自这两处。
	 */
	private void walkSymbolMethodBodies(IdentityHashMap<ASTNode,Boolean> seen){
		for(FunctionSymbol f: symbolTable.getAllFunctions()){
			walkFunctionSymbolBody(f,seen);
		}
		for(TypeSymbol ts: symbolTable.getAllTypes()){
			if(ts==null) continue;
			// 实例方法在 methods、静态方法在 staticMethods —— 两张表都要走
			// （`TBox<long>.twice(...)` 的体曾因只走 methods 而漏降级下标）。
			for(FunctionSymbol f: ts.methods.values()) walkFunctionSymbolBody(f,seen);
			for(FunctionSymbol f: ts.staticMethods.values()) walkFunctionSymbolBody(f,seen);
		}
	}
	private void walkFunctionSymbolBody(FunctionSymbol f,IdentityHashMap<ASTNode,Boolean> seen){
		if(f==null) return;
		// 函数体可能挂在三种声明上：普通函数/方法、构造函数、析构函数。
		// 类模板实例的**构造函数体**也必须走一遍 —— 只认 FunctionDecl 会让
		// `Box<int32>` 构造体里的 `"tag=" + x` 漏给 IR（实测 CtorInitOrder）。
		CodeBlock body=null;
		if(f.declaration instanceof FunctionDecl fd) body=fd.code;
		else if(f.declaration instanceof ConstructorFuncDecl cd) body=cd.code;
		else if(f.declaration instanceof DestructorFuncDecl dd) body=dd.code;
		if(body==null) return;
		String saved=symbolTable.currentSource;
		if(f.sourceName!=null) symbolTable.currentSource=f.sourceName;
		try{
			// 必须走整个 declaration（而非仅 body）：walk() 在进入 FunctionDecl/
			// ConstructorFuncDecl 时会 collectDeclaredTypes，把局部 __arc_t_N /
			// __arc_old_N 的类型登记进 localDeclTypes。否则 ArcOwnership  inserted
			// 的临时标识符 typeOf() 返回 null → `__arc_t_0 + __arc_t_1` 无法降级
			// 为 operator+，IR 阶段抛「String + 未降级」（CtorInitOrder 的 Box<int32>）。
			walk(f.declaration,seen);
		}finally{
			symbolTable.currentSource=saved;
		}
	}
	private void walk(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		java.util.Map<String,String> saved=null;
		java.util.Map<String,ASTNode> savedInits=null;
		if(node instanceof FunctionDecl||node instanceof ConstructorFuncDecl
		   ||node instanceof DestructorFuncDecl||node instanceof LambdaExpr){
			saved=localDeclTypes;
			savedInits=localDeclInits;
			localDeclTypes=new java.util.HashMap<>();
			localDeclInits=new java.util.HashMap<>();
			collectDeclaredTypes(node,localDeclTypes,new IdentityHashMap<>());
		}
		try{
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
							ASTNode rep=lowerNode(child,seen);
							if(rep!=child){
								if(!Modifier.isFinal(f.getModifiers())) f.set(node,rep);
								rep.setParent(node);
							}
						}
						else if(value instanceof List<?> list){
							@SuppressWarnings("unchecked")
							List<Object> raw=(List<Object>)list;
							for(int i=0;i<raw.size();i++){
								if(!(raw.get(i) instanceof ASTNode child)) continue;
								ASTNode rep=lowerNode(child,seen);
								if(rep!=child){
									raw.set(i,rep);
									rep.setParent(node);
								}
							}
						}
					}catch(IllegalAccessException e){
						throw new RuntimeException("运算符 AST Lowering 失败: "+node.getClass().getName(),e);
					}
				}
			}
		}finally{
			if(saved!=null){
				localDeclTypes=saved;
				localDeclInits=savedInits;
			}
		}
	}
	/**
	 * 收集函数体里「名字 → 声明类型」：形参 + 所有 {@code var} 声明。
	 * 只用于 {@link #typeOf} 的兜底（新生成、未绑符号的 Identifier）。
	 */
	private void collectDeclaredTypes(ASTNode node,java.util.Map<String,String> out,
									  IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof FunctionDecl fd&&fd.arguments!=null){
			putParams(fd.arguments,out);
		}
		else if(node instanceof ConstructorFuncDecl cd&&cd.arguments!=null){
			putParams(cd.arguments,out);
		}
		else if(node instanceof ValueDeclarator vd&&vd.name!=null&&vd.name.value!=null
				&&vd.type!=null){
			String t=CodeUtil.typeNameOf(dict,vd.type);
			if(t!=null&&!"auto".equals(t)&&!"null".equals(t)) out.put(vd.name.value,t);
				// auto 变量：记下初始化器，typeOf 兜底时按它现推（见 localDeclInits）
			else if(vd.initializer!=null) localDeclInits.put(vd.name.value,vd.initializer);
		}
		for(ASTNode c: node.getChildren()) collectDeclaredTypes(c,out,seen);
	}
	private void putParams(ParameterList list,java.util.Map<String,String> out){
		for(Parameter p: list.params){
			if(p==null||p.name==null||p.name.value==null||p.type==null) continue;
			String t=CodeUtil.typeNameOf(dict,p.type);
			if(t!=null&&!"auto".equals(t)) out.put(p.name.value,t);
		}
	}
	private ASTNode lowerNode(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null) return null;
		if(node instanceof BinaryExpr be){
			walk(node,seen);
			ASTNode call=lowerBinary(be);
			if(call!=null){
				call.srcToken=node.srcToken;
				call.comments.addAll(node.comments);
				lowered++;
				return call;
			}
			return node;
		}
		else if(node instanceof UnaryExpr ue){
			walk(node,seen);
			ASTNode call=lowerUnary(ue);
			if(call!=null){
				call.srcToken=node.srcToken;
				call.comments.addAll(node.comments);
				lowered++;
				return call;
			}
			return node;
		}
		else if(node instanceof SubscriptExpr se){
			walk(node,seen);
			ASTNode call=lowerSubscript(se);
			if(call!=null){
				call.srcToken=node.srcToken;
				call.comments.addAll(node.comments);
				lowered++;
				return call;
			}
			return node;
		}
		walk(node,seen);
		return node;
	}
	private ASTNode lowerBinary(BinaryExpr be){
		if(be==null||be.op==null||be.left==null||be.right==null) return null;
		String op=be.op;
		if("&&".equals(op)||"||".equals(op)) return null;
		// `o instanceof T` 是内建的类型测试，不查运算符重载
		if("instanceof".equals(op)) return null;
		// 与 null 比：默认**引用比较**（null 不是任何对象/值），不查重载
		if(("==".equals(op)||"!=".equals(op))
		   &&(be.left instanceof NullValue||be.right instanceof NullValue)) return null;
		String lt=typeOf(be.left);
		String rt=typeOf(be.right);
		if(lt==null||rt==null||"auto".equals(lt)||"auto".equals(rt)){
			scanSkip("类型未知",be,lt,rt);
			return null;
		}
		lt=CodeUtil.normalizeTypeName(lt);
		rt=CodeUtil.normalizeTypeName(rt);
		// 引用按**值**参与运算符：`String& == String` → `operator==(String,String)`
		if(lt.endsWith("&")) lt=lt.substring(0,lt.length()-1);
		if(rt.endsWith("&")) rt=rt.substring(0,rt.length()-1);
		// 指针的算术/比较是内建语义（data + i*elemWidth、比地址），不是重载
		if(lt.endsWith("*")||lt.endsWith("[]")||rt.endsWith("*")||rt.endsWith("[]")) return null;
		// 模板体里的 `E == E`：此时 E 还没被实例替换，若下沉成 operator== 调用，
		// 会误绑到 std 唯一的 operator==(String,String)（ArrayList<int32>.contains
		// 实测编译失败）。同名未解析模板参数的相等比较交给 IR 按实际类型处理。
		if(("==".equals(op)||"!=".equals(op))&&lt.equals(rt)
		   &&isUnresolvedTemplateParam(lt)&&!hasExactEqualityOperator(lt)) return null;
		// 标量运算由 IR 直接生成指令，不查 operator<op>；
		// 否则 int==int 会误选全局 operator==(String,String)。
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(lt)
		   &&yzrilyzr.mala.CodeUtil.isPrimitiveType(rt)) return null;
		if(isAssignOp(op)){
			if("=".equals(op)) return null;
			// 优先精确的 operator+= / operator-= ...
			FunctionCall exact=buildOperatorCall("operator"+op,be.left,be.right,lt,rt,be);
			if(exact!=null) return exact;
			FunctionCall base=buildOperatorCall("operator"+op.substring(0,op.length()-1),
												be.left,be.right,lt,rt,be);
			if(base==null) return null;
			BinaryExpr assign=new BinaryExpr();
			assign.op="=";
			assign.left=be.left;
			assign.right=base;
			assign.setSourceIndex(be);
			assign.left.setParent(assign);
			base.setParent(assign);
			return assign;
		}
		FunctionCall call=buildOperatorCall("operator"+op,be.left,be.right,lt,rt,be);
		if(call==null) scanSkip("无匹配 operator"+op,be,lt,rt);
		return call;
	}
	private ASTNode lowerUnary(UnaryExpr ue){
		if(ue==null||ue.op==null||ue.operand==null) return null;
		String lt=typeOf(ue.operand);
		if(lt==null||"auto".equals(lt)) return null;
		lt=CodeUtil.normalizeTypeName(lt);
		return buildOperatorCall("operator"+ue.op,ue.operand,null,lt,null,ue);
	}
	private ASTNode lowerSubscript(SubscriptExpr se){
		if(se==null||se.array==null||se.index==null) return null;
		String lt=typeOf(se.array);
		String it=typeOf(se.index);
		if(lt==null||"auto".equals(lt)){
			scanSkip("下标类型未知",se,lt,it);
			return null;
		}
		lt=CodeUtil.normalizeTypeName(lt);
		if(it!=null) it=CodeUtil.normalizeTypeName(it);
		// 指针 / 栈数组的下标是**内建**指针算术（data + i*elemWidth），不是重载
		if(lt.endsWith("*")||lt.endsWith("[]")) return null;
		// 索引类型可能推不出来：for-each 降级（S2.5）生成的临时下标 `_fiN` 没有经过
		// S1/S2 绑定，`resolvedSymbol` 为空。只要目标类型只有一个 1 参 operator[]
		// 就无需知道实参类型（唯一的降级不会选错，多个候选才需要类型打分）。
		FunctionCall call;
		if(it==null){
			call="0".equals(System.getProperty("mala.op.uniqueidx"))
					?null:buildUniqueOperatorCall("operator[]",se.array,se.index,lt,se);
		}
		else{
			call=buildOperatorCall("operator[]",se.array,se.index,lt,it,se);
			// 下标按 **int 语义**：`a[0x300000000000L]` 是 int64 字面量，但数组下标
			// 的重载形参是 `int`。不做这一步会判「无匹配 operator[]」→ 原样漏进 IR；
			// IR 的调用点又不做数值收窄，所以这里显式包一层 `cast<int>(...)`。
			if(call==null&&isIntegerTypeName(it)){
				ASTNode castIdx=castToInt32(se.index);
				call=buildOperatorCall("operator[]",se.array,castIdx,lt,"int32",se);
				if(call!=null) se.index=castIdx;
			}
		}
		if(call==null){
			scanSkip("无匹配 operator[]",se,lt,it);
			return null;
		}
		String ret=operatorReturnTypeOf(call);
		if(ret==null) return null;
		if(!ret.endsWith("&")){
			throw new RuntimeException("类型 "+lt+" 的 operator[] 返回 "+ret
									   +"（值）。运算符 [] 必须返回元素引用（如 `T&`），否则 arr[i] 无法作为左值"
									   +"："+se.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0));
		}
		// 引用语义：`arr[i]` ≡ `*(arr.operator[](i))`。
		// IR 只看到普通指针解引用（右值 load / 左值按元素类型写回），
		// 不再需要认识 operator[]。
		UnaryExpr deref=new UnaryExpr("*",call,true);
		deref.setSourceIndex(se);
		call.setParent(deref);
		return deref;
	}
	private FunctionCall buildOperatorCall(String opName,ASTNode left,ASTNode right,
										   String lt,String rt,ASTNode src){
		// 1) 成员运算符：left.operator<op>(right...)
		TypeSymbol ts=symbolTable.getType(lt);
		if(ts==null) ts=symbolTable.getType(CodeUtil.stripGenerics(lt));
		if(ts!=null){
			List<String> ats=new ArrayList<>();
			if(rt!=null) ats.add(rt);
			FunctionSymbol best=null;
			for(FunctionSymbol f: ts.methods.values()){
				if(!(opName.equals(f.originalName))) continue;
				if(!f.templateParams.isEmpty()) continue;
				int want=right==null?0:1;
				if(f.params.size()!=want) continue;
				if(!f.matches(ats,symbolTable)) continue;
				if(best==null||f.matchScore(ats,symbolTable)>best.matchScore(ats,symbolTable)){
					best=f;
				}
			}
			if(best!=null) return makeMemberCall(left,right,opName,src,best);
		}
		// 2) 全局运算符：operator<op>(left[,right])
		// 走与 IR **完全相同**的统一裁决（null 锚点 / 装箱拆箱 / 跨模块导入符号）：
		// 两套口径不一致时会出现"AST 判不出来 → 漏给 IR 兜底"的双轨行为
		List<String> ats=new ArrayList<>();
		ats.add(lt);
		if(rt!=null) ats.add(rt);
		FunctionSymbol best=symbolTable.resolveByOriginalName(opName,ats);
		if(best!=null&&!best.templateParams.isEmpty()) best=null;
		if(best!=null&&best.params.size()!=(right==null?1:2)) best=null;
		if(best==null) return null;
		FunctionCall fc=new FunctionCall();
		Identifier callee=new Identifier(opName);
		callee.resolvedSymbol=best;
		callee.resolvedType=CodeUtil.parseTypeString(best.returnType);
		fc.callee=callee;
		fc.args=new ArgumentList();
		fc.args.args.add(left);
		if(right!=null) fc.args.args.add(right);
		fc.setSourceIndex(src);
		fc.callee.setParent(fc);
		fc.args.setParent(fc);
		return fc;
	}
	/**
	 * 实参类型未知时的降级：目标类型上该运算符**只有一个**合法候选时无需打分。
	 * 多个候选（如 String 的 operator+ 多重载）返回 null，交回调用方 skip。
	 */
	private FunctionCall buildUniqueOperatorCall(String opName,ASTNode left,ASTNode right,
												 String lt,ASTNode src){
		TypeSymbol ts=symbolTable.getType(lt);
		if(ts==null) ts=symbolTable.getType(CodeUtil.stripGenerics(lt));
		if(ts==null) return null;
		FunctionSymbol only=null;
		int count=0;
		for(FunctionSymbol f: ts.methods.values()){
			if(!opName.equals(f.originalName)) continue;
			if(!f.templateParams.isEmpty()) continue;
			if(f.params.size()!=1) continue;
			count++;
			only=f;
		}
		if(count!=1) return null;
		return makeMemberCall(left,right,opName,src,only);
	}
	private FunctionCall makeMemberCall(ASTNode left,ASTNode right,String opName,ASTNode src,FunctionSymbol best){
		MemberAccessExpr ma=new MemberAccessExpr();
		ma.object=left;
		ma.member=new Identifier(opName);
		ma.member.resolvedSymbol=best;
		ma.member.resolvedType=CodeUtil.parseTypeString(best.returnType);
		ma.setSourceIndex(src);
		ma.object.setParent(ma);
		ma.member.setParent(ma);
		FunctionCall fc=new FunctionCall();
		fc.callee=ma;
		fc.args=new ArgumentList();
		if(right!=null) fc.args.args.add(right);
		fc.setSourceIndex(src);
		ma.setParent(fc);
		fc.args.setParent(fc);
		return fc;
	}
	/**
	 * auto 变量的初始化器类型推断（数组字面量按首元素；其余复用 typeOf）。
	 */
	private String inferInitType(ASTNode e){
		if(e==null) return null;
		if(e instanceof ArrayLiteral al){
			if(al.elemTypeOverride!=null){
				return dict.req(StdTranslateDict.K_ARRAY_NAME)+"<"+CodeUtil.normalizeTypeName(al.elemTypeOverride)+">";
			}
			if(al.array!=null){
				for(ASTNode el: al.array){
					String t=typeOf(el);
					if(usableType(t)) return dict.req(StdTranslateDict.K_ARRAY_NAME)+"<"+CodeUtil.normalizeTypeName(t)+">";
				}
			}
			return null;
		}
		return typeOf(e);
	}
	private String typeOf(ASTNode e){
		if(e==null) return null;
		switch(e.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)e;
				if(id.resolvedType!=null&&id.resolvedType.name!=null){
					String t=CodeUtil.typeNameOf(dict,id.resolvedType);
					if(usableType(t)) return t;
				}
				String st=typeNameOfSymbol(id.resolvedSymbol);
				if(usableType(st)) return st;
				// 降级/单态化新建、没绑符号或只绑到 `auto` 的标识符：查本函数的声明表
				String declared=localDeclTypes.get(id.value);
				if(usableType(declared)) return declared;
				// auto 变量（`var a = [1,2,3]`）：按初始化器现推一次
				ASTNode init=localDeclInits.get(id.value);
				if(init!=null){
					String it=inferInitType(init);
					if(usableType(it)) return it;
				}
				if(usableType(st)) return st;
				return st;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)e;
				if(ma.member!=null&&ma.member.resolvedType!=null){
					return CodeUtil.typeNameOf(dict,ma.member.resolvedType);
				}
				if(ma.member!=null&&ma.member.resolvedSymbol instanceof yzrilyzr.niuuu.symbol.FieldSymbol f){
					return f.typeName;
				}
				return null;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)e;
				// 编译器内建：返回 int 的小工具（与 IR 侧同一张表，都是前端就知道的）
				if(fc.callee instanceof Identifier cid&&"__niuuu_sizeof".equals(cid.value)){
					return "int";
				}
				FunctionSymbol f=calledSymbol(fc);
				// 跨模块 import 的调用点可能只绑了 ImportSymbol（不是 FunctionSymbol）：
				// 按名字回查真实声明（导出摘要里带着返回类型）。
				if(f==null) f=uniqueDeclaration(fc);
				// 单态化实例（`String.__mono_valueOf_2(...)`）的调用点可能丢符号：
				// S6 顶层语句合成会搬动/复制表达式，副本上的 resolvedSymbol 不一定
				// 跟着走。按「接收者类型 + 成员名」在方法表里找那唯一一份实例，
				// 否则 `"x" + inst(...)` 的右操作数类型推不出来，整条漏降级。
				if(f==null) f=memberInstanceSymbol(fc);
				if(f==null) return null;
				String rt=f.returnType;
				// ① S2 回填的可能是**占位符号**（returnType=void），真实声明在函数表里：
				//    按「名字 + 实参个数」唯一命中时用它（`add(1)` 曾因 void → 外层
				//    `"x" + add(1)` 判不出右操作数类型而漏降级）。
				if(!usableType(rt)||"void".equals(CodeUtil.normalizeTypeName(rt))){
					FunctionSymbol real=uniqueDeclaration(fc);
					if(real!=null){
						f=real;
						rt=f.returnType;
					}
				}
				// ② 模板函数（`min<T>(a,b): T`）：按实参类型推导模板实参再替换返回类型，
				//    推不出来就当未知（不猜）。
				if(!f.templateParams.isEmpty()){
					rt=templateReturnType(f,fc);
				}
				// ③ 类级模板参数（`TBox<int64>.peek(): T`）：返回类型里的 T 要用接收者的
				//    实参替换，否则 `"x" + box.peek()` 的右操作数类型是 T → 选不到重载。
				//    静态调用 `TBox<long>.twice(...)` 的"接收者"是类型名，不是表达式。
				if(rt!=null&&fc.callee instanceof MemberAccessExpr rma){
					String recvName=rma.object instanceof TypeInfo rti
							?CodeUtil.typeNameOf(dict,rti):typeOf(rma.object);
					rt=substReturnByTypeName(rt,recvName);
				}
				else if(rt!=null&&fc.callee instanceof TypeInfo cti){
					rt=substReturnByTypeName(rt,CodeUtil.typeNameOf(dict,cti));
				}
				if(!usableType(rt)) return null;
				// void 不是"有值"的类型，不能当另一个操作数的类型用
				return "void".equals(CodeUtil.normalizeTypeName(rt))?null:rt;
			}
			case EXPR_NEW:
				return CodeUtil.typeNameOf(dict,((NewExpr)e).type);
			case LITERAL_STRING:
			case LITERAL_TEMPLATE_STRING:
				return dict.req(StdTranslateDict.K_STRING_NAME);
			case LITERAL_NUMBER:
				return CodeUtil.literalTypeOf(((NumberLiteral)e).value);
			case LITERAL_BOOL:
				return "bool";
			case LITERAL_CHAR:
				return "char";
			case STATIC_CAST:
				return CodeUtil.typeNameOf(dict,((StaticCast)e).type);
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)e;
				String a=typeOf(se.array);
				if(a==null) return null;
				int lt=a.indexOf('<');
				if(lt>=0&&a.endsWith(">")) return a.substring(lt+1,a.length()-1);
				if(a.endsWith("[]")) return a.substring(0,a.length()-2);
				if(a.endsWith("*")) return a.substring(0,a.length()-1);
				return null;
			}
			case EXPR_UNARY:{
				UnaryExpr u=(UnaryExpr)e;
				if("*".equals(u.op)||"&".equals(u.op)){
					String t=typeOf(u.operand);
					if(t==null) return null;
					if("&".equals(u.op)) return t+"*";
					// `*p`：剥一层引用/指针。`arr[i]` 降级成 `*(arr.operator[](i))`
					// 之后，外层比较（!=、+ 等）就是靠这里拿到元素类型 —— 拿不到会
					// 退回 IR 的重载解析（审计里 `operator!= 左=null` 的成因）。
					if(t.endsWith("&")) return t.substring(0,t.length()-1);
					if(t.endsWith("*")) return t.substring(0,t.length()-1);
					return t;
				}
				return typeOf(u.operand);
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)e;
				String t=typeOf(te.trueExpr);
				return t!=null?t:typeOf(te.falseExpr);
			}
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)e;
				// 比较/逻辑运算的结果是 bool —— 必须先判，否则会按"左边类型"返回
				// （`"weak=" + (w.get() != null)` 的右操作数曾因此被当成 `T`）。
				if(be.op!=null&&switch(be.op){
					case "==","!=","<","<=",">",">=","&&","||","instanceof" -> true;
					default -> false;
				}) return "bool";
				String l=typeOf(be.left);
				String r=typeOf(be.right);
				// 数值拓宽 / 引用参与的非数值运算（`String + int` → String）
				return mixOperandType(l,r);
			}
			default:
				return null;
		}
	}
	/**
	 * 按「接收者类型 + 成员名」找**单态化实例**符号（`String.__mono_valueOf_2`）。
	 *
	 * <p>调用点上丢符号是常态：{@code NiuUuModuleLoadLowering} 搬动顶层语句、
	 * 单态化改名之后 S2 不会回头重绑，副本里的 {@code resolvedSymbol} 可能空着。
	 * 这里只认 {@code isTemplateInstance}，同名多份时不猜（返回 null 交给未知处理）。
	 */
	private FunctionSymbol memberInstanceSymbol(FunctionCall fc){
		if(!(fc.callee instanceof MemberAccessExpr ma)||ma.member==null) return null;
		String name=ma.member.value;
		if(name==null||!name.startsWith("__mono_")) return null;
		String ownerType=ma.object instanceof TypeInfo ti
				?CodeUtil.typeNameOf(dict,ti):typeOf(ma.object);
		if(ownerType==null) return null;
		TypeSymbol ts=symbolTable.getType(CodeUtil.stripGenerics(ownerType));
		if(ts==null) return null;
		FunctionSymbol hit=null;
		for(java.util.Map<String,FunctionSymbol> table: List.of(ts.methods,ts.staticMethods)){
			for(FunctionSymbol c: table.values()){
				if(c==null||!c.isTemplateInstance) continue;
				String n=c.originalName!=null?c.originalName:c.name;
				if(!name.equals(n)) continue;
				if(hit!=null&&hit!=c) return null;
				hit=c;
			}
		}
		return hit;
	}
	/**
	 * 按「名字 + 实参个数」找回**真实声明**：S2 有时只给调用点回填一个 returnType=void 的
	 * 占位符号。多个同名重载时不猜（返回 null，交给未知处理）。
	 * <p>
	 * 有默认值的形参算可选：`fn add(a: int, b: int = 7)` 用 `add(1)` 调用时形参是 2 个，
	 * 实参只有 1 个 —— 按"多出来的都有默认值"放行。
	 */
	private FunctionSymbol uniqueDeclaration(FunctionCall fc){
		if(!(fc.callee instanceof Identifier id)||id.value==null) return null;
		int argc=(fc.args==null||fc.args.args==null)?0:fc.args.args.size();
		FunctionSymbol hit=null;
		for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(id.value)){
			if(f==null||f.isTemplateInstance) continue;
			if(f.params.size()<argc) continue;
			boolean optionalTail=true;
			for(int i=argc;i<f.params.size();i++){
				if(f.params.get(i)==null||!f.params.get(i).hasDefault){
					optionalTail=false;
					break;
				}
			}
			if(!optionalTail) continue;
			if(hit!=null) return null;
			hit=f;
		}
		return hit;
	}
	/**
	 * 模板函数的返回类型：显式模板实参优先，否则按实参类型推导
	 * （`min<T>(a: T, b: T): T` + `min(3,7)` → `int32`）。推不全 → null（不猜）。
	 */
	private String templateReturnType(FunctionSymbol f,FunctionCall fc){
		if(f==null||!usableType(f.returnType)) return null;
		List<String> tps=new ArrayList<>(f.templateParams);   // templateParams 是 Set，按声明序转 List
		List<String> targs=null;
		if(!fc.templateTypeName.isEmpty()){
			targs=new ArrayList<>();
			for(TypeInfo ti: fc.templateTypeName) targs.add(CodeUtil.typeNameOf(dict,ti));
		}
		if(targs==null||targs.size()!=tps.size()){
			java.util.Map<String,String> subst=new java.util.HashMap<>();
			if(fc.args!=null&&fc.args.args!=null){
				for(int i=0;i<f.params.size()&&i<fc.args.args.size();i++){
					String pt=f.params.get(i).typeName;
					String at=typeOf(fc.args.args.get(i));
					if(pt==null||!usableType(at)||"null".equals(at)) continue;
					at=CodeUtil.normalizeTypeName(at);
					for(String p: tps){
						if(subst.containsKey(p)) continue;
						String arrayPrefix=dict.req(StdTranslateDict.K_ARRAY_NAME)+"<";
						if(pt.equals(p)){
							subst.put(p,at);
						}
						else if(pt.startsWith(arrayPrefix)&&pt.endsWith(">")
								&&pt.substring(arrayPrefix.length(),pt.length()-1).equals(p)
								&&at.startsWith(arrayPrefix)&&at.endsWith(">")){
							subst.put(p,at.substring(arrayPrefix.length(),at.length()-1));
						}
					}
				}
			}
			for(String p: tps) if(!subst.containsKey(p)) return null;
			return yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(f.returnType,subst);
		}
		java.util.Map<String,String> subst=new java.util.HashMap<>();
		for(int i=0;i<tps.size();i++) subst.put(tps.get(i),targs.get(i));
		return yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(f.returnType,subst);
	}
	/**
	 * 类级模板参数的返回类型替换：`TBox&lt;int64&gt;.peek(): T` → `int64`。
	 * 机制同 IR 的 substReturnByReceiver —— 接收者实参按类模板形参顺序对应。
	 */
	private String substReturnByTypeName(String ret,String recv){
		if(ret==null||recv==null) return ret;
		int ltI=recv.indexOf('<');
		if(ltI<0||!recv.endsWith(">")) return ret;
		TypeSymbol ts=symbolTable.getType(recv.substring(0,ltI));
		if(ts==null||ts.templateParams.isEmpty()) return ret;
		List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(
				recv.substring(ltI+1,recv.length()-1));
		if(args.size()!=ts.templateParams.size()) return ret;
		java.util.Map<String,String> subst=new java.util.HashMap<>();
		int i=0;
		for(String p: ts.templateParams) subst.put(p,args.get(i++));
		return yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(ret,subst);
	}
}


