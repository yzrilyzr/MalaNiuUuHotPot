package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.symbol.*;

import java.util.*;

/**
 * 声明了但从未读取的符号。
 * <p>
 * 只在“确实能证明没有读取”时报告：语义 AST 的 Identifier 绑定到 Symbol，
 * 引用集合按 {@link Symbol#declaration} 精确比对；符号缺失时才退回同名匹配。
 * public / export / override / native / 接口方法一律跳过（可能是外部入口）。
 */
public final class UnusedSymbolCheck implements LintCheck{
	@Override
	public String name(){
		return "unused-symbol";
	}
	@Override
	public void run(LintContext ctx){
		Map<ASTNode,Symbol> symbolsByDecl=new IdentityHashMap<>();
		collectSymbols(ctx,symbolsByDecl);
		List<Decl> decls=new ArrayList<>();
		Map<String,Set<String>> fileUses=new HashMap<>();
		Map<String,Set<String>> fileWrites=new HashMap<>();
		Set<ASTNode> readDecls=Collections.newSetFromMap(new IdentityHashMap<>());
		Set<ASTNode> writeDecls=Collections.newSetFromMap(new IdentityHashMap<>());
		Set<String> exported=exportedNames(ctx);
		for(NiuUuASTRoot root: ctx.semanticRoots){
			String file=root.sourceName==null?"":root.sourceName;
			fileUses.put(file,new HashSet<>());
			fileWrites.put(file,new HashSet<>());
			collectDeclarations(ctx,root,symbolsByDecl,decls);
		}
		for(NiuUuASTRoot root: ctx.semanticRoots){
			String file=root.sourceName==null?"":root.sourceName;
			Set<String> uses=fileUses.get(file);
			Set<String> writes=fileWrites.get(file);
			collectUses(ctx,root,readDecls,writeDecls,uses,writes);
		}
		for(Decl d: decls){
			if(d.name==null||d.name.isEmpty()) continue;
			if(LintAstUtil.isSyntheticName(d.name)||LintAstUtil.isOperatorName(d.name)) continue;
			if(d.kind==Kind.IMPORT){
				Set<String> uses=fileUses.get(LintAstUtil.fileOf(d.node));
				if(uses==null||!uses.contains(d.name)){
					ctx.report(d.nameNode,LintRule.UNUSED_SYMBOL,"导入 '"+d.name+"' 从未使用");
				}
				continue;
			}
			if(exported.contains(d.name)) continue;
			if(d.kind==Kind.PARAM){
				if(d.ownerFunction==null) continue;
				if(d.inInterface||d.isNative||d.override) continue;
				if(isEffectivelyPublic(d)) continue;
				// 函数本身都没人调用时，参数问题属于次要噪音
				boolean ownerUsed=d.ownerFunction.name!=null
								  &&(readDecls.contains(d.ownerFunction)
									 ||nameUsed(fileUses,d.ownerFunction.name.value));
				if(!ownerUsed) continue;
			}
			if(d.kind!=Kind.VARIABLE&&d.kind!=Kind.PARAM&&isEffectivelyPublic(d)) continue;
			if(d.kind==Kind.METHOD&&(d.override||d.inInterface||d.isNative)) continue;
			if(d.kind==Kind.FUNCTION&&d.isNative) continue;
			if("main".equals(d.name)||"_module_load_".equals(d.name)) continue;
			if(!shouldReportVisibility(d)) continue;
			boolean hasSymbol=d.symbol!=null&&d.symbol.declaration!=null;
			boolean read=hasSymbol?readDecls.contains(d.symbol.declaration)
					:nameUsed(fileUses,d.name);
			boolean wrote=hasSymbol?writeDecls.contains(d.symbol.declaration)
					:nameUsed(fileWrites,d.name);
			// 鸭子类型 / 未绑定的成员调用只留下同名文本；类型/函数/枚举成员用同名兜底，
			// 避免把 `duck.quack()` 这类成员绑定延迟的调用误报成未使用。
			if(!read&&(d.kind==Kind.TYPE||d.kind==Kind.FUNCTION||d.kind==Kind.METHOD
					   ||d.kind==Kind.ENUM_MEMBER)&&nameUsed(fileUses,d.name)) read=true;
			// 构造 / 函数调用初始化本身有副作用（RAII、构造/析构），即使变量不读也不算浪费
			if(!read&&(d.kind==Kind.VARIABLE||d.kind==Kind.FIELD)&&hasSideEffectInitializer(d.node)){
				read=true;
			}
			if(read) continue;
			String kindName=kindName(d.kind);
			if(wrote&&(d.kind==Kind.VARIABLE||d.kind==Kind.FIELD)){
				ctx.report(d.nameNode,LintRule.UNUSED_SYMBOL,
						   kindName+" '"+d.name+"' 已赋值但从未读取");
			}
			else{
				ctx.report(d.nameNode,LintRule.UNUSED_SYMBOL,
						   kindName+" '"+d.name+"' 声明后从未使用");
			}
		}
	}
	// ============================================================
	// 符号索引
	// ============================================================
	private void collectSymbols(LintContext ctx,Map<ASTNode,Symbol> out){
		if(ctx.symbols!=null){
			for(FunctionSymbol f: ctx.symbols.getAllFunctions()) put(out,f);
			for(VariableSymbol v: ctx.symbols.getAllGlobals()) put(out,v);
			for(ImportSymbol i: ctx.symbols.getAllImports()) put(out,i);
			for(TypeSymbol t: ctx.symbols.getAllTypes()){
				put(out,t);
				for(FieldSymbol f: t.fields.values()) put(out,f);
				for(FieldSymbol f: t.staticFields.values()) put(out,f);
				for(FieldSymbol f: t.staticConsts.values()) put(out,f);
				for(FunctionSymbol f: t.methods.values()) put(out,f);
				for(FunctionSymbol f: t.staticMethods.values()) put(out,f);
			}
		}
		Set<Scope> seen=Collections.newSetFromMap(new IdentityHashMap<>());
		for(NiuUuASTRoot root: ctx.semanticRoots){
			LintAstUtil.walk(root,node->{
				Scope s=node.scope;
				if(s==null||!seen.add(s)) return;
				for(Symbol sym: s.symbols.values()) put(out,sym);
			});
		}
		if(ctx.projectScope!=null){
			for(Scope s: ctx.projectScope.sources.values()){
				for(Symbol sym: s.symbols.values()) put(out,sym);
			}
		}
	}
	private static Set<String> exportedNames(LintContext ctx){
		Set<String> out=new HashSet<>();
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(node instanceof ExportStatement e){
					for(Identifier id: e.exports){
						if(id.value!=null) out.add(id.value);
					}
				}
			});
		}
		return out;
	}
	// ============================================================
	// 声明
	// ============================================================
	private void collectDeclarations(LintContext ctx,NiuUuASTRoot root,
									 Map<ASTNode,Symbol> symbolsByDecl,List<Decl> out){
		LintAstUtil.walk(root,node->{
			if(node instanceof ValueDeclStatement stmt){
				boolean field=stmt.parent instanceof ClassDecl||stmt.parent instanceof StructDecl;
				boolean local=!field&&!(stmt.parent instanceof NiuUuASTRoot);
				for(ValueDeclarator d: stmt.values){
					if(d.name==null) continue;
					Decl info=new Decl(d,d.name,d.name.value,field?Kind.FIELD:(Kind.VARIABLE));
					info.local=local;
					info.isConst=stmt.isConst||ASTUtil.hasModifier(stmt.modifiers,"const");
					info.publicMod=ASTUtil.hasModifier(stmt.modifiers,"public");
					info.privateMod=ASTUtil.hasModifier(stmt.modifiers,"private");
					fillOwner(info,node);
					if(field) info.symbol=findFieldSymbol(ctx,node,d.name.value);
					if(info.symbol==null&&d.scope!=null){
						Symbol s=d.scope.resolveLocal(d.name.value);
						if(s!=null) info.symbol=s;
					}
					if(info.symbol==null) info.symbol=symbolsByDecl.get(d);
					out.add(info);
				}
			}
			else if(node instanceof FunctionDecl fn){
				if(fn.name==null) return;
				Decl info=new Decl(fn,fn.name,fn.name.value,
								   fn.parent instanceof NiuUuASTRoot?Kind.FUNCTION:Kind.METHOD);
				info.publicMod=ASTUtil.hasModifier(fn.modifiers,"public");
				info.privateMod=ASTUtil.hasModifier(fn.modifiers,"private");
				info.override=ASTUtil.hasModifier(fn.modifiers,"override");
				info.isNative=ASTUtil.hasModifier(fn.modifiers,"native");
				fillOwner(info,node);
				info.symbol=symbolsByDecl.get(fn);
				out.add(info);
				// 参数
				if(fn.arguments!=null){
					for(Parameter p: fn.arguments.params){
						if(p.name==null) continue;
						Decl pd=new Decl(p,p.name,p.name.value,Kind.PARAM);
						pd.ownerFunction=fn;
						pd.inInterface=info.inInterface;
						pd.inStruct=info.inStruct;
						pd.inClass=info.inClass;
						pd.ownerPublic=info.ownerPublic;
						pd.publicMod=info.publicMod;
						pd.override=info.override;
						pd.isNative=info.isNative;
						if(p.scope!=null) pd.symbol=p.scope.resolveLocal(p.name.value);
						if(pd.symbol==null) pd.symbol=symbolsByDecl.get(p);
						out.add(pd);
					}
				}
			}
			else if(node instanceof ClassDecl c){
				addType(out,c,c.name==null?null:c.name.name,c.name==null?null:c.name.name.value,
						c.isPublic!=null,c,symbolsByDecl);
			}
			else if(node instanceof StructDecl s){
				addType(out,s,s.name==null?null:s.name.name,s.name==null?null:s.name.name.value,
						s.isPublic!=null,s,symbolsByDecl);
			}
			else if(node instanceof InterfaceDecl i){
				addType(out,i,i.name==null?null:i.name.name,i.name==null?null:i.name.name.value,
						i.isPublic!=null,i,symbolsByDecl);
			}
			else if(node instanceof EnumDecl e){
				if(e.name!=null){
					Decl info=new Decl(e,e.name,e.name.value,Kind.TYPE);
					info.publicMod=e.isPublic!=null;
					info.symbol=symbolsByDecl.get(e);
					out.add(info);
				}
				for(ASTNode m: e.enums){
					String mn=EnumDecl.getEnumMemberName(m);
					ASTNode nameNode=m instanceof BinaryExpr b?b.left:m;
					Decl info=new Decl(m,nameNode,mn,Kind.ENUM_MEMBER);
					info.publicMod=e.isPublic!=null;
					info.ownerPublic=e.isPublic!=null;
					info.inInterface=false;
					// enum 成员的 FieldSymbol.declaration 指向合成值表达式，不是成员声明节点；
					// 必须按类型名 + 成员名从 TypeSymbol 取正式符号。
					if(e.name!=null){
						TypeSymbol t=ctx.findType(e.name.value);
						if(t!=null) info.symbol=t.staticFields.get(mn);
					}
					if(info.symbol==null) info.symbol=symbolsByDecl.get(m);
					out.add(info);
				}
			}
			else if(node instanceof TypeAlias a){
				if(a.source==null||a.source.name==null) return;
				Decl info=new Decl(a,a.source.name,a.source.name.value,Kind.TYPE);
				info.publicMod=a.isPublic!=null;
				info.symbol=symbolsByDecl.get(a);
				out.add(info);
			}
			else if(node instanceof ImportStatement imp){
				for(ImportIdentifier ii: imp.imports){
					if(imp.isStar()) continue;
					String name=ii.asName!=null?ii.asName.value:(ii.fromName==null?null:ii.fromName.value);
					if(name==null) continue;
					ASTNode nameNode=ii.asName!=null?ii.asName:ii.fromName;
					Decl info=new Decl(ii,nameNode,name,Kind.IMPORT);
					info.symbol=symbolsByDecl.get(ii);
					out.add(info);
				}
			}
		});
	}
	// ============================================================
	// 使用
	// ============================================================
	private void collectUses(LintContext ctx,NiuUuASTRoot root,Set<ASTNode> readDecls,
							 Set<ASTNode> writeDecls,Set<String> uses,Set<String> writes){
		LintAstUtil.walk(root,node->{
			if(!(node instanceof Identifier id)||id.value==null) return;
			if(isDeclarationIdentifier(id)) return;
			if(isImportIdentifier(id)) return;
			boolean member=id.parent instanceof MemberAccessExpr ma&&ma.member==id;
			Symbol sym=resolveUseSymbol(ctx,id,member);
			ASTNode decl=sym==null?null:sym.declaration;
			boolean pureWrite=isPureWriteTarget(id);
			if(pureWrite){
				writes.add(id.value);
				if(decl!=null) writeDecls.add(decl);
			}
			else{
				uses.add(id.value);
				if(decl!=null) readDecls.add(decl);
			}
			// 成员调用的“方法名”本身是读取
			if(member&&!pureWrite){
				uses.add(id.value);
				if(decl!=null) readDecls.add(decl);
			}
		});
	}
	private static boolean isEffectivelyPublic(Decl d){
		if(d.publicMod) return true;
		if(d.inInterface) return true;
		return d.inStruct&&!d.privateMod;
	}
	private static boolean nameUsed(Map<String,Set<String>> fileUses,String name){
		if(name==null) return false;
		for(Set<String> s: fileUses.values()){
			if(s.contains(name)) return true;
		}
		return false;
	}
	private static boolean shouldReportVisibility(Decl d){
		// 类成员默认 private；struct/interface 默认 public
		if(d.kind==Kind.VARIABLE&&d.local) return true;
		if(d.kind==Kind.PARAM) return true;
		if(d.kind==Kind.TYPE) return true;
		if(d.inInterface) return false;
		if(d.inClass) return true;
		if(d.inStruct) return d.privateMod||!d.ownerPublic;
		return true;
	}
	private static boolean hasSideEffectInitializer(ASTNode node){
		if(!(node instanceof ValueDeclarator d)||d.initializer==null) return false;
		return d.initializer instanceof NewExpr||d.initializer instanceof FunctionCall;
	}
	private static String kindName(Kind k){
		return switch(k){
			case VARIABLE -> "变量";
			case FIELD -> "字段";
			case FUNCTION -> "函数";
			case METHOD -> "方法";
			case TYPE -> "类型";
			case PARAM -> "参数";
			case ENUM_MEMBER -> "枚举成员";
			case IMPORT -> "导入";
		};
	}
	private static void put(Map<ASTNode,Symbol> out,Symbol sym){
		if(sym!=null&&sym.declaration!=null) out.putIfAbsent(sym.declaration,sym);
	}
	private void fillOwner(Decl info,ASTNode node){
		// 从声明节点的父节点开始：FunctionDecl / Parameter 自身会立刻命中边界判断
		for(ASTNode n=node==null?null:node.parent;n!=null;n=n.parent){
			if(n instanceof InterfaceDecl){
				info.inInterface=true;
				info.ownerPublic=((InterfaceDecl)n).isPublic!=null;
				return;
			}
			if(n instanceof StructDecl s){
				info.inStruct=true;
				info.ownerPublic=s.isPublic!=null;
				return;
			}
			if(n instanceof ClassDecl c){
				info.inClass=true;
				info.ownerPublic=c.isPublic!=null;
				return;
			}
			if(n instanceof FunctionDecl||n instanceof ConstructorFuncDecl
			   ||n instanceof DestructorFuncDecl||n instanceof LambdaExpr) return;
		}
	}
	private static Symbol findFieldSymbol(LintContext ctx,ASTNode fieldNode,String name){
		String owner=null;
		for(ASTNode n=fieldNode.parent;n!=null;n=n.parent){
			if(n instanceof ClassDecl c&&c.name!=null) owner=c.name.name.value;
			else if(n instanceof StructDecl s&&s.name!=null) owner=s.name.name.value;
			if(owner!=null) break;
		}
		if(owner==null) return null;
		TypeSymbol t=ctx.findType(owner);
		if(t==null) return null;
		FieldSymbol f=t.fields.get(name);
		if(f==null) f=t.staticFields.get(name);
		if(f==null) f=t.staticConsts.get(name);
		return f;
	}
	private void addType(List<Decl> out,ASTNode node,ASTNode nameNode,String name,boolean isPublic,
						 ASTNode decl,Map<ASTNode,Symbol> symbolsByDecl){
		if(name==null) return;
		Decl info=new Decl(node,nameNode,name,Kind.TYPE);
		info.publicMod=isPublic;
		info.symbol=symbolsByDecl.get(decl);
		out.add(info);
	}
	/**
	 * 声明名本身不参与“读取/写入”统计。
	 */
	private static boolean isDeclarationIdentifier(Identifier id){
		ASTNode p=id.parent;
		if(p instanceof ValueDeclarator d&&d.name==id) return true;
		if(p instanceof Parameter pr&&pr.name==id) return true;
		if(p instanceof FunctionDecl f&&f.name==id) return true;
		if(p instanceof ConstructorFuncDecl c&&c.name==id) return true;
		if(p instanceof DestructorFuncDecl d&&d.name==id) return true;
		if(p instanceof TypeAlias a&&a.source!=null&&a.source.name==id) return true;
		if(p instanceof EnumDecl e&&e.name==id) return true;
		if(p instanceof MatchCase m&&m.binding==id) return true;
		if(p instanceof TypeInfo t&&t.name==id){
			ASTNode tp=t.parent;
			if(tp instanceof ClassDecl c&&c.name==t) return true;
			if(tp instanceof StructDecl s&&s.name==t) return true;
			if(tp instanceof InterfaceDecl i&&i.name==t) return true;
			if(tp instanceof FunctionDecl f&&f.returnType==t) return false;
		}
		return p instanceof EnumDecl e&&e.enums.contains(id);
	}
	private static boolean isImportIdentifier(Identifier id){
		return id.parent instanceof ImportIdentifier ii&&(ii.fromName==id||ii.asName==id);
	}
	/**
	 * 成员访问在 S2 里可能因为鸭子类型 / 枚举常量 / 延迟绑定没有 resolvedSymbol；
	 * 这里按接收者类型查一次字段/方法符号，保证未使用分析用同一份 FieldSymbol。
	 */
	private static Symbol resolveUseSymbol(LintContext ctx,Identifier id,boolean member){
		Symbol sym=member?maSymbol(id):ctx.resolveSymbol(id);
		if(sym!=null||!member) return sym;
		if(!(id.parent instanceof MemberAccessExpr ma)) return null;
		TypeSymbol t=null;
		if(ma.object instanceof Identifier owner) t=ctx.findType(owner.value);
		if(t==null){
			String ot=ctx.typeOf(ma.object);
			if(ot!=null) t=ctx.findType(ot);
		}
		if(t==null) return null;
		FieldSymbol f=t.fields.get(id.value);
		if(f==null) f=t.staticFields.get(id.value);
		if(f==null) f=t.staticConsts.get(id.value);
		if(f!=null) return f;
		FunctionSymbol fn=t.methods.get(id.value);
		if(fn==null) fn=t.staticMethods.get(id.value);
		return fn;
	}
	private static boolean isPureWriteTarget(Identifier id){
		ASTNode p=id.parent;
		if(p instanceof BinaryExpr b&&b.left==id&&"=".equals(b.op)) return true;
		if(p instanceof MemberAccessExpr ma&&ma.member==id){
			ASTNode pp=ma.parent;
			return pp instanceof BinaryExpr b&&b.left==ma&&"=".equals(b.op);
		}
		return false;
	}
	private static Symbol maSymbol(Identifier id){
		if(id.resolvedSymbol!=null) return id.resolvedSymbol;
		if(id.parent instanceof MemberAccessExpr ma) return ma.member==id?ma.member.resolvedSymbol:null;
		return null;
	}
	private enum Kind{
		VARIABLE,
		FIELD,
		FUNCTION,
		METHOD,
		TYPE,
		PARAM,
		ENUM_MEMBER,
		IMPORT
	}
	private static final class Decl{
		final ASTNode node;
		final ASTNode nameNode;
		final String name;
		final Kind kind;
		Symbol symbol;
		FunctionDecl ownerFunction;
		boolean inInterface;
		boolean inStruct;
		boolean inClass;
		boolean ownerPublic;
		boolean publicMod;
		boolean privateMod;
		boolean override;
		boolean isNative;
		boolean isConst;
		boolean local;
		Decl(ASTNode node,ASTNode nameNode,String name,Kind kind){
			this.node=node;
			this.nameNode=nameNode;
			this.name=name;
			this.kind=kind;
		}
	}
}
