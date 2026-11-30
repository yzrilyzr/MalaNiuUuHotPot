package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * S2.5 —— 语义后 AST 降级：迭代器 for 循环（malabehavior「迭代器for循环」）。
 * <p>
 * 在 S2 类型检查完成之后运行：此时所有标识符/表达式都已绑定并推断出类型，
 * 可以用 {@link NiuUuSemanticAnalyzerS2#inferExprType} 解析 iterableTarget 的
 * 静态类型，按规范优先级把 {@link ForEachStatement} 改写为普通 for / 语句序列：
 * <ol>
 *   <li><b>数组</b>（T[] / Array&lt;T&gt;）→ 索引 for：
 *       {@code for(var _i=0,_j=arr.length; _i<_j; _i++){ e=arr[_i]; body }}</li>
 *   <li><b>begin()/end() 迭代器</b>（struct/class 都支持，优先）→
 *       {@code var _b=x.begin(); var _e=x.end(); for(; _b!=_e; ++_b){ e=*_b; body }}</li>
 *   <li><b>Iterable 接口</b>（class，其次）→
 *       {@code var _it=x.iterator(); for(; _it.hasNext();){ e=_it.next(); body }}</li>
 * </ol>
 * 降级产物只使用既有 AST 节点（ForStatement/ValueDeclStatement/普通表达式），
 * S3/S4/S5/IR 完全不感知 for-in —— IR 阶段零改动。
 * <p>
 * 合成的临时变量名带全局唯一序号（{@code _fi1}、{@code _fi2}…），嵌套 for-in
 * 不会互相踩局部槽。循环变量名保留用户写的名字。
 * <p>
 * 已知边界（IR 现状，报清晰错误而非静默错跑）：
 * <ul>
 *   <li>{@code var e: T&} 引用循环变量 → IR 的 emitVarStmt 对引用局部变量显式报错
 *       （「引用局部变量尚未实现」），等 IR 支持后自动生效；</li>
 *   <li>begin()/end() 路径的 {@code *_begin} 解引用 → IR 的 genUnary 对一元 *
 *       显式报错（同上）；</li>
 *   <li>循环变量 const 不可赋值的检查发生在 S2，此时 for-in 内部尚未展开，
 *       降级后不再复查 —— const 循环变量被赋值暂不会报错。</li>
 * </ul>
 */
public class NiuUuSemanticForeachLowering{
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	/**
	 * 合成临时变量唯一序号（_fi1/_fi2…），嵌套 for-in 不共用局部槽
	 */
	private int seq=0;
	/**
	 * 当前遍历所处的接口/类/结构体声明（用于 this 的类型推断：
	 * 接口默认方法体里的 for(var e in this) —— inferExprType 不认识 this）
	 */
	private TypeInfo currentOwner;
	private NiuUuSemanticForeachLowering(ArrayList<NiuUuASTRoot> astRoots,
										 NiuUuSymbolTable symbolTable,Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	/**
	 * 在 S2 之后调用：把所有源文件里的 FOR_EACH_STMT 就地改写为普通语句
	 */
	public static void lower(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,
							 Logger logger){
		if(astRoots==null) return;
		new NiuUuSemanticForeachLowering(astRoots,symbolTable,logger).run();
	}
	/**
	 * 容器实例的类型实参 ↔ 模板形参：`ArrayList<int>` + `<E>` → {E=int}
	 */
	private static java.util.Map<String,String> templateSubstOf(TypeSymbol ts,String itType){
		java.util.Map<String,String> subst=new java.util.LinkedHashMap<>();
		java.util.List<String> args=typeArgsOf(itType);
		if(args.isEmpty()||ts.templateParams.isEmpty()) return subst;
		int i=0;
		for(String p: ts.templateParams){
			if(i>=args.size()) break;
			subst.put(p,args.get(i++));
		}
		return subst;
	}
	/**
	 * 取 `<...>` 里的顶层实参列表（按深度切逗号）；非泛型返回空表
	 */
	private static java.util.List<String> typeArgsOf(String type){
		java.util.List<String> out=new java.util.ArrayList<>();
		if(type==null) return out;
		int lt=type.indexOf('<');
		if(lt<0) return out;
		int depth=0;
		StringBuilder cur=new StringBuilder();
		for(int i=lt;i<type.length();i++){
			char c=type.charAt(i);
			if(c=='<'){
				depth++;
				if(depth==1) continue;
			}
			else if(c=='>'){
				depth--;
				if(depth==0){
					if(cur.length()>0) out.add(cur.toString().trim());
					break;
				}
			}
			else if(c==','&&depth==1){
				out.add(cur.toString().trim());
				cur.setLength(0);
				continue;
			}
			cur.append(c);
		}
		return out;
	}
	/**
	 * 把类型名里的模板形参按 subst 替换（按标识符整词替换，`Iterator<E>` → `Iterator<int>`）
	 */
	private static String substTypeName(String type,java.util.Map<String,String> subst){
		if(type==null||subst==null||subst.isEmpty()) return type;
		StringBuilder out=new StringBuilder();
		int i=0;
		while(i<type.length()){
			char c=type.charAt(i);
			if(Character.isLetter(c)||c=='_'||c=='$'){
				int j=i;
				while(j<type.length()){
					char d=type.charAt(j);
					if(Character.isLetterOrDigit(d)||d=='_'||d=='$') j++;
					else break;
				}
				String word=type.substring(i,j);
				String rep=subst.get(word);
				out.append(rep!=null?rep:word);
				i=j;
			}
			else{
				out.append(c);
				i++;
			}
		}
		return out.toString();
	}
	private void run(){
		int before=countForeach();
		// 早期 lowering 可能已把 for-in 降成 `_fitN = arr.iterator()` 形态；
		// 即使没有 FOR_EACH_STMT，也要扫描并修正数组的迭代器形态。
		if(before==0&&countEarlyArrayIterator()==0) return;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.nodes=lowerStmts(ast.nodes);
		}
		logger.i("语义分析","S2.5: for-in 降级完成，改写 "+before+" 处");
	}
	private int countEarlyArrayIterator(){
		int n=0;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			java.util.concurrent.atomic.AtomicInteger c=new java.util.concurrent.atomic.AtomicInteger();
			ast.visit(node->{
				if(node instanceof ForStatement f&&looksEarlyIteratorFor(f)) c.incrementAndGet();
				return true;
			});
			n+=c.get();
		}
		return n;
	}
	private boolean looksEarlyIteratorFor(ForStatement f){
		if(f==null||f.initializer==null||!(f.initializer instanceof ValueDeclStatement ivs)
		   ||ivs.values==null||ivs.values.size()!=1) return false;
		ValueDeclarator di=ivs.values.get(0);
		if(di==null||di.name==null||di.name.value==null||!di.name.value.startsWith("_fit")) return false;
		if(!(di.initializer instanceof FunctionCall fc)||!(fc.callee instanceof MemberAccessExpr ma)
		   ||ma.member==null) return false;
		return symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR)
				.equals(ma.member.value);
	}
	private int countForeach(){
		int n=0;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			java.util.concurrent.atomic.AtomicInteger c=new java.util.concurrent.atomic.AtomicInteger();
			ast.visit(node->{
				if(node instanceof ForEachStatement) c.incrementAndGet();
				return true;
			});
			n+=c.get();
		}
		return n;
	}
	// ============================================================
	// 语句遍历改写
	// ============================================================
	private List<ASTNode> lowerStmts(List<ASTNode> list){
		if(list==null) return null;
		List<ASTNode> out=new ArrayList<>(list.size());
		for(ASTNode n: list){
			if(n==null) continue;
			out.add(lowerStmt(n));
		}
		return out;
	}
	/**
	 * 改写单条语句（返回替换后的节点，可能是原节点）
	 */
	private ASTNode lowerStmt(ASTNode n){
		if(n==null) return null;
		switch(n.getType()){
			case FOR_EACH_STMT:{
				ForEachStatement fe=(ForEachStatement)n;
				return lowerForeach(fe);
			}
			case BLOCK:{
				CodeBlock cb=(CodeBlock)n;
				cb.nodes=lowerStmts(cb.nodes);
				return cb;
			}
			case IF_STMT:{
				IfStatement s=(IfStatement)n;
				s.thenPart=lowerStmt(s.thenPart);
				if(s.elsePart!=null) s.elsePart=lowerStmt(s.elsePart);
				return s;
			}
			case WHILE_STMT:{
				WhileStatement s=(WhileStatement)n;
				s.condition=lowerExpr(s.condition);
				s.body=lowerStmt(s.body);
				return s;
			}
			case FOR_STMT:{
				ForStatement s=(ForStatement)n;
				ForStatement fixed=lowerEarlyArrayIterator(s);
				if(fixed!=null) return fixed;
				if(s.initializer!=null) s.initializer=lowerStmt(s.initializer);
				if(s.condition!=null) s.condition=lowerExpr(s.condition);
				if(s.increment!=null) s.increment=lowerExpr(s.increment);
				s.body=lowerStmt(s.body);
				return s;
			}
			case TRY_STMT:{
				TryStatement s=(TryStatement)n;
				if(s.tryBlock!=null) s.tryBlock=(CodeBlock)lowerStmt(s.tryBlock);
				for(CatchCause cc: s.catchCauses){
					if(cc!=null&&cc.block!=null) cc.block=(CodeBlock)lowerStmt(cc.block);
				}
				if(s.finallyBlock!=null) s.finallyBlock=(CodeBlock)lowerStmt(s.finallyBlock);
				return s;
			}
			case FUNC_DECL:{
				FunctionDecl fd=(FunctionDecl)n;
				if(fd.code!=null) fd.code.nodes=lowerStmts(fd.code.nodes);
				return fd;
			}
			case CONSTRUCTOR_DECL:
			case DESTRUCTOR_DECL:{
				// ConstructorFuncDecl/DestructorFuncDecl 不是 FunctionDecl 子类
				CodeBlock code;
				if(n instanceof ConstructorFuncDecl c) code=c.code;
				else if(n instanceof DestructorFuncDecl d) code=d.code;
				else code=null;
				if(code!=null) code.nodes=lowerStmts(code.nodes);
				return n;
			}
			case CLASS_DECL:
			case STRUCT_DECL:
			case INTERFACE_DECL:{
				// 类/结构体/接口声明：方法体、构造/析构函数体、接口默认方法体里
				// 都可能有 for-in（如 std 的 Iterable.forEach）—— 必须递归进去
				TypeInfo savedOwner=currentOwner;
				if(n instanceof ClassDecl cd){
					currentOwner=cd.name;
					for(ValueDeclStatement fld: cd.fields){
						lowerStmt(fld);
					}
					for(ConstructorFuncDecl c: cd.constructors){
						lowerStmt(c);
					}
					for(FunctionDecl m: cd.methods){
						lowerStmt(m);
					}
					if(cd.destructor!=null) lowerStmt(cd.destructor);
				}
				else if(n instanceof StructDecl sd){
					currentOwner=sd.name;
					for(ASTNode fld: sd.fields){
						lowerStmt(fld);
					}
					for(FunctionDecl m: sd.methods){
						lowerStmt(m);
					}
					if(sd.destructor!=null) lowerStmt(sd.destructor);
				}
				else if(n instanceof InterfaceDecl id){
					currentOwner=id.name;
					for(ValueDeclStatement sc: id.staticConstList){
						lowerStmt(sc);
					}
					for(FunctionDecl m: id.methods){
						lowerStmt(m);
					}
				}
				currentOwner=savedOwner;
				return n;
			}
			case LAMBDA_EXPR:{
				LambdaExpr le=(LambdaExpr)n;
				if(le.body!=null) le.body=lowerStmtOrExpr(le.body);
				return le;
			}
			case RETURN_STMT:{
				ReturnStatement s=(ReturnStatement)n;
				if(s.expr!=null) s.expr=lowerExpr(s.expr);
				return s;
			}
			case THROW_STMT:{
				ThrowStatement s=(ThrowStatement)n;
				if(s.expr!=null) s.expr=lowerExpr(s.expr);
				return s;
			}
			case DELETE_STMT:{
				DeleteStatement s=(DeleteStatement)n;
				if(s.expr!=null) s.expr=lowerExpr(s.expr);
				return s;
			}
			case VAR_STMT:{
				ValueDeclStatement s=(ValueDeclStatement)n;
				if(s.values!=null){
					for(ValueDeclarator vd: s.values){
						if(vd!=null&&vd.initializer!=null) vd.initializer=lowerExpr(vd.initializer);
					}
				}
				return s;
			}
			default:
				// 表达式语句（赋值/调用等）也可能内嵌 lambda
				return lowerExpr(n);
		}
	}
	/**
	 * 语句或表达式（lambda body 可能是任一形态）
	 */
	private ASTNode lowerStmtOrExpr(ASTNode n){
		if(n==null) return null;
		if(n instanceof CodeBlock){
			((CodeBlock)n).nodes=lowerStmts(((CodeBlock)n).nodes);
			return n;
		}
		if(n.getType()==ASTType.BLOCK) return lowerStmt(n);
		// lambda 的 expression body（-> expr 形式）：只做表达式级遍历
		return lowerExpr(n);
	}
	// ============================================================
	// 表达式遍历（只为深入 lambda 体内的 for-in）
	// ============================================================
	private ASTNode lowerExpr(ASTNode n){
		if(n==null) return null;
		switch(n.getType()){
			case EXPR_BINARY:{
				BinaryExpr be=(BinaryExpr)n;
				be.left=lowerExpr(be.left);
				be.right=lowerExpr(be.right);
				return be;
			}
			case EXPR_UNARY:{
				UnaryExpr ue=(UnaryExpr)n;
				ue.operand=lowerExpr(ue.operand);
				return ue;
			}
			case EXPR_TERNARY:{
				TernaryExpr te=(TernaryExpr)n;
				te.condition=lowerExpr(te.condition);
				te.trueExpr=lowerExpr(te.trueExpr);
				te.falseExpr=lowerExpr(te.falseExpr);
				return te;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)n;
				if(fc.callee!=null) fc.callee=lowerExpr(fc.callee);
				if(fc.args!=null&&fc.args.args!=null){
					List<ASTNode> args=fc.args.args;
					args.replaceAll(this::lowerExpr);
				}
				return fc;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)n;
				if(ma.object!=null) ma.object=lowerExpr(ma.object);
				return ma;
			}
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)n;
				se.array=lowerExpr(se.array);
				se.index=lowerExpr(se.index);
				return se;
			}
			case EXPR_NEW:{
				NewExpr ne=(NewExpr)n;
				if(ne.args!=null&&ne.args.args!=null){
					List<ASTNode> args=ne.args.args;
					args.replaceAll(this::lowerExpr);
				}
				return ne;
			}
			case STATIC_CAST:{
				StaticCast sc=(StaticCast)n;
				sc.expr=lowerExpr(sc.expr);
				return sc;
			}
			case LITERAL_ARRAY:{
				ArrayLiteral al=(ArrayLiteral)n;
				if(al.array!=null){
					al.array.replaceAll(this::lowerExpr);
				}
				return al;
			}
			case LAMBDA_EXPR:{
				return lowerStmt(n);
			}
			default:
				return n;
		}
	}
	// ============================================================
	// for-in 三路径
	// ============================================================
	/**
	 * 早期 lowering 在还不知道 iterableTarget 类型时，可能把数组 for-in 降成
	 * `var _fitN = arr.iterator(); for(; _fitN.hasNext();){ e = _fitN.next(); ... }`。
	 * S2.5 已知类型，若 arr 是字典数组名则改回规范的下标循环。
	 */
	private ForStatement lowerEarlyArrayIterator(ForStatement f){
		if(f==null||f.initializer==null||!(f.initializer instanceof ValueDeclStatement ivs)
		   ||ivs.values==null||ivs.values.size()!=1) return null;
		ValueDeclarator di=ivs.values.get(0);
		if(di==null||di.name==null||di.name.value==null||!di.name.value.startsWith("_fit")) return null;
		if(!(di.initializer instanceof FunctionCall itfc)
		   ||!(itfc.callee instanceof MemberAccessExpr itma)
		   ||itma.member==null) return null;
		String iteratorName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR);
		if(!iteratorName.equals(itma.member.value)) return null;
		ASTNode target=itma.object;
		String itType=NiuUuSemanticAnalyzerS2.inferExprType(dict,target);
		if(itType==null||"auto".equals(itType)) return null;
		String elem=arrayElementType(CodeUtil.normalizeTypeName(itType));
		if(elem==null) return null;
		// 条件必须是 `_fitN.hasNext()`，否则不是早期 for-in 产物
		if(!(f.condition instanceof FunctionCall hnfc)
		   ||!(hnfc.callee instanceof MemberAccessExpr hnma)
		   ||hnma.member==null
		   ||!symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_HAS_NEXT)
			.equals(hnma.member.value)) return null;
		if(!(f.body instanceof CodeBlock cb)||cb.nodes==null||cb.nodes.isEmpty()) return null;
		if(!(cb.nodes.get(0) instanceof ValueDeclStatement eds)
		   ||eds.values==null||eds.values.size()!=1) return null;
		ValueDeclarator de=eds.values.get(0);
		if(de==null||!(de.initializer instanceof FunctionCall nxfc)
		   ||!(nxfc.callee instanceof MemberAccessExpr nxma)
		   ||nxma.member==null
		   ||!symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_NEXT)
			.equals(nxma.member.value)) return null;

		String idx="_fi"+(++seq), len="_fj"+seq;
		ForStatement out=new ForStatement();
		out.setSourceIndex(f);
		ValueDeclStatement init=new ValueDeclStatement();
		init.setSourceIndex(f);
		ValueDeclarator vi=new ValueDeclarator();
		vi.name=ident(idx,f);
		vi.type=intType(f);
		vi.initializer=num("0",f);
		init.values.add(vi);
		ValueDeclarator vj=new ValueDeclarator();
		vj.name=ident(len,f);
		vj.type=intType(f);
		MemberAccessExpr ma=new MemberAccessExpr();
		ma.object=target;
		ma.member=ident("length",f);
		vj.initializer=ma;
		init.values.add(vj);
		out.initializer=init;
		out.condition=new BinaryExpr(ident(idx,f),"<",ident(len,f));
		out.condition.setSourceIndex(f);
		out.increment=new UnaryExpr("++",ident(idx,f),false);
		out.increment.setSourceIndex(f);

		SubscriptExpr sub=new SubscriptExpr();
		sub.array=target;
		sub.index=ident(idx,f);
		de.initializer=sub;
		CodeBlock body=new CodeBlock();
		body.setSourceIndex(f);
		body.nodes.add(eds);
		for(int i=1;i<cb.nodes.size();i++) body.nodes.add(cb.nodes.get(i));
		out.body=body;
		reparent(out,f);
		return out;
	}
	private TypeInfo intType(ASTNode src){
		TypeInfo t=new TypeInfo(ident("int",src));
		t.setSourceIndex(src);
		return t;
	}
	private ASTNode lowerForeach(ForEachStatement fe){
		ValueDeclStatement vds=fe.varDecl;
		ValueDeclarator vd=(vds!=null&&vds.values!=null&&!vds.values.isEmpty())
				?vds.values.get(0):null;
		if(vd==null||vd.name==null){
			error("for-in 缺少循环变量声明",fe);
			return fe;
		}
		String itType=null;
		if(fe.iterableTarget.getType()==ASTType.VALUE_THIS){
			// this 的类型 = 当前所属接口/类/结构体（模板形式名，如 Iterable<E>）
			itType=currentOwner!=null?CodeUtil.typeNameOf(dict,currentOwner):null;
		}
		if(itType==null) itType=inferIterType(fe.iterableTarget);
		if(itType==null||"auto".equals(itType)){
			error("for-in：无法确定迭代对象 "+src(fe.iterableTarget)+" 的类型（推断结果: "+itType+"）",fe);
			return fe;
		}
		itType=CodeUtil.normalizeTypeName(itType);
		// 1) 数组：T[] / Array<T>（栈上定长数组 typeNameOf 记为 T[]）
		String elem=arrayElementType(itType);
		if(elem!=null) return lowerArrayForeach(fe,vds,vd,elem);
		// 2) begin()/end() 迭代器（struct/class 都支持，优先于 Iterable）
		TypeSymbol ts=symbolTable.getType(CodeUtil.stripGenerics(itType));
		if(ts!=null&&findMethod(ts,"begin")!=null&&findMethod(ts,"end")!=null){
			return lowerBeginEndForeach(fe,vds,vd);
		}
		// 3) Iterable 接口（iterator()/hasNext()/next()）
		if(implementsIterable(ts)){
			return lowerIterableForeach(fe,vds,vd,ts,itType);
		}
		error("for-in：类型 "+itType+" 既不是数组，也没有 begin()/end() 方法，也没有实现 Iterable 接口",fe);
		return fe;
	}
	// ============================================================
	// 辅助
	// ============================================================
	/**
	 * 数组路径：for(var _i=0,_j=arr.length; _i<_j; _i++){ e=arr[_i]; body }
	 */
	private ASTNode lowerArrayForeach(ForEachStatement fe,ValueDeclStatement vds,ValueDeclarator vd,String elemType){
		String iv="_fi"+(++seq);
		String jv="_fj"+seq;
		ValueDeclStatement init=new ValueDeclStatement();
		init.setSourceIndex(fe);
		init.isConst=false;
		// var _i: int = 0
		ValueDeclarator di=new ValueDeclarator();
		di.setSourceIndex(fe);
		di.name=ident(iv,fe);
		di.type=new TypeInfo(ident("int",fe));
		di.initializer=num("0",fe);
		// var _j: int = arr.length（缓存长度）
		ValueDeclarator dj=new ValueDeclarator();
		dj.setSourceIndex(fe);
		dj.name=ident(jv,fe);
		dj.type=new TypeInfo(ident("int",fe));
		MemberAccessExpr len=new MemberAccessExpr();
		len.object=fe.iterableTarget;
		len.member=ident("length",fe);
		dj.initializer=len;
		init.values.add(di);
		init.values.add(dj);
		ForStatement f=new ForStatement();
		f.setSourceIndex(fe);
		f.initializer=init;
		f.condition=new BinaryExpr(ident(iv,fe),"<",ident(jv,fe));
		f.increment=new UnaryExpr("++",ident(iv,fe),false);
		// 循环变量：保留用户声明（const/类型注解/&），无注解时填元素类型
		//（帮 S4/IR 正确判断值语义与 ARC）
		ValueDeclStatement eds=new ValueDeclStatement();
		eds.setSourceIndex(fe);
		eds.isConst=vds.isConst;
		ValueDeclarator de=new ValueDeclarator();
		de.setSourceIndex(fe);
		de.name=vd.name;
		de.type=vd.type!=null?vd.type:new TypeInfo(ident(elemType,fe));
		SubscriptExpr sub=new SubscriptExpr();
		sub.array=fe.iterableTarget;
		sub.index=ident(iv,fe);
		de.initializer=sub;
		eds.values.add(de);
		f.body=wrapBody(fe.body,eds);
		reparent(f,fe);
		return f;
	}
	/**
	 * begin()/end() 路径：var _b=x.begin(),_e=x.end(); for(; _b!=_e; ++_b){ e=*_b; body }
	 */
	private ASTNode lowerBeginEndForeach(ForEachStatement fe,ValueDeclStatement vds,ValueDeclarator vd){
		String bv="_fb"+(++seq);
		String ev="_fe"+seq;
		ValueDeclStatement init=new ValueDeclStatement();
		init.setSourceIndex(fe);
		init.isConst=false;
		// var _b = x.begin()
		ValueDeclarator db=new ValueDeclarator();
		db.setSourceIndex(fe);
		db.name=ident(bv,fe);
		db.initializer=callOn(fe.iterableTarget,"begin",fe);
		// var _e = x.end()
		ValueDeclarator de2=new ValueDeclarator();
		de2.setSourceIndex(fe);
		de2.name=ident(ev,fe);
		de2.initializer=callOn(fe.iterableTarget,"end",fe);
		init.values.add(db);
		init.values.add(de2);
		ForStatement f=new ForStatement();
		f.setSourceIndex(fe);
		f.initializer=init;
		f.condition=new BinaryExpr(ident(bv,fe),"!=",ident(ev,fe));
		f.increment=new UnaryExpr("++",ident(bv,fe),true);
		// 循环变量：var e[: T] = *_b
		ValueDeclStatement eds=new ValueDeclStatement();
		eds.setSourceIndex(fe);
		eds.isConst=vds.isConst;
		ValueDeclarator de=new ValueDeclarator();
		de.setSourceIndex(fe);
		de.name=vd.name;
		de.type=vd.type;
		de.initializer=new UnaryExpr("*",ident(bv,fe),true);
		eds.values.add(de);
		f.body=wrapBody(fe.body,eds);
		reparent(f,fe);
		return f;
	}
	/**
	 * Iterable 路径：var _it=x.iterator(); for(; _it.hasNext();){ e=_it.next(); body }
	 */
	private ASTNode lowerIterableForeach(ForEachStatement fe,ValueDeclStatement vds,ValueDeclarator vd,TypeSymbol ts,
										 String itType){
		String iv="_fit"+(++seq);
		String elemType=iterableElementType(itType,ts);
		ValueDeclStatement init=new ValueDeclStatement();
		init.setSourceIndex(fe);
		init.isConst=false;
		ValueDeclarator di=new ValueDeclarator();
		di.setSourceIndex(fe);
		di.name=ident(iv,fe);
		String iteratorName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR);
		FunctionCall itCall=callOn(fe.iterableTarget,iteratorName,fe);
		// 合成的 iterator() 调用必须绑定 resolvedSymbol，否则 ArcOwnership 推不出返回类型
		// （Iterator<E> 引用），误判为非 birth-owned 而加一次 retain → 迭代器和循环尾的
		// release 配不上，多出的 +1 永久泄漏（ForeachTest 的 IntIter）。
		if(itCall.callee instanceof MemberAccessExpr ima&&ima.member!=null){
			FunctionSymbol itSym=findMethod(ts,iteratorName);
			if(itSym!=null) ima.member.resolvedSymbol=itSym;
		}
		di.initializer=itCall;
		// 迭代器变量显式定型 `Iterator<E→实参>`：只写 auto 时，跨模块方法链的返回类型
		// 会退化成 auto（C-11），`_it.next()` 就解析不出来了。
		if(elemType!=null){
			di.type=new TypeInfo(ident("Iterator<"+elemType+">",fe));
		}
		init.values.add(di);
		ForStatement f=new ForStatement();
		f.setSourceIndex(fe);
		f.initializer=init;
		// _it.hasNext()
		FunctionCall cond=new FunctionCall();
		MemberAccessExpr hm=new MemberAccessExpr();
		hm.object=ident(iv,fe);
		hm.member=ident(symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_HAS_NEXT),fe);
		cond.callee=hm;
		cond.args=new ArgumentList();
		f.condition=cond;
		f.increment=null;
		// 循环变量：const/var e[: T] = _it.next()
		// 无注解时不标类型：IR emitVarStmt 会按 next() 的返回类型（经模板替换）auto 推断，
		// S4 对无类型局部变量按引用处理，但 S4 标注目前不被 IR 消费，ARC 由 IR 按推断类型走。
		ValueDeclStatement eds=new ValueDeclStatement();
		eds.setSourceIndex(fe);
		eds.isConst=vds.isConst;
		ValueDeclarator de=new ValueDeclarator();
		de.setSourceIndex(fe);
		de.name=vd.name;
		// 用户没写类型时按推出来的元素类型定型（C-02：否则 e 是 auto，
		// print(e) / e.xxx 的解析都失败）
		de.type=vd.type!=null?vd.type:(elemType!=null?new TypeInfo(ident(elemType,fe)):null);
		FunctionCall next=new FunctionCall();
		MemberAccessExpr nm=new MemberAccessExpr();
		nm.object=ident(iv,fe);
		nm.member=ident(symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERATOR_NEXT),fe);
		next.callee=nm;
		next.args=new ArgumentList();
		de.initializer=next;
		eds.values.add(de);
		f.body=wrapBody(fe.body,eds);
		reparent(f,fe);
		return f;
	}
	/**
	 * 迭代对象类型推断：this → 当前所属接口/类；new 表达式 → 名字 + 模板实参
	 * （S2.inferExprType 的 EXPR_NEW 只取 name.value，会丢 `new Array&lt;int&gt;` 的
	 * &lt;int&gt;）；其余交给 S2.inferExprType（resolvedType/resolvedSymbol）。
	 */
	private String inferIterType(ASTNode expr){
		if(expr==null) return null;
		if(expr.getType()==ASTType.EXPR_NEW){
			NewExpr ne=(NewExpr)expr;
			if(ne.type==null||ne.type.name==null) return null;
			StringBuilder sb=new StringBuilder(ne.type.name.value);
			if(ne.type.isArr) sb.append("[]");
			if(ne.type.templateTypeName!=null&&!ne.type.templateTypeName.isEmpty()){
				sb.append("<");
				for(int i=0;i<ne.type.templateTypeName.size();i++){
					if(i>0) sb.append(", ");
					sb.append(ne.type.templateTypeName.get(i).name.value);
				}
				sb.append(">");
			}
			return sb.toString();
		}
		return NiuUuSemanticAnalyzerS2.inferExprType(dict,expr);
	}
	/**
	 * 把「循环变量声明」插到原 body 前面，返回 CodeBlock（原 body 是块则展开其语句）
	 */
	private CodeBlock wrapBody(ASTNode body,ValueDeclStatement eds){
		CodeBlock cb=new CodeBlock();
		cb.nodes=new ArrayList<>();
		cb.nodes.add(eds);
		if(body instanceof CodeBlock){
			CodeBlock b=(CodeBlock)body;
			b.nodes=lowerStmts(b.nodes);
			cb.nodes.addAll(b.nodes);
		}
		else if(body!=null){
			ASTNode lowered=lowerStmt(body);
			if(lowered instanceof CodeBlock){
				cb.nodes.addAll(((CodeBlock)lowered).nodes);
			}
			else{
				cb.nodes.add(lowered);
			}
		}
		return cb;
	}
	/**
	 * obj.name(args) —— 无参成员调用
	 */
	private FunctionCall callOn(ASTNode obj,String name,ASTNode src){
		FunctionCall fc=new FunctionCall();
		fc.setSourceIndex(src);
		MemberAccessExpr ma=new MemberAccessExpr();
		ma.object=obj;
		ma.member=ident(name,src);
		fc.callee=ma;
		fc.args=new ArgumentList();
		return fc;
	}
	private Identifier ident(String name,ASTNode src){
		Identifier id=new Identifier();
		id.value=name;
		id.setSourceIndex(src);
		return id;
	}
	private NumberLiteral num(String v,ASTNode src){
		NumberLiteral nl=new NumberLiteral(v);
		nl.setSourceIndex(src);
		return nl;
	}
	/**
	 * 新子树重新挂 parent（保持 setParent 链与 toSource/visit 一致）
	 */
	private void reparent(ASTNode newNode,ASTNode old){
		if(old!=null&&old.parent!=null) ASTUtil.setParentForNode(newNode,old.parent);
	}
	/**
	 * 数组类型 → 元素类型；非数组返回 null。T[] / Array<T>
	 */
	private String arrayElementType(String type){
		if(type==null) return null;
		if(type.endsWith("[]")) return type.substring(0,type.length()-2);
		// 数组类名走字典（class.array.name，默认 SharedArray），不硬编码 "Array"。
		String arrayName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);
		if(arrayName!=null&&type.startsWith(arrayName+"<")&&type.endsWith(">")){
			return type.substring(arrayName.length()+1,type.length()-1);
		}
		return null;
	}
	// ============================================================
	// 元素类型推导（C-02）
	// ============================================================
	/**
	 * 类型或其任一祖先接口实现 Iterable
	 */
	private boolean implementsIterable(TypeSymbol ts){
		if(ts==null) return false;
		if(symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_NAME).equals(ts.name)) return true;
		for(String iface: ts.interfaces){
			String base=CodeUtil.stripGenerics(iface);
			if(symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_NAME).equals(base)) return true;
			if(implementsIterable(symbolTable.getType(base))) return true;
		}
		return false;
	}
	/**
	 * 按原名找方法（TypeSymbol.methods 的键是 mangle 后的名字，只能遍历匹配），沿接口链向上
	 */
	private FunctionSymbol findMethod(TypeSymbol ts,String name){
		if(ts==null||name==null) return null;
		for(FunctionSymbol m: ts.methods.values()){
			if(m==null) continue;
			if(name.equals(m.originalName)||name.equals(m.name)) return m;
		}
		for(String iface: ts.interfaces){
			FunctionSymbol m=findMethod(symbolTable.getType(CodeUtil.stripGenerics(iface)),name);
			if(m!=null) return m;
		}
		return null;
	}
	private String src(ASTNode n){
		try{
			return n.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0);
		}catch(Exception e){
			return n.getType().name();
		}
	}
	/**
	 * 从容器实例类型名推出 for-in 元素类型：
	 * {@code ArrayList<int>} + {@code iterator(): Iterator<E>} → {@code int}。
	 * <p>
	 * 以前这里不给循环变量定型，{@code for(const e in list)} 的 e 退化成 auto，
	 * 后面 {@code print(e)} 的重载解析直接失败（worklog.md C-02）。
	 */
	private String iterableElementType(String itType,TypeSymbol ts){
		if(itType==null||ts==null) return null;
		FunctionSymbol it=findMethod(ts,symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ITERABLE_ITERATOR));
		if(it==null) return null;
		java.util.Map<String,String> subst=templateSubstOf(ts,itType);
		java.util.List<String> ia=typeArgsOf(substTypeName(it.returnType,subst));
		return ia.isEmpty()?null:ia.get(0);
	}
	private void error(String msg,ASTNode site){
		SemanticUtil.error(msg,site);
	}
}

