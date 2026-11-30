package yzrilyzr.niuuu.lsp;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.DependenceModuleInfo;
import yzrilyzr.niuuu.project.MalaProjectInfo;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.ScopeBuilder;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS1;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS2;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Util;

import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;

import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.util.Util.UTF8;

public class NiuUuLSPProjectInfo{
	public final Map<String,String> documentContents=new HashMap<>();
	/**
	 * fileName → AST
	 */
	public final Map<String,NiuUuASTRoot> fileAsts=new HashMap<>();
	/**
	 * fileName → SourceScope
	 */
	public final Map<String,SourceScope> fileScopes=new HashMap<>();
	/**
	 * fileName → symbolTable
	 */
	public final Map<String,NiuUuSymbolTable> fileSymbolTables=new HashMap<>();
	public final Map<String,List<Integer>> semanticData=new HashMap<>();
	/**
	 * 依赖图（拓扑序：依赖在前、主项目最后），元素为项目绝对目录。
	 */
	public final List<String> projectQueue=new ArrayList<>();
	/**
	 * 项目绝对目录 → mala.json 解析结果（依赖/自动导入信息）。
	 */
	public final Map<String,MalaProjectInfo> projectInfos=new HashMap<>();
	/**
	 * 声明节点 → S1 的正式 TypeSymbol。
	 * <p>ScopeBuilder / ProjectScope 里也可能有一份只有名字的 TypeSymbol，成员访问解析
	 * 必须用正式符号；这里缓存避免每次成员跳转都全量扫描。
	 */
	private final Map<ASTNode,TypeSymbol> canonicalTypeCache=new IdentityHashMap<>();
	public MalaProjectInfo projectModule;
	/**
	 * 主项目根目录（mala.json 所在目录）绝对路径。
	 */
	public String projectRootDir;
	/**
	 * 项目级作用域：跨文件查找入口（LSP 专用子类，本模块优先）。
	 */
	public ProjectScope projectScope;
	StdTranslateDict dict;
	/**
	 * 从声明节点里取类型名。
	 */
	public static String typeNameOfDecl(ASTNode decl){
		if(decl instanceof ClassDecl) return ((ClassDecl)decl).name.name.value;
		if(decl instanceof StructDecl) return ((StructDecl)decl).name.name.value;
		if(decl instanceof InterfaceDecl) return ((InterfaceDecl)decl).name.name.value;
		if(decl instanceof EnumDecl) return ((EnumDecl)decl).name.value;
		return null;
	}
	/**
	 * Identifier 是否是枚举成员**声明名**：`A;` 或 `C = 123;` 里的 `A` / `C`。
	 * 值表达式里的 `A`（`B = A + 1`）不算。
	 */
	private static EnumDecl enumMemberOwner(Identifier id){
		ASTNode p=id.parent;
		if(p instanceof EnumDecl e&&e.enums.contains(id)) return e;
		if(p instanceof BinaryExpr be&&be.left==id&&be.parent instanceof EnumDecl e
		   &&e.enums.contains(be)){
			return e;
		}
		return null;
	}
	/**
	 * TypeInfo → 完整类型名（含模板实参 / 数组 / 指针 / 引用）。
	 * `T[]` 会得到 `T[]`，再由 {@link #findTypeByName} 归一成 `Array`。
	 */
	public static String typeNameOfTypeInfo(TypeInfo t){
		if(t==null||t.name==null||t.name.value==null) return null;
		if(t.funcType!=null) return null;
		StringBuilder sb=new StringBuilder(t.name.value);
		if(t.templateTypeName!=null&&!t.templateTypeName.isEmpty()){
			sb.append('<');
			for(int i=0;i<t.templateTypeName.size();i++){
				if(i>0) sb.append(',');
				sb.append(typeNameOfTypeInfo(t.templateTypeName.get(i)));
			}
			sb.append('>');
		}
		if(t.isArr) sb.append("[]");
		int depth=t.ptrDepth>0?t.ptrDepth:(t.isRawPtr?1:0);
		for(int i=0;i<depth;i++) sb.append('*');
		if(t.isRefer) sb.append('&');
		return sb.toString();
	}
	/**
	 * 从 scope 拿文件名
	 */
	public static String fileNameOf(Scope scope){
		Scope s=scope;
		while(s!=null){
			if(s instanceof SourceScope) return ((SourceScope)s).srcPath;
			s=s.getParent();
		}
		return null;
	}
	/**
	 * 新建项目信息并预加载整个依赖图的源码（主项目 + 全部依赖模块）。
	 */
	public static NiuUuLSPProjectInfo create(String rootDir){
		NiuUuLSPProjectInfo p=new NiuUuLSPProjectInfo();
		p.loadProjectGraph(rootDir);
		return p;
	}
	/**
	 * mala.json 里的依赖路径 → 项目绝对目录；不是本地 file 依赖 / 不存在返回 null。
	 */
	public static String resolveDependencyPath(String parentProjectPath,DependenceModuleInfo dep){
		if(dep==null) return null;
		if(dep.type!=null&&!dep.type.equals("file")) return null;
		if(dep.path==null) return null;
		String p=dep.path;
		if(p.startsWith("file://")) p=p.substring(7);
		File f=new File(p);
		if(!f.isAbsolute()){
			f=new File(new File(parentProjectPath).getParentFile(),p);
		}
		String abs=f.getAbsolutePath();
		return new File(abs).isDirectory()?abs:null;
	}
	/**
	 * 加载依赖图 + 预加载所有源码文件。
	 * <p>
	 * 两遍：先给所有文件建作用域（S0），再逐文件跑 S1/S2 —— 这样每个文件的
	 * 跨文件绑定都能看到全部源码，不依赖分析顺序。预加载失败的文件跳过
	 * （只影响该文件的索引，不中断整个项目）。
	 */
	public void loadProjectGraph(String rootProjectPath){
		projectRootDir=new File(rootProjectPath).getAbsolutePath();
		projectModule=new MalaProjectInfo(projectRootDir);
		this.dict=projectModule.stdDict;
		projectInfos.put(projectRootDir,projectModule);
		projectScope=new LSPProjectScope(projectRootDir);
		try{
			buildDependencyQueue(projectRootDir);
		}catch(Exception e){
			System.err.println("[LSP] 依赖图解析失败，仅加载主项目: "+e.getMessage());
			projectQueue.clear();
			projectQueue.add(projectRootDir);
		}
		// ---------- 收集 + 解析全部源码 ----------
		List<SourceFile> sources=collectSourceFiles();
		List<Loaded> loaded=new ArrayList<>();
		for(SourceFile sf: sources){
			try{
				String str=UTF8(Util.read(sf.file));
				if(Util.isNull(str)) continue;
				NiuUuASTRoot root=new yzrilyzr.niuuu.parser.NiuUuASTParser(str).parse();
				String key=fileKeyFor(sf.file);
				documentContents.put(key,str);
				loaded.add(new Loaded(key,root,sf.projectDir));
			}catch(Exception e){
				System.err.println("[LSP] 预加载跳过 "+sf.file+": "+e.getMessage());
			}
		}
		// ---------- 第 1 遍：S0 作用域 ----------
		for(Loaded ld: loaded){
			registerFile(ld.fileName,ld.root,ld.projectDir);
		}
		// ---------- 第 2 遍：S1 名字解析 + S2 类型检查 ----------
		for(Loaded ld: loaded){
			try{
				runS1S2(ld.fileName,ld.root);
			}catch(Exception e){
				System.err.println("[LSP] 语义分析跳过 "+ld.fileName+": "+e.getMessage());
			}
		}
		// 词典随 NiuUuSymbolTable / ScopeBuilder 显式传递，无需 ThreadLocal。
		System.out.println("[LSP] 项目 "+projectModule.name+" 预加载完成: 源码 "+loaded.size()
						   +" 个, 依赖队列 "+projectQueue);
	}
	// ============================================================
	// 依赖图（与 MalaProjectCompiler 一致：DFS 后序，依赖先、主项目最后）
	// ============================================================
	private void buildDependencyQueue(String root){
		Set<String> visiting=new HashSet<>();
		Set<String> done=new HashSet<>();
		collectDeps(root,visiting,done);
	}
	private void collectDeps(String path,Set<String> visiting,Set<String> done){
		if(done.contains(path)) return;
		if(visiting.contains(path)) return;   // 循环依赖：跳过，不中断 LSP
		visiting.add(path);
		MalaProjectInfo info=projectInfos.get(path);
		if(info==null){
			info=new MalaProjectInfo(path);
			projectInfos.put(path,info);
		}
		for(DependenceModuleInfo dep: info.dependencies){
			String depPath=resolveDependencyPath(path,dep);
			if(depPath==null) continue;
			collectDeps(depPath,visiting,done);
		}
		visiting.remove(path);
		done.add(path);
		projectQueue.add(path);
	}
	private List<SourceFile> collectSourceFiles(){
		List<SourceFile> out=new ArrayList<>();
		for(String dir: projectQueue){
			try{
				File base;
				if(normalizeDrive(new File(dir).getAbsolutePath()).equals(normalizeDrive(projectRootDir))){
					// 主项目：整个项目根目录
					base=new File(dir);
				}
				else{
					// 依赖：只编译 src/
					MalaProjectInfo info=new MalaProjectInfo(dir);
					base=new File(info.srcPath);
				}
				List<File> files=new ArrayList<>();
				collectFilesRecursive(files,base);
				for(File f: files) out.add(new SourceFile(f,dir));
			}catch(Exception e){
				System.err.println("[LSP] 收集源码跳过项目 "+dir+": "+e.getMessage());
			}
		}
		out.sort(Comparator.comparing(a->a.file.getAbsolutePath()));
		return out;
	}
	private void collectFilesRecursive(List<File> out,File dir){
		if(dir==null||!dir.isDirectory()) return;
		if(dir.getName().equalsIgnoreCase("out")) return;
		File[] fs=dir.listFiles();
		if(fs==null) return;
		for(File f: fs){
			if(f.isDirectory()){
				collectFilesRecursive(out,f);
			}
			else if(f.isFile()&&f.getName().endsWith(".mala")){
				out.add(f);
			}
		}
	}
	/**
	 * 对一个文件跑语义分析：
	 * S0  ScopeBuilder 建作用域树，注册到 projectScope
	 * S1  收集声明 + 绑定 Identifier.resolvedType
	 * S2  类型检查 + auto 推导（可选，LSP 需要它以显示 hover 类型）
	 *
	 * @param projectDir 文件所属项目根目录（依赖文件传依赖项目目录）
	 */
	public void analyzeFile(String fileName,NiuUuASTRoot root,String projectDir){
		if(root==null||fileName==null) return;
		registerFile(fileName,root,projectDir);
		try{
			runS1S2(fileName,root);
		}catch(Exception e){
			// 语义错误留给诊断；这里不中断（部分绑定仍可用于跳转）
			System.err.println("[LSP] 语义分析异常 "+fileName+": "+e.getMessage());
		}
	}
	/**
	 * S0：只建作用域 + 注册，不跑 S1/S2（预加载第 1 遍用）。
	 */
	public void registerFile(String fileName,NiuUuASTRoot root,String projectDir){
		if(root==null||fileName==null) return;
		StdTranslateDict dict=stdDictOfProject(projectDir);
		canonicalTypeCache.clear();
		fileAsts.put(fileName,root);
		root.sourceName=fileName;
		// ---------- S0: 作用域构建 ----------
		SourceScope fileScope=ScopeBuilder.buildScopes(dict,root,projectScope);
		fileScope.srcPath=fileName;
		if(projectScope instanceof LSPProjectScope lsp){
			lsp.setSourceProject(fileName,projectDir);
		}
		fileScopes.put(fileName,fileScope);
	}
	/**
	 * S1 + S2（预加载第 2 遍 / didOpen / didChange 用）。
	 */
	public void runS1S2(String fileName,NiuUuASTRoot root){
		if(root==null||fileName==null) return;
		StdTranslateDict dict=stdDictOf(fileName);
		// ---------- 建本模块符号表（S1 需要通过它翻译 std 语法糖目标） ----------
		NiuUuSymbolTable symbolTable=new NiuUuSymbolTable(fileName,projectScope,dict);
		fileSymbolTables.put(fileName,symbolTable);
		// ---------- S1: 名字解析 ----------
		ArrayList<NiuUuASTRoot> roots=new ArrayList<>();
		roots.add(root);
		new NiuUuSemanticAnalyzerS1(roots,symbolTable,null).analyze();
		// ---------- S2: 类型检查（auto 推导） ----------
		new NiuUuSemanticAnalyzerS2(roots,symbolTable).analyze();
	}
	private StdTranslateDict stdDictOfProject(String dir){
		if(dir!=null){
			MalaProjectInfo info=projectInfos.get(dir);
			if(info!=null&&info.stdDict!=null) return info.stdDict;
		}
		return projectModule!=null?projectModule.stdDict:null;
	}
	/**
	 * 按文件所属项目取 stdTranslate 词典（显式传给 ScopeBuilder / 符号表 / CodeUtil）。
	 */
	private StdTranslateDict stdDictOf(String fileName){
		String dir=null;
		if(projectScope instanceof LSPProjectScope lsp) dir=lsp.sourceDirs.get(fileName);
		return stdDictOfProject(dir);
	}
	public void updateDocumentContent(String fileName,String content){
		documentContents.put(fileName,content);
	}
	public String getDocumentContent(String uri){
		return documentContents.get(uri);
	}
	public SourceScope getFileScope(String fileName){
		return (projectScope!=null)?projectScope.sources.get(fileName):null;
	}
	/**
	 * 从节点解析它的声明节点
	 */
	public ASTNode resolveDeclaration(ASTNode node){
		if(node==null) return null;
		// ---------- Identifier ----------
		if(node instanceof Identifier){
			Identifier id=(Identifier)node;
			// 0) 成员访问 `obj.member` 的 member：S2 没绑定时按接收者类型重新解析，
			//    绝不能再掉到"按 member 名字查顶层符号"（会被同名函数/类型截走）。
			if(id.parent instanceof MemberAccessExpr ma&&ma.member==id){
				Symbol member=NiuUuMemberResolver.resolve(dict,this,ma);
				if(member!=null&&member.declaration!=null) return member.declaration;
				return resolveDeclaration(ma.object);
			}
			// 0.1) 光标停在**方法声明的名字**上：方法名 Identifier 不一定被 S1 绑定到
			//    TypeSymbol.methods 里的正式符号（ScopeBuilder 只登记了顶层函数），
			//    这里直接回落到所在的声明节点，保证 Declaration/Definition 可用。
			if(id.parent instanceof FunctionDecl fd&&fd.name==id) return fd;
			if(id.parent instanceof ConstructorFuncDecl c&&c.name==id) return c;
			if(id.parent instanceof DestructorFuncDecl d&&d.name==id) return d;
			// 枚举成员声明名（`A;` / `C = 123;`）：S1 没把它登记进作用域，
			// 但 Identifier 自己就是定义位置。
			if(enumMemberOwner(id)!=null) return id;
			// 1) 先用 resolvedSymbol.declaration
			Symbol sym=id.resolvedSymbol;
			if(sym!=null&&sym.declaration!=null){
				return sym.declaration;
			}
			// 2) 兜底：走作用域链查找
			Scope scope=id.scope;
			if(scope!=null){
				Symbol resolved=scope.resolve(id.value);
				if(resolved!=null&&resolved.declaration!=null){
					return resolved.declaration;
				}
			}
			// 3) 兜底：查本模块 symbolTable
			if(symbolTableFor(fileNameOf(id.scope))!=null){
				Symbol global=symbolTableFor(fileNameOf(id.scope)).lookup(id.value);
				if(global!=null&&global.declaration!=null){
					return global.declaration;
				}
			}
			// 4) 兜底：跨文件（同项目 public + 依赖模块导出，LSPProjectScope 负责优先级）
			if(projectScope!=null){
				Symbol cross=projectScope.findPublicSymbol(id.value);
				if(cross!=null&&cross.declaration!=null){
					return cross.declaration;
				}
			}
			return null;
		}
		// ---------- MemberAccess ----------
		// 注意：光标在 `a.x` 上时，findNodeInSource 可能返回的是 MemberAccessExpr
		// 也可能返回里面的 Identifier("x")。两种都处理。
		if(node instanceof MemberAccessExpr){
			MemberAccessExpr ma=(MemberAccessExpr)node;
			// 优先解析 member，因为用户想跳的大概率是 x 的定义。
			// S2 没绑定（或只给了无 declaration 的摘要符号）时由 member resolver 兜底。
			Symbol sym=NiuUuMemberResolver.resolve(dict,this,ma);
			if(sym!=null&&sym.declaration!=null){
				return sym.declaration;
			}
			// 用户可能想跳 object 的定义（比如 a 的声明）
			if(ma.object instanceof Identifier){
				return resolveDeclaration(ma.object);
			}
			return null;
		}
		// ---------- TypeInfo ----------
		if(node instanceof TypeInfo){
			TypeInfo t=(TypeInfo)node;
			if(t.name==null) return null;
			String typeName=typeNameOfTypeInfo(t);
			TypeSymbol ts=findTypeByName(typeName,node);
			return ts!=null?ts.declaration:null;
		}
		// ---------- FunctionCall ----------
		if(node instanceof FunctionCall){
			FunctionCall fc=(FunctionCall)node;
			return resolveDeclaration(fc.callee);
		}
		// ---------- 其他：直接返回自己 ----------
		// 比如光标停在 ClassDecl / FuncDecl / ValueDeclarator 上，definition 应该返回自己
		if(node instanceof ClassDecl||node instanceof StructDecl||node instanceof InterfaceDecl
		   ||node instanceof EnumDecl||node instanceof FunctionDecl||node instanceof ValueDeclarator
		   ||node instanceof Parameter){
			return node;
		}
		return null;
	}
	/**
	 * 按声明节点反查 S1 的正式 FunctionSymbol（ScopeBuilder 的临时符号 originalName/returnType 不全）。
	 */
	public FunctionSymbol findFunctionByDeclaration(ASTNode decl){
		if(decl==null) return null;
		for(NiuUuSymbolTable st: fileSymbolTables.values()){
			for(FunctionSymbol f: st.getAllFunctions()){
				if(f.declaration==decl) return f;
			}
		}
		return null;
	}
	/**
	 * 按名字查类型（不依赖 context，用于全局查找）。
	 */
	public TypeSymbol symbolTableGetTypeByName(String typeName,ASTNode context){
		return symbolTableGetType(typeName,context);
	}
	/**
	 * 按类型名在 LSP 已加载的全部源码里找类型（处理非 public 类型 / 依赖源码）。
	 * <p>
	 * 先走符号表（带 context 文件可见性），失败再扫描 {@link #allTypes()}；
	 * 扫描时优先返回与 context 同源文件的类型。
	 */
	public TypeSymbol findTypeByName(String typeName,ASTNode context){
		if(typeName==null) return null;
		TypeSymbol t=findTypeByNameOnce(typeName,context);
		// typealias 透明展开：`typealias VectorF = Vector<float>` 的成员访问要落到 Vector
		for(int depth=0;t!=null&&t.aliasTarget!=null&&depth<8;depth++){
			TypeSymbol next=findTypeByNameOnce(t.aliasTarget,context);
			if(next==null||next==t) break;
			t=next;
		}
		return t;
	}
	private TypeSymbol findTypeByNameOnce(String typeName,ASTNode context){
		// 数组语法糖 `T[]` ≡ 字典 class.array.name<T>：按字典数组类找，不要被 stripGenerics 剥成元素类型
		StdTranslateDict dict=stdDictOf(null);
		String base=typeName.trim().endsWith("[]")
				?(dict!=null?dict.req(StdTranslateDict.K_ARRAY_NAME):"Array")
				:stripGenerics(typeName);
		TypeSymbol direct=symbolTableGetTypeByName(base,context);
		// ScopeBuilder 的 SourceScope 里也有一份 TypeSymbol，但它只有名字/声明，
		// 没有 S1 收集的 fields/methods。跨文件查找（ProjectScope）拿到的就是这份"空壳"，
		// 必须换成 fileSymbolTables 里 S1 建的正式 TypeSymbol，否则成员访问解析不到东西。
		TypeSymbol canonical=canonicalType(direct,base);
		if(canonical!=null) return canonical;
		String ctxFile=context!=null?fileNameOf(context.scope):null;
		TypeSymbol fallback=null;
		for(TypeSymbol ts: allTypes()){
			if(!base.equals(ts.name)&&!base.equals(ts.simpleName)
			   &&!base.equals(stripGenerics(ts.name))) continue;
			if(ctxFile!=null&&ctxFile.equals(fileNameOf(ts.declaration!=null?ts.declaration.scope:null))){
				return ts;
			}
			if(fallback==null) fallback=ts;
		}
		return fallback;
	}
	/**
	 * 把 ScopeBuilder 生成的无成员 TypeSymbol 换成 S1 的正式符号（按声明节点 / 名字+文件匹配）。
	 */
	private TypeSymbol canonicalType(TypeSymbol type,String simpleName){
		if(type==null) return null;
		ASTNode decl=type.declaration;
		if(decl!=null){
			TypeSymbol cached=canonicalTypeCache.get(decl);
			if(cached!=null) return cached;
		}
		String typeFile=decl!=null?fileNameOf(decl.scope):null;
		for(TypeSymbol ts: allTypes()){
			if(ts==type){
				if(decl!=null) canonicalTypeCache.put(decl,ts);
				return ts;
			}
			if(decl!=null&&ts.declaration==decl){
				canonicalTypeCache.put(decl,ts);
				return ts;
			}
			if(simpleName!=null&&simpleName.equals(ts.name)){
				String tsFile=ts.declaration!=null?fileNameOf(ts.declaration.scope):null;
				if(typeFile!=null&&typeFile.equals(tsFile)){
					canonicalTypeCache.put(decl,ts);
					return ts;
				}
			}
		}
		return type;
	}
	/**
	 * 按类型名查（从 context 的文件开始）。
	 */
	public TypeSymbol symbolTableGetType(String typeName,ASTNode context){
		if(typeName==null) return null;
		String fileName=context!=null?fileNameOf(context.scope):null;
		NiuUuSymbolTable st=symbolTableFor(fileName);
		if(st!=null&&st.hasType(typeName)) return st.getType(typeName);
		if(projectScope!=null) return projectScope.findPublicType(typeName);
		return null;
	}
	/**
	 * 按文件名拿 symbolTable
	 */
	public NiuUuSymbolTable symbolTableFor(String fileName){
		if(fileName==null) return null;
		return fileSymbolTables.get(fileName);
	}
	/**
	 * 汇总所有文件的所有 TypeSymbol（本文件 + projectScope 里所有文件的 symbolTable）。
	 */
	public Iterable<TypeSymbol> allTypes(){
		List<TypeSymbol> list=new ArrayList<>();
		// 本文件所有 symbolTable 的类型
		for(NiuUuSymbolTable st: fileSymbolTables.values()){
			list.addAll(st.getAllTypes());
		}
		return list;
	}
	/**
	 * 从 AST 节点提取它对应的 Symbol（用于 implementation 里判断种类）。
	 * 和 definition 不同，这里只取"当前节点代表谁"，不做向上跳转。
	 */
	public Symbol extractSymbol(ASTNode node){
		if(node==null) return null;
		if(node instanceof Identifier id){
			// `obj.member` 的 member：S2 没绑定时按接收者类型解析，不能直接返回 null
			if(id.parent instanceof MemberAccessExpr ma&&ma.member==id){
				Symbol member=NiuUuMemberResolver.resolve(dict,this,ma);
				if(member!=null) return member;
			}
			// 枚举成员声明名
			EnumDecl enumOwner=enumMemberOwner(id);
			if(enumOwner!=null){
				TypeSymbol ts=findTypeByName(enumOwner.name.value,enumOwner);
				FieldSymbol field=ts!=null?ts.staticFields.get(id.value):null;
				if(field!=null) return field;
			}
			return id.resolvedSymbol;
		}
		if(node instanceof MemberAccessExpr ma){
			Symbol member=NiuUuMemberResolver.resolve(dict,this,ma);
			if(member!=null) return member;
			return extractSymbol(ma.object);
		}
		if(node instanceof FunctionCall){
			return extractSymbol(((FunctionCall)node).callee);
		}
		if(node instanceof TypeInfo){
			return findTypeByName(typeNameOfTypeInfo((TypeInfo)node),node);
		}
		if(node instanceof ClassDecl){
			return findTypeByName(((ClassDecl)node).name.name.value,node);
		}
		if(node instanceof StructDecl){
			return findTypeByName(((StructDecl)node).name.name.value,node);
		}
		if(node instanceof InterfaceDecl){
			return findTypeByName(((InterfaceDecl)node).name.name.value,node);
		}
		if(node instanceof EnumDecl){
			return findTypeByName(((EnumDecl)node).name.value,node);
		}
		if(node instanceof FunctionDecl
		   ||node instanceof ConstructorFuncDecl
		   ||node instanceof DestructorFuncDecl){
			// 按声明节点反查正式符号：先找类型成员，再找顶层函数。
			for(TypeSymbol ts: allTypes()){
				for(FunctionSymbol m: ts.methods.values()){
					if(m.declaration==node) return m;
				}
				for(FunctionSymbol m: ts.staticMethods.values()){
					if(m.declaration==node) return m;
				}
			}
			// 顶层函数
			NiuUuSymbolTable st=symbolTableFor(fileNameOf(node.scope));
			if(st!=null){
				for(FunctionSymbol f: st.getAllFunctions()){
					if(f.declaration==node) return f;
				}
			}
		}
		return null;
	}
	public String resolveFileName(String uri){
		try{
			URI uri1=new URI(uri);
			File f=new File(uri1);
			return fileKeyFor(f);
		}catch(URISyntaxException e){
			throw new RuntimeException(e);
		}
	}
	// ============================================================
	// 文件键：绝对路径（盘符小写、`\`→`/`、去 .mala 扩展名）。
	// 跨文件夹层级（src2、perftest、依赖项目…）都稳定唯一。
	// ============================================================
	public static String fileKeyFor(File f){
		String p=f.getAbsolutePath().replace('\\','/');
		p=normalizeDrive(p);
		if(p.endsWith(".mala")) p=p.substring(0,p.length()-5);
		return p;
	}
	private static String normalizeDrive(String p){
		if(p.length()>=2&&p.charAt(1)==':'){
			char c=Character.toLowerCase(p.charAt(0));
			return c+p.substring(1);
		}
		return p;
	}
	// ============================================================
	// 源码收集：主项目 = 项目根目录（src + src2 等，排除 out/）；
	// 依赖项目 = 各自的 src/（与编译器一致）。
	// ============================================================
	private static final class SourceFile{
		final File file;
		final String projectDir;
		SourceFile(File file,String projectDir){
			this.file=file;
			this.projectDir=projectDir;
		}
	}
	private static final class Loaded{
		final String fileName;
		final NiuUuASTRoot root;
		final String projectDir;
		Loaded(String fileName,NiuUuASTRoot root,String projectDir){
			this.fileName=fileName;
			this.root=root;
			this.projectDir=projectDir;
		}
	}
}
