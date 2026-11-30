package yzrilyzr.niuuu.parser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import yzrilyzr.ast.CharReader;
import yzrilyzr.ast.Token;
import yzrilyzr.ast.TokenReader;
import yzrilyzr.ast.TokenType;
import yzrilyzr.niuuu.lexer.NiuUuLexer;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.ArrayList;
import java.util.List;

public class NiuUuASTParser{
	public static final String[] FuncKeywords={"fn","func","function","native","async","virtual","override"};
	public static final String[] ValueKeywords={"var","native","void","const","byte","short","char","int","long","float","double","struct","class","interface"};
	public static final String[] TypeKeywords={"auto","null"};
	public static final String[] ModifierKeywords={"public","protected","private","static","virtual","override","async","native","nonjit","mutable","const","volatile"};
	final NiuUuLexer lexer=new NiuUuLexer();
	private final String source;
	private final TokenReader tokens;
	private final NiuUuASTPattern astPattern=new NiuUuASTPattern();
	public NiuUuASTParser(String s){
		this.source=s;
		tokens=lexer.parse(source);
	}
	public static boolean inStrList(String a,String[] l){
		for(String k: l){
			if(k.equals(a)) return true;
		}
		return false;
	}
	/**
	 * 当前 token 是不是注释（行注释/块注释都算）。
	 */
	private static boolean isCommentToken(TokenReader tokens){
		return tokens.is(TokenType.LineComment)||tokens.is(TokenType.BlockComment);
	}
	/**
	 * 把当前注释 token 包成 Trivia（不移动游标）。
	 */
	private static Trivia currentComment(TokenReader tokens){
		if(tokens.is(TokenType.BlockComment)){
			BlockComment c=new BlockComment();
			c.setSourceIndex(tokens.getToken());
			c.comment=tokens.getString();
			return c;
		}
		LineComment c=new LineComment();
		c.setSourceIndex(tokens.getToken());
		c.comment=tokens.getString();
		return c;
	}
	/**
	 * 变长形参在**函数体内**的类型是 `Array<元素>`（`fn f(v: int...)` → `v: Array<int>`，
	 * 用户 2026-11-10 裁定：调用点把尾部实参打包成标准库容器）。
	 * <p>
	 * 直接标在 {@link Parameter#type} 上，S1/S2/S3/IR/mangle 就全走同一条类型名路径
	 * （`v.length` / `v[i]` 与普通数组一致）。{@code isVarArg} 仍然保留：
	 * mangle 靠它打 `[varg]` 与真正的 `v: Array<int>` 参数区分，调用点靠它打包实参。
	 */
	private static void markVarArgArray(Parameter a){
		if(a==null||a.type==null) return;
		if(a.type.isArr||a.type.isRawPtr) return;   // `v: int[]...` 已是数组，不再套一层
		a.type.isArr=true;
		a.type.arrLen=null;
	}
	public NiuUuASTRoot parse(){
		tokens.reset();
		return parseToAST(tokens);
	}
	private NiuUuASTRoot parseToAST(TokenReader tokens){
		NiuUuASTRoot root=new NiuUuASTRoot();
		while(tokens.has()){
			ASTNode node=parseDeclOrStmt(root,tokens);
			if(node!=null) root.nodes.add(node);
		}
		root.setParent(null);
		return root;
	}
	@Nullable
	private ASTNode parseDeclOrStmt(ASTNode parent,TokenReader tokens){
		if(tokens.is(TokenType.BlockComment)){
			parseBlockComment(parent,tokens);
			return null;
		}
		if(tokens.is(TokenType.LineComment)){
			parseLineComment(parent,tokens);
			return null;
		}
		if(startsAsyncPoolFunc(tokens)||startsFuncDeclWithFnKeyword(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(tokens.is("unsafe","asm")){
			Modifier mm=new Modifier(tokens.getString());
			mm.setSourceIndex(tokens);
			tokens.next();
			CodeBlock cb=parseCodeBlock(tokens);
			cb.modifiers.add(mm);
			return cb;
		}
		if(astPattern.classDecl.matches(tokens)){
			return parseClassDeclaration(tokens);
		}
		if(astPattern.structDecl.matches(tokens)){
			return parseStructDeclaration(tokens);
		}
		if(astPattern.enumDecl.matches(tokens)){
			return parseEnumDeclaration(tokens);
		}
		if(astPattern.interfaceDecl.matches(tokens)){
			return parseInterfaceDeclaration(tokens);
		}
		if(astPattern.nativeFuncDecl.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(astPattern.funcDeclCStyle.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(tokens.is("fn","function")){
			return parseFuncDeclaration(tokens);
		}
		if(startsAsyncPoolFunc(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(astPattern.funcDeclAsyncPool.matches(tokens)||astPattern.funcDeclAsyncPoolMod.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(astPattern.funcDeclWithFn.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(astPattern.virtualFuncDecl.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		if(astPattern.typeAliasDecl.matches(tokens)){
			return parseTypeAlias(tokens);
		}
		if(tokens.is("var","const")||!tokens.is("return","delete","throw","import","export","break","continue","goto",
												"new")&&astPattern.valueDecl.matches(tokens)){
			return parseValueDeclaration(tokens);
		}
		if(astPattern.nativeFuncDecl.matches(tokens)){
			return parseFuncDeclaration(tokens);
		}
		return parseStatement(tokens);
	}
	private void parseLineComment(ASTNode parent,TokenReader tokens){
		LineComment c=new LineComment();
		c.setSourceIndex(tokens.getToken());
		c.comment=tokens.getString();
		tokens.next();
		parent.addComment(c);
	}
	private void parseBlockComment(ASTNode parent,TokenReader tokens){
		BlockComment c=new BlockComment();
		c.setSourceIndex(tokens.getToken());
		c.comment=tokens.getString();
		tokens.next();
		parent.addComment(c);
	}
	private ASTNode parseEnumDeclaration(TokenReader tokens){
		EnumDecl s=new EnumDecl();
		s.isPublic=parsePublic(tokens);
		s.setSourceIndex(tokens);
		expect(tokens,"enum");
		s.name=new Identifier(tokens);
		tokens.next();
		if(tokens.is(":")){
			tokens.next();
			s.type=parseTypeInfo(tokens);
		}
		else{
			s.type=new TypeInfo(new Identifier("int"));
		}
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			if(isCommentToken(tokens)){
				tokens.next();
				continue;
			}
			// enum 成员是 `Name` 或 `Name = 表达式`；表达式可以继续
			// 参与 C-44 常量折叠（`A = 100 - 8`）。不能走 parseDeclOrStmt，
			// 那条路径按普通语句要求分号，遇到枚举逗号会提前 expect ;。
			if(!tokens.is(TokenType.ID)) error(tokens,"enum 成员名必须是标识符");
			Identifier member=new Identifier(tokens);
			tokens.next();
			ASTNode entry=member;
			if(tokens.is("=")){
				tokens.next();
				ASTNode value=parseExpression(tokens,Integer.MAX_VALUE);
				entry=new BinaryExpr(member,"=",value);
				entry.setSourceIndex(member);
			}
			s.enums.add(entry);
			if(tokens.is(",")||tokens.is(";")){
				tokens.next();
				continue;
			}
			if(!tokens.is(TokenType.Symbol,"}")){
				error(tokens,"enum 成员后需要 ','、';' 或 '}'");
			}
		}
		expect(tokens,"}");
		return s;
	}
	private ASTNode parseStructDeclaration(TokenReader tokens){
		StructDecl s=new StructDecl();
		s.isPublic=parsePublic(tokens);
		s.setSourceIndex(tokens);
		expect(tokens,"struct");
		s.name=parseTypeInfo(tokens);
		assert s.name!=null;
		String name=s.name.name.value;
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			// B.20/A2.18：展开字段 ...A;（只有结构体可以用）
			if(tokens.is(TokenType.Symbol,"...")){
				s.fields.add(parseExpandField(tokens));
				continue;
			}
			if(isConstructorLike(tokens,name)){
				s.constructors.add(parseConstructorFunc(tokens));
				continue;
			}
			if(isDestructorLike(tokens,name)){
				s.destructor=parseDestructor(tokens);
				continue;
			}
			ASTNode node=parseDeclOrStmt(s,tokens);
			if(node==null) continue;
			if(node.getType()==ASTType.FUNC_DECL){
				s.methods.add((FunctionDecl)node);
			}
			else if(node.getType()==ASTType.VAR_STMT){
				s.fields.add(node);
			}
			else if(node.getType()==ASTType.IDENTIFIER){
				TypeInfo t=new TypeInfo();
				t.name=(Identifier)node;
				t.setSourceIndex(node);
				s.fields.add(t);
			}
			else{
				error(tokens,"Unexpected node type");
			}
		}
		expect(tokens,"}");
		ASTUtil.sortMethod(s.methods,true);
		for(ASTNode v: s.methods){
			ASTUtil.removeModifier(v,"public");
		}
		for(ASTNode v: s.fields){
			ASTUtil.removeModifier(v,"public");
		}
		for(ASTNode v: s.constructors){
			ASTUtil.removeModifier(v,"public");
		}
		return s;
	}
	private boolean isConstructorLike(TokenReader tokens,String name){
		return tokens.is("public","private")&&tokens.is(1,TokenType.ID,name)&&tokens.is(2,TokenType.Symbol,"(")||//
			   tokens.is(TokenType.ID,name)&&tokens.is(1,TokenType.Symbol,"(");
	}
	/**
	 * 析构函数：`~Name()`，可带显式 `public`（规范：析构函数只能是 public 且无参）。
	 * 带 `private` 也先识别出来，由 {@link #parseDestructor} 报明确错误。
	 */
	private boolean isDestructorLike(TokenReader tokens,String name){
		int off=tokens.is("public","private")?1:0;
		return tokens.is(off,TokenType.Symbol,"~")&&tokens.is(off+1,TokenType.ID,name)&&tokens.is(off+2,TokenType.Symbol,"(");
	}
	/**
	 * B.20/A2.18：展开字段 `...A;` —— 把结构体 A 的默认 public 实例字段按声明位置展开进来。
	 * AST 里保留 `...A` 原样（{@link TypeInfo#toSource} 会写回 `...`），真正的展开在 S1 里做
	 * （只改符号表，因为 AST 要过 round-trip 自检）。
	 */
	private TypeInfo parseExpandField(TokenReader tokens){
		TypeInfo t=new TypeInfo();
		t.setSourceIndex(tokens);
		expect(tokens,"...");
		TypeInfo target=parseTypeInfo(tokens);
		if(target!=null){
			t.name=target.name;
			if(target.templateTypeName!=null) t.templateTypeName=target.templateTypeName;
		}
		t.isExpand=true;
		expect(tokens,";");
		return t;
	}
	private ConstructorFuncDecl parseConstructorFunc(TokenReader tokens){
		ConstructorFuncDecl f=new ConstructorFuncDecl();
		f.setSourceIndex(tokens);
		if(tokens.is("public","private")){
			Modifier mm=new Modifier(tokens.getString());
			mm.setSourceIndex(tokens);
			tokens.next();
			f.isPublicOrPrivate=mm;
		}
		f.name=new Identifier(tokens);
		tokens.next();
		f.arguments=parseParameterDeclList(tokens);
		if(tokens.is(TokenType.Symbol,":")){
			tokens.next();
			while(!tokens.is(TokenType.Symbol,"{")){
				InitializerEntry i=new InitializerEntry();
				i.name=new Identifier(tokens);
				tokens.next();
				i.args=parseArgumentList(tokens);
				if(i.args.args.size()==1) i.expr=i.args.args.get(0);
				f.initializers.add(i);
				if(tokens.is(TokenType.Symbol,",")){
					tokens.next();
				}
			}
		}
		f.code=parseCodeBlock(tokens);
		return f;
	}
	private ASTNode parseClassDeclaration(TokenReader tokens){
		ClassDecl d=new ClassDecl();
		d.isPublic=parsePublic(tokens);
		d.setSourceIndex(tokens);
		expect(tokens,"class");
		d.name=parseTypeInfo(tokens);
		assert d.name!=null;
		String name=d.name.name.value;
		if(tokens.is(":")){
			tokens.next();
			while(!tokens.is(TokenType.Symbol,"{")){
				d.implementsList.add(parseTypeInfo(tokens));
				if(tokens.is(",")){
					tokens.next();
				}
			}
		}
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			if(tokens.is(TokenType.Symbol,"...")){
				// B.20：class 不能使用展开字段（只能展开结构体的字段）
				error(tokens,"class 不能使用展开字段，只有结构体可以");
			}
			if(isConstructorLike(tokens,name)){
				d.constructors.add(parseConstructorFunc(tokens));
				continue;
			}
			if(isDestructorLike(tokens,name)){
				d.destructor=parseDestructor(tokens);
				continue;
			}
			ASTNode node=parseDeclOrStmt(d,tokens);
			if(node==null) continue;
			if(node.getType()==ASTType.FUNC_DECL){
				d.methods.add((FunctionDecl)node);
			}
			else if(node.getType()==ASTType.VAR_STMT){
				d.fields.add((ValueDeclStatement)node);
			}
			else{
				error(tokens,"Unexpected node type");
			}
		}
		expect(tokens,"}");
		ASTUtil.sortMethod(d.methods,false);
		for(ASTNode v: d.methods){
			ASTUtil.removeModifier(v,"private");
		}
		for(ASTNode v: d.fields){
			ASTUtil.removeModifier(v,"private");
		}
		for(ASTNode v: d.constructors){
			ASTUtil.removeModifier(v,"private");
		}
		return d;
	}
	private DestructorFuncDecl parseDestructor(TokenReader tokens){
		DestructorFuncDecl de=new DestructorFuncDecl();
		if(tokens.is("public","private")){
			Modifier mm=new Modifier(tokens.getString());
			mm.setSourceIndex(tokens);
			tokens.next();
			if("private".equals(mm.name)){
				error(tokens,"析构函数只能是 public（可省略修饰符）");
			}
			de.isPublic=mm;
		}
		de.setSourceIndex(tokens);
		expect(tokens,"~");
		de.name=new Identifier(tokens);
		tokens.next();
		expect(tokens,"(");
		// 规范：析构函数无参
		if(!tokens.is(TokenType.Symbol,")")){
			error(tokens,"析构函数不能有参数");
		}
		expect(tokens,")");
		de.code=parseCodeBlock(tokens);
		return de;
	}
	private ASTNode parseInterfaceDeclaration(TokenReader tokens){
		InterfaceDecl d=new InterfaceDecl();
		d.isPublic=parsePublic(tokens);
		d.setSourceIndex(tokens);
		expect(tokens,"interface");
		d.name=parseTypeInfo(tokens);
		if(tokens.is(":")){
			tokens.next();
			while(!tokens.is(TokenType.Symbol,"{")){
				d.extendsList.add(parseTypeInfo(tokens));
				if(tokens.is(",")){
					tokens.next();
				}
			}
		}
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			ASTNode node=parseDeclOrStmt(d,tokens);
			if(node==null) continue;
			if(node.getType()==ASTType.FUNC_DECL){
				d.methods.add((FunctionDecl)node);
			}
			else if(node.getType()==ASTType.VAR_STMT){
				ValueDeclStatement vd=(ValueDeclStatement)node;
				if(!vd.isConst||!vd.isStatic()) error(tokens,"接口内必须是静态常量");
				d.staticConstList.add(vd);
			}
			else{
				error(tokens,"Unexpected node type");
			}
		}
		expect(tokens,"}");
		ASTUtil.sortMethod(d.methods,true);
		return d;
	}
	private FunctionDecl parseFuncDeclaration(TokenReader tokens){
		FunctionDecl d=new FunctionDecl();
		try{
			while(isModifier(tokens.getString())||tokens.is("async")){
				String m=tokens.getString();
				if(m.equals("async")){
					AsyncModifier asyncModifier=new AsyncModifier();
					asyncModifier.setSourceIndex(tokens);
					tokens.next();
					if(tokens.is(TokenType.Symbol,"(")){
						tokens.next();
						asyncModifier.poolName=new Identifier(tokens);
						tokens.next();
						expect(tokens,")");
					}
					d.modifiers.add(asyncModifier);
				}
				else{
					Modifier mm=new Modifier(tokens.getString());
					mm.setSourceIndex(tokens);
					d.modifiers.add(mm);
					tokens.next();
				}
			}
			if(tokens.is(ValueKeywords)){
				d.returnType=parseTypeInfo(tokens);
			}
			if(tokens.is(FuncKeywords)){
				d.setSourceIndex(tokens);
				tokens.next();
			}
			if(astPattern.funcPreRetunType.matches(tokens)){
				d.returnType=parseTypeInfo(tokens);
			}
			if(tokens.is("operator")){
				Identifier opName=new Identifier();
				opName.setSourceIndex(tokens);
				String operatorName=tokens.getString();
				tokens.next();
				if(tokens.is("[")&&tokens.is(1,"]")){
					tokens.next();
					tokens.next();
					operatorName+="[]";
				}
				else{
					operatorName+=tokens.getString();
					tokens.next();
				}
				opName.value=operatorName;
				d.name=opName;
			}
			else{
				d.name=new Identifier(tokens);
				tokens.next();
			}
			// 模板参数：fn arraycopy<T>(...)（AOT 单态化）
			if(tokens.is("<")){
				d.templateTypeName.addAll(parseTemplateArgs(tokens));
			}
			d.arguments=parseParameterDeclList(tokens);
			if(tokens.is("throws")){
				tokens.next();
				d.throwType=parseTypeInfo(tokens);
			}
			if(tokens.is(":")){
				tokens.next();
				d.returnType=parseTypeInfo(tokens);
			}
			if(tokens.is(";")){
				tokens.next();
			}
			else{
				d.code=parseCodeBlock(tokens);
			}
		}catch(Exception e){
			if(e instanceof NiuUuSyntaxException) throw e;
			error(tokens,"parseFuncDeclaration");
		}
		return d;
	}
	private boolean isModifier(String tokens){
		return inStrList(tokens,ModifierKeywords);
	}
	/**
	 * 形如 `[modifiers] async("Pool") fn ...`（TokenPattern 对带实参的 async 不稳，直接识别）。
	 */
	private boolean startsAsyncPoolFunc(TokenReader tokens){
		int i=0;
		while(tokens.is(i,"public","private","protected","static","virtual","override","const","volatile","native")) i++;
		return tokens.is(i,"async")&&tokens.is(i+1,"(");
	}
	/**
	 * `[modifiers] fn ...`：直接走函数解析，避免 TokenPattern 对嵌套模板 `>>` 的分词限制。
	 */
	private boolean startsFuncDeclWithFnKeyword(TokenReader tokens){
		int i=0;
		while(tokens.is(i,"public","private","protected","static","virtual","override","const","volatile","native")) i++;
		return tokens.is(i,"fn","function");
	}
	private ParameterList parseParameterDeclList(TokenReader tokens){
		ParameterList a=new ParameterList();
		//a.setSourceIndex(tokens);
		if(tokens.is(TokenType.Symbol,"(")){
			tokens.next();
			while(true){
				if(tokens.is(TokenType.Symbol,",")){
					tokens.next();
					continue;
				}
				if(tokens.is(TokenType.Symbol,")")){
					tokens.next();
					break;
				}
				a.params.add(parseParameterDecl(tokens));
			}
		}
		else if(tokens.is(TokenType.ID)){
			a.params.add(parseParameterDecl(tokens));
		}
		return a;
	}
	private Parameter parseParameterDecl(TokenReader tokens){
		if(tokens.is("null")){
			Parameter a=new Parameter();
			a.setSourceIndex(tokens);
			a.type=parseTypeInfo(tokens);
			return a;
		}
		// 形态 5 / 6：T N [= E]   ← 必须最先（吃 T 的后缀）
		if(astPattern.P_PRE.matches(tokens)){
			int end=astPattern.P_PRE.match(tokens);
			Parameter a=new Parameter();
			a.setSourceIndex(tokens);
			a.type=parseTypeInfo(tokens);                    // 吃 T
			a.name=new Identifier(tokens);                   // 吃 N
			tokens.next();
			if(tokens.is("...")){
				tokens.next();
				a.isVarArg=true;
				markVarArgArray(a);
			}
			if(tokens.is("=")){
				tokens.next();
				a.defVal=parseExpression(tokens,Integer.MAX_VALUE);
			}
			return a;
		}
		// 形态 3 / 4：N : T [= E]
		if(tokens.is(TokenType.ID)&&tokens.is(1,":")){
			Parameter a=new Parameter();
			a.setSourceIndex(tokens);
			a.name=new Identifier(tokens);
			tokens.next();
			tokens.next();                                   // 吃 :
			a.type=parseTypeInfo(tokens);                    // 吃 T
			if(tokens.is("...")){
				tokens.next();
				a.isVarArg=true;
				markVarArgArray(a);
			}
			if(tokens.is("=")){
				tokens.next();
				a.defVal=parseExpression(tokens,Integer.MAX_VALUE);
			}
			return a;
		}
		// 形态 7 / 8：N [ ... ] [= E]
		if(tokens.is(TokenType.ID)&&tokens.is(1,"[")){
			Parameter a=new Parameter();
			a.setSourceIndex(tokens);
			a.name=new Identifier(tokens);
			tokens.next();
			// 吃 [ ... ] 层级块
			int depth=0;
			do{
				String s=tokens.getString();
				if("[".equals(s)) depth++;
				else if("]".equals(s)) depth--;
				tokens.next();
			}while(depth>0&&tokens.has());
			if(tokens.is("=")){
				tokens.next();
				a.defVal=parseExpression(tokens,Integer.MAX_VALUE);
			}
			return a;
		}
		// 形态 9：N [= E]
		if(tokens.is(TokenType.ID)){
			Parameter a=new Parameter();
			a.setSourceIndex(tokens);
			a.name=new Identifier(tokens);
			tokens.next();
			if(tokens.is("...")){
				tokens.next();
				a.isVarArg=true;
				markVarArgArray(a);
			}
			if(tokens.is("=")){
				tokens.next();
				a.defVal=parseExpression(tokens,Integer.MAX_VALUE);
			}
			return a;
		}
		error(tokens,"Invalid argument");
		return null;
	}
	private TypeInfo parseTypeInfo(TokenReader tokens){
		TypeInfo t=new TypeInfo();
		t.setSourceIndex(tokens);
		if(tokens.is("(")){
			t.funcType=parseFuncType(tokens);
			return t;
		}
		String t1=tokens.getString();
		if(t1.equals("var")){
			return null;
		}
		if(t1.equals("const")){
			// 类型级 const 修饰：`const int` / `Array<const int>`，const 修饰的是
			// **该 TypeInfo 的存储**（不可变），不是声明级 const（ValueDeclStatement.isConst）。
			Modifier cm=new Modifier("const");
			cm.setSourceIndex(tokens);
			t.modifiers.add(cm);
			tokens.next();
		}
		t.name=new Identifier(tokens);
		tokens.next();
		if(tokens.is("*")){
			// A6：循环吃多个 `*`（`byte**` 指针的指针）；isRawPtr 保持 true 兼容旧判断，
			// 层级记在 ptrDepth（输出/类型名按深度展开）
			t.isRawPtr=true;
			while(tokens.is("*")){
				tokens.next();
				t.ptrDepth++;
			}
		}
		if(tokens.is("&")){
			tokens.next();
			t.isRefer=true;
		}
		if(tokens.is("[")){
			tokens.next();
			t.isArr=true;
			if(!tokens.is("]")){
				t.arrLen=parseExpression(tokens,Integer.MAX_VALUE);
			}
			expect(tokens,"]");
		}
		else if(tokens.is("<")){
			tokens.next();
			while(!tokens.is(">",">>")){
				// 死循环保护（fail-closed，不许 OOM）：
				// 1) `parseTypeInfo` 对 `var`/`const` 返回 null 且**不消费 token** —— 模板实参位置
				//    出现它们会原地打转直到 OutOfMemoryError；
				// 2) `<` 其实是比较运算符时（`if(a < b)` 的 lambda 参数列表试探路径会一路吃到这里），
				//    吃到 EOF 后 `next()` 不再前进，同样原地打转。
				// 两种情况都必须抛（调用方 parsePrefix 的 mark/markReset 会回滚成普通表达式）。
				if(!tokens.has()){
					throw new NiuUuSyntaxException(null,null,"Syntax Error (EOF): 模板实参列表未闭合（缺少 '>'）");
				}
				Token before=tokens.getToken();
				String beforeStr=tokens.getString();
				TypeInfo tparam=parseTypeInfo(tokens);
				if(tparam==null){
					throw new NiuUuSyntaxException(null,null,"Syntax Error: 模板实参位置不允许 '"+beforeStr+"'（需要类型名）");
				}
				t.templateTypeName.add(tparam);
				// 模板参数约束：class Box<T: A & B | C>（malabehavior「模板泛型」）
				parseTemplateParamConstraint(tokens,tparam);
				if(tokens.is(",")){
					tokens.next();
				}
				if(tokens.getToken()==before){
					throw new NiuUuSyntaxException(null,null,"Syntax Error: 模板实参列表在 '"+beforeStr+"' 处无法前进（'<' 可能是比较运算符）");
				}
			}
			if(tokens.is(">>")){
				Token t11=tokens.getToken();
				tokens.setAs(new Token(t11.sourceIndex,t11.sourceStartLine,t11.sourceStartLineCol,t11.sourceStartLine,t11.sourceStartLineCol+1,">",
									   TokenType.Symbol),
							 new Token(t11.sourceIndex+1,t11.sourceStartLine,t11.sourceStartLineCol+1,t11.sourceStartLine,t11.sourceStartLineCol+2,
									   ">",TokenType.Symbol));
			}
			expect(tokens,">");
			// 泛型实参之后仍可跟引用后缀：R<int>&。
			if(tokens.is("&")){
				tokens.next();
				t.isRefer=true;
			}
		}
		if(t.name.value.equals("number")){
			t.name.value="double";
		}
		return t;
	}
	/**
	 * 模板实参列表 `<T1,T2>`（含 `>>` 拆分）。用于函数模板声明与模板调用。
	 * 每个实参必须是合法类型名开头（标识符或类型关键字），否则抛出异常，
	 * 让调用方（成员模板调用尝试）回退为 `<` 二元比较。
	 */
	/**
	 * 模板参数约束：`T: A &amp; B | C`。
	 * <p>
	 * 语法：`:` 之后是 OR 分支列表，`&amp;` 表示"同时实现"，`|` 表示"任一实现"。
	 * 约束名按**裸类型名**解析（可带模板实参）；这里不能直接用 {@link #parseTypeInfo}
	 * ——它会把 `A &amp; B` 里的 `&amp;` 当成引用修饰吃掉（`T&amp;` 引用语法）。
	 */
	private void parseTemplateParamConstraint(TokenReader tokens,TypeInfo param){
		if(param==null||!tokens.is(":")) return;
		tokens.next();
		param.constraintGroups=new ArrayList<>();
		ArrayList<TypeInfo> cur=new ArrayList<>();
		cur.add(parseConstraintTypeName(tokens));
		while(tokens.is("&")||tokens.is("|")){
			String sep=tokens.getString();
			tokens.next();
			TypeInfo next=parseConstraintTypeName(tokens);
			if("|".equals(sep)){
				param.constraintGroups.add(cur);
				cur=new ArrayList<>();
			}
			cur.add(next);
		}
		param.constraintGroups.add(cur);
	}
	private TypeInfo parseConstraintTypeName(TokenReader tokens){
		if(!tokens.is(TokenType.ID)){
			error(tokens,"模板参数约束必须是类型名");
		}
		TypeInfo t=new TypeInfo();
		t.setSourceIndex(tokens);
		t.name=new Identifier(tokens);
		tokens.next();
		if(tokens.is("<")){
			t.templateTypeName.addAll(parseTemplateArgs(tokens));
		}
		return t;
	}
	private List<TypeInfo> parseTemplateArgs(TokenReader tokens){
		List<TypeInfo> out=new ArrayList<>();
		expect(tokens,"<");
		while(!tokens.is(">",">>")){
			if(!isTemplateArgStart(tokens)){
				throw new NiuUuSyntaxException(tokens,null,"不是模板实参列表");
			}
			TypeInfo tparam=parseTypeInfo(tokens);
			out.add(tparam);
			// 声明处可以带约束：fn test<T: SomeInterface>(...)
			parseTemplateParamConstraint(tokens,tparam);
			if(tokens.is(",")){
				tokens.next();
			}
		}
		if(tokens.is(">>")){
			Token t11=tokens.getToken();
			tokens.setAs(new Token(t11.sourceIndex,t11.sourceStartLine,t11.sourceStartLineCol,t11.sourceStartLine,t11.sourceStartLineCol+1,">",
								   TokenType.Symbol),
						 new Token(t11.sourceIndex+1,t11.sourceStartLine,t11.sourceStartLineCol+1,t11.sourceStartLine,t11.sourceStartLineCol+2,">",
								   TokenType.Symbol));
		}
		expect(tokens,">");
		return out;
	}
	/**
	 * 模板实参开头的合法形态：标识符或类型关键字
	 */
	private boolean isTemplateArgStart(TokenReader tokens){
		if(tokens.is(TokenType.ID)) return true;
		return inStrList(tokens.getString(),
						 new String[]{"byte","short","int","long","float","double","char","bool","boolean","void","uint","ulong","ushort","ubyte","var","const","struct","class","interface","auto","fn","func"});
	}
	private FunctionPointerType parseFuncType(TokenReader tokens){
		FunctionPointerType ft=new FunctionPointerType();
		expect(tokens,"(");
		while(tokens.has()&&!tokens.is(")")){
			TypeInfo t=parseTypeInfo(tokens);
			ft.paramTypes.add(t);
			if(tokens.is(",")){
				tokens.next();
			}
		}
		expect(tokens,")");
		expect(tokens,"->");
		ft.returnType=parseTypeInfo(tokens);
		return ft;
	}
	private CodeBlock parseCodeBlock(TokenReader tokens){
		expect(tokens,"{");
		CodeBlock block=new CodeBlock();
		while(!tokens.is(TokenType.Symbol,"}")){
			ASTNode node=parseDeclOrStmt(block,tokens);
			if(node!=null) block.nodes.add(node);
		}
		expect(tokens,"}");
		return block;
	}
	private ASTNode parseStatement(TokenReader tokens){
		// 空语句
		if(tokens.is(";")){
			tokens.next();
			return null;
		}
		// 块语句
		if(tokens.is("{")){
			return parseCodeBlock(tokens);
		}
		// 控制流关键字
		if(tokens.is("if")) return parseIfStmt(tokens);
		if(tokens.is("while")) return parseWhileStmt(tokens);
		if(tokens.is("for")) return parseForStmt(tokens);
		if(tokens.is("try")) return parseTryStmt(tokens);
		if(tokens.is("return")) return parseReturnStmt(tokens);
		if(tokens.is("continue")) return parseContinueStmt(tokens);
		if(tokens.is("break")) return parseBreakStmt(tokens);
		if(tokens.is("goto")) return parseGoToStmt(tokens);
		if(tokens.is("import")) return parseImportStmt(tokens);
		if(tokens.is("export")) return parseExportStmt(tokens);
		if(tokens.is("delete")) return parseDeleteStmt(tokens);
		if(tokens.is("throw")) return parseThrowStmt(tokens);
		if(tokens.is("@")) return parseAnnotation(tokens);
		// 表达式语句（包括函数调用、方法调用、赋值、算术等）
		ASTNode expr=parseExpression(tokens,Integer.MAX_VALUE);
		if(expr==null){
			error(tokens,"Expected statement");
			//skipToSemicolon(tokens);
			return null;
		}
		// 要求分号
		expect(tokens,";");
		return expr;
	}
	private ThrowStatement parseThrowStmt(TokenReader tokens){
		ThrowStatement n=new ThrowStatement();
		n.setSourceIndex(tokens);
		tokens.next();
		n.expr=parseExpression(tokens,Integer.MAX_VALUE);
		expect(tokens,";");
		return n;
	}
	@NotNull
	private DeleteStatement parseDeleteStmt(TokenReader tokens){
		DeleteStatement n=new DeleteStatement();
		n.setSourceIndex(tokens);
		tokens.next();
		if(tokens.is("[")&&tokens.is(1,"]")){
			tokens.next();
			tokens.next();
			n.isArray=true;
		}
		n.expr=parseExpression(tokens,Integer.MAX_VALUE);
		expect(tokens,";");
		return n;
	}
	private TryStatement parseTryStmt(TokenReader tokens){
		if(!tokens.is(TokenType.ID,"try")) error(tokens,"not try");
		TryStatement i=new TryStatement();
		i.setSourceIndex(tokens);
		tokens.next();
		i.tryBlock=parseCodeBlock(tokens);
		while(tokens.is(TokenType.ID,"catch")){
			CatchCause catchCause=new CatchCause();
			catchCause.setSourceIndex(tokens);
			tokens.next();
			catchCause.args=parseParameterDeclList(tokens);
			catchCause.block=parseCodeBlock(tokens);
			i.catchCauses.add(catchCause);
		}
		if(tokens.is(TokenType.ID,"finally")){
			Token fToken=tokens.getToken();
			tokens.next();
			i.finallyBlock=parseCodeBlock(tokens);
			i.finallyBlock.setSourceIndex(fToken);
		}
		return i;
	}
	private ImportStatement parseImportStmt(TokenReader tokens){
		ImportStatement i=new ImportStatement();
		i.setSourceIndex(tokens);
		expect(tokens,"import");
		if(tokens.is(TokenType.Symbol,"*")){
			ImportIdentifier iid=new ImportIdentifier();
			iid.fromName=new Identifier(tokens);
			i.imports.add(iid);
			tokens.next();
		}
		else if(tokens.is(TokenType.Symbol,"{")){
			tokens.next();
			while(!tokens.is(TokenType.Symbol,"}")){
				addImportEntry(tokens,i);
				if(tokens.is(TokenType.Symbol,",")){
					tokens.next();
				}
			}
			tokens.next();
		}
		else if(tokens.is(TokenType.ID)){
			addImportEntry(tokens,i);
		}
		expect(tokens,"from");
		i.moduleName=new Identifier(tokens);
		tokens.next();
		return i;
	}
	private void addImportEntry(TokenReader tokens,ImportStatement i){
		ImportIdentifier iid=new ImportIdentifier();
		iid.fromName=new Identifier(tokens);
		tokens.next();
		if(tokens.is("as")){
			iid.setSourceIndex(tokens);
			tokens.next();
			iid.asName=(new Identifier(tokens));
			tokens.next();
		}
		i.imports.add(iid);
	}
	private ASTNode parseExportStmt(TokenReader tokens){
		ExportStatement i=new ExportStatement();
		i.setSourceIndex(tokens);
		expect(tokens,"export");
		if(tokens.is(TokenType.Symbol,"{")){
			tokens.next();
			while(!tokens.is(TokenType.Symbol,"}")){
				i.exports.add(parseExportName(tokens));
				tokens.next();
				if(tokens.is(TokenType.Symbol,",")){
					tokens.next();
				}
			}
			tokens.next();
		}
		else{
			i.exports.add(parseExportName(tokens));
			tokens.next();
		}
		return i;
	}
	/**
	 * export 列表项：普通标识符，或运算符重载函数名（operator==/operator!= 等，
	 * 与函数声明的名字解析一致：operator 关键字 + 紧跟的运算符符号）。
	 * 运算符名可带签名消除重载歧义：`operator==(String, String)->boolean`
	 * （编码进 value：operator==(String,String)->boolean，S1 按签名精确匹配重载）。
	 * 返回时游标停在名字（含签名）的**最后一个 token 上**（与普通 Identifier 一致，
	 * 由调用方统一 next() 越过），避免多消费导致 export 列表游标错位。
	 */
	private Identifier parseExportName(TokenReader tokens){
		if(tokens.is("operator")){
			Identifier opName=new Identifier();
			opName.setSourceIndex(tokens);
			String operatorName=tokens.getString();
			tokens.next();
			if(tokens.is("[")&&tokens.is(1,"]")){
				tokens.next();
				tokens.next();
				operatorName+="[]";
			}
			else{
				operatorName+=tokens.getString();
			}
			// 可选签名（消除重载歧义）：operator==(String, String)->boolean
			if(tokens.is(1,"(")){
				tokens.next();  // 到 "("
				StringBuilder sig=new StringBuilder();
				sig.append("(");
				tokens.next();  // 越过 "("
				while(!tokens.is(")")){
					sig.append(tokens.getString());
					tokens.next();
					if(tokens.is(",")){
						sig.append(",");
						tokens.next();
					}
				}
				sig.append(")");
				// 游标停在 ")"；可选 "-> 返回类型"（offset 1 探测，游标最终停在返回类型上）
				if(tokens.is(1,"->")){
					tokens.next();  // 到 "->"
					tokens.next();  // 到返回类型
					sig.append("->").append(tokens.getString());
				}
				operatorName+=sig.toString();
			}
			opName.value=operatorName;
			return opName;
		}
		return new Identifier(tokens);
	}
	private AnnotationNode parseAnnotation(TokenReader tokens){
		AnnotationNode a=new AnnotationNode();
		a.setSourceIndex(tokens);
		expect(tokens,"@");
		a.name=new Identifier(tokens);
		tokens.next();
		return a;
	}
	private Token expect(TokenReader tokens,String s){
		if(!tokens.is(s)){
			error(tokens,"expect "+s);
		}
		Token next=tokens.getToken();
		tokens.next();
		return next;
	}
	private void error(TokenReader tokens,String msg){
		StringBuilder sb=new StringBuilder();
		if(tokens==null){
			sb.append("Syntax Error: ").append(msg);
			throw new NiuUuSyntaxException(null,null,sb.toString());
		}
		tokens.prev();
		if(!tokens.has()){
			sb.append("Syntax Error (EOF): ").append(msg);
			throw new NiuUuSyntaxException(tokens,null,sb.toString());
		}
		Token token=tokens.getToken();
		int sourceIndex=token.sourceIndex;
		if(source==null||sourceIndex<0||sourceIndex>=source.length()){
			sb.append("Syntax Error at position ")
			  .append(sourceIndex)
			  .append(": ")
			  .append(msg)
			  .append("\n")
			  .append("  Token: ")
			  .append(token.string)
			  .append(" (type: ")
			  .append(token.type)
			  .append(")");
		}
		else{
			// 截取前后40个字符
			int start=Math.max(0,sourceIndex-10);
			int end=Math.min(source.length(),sourceIndex+40);
			String before=source.substring(start,sourceIndex);
			String after=source.substring(sourceIndex,end);
			sb.append("Syntax Error: ")
			  .append(msg)
			  .append("\n")
			  .append("  at line ")
			  .append(token.sourceStartLine+1)
			  .append(", column ")
			  .append(token.sourceStartLine+1)
			  .append(", sourceIndex ")
			  .append(sourceIndex)
			  .append("\n")
			  .append("  ... ")
			  .append(before)
			  .append(" [ERROR->")
			  .append(after)
			  .append(" ...")
			  .append("\n")
			  .append("  Token: ")
			  .append(token.string)
			  .append(" (type: ")
			  .append(token.type)
			  .append(")");
		}
		throw new NiuUuSyntaxException(tokens,token,sb.toString());
	}
	private TypeAlias parseTypeAlias(TokenReader tokens){
		TypeAlias v=new TypeAlias();
		v.isPublic=parsePublic(tokens);
		v.setSourceIndex(tokens);
		expect(tokens,"typealias");
		// 泛型别名：`public typealias Callable<T: constraint> = () -> T;`（malabehavior「类型别名」）
		v.source=parseTypeInfo(tokens);
		expect(tokens,"=");
		v.target=parseTypeInfo(tokens);
		expect(tokens,";");
		return v;
	}
	private Modifier parsePublic(TokenReader tokens){
		if(!tokens.is("public")) return null;
		Modifier mm=new Modifier(tokens.getString());
		mm.setSourceIndex(tokens);
		tokens.next();
		return mm;
	}
	private ValueDeclStatement parseValueDeclaration(TokenReader tokens){
		ValueDeclStatement v=new ValueDeclStatement();
		while(isModifier(tokens.getString())){
			// #13：const 是值声明关键字（var/const 声明头），不能当修饰符收走，
			// 否则 `const x=5;` 的 const 被吃掉后掉进 else 走类型解析而报错。
			if(tokens.is("const")) break;
			Modifier mm=new Modifier(tokens.getString());
			mm.setSourceIndex(tokens);
			v.modifiers.add(mm);
			tokens.next();
		}
		v.setSourceIndex(tokens);
		TypeInfo commonType=null;
		if(tokens.is("var")){
			v.isConst=false;
			tokens.next();
			if(isNextValueTypeDecl(tokens)){
				commonType=parseTypeInfo(tokens);
			}
		}
		else if(tokens.is("const")){
			v.isConst=true;
			tokens.next();
			if(isNextValueTypeDecl(tokens)){
				commonType=parseTypeInfo(tokens);
			}
		}
		else{
			// #1：无 var/const 的裸声明分两种形态：
			//   名字在前 `data: int;`（public 裸字段）—— 第一个 ID 后跟 `:` → commonType=null
			//   类型在前 `int data;`（C 风格）—— ID 后跟 ID → commonType=第一个类型
			// 原来无条件把第一个 token 当类型吃掉 → `public data: int;` 的 data 被当类型名，
			// toSource 输出 `public var :: data, int: data;` → AST round-trip 失败。
			if(tokens.is(TokenType.ID)&&tokens.is(1,":")){
			}
			else{
				commonType=parseTypeInfo(tokens);
			}
		}
		while(!tokens.is(";")){
			ValueDeclarator vd=new ValueDeclarator();
			vd.setSourceIndex(tokens);
			vd.name=new Identifier(tokens);
			tokens.next();
			if(tokens.is(TokenType.Symbol,":")){
				tokens.next();
				vd.type=parseTypeInfo(tokens);
			}
			else if(commonType!=null){
				vd.type=commonType;
			}
			if(tokens.is(TokenType.Symbol,"=")){
				tokens.next();
				vd.initializer=parseExpression(tokens,Integer.MAX_VALUE);
			}
			else if(tokens.is(TokenType.Symbol,"(")){
				// var b: Vector2I(3, 4) —— 类型名后直接构造调用初始化，
				// 解析为 FunctionCall(类型名, 参数列表)
				if(vd.type!=null&&vd.type.name!=null){
					FunctionCall fc=new FunctionCall();
					Identifier callee=new Identifier(vd.type.name.value);
					callee.setSourceIndex(vd.type);
					fc.callee=callee;
					fc.args=parseArgumentList(tokens);
					vd.initializer=fc;
				}
				else{
					vd.initializer=parseArgumentList(tokens);
				}
				vd.isAtStack=true;
			}
			v.values.add(vd);
			if(tokens.is(",")) tokens.next();
		}
		expect(tokens,";");
		return v;
	}
	private boolean isNextValueTypeDecl(TokenReader tokens){
		return tokens.is(TokenType.ID)&&tokens.is(1,TokenType.ID)||tokens.is(TokenType.ID)&&tokens.is(1,"*","&")&&tokens.is(2,TokenType.ID);
	}
	private ReturnStatement parseReturnStmt(TokenReader tokens){
		ReturnStatement r=new ReturnStatement();
		r.setSourceIndex(tokens);
		tokens.next();
		if(tokens.is(";")){
			tokens.next();
			return r;
		}
		r.expr=parseExpression(tokens,Integer.MAX_VALUE);
		expect(tokens,";");
		return r;
	}
	private BreakStatement parseBreakStmt(TokenReader tokens){
		BreakStatement r=new BreakStatement();
		r.setSourceIndex(tokens);
		tokens.next();
		if(tokens.is(";")){
			tokens.next();
			return r;
		}
		r.label=new Identifier(tokens);
		tokens.next();
		expect(tokens,";");
		return r;
	}
	private ContinueStatement parseContinueStmt(TokenReader tokens){
		ContinueStatement r=new ContinueStatement();
		r.setSourceIndex(tokens);
		tokens.next();
		if(tokens.is(";")){
			tokens.next();
			return r;
		}
		r.label=new Identifier(tokens);
		tokens.next();
		expect(tokens,";");
		return r;
	}
	private GoToStatement parseGoToStmt(TokenReader tokens){
		GoToStatement r=new GoToStatement();
		r.setSourceIndex(tokens);
		tokens.next();
		if(tokens.is(";")){
			tokens.next();
			return r;
		}
		r.label=new Identifier(tokens);
		tokens.next();
		expect(tokens,";");
		return r;
	}
	private ASTNode parseForStmt(TokenReader tokens){
		// 前瞻 for ( xxx in xxx )：扫描整个 for 头部判断是否为 for-in，
		// 不对 "in" 的具体位置做任何假设（迭代变量可以是 var/const 声明、
		// 裸标识符，类型注解也可以带泛型/数组后缀，硬编码偏移都会错）
		if(looksLikeForEach(tokens)){
			ForEachStatement i=new ForEachStatement();
			i.setSourceIndex(tokens);
			expect(tokens,"for");
			expect(tokens,"(");
			ValueDeclStatement vds=new ValueDeclStatement();
			vds.setSourceIndex(tokens);
			// 迭代变量：var/const 声明或裸标识符，均可带 ": 类型" 注解
			vds.isConst=tokens.is("const");
			if(tokens.is("var","const")) tokens.next();
			ValueDeclarator vd=new ValueDeclarator();
			vd.setSourceIndex(tokens);
			vd.name=new Identifier(tokens);
			tokens.next();
			if(tokens.is(TokenType.Symbol,":")){
				tokens.next();
				vd.type=parseTypeInfo(tokens);
			}
			vds.values.add(vd);
			i.varDecl=vds;
			i.token_in=expect(tokens,"in");
			i.iterableTarget=parseExpression(tokens,Integer.MAX_VALUE);
			expect(tokens,")");
			i.body=parseStatement(tokens);
			return i;
		}
		else{
			ForStatement i=new ForStatement();
			i.setSourceIndex(tokens);
			expect(tokens,"for");
			expect(tokens,"(");
			i.initializer=parseDeclOrStmt(i,tokens);
			i.condition=parseExpression(tokens,Integer.MAX_VALUE);
			expect(tokens,";");
			i.increment=parseExpression(tokens,Integer.MAX_VALUE);
			expect(tokens,")");
			i.body=parseStatement(tokens);
			return i;
		}
	}
	/**
	 * 前瞻判断 for 头部是否为 for-in 形式：for ( [var|const] x [: T] in expr )
	 * <p>
	 * 调用时当前 token 应为 "for"。用 mark/markReset 做可回溯的试探性扫描，
	 * 从 for 头部的 "(" 之后逐 token 走到与它配对的 ")" 为止：
	 * <ul>
	 * <li>在头部同一层（未进入任何嵌套括号）遇到 ID "in" → 是 for-in</li>
	 * <li>在头部同一层遇到 ";"（经典 for 的初始化/条件分隔）→ 不是</li>
	 * <li>头部 "(" 配对的 ")" 先出现（没有 in）→ 不是</li>
	 * </ul>
	 * 字面量 token（字符串/字符/数字/正则）整体跳过，避免其中的括号字符干扰配对；
	 * 头部不是 "(" 等异常情况保守返回 false（交给 expect 报出更准确的错误）。
	 */
	private boolean looksLikeForEach(TokenReader tokens){
		tokens.mark();
		try{
			if(!tokens.is("for")) return false;
			tokens.next();
			if(!tokens.is("(")) return false;
			tokens.next();
			int depth=0;// for 头部 "(" 之内的括号嵌套深度
			while(tokens.has()){
				Token tk=tokens.getToken();
				if(tk==null) return false;
				TokenType type=tk.type;
				String s=tk.string;
				// 注释与字面量整体跳过：其内容不参与括号配对，也不能是 "in"
				if(type==TokenType.LineComment||type==TokenType.BlockComment||type==TokenType.StringLiteral||type==TokenType.TemplateStringLiteral||type==TokenType.MultiLineStringLiteral||type==TokenType.CharLiteral||type==TokenType.NumberLiteral||type==TokenType.RegExpLiteral){
					tokens.next();
					continue;
				}
				if(s==null){
					tokens.next();
					continue;
				}
				if(depth==0){
					if(")".equals(s)) return false;// for 头部闭合，未遇到 in
					if(";".equals(s)) return false;// 经典 for 的分号
					if("in".equals(s)&&type==TokenType.ID) return true;
				}
				switch(s){
					case "(","[","{" -> depth++;
					case ")","]","}" -> depth--;
				}
				if(depth<0) return false;// 括号不配对，保守按经典 for 处理
				tokens.next();
			}
			return false;
		}finally{
			tokens.markReset();
		}
	}
	private ASTNode parseWhileStmt(TokenReader tokens){
		WhileStatement i=new WhileStatement();
		i.setSourceIndex(tokens);
		expect(tokens,"while");
		i.condition=parseExpression(tokens,Integer.MAX_VALUE);
		i.body=parseStatement(tokens);
		return i;
	}
	private ASTNode parseIfStmt(TokenReader tokens){
		IfStatement i=new IfStatement();
		i.setSourceIndex(tokens);
		expect(tokens,"if");
		i.condition=parseExpression(tokens,Integer.MAX_VALUE);
		i.thenPart=parseStatement(tokens);
		// `if(...){...}   // 注释` 换行再写 `else`：注释 token 挡在 else 前面，
		// 直接 is("else") 会判成"没有 else"，于是 else 落到外层当表达式语句 →
		// `Syntax Error: Invalid argument`（worklog.md C-14）。
		// 先用 mark/markReset 探测 else 是否存在，确认后把注释收进 then 块
		// （注释不丢；块的注释按行号输出，位置稳定，round-trip 不会漂）。
		boolean elseAhead=false;
		if(isCommentToken(tokens)){
			tokens.mark();
			while(isCommentToken(tokens)) tokens.next();
			elseAhead=tokens.is(TokenType.ID,"else");
			tokens.markReset();
		}
		if(elseAhead){
			java.util.List<Trivia> pending=new ArrayList<>();
			while(isCommentToken(tokens)){
				pending.add(currentComment(tokens));
				tokens.next();
			}
			if(i.thenPart!=null&&i.thenPart.getType()==ASTType.BLOCK){
				i.thenPart.comments.addAll(pending);
			}
		}
		else if(!tokens.is(TokenType.ID,"else")){
			return i;
		}
		if(tokens.is(TokenType.ID,"else")){
			i.token_else=tokens.getToken();
			tokens.next();
			i.elsePart=parseStatement(tokens);
		}
		return i;
	}
	private ArgumentList parseArgumentList(TokenReader tokens){
		expect(tokens,"(");
		ArgumentList a=new ArgumentList();
		a.setSourceIndex(tokens);
		while(!tokens.is(TokenType.Symbol,")")){
			a.args.add(parseExpression(tokens,Integer.MAX_VALUE));
			if(tokens.is(TokenType.Symbol,",")){
				tokens.next();
			}
		}
		tokens.next();
		return a;
	}
	// ========== 在 NiuuuASTParser 类中替换 parseExpression 方法 ==========
	private ASTNode parseExpression(TokenReader tokens,int minPrecedence){
		// 1. 解析前缀（原子表达式或一元运算符）
		ASTNode left=parsePrefix(tokens);
		if(left==null){
			error(tokens,"Expected expression");
			return null;
		}
		// 2. 循环处理中缀和后缀运算符
		while(tokens.has()){
			Token token=tokens.getToken();
			// ---------- 后缀运算符 ----------
			if(isPostfixOperator(tokens.getString())){
				left=parsePostfix(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 函数调用 ----------
			if(tokens.is("(")){
				left=parseCall(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 成员访问 ----------
			if(tokens.is(".")){
				left=parseMemberAccess(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 安全访问链 a?.b / a?.[i]（规范「安全访问链」） ----------
			// 必须在三元 `?` 之前判断：合法表达式不会以 '.' 开头，所以 `?` 后跟 '.'
			// 一定是安全访问（含 `?.[i]` 下标形态），不是三元
			if(tokens.is("?")&&tokens.is(1,".")){
				left=parseSafeAccess(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 模板调用：obj.member <T...> (args) ----------
			// 尝试解析模板实参 + 左括号；失败则回退为 `<` 二元比较
			if(tokens.is("<")&&left instanceof MemberAccessExpr){
				tokens.mark();
				try{
					List<TypeInfo> targs=parseTemplateArgs(tokens);
					if(tokens.is("(")){
						FunctionCall fc=new FunctionCall();
						fc.callee=left;
						fc.args=parseArgumentList(tokens);
						fc.templateTypeName.addAll(targs);
						left=fc;
						left.setSourceIndex(token);
						continue;
					}
				}catch(Exception e){
					// 不是模板调用：回退（markReset 恢复到 '<' 前）
				}
				tokens.markReset();
			}
			// ---------- 下标 ----------
			if(tokens.is("[")){
				left=parseSubscript(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 三元分割符：遇到 ':' 立刻返回（交给 parseTernary 处理） ----------
			if(tokens.is(":")){
				return left;
			}
			// ---------- 三元运算符 ----------
			if(tokens.is("?")){
				if(minPrecedence<OperatorPrecedence.getPrecedence("?")) break;     // 只在低优先级位置处理三元
				left=parseTernary(tokens,left);
				left.setSourceIndex(token);
				continue;
			}
			// ---------- 二元运算符 ----------
			String op=tokens.getString();
			int precedence=OperatorPrecedence.getPrecedence(op);
			// 数值越小优先级越高 → 当 precedence > minPrecedence 时说明遇到更低优先级的运算符，break
			if(precedence<0||precedence>minPrecedence) break;
			tokens.next();
			// 左结合要收紧到比自身优先级更高（数值更小）的区间 → precedence - 1
			int rightMinPrecedence=OperatorPrecedence.isRightAssociative(op)?precedence:precedence-1;
			ASTNode right=parseExpression(tokens,rightMinPrecedence);
			left=new BinaryExpr(left,op,right);
			left.setSourceIndex(token);
		}
		return left;
	}
	private LambdaExpr parseLambdaCore(TokenReader tokens){
		LambdaExpr lambda=new LambdaExpr();
		// 0. item 20：可选的捕获列表 [a, b]
		if(tokens.is("[")){
			lambda.captures=parseCaptureList(tokens);
		}
		// 1. 解析参数列表
		if(tokens.is("(")){
			// 括号参数列表
			lambda.parameterList=(parseLambdaParamList(tokens));
		}
		else if(tokens.is(TokenType.ID)&&!tokens.is(1,"->")){
			// 无括号的单参数（不能紧跟着 ->，否则会被当作后面的语法）
			// 实际上单参数时标识符后面应该直接跟 ->，但这里需要前瞻
			// 这个分支由外部调用者处理，这里只处理括号形式
			error(tokens,"Invalid lambda parameter");
		}
		else{
			// 单参数无括号（由外层 parsePrefix 处理，这里不应该进入）
			error(tokens,"Invalid lambda syntax");
		}
		// 2. 解析可选的返回类型（在 -> 之前）
		if(tokens.is(TokenType.Symbol,":")){
			tokens.next(); // 跳过 ':'
			lambda.returnType=parseTypeInfo(tokens);
		}
		// 3. 解析箭头 '->'
		if(!tokens.is("->")){
			error(tokens,"Expected '->' in lambda");
		}
		lambda.setSourceIndex(tokens);
		tokens.next(); // 跳过 '->'
		// 4. 解析 Lambda 体
		if(tokens.is("{")){
			lambda.body=parseCodeBlock(tokens);
		}
		else{
			lambda.body=parseExpression(tokens,Integer.MAX_VALUE);
		}
		return lambda;
	}
	// 解析前缀（原子或一元运算符）
	private ASTNode parsePrefix(TokenReader tokens){
		if(!tokens.has()) return null;
		String tokenStr=tokens.getString();
		TokenType type=tokens.getToken().type;
		// item 20：闭包捕获列表 `[a, b] (params) -> body` —— 前瞻确认（后面必须紧跟
		// `(params)` 以及 `:` 或 `->`）才当闭包，否则保持原状（`[1,2,3]` 仍是数组字面量）。
		if(tokenStr.equals("[")){
			boolean isClosure=false;
			tokens.mark();
			try{
				parseCaptureList(tokens);
				parseLambdaParamList(tokens);
				isClosure=tokens.is(":")||tokens.is("->");
			}catch(RuntimeException e){
			}
			tokens.markReset();
			if(isClosure){
				return parseLambdaCore(tokens);
			}
		}
		if(type==TokenType.ID&&tokenStr.equals("new")){
			return parseNewExpr(tokens);
		}
		if(type==TokenType.ID&&tokenStr.equals("newraw")){
			NewExpr n=parseNewExpr(tokens);
			n.isRaw=true;
			return n;
		}
		if(type==TokenType.ID&&tokenStr.equals("cast")){
			StaticCast n=new StaticCast();
			n.setSourceIndex(tokens);
			tokens.next();
			expect(tokens,"<");
			n.type=parseTypeInfo(tokens);
			expect(tokens,">");
			expect(tokens,"(");
			n.expr=parseExpression(tokens,Integer.MAX_VALUE);
			expect(tokens,")");
			return n;
		}
		if(type==TokenType.ID&&tokenStr.equals("async")){
			Token token=tokens.getToken();
			tokens.next(); // 消费 'async'
			// 检查下一个 token 是否是 '('，决定参数列表形式
			if(tokens.is("(")){
				// 括号参数列表形式：async (x) -> x
				LambdaExpr lambda=parseLambdaCore(tokens);
				lambda.isAsync=true;
				return lambda;
			}
			else if(tokens.is(TokenType.ID)){
				// 单参数无括号形式：async x -> x
				Identifier paramName=new Identifier(tokens);
				tokens.next(); // 消费参数名
				LambdaExpr lambda=new LambdaExpr();
				lambda.isAsync=true;
				lambda.parameterList=(new ParameterList());
				Parameter arg=new Parameter();
				arg.name=(paramName);
				lambda.parameterList.params.add(arg);
				// 检查可选的返回类型
				if(tokens.is(":")){
					tokens.next();
					lambda.returnType=(parseTypeInfo(tokens));
				}
				// 必须要有 ->
				if(!tokens.is("->")){
					error(tokens,"Expected '->' in async lambda");
				}
				lambda.setSourceIndex(tokens);
				tokens.next(); // 消费 '->'
				// 解析体
				if(tokens.is("{")){
					lambda.body=parseCodeBlock(tokens);
				}
				else{
					lambda.body=parseExpression(tokens,Integer.MAX_VALUE);
				}
				return lambda;
			}
			else{
				error(tokens,"Invalid async lambda syntax");
			}
		}
		// ---------- Lambda 表达式：括号参数列表 ----------
		if(tokenStr.equals("(")){
			tokens.mark();
			try{
				// 尝试解析 Lambda 参数列表
				ParameterList args=parseLambdaParamList(tokens);
				// 检查后面是否跟着 ':'（返回类型）或 '->'
				if(tokens.is(":")||tokens.is("->")){
					// 这是一个 Lambda 表达式
					tokens.markReset();
					return parseLambdaCore(tokens);
				}
				else{
					// 不是 Lambda，回滚
					tokens.markReset();
					tokens.next();
					ASTNode expr=parseExpression(tokens,Integer.MAX_VALUE);
					expect(tokens,")");
					return expr;
				}
			}catch(RuntimeException e){
				tokens.markReset();
				tokens.next();
				ASTNode expr=parseExpression(tokens,Integer.MAX_VALUE);
				expect(tokens,")");
				return expr;
			}
		}
		// ---------- Lambda 表达式：单参数无括号 ----------
		if(type==TokenType.ID&&!"await".equals(tokenStr)){
			if(tokens.is(1,"->")||tokens.is(1,":")&&tokens.is(2,"->")){
				// 这是一个单参数 Lambda（可能带返回类型）
				tokens.mark();
				Identifier paramName=new Identifier(tokens);
				tokens.next(); // 消费参数名
				LambdaExpr lambda=new LambdaExpr();
				lambda.parameterList=(new ParameterList());
				Parameter arg=new Parameter();
				arg.name=(paramName);
				lambda.parameterList.params.add(arg);
				// 检查返回类型
				if(tokens.is(":")){
					tokens.next();
					lambda.returnType=(parseTypeInfo(tokens));
				}
				if(!tokens.is("->")){
					tokens.markReset();
				}
				else{
					lambda.setSourceIndex(tokens);
					tokens.next(); // 消费 '->'
					if(tokens.is("{")){
						lambda.body=(parseCodeBlock(tokens));
					}
					else{
						lambda.body=(parseExpression(tokens,Integer.MAX_VALUE));
					}
					return lambda;
				}
			}
			//检查是否为模板函数调用
			if(tokens.is(TokenType.ID,"match")&&tokens.is(1,TokenType.Symbol,"(")){
				return parseMatchExpr(tokens);
			}
			// 结构体字面量：`Type{...a, b: 1}`（Type 后面紧跟 `{`）
			if(tokens.is(TokenType.ID)&&tokens.is(1,TokenType.Symbol,"{")){
				return parseStructLiteral(tokens);
			}
			if(astPattern.templateFunctionCall.matches(tokens)){
				return parseTypeInfo(tokens);
			}
			//检查是否为类
			if(astPattern.templateClassFunctionCall.matches(tokens)){
				return parseTypeInfo(tokens);
			}
			// 普通标识符或字面量
			return createLiteralNodeOrID(tokens);
		}
		// 字面量
		if(type==TokenType.NumberLiteral||type==TokenType.StringLiteral||type==TokenType.MultiLineStringLiteral||type==TokenType.TemplateStringLiteral||type==TokenType.CharLiteral||type==TokenType.RegExpLiteral){
			return createLiteralNodeOrID(tokens);
		}
		// 一元前缀运算符
		int precedence=OperatorPrecedence.getPrecedence(tokenStr);
		if(isPrefixOperator(tokenStr)){
			Token token=tokens.getToken();
			tokens.next();
			// `&test<int>`：显式模板函数引用（不是调用），生成 templateRef 调用节点，
			// IR 取地址路径按 <int> 实例化后返回 &c:<mangled>。
			if("&".equals(tokenStr)&&looksLikeTemplateRef(tokens)){
				FunctionCall ref=new FunctionCall();
				ref.setSourceIndex(token);
				ref.callee=new Identifier(tokens);
				tokens.next();
				ref.templateTypeName.addAll(parseTemplateArgs(tokens));
				ref.templateRef=true;
				ref.args=new ArgumentList();
				ASTNode n=createUnaryNode(tokenStr,ref,true);
				n.setSourceIndex(token);
				return n;
			}
			ASTNode operand=parseExpression(tokens,precedence);
			ASTNode n=createUnaryNode(tokenStr,operand,true);
			n.setSourceIndex(token);
			return n;
		}
		if(tokens.is("[")){
			return parseArrayLiteral(tokens);
		}
		if(tokens.is("{")){
			return parseJSONLiteral(tokens);
		}
		return null;
	}
	/**
	 * `&test<int>` 的预判：当前 token 是 ID，紧跟 `<...>`，且模板实参后**不是** `(`
	 * （带 `(` 的是普通显式模板调用表达式 `test<int>(...)`）。
	 * 用 mark/markReset 试探；`&a < b` 这类比较在 parseTemplateArgs 失败后回退。
	 */
	private boolean looksLikeTemplateRef(TokenReader tokens){
		if(!tokens.is(TokenType.ID)||!tokens.is(1,"<")) return false;
		tokens.mark();
		try{
			tokens.next();
			parseTemplateArgs(tokens);
			return !tokens.is("(");
		}catch(RuntimeException ex){
			return false;
		}finally{
			tokens.markReset();
		}
	}
	@NotNull
	private NewExpr parseNewExpr(TokenReader tokens){
		NewExpr n=new NewExpr();
		n.setSourceIndex(tokens);
		tokens.next();
		n.type=parseTypeInfo(tokens);
		if(tokens.is("(")){
			n.args=parseArgumentList(tokens);
		}
		return n;
	}
	/**
	 * 模式匹配（AST 语法糖）：`match(subject){ case <expr> -> <value>; ... default -> <value>; }`
	 * 以及 `case <ident> if(<guard>) -> <value>;`。真正的 if-else 降级在 S2.6。
	 */
	/**
	 * 结构体字面量（AST 语法糖）：`Type{...a, ...b, c: expr}`。
	 * 展开/合并语义在 S2.6 降级阶段完成（需要 struct 字段表）。
	 */
	private ASTNode parseStructLiteral(TokenReader tokens){
		StructLiteral sl=new StructLiteral();
		sl.setSourceIndex(tokens);
		sl.type=parseTypeInfo(tokens);
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			StructLiteralEntry e=new StructLiteralEntry();
			e.setSourceIndex(tokens);
			if(tokens.is("...")){
				e.isSpread=true;
				tokens.next();
				e.value=parseExpression(tokens,Integer.MAX_VALUE);
			}
			else{
				e.name=new Identifier(tokens);
				tokens.next();
				expect(tokens,":");
				e.value=parseExpression(tokens,Integer.MAX_VALUE);
			}
			sl.entries.add(e);
			if(tokens.is(",")) tokens.next();
			else if(!tokens.is(TokenType.Symbol,"}")) error(tokens,"结构体字面量条目之间需要 ','");
		}
		expect(tokens,"}");
		return sl;
	}
	private ASTNode parseMatchExpr(TokenReader tokens){
		MatchExpr m=new MatchExpr();
		m.setSourceIndex(tokens);
		expect(tokens,"match");
		expect(tokens,"(");
		m.subject=parseExpression(tokens,Integer.MAX_VALUE);
		expect(tokens,")");
		expect(tokens,"{");
		while(!tokens.is(TokenType.Symbol,"}")){
			MatchCase c=new MatchCase();
			c.setSourceIndex(tokens);
			if(tokens.is("default")){
				tokens.next();
				c.isDefault=true;
				expect(tokens,"->");
				c.value=parseExpression(tokens,Integer.MAX_VALUE);
				if(tokens.is(";")) tokens.next();
				m.defaultValue=c.value;
				continue;
			}
			expect(tokens,"case");
			// case <ident> if(...)：绑定 subject 到新变量，guard 里使用
			if(tokens.is(TokenType.ID)&&tokens.is(1,"if")){
				c.binding=new Identifier(tokens);
				tokens.next();
				expect(tokens,"if");
				expect(tokens,"(");
				c.guard=parseExpression(tokens,Integer.MAX_VALUE);
				expect(tokens,")");
			}
			else{
				c.pattern=parseExpression(tokens,Integer.MAX_VALUE);
			}
			expect(tokens,"->");
			c.value=parseExpression(tokens,Integer.MAX_VALUE);
			if(tokens.is(";")) tokens.next();
			m.cases.add(c);
		}
		expect(tokens,"}");
		return m;
	}
	private ASTNode parseJSONLiteral(TokenReader tokens){
		expect(tokens,"{");
		JSONLiteral jsonLiteral=new JSONLiteral();
		while(!tokens.is("}")){
			Identifier key=null;
			ASTNode val;
			if(tokens.is(TokenType.StringLiteral)){
				key=new Identifier(tokens);
			}
			else if(tokens.is(TokenType.ID)){
				key=new Identifier(tokens);
			}
			else expect(tokens,"key");
			tokens.next();
			expect(tokens,":");
			if(tokens.is("{")){
				val=parseJSONLiteral(tokens);
			}
			else if(tokens.is("[")){
				val=parseArrayLiteral(tokens);
			}
			else{
				val=createLiteralNodeOrID(tokens);
			}
			jsonLiteral.map.put(key,val);
			if(tokens.is(",")) tokens.next();
		}
		expect(tokens,"}");
		return jsonLiteral;
	}
	private ASTNode parseArrayLiteral(TokenReader tokens){
		expect(tokens,"[");
		ArrayLiteral l=new ArrayLiteral();
		while(!tokens.is(TokenType.Symbol,"]")){
			ASTNode v=parseExpression(tokens,Integer.MAX_VALUE);
			l.array.add(v);
			if(tokens.is(",")) tokens.next();
		}
		expect(tokens,"]");
		return l;
	}
	/**
	 * item 20：闭包捕获列表 `[a, b]` / `[]`。只接受标识符（捕获的局部变量或参数）。
	 */
	private java.util.List<Identifier> parseCaptureList(TokenReader tokens){
		expect(tokens,"[");
		java.util.List<Identifier> caps=new java.util.ArrayList<>();
		if(!tokens.is("]")){
			while(true){
				if(!tokens.is(TokenType.ID)){
					error(tokens,"Invalid closure capture");
				}
				caps.add(new Identifier(tokens));
				tokens.next();
				if(tokens.is(",")){
					tokens.next();
					continue;
				}
				break;
			}
		}
		expect(tokens,"]");
		return caps;
	}
	private ParameterList parseLambdaParamList(TokenReader tokens){
		expect(tokens,"(");
		ParameterList list=new ParameterList();
		if(!tokens.is(")")){
			boolean first=true;
			while(true){
				if(first) first=false;
				else{
					if(tokens.is(",")) tokens.next();
					else break;
				}
				Parameter arg=parseParameterDecl(tokens);
				list.params.add(arg);
			}
		}
		expect(tokens,")");
		return list;
	}
	// 判断是否为前缀运算符（不包括二元同名运算符）
	private boolean isPrefixOperator(String op){
		return op.equals("+")||op.equals("-")||op.equals("++")||op.equals("--")||op.equals("!")||op.equals("~")||op.equals("await")||op.equals(
				"*")||op.equals("&")||op.equals("...");
	}
	// 判断是否为后缀运算符
	private boolean isPostfixOperator(String op){
		return op.equals("++")||op.equals("--");
	}
	// 处理后缀运算符
	private ASTNode parsePostfix(TokenReader tokens,ASTNode operand){
		String op=tokens.getString();
		tokens.next();
		return createUnaryNode(op,operand,false); // false 表示后缀
	}
	// 解析三元运算符 a ? b : c
	private ASTNode parseTernary(TokenReader tokens,ASTNode condition){
		tokens.next();   // 跳过 '?'
		// 分支用与 '?' 相同的优先级（14）解析：
		// 吃下所有比三元更紧的运算符（如 + - * 比较等），
		// 避免 `a ? b : c + d` 的 c+d 被外层解析成 `(a ? b : c) + d`。
		int branchMin=OperatorPrecedence.getPrecedence("?");
		ASTNode trueExpr=parseExpression(tokens,branchMin);
		expect(tokens,":");
		ASTNode falseExpr=parseExpression(tokens,branchMin);
		return new TernaryExpr(condition,trueExpr,falseExpr);
	}
	// 创建一元表达式节点（isPrefix: true=前缀, false=后缀）
	private ASTNode createUnaryNode(String op,ASTNode operand,boolean isPrefix){
		return new UnaryExpr(op,operand,isPrefix);
	}
	// 创建字面量节点
	private ASTNode createLiteralNodeOrID(TokenReader tokens){
		Token token=tokens.getToken();
		TokenType type=token.type;
		String value=token.string;
		switch(type){
			case StringLiteral -> {
				StringLiteral s=new StringLiteral();
				s.value=value;
				s.setSourceIndex(tokens);
				tokens.next();
				return s;
			}
			case MultiLineStringLiteral -> {
				StringLiteral s=new StringLiteral();
				s.isMultiLine=true;
				s.value=value;
				s.setSourceIndex(tokens);
				tokens.next();
				return s;
			}
			case TemplateStringLiteral -> {
				TemplateStringLiteral s=new TemplateStringLiteral();
				s.setSourceIndex(tokens);
				parseTemplateStringLiteral(s,tokens.getString());
				tokens.next();
				return s;
			}
			case NumberLiteral -> {
				NumberLiteral s=new NumberLiteral(value);
				s.setSourceIndex(tokens);
				tokens.next();
				return s;
			}
			case CharLiteral -> {
				CharLiteral s=new CharLiteral();
				s.value=value;
				s.setSourceIndex(tokens);
				tokens.next();
				return s;
			}
			case RegExpLiteral -> {
				RegularExpressionLiteral s=new RegularExpressionLiteral();
				s.value=value;
				s.setSourceIndex(tokens);
				tokens.next();
				if(tokens.is(TokenType.ID)){
					s.flags=new Identifier(tokens);
					tokens.next();
				}
				return s;
			}
			case ID -> {
				ASTNode s=createKeywordLiteral(tokens,value);
				if(s!=null) return s;
				ASTNode id=new Identifier(value);
				id.setSourceIndex(tokens);
				tokens.next();
				return id;
			}
			default -> {
				error(tokens,"Unresolved literal");
				return null;
			}
		}
	}
	private void parseTemplateStringLiteral(TemplateStringLiteral s,String string){
		CharReader cr=new CharReader(string.toCharArray());
		StringBuilder sb=new StringBuilder();
		cr.markTokenStart();
		NiuUuLexer iLexer=new NiuUuLexer();
		Token parent=s.srcToken;
		while(cr.has()){
			if(!cr.isSeq(0,'$','{')){
				sb.append(cr.get());
				cr.next();
				continue;
			}
			addStringToTemplate(s,cr,sb,parent);
			sb=new StringBuilder();
			cr.next();
			cr.next();
			int depthCounter=0;
			while(cr.has()){
				if(cr.is('}')){
					if(depthCounter==0){
						cr.next();
						break;
					}
					depthCounter--;
				}
				else if(cr.is('{')){
					depthCounter++;
				}
				sb.append(cr.get());
				cr.next();
			}
			Token prevTok=s.nodes.isEmpty()?null:s.nodes.get(s.nodes.size()-1).srcToken;
			int sourceStartLine=prevTok==null?parent.sourceStartLine:prevTok.sourceStartLine;
			int sourceEndLine=prevTok==null?parent.sourceEndLine:prevTok.sourceEndLine;
			int sourceEndLineCol=prevTok==null?parent.sourceEndLineCol:prevTok.sourceEndLineCol;
			TokenReader tokens=iLexer.parse(sb.toString());
			for(Token t: tokens.getTokens()){
				t.sourceStartLine=sourceStartLine;
				t.sourceStartLineCol+=sourceEndLineCol+2;
				t.sourceEndLine=sourceEndLine;
				t.sourceEndLineCol+=sourceEndLineCol+2;
			}
			ASTNode node=parseExpression(tokens,Integer.MAX_VALUE);
			s.nodes.add(node);
			sb=new StringBuilder();
		}
		addStringToTemplate(s,cr,sb,parent);
	}
	private void addStringToTemplate(TemplateStringLiteral s,CharReader cr,StringBuilder sb,Token parent){
		if(sb.isEmpty()) return;
		StringLiteral tem=new StringLiteral();
		String str=sb.toString();
		Token tok=new Token(parent.sourceIndex,parent.sourceStartLine,parent.sourceStartLineCol+cr.getIndex()-str.length()+1,parent.sourceEndLine,
							parent.sourceStartLineCol+cr.getIndex()+1,str,TokenType.StringLiteral);
		tem.setSourceIndex(tok);
		tem.value=tok.string;
		s.nodes.add(tem);
	}
	@Nullable
	private ASTNode createKeywordLiteral(TokenReader tokens,String value){
		if("true".equals(value)||"false".equals(value)){
			BooleanLiteral s=new BooleanLiteral("true".equals(value));
			s.setSourceIndex(tokens);
			tokens.next();
			return s;
		}
		if("null".equals(value)){
			NullValue s=new NullValue();
			s.setSourceIndex(tokens);
			tokens.next();
			return s;
		}
		if("this".equals(value)){
			ThisValue s=new ThisValue();
			s.setSourceIndex(tokens);
			tokens.next();
			return s;
		}
		return null;
	}
	// 函数调用节点（parsePrefix 中标识符后可能跟 '('，需要在中缀循环中处理，
	// 但为了不破坏现有 parseFunctionCall，也可以单独在中缀处理。
	// 建议在 parseExpression 的中缀循环中增加对 '(' 的处理，以支持函数调用。
	// 修改 parseExpression 的 while 循环：在检查后缀之后，先检查是否是函数调用或成员访问。
	// 修改如下（替换原 while 循环的一部分）：
	// 在 while 循环中，在判断 precedence 之前，先检查是否是 '(' 或 '.' 或 '[' 等后缀/中缀。
	// 为了清晰，我们在 parseExpression 循环中加入以下分支：
	/*
		// 函数调用
		if (tokens.is("(")) {
			left = parseCall(tokens, left);
			continue;
		}
		// 成员访问
		if (tokens.is(".")) {
			left = parseMemberAccess(tokens, left);
			continue;
		}
		// 下标访问
		if (tokens.is("[")) {
			left = parseSubscript(tokens, left);
			continue;
		}
	*/
	private ASTNode parseCall(TokenReader tokens,ASTNode callee){
		FunctionCall f=new FunctionCall();
		// 当前 token 是 '('
		ArgumentList args=parseArgumentList(tokens); // parseArgumentList 已实现
		// 创建调用节点
		f.callee=callee;
		f.args=args;
		return f;
	}
	private ASTNode parseMemberAccess(TokenReader tokens,ASTNode left){
		expect(tokens,"."); // 跳过 '.'
		if(!tokens.is(TokenType.ID)) error(tokens,"Expected property name");
		// 可能后面还有函数调用，由上一层循环处理
		MemberAccessExpr i=new MemberAccessExpr();
		i.object=left;
		i.member=new Identifier(tokens);
		tokens.next();
		return i;
	}
	private ASTNode parseSubscript(TokenReader tokens,ASTNode array){
		expect(tokens,"[");
		ASTNode index=parseExpression(tokens,Integer.MAX_VALUE);
		expect(tokens,"]");
		return new SubscriptExpr(array,index);
	}
	/**
	 * 安全访问链（规范「安全访问链」AST 语法糖）——解析期直接生成等价的 null 判断
	 * 三元，不进 IR、不改 lowering：
	 * <ul>
	 *   <li>{@code a?.b} → {@code a == null ? null : a.b}（对象缺省 null）</li>
	 *   <li>{@code a?.[i]} → {@code a == null || i < 0 || i >= a.length ? null : a[i]}
	 *       （数组下标安全访问：空引用 / 越界短路）</li>
	 *   <li>{@code x?.length} 特例 → {@code x == null ? -1 : x.length}（规范：length 返回 -1）</li>
	 * </ul>
	 * 链式 {@code a?.b?.c} 逐段组合：每段只判自己的接收者是否为 null，天然短路；
	 * 值类型成员必须按规范用 fallback（后续语法，本段暂不实现）。
	 * 注意：接收者在条件与取值分支各求值一次，链里不要放有副作用的调用。
	 */
	private ASTNode parseSafeAccess(TokenReader tokens,ASTNode base){
		tokens.next(); // 跳过 '?'
		expect(tokens,"."); // '?.[i]' 是三个 token（? . [）
		if(tokens.is("[")){
			tokens.next();
			ASTNode idx=parseExpression(tokens,Integer.MAX_VALUE);
			expect(tokens,"]");
			MemberAccessExpr lenRead=new MemberAccessExpr();
			lenRead.object=base;
			lenRead.member=new Identifier("length");
			ASTNode cond=new BinaryExpr(
					new BinaryExpr(new BinaryExpr(base,"==",newNullNode(tokens)),"||",new BinaryExpr(idx,"<",new NumberLiteral("0"))),"||",
					new BinaryExpr(idx,">=",lenRead));
			TernaryExpr te=new TernaryExpr(cond,newNullNode(tokens),new SubscriptExpr(base,idx));
			te.safeAccess=true;
			te.safeAccessReceiver=base;
			return te;
		}
		if(!tokens.is(TokenType.ID)) error(tokens,"Expected property name after '?.'");
		Identifier member=new Identifier(tokens.getString());
		tokens.next();
		MemberAccessExpr read=new MemberAccessExpr();
		read.object=base;
		read.member=member;
		// -1 写成一元负号节点：字面量 "-1" 重解析出来是 UnaryExpr("-", 1)，
		// 直接用 NumberLiteral("-1") 会让 toSource/parse 不对称（round-trip 失败）
		ASTNode miss="length".equals(member.value)?newNegOneNode(tokens):newNullNode(tokens);
		TernaryExpr te=new TernaryExpr(new BinaryExpr(base,"==",newNullNode(tokens)),miss,read);
		te.safeAccess=true;
		te.safeAccessReceiver=base;
		return te;
	}
	/**
	 * 编译期常量 -1（一元负号 + 字面量 1，保证 toSource/parse 对称）
	 */
	private ASTNode newNegOneNode(TokenReader tokens){
		NumberLiteral one=new NumberLiteral("1");
		one.setSourceIndex(tokens);
		return new UnaryExpr("-",one,true);
	}
	private NullValue newNullNode(TokenReader tokens){
		NullValue n=new NullValue();
		n.setSourceIndex(tokens);
		return n;
	}
}
