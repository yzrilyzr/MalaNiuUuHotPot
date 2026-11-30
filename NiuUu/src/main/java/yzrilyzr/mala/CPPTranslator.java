package yzrilyzr.mala;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.ScopeBuilder;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS1;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzerS2;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Pair;
import yzrilyzr.util.Util;

import java.io.File;
import java.util.*;
import java.util.function.Function;

import static yzrilyzr.mala.CodeUtil.isPrimitiveType;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.niuuu.parser.ASTUtil.wrapChild;
import static yzrilyzr.niuuu.parser.nodes.CodeBlock.isCompleteStatementNode;

public class CPPTranslator{
	/**
	 * 内置 Object：替代 Mala 源码里的 Object 接口，所有对象都从这里拿到引用计数字段。
	 */
	private static final String BUILTIN_OBJECT="""
											   // ===== builtin Object (generated, Mala Object interface is skipped) =====
											   class Object{
											   public:
											   	uint64_t strong_ref; // +0
											   	uint64_t weak_ref;   // +8
											   	Object():strong_ref(0),weak_ref(0){}
											   	virtual ~Object()=default;
											   };
											   """.replace("\n","\r\n");
	/**
	 * 固化在生成器里的自定义 shared_ptr：侵入式引用计数，直接操作 Object 对象头。
	 */
	private static final String MALA_RUNTIME="""
											 // ===== mala::shared_ptr - intrusive refcount on Object header =====
											 namespace mala{
											 template<typename T> class shared_ptr{
											 	template<typename> friend class shared_ptr;
											 	T* p;
											 	static Object* hdr(T* q){ return static_cast<Object*>(q); }
											 public:
											 	shared_ptr():p(nullptr){}
											 	shared_ptr(std::nullptr_t):p(nullptr){}
											 	explicit shared_ptr(T* q):p(q){ if(p) ++hdr(p)->strong_ref; }
											 	shared_ptr(const shared_ptr& o):p(o.p){ if(p) ++hdr(p)->strong_ref; }
											 	template<typename U,typename=std::enable_if_t<std::is_convertible_v<U*,T*>>>
											 	shared_ptr(const shared_ptr<U>& o):p(o.p){ if(p) ++hdr(p)->strong_ref; }
											 	shared_ptr(shared_ptr&& o):p(o.p){ o.p=nullptr; }
											 	~shared_ptr(){ reset(); }
											 	shared_ptr& operator=(const shared_ptr& o){
											 		if(this!=&o){ reset(); p=o.p; if(p) ++hdr(p)->strong_ref; }
											 		return *this;
											 	}
											 	shared_ptr& operator=(shared_ptr&& o){
											 		if(this!=&o){ reset(); p=o.p; o.p=nullptr; }
											 		return *this;
											 	}
											 	template<typename U,typename=std::enable_if_t<std::is_convertible_v<U*,T*>>>
											 	shared_ptr& operator=(const shared_ptr<U>& o){
											 		if(this!=&o){ reset(); p=o.p; if(p) ++hdr(p)->strong_ref; }
											 		return *this;
											 	}
											 	shared_ptr& operator=(std::nullptr_t){ reset(); return *this; }
											 	void reset(){
											 		if(p){
											 			Object* h=hdr(p);
											 			p=nullptr;
											 			if(--h->strong_ref==0) delete h;
											 		}
											 	}
											 	T* get() const{ return p; }
											 	T& operator*() const{ return *p; }
											 	T* operator->() const{ return p; }
											 	explicit operator bool() const{ return p!=nullptr; }
											 };
											 template<typename A,typename B>
											 bool operator==(const shared_ptr<A>& a,const shared_ptr<B>& b){ return a.get()==b.get(); }
											 template<typename A,typename B>
											 bool operator!=(const shared_ptr<A>& a,const shared_ptr<B>& b){ return a.get()!=b.get(); }
											 template<typename A> bool operator==(const shared_ptr<A>& a,std::nullptr_t){ return a.get()==nullptr; }
											 template<typename A> bool operator==(std::nullptr_t,const shared_ptr<A>& a){ return a.get()==nullptr; }
											 template<typename A> bool operator!=(const shared_ptr<A>& a,std::nullptr_t){ return a.get()!=nullptr; }
											 template<typename A> bool operator!=(std::nullptr_t,const shared_ptr<A>& a){ return a.get()!=nullptr; }
											 template<typename T,typename... A>
											 shared_ptr<T> make_shared(A&&... a){ return shared_ptr<T>(new T(std::forward<A>(a)...)); }
											 template<typename To,typename From>
											 shared_ptr<To> static_pointer_cast(const shared_ptr<From>& o){
											 	if(!o) return shared_ptr<To>();
											 	return shared_ptr<To>(static_cast<To*>(o.get()));
											 }
											 template<typename To,typename From>
											 shared_ptr<To> dynamic_pointer_cast(const shared_ptr<From>& o){
											 	if(!o) return shared_ptr<To>();
											 	To* q=dynamic_cast<To*>(o.get());
											 	return q?shared_ptr<To>(q):shared_ptr<To>();
											 }
											 }
											 """.replace("\n","\r\n");
	private final String projectPath;
	ArrayList<ClassDecl> classDecls=new ArrayList<>();
	ArrayList<InterfaceDecl> interfaceDecls=new ArrayList<>();
	ArrayList<EnumDecl> enumDecls=new ArrayList<>();
	ArrayList<StructDecl> structDecls=new ArrayList<>();
	ArrayList<TypeAlias> typeAliases=new ArrayList<>();
	ArrayList<FunctionDecl> topLevelFuncDecl=new ArrayList<>();
	ArrayList<ValueDeclStatement> topLevelValueDecl=new ArrayList<>();
	ArrayList<ASTNode> topLevelStmt=new ArrayList<>();
	StringBuilder cppSourceBuilder=new StringBuilder();
	StringBuilder cppHeadBuilder=new StringBuilder();
	ToSourceConfig cfg=new ToSourceConfig();
	StdTranslateDict dict;
	private NiuUuSymbolTable symbolTable;
	public CPPTranslator(String projectPath){
		this.dict=new yzrilyzr.niuuu.project.MalaProjectInfo(projectPath).stdDict;
		this.projectPath=projectPath;
	}
	private static void collectFiles(File fi,ArrayList<File> files){
		if(fi.isDirectory()){
			File[] fs=fi.listFiles();
			for(File f: fs){
				collectFiles(f,files);
			}
		}
		else if(fi.isFile()){
			if(fi.getName().endsWith(".mala")){
				files.add(fi);
			}
		}
	}
	public void translate(){
		ArrayList<File> files=new ArrayList<>();
		File srcDir=new File(projectPath,"src");
		collectFiles(srcDir,files);
		ArrayList<NiuUuASTRoot> roots=new ArrayList<>();
		for(File f: files){
			NiuUuASTParser parser=new NiuUuASTParser(Util.readwithN(f));
			roots.add(parser.parse());
		}
		symbolTable=new NiuUuSymbolTable("f",new ProjectScope());
		for(NiuUuASTRoot root: roots){
			SourceScope fs=ScopeBuilder.buildScopes(dict,root,symbolTable.projectScope);
		}
		new NiuUuSemanticAnalyzerS1(roots,symbolTable,null).analyze();
		new NiuUuSemanticAnalyzerS2(roots,symbolTable).analyze();
		//
		for(NiuUuASTRoot root: roots){
			visitRoot(root);
		}
		cppHeadBuilder.append("#include <functional>\r\n");
		cppHeadBuilder.append("#include <cstdint>\r\n");
		cppHeadBuilder.append("#include <cstddef>\r\n");
		cppHeadBuilder.append("#include <type_traits>\r\n");
		cppHeadBuilder.append("#include <utility>\r\n");
		cppHeadBuilder.append(BUILTIN_OBJECT).append("\r\n");
		cppHeadBuilder.append(MALA_RUNTIME).append("\r\n");
		cppSourceBuilder.append("#include \"").append(new File(projectPath).getName()).append(".h\"\r\n");
		// 前置声明
		addTopLevelPreDeclH();
		addDeclH();
		// 定义
		addDefinitionH();
		// 实现
		addImplS();
		buildMain();
	}
	private void addDeclH(){
		appendCommentSection(cppHeadBuilder,"Type Alias Decl");
		addTopLevelAliasesDeclH();
		appendCommentSection(cppHeadBuilder,"Global Func Decl");
		addTopLevelFunctionsDeclH();
		appendCommentSection(cppHeadBuilder,"Global Value Decl");
		addTopLevelGlobalValDeclH();
	}
	private void appendCommentSection(StringBuilder sb,String msg){
		sb.append("\r\n// === ").append(msg).append(" === ").append("\r\n");
	}
	private void addTopLevelGlobalValDeclH(){
		for(ValueDeclStatement fd: topLevelValueDecl){
			ArrayList<ValueDeclarator> values=fd.values;
			ASTNode[] initializers=new ASTNode[values.size()];
			for(int i=0, valuesSize=values.size();i<valuesSize;i++){
				ValueDeclarator vd=values.get(i);
				initializers[i]=vd.initializer;
				vd.initializer=null;
			}
			fd.visit(new TranslatorVisitor(cppHeadBuilder));
			for(int i=0, valuesSize=values.size();i<valuesSize;i++){
				ValueDeclarator vd=values.get(i);
				vd.initializer=initializers[i];
			}
			cppHeadBuilder.append(";\r\n");
		}
	}
	private void addImplS(){
		addTopLevelFuncImplS();
		addTopLevelClassImplS();
		addTopLevelStructImplS();
	}
	private void addTopLevelFuncImplS(){
		appendCommentSection(cppSourceBuilder,"Global Func Impl");
		for(FunctionDecl fd: topLevelFuncDecl){
			fd.visit(new TranslatorVisitor(cppSourceBuilder));
			cppSourceBuilder.append("\r\n");
		}
	}
	private String classQualifiedName(ClassDecl cd){
		String n=cd.name.name.value;
		if(cd.name.templateTypeName.isEmpty()) return n;
		// 模板类的类外定义必须写成 ClassName<T1, T2>::method
		StringBuilder sb=new StringBuilder(n).append("<");
		for(int i=0;i<cd.name.templateTypeName.size();i++){
			if(i>0) sb.append(", ");
			sb.append(cd.name.templateTypeName.get(i).name.value);
		}
		return sb.append(">").toString();
	}
	private void addTopLevelClassImplS(){
		appendCommentSection(cppSourceBuilder,"Class Impl");
		ToSourceContext implCtx=new ToSourceContext(ToSourceScene.IMPLEMENTATION);
		for(ClassDecl cd: classDecls){
			String owner=classQualifiedName(cd);
			String simple=cd.name.name.value;
			// 构造函数
			for(ConstructorFuncDecl ctor: cd.constructors){
				if(ctor.code==null) continue;
				appendTemplate(cppSourceBuilder,cd.name.templateTypeName);
				ctor.visit(new TranslatorVisitor(cppSourceBuilder,implCtx,owner,simple));
				cppSourceBuilder.append("\r\n");
			}
			// 析构函数
			if(cd.destructor!=null&&cd.destructor.code!=null){
				appendTemplate(cppSourceBuilder,cd.name.templateTypeName);
				cd.destructor.visit(new TranslatorVisitor(cppSourceBuilder,implCtx,owner,simple));
				cppSourceBuilder.append("\r\n");
			}
			// 成员方法（含静态方法）；无 body 的 native / 纯虚声明没有实现可生成
			for(FunctionDecl m: cd.methods){
				if(m.code==null) continue;
				appendTemplate(cppSourceBuilder,cd.name.templateTypeName);
				m.visit(new TranslatorVisitor(cppSourceBuilder,implCtx,owner,simple));
				cppSourceBuilder.append("\r\n");
			}
		}
	}
	private void addTopLevelStructImplS(){
		appendCommentSection(cppSourceBuilder,"Struct Impl");
		for(StructDecl fd: structDecls){
			//fd.visit(new TranslatorVisitor(cppSourceBuilder));
		}
	}
	/**
	 * 按继承/实现依赖做拓扑排序：被继承的接口必须排在派生接口之前，
	 * 否则 C++ 会报 `base class has incomplete type`（前向声明不足以当基类）。
	 * 同类名次并列时保持源码顺序（稳定排序）。
	 */
	private <T> ArrayList<T> sortByDependency(ArrayList<T> decls,
											  Function<T,String> nameOf,Function<T,List<TypeInfo>> depsOf,String kind){
		Map<String,T> byName=new LinkedHashMap<>();
		for(T d: decls) byName.put(nameOf.apply(d),d);
		ArrayList<T> result=new ArrayList<>();
		Set<String> done=new HashSet<>();
		Set<String> visiting=new LinkedHashSet<>();
		for(T d: decls) visitDependency(nameOf.apply(d),byName,nameOf,depsOf,done,visiting,result,kind);
		return result;
	}
	private <T> void visitDependency(String name,Map<String,T> byName,
									 Function<T,String> nameOf,Function<T,List<TypeInfo>> depsOf,
									 Set<String> done,Set<String> visiting,ArrayList<T> result,String kind){
		if(done.contains(name)) return;
		if(!visiting.add(name)){
			throw new RuntimeException("Translate err: "+kind+" 循环继承: "+name);
		}
		T d=byName.get(name);
		if(d!=null){
			for(TypeInfo dep: depsOf.apply(d)){
				String dn=dep!=null&&dep.name!=null?CodeUtil.stripGenerics(dep.name.value):null;
				if(dn!=null&&byName.containsKey(dn)){
					visitDependency(dn,byName,nameOf,depsOf,done,visiting,result,kind);
				}
			}
		}
		visiting.remove(name);
		done.add(name);
		result.add(d);
	}
	private void addDefinitionH(){
		addEnumDefinitionH();
		interfaceDecls=sortByDependency(interfaceDecls,i->i.name.name.value,i->i.extendsList,"interface");
		classDecls=sortByDependency(classDecls,c->c.name.name.value,c->c.implementsList,"class");
		addInterfaceDefinitionH();
		addClassDefinitionH();
		addStructDefinitionH();
	}
	private void addStructDefinitionH(){
		appendCommentSection(cppHeadBuilder,"Struct Def");
		for(StructDecl structDecl: structDecls){
			appendTemplate(cppHeadBuilder,structDecl.name.templateTypeName);
			cppHeadBuilder.append("struct ");
			cppHeadBuilder.append(structDecl.name.name.value);
			cppHeadBuilder.append("{\r\n");
			cppHeadBuilder.append("public:\r\n");
			for(ASTNode vds: structDecl.fields){
				vds.visit(new TranslatorVisitor(cppHeadBuilder));
				cppHeadBuilder.append(";\r\n");
			}
			for(ConstructorFuncDecl vds: structDecl.constructors){
				CodeBlock tmp=vds.code;
				vds.code=null;
				vds.visit(new TranslatorVisitor(cppHeadBuilder));
				vds.code=tmp;
				cppHeadBuilder.append(";\r\n");
			}
			if(structDecl.destructor!=null){
				CodeBlock tmp=structDecl.destructor.code;
				structDecl.destructor.code=null;
				structDecl.destructor.visit(new TranslatorVisitor(cppHeadBuilder));
				structDecl.destructor.code=tmp;
				cppHeadBuilder.append(";\r\n");
			}
			for(FunctionDecl vds: structDecl.methods){
				vds.visit(new TranslatorVisitor(cppHeadBuilder,new ToSourceContext(ToSourceScene.DEFINITION)));
				cppHeadBuilder.append("\r\n");
			}
			cppHeadBuilder.append("};\r\n");
		}
	}
	private void addInterfaceDefinitionH(){
		appendCommentSection(cppHeadBuilder,"Interface Def");
		for(InterfaceDecl interfaceDecl: interfaceDecls){
			appendTemplate(cppHeadBuilder,interfaceDecl.name.templateTypeName);
			cppHeadBuilder.append("class ");
			cppHeadBuilder.append(interfaceDecl.name.name.value);
			if(!interfaceDecl.extendsList.isEmpty()){
				cppHeadBuilder.append(": public virtual Object, ");
				int index=0;
				for(TypeInfo impl: interfaceDecl.extendsList){
					index++;
					if(index>=2) cppHeadBuilder.append(", ");
					cppHeadBuilder.append("public ");
					cppHeadBuilder.append(impl.toSource(cfg,0));
				}
			}
			else{
				cppHeadBuilder.append(": public virtual Object");
			}
			cppHeadBuilder.append("{\r\n");
			addNoDefaultCopy(interfaceDecl.name.name.value);
			cppHeadBuilder.append("public:\r\n");
			for(FunctionDecl vds: interfaceDecl.methods){
				vds.visit(new TranslatorVisitor(cppHeadBuilder,new ToSourceContext(ToSourceScene.DEFINITION)));
				cppHeadBuilder.append("\r\n");
			}
			cppHeadBuilder.append("};\r\n");
		}
	}
	private void addNoDefaultCopy(String className){
		cppHeadBuilder.append(className)
					  .append("& operator=(const ")
					  .append(className)
					  .append("& sp) = delete;\r\n")
					  .append(className)
					  .append("(const ")
					  .append(className)
					  .append("& sp) = delete;\r\n");
	}
	private void addClassDefinitionH(){
		appendCommentSection(cppHeadBuilder,"Class Def");
		for(ClassDecl classDecl: classDecls){
			appendTemplate(cppHeadBuilder,classDecl.name.templateTypeName);
			cppHeadBuilder.append("class ");
			cppHeadBuilder.append(classDecl.name.name.value);
			cppHeadBuilder.append(": public virtual Object");
			if(!classDecl.implementsList.isEmpty()){
				cppHeadBuilder.append(", ");
				int index=0;
				for(TypeInfo impl: classDecl.implementsList){
					index++;
					if(index>=2) cppHeadBuilder.append(", ");
					cppHeadBuilder.append("public ");
					cppHeadBuilder.append(impl.toSource(cfg,0));
				}
			}
			cppHeadBuilder.append("{\r\n");
			addNoDefaultCopy(classDecl.name.name.value);
			cppHeadBuilder.append("public:\r\n");
			for(ValueDeclStatement vds: classDecl.fields){
				vds.visit(new TranslatorVisitor(cppHeadBuilder,new ToSourceContext(ToSourceScene.DEFINITION)));
				cppHeadBuilder.append(";\r\n");
			}
			for(ConstructorFuncDecl vds: classDecl.constructors){
				CodeBlock tmp=vds.code;
				vds.code=null;
				vds.visit(new TranslatorVisitor(cppHeadBuilder));
				vds.code=tmp;
				cppHeadBuilder.append(";\r\n");
			}
			if(classDecl.destructor!=null){
				CodeBlock tmp=classDecl.destructor.code;
				classDecl.destructor.code=null;
				classDecl.destructor.visit(new TranslatorVisitor(cppHeadBuilder));
				classDecl.destructor.code=tmp;
				cppHeadBuilder.append(";\r\n");
			}
			for(FunctionDecl vds: classDecl.methods){
				vds.visit(new TranslatorVisitor(cppHeadBuilder,new ToSourceContext(ToSourceScene.DECLARATION)));
				cppHeadBuilder.append("\r\n");
			}
			cppHeadBuilder.append("};\r\n");
		}
	}
	private void addEnumDefinitionH(){
		appendCommentSection(cppHeadBuilder,"Enum Def");
		for(EnumDecl enumDecl: enumDecls){
			enumDecl.visit(new TranslatorVisitor(cppHeadBuilder));
			cppHeadBuilder.append(";\r\n");
		}
	}
	private void buildMain(){
		appendCommentSection(cppSourceBuilder,"_module_load Impl");
		cppSourceBuilder.append("int main(int argc, char** argv){\r\n");
		for(ValueDeclStatement fd: topLevelValueDecl){
			for(ValueDeclarator vd: fd.values){
				if(vd.initializer==null) continue;
				cppSourceBuilder.append(vd.name.value);
				cppSourceBuilder.append(" = ");
				vd.initializer.visit(new TranslatorVisitor(cppSourceBuilder));
				cppSourceBuilder.append(";\r\n");
			}
		}
		for(ASTNode n: topLevelStmt){
			cppSourceBuilder.append("\t");
			cppSourceBuilder.append(toCppStmt(n));
			cppSourceBuilder.append(";\r\n");
		}
		cppSourceBuilder.append("}\r\n");
	}
	private String toCppStmt(ASTNode n){
		StringBuilder sb=new StringBuilder();
		n.visit(new TranslatorVisitor(sb));
		return sb.toString();
	}
	private void appendTemplate(StringBuilder sb,ArrayList<TypeInfo> templateTypeName){
		if(templateTypeName.isEmpty()) return;
		sb.append("template<");
		int index=0;
		for(TypeInfo tpl: templateTypeName){
			index++;
			if(index>=2){
				sb.append(", ");
			}
			sb.append("typename ");
			sb.append(tpl.name.value);
		}
		sb.append(">\r\n");
	}
	private void addTopLevelPreDeclH(){
		// 前置声明
		appendCommentSection(cppHeadBuilder,"Class Pre Decl");
		for(ClassDecl classDecl: classDecls){
			appendTemplate(cppHeadBuilder,classDecl.name.templateTypeName);
			cppHeadBuilder.append("class ");
			cppHeadBuilder.append(classDecl.name.name.value);
			cppHeadBuilder.append(";\r\n");
		}
		appendCommentSection(cppHeadBuilder,"Interface Pre Decl");
		for(InterfaceDecl interfaceDecl: interfaceDecls){
			appendTemplate(cppHeadBuilder,interfaceDecl.name.templateTypeName);
			cppHeadBuilder.append("class ");
			cppHeadBuilder.append(interfaceDecl.name.name.value);
			cppHeadBuilder.append(";\r\n");
		}
		appendCommentSection(cppHeadBuilder,"Enum Pre Decl");
		for(EnumDecl enumDecl: enumDecls){
			cppHeadBuilder.append("enum ");
			cppHeadBuilder.append(enumDecl.name.value);
			cppHeadBuilder.append(";\r\n");
		}
		appendCommentSection(cppHeadBuilder,"Struct Pre Decl");
		for(StructDecl structDecl: structDecls){
			appendTemplate(cppHeadBuilder,structDecl.name.templateTypeName);
			cppHeadBuilder.append("struct ");
			cppHeadBuilder.append(structDecl.name.name.value);
			cppHeadBuilder.append(";\r\n");
		}
	}
	private void addTopLevelAliasesDeclH(){
		for(TypeAlias alias: typeAliases){
			if(!alias.source.templateTypeName.isEmpty()){
				appendTemplate(cppHeadBuilder,alias.source.templateTypeName);
			}
			cppHeadBuilder.append("using ");
			cppHeadBuilder.append(alias.source.name.value);
			cppHeadBuilder.append(" = ");
			cppHeadBuilder.append(toCppType(alias.target,true));
			cppHeadBuilder.append(";\r\n");
		}
	}
	private void addTopLevelFunctionsDeclH(){
		for(FunctionDecl functionDecl: topLevelFuncDecl){
			functionDecl.visit(new TranslatorVisitor(cppHeadBuilder,new ToSourceContext(ToSourceScene.DECLARATION)));
			cppHeadBuilder.append("\r\n");
		}
	}
	public String getHeaderString(){
		return cppHeadBuilder.toString();
	}
	public String getSourceString(){
		return cppSourceBuilder.toString();
	}
	private void visitRoot(NiuUuASTRoot root){
		for(ASTNode node: root.nodes){
			switch(node.getType()){
				case FUNC_DECL -> topLevelFuncDecl.add((FunctionDecl)node);
				case VAR_STMT -> topLevelValueDecl.add((ValueDeclStatement)node);
				case CLASS_DECL -> {
					// Object 由生成器内置（带引用计数字段），跳过 Mala 源码里的定义
					ClassDecl cd=(ClassDecl)node;
					if(!"Object".equals(cd.name.name.value)) classDecls.add(cd);
				}
				case INTERFACE_DECL -> {
					InterfaceDecl id=(InterfaceDecl)node;
					if(!"Object".equals(id.name.name.value)) interfaceDecls.add(id);
				}
				case STRUCT_DECL -> structDecls.add((StructDecl)node);
				case ENUM_DECL -> enumDecls.add((EnumDecl)node);
				case TYPE_ALIAS -> typeAliases.add((TypeAlias)node);
				case IMPORT,EXPORT -> {}
				default -> topLevelStmt.add(node);
			}
		}
	}
	private void error(ASTNode p,String s){
		throw new RuntimeException("Translate err: "+s+" "+p.toSource(new ToSourceConfig(),0));
	}
	private String toCppType(TypeInfo t,boolean wrap){
		if(t.funcType!=null){
			FunctionPointerType fp=t.funcType;
			return wrapFuncPointerToStd(fp);
		}
		if(t.name==null){
			return "[no name]";
		}
		String typeStr=t.name.value;
		TypeAlias aliasType=findTypeAliasByType(t);
		if(aliasType!=null){
			// 别名声明本身已经带模板形参（typealias ReduceFunc<E> = ... 会生成
			// `template<typename E> using ReduceFunc = ...`），这里只能取别名名字，
			// 模板实参由下方统一的 t.templateTypeName 逻辑追加一次。
			// 若用 source.toSource() 会把 `ReduceFunc<E>` 整个带上，再追加 <E>
			// 就变成非法的 `ReduceFunc<E><E>`。
			typeStr=aliasType.source.name.value;
			if(aliasType.target.name!=null){
				if(isPrimitiveType(normalizeTypeName(aliasType.target.name.value))){
					wrap=false;
				}
			}
		}
		// TODO 部分解析出现bug，将数组[]也加到名称里，且不设置isArr
		if(typeStr.endsWith("[]")){
			typeStr=typeStr.substring(0,typeStr.length()-2);
			t.isArr=true;
		}
		typeStr=normalizeTypeName(typeStr);
		// Object 是生成器内置的非模板类：忽略源码里的 Object<T> 模板实参
		boolean isBuiltinObject="Object".equals(typeStr);
		if(t.scope!=null){
			Pair<Scope,ASTNode> pair=t.scope.findTypeDecl(typeStr);
		}
		TypeSymbol ts=symbolTable.getType(typeStr);
		boolean isPrimitive=isPrimitiveType(typeStr);
		if(isPrimitive){
			typeStr=switch(typeStr){
				case "int8" -> "int8_t";
				case "int16" -> "int16_t";
				case "int32" -> "int32_t";
				case "int64" -> "int64_t";
				case "uint8" -> "uint8_t";
				case "uint16" -> "uint16_t";
				case "uint32" -> "uint32_t";
				case "uint64" -> "uint64_t";
				case "float32" -> "float";
				case "float64" -> "double";
				default -> typeStr;
			};
		}
		if(t.isRawPtr){
			typeStr=typeStr+" *";
		}
		if(isPrimitive&&!t.isArr){
			return typeStr;
		}
		if(t.isArr){
			typeStr="Array<"+typeStr+">";
		}
		if(t.isRefer){
			typeStr=typeStr+"&";
		}
		if(!t.templateTypeName.isEmpty()&&!isBuiltinObject){
			StringBuilder sb=new StringBuilder();
			sb.append("<");
			for(int i=0;i<t.templateTypeName.size();i++){
				TypeInfo typ=t.templateTypeName.get(i);
				sb.append(toCppType(typ,true));
				if(i!=t.templateTypeName.size()-1) sb.append(", ");
			}
			sb.append(">");
			typeStr+=sb.toString();
		}
		if(typeStr.equals("null")){
			return "std::nullptr_t";
		}
		if(ts!=null){
			if(ts.isEnum||ts.isStruct){
				return typeStr;
			}
		}
		if(isBuiltinObject){
			if(t.isRawPtr) return "Object *";
			if(wrap&&!t.isRefer) return "mala::shared_ptr<Object>";
			return "Object";
		}
		if(wrap&&typeStr.length()!=1&&!t.isRefer){
			return wrapObjectTypeAsShared(typeStr);
		}
		return typeStr;
	}
	private String wrapFuncPointerToStd(FunctionPointerType fp){
		StringBuilder sb=new StringBuilder();
		sb.append("std::function<");
		sb.append(toCppType(fp.returnType,true));
		sb.append("(");
		int index=0;
		for(TypeInfo pType: fp.paramTypes){
			index++;
			if(index>=2) sb.append(",");
			sb.append(toCppType(pType,true));
		}
		sb.append(")>");
		return sb.toString();
	}
	private TypeAlias findTypeAliasByType(TypeInfo t){
		if(t.name==null) return null;
		for(TypeAlias alias: typeAliases){
			if(alias.source.name.value.equals(t.name.value)){
				return alias;
			}
		}
		return null;
	}
	private String wrapObjectTypeAsShared(String typeStr){
		String isCppP=switch(typeStr){
			case "float","double","int8_t","int16_t","int32_t","int64_t","void" -> typeStr;
			default -> null;
		};
		if(isCppP!=null) return isCppP;
		StringBuilder sb=new StringBuilder();
		sb.append("mala::shared_ptr<");
		sb.append(typeStr);
		sb.append(">");
		return sb.toString();
	}
	enum ToSourceScene{
		NONE,//任意位置
		DEFINITION,//定义，有完整结构
		DECLARATION,//声明，只有名字
		IMPLEMENTATION//实现，有具体代码
	}
	static class ToSourceContext{
		ToSourceScene scene;
		public ToSourceContext(ToSourceScene scene){
			this.scene=scene;
		}
	}
	private class TranslatorVisitor implements ASTNodeVisitor{
		final ToSourceContext ctx;
		private final StringBuilder sb;
		/**
		 * 类外实现时的限定前缀（如 `StringBuilder` / `Array<T>`），null 表示非成员实现
		 */
		private final String ownerQualifier;
		/**
		 * 类的简单名字，用于构造函数委托 `this(...)` → `ClassName(...)`
		 */
		private final String ownerSimpleName;
		public TranslatorVisitor(StringBuilder sb){
			this(sb,new ToSourceContext(ToSourceScene.NONE));
		}
		public TranslatorVisitor(StringBuilder sb,ToSourceContext ctx){
			this(sb,ctx,null,null);
		}
		public TranslatorVisitor(StringBuilder sb,ToSourceContext ctx,String ownerQualifier,String ownerSimpleName){
			this.sb=sb;
			this.ctx=ctx;
			this.ownerQualifier=ownerQualifier;
			this.ownerSimpleName=ownerSimpleName;
		}
		@Override
		public boolean visit(ASTNode node){
			switch(node.getType()){
				case IDENTIFIER -> {
					Identifier b=(Identifier)node;
					switch(b.value){
						case "delete" -> sb.append(b.value).append("_kw");
						default -> sb.append(b.value);
					}
				}
				case EXPR_BINARY -> {
					BinaryExpr b=(BinaryExpr)node;
					if(b.op.equals("instanceof")){
						sb.append("mala::dynamic_pointer_cast<");
						b.right.visit(this);
						sb.append(">(");
						b.left.visit(this);
						sb.append(")");
					}
					else{
						int myPrec=b.getPrecedence();
						boolean rightAssoc=OperatorPrecedence.isRightAssociative(b.op);
						StringBuilder lsb=new StringBuilder();
						b.left.visit(new TranslatorVisitor(lsb));
						sb.append(wrapChild(b.left,lsb.toString(),myPrec,rightAssoc,true));
						sb.append(" ").append(b.op).append(" ");
						StringBuilder rsb=new StringBuilder();
						b.right.visit(new TranslatorVisitor(rsb));
						sb.append(wrapChild(b.right,rsb.toString(),myPrec,rightAssoc,false));
					}
				}
				case EXPR_TERNARY -> {
					TernaryExpr b=(TernaryExpr)node;
					b.condition.visit(this);
					sb.append("? ");
					b.trueExpr.visit(this);
					sb.append(": ");
					b.falseExpr.visit(this);
				}
				case EXPR_UNARY -> {
					UnaryExpr b=(UnaryExpr)node;
					// 必须按优先级给操作数加括号，否则 `!(l == r)` 会输出成
					// `!l == r`（! 比 == 紧），语义和类型全错。
					int myPrec=b.getPrecedence();
					StringBuilder osb=new StringBuilder();
					b.operand.visit(new TranslatorVisitor(osb));
					String operand=wrapChild(b.operand,osb.toString(),myPrec,false,!b.isPrefix);
					if(b.isPrefix){
						if("await".equals(b.op)) sb.append("await ");
						else sb.append(b.op);
						sb.append(operand);
					}
					else{
						sb.append(operand).append(b.op);
					}
				}
				case MEMBER_ACCESS -> {
					MemberAccessExpr b=(MemberAccessExpr)node;
					b.object.visit(this);
					if(b.accessKind==MemberAccessExpr.AccessKind.STATIC_FIELD){
						sb.append("::");
					}
					else if(b.accessKind==MemberAccessExpr.AccessKind.STATIC_METHOD){
						sb.append("::");
					}
					else if(b.accessKind==MemberAccessExpr.AccessKind.INSTANCE_METHOD){
						sb.append("->");
					}
					else if(b.accessKind==MemberAccessExpr.AccessKind.INSTANCE_FIELD){
						sb.append("->");
					}
					b.member.visit(this);
				}
				case EXPR_NEW -> {
					NewExpr b=(NewExpr)node;
					if(b.isRaw){
						sb.append("new ");
					}
					else{
						sb.append("mala::make_shared<");
					}
					sb.append(toCppType(b.type,false));
					if(!b.isRaw){
						sb.append(">");
					}
					if(b.args==null){
						sb.append("()");
					}
					else{
						b.args.visit(this);
					}
				}
				case SUBSCRIPT_EXPR -> {
					SubscriptExpr b=(SubscriptExpr)node;
					sb.append("(*");
					b.array.visit(this);
					sb.append(")");
					sb.append("[");
					b.index.visit(this);
					sb.append("]");
				}
				case ARG_LIST -> {
					ArgumentList b=(ArgumentList)node;
					sb.append("(");
					int index=0;
					for(ASTNode n1: b.args){
						index++;
						if(index>=2) sb.append(", ");
						n1.visit(this);
					}
					sb.append(")");
				}
				case BLOCK -> {
					CodeBlock b=(CodeBlock)node;
					sb.append("{\r\n");
					int index=0;
					for(ASTNode n1: b.nodes){
						index++;
						if(index>=2){
							sb.append("\r\n");
						}
						n1.visit(this);
						if(!isCompleteStatementNode(n1)){
							sb.append(";");
						}
					}
					sb.append("\r\n}");
				}
				case VAR_STMT -> {
					ValueDeclStatement b=(ValueDeclStatement)node;
					if(b.isStatic()){
						sb.append("static ");
					}
					if(b.isConst&&ctx.scene==ToSourceScene.DEFINITION){
						// E1592 带有类内初始值设定项的成员必须为常量
						sb.append("const ");
					}
					for(ValueDeclarator vd: b.values){
						vd.visit(this);
					}
				}
				case VAR_DECL -> {
					ValueDeclarator b=(ValueDeclarator)node;
					if(b.type!=null){
						sb.append(toCppType(b.type,true));
					}
					else{
						sb.append("auto");
					}
					sb.append(" ");
					b.name.visit(this);
					if(b.initializer!=null){
						sb.append(" = ");
						b.initializer.visit(this);
					}
				}
				case TYPE_INFO -> {
					TypeInfo b=(TypeInfo)node;
					sb.append(toCppType(b,true));
				}
				case IF_STMT -> {
					IfStatement b=(IfStatement)node;
					sb.append("if(");
					b.condition.visit(this);
					sb.append(")");
					if(b.thenPart!=null){
						b.thenPart.visit(this);
					}
					if(b.elsePart!=null){
						sb.append("else");
						if(b.elsePart.getType()!=ASTType.BLOCK){
							sb.append(" ");
						}
						b.elsePart.visit(this);
					}
				}
				case WHILE_STMT -> {
					WhileStatement b=(WhileStatement)node;
					sb.append("while(");
					b.condition.visit(this);
					sb.append(")");
					if(b.body!=null){
						b.body.visit(this);
					}
					else{
						sb.append(";");
					}
				}
				case FOR_STMT -> {
					ForStatement b=(ForStatement)node;
					sb.append("for(");
					b.initializer.visit(this);
					sb.append(";");
					b.condition.visit(this);
					sb.append(";");
					b.increment.visit(this);
					sb.append(")");
					if(b.body!=null){
						b.body.visit(this);
					}
					else{
						sb.append(";");
					}
				}
				case FOR_EACH_STMT -> {
					ForEachStatement b=(ForEachStatement)node;
					sb.append("for(");
					b.varDecl.visit(this);
					sb.append(" in ");
					b.iterableTarget.visit(this);
					sb.append(")");
					if(b.body!=null){
						b.body.visit(this);
					}
					else{
						sb.append(";");
					}
				}
				case TRY_STMT -> {
					TryStatement b=(TryStatement)node;
					sb.append("try{}");
				}
				case CATCH_CAUSE -> {
					CatchCause b=(CatchCause)node;
					sb.append("catch(){}");
				}
				case THROW_STMT -> {
					ThrowStatement b=(ThrowStatement)node;
					sb.append("throw ");
					b.expr.visit(this);
					// THROW_STMT 不在 CodeBlock.isCompleteStatementNode 的补分号名单里，
					// 必须自己带分号，否则类方法体里的 throw 会缺 `;`
					sb.append(";");
				}
				case BREAK_STMT -> {
					BreakStatement b=(BreakStatement)node;
					sb.append("break");
				}
				case DELETE_STMT -> {
					DeleteStatement b=(DeleteStatement)node;
					sb.append(b.isArray?"delete[] ":"delete ");
					b.expr.visit(this);
				}
				case FUNC_CALL -> {
					FunctionCall b=(FunctionCall)node;
					b.callee.visit(this);
					b.args.visit(this);
				}
				case LITERAL_NUMBER -> {
					NumberLiteral b=(NumberLiteral)node;
					String v=b.value;
					if(v.contains("_")) v=v.replace("_","");
					// C++ 的浮点字面量必须带小数点或指数；Mala 允许 `1000000f`。
					// 这里补成 `1000000.0f`（十六进制字面量里的 F 是数码，不能补）。
					char last=v.charAt(v.length()-1);
					if((last=='f'||last=='F')&&!CodeUtil.isRadixLiteral(v)
					   &&v.indexOf('.')<0&&v.indexOf('e')<0&&v.indexOf('E')<0){
						v=v.substring(0,v.length()-1)+".0"+last;
					}
					sb.append(v);
				}
				case LITERAL_BOOL -> {
					BooleanLiteral b=(BooleanLiteral)node;
					sb.append(b.value);
				}
				case LITERAL_STRING -> {
					StringLiteral b=(StringLiteral)node;
					sb.append("\"");
					sb.append(b.value);
					sb.append("\"");
				}
				case LITERAL_CHAR -> {
					CharLiteral b=(CharLiteral)node;
					sb.append("'");
					sb.append(b.value);
					sb.append("'");
				}
				case LITERAL_ARRAY -> {
					ArrayLiteral b=(ArrayLiteral)node;
					sb.append("{");
					int index=0;
					for(ASTNode n: b.array){
						index++;
						if(index>=2){
							sb.append(", ");
						}
						n.visit(this);
					}
					sb.append("}");
				}
				case VALUE_NULL -> {
					sb.append("nullptr");
				}
				case VALUE_THIS -> {
					sb.append("this");
				}
				case STATIC_CAST -> {
					StaticCast b=(StaticCast)node;
					// 先归一化类型名：源码里的 byte/int/long 等别名必须翻译成
					// int8_t/int32_t/int64_t。旧代码直接拿 name.value 判 primitive，
					// `cast<byte>` 会走 else 分支生成非法的 `static_pointer_cast<byte>`。
					// 裸指针转换同样应该用 static_cast 而不是 pointer_cast。
					boolean isPrimitive=isPrimitiveType(normalizeTypeName(b.type.name.value))||b.type.isRawPtr;
					sb.append(isPrimitive?"static_cast<":"mala::static_pointer_cast<");
					sb.append(toCppType(b.type,false));
					sb.append(">(");
					b.expr.visit(this);
					sb.append(")");
				}
				case RETURN_STMT -> {
					ReturnStatement b=(ReturnStatement)node;
					sb.append("return");
					if(b.expr==null){
						sb.append(";");
					}
					else{
						sb.append(" ");
						// Mala 的 `return this;` 返回对象引用（共享所有权），
						// C++ 里 this 是裸指针，用自定义 shared_ptr 从裸指针构造，
						// 构造函数会给对象头的 strong_ref +1。
						if(b.expr.getType()==ASTType.VALUE_THIS){
							sb.append("mala::shared_ptr(this)");
						}
						else{
							b.expr.visit(this);
						}
						sb.append(";");
					}
				}
				case PARAM_LIST -> {
					ParameterList b=(ParameterList)node;
					sb.append("(");
					int index=0;
					for(Parameter p: b.params){
						index++;
						if(index>=2){
							sb.append(", ");
						}
						if(p.name==null){
							sb.append("void");
							continue;
						}
						sb.append(toCppType(p.type,true));
						sb.append(" ");
						p.name.visit(this);
						// C++ 默认实参只能在声明里出现一次，类外定义不能重复
						if(p.defVal!=null&&ctx.scene!=ToSourceScene.IMPLEMENTATION){
							sb.append(" = ");
							p.defVal.visit(this);
						}
					}
					sb.append(")");
				}
				case FUNC_DECL -> {
					FunctionDecl b=(FunctionDecl)node;
					boolean isVirtual=ASTUtil.hasModifierFlag(b,"virtual");
					// 不输出 C++ 的 `override`：Mala 允许 override 时收窄形参类型
					// （如 String.equals(String) 重写 Object.equals(Object)），而 C++
					// 要求签名完全一致才允许写 override，否则直接编译错误。
					// `override` 只是可选的编译期检查，去掉不影响虚分派。
					boolean impl=isMemberImpl();
					if(!b.templateTypeName.isEmpty()){
						if(isVirtual){
							error(b,"Cannot use template on virtual function");
						}
						appendTemplate(sb,b.templateTypeName);
					}
					// 类外定义不能重复 static / virtual / override
					if(!impl){
						if(b.isStatic()){
							sb.append("static ");
						}
						if(isVirtual){
							sb.append("virtual ");
						}
					}
					if(b.returnType!=null){
						sb.append(toCppType(b.returnType,true));
					}
					else{
						sb.append("void");
					}
					sb.append(" ");
					appendQualifiedName(b.name);
					b.arguments.visit(this);
					if(b.code==null){
						// 只有声明没有实现：纯虚方法写 `= 0`，其余写 `;`
						// （类外实现阶段这类方法直接跳过，不会走到这里）
						if(isVirtual){
							sb.append(" = 0");
						}
						sb.append(";");
					}
					else if(ctx.scene==ToSourceScene.IMPLEMENTATION||ctx.scene==ToSourceScene.NONE){
						// .cpp 里的实现（全局函数或类外成员函数）
						b.code.visit(this);
					}
					else{
						// 头文件里的声明（DECLARATION / DEFINITION scene）
						sb.append(";");
					}
				}
				case ENUM_DECL -> {
					EnumDecl b=(EnumDecl)node;
					sb.append("enum ");
					b.name.visit(this);
					if(b.type!=null){
						sb.append(": ");
						b.type.visit(this);
					}
					sb.append("{\r\n");
					int index=0;
					for(ASTNode n1: b.enums){
						index++;
						if(index>=2){
							sb.append(",\n");
						}
						n1.visit(this);
					}
					sb.append("\n}");
				}
				case CLASS_DECL -> {
					ClassDecl b=(ClassDecl)node;
				}
				case INTERFACE_DECL -> {
					InterfaceDecl b=(InterfaceDecl)node;
				}
				case STRUCT_DECL -> {
					StructDecl b=(StructDecl)node;
				}
				case INITIALIZER_ENTRY -> {
					InitializerEntry b=(InitializerEntry)node;
					// Mala 的 `this(a,b)` 构造委托在 C++ 里写成 `ClassName(a,b)`
					if(b.name!=null&&"this".equals(b.name.value)&&ownerSimpleName!=null){
						sb.append(ownerSimpleName);
					}
					else{
						b.name.visit(this);
					}
					sb.append("(");
					if(b.args!=null){
						// ArgumentList 的 visit 自带括号，剥掉一层避免 `a((x))`
						StringBuilder asb=new StringBuilder();
						b.args.visit(new TranslatorVisitor(asb,ctx,ownerQualifier,ownerSimpleName));
						String s=asb.toString();
						if(s.startsWith("(")&&s.endsWith(")")) s=s.substring(1,s.length()-1);
						sb.append(s);
					}
					else if(b.expr!=null){
						b.expr.visit(this);
					}
					sb.append(")");
				}
				case CONSTRUCTOR_DECL -> {
					ConstructorFuncDecl b=(ConstructorFuncDecl)node;
					appendQualifiedName(b.name);
					b.arguments.visit(this);
					// 构造初始化列表只在类外定义里输出（头文件里的声明不带）
					if(isMemberImpl()&&!b.initializers.isEmpty()){
						sb.append(" : ");
						for(int i=0;i<b.initializers.size();i++){
							if(i>0) sb.append(", ");
							b.initializers.get(i).visit(this);
						}
					}
					if(b.code!=null) b.code.visit(this);
				}
				case DESTRUCTOR_DECL -> {
					DestructorFuncDecl b=(DestructorFuncDecl)node;
					if(isMemberImpl()) sb.append(ownerQualifier).append("::");
					sb.append("~");
					b.name.visit(this);
					sb.append("()");
					if(b.code!=null) b.code.visit(this);
				}
				default -> {
					throw new RuntimeException("Cannot translate statement to cpp: "+sb+", current: "+node);
				}
			}
			return false;
		}
		private boolean isMemberImpl(){
			return ctx.scene==ToSourceScene.IMPLEMENTATION&&ownerQualifier!=null;
		}
		private void appendQualifiedName(Identifier name){
			if(isMemberImpl()) sb.append(ownerQualifier).append("::");
			name.visit(this);
		}
	}
}
