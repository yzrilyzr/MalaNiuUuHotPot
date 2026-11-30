package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Position;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.DependenceModuleInfo;
import yzrilyzr.niuuu.project.MalaProjectInfo;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Pair;

import java.io.File;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfDecl;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.FuncKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.ModifierKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.TypeKeywords;
import static yzrilyzr.niuuu.parser.NiuUuASTParser.ValueKeywords;

/**
 * 智能自动补全：根据光标上下文，按优先级生成候选。
 * <p>
 * 流程：
 * 1. 判定上下文（成员访问 / 类型位置 / 表达式位置 / 声明位置 / import）
 * 2. 分层收集候选（作用域链越近优先级越高）
 * 3. 去重（同名保留最高优先级）
 * 4. 排序（优先级 → 前缀匹配度 → 字母序）
 */
public class NiuUuAutoCompletion{
	// 优先级档（数值越小越靠前）
	private static final int P_LOCAL=0;  // 局部变量 / 参数 / 模板参数
	private static final int P_THIS_MEMBER=1;  // this 的成员
	private static final int P_FILE=2;  // 本文件顶层
	private static final int P_IMPORT=3;  // import 进来的
	private static final int P_CROSS_FILE=4;  // 跨文件 public
	private static final int P_BUILTIN=5;  // 内置类型
	private static final int P_KEYWORD=6;  // 关键字
	/**
	 * 函数声明 + 形参 + 函数体左花括号（文本兜底用）
	 */
	private static final Pattern FUNC_BODY=Pattern.compile(
			"(?s)\\b(?:fn|func|function)\\s+\\w+\\s*\\(([^()]*)\\)\\s*(?::[^\\n{]*)?\\{");
	final StdTranslateDict dict;
	// ============================================================
	// 输入
	// ============================================================
	private final NiuUuLSPProjectInfo project;
	private final SourceScope fileScope;
	private final NiuUuSymbolTable symbolTable;
	private final String fileName;
	private final String content;
	private final Position pos;
	/**
	 * 光标后（忽略空格/tab）是否已经有 `(`：有则函数补全只替换名字，不再补括号
	 */
	private final boolean followingParen;
	// ============================================================
	// 可见性（本项目 public + 显式导入/自动导入的依赖导出符号）
	// ============================================================
	private final String currentProjectDir;
	private final MalaProjectInfo currentProject;
	/**
	 * 当前项目的依赖模块名 → 项目绝对目录
	 */
	private final Map<String,String> moduleDirs=new LinkedHashMap<>();
	/**
	 * 项目绝对目录 → 模块名
	 */
	private final Map<String,String> dirModules=new LinkedHashMap<>();
	/**
	 * autoImport=true 的依赖项目目录
	 */
	private final Set<String> autoImportDirs=new HashSet<>();
	/**
	 * `import * from X` 的模块名
	 */
	private final Set<String> starImportModules=new HashSet<>();
	/**
	 * 显式命名导入：模块名 → 原符号名集合
	 */
	private final Map<String,Set<String>> namedImportOriginals=new HashMap<>();
	/**
	 * 模块名 + 原符号名 → 本地别名
	 */
	private final Map<String,String> importAliases=new HashMap<>();
	// ============================================================
	// 收集到的候选
	// ============================================================
	private final List<Candidate> pool=new ArrayList<>();
	public NiuUuAutoCompletion(NiuUuLSPProjectInfo project,SourceScope fileScope,NiuUuSymbolTable symbolTable,String fileName,String content,Position pos){
		this.dict=symbolTable.stdDict;
		this.project=project;
		this.fileScope=fileScope;
		this.symbolTable=symbolTable;
		this.fileName=fileName;
		this.content=content;
		this.pos=pos;
		this.followingParen=hasFollowingParen(content,pos);
		LSPProjectScope lsp=project!=null&&project.projectScope instanceof LSPProjectScope x?x:null;
		String dir=lsp!=null?lsp.sourceDirs.get(fileName):null;
		this.currentProjectDir=dir!=null?dir:project!=null?project.projectRootDir:null;
		MalaProjectInfo info=project!=null&&currentProjectDir!=null
				?project.projectInfos.get(currentProjectDir):null;
		this.currentProject=info!=null?info:(project!=null?project.projectModule:null);
		buildVisibility();
	}
	/**
	 * 光标后（跳过当前单词剩余部分 + 空格/tab）是否已经有 `(`。
	 * 例如在 `pri|nt(` 里补 `print`，不应再补左括号。
	 */
	private static boolean hasFollowingParen(String text,Position p){
		if(text==null||p==null) return false;
		int i=offsetAt(text,p);
		while(i<text.length()&&Character.isJavaIdentifierPart(text.charAt(i))) i++;
		while(i<text.length()&&(text.charAt(i)==' '||text.charAt(i)=='\t')) i++;
		return i<text.length()&&text.charAt(i)=='(';
	}
	/**
	 * 建立「哪些外部项目符号能在当前文件里看到」的索引：
	 * 本项目全量 public；其他项目只认 autoImport 或当前文件的显式 import。
	 */
	private void buildVisibility(){
		if(currentProject!=null){
			for(DependenceModuleInfo dep: currentProject.dependencies){
				String dir=NiuUuLSPProjectInfo.resolveDependencyPath(currentProjectDir,dep);
				if(dir==null) continue;
				moduleDirs.put(dep.name,dir);
				dirModules.putIfAbsent(dir,dep.name);
				if(dep.autoImport) autoImportDirs.add(dir);
			}
		}
		if(symbolTable==null) return;
		for(ImportSymbol imp: symbolTable.getImports().values()){
			if(imp==null||imp.fromModule==null) continue;
			String original=imp.originalName!=null?imp.originalName:imp.name;
			if("*".equals(original)||"*".equals(imp.name)){
				starImportModules.add(imp.fromModule);
				continue;
			}
			namedImportOriginals.computeIfAbsent(imp.fromModule,k->new HashSet<>()).add(original);
			if(imp.name!=null&&!imp.name.equals(original)){
				importAliases.put(imp.fromModule+"\0"+original,imp.name);
			}
		}
	}
	private static int offsetAt(String text,Position p){
		int line=p.getLine();
		int col=p.getCharacter();
		int off=0;
		String[] lines=text.split("\n",-1);
		for(int i=0;i<line&&i<lines.length;i++) off+=lines[i].length()+1;
		if(line<lines.length) off+=Math.min(col,lines[line].length());
		return off;
	}
	private static TypeInfo typeInfoOf(String typeName){
		if(typeName==null) return null;
		TypeInfo t=new TypeInfo();
		t.name=new Identifier(typeName);
		return t;
	}
	// ============================================================
	// 分类与细节
	// ============================================================
	private static CompletionItemKind kindOf(Symbol sym){
		if(sym instanceof VariableSymbol) return CompletionItemKind.Variable;
		if(sym instanceof ParamSymbol) return CompletionItemKind.Variable;
		if(sym instanceof FunctionSymbol) return CompletionItemKind.Function;
		if(sym instanceof FieldSymbol) return CompletionItemKind.Field;
		if(sym instanceof ImportSymbol) return CompletionItemKind.Module;
		if(sym instanceof TypeSymbol){
			ASTNode d=sym.declaration;
			if(d instanceof ClassDecl) return CompletionItemKind.Class;
			if(d instanceof StructDecl) return CompletionItemKind.Struct;
			if(d instanceof InterfaceDecl) return CompletionItemKind.Interface;
			if(d instanceof EnumDecl) return CompletionItemKind.Enum;
			return CompletionItemKind.Class;
		}
		return CompletionItemKind.Text;
	}
	private static String detailOf(Symbol sym){
		if(sym instanceof VariableSymbol) return ((VariableSymbol)sym).typeName;
		if(sym instanceof ParamSymbol) return ((ParamSymbol)sym).typeName;
		if(sym instanceof FunctionSymbol) return ((FunctionSymbol)sym).returnType;
		if(sym instanceof FieldSymbol) return ((FieldSymbol)sym).typeName;
		if(sym instanceof TypeSymbol) return "type";
		return null;
	}
	private static void attachData(CompletionItem item,Symbol sym){
		if(sym.declaration==null) return;
		Map<String,Object> data=new HashMap<>();
		data.put("symbol",sym.name);
		item.setData(data);
	}
	private static Position positionAt(String text,int offset){
		int line=0, col=0;
		int n=Math.min(offset,text.length());
		for(int i=0;i<n;i++){
			if(text.charAt(i)=='\n'){
				line++;
				col=0;
			}
			else col++;
		}
		return new Position(line,col);
	}
	private static String extractIdentifierPrefix(String text,int offset){
		int i=offset;
		while(i>0){
			char c=text.charAt(i-1);
			if(Character.isJavaIdentifierPart(c)) i--;
			else break;
		}
		return text.substring(i,offset);
	}
	private static boolean isSimpleIdentifier(String s){
		if(s==null||s.isEmpty()) return false;
		for(int i=0;i<s.length();i++){
			if(!Character.isJavaIdentifierPart(s.charAt(i))) return false;
		}
		return true;
	}
	/**
	 * 取 `xxx.` 里的接收者表达式文本（`foo()` / `a.b()` / `new Point()` / `a.b.c`）。
	 */
	private static String receiverBeforeDot(String text,int dotIndex){
		if(text==null||dotIndex<=0||dotIndex>text.length()) return null;
		int end=dotIndex;
		while(end>0&&isSpace(text.charAt(end-1))) end--;
		int i=end-1;
		int start=i+1;
		while(i>=0){
			i=skipSpaceBack(text,i);
			if(i<0) break;
			char c=text.charAt(i);
			if(c==')'||c==']'){
				int open=findMatchingOpen(text,i,c==')'?'(':'[');
				if(open<0) break;
				start=open;
				i=open-1;
				continue;
			}
			if(Character.isJavaIdentifierPart(c)){
				while(i>=0&&Character.isJavaIdentifierPart(text.charAt(i))) i--;
				start=i+1;
				int k=skipSpaceBack(text,i);
				if(k>=0&&text.charAt(k)=='.'){
					i=k-1;
					continue;
				}
				// 把 new 一起带上
				if(k>=0){
					int we=k+1;
					while(k>=0&&Character.isJavaIdentifierPart(text.charAt(k))) k--;
					String prev=k+1<we?text.substring(k+1,we):"";
					if("new".equals(prev)) start=k+1;
				}
				break;
			}
			break;
		}
		if(start<0||start>=end) return null;
		return text.substring(start,end).trim();
	}
	private static int skipSpaceBack(String text,int i){
		while(i>=0&&isSpace(text.charAt(i))) i--;
		return i;
	}
	private static int findMatchingOpen(String text,int closeIndex,char openChar){
		char closeChar=openChar=='('?')':']';
		int depth=0;
		for(int i=closeIndex;i>=0;i--){
			char c=text.charAt(i);
			if(c==closeChar) depth++;
			else if(c==openChar){
				depth--;
				if(depth==0) return i;
			}
		}
		return -1;
	}
	private static String stripTrailingGenerics(String s){
		if(s==null||!s.endsWith(">")) return s;
		int depth=0;
		for(int i=s.length()-1;i>=0;i--){
			char c=s.charAt(i);
			if(c=='>') depth++;
			else if(c=='<'){
				depth--;
				if(depth==0) return s.substring(0,i).trim();
			}
		}
		return s;
	}
	private static String stripTypeArgs(String s){
		int lt=s.indexOf('<');
		return lt>0?s.substring(0,lt).trim():s;
	}
	private static int lastTopLevelDot(String s){
		int depth=0;
		for(int i=s.length()-1;i>=0;i--){
			char c=s.charAt(i);
			if(c==')'||c==']'||c=='}') depth++;
			else if(c=='('||c=='['||c=='{') depth=Math.max(0,depth-1);
			else if(c=='.'&&depth==0) return i;
		}
		return -1;
	}
	private static boolean isSpace(char c){
		return c==' '||c=='\t';
	}
	private static boolean isPublicInScope(SourceScope scope,String name,boolean fallback){
		if(scope!=null){
			Symbol sym=scope.resolveLocal(name);
			if(sym!=null) return sym.isPublic;
		}
		return fallback;
	}
	private static boolean sameDir(String a,String b){
		if(a==null||b==null) return false;
		return new File(a).getAbsolutePath().equalsIgnoreCase(new File(b).getAbsolutePath());
	}
	private static int braceBalance(String text,int from){
		int depth=0;
		for(int i=from;i<text.length();i++){
			char c=text.charAt(i);
			if(c=='{') depth++;
			else if(c=='}') depth--;
		}
		return depth;
	}
	private static String lastIdentifier(String s){
		if(s==null) return null;
		int i=s.length()-1;
		while(i>=0&&!Character.isJavaIdentifierPart(s.charAt(i))) i--;
		int end=i+1;
		while(i>=0&&Character.isJavaIdentifierPart(s.charAt(i))) i--;
		int start=i+1;
		return start<end?s.substring(start,end):null;
	}
	private static List<String> splitTopLevel(String s,char sep){
		List<String> out=new ArrayList<>();
		int depth=0, start=0;
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c=='<'||c=='('||c=='['||c=='{') depth++;
			else if(c=='>'||c==')'||c==']'||c=='}') depth=Math.max(0,depth-1);
			else if(c==sep&&depth==0){
				out.add(s.substring(start,i));
				start=i+1;
			}
		}
		out.add(s.substring(start));
		return out;
	}
	/**
	 * 前缀匹配分：
	 * 完全相等 &gt; 大小写敏感前缀 &gt; 忽略大小写前缀；不是前缀 → 负分（过滤）。
	 */
	private static int prefixScore(String label,String prefix){
		if(prefix==null||prefix.isEmpty()) return 0;
		if(label.equals(prefix)) return 600;
		if(label.startsWith(prefix)) return 400;
		if(label.toLowerCase().startsWith(prefix.toLowerCase())) return 200;
		return -1000;
	}
	/**
	 * 第一个字符大小写：与输入首字母同大小写 → 正分；不同 → 负分（过滤）。
	 * 非字母（`_` / 数字 / 符号）不参与大小写判断。
	 */
	private static int caseScore(String label,String prefix){
		if(prefix==null||prefix.isEmpty()||label.isEmpty()) return 0;
		char p=prefix.charAt(0);
		char l=label.charAt(0);
		if(!Character.isLetter(p)||!Character.isLetter(l)) return 0;
		boolean pUpper=Character.isUpperCase(p);
		boolean lUpper=Character.isUpperCase(l);
		return pUpper==lUpper?100:-1000;
	}
	// ============================================================
	// 入口
	// ============================================================
	public List<CompletionItem> complete(){
		if(content==null||pos==null){
			addAllKeywords(P_KEYWORD);
			return finalize("",Context.EXPRESSION_POSITION);
		}
		int offset=offsetAt(content,pos);
		String prefix=extractIdentifierPrefix(content,offset);
		int beforePrefix=offset-prefix.length();
		// 1. 判定上下文
		Context ctx=detectContext(content,beforePrefix);
		// 函数体内行首输入小写标识符，更可能是表达式语句（name/fs/...），
		// 不是声明；这样参数/局部变量会排在 native/nonjit 等关键字前面。
		if(ctx==Context.DECLARATION_POSITION&&!prefix.isEmpty()
		   &&Character.isLowerCase(prefix.charAt(0))&&insideFunction()){
			ctx=Context.EXPRESSION_POSITION;
		}
		// 2. 分层收集
		switch(ctx){
			case MEMBER_ACCESS -> collectMembers(content,beforePrefix);
			case TYPE_POSITION -> collectTypePosition();
			case IMPORT_PATH -> collectImportPath();
			case DECLARATION_POSITION -> collectDeclaration(prefix);
			default -> collectExpression();
		}
		// 3. 关键字兜底（除了纯成员访问场景）
		if(ctx!=Context.MEMBER_ACCESS){
			addContextualKeywords(ctx,P_KEYWORD);
		}
		// 4. 评分 + 过滤负分 + 去重 + 排序
		return finalize(prefix,ctx);
	}
	// ============================================================
	// 上下文判定
	// ============================================================
	private Context detectContext(String text,int beforePrefix){
		if(beforePrefix<=0) return Context.EXPRESSION_POSITION;
		// 光标前缀前是不是 '.'
		int i=beforePrefix-1;
		while(i>=0&&isSpace(text.charAt(i))) i--;
		if(i>=0&&text.charAt(i)=='.') return Context.MEMBER_ACCESS;
		// 前缀之前的文本片段（用于关键字判别）
		String before=text.substring(0,beforePrefix);
		// import ... from |
		if(before.matches("(?s).*\\b(from|import)\\s+[\\w\\.]*$")) return Context.IMPORT_PATH;
		// new | implements | extends | throws
		if(before.matches("(?s).*\\b(new|implements|extends|throws|instanceof|cast)\\s+\\w*$")) return Context.TYPE_POSITION;
		// var x: | fn f(): | 参数 : | cast< |
		if(before.matches("(?s).*:\\s*\\w*$")&&!before.matches("(?s).*\\?.*:.*")) return Context.TYPE_POSITION;
		if(before.matches("(?s).*<\\s*\\w*$")) return Context.TYPE_POSITION;
		// 行首、修饰符位置
		if(before.matches("(?s).*^\\s*$")||before.matches("(?s).*\\n\\s*$")) return Context.DECLARATION_POSITION;
		return Context.EXPRESSION_POSITION;
	}
	// ============================================================
	// 成员访问补全
	// ============================================================
	private void collectMembers(String text,int dotAt){
		int probe=dotAt-1;
		while(probe>=0&&isSpace(text.charAt(probe))) probe--;
		if(probe<0) return;
		if(text.charAt(probe)!='.') return;
		probe--;
		while(probe>=0&&isSpace(text.charAt(probe))) probe--;
		// ---------- 优先走 AST（有完整语义信息） ----------
		if(probe>=0&&fileScope!=null){
			Position probePos=positionAt(text,probe);
			Pair<Scope,ASTNode> pair=fileScope.findNodeInSource(probePos.getLine(),probePos.getCharacter());
			ASTNode node=pair.second;
			ASTNode objectExpr=node!=null?liftToExpr(node):null;
			if(objectExpr!=null){
				if(isStaticAccess(objectExpr)){
					TypeSymbol owner=resolveStaticOwner(objectExpr);
					if(owner!=null){
						collectStaticMembers(owner);
						return;
					}
				}
				else{
					TypeInfo objType=inferTypeUpward(node);
					if(objType!=null&&objType.name!=null){
						TypeSymbol ts=project.findTypeByName(stripGenerics(objType.name.value),objectExpr);
						if(ts!=null){
							collectInstanceMembers(ts);
							return;
						}
					}
				}
			}
		}
		// ---------- 文本兜底：当前输入还没解析成 AST（`fs.` 打一半） ----------
		collectMembersTextual(text,dotAt);
	}
	/**
	 * 不依赖 AST：直接取 `identifier.` 里的 identifier，按作用域/符号表查类型。
	 * 用于输入 `fs.` 导致 parser 失败、AST 还是旧版本的场景。
	 */
	private void collectMembersTextual(String text,int dotAt){
		int dot=dotAt-1;
		while(dot>=0&&isSpace(text.charAt(dot))) dot--;
		if(dot<0||text.charAt(dot)!='.') return;
		String expr=receiverBeforeDot(text,dot);
		if(expr==null||expr.isEmpty()) return;
		// 简单标识符：类型名 → 静态成员，值 → 实例成员
		if(isSimpleIdentifier(expr)){
			if("this".equals(expr)){
				TypeSymbol owner=findOwnerType(findNodeAtCursor());
				if(owner!=null) collectInstanceMembers(owner);
				return;
			}
			Symbol sym=resolveTextualSymbol(expr);
			if(sym instanceof TypeSymbol ts){
				collectStaticMembers(ts);
				return;
			}
			TypeSymbol ts=typeOfLookupSymbol(dict,sym);
			if(ts!=null) collectInstanceMembers(ts);
			return;
		}
		// 调用/链式表达式：`foo()`、`obj.foo()`、`new Point()`、`a.b.c`
		TypeSymbol ts=inferTextualExpressionType(expr,0);
		if(ts!=null) collectInstanceMembers(ts);
	}
	/**
	 * 文本表达式类型推断（只覆盖补全接收者常见的后缀表达式）。
	 */
	private TypeSymbol inferTextualExpressionType(String expr,int depth){
		if(expr==null||depth>8) return null;
		expr=expr.trim();
		while(expr.startsWith("(")&&expr.endsWith(")")
			  &&findMatchingOpen(expr,expr.length()-1,'(')==0){
			expr=expr.substring(1,expr.length()-1).trim();
		}
		if(expr.isEmpty()) return null;
		if(expr.startsWith("await ")) return inferTextualExpressionType(expr.substring(6),depth+1);
		char last=expr.charAt(expr.length()-1);
		if(last==')'){
			int open=findMatchingOpen(expr,expr.length()-1,'(');
			if(open<0) return null;
			String rawCallee=expr.substring(0,open).trim();
			if(rawCallee.startsWith("cast<")){
				int gt=rawCallee.indexOf('>');
				if(gt>5) return project.findTypeByName(rawCallee.substring(5,gt).trim(),null);
			}
			String callee=stripTrailingGenerics(rawCallee);
			if(callee.startsWith("new ")){
				return project.findTypeByName(stripTypeArgs(callee.substring(4).trim()),null);
			}
			int dot=lastTopLevelDot(callee);
			if(dot>=0){
				String objText=callee.substring(0,dot).trim();
				String method=callee.substring(dot+1).trim();
				if(method.isEmpty()) return null;
				Symbol objSym=isSimpleIdentifier(objText)?resolveTextualSymbol(objText):null;
				boolean staticRecv=objSym instanceof TypeSymbol;
				TypeSymbol owner=staticRecv?(TypeSymbol)objSym:inferTextualExpressionType(objText,depth+1);
				if(owner==null) return null;
				return NiuUuMemberResolver.methodReturnType(dict,project,owner,method,staticRecv);
			}
			Symbol sym=resolveTextualSymbol(callee);
			if(sym instanceof FunctionSymbol fn) return project.findTypeByName(fn.returnType,null);
			if(sym instanceof TypeSymbol ts) return ts; // `Type(...)` 构造调用
			return null;
		}
		if(last==']'){
			int open=findMatchingOpen(expr,expr.length()-1,'[');
			if(open<0) return null;
			return inferTextualExpressionType(expr.substring(0,open),depth+1);
		}
		// 成员访问链 / 简单值
		List<String> parts=splitTopLevel(expr,'.');
		if(parts.isEmpty()) return null;
		String first=parts.get(0).trim();
		TypeSymbol current;
		if(first.endsWith(")")||first.endsWith("]")){
			current=inferTextualExpressionType(first,depth+1);
		}
		else if("this".equals(first)){
			current=findOwnerType(findNodeAtCursor());
		}
		else{
			Symbol sym=resolveTextualSymbol(first);
			if(sym instanceof TypeSymbol ts) current=ts;
			else current=typeOfLookupSymbol(dict,sym);
		}
		for(int i=1;i<parts.size()&&current!=null;i++){
			String name=parts.get(i).trim();
			if(name.isEmpty()) return null;
			if(name.endsWith(")")) return inferTextualExpressionType(name,depth+1);
			current=NiuUuMemberResolver.fieldType(dict,project,current,name);
		}
		return current;
	}
	private Symbol resolveTextualSymbol(String name){
		// 全局变量优先用 S1 符号（ScopeBuilder 的 VariableSymbol typeName 可能还是 auto）
		if(symbolTable!=null){
			List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(name);
			if(!vars.isEmpty()) return vars.get(0);
			if(symbolTable.hasType(name)) return symbolTable.getType(name);
			if(symbolTable.hasImport(name)) return symbolTable.getImport(name);
		}
		Scope s=currentScope();
		if(s!=null){
			Symbol sym=s.resolve(name);
			if(sym!=null) return canonicalTextualSymbol(sym);
		}
		return canonicalTextualSymbol(project.projectScope!=null
											  ?project.projectScope.findPublicSymbol(name):null);
	}
	/**
	 * ScopeBuilder 的 FunctionSymbol 只有声明，returnType/originalName 不全。
	 */
	private Symbol canonicalTextualSymbol(Symbol sym){
		if(sym instanceof FunctionSymbol fn&&fn.originalName==null&&project!=null){
			FunctionSymbol canonical=project.findFunctionByDeclaration(fn.declaration);
			if(canonical!=null) return canonical;
		}
		return sym;
	}
	private TypeSymbol typeOfLookupSymbol(StdTranslateDict dict,Symbol sym){
		String typeName=null;
		if(sym instanceof VariableSymbol v) typeName=v.typeName;
		else if(sym instanceof ParamSymbol p) typeName=p.typeName;
		else if(sym instanceof FieldSymbol f) typeName=f.typeName;
		else if(sym instanceof TypeSymbol t) return t;
		if(typeName!=null&&!"auto".equals(typeName)){
			TypeSymbol t=project.findTypeByName(typeName,null);
			if(t!=null) return t;
		}
		// auto / 未回填：从声明里的显式类型或初始化器推断
		if(sym!=null){
			if(sym.declaration instanceof ValueDeclarator vd){
				if(vd.type!=null&&vd.type.name!=null&&!"auto".equals(vd.type.name.value)){
					TypeSymbol t=project.findTypeByName(vd.type.name.value,null);
					if(t!=null) return t;
				}
				if(vd.initializer!=null){
					return NiuUuMemberResolver.inferType(dict,project,vd.initializer);
				}
			}
			if(sym.declaration instanceof Parameter p&&p.type!=null&&p.type.name!=null){
				return project.findTypeByName(p.type.name.value,null);
			}
		}
		return null;
	}
	private boolean isStaticAccess(ASTNode objectExpr){
		if(!(objectExpr instanceof Identifier)) return false;
		Identifier id=(Identifier)objectExpr;
		// 已解析：TypeSymbol → 静态；其他（变量/字段/参数）→ 实例
		if(id.resolvedSymbol instanceof TypeSymbol) return true;
		if(id.resolvedSymbol!=null) return false;
		// 未解析：先看作用域里有没有同名值
		if(id.scope!=null){
			Symbol sym=id.scope.resolve(id.value);
			if(sym instanceof VariableSymbol||sym instanceof ParamSymbol||sym instanceof FieldSymbol){
				return false;
			}
			if(sym instanceof TypeSymbol) return true;
		}
		// 最后查符号表
		return project.findTypeByName(id.value,id)!=null;
	}
	private TypeSymbol resolveStaticOwner(ASTNode objectExpr){
		if(!(objectExpr instanceof Identifier)) return null;
		Identifier id=(Identifier)objectExpr;
		if(id.resolvedSymbol instanceof TypeSymbol ts){
			return project.findTypeByName(ts.name!=null?ts.name:id.value,id);
		}
		if(id.scope!=null){
			Symbol sym=id.scope.resolve(id.value);
			if(sym instanceof TypeSymbol) return project.findTypeByName(id.value,id);
		}
		return project.findTypeByName(id.value,id);
	}
	private ASTNode liftToExpr(ASTNode node){
		ASTNode cur=node;
		while(cur!=null){
			// MemberAccess 的成员 Identifier → 用整个 MemberAccess
			if(cur instanceof Identifier){
				ASTNode p=cur.parent;
				if(p instanceof MemberAccessExpr&&((MemberAccessExpr)p).member==cur){
					cur=p;
					continue;
				}
				return cur;
			}
			switch(cur.getType()){
				case EXPR_NEW:
				case FUNC_CALL:
				case MEMBER_ACCESS:
				case SUBSCRIPT_EXPR:
				case VALUE_THIS:
					return cur;
				default:
					cur=cur.parent;
			}
		}
		return null;
	}
	private void collectStaticMembers(TypeSymbol ts){
		if(ts==null) return;
		for(FieldSymbol f: ts.staticFields.values()) addField(f,P_LOCAL);
		for(FieldSymbol f: ts.staticConsts.values()) addField(f,P_LOCAL);
		for(FunctionSymbol m: ts.staticMethods.values()) addMethod(m,P_LOCAL);
	}
	private void collectInstanceMembers(TypeSymbol ts){
		if(ts==null) return;
		collectInstanceMembersRecursive(ts,P_LOCAL,new HashSet<>());
	}
	private void collectInstanceMembersRecursive(TypeSymbol ts,int priority,Set<String> visited){
		if(ts==null||visited.contains(ts.name)) return;
		visited.add(ts.name);
		for(FieldSymbol f: ts.fields.values()) addField(f,priority);
		for(FunctionSymbol m: ts.methods.values()) addMethod(m,priority);
		for(String ifaceName: ts.interfaces){
			TypeSymbol it=project.findTypeByName(stripGenerics(ifaceName),ts.declaration);
			if(it!=null) collectInstanceMembersRecursive(it,priority+1,visited);
		}
	}
	/**
	 * 从节点向上走 parent，找到第一个能给出类型的节点。
	 * 处理 obj. 时 findNodeInSource 可能落在子节点上。
	 */
	private TypeInfo inferTypeUpward(ASTNode node){
		ASTNode cur=node;
		while(cur!=null){
			TypeInfo t=typeOfNode(cur);
			if(t!=null) return t;
			cur=cur.parent;
		}
		return null;
	}
	private TypeInfo typeOfNode(ASTNode node){
		if(node==null) return null;
		switch(node.getType()){
			case EXPR_NEW:
				return ((NewExpr)node).type;
			case IDENTIFIER:
				return ((Identifier)node).resolvedType;
			case VALUE_THIS:{
				ASTNode cur=node.parent;
				while(cur!=null){
					if(cur instanceof ClassDecl||cur instanceof StructDecl){
						return typeInfoOf(typeNameOfDecl(cur));
					}
					cur=cur.parent;
				}
				return null;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)node;
				return ma.member!=null?ma.member.resolvedType:null;
			}
			case FUNC_CALL:{
				FunctionCall fc=(FunctionCall)node;
				if(fc.callee instanceof Identifier){
					Symbol s=((Identifier)fc.callee).resolvedSymbol;
					if(s instanceof FunctionSymbol) return typeInfoOf(((FunctionSymbol)s).returnType);
				}
				if(fc.callee instanceof MemberAccessExpr){
					MemberAccessExpr ma=(MemberAccessExpr)fc.callee;
					if(ma.member!=null) return ma.member.resolvedType;
				}
				return null;
			}
			case STATIC_CAST:
				return ((StaticCast)node).type;
			case SUBSCRIPT_EXPR:{
				SubscriptExpr se=(SubscriptExpr)node;
				TypeInfo arr=inferTypeUpward(se.array);
				if(arr!=null&&arr.name!=null){
					String n=arr.name.value;
					if(n.endsWith("[]")){
						TypeInfo r=new TypeInfo();
						r.name=new Identifier(n.substring(0,n.length()-2));
						return r;
					}
				}
				return null;
			}
			default:
				return null;
		}
	}
	// ============================================================
	// 类型位置补全
	// ============================================================
	private void collectTypePosition(){
		// 1. 模板参数 P0（当前所在类型/函数声明的 templateParams）
		ASTNode nodeAt=findNodeAtCursor();
		Set<String> templateParams=collectTemplateParamsUpward(nodeAt);
		for(String tp: templateParams) addSimple(tp,CompletionItemKind.TypeParameter,P_LOCAL);
		// 2. 当前作用域里的类型 P1
		for(Scope s=currentScope();s!=null;s=s.getParent()){
			for(Map.Entry<String,Symbol> e: s.getSymbols().entrySet()){
				if(e.getValue() instanceof TypeSymbol) addSymbol(e.getKey(),e.getValue(),P_THIS_MEMBER);
			}
		}
		// 3. 本模块 symbolTable P_FILE
		if(symbolTable!=null){
			for(TypeSymbol t: symbolTable.getAllTypes()) addType(t,P_FILE);
		}
		// 4. 跨文件：本项目 public + 显式导入/自动导入的依赖导出类型
		collectVisibleCrossFile(P_CROSS_FILE,true);
		// 5. 内置类型 P_BUILTIN
		for(String b: new String[]{
				"void","bool","int8","int16","int32","int64","uint8","uint16","uint32","uint64","float32","float64"
		}){
			addSimple(b,CompletionItemKind.Class,P_BUILTIN);
		}
	}
	private Set<String> collectTemplateParamsUpward(ASTNode node){
		Set<String> params=new LinkedHashSet<>();
		ASTNode cur=node;
		while(cur!=null){
			if(cur instanceof ClassDecl||cur instanceof StructDecl||cur instanceof InterfaceDecl){
				TypeSymbol ts=project.findTypeByName(typeNameOfDecl(cur),cur);
				if(ts!=null) params.addAll(ts.templateParams);
			}
			cur=cur.parent;
		}
		return params;
	}
	// ============================================================
	// 表达式位置补全
	// ============================================================
	private void collectExpression(){
		Scope currentScope=currentScope();
		// 1. 作用域链：越近优先级越高
		int depth=P_LOCAL;
		for(Scope s=currentScope;s!=null;s=s.getParent()){
			if(s instanceof ProjectScope) break;
			for(Map.Entry<String,Symbol> e: s.getSymbols().entrySet()){
				addSymbol(e.getKey(),e.getValue(),depth);
			}
			depth=Math.min(depth+1,P_FILE);
		}
		// 2. this 的成员
		ASTNode nodeAt=findNodeAtCursor();
		TypeSymbol owner=findOwnerType(nodeAt);
		if(owner!=null){
			for(FieldSymbol f: owner.fields.values()) addField(f,P_THIS_MEMBER);
			for(FunctionSymbol m: owner.methods.values()) addMethod(m,P_THIS_MEMBER);
			for(FieldSymbol f: owner.staticFields.values()) addField(f,P_FILE);
			for(FunctionSymbol m: owner.staticMethods.values()) addMethod(m,P_FILE);
		}
		// 3. 本模块符号表
		if(symbolTable!=null){
			for(FunctionSymbol f: symbolTable.getAllFunctions()) addMethod(f,P_FILE);
			for(VariableSymbol v: symbolTable.getAllGlobals()) addVariable(v,P_FILE);
			for(TypeSymbol t: symbolTable.getAllTypes()) addType(t,P_FILE);
		}
		// 4. 跨文件：本项目 public + 显式导入/自动导入的依赖导出符号
		collectVisibleCrossFile(P_CROSS_FILE,false);
		// 兜底：依赖解析失败时，显式 import 的本地名仍然要能提示（`*` 除外）
		if(symbolTable!=null){
			for(ImportSymbol imp: symbolTable.getImports().values()){
				if(imp==null||"*".equals(imp.name)) continue;
				addSymbol(imp.name,imp,P_IMPORT);
			}
		}
		// 兜底：当前输入还没解析成 AST 时，从文本里找所在函数的形参
		collectTextualParameters();
	}
	/**
	 * 跨文件补全的可见性过滤：
	 * <ul>
	 *   <li>当前项目：只加 public（private 符号只在当前文件，已由作用域链/本文件符号表加入）；</li>
	 *   <li>其他项目：只加 <b>export</b> 符号，且必须该模块 autoImport 或当前文件显式 import；</li>
	 *   <li>命名导入只加对应原符号，标签用本地别名。</li>
	 * </ul>
	 */
	private void collectVisibleCrossFile(int localPriority,boolean typesOnly){
		if(project==null) return;
		LSPProjectScope lsp=project.projectScope instanceof LSPProjectScope x?x:null;
		for(Map.Entry<String,NiuUuSymbolTable> e: project.fileSymbolTables.entrySet()){
			String fk=e.getKey();
			if(fk.equals(fileName)) continue;              // 当前文件已在作用域/符号表里
			NiuUuSymbolTable st=e.getValue();
			String dir=lsp!=null?lsp.sourceDirs.get(fk):null;
			boolean local=sameDir(dir,currentProjectDir);
			String module=dirModules.get(dir);
			boolean auto=dir!=null&&autoImportDirs.contains(dir);
			boolean star=module!=null&&starImportModules.contains(module);
			Set<String> named=module!=null?namedImportOriginals.get(module):null;
			if(!local&&!auto&&!star&&(named==null||named.isEmpty())) continue;
			SourceScope ss=project.projectScope!=null?project.projectScope.sources.get(fk):null;
			// 类型
			for(TypeSymbol t: st.getAllTypes()){
				boolean pub=local?isPublicInScope(ss,t.name,t.isPublic):t.isExported;
				if(!pub) continue;
				if(!local&&!auto&&!star&&(named==null||!named.contains(t.name))) continue;
				addSymbol(visibleLabel(module,t.name,local,auto,star),t,
						  local?localPriority:P_IMPORT);
			}
			if(typesOnly) continue;
			// 函数
			for(FunctionSymbol f: st.getAllFunctions()){
				if(f.originalName==null) continue;
				boolean pub=local?isPublicInScope(ss,f.originalName,f.sourceName==null||f.isPublic)
						:f.isExported;
				if(!pub) continue;
				if(!local&&!auto&&!star&&(named==null||!named.contains(f.originalName))) continue;
				addSymbol(visibleLabel(module,f.originalName,local,auto,star),f,
						  local?localPriority:P_IMPORT);
			}
			// 全局变量/常量
			for(VariableSymbol v: st.getAllGlobals()){
				if(v.originalName==null) continue;
				boolean pub=local?isPublicInScope(ss,v.originalName,v.isPublic):v.isExported;
				if(!pub) continue;
				if(!local&&!auto&&!star&&(named==null||!named.contains(v.originalName))) continue;
				addSymbol(visibleLabel(module,v.originalName,local,auto,star),v,
						  local?localPriority:P_IMPORT);
			}
		}
	}
	/**
	 * 命名导入用本地别名；autoImport/星号导入/本项目用原符号名。
	 */
	private String visibleLabel(String module,String original,boolean local,boolean auto,boolean star){
		if(local||auto||star||module==null) return original;
		String alias=importAliases.get(module+"\0"+original);
		return alias!=null?alias:original;
	}
	/**
	 * 不依赖 AST：从光标前的文本里找最近一个仍然打开的函数体，补它的形参。
	 * 用于当前输入（如新起一行 `n`）parser 失败、作用域还是旧 AST 的场景。
	 */
	private void collectTextualParameters(){
		int off=offsetAt(content,pos);
		if(off<=0||off>content.length()) return;
		String before=content.substring(0,off);
		Matcher m=FUNC_BODY.matcher(before);
		int pStart=-1, pEnd=-1;
		while(m.find()){
			int brace=m.end()-1;
			if(braceBalance(before,brace)>0){
				pStart=m.start(1);
				pEnd=m.end(1);
			}
		}
		if(pStart<0) return;
		String params=content.substring(pStart,pEnd);
		for(String part: splitTopLevel(params,',')){
			String p=part.trim();
			if(p.isEmpty()) continue;
			int colon=p.indexOf(':');
			String name=colon>=0?p.substring(0,colon).trim():p;
			String type=colon>=0?p.substring(colon+1).trim():null;
			name=lastIdentifier(name);
			if(name==null||name.isEmpty()||"null".equals(name)) continue;
			ParamSymbol ps=new ParamSymbol(name,type!=null?type:"auto",false);
			addSymbol(name,ps,P_LOCAL);
		}
	}
	private TypeSymbol findOwnerType(ASTNode node){
		ASTNode cur=node;
		while(cur!=null){
			if(cur instanceof ClassDecl||cur instanceof StructDecl){
				return project.findTypeByName(typeNameOfDecl(cur),cur);
			}
			cur=cur.parent;
		}
		return null;
	}
	// ============================================================
	// 声明位置 / import
	// ============================================================
	private void collectDeclaration(String prefix){
		// 值关键字 + 修饰符关键字
		for(String k: ValueKeywords) addSimple(k,CompletionItemKind.Keyword,P_LOCAL);
		for(String k: ModifierKeywords) addSimple(k,CompletionItemKind.Keyword,P_LOCAL);
		for(String k: TypeKeywords) addSimple(k,CompletionItemKind.Keyword,P_LOCAL);
		for(String k: FuncKeywords) addSimple(k,CompletionItemKind.Keyword,P_LOCAL);
		// 行首也可能是表达式语句（例如函数体内直接写 `n` 想补 name，
		// 或空白行想补本项目/导入的函数/变量）；关键字分更高，仍排在前面。
		collectExpression();
		// 后面可能还需要类型，顺便加上
		collectTypePosition();
	}
	private void collectImportPath(){
		// import 后面只提示依赖模块名（不是源文件名）
		if(currentProject!=null){
			for(DependenceModuleInfo dep: currentProject.dependencies){
				if(dep.name!=null) addSimple(dep.name,CompletionItemKind.Module,P_IMPORT);
			}
		}
	}
	// ============================================================
	// 关键字兜底
	// ============================================================
	private void addAllKeywords(int priority){
		for(String k: ValueKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
		for(String k: TypeKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
		for(String k: FuncKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
		for(String k: ModifierKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
	}
	private void addContextualKeywords(Context ctx,int priority){
		switch(ctx){
			case EXPRESSION_POSITION -> {
				for(String k: ValueKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
			}
			case TYPE_POSITION -> {
				for(String k: TypeKeywords) addSimple(k,CompletionItemKind.Keyword,priority);
			}
			case DECLARATION_POSITION -> addAllKeywords(priority);
			default -> {}
		}
	}
	// ============================================================
	// 添加候选
	// ============================================================
	private void addSymbol(String name,Symbol sym,int priority){
		if(sym==null||name==null) return;
		CompletionItem item=new CompletionItem(name);
		// 函数/方法补全自动带左括号，光标落在括号内；
		// 如果光标后已经有 `(`，只替换名字，避免出现双重括号。
		if(sym instanceof FunctionSymbol&&!name.startsWith("<")&&!followingParen){
			item.setInsertText(name+"($0)");
			item.setInsertTextFormat(InsertTextFormat.Snippet);
		}
		else{
			item.setInsertText(name);
		}
		item.setKind(kindOf(sym));
		item.setDetail(detailOf(sym));
		attachData(item,sym);
		pool.add(new Candidate(item,priority));
	}
	private void addType(TypeSymbol ts,int priority){
		if(ts==null||ts.name==null) return;
		addSymbol(ts.name,ts,priority);
	}
	private void addField(FieldSymbol f,int priority){
		if(f==null||f.name==null) return;
		CompletionItem item=new CompletionItem(f.name);
		item.setInsertText(f.name);
		item.setKind(CompletionItemKind.Field);
		item.setDetail(f.typeName);
		attachData(item,f);
		pool.add(new Candidate(item,priority));
	}
	private void addMethod(FunctionSymbol m,int priority){
		if(m==null||m.originalName==null) return;
		// 构造函数/析构函数不是 `obj.method` / 普通表达式的候选，别让 `<init>` 污染补全
		if(m.originalName.startsWith("<")) return;
		CompletionItem item=new CompletionItem(m.originalName);
		// 方法用 snippet，光标跳到括号内；光标后已有 `(` 时只替换名字
		if(followingParen){
			item.setInsertText(m.originalName);
		}
		else{
			item.setInsertText(m.originalName+"($0)");
			item.setInsertTextFormat(InsertTextFormat.Snippet);
		}
		item.setKind(CompletionItemKind.Method);
		item.setDetail(m.returnType);
		attachData(item,m);
		pool.add(new Candidate(item,priority));
	}
	private void addVariable(VariableSymbol v,int priority){
		if(v==null||v.name==null) return;
		// 全局变量的 name 是 mangle 名，补全必须给源码名（originalName）
		String name=v.originalName!=null?v.originalName:v.name;
		addSymbol(name,v,priority);
	}
	// ============================================================
	// 上下文评分
	// ============================================================
	private void addSimple(String name,CompletionItemKind kind,int priority){
		if(name==null) return;
		CompletionItem item=new CompletionItem(name);
		item.setInsertText(name);
		item.setKind(kind);
		pool.add(new Candidate(item,priority));
	}
	// ============================================================
	// 去重 + 排序
	// ============================================================
	private List<CompletionItem> finalize(String prefix,Context ctx){
		// 1. 评分：负数（完全不像关）直接过滤；同名保留分数最高
		Map<String,Candidate> best=new LinkedHashMap<>();
		for(Candidate c: pool){
			int s=score(c,prefix,ctx);
			if(s<0) continue;
			c.score=s;
			Candidate ex=best.get(c.label);
			if(ex==null||s>ex.score) best.put(c.label,c);
		}
		// 2. 排序：分数从高到低；同分（尤其 0 分）按 ASCII
		List<Candidate> filtered=new ArrayList<>(best.values());
		filtered.sort(Comparator
							  .comparingInt((Candidate c)->-c.score)
							  .thenComparing(c->c.label));
		// 3. 转 List<CompletionItem>，限制数量；sortText 与评分顺序保持一致
		List<CompletionItem> result=new ArrayList<>();
		int limit=Math.min(filtered.size(),300);
		for(int i=0;i<limit;i++){
			Candidate c=filtered.get(i);
			c.item.setSortText(String.format("%06d_%s",100000-c.score,c.label));
			result.add(c.item);
		}
		return result;
	}
	/**
	 * 最终分数：
	 * <ul>
	 *   <li>&gt; 0：强相关；</li>
	 *   <li>= 0：可能需要（按 ASCII 排序）；</li>
	 *   <li>&lt; 0：完全不像关，直接过滤。</li>
	 * </ul>
	 */
	private int score(Candidate c,String prefix,Context ctx){
		return baseScore(c.priority,ctx,c.item.getKind())
			   +prefixScore(c.label,prefix)
			   +caseScore(c.label,prefix);
	}
	/**
	 * 上下文 + 符号来源的基础分（不含前缀/大小写）。
	 */
	private int baseScore(int priority,Context ctx,CompletionItemKind kind){
		// "." 成员访问：该对象的成员是唯一强相关项
		if(ctx==Context.MEMBER_ACCESS) return 1000;
		// import 路径：模块名强相关
		if(ctx==Context.IMPORT_PATH) return 800;
		int base=switch(priority){
			case P_LOCAL -> 200;        // 局部变量 / 参数 / 模板参数
			case P_THIS_MEMBER -> 180;  // this 的成员
			case P_FILE -> 160;         // 本文件顶层
			case P_IMPORT -> 140;       // import 进来的
			case P_CROSS_FILE -> 120;   // 跨文件 public
			case P_BUILTIN -> 100;      // 内置类型
			case P_KEYWORD -> 0;        // 关键字默认“可能需要的”
			default -> 0;
		};
		boolean type=kind==CompletionItemKind.Class
					 ||kind==CompletionItemKind.Struct
					 ||kind==CompletionItemKind.Interface
					 ||kind==CompletionItemKind.Enum
					 ||kind==CompletionItemKind.TypeParameter;
		boolean keyword=kind==CompletionItemKind.Keyword;
		boolean value=kind==CompletionItemKind.Variable
					  ||kind==CompletionItemKind.Field
					  ||kind==CompletionItemKind.Function
					  ||kind==CompletionItemKind.Method;
		switch(ctx){
			case TYPE_POSITION:
				if(type) base+=100;
				else if(keyword) base-=100;   // 类型位置里 class/struct 等关键字弱相关
				break;
			case DECLARATION_POSITION:
				if(keyword) base+=300;        // 声明开头优先修饰符/关键字
				else if(type) base+=50;
				break;
			case EXPRESSION_POSITION:
				if(value) base+=50;
				else if(type) base-=100;      // 表达式里类型只作为静态访问/构造的弱候选
				// 关键字保持 0 分：可能需要的，ASCII 排在正分之后
				break;
			default:
				break;
		}
		return base;
	}
	// ============================================================
	// 位置 / 文本辅助
	// ============================================================
	private Scope currentScope(){
		if(fileScope==null) return null;
		Pair<Scope,ASTNode> pair=fileScope.findNodeInSource(pos.getLine(),pos.getCharacter());
		return pair.first!=null?pair.first:fileScope;
	}
	/**
	 * 当前位置是否在函数/构造函数/析构函数**体**内（函数头、类/结构体/接口体都不算）。
	 */
	private boolean insideFunction(){
		boolean inBlock=false;
		for(Scope s=currentScope();s!=null;s=s.getParent()){
			ASTNode n=s.scopeNode;
			if(n instanceof FunctionDecl||n instanceof ConstructorFuncDecl||n instanceof DestructorFuncDecl){
				if(inBlock) return true;   // 已经过了 CodeBlock 才是函数体；函数头不算
				break;
			}
			if(n instanceof CodeBlock){
				inBlock=true;
				continue;
			}
			if(n instanceof ClassDecl||n instanceof StructDecl||n instanceof InterfaceDecl){
				break;
			}
		}
		// AST 还是旧版本（末尾新起的行没有节点）→ 用文本花括号兜底
		return textuallyInsideFunction();
	}
	private boolean textuallyInsideFunction(){
		int off=offsetAt(content,pos);
		if(off<=0||off>content.length()) return false;
		String before=content.substring(0,off);
		Matcher m=FUNC_BODY.matcher(before);
		while(m.find()){
			if(braceBalance(before,m.end()-1)>0) return true;
		}
		return false;
	}
	private ASTNode findNodeAtCursor(){
		if(fileScope==null) return null;
		Pair<Scope,ASTNode> pair=fileScope.findNodeInSource(pos.getLine(),pos.getCharacter());
		return pair.second;
	}
	// ============================================================
	// 上下文
	// ============================================================
	public enum Context{
		MEMBER_ACCESS,       // obj. | MyClass.
		TYPE_POSITION,       // var x: | new | implements | extends
		IMPORT_PATH,         // import ... from |
		DECLARATION_POSITION,// 行首、修饰符位置
		EXPRESSION_POSITION  // 赋值右边、参数、return 等（默认）
	}
	// ============================================================
	// 候选：带优先级
	// ============================================================
	private static class Candidate{
		final CompletionItem item;
		final int priority;
		final String label;
		/**
		 * finalize 时写入的上下文评分（负分已被过滤）
		 */
		int score;
		Candidate(CompletionItem item,int priority){
			this.item=item;
			this.priority=priority;
			this.label=item.getLabel();
		}
	}
}