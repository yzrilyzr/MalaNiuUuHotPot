package yzrilyzr.loosoo;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Lint 侧对 AST 的只读辅助。刻意不依赖语义阶段（S1~S6）的副作用，
 * 因此同一套工具既能分析“原始 AST”，也能分析“语义 AST”。
 */
public final class LintAstUtil{
	public static final ToSourceConfig SRC_CFG=new ToSourceConfig();
	private LintAstUtil(){}
	/**
	 * 深度优先遍历，包含 root 自己，每个节点只回调一次。
	 * <p>
	 * 注意：不能直接用 {@code root.visit(v)} —— {@code ASTUtil.visitNodes} 会先调用
	 * {@code v.visit(child)}，再调用 {@code child.visit(v)}（后者内部又调一次
	 * {@code v.visit(child)}），普通 visitor 会把每个非根节点收集两次。
	 * {@link ASTNode#getChildren()} 正好只返回直接子节点，这里用它做无重复遍历。
	 */
	public static void walk(ASTNode root,Consumer<ASTNode> out){
		if(root==null||out==null) return;
		out.accept(root);
		for(ASTNode child: root.getChildren()){
			walk(child,out);
		}
	}
	public static void walkAll(List<? extends ASTNode> roots,Consumer<ASTNode> out){
		if(roots==null) return;
		for(ASTNode r: roots) walk(r,out);
	}
	public static String fileOf(ASTNode node){
		ASTNode root=rootOf(node);
		if(root instanceof NiuUuASTRoot r) return r.sourceName==null?"":r.sourceName;
		return "";
	}
	public static ASTNode rootOf(ASTNode node){
		ASTNode n=node;
		int guard=0;
		while(n!=null&&!(n instanceof NiuUuASTRoot)&&guard++<10000){
			n=n.parent;
		}
		return n;
	}
	// ============================================================
	// 类型名
	// ============================================================
	public static String typeName(TypeInfo t){
		if(t==null) return "auto";
		if(t.funcType!=null) return t.funcType.toSource(SRC_CFG,0).replaceAll("\\s+","");
		StringBuilder sb=new StringBuilder();
		sb.append(t.name==null?"auto":t.name.value);
		if(!t.templateTypeName.isEmpty()){
			sb.append('<');
			for(int i=0;i<t.templateTypeName.size();i++){
				if(i>0) sb.append(',');
				sb.append(typeName(t.templateTypeName.get(i)));
			}
			sb.append('>');
		}
		int ptr=t.ptrDepth>0?t.ptrDepth:(t.isRawPtr?1:0);
		for(int i=0;i<ptr;i++) sb.append('*');
		if(t.isRefer) sb.append('&');
		if(t.isArr){
			if(t.arrLen!=null){
				sb.append('[').append(t.arrLen.toSource(SRC_CFG,0)).append(']');
			}
			else{
				sb.append("[]");
			}
		}
		return sb.toString();
	}
	public static boolean isPointerOrRef(String type){
		return type!=null&&(type.endsWith("*")||type.endsWith("&"));
	}
	public static boolean isArrayType(String type){
		return type!=null&&type.endsWith("[]");
	}
	public static boolean isBoxedType(String type){
		String base=baseTypeName(type);
		throw new RuntimeException("todo");
		//return base!=null&&CodeUtil.isBoxedType(dict,base);
	}
	public static String baseTypeName(String type){
		if(type==null) return null;
		return CodeUtil.stripGenerics(type);
	}
	public static boolean isStringType(String type){
		String base=baseTypeName(type);
		return "String".equals(base);
	}
	public static boolean isVoidType(String type){
		return type==null||"void".equals(baseTypeName(type));
	}
	/**
	 * 能取到 null 的类型：对象引用、String、数组、装箱类型、指针。
	 */
	public static boolean isNullableType(String type){
		if(type==null) return true;
		if(isPrimitiveType(type)) return false;
		String base=baseTypeName(type);
		if(base==null||base.isEmpty()) return false;
		if("void".equals(base)||"auto".equals(base)) return true;
		return true;
	}
	public static boolean isPrimitiveType(String type){
		String base=baseTypeName(type);
		return base!=null&&CodeUtil.isPrimitiveType(CodeUtil.normalizeTypeName(base));
	}
	public static int primitiveSize(String type){
		String base=baseTypeName(type);
		if(base==null) return -1;
		int size=CodeUtil.sizeOfPrimitiveType(CodeUtil.normalizeTypeName(base));
		if(size>0) return size;
		return switch(base){
			case "String","Object","SharedPtr","WeakPtr","Array" -> 8;
			default -> -1;
		};
	}
	public static List<ASTNode> statementsOf(ASTNode body){
		if(body==null) return List.of();
		if(body instanceof CodeBlock b) return b.nodes;
		return List.of(body);
	}
	// ============================================================
	// 控制流：是否一定终止 / 是否包含本层 break
	// ============================================================
	public static boolean terminates(ASTNode stmt){
		if(stmt==null) return false;
		if(stmt instanceof ReturnStatement||stmt instanceof ThrowStatement
		   ||stmt instanceof BreakStatement||stmt instanceof ContinueStatement
		   ||stmt instanceof GoToStatement) return true;
		if(stmt instanceof CodeBlock b){
			for(ASTNode n: b.nodes){
				if(terminates(n)) return true;
			}
			return false;
		}
		if(stmt instanceof NiuUuASTRoot r){
			for(ASTNode n: r.nodes){
				if(terminates(n)) return true;
			}
			return false;
		}
		if(stmt instanceof IfStatement i){
			return i.thenPart!=null&&i.elsePart!=null
				   &&terminates(i.thenPart)&&terminates(i.elsePart);
		}
		if(stmt instanceof WhileStatement w){
			return ConstEval.isTrue(w.condition,null)&&!containsBreak(w);
		}
		if(stmt instanceof ForStatement f){
			boolean always=(f.condition==null)||ConstEval.isTrue(f.condition,null);
			return always&&!containsBreak(f);
		}
		if(stmt instanceof TryStatement t){
			if(t.finallyBlock!=null&&terminates(t.finallyBlock)) return true;
			if(t.tryBlock==null||!terminates(t.tryBlock)) return false;
			for(CatchCause c: t.catchCauses){
				if(c.block==null||!terminates(c.block)) return false;
			}
			return true;
		}
		if(stmt instanceof MatchExpr m){
			if(m.defaultValue==null) return false;
			for(MatchCase c: m.cases){
				if(c.value==null||!terminates(c.value)) return false;
			}
			return terminates(m.defaultValue);
		}
		return false;
	}
	/**
	 * 是否包含跳出**本层**循环的 break（嵌套循环里的 break 不算）。
	 */
	public static boolean containsBreak(ASTNode loop){
		if(loop==null) return false;
		boolean[] found={false};
		loop.visit(new ASTNodeVisitor(){
			@Override
			public boolean visit(ASTNode node){
				if(found[0]) return false;
				if(node==loop) return true;
				if(node instanceof ForStatement||node instanceof ForEachStatement
				   ||node instanceof WhileStatement){
					// 嵌套循环的 break 属于内层
					return false;
				}
				if(node instanceof BreakStatement){
					found[0]=true;
					return false;
				}
				return true;
			}
		});
		return found[0];
	}
	/**
	 * 当前节点是否位于循环体内（遇到函数/lambda 边界就停止）。
	 */
	public static boolean insideLoop(ASTNode node){
		for(ASTNode n=node;n!=null;n=n.parent){
			if(n instanceof ForStatement||n instanceof ForEachStatement
			   ||n instanceof WhileStatement) return true;
			if(n instanceof FunctionDecl||n instanceof ConstructorFuncDecl
			   ||n instanceof DestructorFuncDecl||n instanceof LambdaExpr) return false;
		}
		return false;
	}
	public static boolean insideLambdaBoundary(ASTNode node,ASTNode stop){
		for(ASTNode n=node;n!=null&&n!=stop;n=n.parent){
			if(n instanceof LambdaExpr) return true;
		}
		return false;
	}
	public static ASTNode enclosingLoop(ASTNode node){
		for(ASTNode n=node;n!=null;n=n.parent){
			if(n instanceof ForStatement||n instanceof ForEachStatement
			   ||n instanceof WhileStatement) return n;
			if(n instanceof FunctionDecl||n instanceof ConstructorFuncDecl
			   ||n instanceof DestructorFuncDecl||n instanceof LambdaExpr) return null;
		}
		return null;
	}
	// ============================================================
	// 表达式结构
	// ============================================================
	public static boolean isSameExpr(ASTNode a,ASTNode b){
		if(a==null||b==null) return false;
		return normalizedCode(a).equals(normalizedCode(b));
	}
	public static String normalizedCode(ASTNode node){
		return normalizedCode(sourceOf(node));
	}
	/**
	 * 去掉空白后的源码文本，用于重复代码比较。
	 */
	public static String normalizedCode(String code){
		if(code==null) return "";
		return code.replaceAll("\\s+","");
	}
	// ============================================================
	// 表达式文本 / 结构比较
	// ============================================================
	public static String sourceOf(ASTNode node){
		if(node==null) return "";
		return node.toSource(SRC_CFG,0);
	}
	public static boolean isAssignment(String op){
		return op!=null&&(op.equals("=")
						  ||op.equals("+=")||op.equals("-=")||op.equals("*=")||op.equals("/=")
						  ||op.equals("%=")||op.equals("&=")||op.equals("|=")||op.equals("^=")
						  ||op.equals("<<=")||op.equals(">>=")||op.equals(">>>="));
	}
	public static boolean isCompoundAssignment(String op){
		return op!=null&&!op.equals("=")&&op.endsWith("=")
			   &&!op.equals("==")&&!op.equals("!=")&&!op.equals("<=")&&!op.equals(">=");
	}
	public static String identifierOf(ASTNode n){
		if(n instanceof Identifier i) return i.value;
		return null;
	}
	public static List<ASTNode> directChildren(ASTNode node){
		if(node==null) return List.of();
		List<ASTNode> out=new ArrayList<>();
		node.visit(new ASTNodeVisitor(){
			@Override
			public boolean visit(ASTNode n){
				if(n==node) return true;
				out.add(n);
				return false;
			}
		});
		return out;
	}
	public static boolean isSyntheticName(String name){
		if(name==null||name.isEmpty()) return true;
		return name.startsWith("_")||name.startsWith("$")||name.startsWith("__niuuu")
			   ||name.contains("$")||name.startsWith("out__");
	}
	public static boolean isOperatorName(String name){
		return name!=null&&name.startsWith("operator");
	}
	public static String shortName(String s,int max){
		if(s==null) return "";
		s=s.replaceAll("\\s+"," ").trim();
		return s.length()<=max?s:s.substring(0,max)+"…";
	}
	public static String styleName(ASTType type){
		return type==null?"?":type.name();
	}
	/**
	 * Damerau-Levenshtein（含相邻换位）距离。拼写建议必须把 `lenght` → `length`
	 * 这类换位算作 1，否则最常见的拼写错误反而查不出来。
	 */
	public static int editDistance(String a,String b){
		if(a==null||b==null) return Integer.MAX_VALUE;
		int[] prevPrev=new int[b.length()+1];
		int[] prev=new int[b.length()+1];
		int[] cur=new int[b.length()+1];
		for(int j=0;j<=b.length();j++) prev[j]=j;
		for(int i=1;i<=a.length();i++){
			cur[0]=i;
			for(int j=1;j<=b.length();j++){
				int cost=a.charAt(i-1)==b.charAt(j-1)?0:1;
				cur[j]=Math.min(Math.min(cur[j-1]+1,prev[j]+1),prev[j-1]+cost);
				if(i>1&&j>1&&a.charAt(i-1)==b.charAt(j-2)
				   &&a.charAt(i-2)==b.charAt(j-1)){
					cur[j]=Math.min(cur[j],prevPrev[j-2]+1);
				}
			}
			int[] t=prevPrev;
			prevPrev=prev;
			prev=cur;
			cur=t;
		}
		return prev[b.length()];
	}
}
