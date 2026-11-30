package yzrilyzr.niuuu.parser;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.nodes.FunctionDecl;
import yzrilyzr.niuuu.parser.nodes.Modifier;
import yzrilyzr.niuuu.parser.nodes.Trivia;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public class ASTUtil{
	/**
	 * 不用加分号的
	 */
	public static boolean isIndependentStatement(ASTNode node){
		return switch(node.getType()){
			case BLOCK,IF_STMT,FOR_STMT,WHILE_STMT,FOR_EACH_STMT -> true;
			default -> false;
		};
	}
	public static void sortMethod(ArrayList<FunctionDecl> methods,boolean isDefaultPublic){
		methods.sort(Comparator.comparingInt((FunctionDecl f)->getModifierCompareScore(f,isDefaultPublic)).thenComparing(f->f.name.value)   // 同组内再按名称
		);
	}
	/**
	 * 值越小越靠前：public static < public < override < private static < private
	 * <p>
	 * - isDefaultPublic = true  ：省略访问修饰符 => public
	 * - isDefaultPublic = false ：省略访问修饰符 => private
	 * - override 一定隐含 public
	 */
	public static int getModifierCompareScore(FunctionDecl f,boolean isDefaultPublic){
		boolean hasPublic=false, hasPrivate=false, hasStatic=false, hasOverride=false;
		for(ASTNode n: f.modifiers){
			if(n.getType()!=ASTType.MODIFIER) continue;   // async 等暂不参与
			switch(((Modifier)n).name.toLowerCase()){
				case "public" -> hasPublic=true;
				case "private" -> hasPrivate=true;
				case "static" -> hasStatic=true;
				case "override" -> hasOverride=true;
			}
		}
		// === 第一步：补全隐式访问级别 ===
		boolean accessPublic;
		if(hasPublic) accessPublic=true;
		else if(hasPrivate) accessPublic=false;
		else if(hasOverride) accessPublic=true;              // override 一定是 public
		else accessPublic=isDefaultPublic;   // 无修饰符看默认规则
		// === 第二步：按优先级从高到低匹配 ===
		if(accessPublic&&hasStatic) return 0;   // public static
		if(hasOverride&&!hasPublic) return 2;   // override（未显式写 public）
		if(accessPublic) return 1;   // public（显式或隐式）
		if(hasStatic) return 3;   // private static
		return 4;                                  // private（显式或隐式）
	}
	/**
	 * 声明节点上是否带修饰符 —— 兼容两种形态：
	 * <ul>
	 *   <li>语义阶段（IR 前置之前）：{@code MODIFIER} 子节点还在列表里</li>
	 *   <li>IR 阶段：{@code ir.NiuUuASTToIRPrep} 已把子节点剥离，名字缓存在
	 *       {@link ASTNode#modifierFlags}</li>
	 * </ul>
	 * IR / 名字修饰必须用本方法，不要直接读 {@code modifiers} 列表。
	 */
	public static boolean hasModifierFlag(ASTNode node,String m){
		if(node==null) return false;
		if(node.modifierFlags!=null) return node.modifierFlags.contains(m);
		if(node instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl f) return hasModifier(f.modifiers,m);
		if(node instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclStatement v) return hasModifier(v.modifiers,m);
		if(node instanceof yzrilyzr.niuuu.parser.nodes.Parameter p) return hasModifier(p.modifiers,m);
		if(node instanceof yzrilyzr.niuuu.parser.nodes.TypeInfo p) return hasModifier(p.modifiers,m);
		return false;
	}
	public static boolean hasModifier(ArrayList<? extends ASTNode> modifiers,String m){
		for(ASTNode n: modifiers){
			if(n.getType()==ASTType.MODIFIER){
				if(Objects.equals(((Modifier)n).name,m)) return true;
			}
			else if(n.getType()==ASTType.ASYNC_MODIFIER){
				if("async".equals(m)) return true;
			}
		}
		return false;
	}
	public static void visitNodes(List<? extends ASTNode> nodes,ASTNodeVisitor v){
		if(nodes==null||nodes.isEmpty()) return;
		for(ASTNode n: nodes){
			if(v.visit(n)){
				n.visit(v);
			}
		}
	}
	public static void setParentForNode(ASTNode node,ASTNode newParent){
		if(node!=null) node.setParent(newParent);
	}
	public static void setParentForNodes(List<? extends ASTNode> nodes,ASTNode newParent){
		if(nodes==null||nodes.isEmpty()) return;
		for(ASTNode n: nodes){
			n.setParent(newParent);
		}
	}
	public static boolean isInSource(ASTNode node,int line,int col,boolean exactLine){
		Token tok=node.srcToken;
		if(tok==null) return false;
		if(exactLine){
			if(tok.sourceStartLine!=line||tok.sourceEndLine!=line){
				return false;
			}
			if(tok.sourceStartLineCol<=col&&tok.sourceEndLineCol>=col){
				return true;
			}
		}
		return tok.sourceStartLine<=line&&tok.sourceEndLine>=line&&tok.sourceStartLineCol<=col&&tok.sourceEndLineCol>=col;
	}
	public static boolean isLiteral(ASTNode expr){
		if(expr==null) return false;
		return switch(expr.getType()){
			case LITERAL_NUMBER,LITERAL_BOOL,LITERAL_CHAR,LITERAL_STRING,LITERAL_ARRAY,VALUE_NULL -> true;
			default -> false;
		};
	}
	// ASTUtil.java
	public static String wrapChild(ASTNode child,String childStr,int parentPrec,boolean parentRightAssoc,boolean isLeft){
		if(child==null) return "";
		int childPrec=child.getPrecedence();
		// 原子节点，永不需括号
		if(childPrec==Integer.MIN_VALUE) return childStr;
		// 子更松（数值更大）→ 加括号
		if(childPrec>parentPrec) return "("+childStr+")";
		// 子更紧 → 不加
		if(childPrec<parentPrec) return childStr;
		// 同级：父右结合时左子加括号；父左结合时右子加括号
		boolean needParen=isLeft==parentRightAssoc;
		return needParen?"("+childStr+")":childStr;
	}
	// ============================================================
	// 注释（Trivia）往返输出
	// ============================================================
	/**
	 * 按源码位置把注释交错输出到节点序列中，保证 toSource 往返不丢注释：
	 * - 注释起始行 < 节点起始行 → 在节点前独立行输出；
	 * - 注释起始行 == 节点起始行 → 作为该节点行尾注释输出；
	 * - 剩余注释（在最后节点之后）→ 末尾输出。
	 * 位置信息来自 Trivia.srcToken（解析时记录的 Token 行列）。
	 */
	public static void emitNodesWithComments(StringBuilder sb,List<Trivia> comments,List<ASTNode> nodes,ToSourceConfig cfg,int depth,NodeEmitter emitter){
		if(comments==null||comments.isEmpty()){
			if(nodes!=null){
				for(ASTNode n: nodes){
					emitter.emit(sb,n);
					sb.append("\n");
				}
			}
			return;
		}
		List<Trivia> cs=new ArrayList<>(comments);
		cs.sort(Comparator.comparingInt(ASTUtil::triviaLine));
		int ci=0;
		if(nodes!=null){
			for(int ni=0;ni<nodes.size();ni++){
				ASTNode n=nodes.get(ni);
				int line=n.srcToken!=null?n.srcToken.sourceStartLine:Integer.MAX_VALUE;
				while(ci<cs.size()&&triviaLine(cs.get(ci))<line){
					sb.append(cs.get(ci).toSource(cfg,depth)).append("\n");
					ci++;
				}
				// 节点文本先渲染到临时缓冲：行尾注释只能贴在**单行**节点后面。
				// 多行节点（if/while/for/try 等带语句块的）若把注释贴在末尾，
				// 重新解析时注释落在语句最后一行而不是起始行，第二轮输出就挪位，
				// AST round-trip 不对称（worklog.md C-13）。
				StringBuilder nodeBuf=new StringBuilder();
				emitter.emit(nodeBuf,n);
				sb.append(nodeBuf);
				// 行尾注释（与节点起始 token 同行）只贴在**同一行最后一个节点**后面：
				// 同一行多个声明（var a=1; var b=2; // c）时注释应归属最后一个节点 b，
				// 否则输出成 `var a=1; // c` + `var b=2;` —— 注释位置错乱。
				// 多行节点（if/while/for 等）不贴行尾：其 toSource 首行是 `if(cond)`，
				// 在其后插注释会破坏语句体语法；这类注释留作独立行输出（round-trip 稳定，C-13）。
				int nextLine=Integer.MAX_VALUE;
				if(ni+1<nodes.size()&&nodes.get(ni+1)!=null&&nodes.get(ni+1).srcToken!=null)
					nextLine=nodes.get(ni+1).srcToken.sourceStartLine;
				boolean lastOnLine=nextLine!=line;
				if(line>=0&&line!=Integer.MAX_VALUE&&lastOnLine&&nodeBuf.indexOf("\n")<0){
					while(ci<cs.size()&&triviaLine(cs.get(ci))==line){
						sb.append(" ").append(cs.get(ci).toSource(cfg,0));
						ci++;
					}
				}
				sb.append("\n");
			}
		}
		while(ci<cs.size()){
			sb.append(cs.get(ci).toSource(cfg,depth)).append("\n");
			ci++;
		}
	}
	private static int triviaLine(Trivia t){
		return t.srcToken!=null?t.srcToken.sourceStartLine:-1;
	}
	/**
	 * 类型体（class/struct/interface/enum）里解析到的注释是挂在**声明节点**上的，
	 * 而成员按 fields/constructors/methods 分组输出、方法还会 {@link #sortMethod} 重排。
	 * 这里按源码位置把每条注释绑定到"它后面最近的成员"，输出时跟着成员走：
	 * 成员重排后注释不会丢，也不会串到别的成员前面。
	 * <p>
	 * 绑定规则只认"成员起始位置严格晚于注释起始位置"（行、列）；找不到后续成员的
	 * 注释留在 {@link MemberComments#trailing}，在类型体末尾输出。
	 * 输出统一写成成员上方的独立注释行，第二轮 parse→toSource 仍绑定到同一成员。
	 */
	public static MemberComments planMemberComments(List<? extends Trivia> comments,List<? extends ASTNode> members){
		MemberComments plan=new MemberComments();
		if(comments==null||comments.isEmpty()) return plan;
		List<Trivia> cs=new ArrayList<>(comments);
		cs.sort(Comparator.comparingInt(ASTUtil::triviaLine).thenComparingInt(ASTUtil::triviaCol));
		for(Trivia c: cs){
			Token ct=c.srcToken;
			if(ct==null){
				plan.trailing.add(c);
				continue;
			}
			ASTNode best=null;
			if(members!=null){
				for(ASTNode m: members){
					if(m==null||m.srcToken==null) continue;
					if(!isBefore(ct,m.srcToken)) continue;
					if(best==null||isBefore(m.srcToken,best.srcToken)) best=m;
				}
			}
			if(best==null) plan.trailing.add(c);
			else plan.leading.computeIfAbsent(best,k->new ArrayList<>()).add(c);
		}
		return plan;
	}
	private static int triviaCol(Trivia t){
		return t.srcToken!=null?t.srcToken.sourceStartLineCol:-1;
	}
	// ============================================================
	// 类型体成员注释（C-61）
	// ============================================================
	private static boolean isBefore(Token a,Token b){
		if(a.sourceStartLine!=b.sourceStartLine) return a.sourceStartLine<b.sourceStartLine;
		return a.sourceStartLineCol<b.sourceStartLineCol;
	}
	/**
	 * 输出成员前先输出绑定到它的注释（plan）+ 成员节点自己携带的注释。
	 */
	public static void emitMemberLeading(StringBuilder sb,MemberComments plan,ASTNode member,ToSourceConfig cfg,int depth){
		if(plan!=null) emitCommentLines(sb,plan.forNode(member),cfg,depth);
		if(member!=null&&!member.comments.isEmpty()){
			emitCommentLines(sb,member.comments,cfg,depth);
		}
	}
	public static void emitCommentLines(StringBuilder sb,List<? extends Trivia> comments,ToSourceConfig cfg,int depth){
		if(comments==null||comments.isEmpty()) return;
		for(Trivia c: comments){
			sb.append(c.toSource(cfg,depth)).append("\n");
		}
	}
	public static void removeModifier(ASTNode node,String m){
		if(node==null) return;
		if(node.modifierFlags!=null){
			node.modifierFlags.remove(m);
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl f){
			removeModifier(f.modifiers,m);
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.ConstructorFuncDecl f){
			if(f.isPublicOrPrivate==null) return;
			if(m.equals("public")&&f.isPublicOrPrivate.name.equals("public")){
				f.isPublicOrPrivate=null;
			}
			if(m.equals("private")&&f.isPublicOrPrivate.name.equals("private")){
				f.isPublicOrPrivate=null;
			}
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclStatement v){
			removeModifier(v.modifiers,m);
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.Parameter p){
			removeModifier(p.modifiers,m);
		}
		if(node instanceof yzrilyzr.niuuu.parser.nodes.TypeInfo p){
			removeModifier(p.modifiers,m);
		}
	}
	public static void removeModifier(ArrayList<? extends ASTNode> modifiers,String m){
		for(ASTNode n: modifiers){
			if(n.getType()==ASTType.MODIFIER){
				if(((Modifier)n).name.equals(m)){
					modifiers.remove(n);
					break;
				}
			}
			else if(n.getType()==ASTType.ASYNC_MODIFIER){
				if("async".equals(m)){
					modifiers.remove(n);
					break;
				}
			}
		}
	}
	/**
	 * 节点输出回调：把节点追加到 sb（含它自己的结尾符号如 ';'，不含换行）。cfg/depth 由调用方捕获。
	 */
	public interface NodeEmitter{
		void emit(StringBuilder sb,ASTNode n);
	}
	/**
	 * 类型体（class/struct/interface/enum）里解析到的注释是挂在**声明节点**上的，
	 * 而成员按 fields/constructors/methods 分组输出、方法还会 {@link #sortMethod} 重排。
	 * 这里按源码位置把每条注释绑定到"它后面最近的成员"，输出时跟着成员走：
	 * 成员重排后注释不会丢，也不会串到别的成员前面。
	 * <p>
	 * 绑定规则只认"成员起始位置严格晚于注释起始位置"（行、列）；找不到后续成员的
	 * 注释留在 {@link MemberComments#trailing}，在类型体末尾输出。
	 * 输出统一写成成员上方的独立注释行，第二轮 parse→toSource 仍绑定到同一成员。
	 */
	public static final class MemberComments{
		public final java.util.Map<ASTNode,List<Trivia>> leading=new java.util.IdentityHashMap<>();
		public final List<Trivia> trailing=new ArrayList<>();
		public boolean isEmpty(){
			return leading.isEmpty()&&trailing.isEmpty();
		}
		public List<Trivia> forNode(ASTNode node){
			List<Trivia> l=leading.get(node);
			return l!=null?l:java.util.Collections.emptyList();
		}
	}
}
