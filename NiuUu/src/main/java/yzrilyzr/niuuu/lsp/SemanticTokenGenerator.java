package yzrilyzr.niuuu.lsp;
import yzrilyzr.ast.Token;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Pair;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.lsp.NiuUuLSPProjectInfo.typeNameOfDecl;
import static yzrilyzr.niuuu.lsp.SemanticTokenType.*;

public class SemanticTokenGenerator{
	private final SemanticTokenManager tokenManager=new SemanticTokenManager();
	private Scope scope;
	/**
	 * 新增：本文件的符号表，用于把 Identifier 解析成正确的 token 类型
	 */
	private NiuUuSymbolTable symbolTable;
	/**
	 * 本次生成里已跳过的语义错误数（只打印前几条，避免刷屏）
	 */
	private int recoverableErrors;
	public SemanticTokenGenerator(){
	}
	private static FieldSymbol findField(TypeSymbol type,String name){
		if(type==null) return null;
		FieldSymbol f=type.fields.get(name);
		if(f!=null) return f;
		f=type.staticFields.get(name);
		if(f!=null) return f;
		return type.staticConsts.get(name);
	}
	/**
	 * 沿作用域链找当前所在的 class/struct/interface/enum 声明。
	 */
	private static ASTNode enclosingTypeDecl(ASTNode node){
		for(Scope s=node!=null?node.scope:null;s!=null;s=s.getParent()){
			ASTNode n=s.scopeNode;
			if(n instanceof ClassDecl||n instanceof StructDecl||n instanceof InterfaceDecl||n instanceof EnumDecl){
				return n;
			}
		}
		return null;
	}
	private static boolean isCallTarget(MemberAccessExpr ma){
		ASTNode p=ma.parent;
		return p instanceof FunctionCall fc&&fc.callee==ma;
	}
	/**
	 * 函数声明是否位于 class/struct/interface 内（成员方法）。
	 */
	private static boolean isMemberDecl(ASTNode decl){
		for(ASTNode p=decl!=null?decl.parent:null;p!=null;p=p.parent){
			if(p instanceof ClassDecl||p instanceof StructDecl||p instanceof InterfaceDecl) return true;
			if(p instanceof FunctionDecl||p instanceof ConstructorFuncDecl||p instanceof DestructorFuncDecl) break;
		}
		return false;
	}
	private static FunctionSymbol methodInDecl(ASTNode typeDecl,String name,String typeName){
		java.util.List<FunctionDecl> methods=null;
		if(typeDecl instanceof ClassDecl cd) methods=cd.methods;
		else if(typeDecl instanceof StructDecl sd) methods=sd.methods;
		else if(typeDecl instanceof InterfaceDecl itf) methods=itf.methods;
		if(methods==null) return null;
		for(FunctionDecl m: methods){
			if(m.name!=null&&name.equals(m.name.value)){
				FunctionSymbol fn=new FunctionSymbol(name,m);
				fn.originalName=name;
				fn.ownerType=typeName;
				fn.isStatic=m.isStatic();
				return fn;
			}
		}
		return null;
	}
	/**
	 * 生成语义高亮。
	 * <p>只要 AST 语法解析成功，单个节点的语义信息缺失/异常不能导致整个文件高亮退出：
	 * 这里按节点兜底，保留已经生成的高亮。
	 */
	public List<Integer> generate(NiuUuASTRoot root,Scope scope,NiuUuSymbolTable symbolTable){
		tokenManager.clear();
		this.scope=scope;
		this.symbolTable=symbolTable;
		this.recoverableErrors=0;
		try{
			addComment(root);
			List<ASTNode> sortedNodes=new ArrayList<>(root.nodes);
			for(ASTNode node: sortedNodes){
				visitNode(node);
			}
		}catch(RuntimeException e){
			// 兜底：即使某个遍历阶段整体失败，也返回已经收集到的 token
			logRecoverable("generate",e);
		}
		return tokenManager.generate();
	}
	private void logRecoverable(String where,RuntimeException e){
		if(recoverableErrors++<5){
			System.err.println("[LSP] 语义高亮跳过 "+where+": "+e);
		}
	}
	/**
	 * 从节点的 resolvedSymbol / resolvedType 推断 token 类型。
	 * <p>
	 * 优先级：
	 * 1. Identifier.resolvedSymbol（S1/S2 已经绑好）
	 * 2. MemberAccessExpr.member.resolvedSymbol
	 * 3. 兜底：走作用域链
	 * 4. 最后兜底：TYPE
	 */
	private Pair<SemanticTokenType,Integer> resolveTokenType(ASTNode node){
		if(node==null) return new Pair<>(TYPE,SemanticTokenModifier.NONE);
		if(node.getType()==ASTType.IDENTIFIER){
			Identifier name=(Identifier)node;
			if("null".equals(name.value)){
				return new Pair<>(KEYWORD,SemanticTokenModifier.KEYWORD_BUILTIN_TYPES);
			}
			if("auto".equals(name.value)){
				return new Pair<>(KEYWORD,SemanticTokenModifier.KEYWORD_BUILTIN_TYPES);
			}
		}
		Symbol sym=null;
		TypeInfo typeInfo=null;
		if(node instanceof Identifier){
			Identifier id=(Identifier)node;
			sym=id.resolvedSymbol;
			typeInfo=id.resolvedType;
		}
		else if(node instanceof TypeInfo){
			TypeInfo t=(TypeInfo)node;
			if(t.name!=null){
				sym=t.name.resolvedSymbol;
				typeInfo=t.name.resolvedType;
			}
		}
		// 1. 用 resolvedSymbol
		if(sym!=null){
			return tokenTypeOfSymbol(sym);
		}
		// 2. 兜底：从 resolvedType 看
		if(typeInfo!=null&&typeInfo.name!=null&&symbolTable!=null){
			String base=stripGenerics(typeInfo.name.value);
			TypeSymbol ts=symbolTable.getType(base);
			if(ts!=null) return new Pair<>(tokenTypeOfTypeSymbol(ts),SemanticTokenModifier.NONE);
			// 内置类型
			if("void".equals(base)||"int32".equals(base)||"int64".equals(base)||"float32".equals(base)||"float64".equals(base)||"bool".equals(
					base)||"int8".equals(base)||"int16".equals(base)||"uint8".equals(base)||"uint16".equals(base)||"uint32".equals(
					base)||"uint64".equals(base)){
				return new Pair<>(TYPE,SemanticTokenModifier.NONE);
			}
		}
		// 3. 兜底：作用域链
		if(node instanceof Identifier&&scope!=null){
			Identifier id=(Identifier)node;
			Symbol fromScope=scope.resolve(id.value);
			if(fromScope!=null) return tokenTypeOfSymbol(fromScope);
		}
		return new Pair<>(TYPE,SemanticTokenModifier.NONE);
	}
	/**
	 * Symbol → SemanticTokenType
	 */
	private Pair<SemanticTokenType,Integer> tokenTypeOfSymbol(Symbol sym){
		if(sym==null) return new Pair<>(TYPE,SemanticTokenModifier.NONE);
		if(sym instanceof TypeSymbol){
			return new Pair<>(tokenTypeOfTypeSymbol((TypeSymbol)sym),SemanticTokenModifier.NONE);
		}
		if(sym instanceof FunctionSymbol){
			return new Pair<>(FUNCTION,SemanticTokenModifier.NONE);
		}
		if(sym instanceof ParamSymbol){
			return new Pair<>(VARIABLE,SemanticTokenModifier.PARAMETER);
		}
		if(sym instanceof FieldSymbol){
			if(((FieldSymbol)sym).isStatic){
				return new Pair<>(VARIABLE,SemanticTokenModifier.STATIC);
			}
			return new Pair<>(VARIABLE,SemanticTokenModifier.MEMBER);
		}
		if(sym instanceof VariableSymbol){
			return new Pair<>(VARIABLE,SemanticTokenModifier.NONE);
		}
		if(sym instanceof ImportSymbol){
			return new Pair<>(MODULE,SemanticTokenModifier.NONE);
		}
		return new Pair<>(TYPE,SemanticTokenModifier.NONE);
	}
	/**
	 * TypeSymbol → CLASS / STRUCT / INTERFACE / TYPE
	 */
	private SemanticTokenType tokenTypeOfTypeSymbol(TypeSymbol ts){
		if(ts==null) return TYPE;
		if(ts.isInterface) return INTERFACE;
		if(ts.isStruct) return STRUCT;
		if(ts.isEnum) return ENUM;
		ASTNode decl=ts.declaration;
		if(decl instanceof ClassDecl) return CLASS;
		if(decl instanceof StructDecl) return STRUCT;
		if(decl instanceof InterfaceDecl) return INTERFACE;
		return TYPE;
	}
	/**
	 * Symbol → SemanticTokenModifier（DEFINITION / STATIC / READONLY ...）
	 */
	private int modifierOfSymbol(Symbol sym){
		if(sym==null) return SemanticTokenModifier.NONE;
		if(sym instanceof FunctionSymbol){
			FunctionSymbol fn=(FunctionSymbol)sym;
			int m=SemanticTokenModifier.NONE;
			if(fn.isStatic) m|=SemanticTokenModifier.STATIC;
			// 类/结构体/接口内的方法（含未写 this 的成员调用）不是全局函数
			if(fn.ownerType!=null||isMemberDecl(fn.declaration)) m|=SemanticTokenModifier.MEMBER;
			return m;
		}
		if(sym instanceof FieldSymbol){
			FieldSymbol f=(FieldSymbol)sym;
			if(f.isStatic) return SemanticTokenModifier.STATIC;
		}
		if(sym instanceof VariableSymbol){
			VariableSymbol v=(VariableSymbol)sym;
			if(v.isConst) return SemanticTokenModifier.CONSTANT;
		}
		return SemanticTokenModifier.NONE;
	}
	/**
	 * `this.xxx` / `this.xxx()` 指向的字段或方法。
	 */
	private Symbol resolveThisMember(MemberAccessExpr ma){
		if(ma==null||ma.member==null||ma.member.value==null) return null;
		ASTNode typeDecl=enclosingTypeDecl(ma);
		String typeName=typeNameOfDecl(typeDecl);
		TypeSymbol type=null;
		if(typeName!=null){
			type=symbolTable!=null?symbolTable.getType(typeName):null;
			if(type==null&&scope!=null&&scope.resolve(typeName) instanceof TypeSymbol ts) type=ts;
		}
		boolean call=isCallTarget(ma);
		String name=ma.member.value;
		if(call){
			FunctionSymbol fn=findMethod(type,name,new java.util.HashSet<>());
			if(fn==null) fn=methodInDecl(typeDecl,name,typeName);
			if(fn!=null) return fn;
			// 函数指针字段调用
			return findField(type,name);
		}
		else{
			FieldSymbol f=findField(type,name);
			if(f!=null) return f;
			// `this.xxx` 也可能是方法引用
			FunctionSymbol fn=findMethod(type,name,new java.util.HashSet<>());
			if(fn==null) fn=methodInDecl(typeDecl,name,typeName);
			return fn;
		}
	}
	private void addTokenForSymbol(Identifier node,Symbol sym){
		if(node==null||sym==null) return;
		Pair<SemanticTokenType,Integer> t=tokenTypeOfSymbol(sym);
		int m=modifierOfSymbol(sym)|t.second;
		addToken(node,t.first,m);
	}
	/**
	 * 未写 `this.` 的成员方法调用：沿作用域链找所在类型，再查它的方法。
	 */
	private FunctionSymbol resolveEnclosingMethod(Identifier id){
		if(id==null||id.value==null||id.scope==null) return null;
		for(Scope s=id.scope;s!=null;s=s.getParent()){
			ASTNode n=s.scopeNode;
			String typeName=null;
			if(n instanceof ClassDecl cd) typeName=cd.name.name.value;
			else if(n instanceof StructDecl sd) typeName=sd.name.name.value;
			else if(n instanceof InterfaceDecl itf) typeName=itf.name.name.value;
			else if(n instanceof EnumDecl ed) typeName=ed.name.value;
			if(typeName==null) continue;
			TypeSymbol type=symbolTable!=null?symbolTable.getType(typeName):null;
			if(type==null&&scope!=null&&scope.resolve(typeName) instanceof TypeSymbol ts) type=ts;
			FunctionSymbol fn=findMethod(type,id.value,new java.util.HashSet<>());
			if(fn!=null) return fn;
			// 符号表不可用/半成品时，直接从所在类型声明的 AST 上找方法
			FunctionSymbol fromDecl=methodInDecl(n,id.value,typeName);
			if(fromDecl!=null) return fromDecl;
		}
		return null;
	}
	private FunctionSymbol findMethod(TypeSymbol type,String name,java.util.Set<String> visited){
		if(type==null||name==null||!visited.add(type.name)) return null;
		for(FunctionSymbol m: type.methods.values()){
			if(name.equals(m.originalName)) return m;
		}
		for(FunctionSymbol m: type.staticMethods.values()){
			if(name.equals(m.originalName)) return m;
		}
		for(String ifaceName: type.interfaces){
			TypeSymbol iface=symbolTable!=null?symbolTable.getType(stripGenerics(ifaceName)):null;
			if(iface!=null){
				FunctionSymbol m=findMethod(iface,name,visited);
				if(m!=null) return m;
			}
		}
		return null;
	}
	/**
	 * visitIdentifier —— 用符号表
	 */
	private void visitIdentifier(Identifier node){
		Pair<SemanticTokenType,Integer> t=resolveTokenType(node);
		int m=modifierOfSymbol(node.resolvedSymbol);
		addToken(node,t.first,m|t.second);
	}
	/**
	 * visitMemberAccessExpr —— 用 accessKind + resolvedSymbol
	 */
	private void visitMemberAccessExpr(MemberAccessExpr node,SemanticTokenType fallbackType){
		if(node.object!=null) visitNode(node.object);
		// `this.xxx` / `this.xxx()`：直接按当前类型的字段/方法着色，
		// 不依赖 S2 是否已经填好 accessKind。
		if(node.object instanceof ThisValue&&node.member!=null){
			Symbol member=resolveThisMember(node);
			if(member!=null){
				addTokenForSymbol(node.member,member);
				return;
			}
		}
		if(node.member!=null){
			SemanticTokenType t;
			int m=SemanticTokenModifier.NONE;
			// 优先用 accessKind
			if(node.accessKind!=null){
				switch(node.accessKind){
					case INSTANCE_FIELD -> {
						FieldSymbol fs=node.member.resolvedSymbol instanceof FieldSymbol f?f:null;
						if(fs==null){
							Pair<SemanticTokenType,Integer> t1=resolveTokenType(node.member);
							t=t1.first;
							m=modifierOfSymbol(node.member.resolvedSymbol)|t1.second;
						}
						else{
							t=VARIABLE;
							m|=SemanticTokenModifier.MEMBER;
							if(fs.isStatic) m|=SemanticTokenModifier.STATIC;
							if(fs.isConst) m|=SemanticTokenModifier.CONSTANT;
						}
					}
					case STATIC_FIELD -> {
						FieldSymbol fs=node.member.resolvedSymbol instanceof FieldSymbol f?f:null;
						if(fs==null){
							Pair<SemanticTokenType,Integer> t1=resolveTokenType(node.member);
							t=t1.first;
							m=modifierOfSymbol(node.member.resolvedSymbol)|t1.second;
						}
						else{
							t=VARIABLE;
							m|=SemanticTokenModifier.MEMBER;
							m|=SemanticTokenModifier.STATIC;
							if(fs.isConst) m|=SemanticTokenModifier.CONSTANT;
						}
					}
					case INSTANCE_METHOD -> {
						t=FUNCTION;
						m|=SemanticTokenModifier.MEMBER;
					}
					case STATIC_METHOD -> {
						t=FUNCTION;
						m|=SemanticTokenModifier.MEMBER;
						m|=SemanticTokenModifier.STATIC;
					}
					default -> {
						// UNKNOWN → 用 resolvedSymbol 兜底
						Pair<SemanticTokenType,Integer> t1=resolveTokenType(node.member);
						t=t1.first;
						m=modifierOfSymbol(node.member.resolvedSymbol)|t1.second;
					}
				}
			}
			else{
				Pair<SemanticTokenType,Integer> t1=resolveTokenType(node.member);
				t=t1.first;
				m=modifierOfSymbol(node.member.resolvedSymbol)|t1.second;
			}
			addToken(node.member,t,m);
		}
	}
	/**
	 * visitFunctionCall —— 用 callee.resolvedSymbol 判函数/方法
	 */
	private void visitFunctionCall(FunctionCall node){
		if(node.callee instanceof Identifier){
			Identifier id=(Identifier)node.callee;
			// 类/接口内未写 this 的成员方法调用优先按“成员方法”着色，
			// 不能被同名全局函数或未解析 Identifier 误判成全局函数。
			FunctionSymbol fn=resolveEnclosingMethod(id);
			if(fn==null&&id.resolvedSymbol instanceof FunctionSymbol f) fn=f;
			addToken(id,FUNCTION,modifierOfSymbol(fn));
		}
		else if(node.callee instanceof MemberAccessExpr){
			visitMemberAccessExpr((MemberAccessExpr)node.callee,FUNCTION);
		}
		else if(node.callee instanceof TypeInfo ti){
			visitTypeInfo(ti);
		}
		// 泛型实参 `<AA>`：FunctionCall 不在普通 visit 链里，必须显式访问
		for(TypeInfo t: node.templateTypeName) visitTypeInfo(t);
		if(node.args!=null){
			visitArgumentList(node.args);
		}
	}
	/**
	 * visitTypeInfo —— 用 resolvedSymbol 决定 CLASS / STRUCT / INTERFACE
	 */
	private void visitTypeInfo(TypeInfo type){
		visitTypeInfo(type,null);
	}
	private void visitTypeInfo(TypeInfo type,SemanticTokenType overrideType){
		if(type.funcType!=null){
			visitFuncType(type.funcType);
			return;
		}
		if(!type.modifiers.isEmpty()){
			for(ASTNode n: type.modifiers){
				if(n.getType()==ASTType.ASYNC_MODIFIER) visitAsyncModifier((AsyncModifier)n);
				else addToken(n,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
			}
		}
		if(type.name!=null){
			Pair<SemanticTokenType,Integer> t=resolveTokenType(type.name);
			// overrideType 只在解析不出来时作为兜底
			if(t.first==TYPE&&overrideType!=null){
				t.first=overrideType;
			}
			addToken(type.name,t.first,t.second);
		}
		for(TypeInfo generic: type.templateTypeName){
			visitTypeInfo(generic);
		}
		if(type.constraintGroups!=null){
			for(ArrayList<TypeInfo> l1: type.constraintGroups){
				if(l1==null) continue;
				for(TypeInfo l2: l1){
					if(l2==null) continue;
					visitTypeInfo(l2);
				}
			}
		}
	}
	private void visitFuncType(FunctionPointerType funcType){
		for(TypeInfo t: funcType.paramTypes){
			visitTypeInfo(t);
		}
		visitTypeInfo(funcType.returnType);
	}
	/**
	 * visitNode 分发
	 */
	private void visitNode(ASTNode node){
		if(node==null) return;
		try{
			visitNodeUnsafe(node);
		}catch(RuntimeException e){
			// 单节点语义信息缺失（例如 accessKind 与 resolvedSymbol 不一致）：
			// 跳过该节点，父节点/后续节点继续生成高亮。
			logRecoverable(node.getType().name(),e);
		}
	}
	private void visitNodeUnsafe(ASTNode node){
		addComment(node);
		switch(node.getType()){
			case TYPE_ALIAS -> visitTypeAlias((TypeAlias)node);
			case FUNC_DECL -> visitFunctionDecl((FunctionDecl)node,SemanticTokenModifier.NONE);
			case FUNC_CALL -> visitFunctionCall((FunctionCall)node);
			case VAR_DECL -> visitValueDeclaration((ValueDeclStatement)node,SemanticTokenModifier.NONE);
			case VAR_STMT -> visitValueDeclaration((ValueDeclStatement)node,SemanticTokenModifier.NONE);
			case STRUCT_DECL -> visitStructDecl((StructDecl)node);
			case ENUM_DECL -> visitEnumDecl((EnumDecl)node);
			case CLASS_DECL -> visitClassDecl((ClassDecl)node);
			case INTERFACE_DECL -> visitInterfaceDecl((InterfaceDecl)node);
			case LITERAL_REGEXP -> visitRegularExpression((RegularExpressionLiteral)node);
			case ANNOTATION -> visitAnnotation((AnnotationNode)node);
			case IF_STMT -> visitIfStatement((IfStatement)node);
			case WHILE_STMT -> visitWhileStatement((WhileStatement)node);
			case FOR_STMT -> visitForStatement((ForStatement)node);
			case FOR_EACH_STMT -> visitForEachStatement((ForEachStatement)node);
			case TRY_STMT -> visitTryStatement((TryStatement)node);
			case CATCH_CAUSE -> visitCatchCause((CatchCause)node);
			case BREAK_STMT -> visitBreakStatement((BreakStatement)node);
			case CONTINUE_STMT -> visitContinueStatement((ContinueStatement)node);
			case GOTO_STMT -> visitGoToStatement((GoToStatement)node);
			case IMPORT -> visitImportStatement((ImportStatement)node);
			case EXPORT -> visitExportStatement((ExportStatement)node);
			case LAMBDA_EXPR -> visitLambdaExpr((LambdaExpr)node);
			case STATIC_CAST -> visitStaticCast((StaticCast)node);
			case BLOCK -> visitCodeBlock((CodeBlock)node);
			case PARAM_LIST -> visitParameterList((ParameterList)node);
			case PARAMETER -> visitParameter((Parameter)node);
			case TYPE_INFO -> visitTypeInfo((TypeInfo)node);
			case IDENTIFIER -> visitIdentifier((Identifier)node);
			case LITERAL_NUMBER -> visitNumberLiteral((NumberLiteral)node);
			case LITERAL_TEMPLATE_STRING -> visitTemplateStringLiteral((TemplateStringLiteral)node);
			case LITERAL_STRING -> visitStringLiteral((StringLiteral)node);
			case LITERAL_CHAR -> visitCharLiteral((CharLiteral)node);
			case LITERAL_BOOL -> visitBooleanLiteral((BooleanLiteral)node);
			case LITERAL_ARRAY -> visitArrayLiteral((ArrayLiteral)node);
			case LITERAL_JSON -> visitJsonLiteral((JSONLiteral)node);
			case VALUE_NULL -> visitNullValue((NullValue)node);
			case VALUE_THIS -> visitThisValue((ThisValue)node);
			case EXPR_UNARY -> visitUnaryExpr((UnaryExpr)node);
			case EXPR_BINARY -> visitBinaryExpr((BinaryExpr)node);
			case EXPR_TERNARY -> visitTernaryExpr((TernaryExpr)node);
			case EXPR_NEW -> visitNewExpr((NewExpr)node);
			case RETURN_STMT -> visitReturnStatement((ReturnStatement)node);
			case DELETE_STMT -> visitDeleteStatement((DeleteStatement)node);
			case THROW_STMT -> visitThrowStatement((ThrowStatement)node);
			case MEMBER_ACCESS -> visitMemberAccessExpr((MemberAccessExpr)node,VARIABLE);
			case SUBSCRIPT_EXPR -> visitSubscriptExpr((SubscriptExpr)node);
			case ARG_LIST -> visitArgumentList((ArgumentList)node);
			case INITIALIZER_ENTRY -> visitInitializerEntry((InitializerEntry)node);
			case ASYNC_MODIFIER -> visitAsyncModifier((AsyncModifier)node);
			case MODIFIER -> visitModifier((Modifier)node);
			case IMPORT_ID -> visitImportIdentifier((ImportIdentifier)node);
			case ROOT -> visitRoot((NiuUuASTRoot)node);
		}
	}
	private void visitStaticCast(StaticCast node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		visitTypeInfo(node.type);
		visitNode(node.expr);
	}
	private void visitRegularExpression(RegularExpressionLiteral node){
		addToken(node,REGEXP,SemanticTokenModifier.NONE);
		if(node.flags!=null){
			addToken(node.flags,REGEXP,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
	}
	private void visitThrowStatement(ThrowStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.expr!=null) visitNode(node.expr);
	}
	private void visitTypeAlias(TypeAlias node){
		if(node.isPublic!=null){
			addToken(node.isPublic,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.source!=null) visitTypeInfo(node.source,null);
		if(node.target!=null) visitTypeInfo(node.target,null);
	}
	/**
	 * 其余 visit 方法（与旧版相同，只列出用到的）
	 */
	private void visitImportIdentifier(ImportIdentifier node){
		if(node.asName!=null){
			addToken(node,VARIABLE,SemanticTokenModifier.CONSTANT);
		}
	}
	/**
	 * 把带定界符的多行 token（块注释、多行字符串等）拆成逐行 LSP token。
	 * 前提：tok.string 是定界符之间的内容（不含定界符）；
	 * sourceStartLineCol 指向起始定界符的第一个字符；
	 * sourceEndLineCol 指向结束定界符之后。
	 */
	private void addDelimitedMultiLineToken(Token tok,int delimLen,SemanticTokenType type,int modifier){
		if(tok==null) return;
		int typeIdx=type.getIndex();
		// 单行：整体一个 token
		if(tok.sourceStartLine==tok.sourceEndLine){
			tokenManager.add(tok.sourceStartLine,tok.sourceStartLineCol,tok.sourceEndLineCol-tok.sourceStartLineCol,typeIdx,modifier);
			return;
		}
		String[] ls=tok.string.split("\n",-1);
		// 第一行：定界符 + 内容
		tokenManager.add(tok.sourceStartLine,tok.sourceStartLineCol,delimLen+ls[0].length(),typeIdx,modifier);
		// 中间行：整行内容
		for(int i=1;i<ls.length-1;i++){
			int len=ls[i].length();
			if(len>0){
				tokenManager.add(tok.sourceStartLine+i,0,len,typeIdx,modifier);
			}
		}
		// 最后一行：内容 + 定界符
		tokenManager.add(tok.sourceEndLine,0,ls[ls.length-1].length()+delimLen,typeIdx,modifier);
	}
	private void addComment(ASTNode node){
		for(Trivia t: node.comments){
			Token tok=t.srcToken;
			if(tok==null) continue;
			if(t instanceof BlockComment){
				addDelimitedMultiLineToken(t.srcToken,2,COMMENT,0);
			}
			else{
				addDelimitedMultiLineToken(t.srcToken,0,COMMENT,0); // 行注释 delimLen=0
			}
		}
	}
	private void visitClassDecl(ClassDecl node){
		if(node.isPublic!=null){
			addToken(node.isPublic,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.name!=null) visitTypeInfo(node.name,CLASS);
		for(TypeInfo t: node.implementsList) visitTypeInfo(t,CLASS);
		for(ValueDeclStatement f: node.fields){
			visitValueDeclaration(f,SemanticTokenModifier.MEMBER);
		}
		for(FunctionDecl m: node.methods) visitFunctionDecl(m,SemanticTokenModifier.MEMBER);
		for(ConstructorFuncDecl c: node.constructors) visitConstructorFuncDecl(c,CLASS);
		if(node.destructor!=null) visitDestructorFuncDecl(node.destructor);
	}
	private void visitDestructorFuncDecl(DestructorFuncDecl destructor){
		if(destructor.isPublic!=null) visitModifier(destructor.isPublic);
		if(destructor.name!=null){
			addToken(destructor.name,CLASS,SemanticTokenModifier.DEFINITION);
		}
		if(destructor.code!=null) visitCodeBlock(destructor.code);
	}
	private void visitInterfaceDecl(InterfaceDecl node){
		if(node.isPublic!=null){
			addToken(node.isPublic,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.name!=null) visitTypeInfo(node.name,INTERFACE);
		for(ValueDeclStatement f: node.staticConstList){
			visitValueDeclaration(f,SemanticTokenModifier.MEMBER);
		}
		for(TypeInfo t: node.extendsList) visitTypeInfo(t,INTERFACE);
		for(FunctionDecl m: node.methods) visitFunctionDecl(m,SemanticTokenModifier.MEMBER);
	}
	private void visitForStatement(ForStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.initializer!=null) visitNode(node.initializer);
		if(node.condition!=null) visitNode(node.condition);
		if(node.increment!=null) visitNode(node.increment);
		if(node.body!=null) visitNode(node.body);
	}
	private void visitForEachStatement(ForEachStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.varDecl!=null) visitNode(node.varDecl);
		addToken(node.token_in,KEYWORD,SemanticTokenModifier.NONE);
		if(node.iterableTarget!=null) visitNode(node.iterableTarget);
		if(node.body!=null) visitNode(node.body);
	}
	private void visitReturnStatement(ReturnStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.expr!=null) visitNode(node.expr);
	}
	private void visitBreakStatement(BreakStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.label!=null){
			addToken(node.label,LABEL,SemanticTokenModifier.NONE);
		}
	}
	private void visitContinueStatement(ContinueStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.label!=null){
			addToken(node.label,LABEL,SemanticTokenModifier.NONE);
		}
	}
	private void visitGoToStatement(GoToStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.label!=null){
			addToken(node.label,LABEL,SemanticTokenModifier.NONE);
		}
	}
	private void visitDeleteStatement(DeleteStatement node){
		if(node.isArray){
			addToken(node,0,node.srcToken.string.length()+2,KEYWORD,SemanticTokenModifier.NONE);
		}
		else{
			addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		}
		if(node.expr!=null) visitNode(node.expr);
	}
	private void visitTernaryExpr(TernaryExpr node){
		addToken(node,OPERATOR,SemanticTokenModifier.NONE);
		if(node.condition!=null) visitNode(node.condition);
		if(node.trueExpr!=null) visitNode(node.trueExpr);
		if(node.falseExpr!=null) visitNode(node.falseExpr);
	}
	private void visitNewExpr(NewExpr node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.type!=null) visitNode(node.type);
		if(node.args!=null) visitNode(node.args);
	}
	private void visitArrayLiteral(ArrayLiteral node){
		if(node.array!=null) for(ASTNode e: node.array){if(e!=null) visitNode(e);}
	}
	private void visitJsonLiteral(JSONLiteral node){
		if(node.map.isEmpty()) return;
		for(Map.Entry<Identifier,ASTNode> e: node.map.entrySet()){
			Identifier key=e.getKey();
			if(JSONLiteral.isValidID(key.value)){
				addToken(key,STRING,SemanticTokenModifier.NONE);
			}
			else{
				addToken(key,0,key.value.length()+2,STRING,SemanticTokenModifier.NONE);
			}
			visitNode(e.getValue());
		}
	}
	private void visitCharLiteral(CharLiteral node){
		addToken(node,STRING,SemanticTokenModifier.NONE);
	}
	private void visitSubscriptExpr(SubscriptExpr node){
		if(node.array!=null) visitNode(node.array);
		if(node.index!=null) visitNode(node.index);
	}
	private void visitParameter(Parameter node){
		if(node.name!=null) addToken(node.name,VARIABLE,SemanticTokenModifier.PARAMETER);
		if(node.type!=null) visitTypeInfo(node.type);
		if(node.defVal!=null) visitNode(node.defVal);
	}
	private void visitInitializerEntry(InitializerEntry node){
		if(node.name!=null) addToken(node.name,VARIABLE,SemanticTokenModifier.MEMBER);
		if(node.expr!=null) visitNode(node.expr);
	}
	private void visitAsyncModifier(AsyncModifier node){
		addToken(node,KEYWORD,SemanticTokenModifier.ASYNC);
		if(node.poolName!=null) addToken(node.poolName,STRING,SemanticTokenModifier.ASYNC);
	}
	private void visitModifier(Modifier node){
		if(node.name!=null) addToken(node,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
	}
	private void visitRoot(NiuUuASTRoot root){
		for(ASTNode c: root.nodes) visitNode(c);
	}
	private void visitCatchCause(CatchCause node){
		if(node.args!=null) visitParameterList(node.args);
		if(node.block!=null) visitCodeBlock(node.block);
	}
	private void visitFunctionDecl(FunctionDecl node,int mod){
		if(!node.modifiers.isEmpty()){
			for(ASTNode n: node.modifiers){
				if(n.getType()==ASTType.ASYNC_MODIFIER) visitAsyncModifier((AsyncModifier)n);
				else addToken(n,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
			}
		}
		if(!node.templateTypeName.isEmpty()){
			for(TypeInfo n: node.templateTypeName){
				visitTypeInfo(n);
			}
		}
		// native fn → 用 MODIFICATION；普通 fn → DEFINITION
		if(node.isNative()) mod|=SemanticTokenModifier.DECLARATION;
		if(node.isStatic()) mod|=SemanticTokenModifier.STATIC;
		addToken(node,KEYWORD,mod);
		if(node.name!=null) addToken(node.name,FUNCTION,mod);
		if(node.returnType!=null) visitTypeInfo(node.returnType);
		if(node.arguments!=null) visitParameterList(node.arguments);
		if(node.code!=null) visitCodeBlock(node.code);
	}
	private void visitConstructorFuncDecl(ConstructorFuncDecl node,SemanticTokenType type){
		if(node.name!=null) addToken(node.name,type,SemanticTokenModifier.NONE);
		for(InitializerEntry ie: node.initializers){
			visitInitializerEntry(ie);
		}
		if(node.arguments!=null) visitParameterList(node.arguments);
		if(node.code!=null) visitCodeBlock(node.code);
		if(node.isPublicOrPrivate!=null) visitModifier(node.isPublicOrPrivate);
	}
	private void visitValueDeclaration(ValueDeclStatement node,int mod){
		if(!node.modifiers.isEmpty()){
			for(Modifier n: node.modifiers){
				visitModifier(n);
			}
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		for(ValueDeclarator d: node.values){
			if(d.name!=null){
				if(node.isConst) mod|=SemanticTokenModifier.CONSTANT;
				if(node.isStatic()) mod|=SemanticTokenModifier.STATIC;
				addToken(d.name,VARIABLE,mod);
			}
			if(d.type!=null) visitTypeInfo(d.type);
			if(d.initializer!=null) visitNode(d.initializer);
		}
	}
	private void visitStructDecl(StructDecl node){
		if(node.isPublic!=null){
			addToken(node.isPublic,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.name!=null) addToken(node.name,STRUCT,SemanticTokenModifier.NONE);
		for(ASTNode f: node.fields){
			if(f.getType()==ASTType.TYPE_INFO) visitTypeInfo((TypeInfo)f);
			else if(f.getType()==ASTType.VAR_STMT) visitValueDeclaration((ValueDeclStatement)f,SemanticTokenModifier.MEMBER);
		}
		for(ConstructorFuncDecl c: node.constructors) visitConstructorFuncDecl(c,STRUCT);
		for(FunctionDecl m: node.methods) visitFunctionDecl(m,SemanticTokenModifier.MEMBER);
		if(node.destructor!=null) visitDestructorFuncDecl(node.destructor);
	}
	private void visitEnumDecl(EnumDecl node){
		if(node.isPublic!=null){
			addToken(node.isPublic,KEYWORD,SemanticTokenModifier.KEYWORD_MODIFIER);
		}
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.name!=null){
			addToken(node.name,ENUM,SemanticTokenModifier.NONE);
		}
		if(node.type!=null){
			visitTypeInfo(node.type);
		}
		for(ASTNode f: node.enums){
			if(f.getType()==ASTType.IDENTIFIER){
				addToken(f,VARIABLE,SemanticTokenModifier.MEMBER|SemanticTokenModifier.STATIC|SemanticTokenModifier.CONSTANT);
			}
			else if(f.getType()==ASTType.EXPR_BINARY){
				BinaryExpr b=(BinaryExpr)f;
				addToken(b.left,VARIABLE,SemanticTokenModifier.MEMBER|SemanticTokenModifier.STATIC|SemanticTokenModifier.CONSTANT);
				addToken(b,OPERATOR,SemanticTokenModifier.NONE);
				visitNode(b.right);
			}
		}
	}
	private void visitAnnotation(AnnotationNode node){
		addToken(node,ANNOTATION,SemanticTokenModifier.NONE);
		if(node.name!=null){
			addToken(node.name,ANNOTATION,SemanticTokenModifier.NONE);
		}
	}
	private void visitIfStatement(IfStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.condition!=null) visitNode(node.condition);
		if(node.thenPart!=null) visitNode(node.thenPart);
		if(node.elsePart!=null){
			addToken(node.token_else,KEYWORD,SemanticTokenModifier.NONE);
			visitNode(node.elsePart);
		}
	}
	private void visitWhileStatement(WhileStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.condition!=null) visitNode(node.condition);
		if(node.body!=null) visitNode(node.body);
	}
	private void visitTryStatement(TryStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.tryBlock!=null) visitCodeBlock(node.tryBlock);
		for(CatchCause cc: node.catchCauses){
			addToken(cc,KEYWORD,SemanticTokenModifier.NONE);
			if(cc.args!=null) visitParameterList(cc.args);
			if(cc.block!=null) visitCodeBlock(cc.block);
		}
		if(node.finallyBlock!=null){
			addToken(node.finallyBlock,KEYWORD,SemanticTokenModifier.NONE);
			visitCodeBlock(node.finallyBlock);
		}
	}
	private void visitImportStatement(ImportStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		if(node.moduleName!=null){
			addToken(node.moduleName,MODULE,SemanticTokenModifier.NONE);
			addToken(node.moduleName,-5,4,KEYWORD,SemanticTokenModifier.NONE);
		}
		for(ImportIdentifier imp: node.imports) visitNode(imp);
	}
	private void visitExportStatement(ExportStatement node){
		addToken(node,KEYWORD,SemanticTokenModifier.NONE);
		for(Identifier e: node.exports) visitNode(e);
	}
	private void visitLambdaExpr(LambdaExpr node){
		addToken(node,FUNCTION,SemanticTokenModifier.NONE);
		if(node.captures!=null){
			for(ASTNode n: node.captures){
				visitNode(n);
			}
		}
		if(node.parameterList!=null) visitParameterList(node.parameterList);
		if(node.body!=null) visitNode(node.body);
	}
	private void visitParameterList(ParameterList node){
		for(Parameter p: node.params){
			if(p.name!=null) addToken(p.name,VARIABLE,SemanticTokenModifier.PARAMETER);
			if(p.type!=null) visitTypeInfo(p.type);
			if(p.defVal!=null) visitNode(p.defVal);
			for(Modifier m: p.modifiers){
				visitModifier(m);
			}
		}
	}
	private void visitNumberLiteral(NumberLiteral node){
		addToken(node,NUMBER,SemanticTokenModifier.NONE);
	}
	private void visitTemplateStringLiteral(TemplateStringLiteral node){
		Token parent=node.srcToken;
		if(parent!=null){
			//两个引号
			tokenManager.add(parent.sourceStartLine,parent.sourceStartLineCol,1,STRING.getIndex(),0);
			tokenManager.add(parent.sourceEndLine,parent.sourceEndLineCol-1,1,STRING.getIndex(),0);
		}
		for(ASTNode n: node.nodes){
			visitNode(n);
		}
	}
	private void visitStringLiteral(StringLiteral node){
		if(!node.isMultiLine){
			addToken(node,STRING,SemanticTokenModifier.NONE);
			return;
		}
		addDelimitedMultiLineToken(node.srcToken,3,STRING,SemanticTokenModifier.NONE);
	}
	private void visitBooleanLiteral(BooleanLiteral node){
		addToken(node,KEYWORD,SemanticTokenModifier.KEYWORD_BUILTIN_TYPES);
	}
	private void visitNullValue(NullValue node){
		addToken(node,KEYWORD,SemanticTokenModifier.KEYWORD_BUILTIN_TYPES);
	}
	private void visitThisValue(ThisValue node){
		addToken(node,KEYWORD,SemanticTokenModifier.KEYWORD_BUILTIN_TYPES);
	}
	private void visitBinaryExpr(BinaryExpr node){
		addToken(node,OPERATOR,SemanticTokenModifier.NONE);
		if(node.left!=null) visitNode(node.left);
		if(node.right!=null) visitNode(node.right);
	}
	private void visitUnaryExpr(UnaryExpr node){
		addToken(node,OPERATOR,SemanticTokenModifier.NONE);
		if(node.operand!=null) visitNode(node.operand);
	}
	private void visitCodeBlock(CodeBlock node){
		if(!node.modifiers.isEmpty()){
			for(Modifier n: node.modifiers){
				visitModifier(n);
			}
		}
		for(ASTNode child: node.nodes) visitNode(child);
	}
	private void visitArgumentList(ArgumentList node){
		for(ASTNode arg: node.args){
			if(arg!=null) visitNode(arg);
		}
	}
	/**
	 * addToken 系列（保留原样）
	 */
	private void addToken(ASTNode node,SemanticTokenType tokenType,int modifier){
		if(node==null) return;
		addToken(node.srcToken,0,-1,tokenType,modifier);
	}
	private void addToken(ASTNode node,int startOffset,int newLength,SemanticTokenType tokenType,int modifier){
		if(node==null) return;
		addToken(node.srcToken,startOffset,newLength,tokenType,modifier);
	}
	private void addToken(Token tok,SemanticTokenType tokenType,int modifier){
		addToken(tok,0,-1,tokenType,modifier);
	}
	private void addToken(Token tok,int startOffset,int newLength,SemanticTokenType tokenType,int modifier){
		if(tok==null) return;
		int len;
		if(newLength!=-1){
			len=newLength;
		}
		else if(tok.sourceStartLine==tok.sourceEndLine){
			len=tok.sourceEndLineCol-tok.sourceStartLineCol;
		}
		else{
			len=tok.string.length();
		}
		tokenManager.add(tok.sourceStartLine,tok.sourceStartLineCol+startOffset,len,tokenType.getIndex(),modifier);
	}
	private void addToken(Identifier identifier,SemanticTokenType tokenType,int modifier){
		if(identifier==null) return;
		Token tok=identifier.srcToken;
		if(tok==null) return;
		tokenManager.add(tok.sourceStartLine,tok.sourceStartLineCol,tok.string.length(),tokenType.getIndex(),modifier);
	}
}