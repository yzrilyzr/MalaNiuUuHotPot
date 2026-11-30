package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.FieldSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * S2.6 —— 语义后 AST 降级：三元运算符 {@code a ? b : c} → if-else 控制流（if-else 块）。
 * <p>
 * IR 只吃"砖块"节点（见 {@code ir.NiuUuASTToIRChecker}），三元不是砖块 —— 它是控制流。
 * 本阶段在 S2（类型检查）/ S2.5（for-in）之后运行，把三元素降级成：
 * <pre>
 *   var __te1: T;            // 类型取三元的静态类型（表达式位置需要先有槽位）
 *   if (cond) { __te1 = b; } else { __te1 = c; }
 *   ... 用 __te1 替换原三元表达式 ...
 * </pre>
 * 语义要点：
 * <ul>
 *   <li>{@code cond} 先求值，两个分支只有一个求值（与三元语义一致）；</li>
 *   <li>嵌套三元递归处理，分支里的降级产物放在对应分支块内部；</li>
 *   <li>表达式所处语句需要的"前置语句"插在该语句之前（求值点在原位置）；</li>
 *   <li>{@code while (t ? a : b)} → {@code while(true){ <pre>; if(!c) break; body }}；</li>
 *   <li>{@code for(init; t?a:b; incr)} → 同上，{@code incr} 仍留在 for 的增量槽
 *       （{@code continue} 语义不变）。</li>
 * </ul>
 * 已知边界（明确报错，不静默错跑）：
 * <ul>
 *   <li>{@code for} 的增量表达式里出现三元 —— 挪进循环体会改变 {@code continue} 语义；</li>
 *   <li>字段初始化 / 构造初始化列表里出现三元 —— 没有语句上下文可插入前置语句；</li>
 *   <li>三元出现在 {@code &&}/{@code ||} 的右操作数里时，条件求值会提前到语句之前
 *       （短路失去惰性）。规范里的 {@code ?.} 糖产出的三元自带 null 守卫，行为不变。</li>
 * </ul>
 */
