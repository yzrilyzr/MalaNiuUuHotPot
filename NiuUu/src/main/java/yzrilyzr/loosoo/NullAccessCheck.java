package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.symbol.Symbol;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 空引用访问 / 不安全拆箱。做的是函数内、路径敏感的极简数据流：
 * <ul>
 *   <li>{@code var x = null;} 后直接 {@code x.foo()} → 空访问；</li>
 *   <li>{@code if (x == null) x.foo();} → 空访问；</li>
 *   <li>{@code if (x == null) return; x.foo();} → 不报告（路径已排除）；</li>
 *   <li>{@code Integer i; i + 1;} → 拆箱前未判空，建议 {@code i || 默认值}；</li>
 *   <li>{@code cast<int>(boxed)} → 强制 cast 拆箱。</li>
 * </ul>
 * 只报告“确定 / 极有可能”为 null 的访问；参数、字段等来源不明的引用视为
 * {@code UNKNOWN}，不产生噪音。
 */
public final class NullAccessCheck implements LintCheck{
	private static boolean isInstanceOf(String op){
		return "instanceof".equals(op)||"is".equals(op);
	}
	private static boolean isNullComparison(String op,ASTNode other){
		return ("==".equals(op)||"!=".equals(op))&&isNull(other);
	}
	private static ASTNode declOf(LintContext ctx,Identifier id){
		Symbol s=ctx.resolveSymbol(id);
		return s==null?null:s.declaration;
	}
	// ============================================================
	// 条件细化 / 状态合并
	// ============================================================
	private static Map<ASTNode,State> refine(Map<ASTNode,State> states,ASTNode cond,boolean wantTrue){
		Map<ASTNode,State> out=copy(states);
		refineInto(out,cond,wantTrue);
		return out;
	}
	private static void refineInto(Map<ASTNode,State> out,ASTNode cond,boolean wantTrue){
		if(cond==null) return;
		if(cond instanceof UnaryExpr u&&"!".equals(u.op)){
			refineInto(out,u.operand,!wantTrue);
			return;
		}
		if(cond instanceof BinaryExpr b){
			if("&&".equals(b.op)){
				if(wantTrue){
					refineInto(out,b.left,true);
					refineInto(out,b.right,true);
				}
				return;
			}
			if("||".equals(b.op)){
				if(!wantTrue){
					refineInto(out,b.left,false);
					refineInto(out,b.right,false);
				}
				return;
			}
			if("==".equals(b.op)||"!=".equals(b.op)){
				ASTNode idPart=null;
				boolean nullLeft=isNull(b.left);
				boolean nullRight=isNull(b.right);
				if(nullLeft&&!(b.right instanceof NullValue)) idPart=b.right;
				else if(nullRight&&!(b.left instanceof NullValue)) idPart=b.left;
				if(idPart==null) return;
				boolean equal=("==".equals(b.op));
				boolean isNullNow=equal==wantTrue;
				ASTNode decl=idPart instanceof Identifier id?declOfRaw(id):null;
				if(decl!=null) out.put(decl,isNullNow?State.NULL:State.NON_NULL);
				return;
			}
			if("instanceof".equals(b.op)&&wantTrue){
				ASTNode decl=b.left instanceof Identifier id?declOfRaw(id):null;
				if(decl!=null) out.put(decl,State.NON_NULL);
			}
		}
	}
	/**
	 * refine 是静态方法，没有 ctx；Identifier 的 resolvedSymbol 已足够。
	 */
	private static ASTNode declOfRaw(Identifier id){
		Symbol s=id.resolvedSymbol;
		return s==null?null:s.declaration;
	}
	private static boolean isNull(ASTNode e){
		return e instanceof NullValue;
	}
	private static Map<ASTNode,State> merge(Map<ASTNode,State> a,Map<ASTNode,State> b){
		Map<ASTNode,State> out=copy(a);
		for(Map.Entry<ASTNode,State> e: b.entrySet()){
			out.merge(e.getKey(),e.getValue(),NullAccessCheck::mergeState);
		}
		for(Map.Entry<ASTNode,State> e: a.entrySet()){
			if(!b.containsKey(e.getKey())) out.put(e.getKey(),State.UNKNOWN);
		}
		return out;
	}
	private static State mergeState(State a,State b){
		if(a==b) return a;
		return State.UNKNOWN;
	}
	private static Map<ASTNode,State> copy(Map<ASTNode,State> in){
		Map<ASTNode,State> out=new IdentityHashMap<>();
		out.putAll(in);
		return out;
	}
	@Override
	public String name(){
		return "null-access";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.semanticRoots){
			LintAstUtil.walk(root,node->{
				if(node instanceof FunctionDecl f){
					analyze(ctx,f,f.code,f.arguments);
				}
				else if(node instanceof ConstructorFuncDecl c){
					analyze(ctx,c,c.code,c.arguments);
				}
				else if(node instanceof DestructorFuncDecl d){
					analyze(ctx,d,d.code,null);
				}
				else if(node instanceof LambdaExpr l){
					analyze(ctx,l,l.body,l.parameterList);
				}
			});
		}
	}
	private void analyze(LintContext ctx,ASTNode owner,ASTNode body,ParameterList params){
		if(body==null) return;
		Map<ASTNode,State> states=new IdentityHashMap<>();
		if(params!=null){
			for(Parameter p: params.params){
				if(p.name!=null) states.put(p,State.UNKNOWN);
			}
		}
		processStatement(ctx,body,states);
	}
	// ============================================================
	// 语句
	// ============================================================
	private void processStatement(LintContext ctx,ASTNode stmt,Map<ASTNode,State> states){
		if(stmt==null) return;
		if(stmt instanceof CodeBlock b){
			for(ASTNode n: b.nodes) processStatement(ctx,n,states);
			return;
		}
		if(stmt instanceof ValueDeclStatement vd){
			for(ValueDeclarator d: vd.values){
				if(d.initializer!=null) visitExpr(ctx,d.initializer,states);
				if(d.name!=null) states.put(d,declarationState(ctx,d,states));
			}
			return;
		}
		if(stmt instanceof IfStatement s){
			visitExpr(ctx,s.condition,states);
			Map<ASTNode,State> thenStates=refine(states,s.condition,true);
			Map<ASTNode,State> elseStates=refine(states,s.condition,false);
			processStatement(ctx,s.thenPart,thenStates);
			if(s.elsePart!=null) processStatement(ctx,s.elsePart,elseStates);
			boolean thenEnds=LintAstUtil.terminates(s.thenPart);
			boolean elseEnds=s.elsePart!=null&&LintAstUtil.terminates(s.elsePart);
			if(thenEnds&&!elseEnds){
				states.clear();
				states.putAll(elseStates);
			}
			else if(elseEnds&&!thenEnds){
				states.clear();
				states.putAll(thenStates);
			}
			else if(s.elsePart==null&&thenEnds){
				states.clear();
				states.putAll(elseStates);
			}
			else{
				states.clear();
				states.putAll(merge(thenStates,elseStates));
			}
			return;
		}
		if(stmt instanceof WhileStatement s){
			visitExpr(ctx,s.condition,states);
			Map<ASTNode,State> body=refine(states,s.condition,true);
			processStatement(ctx,s.body,body);
			Map<ASTNode,State> after=refine(states,s.condition,false);
			states.clear();
			states.putAll(after);
			return;
		}
		if(stmt instanceof ForStatement s){
			processStatement(ctx,s.initializer,states);
			if(s.condition!=null) visitExpr(ctx,s.condition,states);
			Map<ASTNode,State> body=s.condition==null?copy(states):refine(states,s.condition,true);
			processStatement(ctx,s.body,body);
			if(s.condition!=null){
				Map<ASTNode,State> after=refine(states,s.condition,false);
				states.clear();
				states.putAll(after);
			}
			if(s.increment!=null) visitExpr(ctx,s.increment,states);
			return;
		}
		if(stmt instanceof ForEachStatement s){
			if(s.iterableTarget!=null) visitExpr(ctx,s.iterableTarget,states);
			if(s.varDecl!=null){
				for(ValueDeclarator d: s.varDecl.values){
					if(d.name!=null){
						String t=d.type==null?"auto":LintAstUtil.typeName(d.type);
						states.put(d,LintAstUtil.isPrimitiveType(t)?State.NON_NULL:State.UNKNOWN);
					}
				}
			}
			processStatement(ctx,s.body,states);
			return;
		}
		if(stmt instanceof TryStatement s){
			Map<ASTNode,State> tryStates=copy(states);
			processStatement(ctx,s.tryBlock,tryStates);
			for(CatchCause c: s.catchCauses){
				Map<ASTNode,State> cs=copy(states);
				if(c.args!=null){
					for(Parameter p: c.args.params){
						if(p.name!=null) cs.put(p,State.UNKNOWN);
					}
				}
				processStatement(ctx,c.block,cs);
				tryStates=merge(tryStates,cs);
			}
			if(s.finallyBlock!=null) processStatement(ctx,s.finallyBlock,tryStates);
			states.clear();
			states.putAll(tryStates);
			return;
		}
		if(stmt instanceof MatchExpr m){
			visitExpr(ctx,m.subject,states);
			for(MatchCase c: m.cases){
				Map<ASTNode,State> cs=copy(states);
				if(c.pattern!=null) visitExpr(ctx,c.pattern,cs);
				if(c.guard!=null) visitExpr(ctx,c.guard,cs);
				processStatement(ctx,c.value,cs);
				states.putAll(merge(states,cs));
			}
			if(m.defaultValue!=null) processStatement(ctx,m.defaultValue,states);
			return;
		}
		if(stmt instanceof ReturnStatement s){
			visitExpr(ctx,s.expr,states);
			return;
		}
		if(stmt instanceof ThrowStatement s){
			visitExpr(ctx,s.expr,states);
			return;
		}
		if(stmt instanceof DeleteStatement s){
			visitExpr(ctx,s.expr,states);
			return;
		}
		if(stmt instanceof BreakStatement||stmt instanceof ContinueStatement
		   ||stmt instanceof GoToStatement) return;
		visitExpr(ctx,stmt,states);
	}
	private State declarationState(LintContext ctx,ValueDeclarator d,Map<ASTNode,State> states){
		String type=d.type!=null?LintAstUtil.typeName(d.type):ctx.typeOf(d.initializer);
		if(LintAstUtil.isPrimitiveType(type)) return State.NON_NULL;
		if(d.initializer==null){
			return LintAstUtil.isNullableType(type)?State.UNKNOWN:State.NON_NULL;
		}
		return stateOf(ctx,d.initializer,states);
	}
	// ============================================================
	// 表达式
	// ============================================================
	private void visitExpr(LintContext ctx,ASTNode expr,Map<ASTNode,State> states){
		if(expr==null) return;
		if(expr instanceof MemberAccessExpr ma){
			State recv=stateOf(ctx,ma.object,states);
			if(recv==State.NULL){
				ctx.report(ma.object,LintRule.POSSIBLE_NULL_ACCESS,
						   "访问成员 '"+ma.member.value+"' 前没有判空：接收者很可能是 null");
			}
			visitExpr(ctx,ma.object,states);
			return;
		}
		if(expr instanceof SubscriptExpr sub){
			State arr=stateOf(ctx,sub.array,states);
			if(arr==State.NULL){
				ctx.report(sub.array,LintRule.POSSIBLE_NULL_ACCESS,
						   "下标访问前没有判空：数组/引用很可能是 null");
			}
			visitExpr(ctx,sub.array,states);
			visitExpr(ctx,sub.index,states);
			return;
		}
		if(expr instanceof FunctionCall call){
			if(call.callee instanceof Identifier id){
				State callee=stateOf(ctx,id,states);
				if(callee==State.NULL){
					ctx.report(id,LintRule.POSSIBLE_NULL_ACCESS,
							   "调用前没有判空：函数指针很可能是 null");
				}
			}
			visitExpr(ctx,call.callee,states);
			if(call.args!=null) for(ASTNode a: call.args.args) visitExpr(ctx,a,states);
			return;
		}
		if(expr instanceof BinaryExpr b){
			visitBinary(ctx,b,states);
			return;
		}
		if(expr instanceof UnaryExpr u){
			visitExpr(ctx,u.operand,states);
			if(("++".equals(u.op)||"--".equals(u.op))&&LintAstUtil.isBoxedType(
					ctx.typeOf(u.operand))){
				checkUnboxing(ctx,u.operand,states,"自增/自减");
			}
			if("&".equals(u.op)) return;
			return;
		}
		if(expr instanceof StaticCast cast){
			String target=LintAstUtil.typeName(cast.type);
			if(LintAstUtil.isPrimitiveType(target)&&LintAstUtil.isBoxedType(ctx.typeOf(cast.expr))){
				ctx.report(cast,LintRule.UNSAFE_UNBOXING,
						   "强制 cast 拆箱（cast<"+target+">(装箱值)）不会判空；建议使用 `x || 默认值` 安全拆箱");
			}
			visitExpr(ctx,cast.expr,states);
			return;
		}
		if(expr instanceof TernaryExpr t){
			visitExpr(ctx,t.condition,states);
			Map<ASTNode,State> trueStates=refine(states,t.condition,true);
			Map<ASTNode,State> falseStates=refine(states,t.condition,false);
			visitExpr(ctx,t.trueExpr,trueStates);
			visitExpr(ctx,t.falseExpr,falseStates);
			states.clear();
			states.putAll(merge(trueStates,falseStates));
			return;
		}
		if(expr instanceof TemplateStringLiteral t){
			for(ASTNode n: t.nodes) visitExpr(ctx,n,states);
			return;
		}
		if(expr instanceof LambdaExpr) return;   // 内部参数/状态独立，单独分析
		if(expr instanceof NewExpr n){
			if(n.args!=null) for(ASTNode a: n.args.args) visitExpr(ctx,a,states);
			return;
		}
		if(expr instanceof StructLiteral s){
			for(StructLiteralEntry e: s.entries){
				if(e.value!=null) visitExpr(ctx,e.value,states);
			}
			return;
		}
		for(ASTNode child: LintAstUtil.directChildren(expr)) visitExpr(ctx,child,states);
	}
	private void visitBinary(LintContext ctx,BinaryExpr b,Map<ASTNode,State> states){
		if("&&".equals(b.op)||"||".equals(b.op)){
			visitExpr(ctx,b.left,states);
			Map<ASTNode,State> branches=refine(states,b.left,"&&".equals(b.op));
			visitExpr(ctx,b.right,branches);
			return;
		}
		if(LintAstUtil.isAssignment(b.op)){
			boolean compound=LintAstUtil.isCompoundAssignment(b.op);
			if(compound){
				visitExpr(ctx,b.left,states);
				if(LintAstUtil.isBoxedType(ctx.typeOf(b.left))){
					checkUnboxing(ctx,b.left,states,"复合赋值");
				}
			}
			else{
				visitExpr(ctx,b.left,states);
			}
			visitExpr(ctx,b.right,states);
			State s=stateOf(ctx,b.right,states);
			if(b.left instanceof Identifier id){
				ASTNode decl=declOf(ctx,id);
				if(decl!=null) states.put(decl,compound?State.UNKNOWN:s);
			}
			else if(b.left instanceof MemberAccessExpr ma){
				visitExpr(ctx,ma.object,states);
			}
			return;
		}
		// 算术/比较：装箱操作数会被拆箱。instanceof 的右操作数是**类型名**
		// （Boolean/Integer…），不是装箱值，绝不能当拆箱检查。
		if(!isInstanceOf(b.op)
		   &&!isNullComparison(b.op,b.right)
		   &&!isNullComparison(b.op,b.left)){
			checkUnboxing(ctx,b.left,states,"算术/比较");
			checkUnboxing(ctx,b.right,states,"算术/比较");
		}
		visitExpr(ctx,b.left,states);
		visitExpr(ctx,b.right,states);
	}
	private void checkUnboxing(LintContext ctx,ASTNode expr,Map<ASTNode,State> states,String where){
		if(expr==null||!LintAstUtil.isBoxedType(ctx.typeOf(expr))) return;
		State s=stateOf(ctx,expr,states);
		if(s==State.NON_NULL) return;
		String name=expr instanceof Identifier id?id.value:LintAstUtil.shortName(
				LintAstUtil.sourceOf(expr),40);
		if(s==State.NULL){
			ctx.report(expr,LintRule.UNSAFE_UNBOXING,
					   where+"拆箱前没有判断 null：'"+name+"' 确定是 null；建议使用 `"+name+" || 默认值`");
		}
		else{
			ctx.report(expr,LintRule.UNSAFE_UNBOXING,
					   where+"拆箱前没有判断 null：'"+name+"' 可能为 null；建议使用 `"+name+" || 默认值` 安全拆箱");
		}
	}
	private State stateOf(LintContext ctx,ASTNode expr,Map<ASTNode,State> states){
		if(expr==null) return State.UNKNOWN;
		if(expr instanceof NullValue) return State.NULL;
		if(expr instanceof ThisValue||expr instanceof NewExpr||expr instanceof StringLiteral
		   ||expr instanceof TemplateStringLiteral||expr instanceof NumberLiteral
		   ||expr instanceof BooleanLiteral||expr instanceof CharLiteral
		   ||expr instanceof ArrayLiteral||expr instanceof StructLiteral
		   ||expr instanceof LambdaExpr) return State.NON_NULL;
		if(expr instanceof Identifier id){
			ASTNode decl=declOf(ctx,id);
			if(decl!=null) return states.getOrDefault(decl,State.UNKNOWN);
			String t=ctx.typeOf(id);
			return LintAstUtil.isPrimitiveType(t)?State.NON_NULL:State.UNKNOWN;
		}
		if(expr instanceof BinaryExpr b){
			if("||".equals(b.op)&&LintAstUtil.isBoxedType(ctx.typeOf(b.left))){
				return State.NON_NULL;   // x || fallback 是安全拆箱
			}
			if("+".equals(b.op)&&LintAstUtil.isStringType(ctx.typeOf(b))){
				return State.NON_NULL;
			}
			return State.UNKNOWN;
		}
		if(expr instanceof TernaryExpr t){
			return mergeState(stateOf(ctx,t.trueExpr,states),stateOf(ctx,t.falseExpr,states));
		}
		return State.UNKNOWN;
	}
	private enum State{
		UNKNOWN,
		NULL,
		NON_NULL
	}
}
