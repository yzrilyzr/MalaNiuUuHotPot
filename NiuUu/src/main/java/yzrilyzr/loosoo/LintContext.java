package yzrilyzr.loosoo;
import yzrilyzr.ast.Token;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.MalaProjectInfo;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一次 Lint 运行的只读上下文：AST、源码、符号表、项目信息与报告出口。
 * <p>
 * 语义 AST 与原始 AST 分开保存：
 * <ul>
 *   <li>语义 AST：S1/S2 之后，Identifier 带 resolvedSymbol / resolvedType；</li>
 *   <li>原始 AST：AST Lowering 之前，保留源码里真实写出的 for-in / 注释 / 控制流。</li>
 * </ul>
 */
public final class LintContext{
	private static final Map<String,CachedRaw> RAW_CACHE=new ConcurrentHashMap<>();
	public final List<NiuUuASTRoot> semanticRoots;
	public final Map<String,NiuUuASTRoot> rawRoots;
	public final Map<String,String> sources;
	public final NiuUuSymbolTable symbols;
	public final ProjectScope projectScope;
	public final MalaProjectInfo project;
	public final LintConfig config;
	public final LintReport report;
	public final Logger logger;
	private final Set<String> emitted=new HashSet<>();
	private volatile Map<String,ConstEval.Value> rawConsts;
	public LintContext(List<NiuUuASTRoot> semanticRoots,
					   Map<String,NiuUuASTRoot> rawRoots,
					   Map<String,String> sources,
					   NiuUuSymbolTable symbols,
					   ProjectScope projectScope,
					   MalaProjectInfo project,
					   LintConfig config,
					   LintReport report,
					   Logger logger){
		this.semanticRoots=semanticRoots==null?List.of():semanticRoots;
		this.rawRoots=rawRoots==null?Map.of():rawRoots;
		this.sources=sources==null?Map.of():sources;
		this.symbols=symbols;
		this.projectScope=projectScope;
		this.project=project;
		this.config=config==null?LintConfig.defaults():config;
		this.report=report==null?new LintReport():report;
		this.logger=logger;
	}
	private static String elementTypeOfArray(String type){
		if(type==null) return null;
		String t=type;
		int lt=t.indexOf('<');
		if(lt>0&&t.endsWith(">")){
			String outer=t.substring(0,lt);
			if("Array".equals(outer)) return t.substring(lt+1,t.length()-1);
		}
		if(t.endsWith("[]")) return t.substring(0,t.length()-2);
		int lb=t.lastIndexOf('[');
		if(lb>0&&t.endsWith("]")) return t.substring(0,lb);
		return null;
	}
	private static String wider(String a,String b){
		if(a==null) return b;
		if(b==null) return a;
		String ab=LintAstUtil.baseTypeName(a);
		String bb=LintAstUtil.baseTypeName(b);
		if(ab==null) return b;
		if(bb==null) return a;
		if(ab.equals(bb)) return a;
		int ra=rank(ab);
		int rb=rank(bb);
		// 装箱 + 基本类型：拆箱后按基本类型参与运算
		if(ra<0&&rb>=0&&LintAstUtil.isBoxedType(a)) return b;
		if(rb<0&&ra>=0&&LintAstUtil.isBoxedType(b)) return a;
		if(ra<0||rb<0) return a;
		return ra>=rb?a:b;
	}
	private static int rank(String base){
		return switch(CodeUtil.normalizeTypeName(base)){
			case "int8" -> 1;
			case "uint8" -> 2;
			case "int16" -> 3;
			case "uint16" -> 4;
			case "char" -> 5;
			case "int32" -> 6;
			case "uint32" -> 7;
			case "int64" -> 8;
			case "uint64" -> 9;
			case "float32" -> 10;
			case "float64" -> 11;
			default -> -1;
		};
	}
	// ============================================================
	// LSP 辅助：按内容缓存原始 AST，避免每次 didChange 重解析整个项目
	// ============================================================
	public static NiuUuASTRoot rawAst(String file,String content,boolean cache){
		if(content==null) return null;
		int hash=content.hashCode();
		if(cache){
			CachedRaw c=RAW_CACHE.get(file);
			if(c!=null&&c.hash==hash) return c.root;
		}
		try{
			NiuUuASTRoot root=new yzrilyzr.niuuu.parser.NiuUuASTParser(content).parse();
			root.sourceName=file;
			if(cache) RAW_CACHE.put(file,new CachedRaw(hash,root));
			return root;
		}catch(Exception e){
			return null;
		}
	}
	public static void clearRawCache(){
		RAW_CACHE.clear();
	}
	public NiuUuSymbolTable symbols(){
		return symbols;
	}
	public ProjectScope projectScope(){
		return projectScope;
	}
	public NiuUuASTRoot rawRoot(String file){
		return rawRoots.get(file);
	}
	public void report(ASTNode node,LintRule rule,String message){
		report(node,rule,rule.defaultSeverity,message);
	}
	public void report(ASTNode node,LintRule rule,LintSeverity severity,String message){
		if(!config.isEnabled(rule)) return;
		String file=LintAstUtil.fileOf(node);
		reportAt(file,lineOf(node),columnOf(node),rule,severity,message);
	}
	public void reportAt(String file,int line,int column,LintRule rule,LintSeverity severity,
						 String message){
		if(!config.isEnabled(rule)) return;
		line=Math.max(1,line);
		column=Math.max(1,column);
		String key=file+"\u0000"+line+"\u0000"+column+"\u0000"+rule.code+"\u0000"+message;
		if(!emitted.add(key)) return;
		report.add(new LintIssue(rule,severity,file,line,column,message,snippet(file,line)));
	}
	// ============================================================
	// 位置 / 报告
	// ============================================================
	public int lineOf(ASTNode node){
		Token t=node==null?null:node.srcToken;
		return t==null?1:t.sourceStartLine+1;
	}
	public int columnOf(ASTNode node){
		Token t=node==null?null:node.srcToken;
		return t==null?1:t.sourceStartLineCol+1;
	}
	private String snippet(String file,int line){
		List<String> lines=sourceLines(file);
		if(line<1||line>lines.size()) return "";
		return LintAstUtil.shortName(lines.get(line-1).trim(),160);
	}
	public List<String> sourceLines(String file){
		String s=source(file);
		if(s.isEmpty()) return List.of();
		return Arrays.asList(s.split("\\R",-1));
	}
	public String source(String file){
		return sources.getOrDefault(file,"");
	}
	public void reportAt(String file,int line,int column,LintRule rule,String message){
		reportAt(file,line,column,rule,rule.defaultSeverity,message);
	}
	// ============================================================
	// 类型推断（只求够 Lint 用）
	// ============================================================
	public String typeOf(ASTNode e){
		return typeOf(e,0);
	}
	private String typeOf(ASTNode e,int depth){
		if(e==null||depth>12) return null;
		if(e instanceof StringLiteral||e instanceof TemplateStringLiteral) return "String";
		if(e instanceof BooleanLiteral) return "bool";
		if(e instanceof CharLiteral) return "char";
		if(e instanceof NullValue) return "null";
		if(e instanceof NumberLiteral n){
			if(n.numberType==null) return "int";
			return switch(n.numberType){
				case BIG_INTEGER -> "BigInteger";
				case BIG_DECIMAL -> "BigDecimal";
				case FLOAT -> "float";
				case LONG -> "long";
				case DOUBLE -> "double";
				default -> "int";
			};
		}
		if(e instanceof ThisValue) return owningTypeName(e);
		if(e instanceof Identifier id){
			Symbol s=resolveSymbol(id);
			// 先用**源码声明里的类型**：S2 会把 VariableSymbol.typeName 规范化为 int32 之类，
			// 那样会丢掉 Integer/装箱信息（拆箱规则必须看到源码类型）。
			if(s!=null&&s.declaration instanceof ValueDeclarator d&&d.type!=null){
				return LintAstUtil.typeName(d.type);
			}
			if(s!=null&&s.declaration instanceof Parameter p&&p.type!=null){
				return LintAstUtil.typeName(p.type);
			}
			if(id.resolvedType!=null) return LintAstUtil.typeName(id.resolvedType);
			if(s instanceof VariableSymbol v){
				if(v.typeName!=null&&!"auto".equals(v.typeName)) return v.typeName;
			}
			else if(s instanceof FieldSymbol f){
				if(f.typeName!=null&&!"auto".equals(f.typeName)) return f.typeName;
			}
			else if(s instanceof FunctionSymbol f){
				return f.returnType;
			}
			else if(s instanceof TypeSymbol t){
				return t.name;
			}
			return null;
		}
		if(e instanceof MemberAccessExpr ma){
			if(ma.member!=null&&ma.member.resolvedType!=null){
				return LintAstUtil.typeName(ma.member.resolvedType);
			}
			Symbol s=ma.member==null?null:ma.member.resolvedSymbol;
			if(s instanceof FieldSymbol f) return f.typeName;
			if(s instanceof FunctionSymbol f) return f.returnType;
			if(s instanceof VariableSymbol v) return v.typeName;
			if(ma.member!=null&&ma.object instanceof Identifier owner){
				TypeSymbol t=findType(owner.value);
				if(t!=null){
					FieldSymbol f=t.fields.get(ma.member.value);
					if(f==null) f=t.staticFields.get(ma.member.value);
					if(f==null) f=t.staticConsts.get(ma.member.value);
					if(f!=null) return f.typeName;
					FunctionSymbol fn=t.methods.get(ma.member.value);
					if(fn==null) fn=t.staticMethods.get(ma.member.value);
					if(fn!=null) return fn.returnType;
				}
			}
			return null;
		}
		if(e instanceof FunctionCall call){
			if(call.callee instanceof MemberAccessExpr ma){
				if(ma.member!=null&&ma.member.resolvedType!=null){
					return LintAstUtil.typeName(ma.member.resolvedType);
				}
				Symbol s=ma.member==null?null:ma.member.resolvedSymbol;
				if(s instanceof FunctionSymbol f) return f.returnType;
			}
			if(call.callee instanceof Identifier id){
				Symbol s=resolveSymbol(id);
				if(s instanceof FunctionSymbol f) return f.returnType;
				if(s instanceof TypeSymbol t) return t.name;
			}
			return null;
		}
		if(e instanceof NewExpr n) return LintAstUtil.typeName(n.type);
		if(e instanceof StaticCast c) return LintAstUtil.typeName(c.type);
		if(e instanceof StructLiteral s) return LintAstUtil.typeName(s.type);
		if(e instanceof ArrayLiteral a){
			if(a.elemTypeOverride!=null) return "Array<"+a.elemTypeOverride+">";
			if(!a.array.isEmpty()){
				String t=typeOf(a.array.get(0),depth+1);
				if(t!=null) return "Array<"+t+">";
			}
			return "Array<auto>";
		}
		if(e instanceof SubscriptExpr s){
			return elementTypeOfArray(typeOf(s.array,depth+1));
		}
		if(e instanceof UnaryExpr u){
			if("!".equals(u.op)) return "bool";
			return typeOf(u.operand,depth+1);
		}
		if(e instanceof BinaryExpr b){
			String op=b.op;
			if(op==null) return null;
			if(op.equals("==")||op.equals("!=")||op.equals("<")||op.equals("<=")
			   ||op.equals(">")||op.equals(">=")||op.equals("&&")||op.equals("||")){
				return "bool";
			}
			String l=typeOf(b.left,depth+1);
			String r=typeOf(b.right,depth+1);
			if("+".equals(op)&&(LintAstUtil.isStringType(l)||LintAstUtil.isStringType(r))){
				return "String";
			}
			return wider(l,r);
		}
		if(e instanceof TernaryExpr t){
			String a=typeOf(t.trueExpr,depth+1);
			String b=typeOf(t.falseExpr,depth+1);
			if(a!=null&&b!=null&&LintAstUtil.baseTypeName(a).equals(LintAstUtil.baseTypeName(b))){
				return a;
			}
			return a!=null?a:b;
		}
		return null;
	}
	private String owningTypeName(ASTNode node){
		for(ASTNode n=node;n!=null;n=n.parent){
			if(n instanceof ClassDecl c) return c.name.name.value;
			if(n instanceof StructDecl s) return s.name.name.value;
			if(n instanceof InterfaceDecl i) return i.name.name.value;
		}
		return "Object";
	}
	public Symbol resolveSymbol(Identifier id){
		if(id==null) return null;
		if(id.resolvedSymbol!=null) return id.resolvedSymbol;
		if(id.scope!=null){
			Symbol s=id.scope.resolve(id.value);
			if(s!=null) return s;
		}
		if(symbols!=null){
			Symbol s=symbols.lookup(id.value);
			if(s!=null) return s;
		}
		if(projectScope!=null) return projectScope.findPublicSymbol(id.value);
		return null;
	}
	public TypeSymbol findType(String name){
		if(name==null) return null;
		String base=LintAstUtil.baseTypeName(name);
		if(base==null) return null;
		if(symbols!=null){
			TypeSymbol t=symbols.getType(base);
			if(t!=null) return t;
		}
		if(projectScope!=null) return projectScope.findPublicType(base);
		return null;
	}
	// ============================================================
	// 原始 AST 里的 const 初值（供常量条件判断）
	// ============================================================
	public ConstEval.Value rawConstant(String name){
		if(name==null) return null;
		Map<String,ConstEval.Value> map=rawConsts;
		if(map==null){
			Map<String,ConstEval.Value> built=new HashMap<>();
			for(NiuUuASTRoot root: rawRoots.values()){
				LintAstUtil.walk(root,node->{
					if(!(node instanceof ValueDeclStatement stmt)) return;
					if(!stmt.isConst&&!ASTUtilHasConst(stmt)) return;
					for(ValueDeclarator d: stmt.values){
						if(d.name==null||d.initializer==null) continue;
						ConstEval.Value v=ConstEval.eval(d.initializer,null);
						if(v.isKnown()) built.putIfAbsent(d.name.value,v);
					}
				});
			}
			map=built;
			rawConsts=map;
		}
		return map.get(name);
	}
	private static boolean ASTUtilHasConst(ValueDeclStatement stmt){
		if(stmt.modifiers==null) return false;
		for(Modifier m: stmt.modifiers){
			if("const".equals(m.name)) return true;
		}
		return false;
	}
	private static final class CachedRaw{
		final int hash;
		final NiuUuASTRoot root;
		CachedRaw(int hash,NiuUuASTRoot root){
			this.hash=hash;
			this.root=root;
		}
	}
}