public class NiuUuSemanticTernaryLowering{
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	/**
	 * 合成临时变量唯一序号（__te1/__te2…）
	 */
	private int seq=0;
	private int rewritten=0;
	/**
	 * 当前 hoist 的根表达式是否直接作为语句（match 语句可省略 default）。
	 */
	private boolean matchStmtContext;
	private NiuUuSemanticTernaryLowering(ArrayList<NiuUuASTRoot> astRoots,
										 NiuUuSymbolTable symbolTable,Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	/**
	 * 在 S2.5 之后、S3 之前调用
	 */
	public static void lower(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,Logger logger){
		if(astRoots==null) return;
		new NiuUuSemanticTernaryLowering(astRoots,symbolTable,logger).run();
	}
	private static String stripGenerics(String t){
		if(t==null) return null;
		int lt=t.indexOf('<');
		return lt>=0?t.substring(0,lt):t;
	}
	private static ValueDeclStatement declare(String name,TypeInfo type,ASTNode init,ASTNode src){
		ValueDeclStatement d=new ValueDeclStatement();
		if(src!=null) d.setSourceIndex(src.srcToken);
		ValueDeclarator vd=new ValueDeclarator();
		if(src!=null) vd.setSourceIndex(src.srcToken);
		vd.name=ident(name,src);
		vd.name.resolvedType=type;
		vd.type=type;
		vd.initializer=init;
		d.values.add(vd);
		return d;
	}
	/**
	 * ?. 的缺失分支：VALUE_NULL 或 -1（?.length 的哨兵 `x==null ? -1 : x.length`）。
	 */
	private static boolean isNullishBranch(ASTNode e){
		if(e==null) return false;
		if(e.getType()==ASTType.VALUE_NULL) return true;
		return e instanceof UnaryExpr ue&&"-".equals(ue.op)
			   &&ue.operand instanceof NumberLiteral nl&&"1".equals(nl.value);
	}
	private static boolean isPrimitiveTypeName(String t){
		if(t==null) return false;
		String n=t.trim();
		return "int".equals(n)||"int8".equals(n)||"int16".equals(n)||"int32".equals(n)
			   ||"int64".equals(n)||"uint8".equals(n)||"uint16".equals(n)||"uint32".equals(n)
			   ||"uint64".equals(n)||"byte".equals(n)||"short".equals(n)||"long".equals(n)
			   ||"bool".equals(n)||"boolean".equals(n)||"char".equals(n)
			   ||"float".equals(n)||"double".equals(n)||"float32".equals(n)||"float64".equals(n);
	}
	private static boolean isBad(String t,NiuUuSymbolTable symbolTable){
		return t==null||"null".equals(t)||"auto".equals(t)||symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME).equals(t);
	}
	private static Identifier ident(String name,ASTNode src){
		Identifier id=new Identifier(name);
		if(src!=null) id.setSourceIndex(src.srcToken);
		return id;
	}
	private static ASTNode assign(String name,TypeInfo type,ASTNode value,ASTNode src){
		Identifier lhs=ident(name,src);
		lhs.resolvedType=type;
		BinaryExpr be=new BinaryExpr(lhs,"=",value);
		if(src!=null) be.setSourceIndex(src.srcToken);
		return be;
	}
	private static CodeBlock newBlock(){
		return new CodeBlock();
	}
	private static ASTNode newBreak(){
		return new BreakStatement();
	}
	private static void error(String msg,ASTNode at){
		throw new RuntimeException("[AST 降级] "+msg+"："
								   +(at!=null?at.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0):""));
	}
	private void run(){
		int before=count();
		if(before==0) return;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.nodes=lowerStmts(ast.nodes,null);
		}
		logger.i("语义分析","S2.6: 三元降级完成，改写 "+rewritten+"/"+before+" 处");
	}
	/**
	 * 安全拆箱 fallback：`X || fallback`。
	 * <ul>
	 *   <li>X 是 `?.` 链（parser 生成的三元，null 分支）：直接把 null 分支换成 fallback，
	 *       再走普通三元降级 → `cond ? fallback : value`；</li>
	 *   <li>X 是普通可空表达式（boxed/class）：先 `var __nz = X`，再
	 *       `(__nz == null) ? fallback : __nz`，保证 X 只求值一次。</li>
	 * </ul>
	 * 结果类型交给 {@link #ternaryType}：fallback 是 int 时临时变量为 int，
	 * 非空分支的 `int = Integer` 由 IR 赋值路径隐式拆箱。
	 */
	/**
	 * match 降级：`var __m = subject;` + 按 case 顺序的嵌套 if-else。
	 * 表达式形态生成结果临时变量；语句形态只执行分支值（可省略 default）。
	 */
	private int count(){
		int n=0;
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			java.util.concurrent.atomic.AtomicInteger c=new java.util.concurrent.atomic.AtomicInteger();
			ast.visit(node->{
				if(node.getType()==ASTType.EXPR_TERNARY) c.incrementAndGet();
				else if(node.getType()==ASTType.MATCH_EXPR) c.incrementAndGet();
				else if(node.getType()==ASTType.STRUCT_LITERAL) c.incrementAndGet();
				else if(node instanceof BinaryExpr be
						&&NiuUuSemanticAnalyzerS2.isSafeUnboxFallback(dict,be)) c.incrementAndGet();
				return true;
			});
			n+=c.get();
		}
		return n;
	}
	// ============================================================
	// 语句遍历：每条语句展开成「前置语句 + 自身」
	// ============================================================
	private List<ASTNode> lowerStmts(List<ASTNode> list,ASTNode owner){
		if(list==null) return null;
		List<ASTNode> out=new ArrayList<>(list.size());
		for(ASTNode n: list){
			if(n==null) continue;
			lowerStmt(n,out);
		}
		// 重建父子关系（新插入的语句块需要正确的 parent 链）
		if(owner!=null){
			for(ASTNode n: out){
				if(n!=null) n.setParent(owner);
			}
		}
		return out;
	}
	/**
	 * 单条语句 → 展开后的语句序列（追加到 out）
	 */
	private void lowerStmt(ASTNode n,List<ASTNode> out){
		if(n==null) return;
		switch(n.getType()){
			case BLOCK -> {
				CodeBlock cb=(CodeBlock)n;
				lowerBlock(cb);
				out.add(cb);
			}
			case IF_STMT -> {
				IfStatement s=(IfStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				s.condition=hoist(s.condition,pre);
				out.addAll(pre);
				s.thenPart=lowerBranch(s.thenPart);
				if(s.elsePart!=null) s.elsePart=lowerBranch(s.elsePart);
				out.add(s);
			}
			case WHILE_STMT -> {
				WhileStatement s=(WhileStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				ASTNode cond=hoist(s.condition,pre);
				ASTNode body=lowerBranch(s.body);
				if(pre.isEmpty()){
					s.condition=cond;
					s.body=body;
					out.add(s);
					return;
				}
				// while(cond) → while(true){ <pre>; if(!cond) break; body }
				WhileStatement nw=new WhileStatement();
				nw.setSourceIndex(s.srcToken);
				nw.condition=new BooleanLiteral(true);
				CodeBlock cb=newBlock();
				cb.nodes.addAll(pre);
				IfStatement brk=new IfStatement();
				brk.condition=new UnaryExpr("!",cond,true);
				CodeBlock thenB=newBlock();
				thenB.nodes.add(newBreak());
				brk.thenPart=thenB;
				cb.nodes.add(brk);
				cb.nodes.add(body);
				nw.body=cb;
				nw.setParent(s.parent);
				out.add(nw);
			}
			case FOR_STMT -> {
				ForStatement s=(ForStatement)n;
				// for-init 是语句位置：其中的三元前置语句放在 for 之前（只执行一次）
				List<ASTNode> preInit=new ArrayList<>();
				if(s.initializer!=null) s.initializer=hoistInStmt(s.initializer,preInit);
				out.addAll(preInit);
				List<ASTNode> preCond=new ArrayList<>();
				ASTNode cond=s.condition!=null?hoist(s.condition,preCond):null;
				// 增量槽里的三元无法插入语句（continue 语义），明确报错
				if(containsTernary(s.increment)){
					error("for 的增量表达式里不能出现三元运算符 a ? b : c（请先赋给临时变量再自增）",s.increment);
				}
				ASTNode body=lowerBranch(s.body);
				if(preCond.isEmpty()){
					s.condition=cond;
					s.body=body;
					out.add(s);
					return;
				}
				// for(init; cond; incr){body} → for(init; ; incr){ <preCond>; if(!cond) break; body }
				s.condition=null;
				CodeBlock cb=newBlock();
				cb.nodes.addAll(preCond);
				IfStatement brk=new IfStatement();
				brk.condition=new UnaryExpr("!",cond,true);
				CodeBlock thenB=newBlock();
				thenB.nodes.add(newBreak());
				brk.thenPart=thenB;
				cb.nodes.add(brk);
				cb.nodes.add(body);
				s.body=cb;
				out.add(s);
			}
			case TRY_STMT -> {
				// 注意：catch/finally 块必须**就地**降级，不能像普通语句那样追加到外层列表
				// （否则块会被搬到 catch 作用域外面，块里引用的 catch 变量就找不到了）
				TryStatement s=(TryStatement)n;
				if(s.tryBlock!=null) lowerBlock(s.tryBlock);
				for(CatchCause cc: s.catchCauses){
					if(cc!=null&&cc.block!=null) lowerBlock(cc.block);
				}
				if(s.finallyBlock!=null) lowerBlock(s.finallyBlock);
				out.add(s);
			}
			case RETURN_STMT -> {
				ReturnStatement s=(ReturnStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				s.expr=hoist(s.expr,pre);
				out.addAll(pre);
				out.add(s);
			}
			case THROW_STMT -> {
				ThrowStatement s=(ThrowStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				s.expr=hoist(s.expr,pre);
				out.addAll(pre);
				out.add(s);
			}
			case DELETE_STMT -> {
				DeleteStatement s=(DeleteStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				s.expr=hoist(s.expr,pre);
				out.addAll(pre);
				out.add(s);
			}
			case VAR_STMT -> {
				ValueDeclStatement s=(ValueDeclStatement)n;
				List<ASTNode> pre=new ArrayList<>();
				for(ValueDeclarator vd: s.values){
					if(vd!=null&&vd.initializer!=null) vd.initializer=hoist(vd.initializer,pre);
				}
				out.addAll(pre);
				out.add(s);
			}
			case FUNC_DECL,CONSTRUCTOR_DECL,DESTRUCTOR_DECL,CLASS_DECL,STRUCT_DECL,INTERFACE_DECL,ENUM_DECL -> {
				lowerMemberDecl(n);
				out.add(n);
			}
			default -> {
				// 表达式语句（赋值 / 调用）等；match 直接作语句时可省略 default
				List<ASTNode> pre=new ArrayList<>();
				boolean saved=matchStmtContext;
				matchStmtContext=n.getType()==ASTType.MATCH_EXPR;
				ASTNode e;
				try{
					e=hoist(n,pre);
				}finally{
					matchStmtContext=saved;
				}
				out.addAll(pre);
				out.add(e);
			}
		}
	}
	/**
	 * 就地降级一个块（不改动它在父节点里的位置）
	 */
	private void lowerBlock(CodeBlock cb){
		cb.nodes=lowerStmts(cb.nodes,cb);
	}
	/**
	 * if/while/for 的单语句体：展开后若多余一条，包成块
	 */
	private ASTNode lowerBranch(ASTNode body){
		if(body==null) return null;
		List<ASTNode> o=new ArrayList<>();
		lowerStmt(body,o);
		if(o.size()==1) return o.get(0);
		CodeBlock cb=newBlock();
		cb.nodes.addAll(o);
		return cb;
	}
	/**
	 * 类/结构体/接口/枚举：字段初始化器（无语句上下文）报错，方法体正常降级
	 */
	private void lowerMemberDecl(ASTNode n){
		if(n instanceof ClassDecl cd){
			for(ValueDeclStatement f: cd.fields) checkField(f);
			for(ConstructorFuncDecl c: cd.constructors) lowerFuncBody(c);
			for(FunctionDecl m: cd.methods) lowerFuncBody(m);
			if(cd.destructor!=null) lowerFuncBody(cd.destructor);
		}
		else if(n instanceof StructDecl sd){
			for(ASTNode f: sd.fields) checkField(f);
			for(FunctionDecl m: sd.methods) lowerFuncBody(m);
			if(sd.destructor!=null) lowerFuncBody(sd.destructor);
		}
		else if(n instanceof InterfaceDecl id){
			for(ValueDeclStatement sc: id.staticConstList) checkField(sc);
			for(FunctionDecl m: id.methods) lowerFuncBody(m);
		}
		else if(n instanceof EnumDecl ed){
			// 枚举成员是编译期常量（IDENTIFIER 或常量表达式），没有语句上下文
			for(ASTNode e: ed.enums){
				if(containsTernary(e)){
					error("枚举成员表达式里不能出现三元运算符",e);
				}
			}
		}
		else if(n instanceof FunctionDecl fd){
			lowerFuncBody(fd);
		}
	}
	private void lowerFuncBody(ASTNode fn){
		CodeBlock code;
		if(fn instanceof FunctionDecl fd) code=fd.code;
		else if(fn instanceof ConstructorFuncDecl c){
			for(InitializerEntry ie: c.initializers){
				if(ie!=null&&containsTernary(ie.expr)){
					error("构造初始化列表里不能出现三元运算符（没有语句上下文可插入 if-else）",ie.expr);
				}
			}
			code=c.code;
		}
		else if(fn instanceof DestructorFuncDecl d) code=d.code;
		else code=null;
		if(code!=null) code.nodes=lowerStmts(code.nodes,code);
	}
	/**
	 * 字段初始化器：没有语句上下文，出现三元即报错
	 */
	private void checkField(ASTNode f){
		if(f==null) return;
		if(f instanceof ValueDeclStatement vds){
			for(ValueDeclarator vd: vds.values){
				if(vd!=null&&containsTernary(vd.initializer)){
					error("字段初始化表达式里不能出现三元运算符（请移到构造函数体里）",vd.initializer);
				}
			}
		}
	}
	/**
	 * for-init 位置的语句：只把其中的表达式三元素提到 pre，语句本身保留
	 */
	private ASTNode hoistInStmt(ASTNode stmt,List<ASTNode> pre){
		if(stmt==null) return null;
		if(stmt instanceof ValueDeclStatement vds){
			for(ValueDeclarator vd: vds.values){
				if(vd!=null&&vd.initializer!=null) vd.initializer=hoist(vd.initializer,pre);
			}
			return vds;
		}
		return hoist(stmt,pre);
	}
	// ============================================================
	// 表达式：三元 → 临时变量 + if-else
	// ============================================================
	private ASTNode hoist(ASTNode e,List<ASTNode> pre){
		if(e==null) return null;
		if(e.getType()==ASTType.MATCH_EXPR){
			return hoistMatch((MatchExpr)e,pre);
		}
		if(e.getType()==ASTType.STRUCT_LITERAL){
			return hoistStructLiteral((StructLiteral)e,pre);
		}
		if(e instanceof BinaryExpr be&&"||".equals(be.op)
		   &&NiuUuSemanticAnalyzerS2.isSafeUnboxFallback(dict,be)){
			return hoistFallback(be,pre);
		}
		if(e.getType()==ASTType.EXPR_TERNARY){
			assert e instanceof TernaryExpr;
			return hoistTernary((TernaryExpr)e,pre);
		}
		switch(e.getType()){
			case EXPR_BINARY:{
				assert e instanceof BinaryExpr;
				BinaryExpr be=(BinaryExpr)e;
				be.left=hoist(be.left,pre);
				be.right=hoist(be.right,pre);
				return be;
			}
			case EXPR_UNARY:{
				assert e instanceof UnaryExpr;
				UnaryExpr ue=(UnaryExpr)e;
				ue.operand=hoist(ue.operand,pre);
				return ue;
			}
			case FUNC_CALL:{
				assert e instanceof FunctionCall;
				FunctionCall fc=(FunctionCall)e;
				fc.callee=hoist(fc.callee,pre);
				hoistArgs(fc.args,pre);
				return fc;
			}
			case MEMBER_ACCESS:{
				assert e instanceof MemberAccessExpr;
				MemberAccessExpr ma=(MemberAccessExpr)e;
				ma.object=hoist(ma.object,pre);
				return ma;
			}
			case SUBSCRIPT_EXPR:{
				assert e instanceof SubscriptExpr;
				SubscriptExpr se=(SubscriptExpr)e;
				se.array=hoist(se.array,pre);
				se.index=hoist(se.index,pre);
				return se;
			}
			case EXPR_NEW:{
				assert e instanceof NewExpr;
				NewExpr ne=(NewExpr)e;
				hoistArgs(ne.args,pre);
				return ne;
			}
			case STATIC_CAST:{
				assert e instanceof StaticCast;
				StaticCast sc=(StaticCast)e;
				sc.expr=hoist(sc.expr,pre);
				return sc;
			}
			case LITERAL_ARRAY:{
				assert e instanceof ArrayLiteral;
				ArrayLiteral al=(ArrayLiteral)e;
				if(al.array!=null){
					al.array.replaceAll(astNode->hoist(astNode,pre));
				}
				return al;
			}
			case LITERAL_JSON:{
				assert e instanceof JSONLiteral;
				JSONLiteral jl=(JSONLiteral)e;
				for(java.util.Map.Entry<Identifier,ASTNode> en: jl.map.entrySet()){
					en.setValue(hoist(en.getValue(),pre));
				}
				return jl;
			}
			case LITERAL_TEMPLATE_STRING:{
				assert e instanceof TemplateStringLiteral;
				TemplateStringLiteral ts=(TemplateStringLiteral)e;
				ts.nodes.replaceAll(astNode->hoist(astNode,pre));
				return ts;
			}
			case LAMBDA_EXPR:{
				assert e instanceof LambdaExpr;
				LambdaExpr le=(LambdaExpr)e;
				if(le.body!=null) le.body=lowerBranch(le.body);
				return le;
			}
			default:
				return e;
		}
	}
	private void hoistArgs(ArgumentList args,List<ASTNode> pre){
		if(args==null||args.args==null) return;
		args.args.replaceAll(e->hoist(e,pre));
	}
	/**
	 * 结构体字面量降级：`var __st: T;` + 按条目顺序的字段赋值。
	 * `...src` 按字段名展开（只展开 public 字段），重复字段 / 目标无该字段 = 编译错误。
	 */
	private ASTNode hoistStructLiteral(StructLiteral sl,List<ASTNode> pre){
		if(sl==null||sl.type==null) error("结构体字面量缺少类型",sl);
		String tn=CodeUtil.typeNameOf(dict,sl.type);
		TypeSymbol ts=tn!=null?symbolTable.getType(tn):null;
		if(ts==null&&sl.type.name!=null) ts=symbolTable.getType(sl.type.name.value);
		if(ts==null||!ts.isStruct){
			error("结构体字面量的类型不是 struct: "+tn,sl);
		}
		String st=ts.name;
		TypeInfo ti=CodeUtil.parseTypeString(st);
		String tmp="__st"+(++seq);
		pre.add(declare(tmp,ti,null,sl));
		Set<String> assigned=new LinkedHashSet<>();
		for(StructLiteralEntry e: sl.entries){
			if(e==null||e.value==null) continue;
			if(e.isSpread){
				String srcType=typeOf(e.value);
				TypeSymbol src=symbolTable.getType(stripGenerics(srcType));
				if(src==null||!src.isStruct){
					error("结构体展开的源不是 struct: "+srcType,e);
				}
				ASTNode srcVal=hoist(e.value,pre);
				String sp="__sp"+(++seq);
				pre.add(declare(sp,CodeUtil.parseTypeString(srcType),srcVal,e));
				for(FieldSymbol sf: src.fields.values()){
					if(!sf.isPublic) continue;
					FieldSymbol tf=ts.fields.get(sf.name);
					if(tf==null){
						error("结构体 "+st+" 没有可展开的字段 "+sf.name,e);
					}
					if(!assigned.add(tf.name)){
						error("结构体字面量字段重复: "+st+"."+tf.name,e);
					}
					Identifier srcUse=ident(sp,e);
					srcUse.resolvedType=CodeUtil.parseTypeString(srcType);
					MemberAccessExpr val=new MemberAccessExpr(srcUse,new Identifier(sf.name));
					val.member.resolvedSymbol=sf;
					val.member.resolvedType=CodeUtil.parseTypeString(sf.typeName);
					pre.add(assignField(tmp,tf,val,ti,e));
				}
			}
			else{
				if(e.name==null||e.name.value==null) continue;
				FieldSymbol f=ts.fields.get(e.name.value);
				if(f==null){
					error("结构体 "+st+" 没有字段 "+e.name.value,e);
				}
				List<ASTNode> preV=new ArrayList<>();
				ASTNode v=hoist(e.value,preV);
				pre.addAll(preV);
				if(!assigned.add(f.name)){
					error("结构体字面量字段重复: "+st+"."+f.name,e);
				}
				pre.add(assignField(tmp,f,v,ti,e));
			}
		}
		Identifier use=ident(tmp,sl);
		use.resolvedType=ti;
		return use;
	}
	private ASTNode assignField(String tmp,FieldSymbol f,ASTNode value,TypeInfo ownerTi,ASTNode src){
		Identifier use=ident(tmp,src);
		use.resolvedType=ownerTi;
		MemberAccessExpr ma=new MemberAccessExpr(use,new Identifier(f.name));
		ma.member.resolvedSymbol=f;
		ma.member.resolvedType=CodeUtil.parseTypeString(f.typeName);
		BinaryExpr be=new BinaryExpr(ma,"=",value);
		if(src!=null) be.setSourceIndex(src.srcToken);
		return be;
	}
	private ASTNode hoistMatch(MatchExpr me,List<ASTNode> pre){
		if(me==null||me.subject==null) error("match 缺少 subject",me);
		boolean statement=matchStmtContext;
		if(!statement&&me.defaultValue==null){
			error("match 作为表达式必须包含 default 分支",me);
		}
		String subjType=typeOf(me.subject);
		TypeInfo subjTi=CodeUtil.parseTypeString(subjType);
		ASTNode subject=hoist(me.subject,pre);
		String subjTmp="__match"+(++seq);
		pre.add(declare(subjTmp,subjTi,subject,me));
		Identifier subjUse=ident(subjTmp,me);
		subjUse.resolvedType=subjTi;
		String resTmp=null;
		TypeInfo resTi=null;
		if(!statement){
			resTi=CodeUtil.parseTypeString(matchType(me));
			resTmp="__matchv"+(++seq);
			pre.add(declare(resTmp,resTi,null,me));
		}
		CodeBlock defaultB=newBlock();
		if(me.defaultValue!=null){
			List<ASTNode> preD=new ArrayList<>();
			ASTNode dv=hoist(me.defaultValue,preD);
			defaultB.nodes.addAll(preD);
			defaultB.nodes.add(resTmp!=null?assign(resTmp,resTi,dv,me):dv);
		}
		ASTNode tail=defaultB;
		for(int i=me.cases.size()-1;i>=0;i--){
			MatchCase c=me.cases.get(i);
			if(c==null) continue;
			CodeBlock wrapper=newBlock();
			List<ASTNode> preC=new ArrayList<>();
			ASTNode cond;
			if(c.binding!=null){
				Identifier use=ident(subjTmp,c);
				use.resolvedType=subjTi;
				wrapper.nodes.add(declare(c.binding.value,subjTi,use,c));
				cond=hoist(c.guard,preC);
			}
			else{
				ASTNode pv=hoist(c.pattern,preC);
				Identifier use=ident(subjTmp,me);
				use.resolvedType=subjTi;
				cond=new BinaryExpr(use,"==",pv);
			}
			wrapper.nodes.addAll(preC);
			CodeBlock thenB=newBlock();
			List<ASTNode> preV=new ArrayList<>();
			ASTNode val=hoist(c.value,preV);
			thenB.nodes.addAll(preV);
			thenB.nodes.add(resTmp!=null?assign(resTmp,resTi,val,c):val);
			IfStatement ifs=new IfStatement();
			ifs.setSourceIndex(c.srcToken);
			ifs.condition=cond;
			ifs.thenPart=thenB;
			ifs.elsePart=tail;
			wrapper.nodes.add(ifs);
			tail=wrapper;
		}
		pre.add(tail);
		rewritten++;
		Identifier result=ident(resTmp!=null?resTmp:subjTmp,me);
		result.resolvedType=resTmp!=null?resTi:subjTi;
		return result;
	}
	private String typeOf(ASTNode n){
		String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,n);
		if(t==null||"null".equals(t)||"auto".equals(t)||"void".equals(t))
			return symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		return t;
	}
	private String matchType(MatchExpr me){
		String result=null;
		List<ASTNode> vals=new ArrayList<>();
		for(MatchCase c: me.cases) if(c!=null&&c.value!=null) vals.add(c.value);
		if(me.defaultValue!=null) vals.add(me.defaultValue);
		for(ASTNode v: vals){
			if(v==null||v.getType()==ASTType.VALUE_NULL) continue;
			String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,v);
			if(t==null||"null".equals(t)||"auto".equals(t)||"void".equals(t)) continue;
			if(result==null){
				result=t;
				continue;
			}
			if(result.equals(t)) continue;
			String w=CodeUtil.numericWider(result,t);
			if(w!=null){
				result=w;
				continue;
			}
			return symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		}
		return result!=null?result:symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
	}
	/**
	 * fallback 类型必须与预期访问类型（?. 链的非缺失分支）一致，且不得隐式装箱：
	 * `int = obj?.intProp || Integer值` 这类装箱/拆箱转换必须报错，要求显式写对应类型。
	 */
	private void checkFallbackType(ASTNode presentBranch,ASTNode fallback,ASTNode at){
		if(presentBranch==null||fallback==null) return;
		String expected=NiuUuSemanticAnalyzerS2.inferExprType(dict,presentBranch);
		String actual=NiuUuSemanticAnalyzerS2.inferExprType(dict,fallback);
		if(expected==null||actual==null||"auto".equals(expected)||"auto".equals(actual)) return;
		String e=yzrilyzr.mala.CodeUtil.normalizeTypeName(expected);
		String a=yzrilyzr.mala.CodeUtil.normalizeTypeName(actual);
		if(e.equals(a)) return;
		// 数值拓宽允许（int fallback 给 long 预期等），但装箱类型（Integer/Boolean/…）
		// 与 primitive 互转不允许——必须写对应类型，不得隐式装箱/拆箱。
		boolean eBoxed=yzrilyzr.mala.CodeUtil.isBoxedType(dict,e);
		boolean aBoxed=yzrilyzr.mala.CodeUtil.isBoxedType(dict,a);
		boolean ePrim=isPrimitiveTypeName(e), aPrim=isPrimitiveTypeName(a);
		if((eBoxed&&aPrim)||(ePrim&&aBoxed))
			error("安全访问 fallback 类型必须是预期访问类型 "+e+"（不得隐式装箱/拆箱），实际是 "+a
				  +"（可写成 `expr || "+fallback.toSource(new yzrilyzr.niuuu.parser.ToSourceConfig(),0)+"` 的对应类型）",at);
	}
	private ASTNode hoistFallback(BinaryExpr be,List<ASTNode> pre){
		ASTNode left=be.left;
		if(left instanceof TernaryExpr te){
			boolean replaced=false;
			// 缺失分支：null（?.成员/?.[]）或 -1（?.length 哨兵）——都替换成 fallback。
			if(isNullishBranch(te.trueExpr)){
				checkFallbackType(te.falseExpr,be.right,be);
				te.trueExpr=be.right;
				te.trueExpr.setParent(te);
				replaced=true;
			}
			else if(isNullishBranch(te.falseExpr)){
				checkFallbackType(te.trueExpr,be.right,be);
				te.falseExpr=be.right;
				te.falseExpr.setParent(te);
				replaced=true;
			}
			if(replaced){
				rewritten++;
				return hoistTernary(te,pre);
			}
		}
		String ltRaw=NiuUuSemanticAnalyzerS2.inferExprType(dict,left);
		String lt=ltRaw!=null&&ltRaw.endsWith("&")
				?ltRaw.substring(0,ltRaw.length()-1):ltRaw;
		if(lt==null) lt=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		TypeInfo ti=CodeUtil.parseTypeString(lt);
		String tmp="__nz"+(++seq);
		// var __nzN: LeftType = X;
		ValueDeclStatement decl=new ValueDeclStatement();
		decl.setSourceIndex(be.srcToken);
		ValueDeclarator vd=new ValueDeclarator();
		vd.setSourceIndex(be.srcToken);
		vd.name=ident(tmp,be);
		vd.name.resolvedType=ti;
		vd.type=ti;
		vd.initializer=left;
		decl.values.add(vd);
		pre.add(decl);
		// (__nzN == null) ? fallback : __nzN
		Identifier condUse=ident(tmp,be);
		condUse.resolvedType=ti;
		NullValue nv=new NullValue();
		nv.setSourceIndex(be.srcToken);
		BinaryExpr cond=new BinaryExpr(condUse,"==",nv);
		Identifier falseUse=ident(tmp,be);
		falseUse.resolvedType=ti;
		TernaryExpr te=new TernaryExpr(cond,be.right,falseUse);
		te.setSourceIndex(be.srcToken);
		rewritten++;
		return hoistTernary(te,pre);
	}
	private ASTNode hoistTernary(TernaryExpr te,List<ASTNode> pre){
		ASTNode cond=hoist(te.condition,pre);
		List<ASTNode> preT=new ArrayList<>();
		List<ASTNode> preF=new ArrayList<>();
		ASTNode tv=hoist(te.trueExpr,preT);
		ASTNode fv=hoist(te.falseExpr,preF);
		String type=ternaryType(te);
		String tmp="__te"+(++seq);
		rewritten++;
		// var __teN: T;（表达式位置先占槽位，分支里各自赋值）
		// 注意：S1/S2 已经跑完，合成节点不会被再绑定 —— 必须自己把 resolvedType
		// 挂上，否则 IR 的实参推断会拿到「未绑」的标识符（选择不到重载）。
		TypeInfo declType=type!=null?CodeUtil.parseTypeString(type):null;
		ValueDeclStatement decl=new ValueDeclStatement();
		decl.setSourceIndex(te.srcToken);
		ValueDeclarator vd=new ValueDeclarator();
		vd.setSourceIndex(te.srcToken);
		vd.name=ident(tmp,te);
		vd.type=declType;
		vd.name.resolvedType=declType;
		decl.values.add(vd);
		pre.add(decl);
		// if(cond){ <preT>; __teN = tv } else { <preF>; __teN = fv }
		IfStatement ifs=new IfStatement();
		ifs.setSourceIndex(te.srcToken);
		ifs.condition=cond;
		CodeBlock thenB=newBlock();
		thenB.nodes.addAll(preT);
		thenB.nodes.add(assign(tmp,declType,tv,te));
		ifs.thenPart=thenB;
		CodeBlock elseB=newBlock();
		elseB.nodes.addAll(preF);
		elseB.nodes.add(assign(tmp,declType,fv,te));
		ifs.elsePart=elseB;
		pre.add(ifs);
		Identifier use=ident(tmp,te);
		use.resolvedType=type!=null?CodeUtil.parseTypeString(type):null;
		return use;
	}
	/**
	 * 三元的静态类型名：优先 S2 的推断（null 分支不参与定型），退化取任一分支
	 */
	private String ternaryType(TernaryExpr te){
		// `a?.b` 的糖是 `a == null ? null : a.b`：null 分支若参与定型会得到 Object，
		// 必须跳过，否则临时变量是 Object，下游（如 assertEqual(int)）选不到重载。
		boolean nullishTrue=isNullish(te.trueExpr);
		boolean nullishFalse=isNullish(te.falseExpr);
		String t=nullishTrue?null:branchType(te.trueExpr,symbolTable);
		String f=nullishFalse?null:branchType(te.falseExpr,symbolTable);
		if(isBad(t,symbolTable)) t=null;
		if(isBad(f,symbolTable)) f=null;
		String objectName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		// `a?.b` 的 null 分支与 primitive 分支配对时，结果必须装箱成 Object：
		// primitive 槽（int32 等，I32）存不下 null/装箱对象指针，IR 按窄宽度 load 会
		// 截断指针后错误二次装箱 → 泄漏/崩溃（SafeChainProbe 的 __te8）。
		if(nullishTrue||nullishFalse){
			if(isPrimitiveTypeName(t)) return objectName;
			if(isPrimitiveTypeName(f)) return objectName;
		}
		if(t!=null) return t;
		if(f!=null) return f;
		return objectName;
	}
	/**
	 * 分支的静态类型：S2 的推断 + 下标表达式的元素类型兜底（S2 未覆盖 SUBSCRIPT）
	 */
	private String branchType(ASTNode n,NiuUuSymbolTable symbolTable){
		String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,n);
		if(!isBad(t,symbolTable)) return t;
		if(n instanceof SubscriptExpr se){
			String at=NiuUuSemanticAnalyzerS2.inferExprType(dict,se.array);
			String elem=elementTypeOf(at);
			if(elem!=null) return elem;
		}
		return t;
	}
	private String elementTypeOf(String arrayType){
		if(arrayType==null) return null;
		String at=CodeUtil.normalizeTypeName(arrayType);
		if(at.endsWith("[]")) return at.substring(0,at.length()-2);
		String arrayPrefix=dict.req(StdTranslateDict.K_ARRAY_NAME)+"<";
		if(at.startsWith(arrayPrefix)&&at.endsWith(">")){
			return at.substring(arrayPrefix.length(),at.length()-1);
		}
		return null;
	}
	private boolean isNullish(ASTNode n){
		if(n==null) return true;
		if(n.getType()==ASTType.VALUE_NULL) return true;
		String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,n);
		return "null".equals(t);
	}
	// ============================================================
	// 小工具
	// ============================================================
	private boolean containsTernary(ASTNode n){
		if(n==null) return false;
		java.util.concurrent.atomic.AtomicBoolean found=new java.util.concurrent.atomic.AtomicBoolean();
		n.visit(node->{
			if(node.getType()==ASTType.EXPR_TERNARY||node.getType()==ASTType.MATCH_EXPR
			   ||node.getType()==ASTType.STRUCT_LITERAL) found.set(true);
			return !found.get();
		});
		return found.get();
	}
}
