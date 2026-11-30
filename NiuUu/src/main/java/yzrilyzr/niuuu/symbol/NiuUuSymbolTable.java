package yzrilyzr.niuuu.symbol;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;

import java.util.*;

/**
 * 编译期符号表（单模块）。
 * <p>
 * 职责：
 * - 存本模块内的类型 / 函数 / 全局变量 / import
 * - 键全部用 mangled 名（顶层函数、类方法、struct 方法）
 * - 不管理作用域树；作用域树由 {@link ProjectScope} / SourceScope 承担
 */
public class NiuUuSymbolTable{
	/**
	 * 项目级作用域：跨文件查找统一入口
	 */
	public final ProjectScope projectScope;
	/**
	 * 本次编译的标准库翻译词典（per-compile，多项目并发互不串扰）。
	 */
	public final yzrilyzr.niuuu.project.StdTranslateDict stdDict;
	private final String moduleName;
	private final Map<String,TypeSymbol> types=new LinkedHashMap<>();
	/**
	 * 源文件 → (源码名 → 私有类型)。非 public 的类/结构体/枚举/接口/别名登记在这里。
	 */
	private final Map<String,Map<String,TypeSymbol>> privateTypes=new LinkedHashMap<>();
	/**
	 * 源码名 → 所有同名私有类型（无文件上下文时的唯一候选兜底用）
	 */
	private final Map<String,List<TypeSymbol>> privateTypesByName=new LinkedHashMap<>();
	/**
	 * 源文件 → 该文件按源码顺序声明的**顶层类型**（类 / 结构体 / 接口 / 枚举 / typealias）。
	 * <p>
	 * IR 不再从 AST 里识别 {@code CLASS_DECL}/{@code STRUCT_DECL}/{@code INTERFACE_DECL}/
	 * {@code ENUM_DECL} —— 这些声明节点在 {@link yzrilyzr.niuuu.ir.NiuUuASTToIRPrep}
	 * 里被从 AST 摘掉，IR 改为**按本表查询**「这个源文件声明了哪些类型」，再据
	 * {@link TypeSymbol} 发射对象布局 / 方法 / 释放桩。
	 * <p>
	 * 顺序 = S1 收集顺序 = 源码里的声明顺序（与旧的 AST 遍历顺序一致）；
	 * public 与文件私有类型都登记（按物理源文件分桶，不按可见性）。
	 */
	private final Map<String,List<TypeSymbol>> topLevelDeclsBySource=new LinkedHashMap<>();
	private final Map<String,FunctionSymbol> functions=new LinkedHashMap<>();
	/**
	 * 编译器内建函数表：与用户源码函数分开存，避免参与重载解析；IR / AST lowering
	 * 通过标签决定「就地求值」还是「发射原生指令」。
	 */
	private final Map<String,FunctionSymbol> intrinsics=new LinkedHashMap<>();
	private final Map<String,VariableSymbol> globals=new LinkedHashMap<>();
	private final Map<String,ImportSymbol> imports=new LinkedHashMap<>();
	private final Map<String,List<VariableSymbol>> globalsByOriginalName=new LinkedHashMap<>();
	/**
	 * 从依赖模块继承的接口槽位表（跨模块虚调用槽号一致性）：
	 * 接口名 → base / 有序签名列表。多个依赖合并时以先注册者为准。
	 */
	private final Map<String,Integer> externalInterfaceBases=new LinkedHashMap<>();
	private final Map<String,List<String>> externalInterfaceSlots=new LinkedHashMap<>();
	/**
	 * 当前正在处理的源文件（{@code root.sourceName}）。
	 * <p>
	 * malabehavior「顶层可见性修饰」：非 public 的顶层声明只在本源文件可见。
	 * 各阶段（S1-S5 的按文件循环、每个文件的 IR 生成）在进入某个文件时设置它，
	 * {@link #getType} / {@link #hasType} 据此先查本文件私有类型。
	 */
	public String currentSource;
	public NiuUuSymbolTable(String moduleName,ProjectScope projectScope){
		this(moduleName,projectScope,null);
	}
	public NiuUuSymbolTable(String moduleName,ProjectScope projectScope,yzrilyzr.niuuu.project.StdTranslateDict stdDict){
		this.moduleName=moduleName;
		this.projectScope=projectScope;
		this.stdDict=stdDict;
		registerBuiltinIntrinsics(stdDict);
	}
	private void registerBuiltinIntrinsics(StdTranslateDict dict){
		// AST 阶段就地求值：依赖类型系统 / 编译期知识，IR 永远看不到
		registerIntrinsic("__niuuu_sizeof",IntrinsicTag.AST_EVAL,"int","T");
		registerIntrinsic("__niuuu_is_trivially_copyable",IntrinsicTag.AST_EVAL,"bool","T");
		registerIntrinsic("__niuuu_is_obj_ref",IntrinsicTag.AST_EVAL,"bool","T");
		registerIntrinsic("__niuuu_has_destructor",IntrinsicTag.AST_EVAL,"bool","T");
		registerIntrinsic("__niuuu_is_plain_old_data",IntrinsicTag.AST_EVAL,"bool","T");
		registerIntrinsic("__niuuu_has_native",IntrinsicTag.AST_EVAL,"bool",dict.req(StdTranslateDict.K_STRING_NAME),
						  dict.req(StdTranslateDict.K_STRING_NAME)+"...");
		registerIntrinsic("__niuuu_current_source_name",IntrinsicTag.AST_EVAL,dict.req(StdTranslateDict.K_STRING_NAME));
		// 段文件插入：编译期把文件字节写进模块段，返回 byte_arr_t*（byte*）
		registerIntrinsic(yzrilyzr.niuuu.semantic.NiuUuASTFileImportLowering.NAME,
						  IntrinsicTag.AST_EVAL,"byte*",dict.req(StdTranslateDict.K_STRING_NAME));
		// 对象头字段指针 = 编译期确定的地址运算，也在 AST 阶段就地展开成
		// `cast<T*>(cast<Object*>(obj)) + 偏移`，IR 看不到任何"引用计数"概念。
		registerIntrinsic("__niuuu_strong_ref",IntrinsicTag.AST_EVAL,"int64*",dict.req(StdTranslateDict.K_OBJECT_NAME)+"*");
		registerIntrinsic("__niuuu_weak_ref",IntrinsicTag.AST_EVAL,"int64*",dict.req(StdTranslateDict.K_OBJECT_NAME)+"*");
		registerIntrinsic("__niuuu_class_meta",IntrinsicTag.AST_EVAL,"byte*",dict.req(StdTranslateDict.K_OBJECT_NAME)+"*");
		// IR 阶段一对一发射 VM 指令：纯物理操作，不需要高级类型信息
		registerIntrinsic("__niuuu_memory_copy",IntrinsicTag.IR_EMIT,"void","byte*","byte*","int");
		registerIntrinsic("__niuuu_memory_move",IntrinsicTag.IR_EMIT,"void","byte*","byte*","int");
		registerIntrinsic("__niuuu_memory_allocate",IntrinsicTag.IR_EMIT,"byte*","int");
		registerIntrinsic("__niuuu_memory_free",IntrinsicTag.IR_EMIT,"void","byte*");
		registerIntrinsic("__niuuu_memory_set",IntrinsicTag.IR_EMIT,"void","byte*","int","int");
		registerIntrinsic("__niuuu_atomic_add",IntrinsicTag.IR_EMIT,"int64","byte*","int64");
		registerIntrinsic("__niuuu_atomic_compare_and_exchange",IntrinsicTag.IR_EMIT,"bool","byte*","int64","int64");
		registerIntrinsic("__niuuu_stack_allocate",IntrinsicTag.IR_EMIT,"byte*","int");
		// 直接调用 VM 浮点指令（不经过 Mala 函数体）
		registerIntrinsic("__niuuu_sqrt",IntrinsicTag.IR_EMIT,"float64","float64");
		registerIntrinsic("__niuuu_fma",IntrinsicTag.IR_EMIT,"float64","float64","float64","float64");
		// 模块级 uncaught exception handler：把函数指针写进模块全局槽，_trap_dispatch_
		// 在无匹配 catch 时调用它（见 NiuUuIRGenerator.UNCAUGHT_HANDLER_GLOBAL）。
		registerIntrinsic("__niuuu_set_uncaught_handler",IntrinsicTag.IR_EMIT,"void",
						  "("+dict.req(StdTranslateDict.K_OBJECT_NAME)+")->void");
	}
	/**
	 * 注册一个内建符号。不进 {@link #functions}，因此不会被 S1/S2 当成用户函数重载候选。
	 */
	public void registerIntrinsic(String name,IntrinsicTag tag,String returnType,String... paramTypes){
		FunctionSymbol f=new FunctionSymbol(name);
		f.originalName=name;
		f.returnType=returnType;
		f.intrinsicTag=tag;
		f.isPublic=true;
		for(String p: paramTypes) f.addParam(p,p,false);
		intrinsics.put(name,f);
	}
	/**
	 * 继承依赖模块的接口槽位表（registerTo 调用）。冲突键保留首次值
	 * （同一接口在多个依赖里槽号应一致；不一致时以先编译的依赖为准）。
	 */
	public void inheritInterfaceSlots(Map<String,Integer> bases,java.util.Map<String,List<String>> slots){
		if(bases!=null){
			for(java.util.Map.Entry<String,Integer> e: bases.entrySet()){
				externalInterfaceBases.putIfAbsent(e.getKey(),e.getValue());
			}
		}
		if(slots!=null){
			for(java.util.Map.Entry<String,List<String>> e: slots.entrySet()){
				externalInterfaceSlots.putIfAbsent(e.getKey(),new ArrayList<>(e.getValue()));
			}
		}
	}
	/**
	 * 继承的接口基址（接口名 → base），供 InterfaceSlotTable 应用
	 */
	public Map<String,Integer> externalInterfaceBases(){return externalInterfaceBases;}
	/**
	 * 继承的接口签名列表（接口名 → 有序签名），供 InterfaceSlotTable 应用
	 */
	public Map<String,List<String>> externalInterfaceSlots(){return externalInterfaceSlots;}
	/**
	 * 必填翻译目标：从本次编译的词典读取。
	 */
	public String stdName(String key){
		if(stdDict==null) throw new yzrilyzr.niuuu.project.StdTranslateDict.StdTranslateException("缺少 stdTranslate 词典，无法翻译 key: "+key);
		return stdDict.req(key);
	}
	// ============================================================
	// 编译器内建（符号表标签驱动的 AST/IR 双阶段处理）
	// ============================================================
	public String getModuleName(){return moduleName;}
	/**
	 * enum 类型就是其元素值类型的别名（malabehavior「枚举」：枚举作为类型时就是元素类型的别名）。
	 * 模板实参里遇到 enum 时要用它展开成底层值类型（未写 `: type` 的 enum 默认为 int32），
	 * 例如 {@code ArrayList<Track>}（Track: int）单态化后等价于 {@code ArrayList<int32>}。
	 * 非 enum 类型原样返回。
	 */
	public String expandEnumValueType(String name){
		if(name==null||name.isEmpty()) return name;
		TypeSymbol t=getType(name);
		if(t==null) t=lookupTypeModuleUnique(name);
		if(t!=null&&t.isEnum&&t.enumValueType!=null&&!t.enumValueType.isEmpty()) return t.enumValueType;
		return name;
	}
	/**
	 * 按名字取类型；typealias 透明展开（`typealias V2 = Vector2I;` → 返回 Vector2I）。
	 * 带模板实参的别名（`typealias VF = Vector2<float>;` / `typealias My<T> = Arr<T>;`）
	 * 会做一次参数替换后再查。
	 */
	public TypeSymbol getType(String name){
		TypeSymbol t=lookupTypeRaw(name);
		for(int depth=0;t!=null&&t.aliasTarget!=null&&depth<8;depth++){
			String target=t.aliasTarget;
			int lt=name==null?-1:name.indexOf('<');
			if(lt>0&&!t.templateParams.isEmpty()){
				String argsStr=name.substring(lt+1,name.lastIndexOf('>'));
				java.util.List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(argsStr);
				java.util.Map<String,String> subst=new java.util.HashMap<>();
				int i=0;
				for(String p: t.templateParams){
					if(i<args.size()) subst.put(p,args.get(i));
					i++;
				}
				target=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(target,subst);
			}
			t=lookupTypeRaw(target);
			name=target;
		}
		return t;
	}
	/**
	 * 模块内唯一同名非 public 类型兜底（不做可见性过滤、不做 typealias 展开）。
	 * <p>
	 * 用于继承子句等跨文件引用场景：std 里 `class Range&lt;T&gt;: Iterable&lt;T&gt;`
	 * （RangeIterator.mala）继承的 Iterable 声明在 ICollection.mala（非 public），
	 * 顶层可见性按「文件隔离」解析时 Iterable 不可见 → 继承子句解析失败。
	 * 同模块内**唯一**的同名非 public 类型视为无歧义命中；有歧义（多文件同名）返回
	 * null（调用方显式报错）。文件内同名遮蔽语义不受影响（本方法只在常规查找失败后调用）。
	 */
	public TypeSymbol lookupTypeModuleUnique(String name){
		if(name==null) return null;
		List<TypeSymbol> cand=privateTypesByName.get(name);
		return (cand!=null&&cand.size()==1)?cand.get(0):null;
	}
	/**
	 * 按名字取类型符号本体（不做 typealias 展开），并按可见性过滤：
	 * <ol>
	 *   <li>当前源文件（{@link #currentSource}）的私有类型优先（遮蔽项目级同名类型）</li>
	 *   <li>项目级 public 类型</li>
	 *   <li>没有文件上下文时（链接器 / 反射等），全模块**唯一**的同名私有类型兜底</li>
	 * </ol>
	 * 其他文件的非 public 同名类型永远不会被选中。
	 */
	public TypeSymbol lookupTypeRaw(String name){
		if(name==null) return null;
		if(currentSource!=null){
			Map<String,TypeSymbol> own=privateTypes.get(currentSource);
			if(own!=null){
				TypeSymbol t=own.get(name);
				if(t!=null) return t;
			}
		}
		TypeSymbol t=types.get(name);
		if(t!=null) return t;
		// 兜底 1：`export` 过的非 public 类型——export 本身是"供模块外使用"，
		// 对一个模块内所有文件当然可见（std 的 StringEncoding 就是这样：非 public 但 export，
		// 编译器把字符串字面量降级成 `new String("x", StringEncoding.UTF8)`，
		// 合成节点出现在任意文件里，必须能解析）。
		List<TypeSymbol> cand=privateTypesByName.get(name);
		if(cand!=null){
			TypeSymbol exported=null;
			for(TypeSymbol c: cand){
				if(c.isExported){
					if(exported!=null) return null;   // 多个 export 同名 → 有歧义
					exported=c;
				}
			}
			if(exported!=null) return exported;
			// 兜底 2：没有文件上下文（链接器 / 反射等）且全模块唯一 → 无歧义
			if(currentSource==null&&cand.size()==1) return cand.get(0);
		}
		return null;
	}
	/**
	 * 查内建符号；非内建返回 null。
	 */
	public FunctionSymbol getIntrinsic(String name){
		return name==null?null:intrinsics.get(name);
	}
	/**
	 * 注册一个编译器合成的普通函数符号（不是内建，走正常 CALL）。
	 */
	public void registerCompilerFunction(String name,String returnType,String... paramTypes){
		FunctionSymbol f=functions.get(name);
		if(f!=null) return;
		f=new FunctionSymbol(name);
		f.originalName=name;
		f.returnType=returnType;
		f.isPublic=true;
		for(String p: paramTypes) f.addParam(p,p,false);
		functions.put(name,f);
	}
	/**
	 * 给编译器合成函数登记一个**源码别名**：调用 {@code originalName} 时解析到
	 * {@code targetName} 的普通函数符号，发射的仍然是目标名。用于兜住那些在 IR
	 * 阶段才实例化的模板体里残留的源级 ARC 调用（AST lowering 主遍历看不到它们）。
	 */
	public void registerCompilerFunctionAlias(String originalName,String targetName,String returnType,String... paramTypes){
		String key="alias:"+originalName+"->"+targetName;
		FunctionSymbol f=functions.get(key);
		if(f!=null) return;
		f=new FunctionSymbol(targetName);
		f.originalName=originalName;
		f.returnType=returnType;
		f.isPublic=true;
		for(String p: paramTypes) f.addParam(p,p,false);
		functions.put(key,f);
	}
	public boolean hasType(String name){return lookupTypeRaw(name)!=null;}
	/**
	 * 某个 map 键是否已被占用（重复声明检测用）。非 public 类型以 `名字@源文件` 为键，
	 * 因此不同源文件的同名声明不会互相冲突。
	 */
	public boolean hasTypeKey(String key){return types.containsKey(key);}
	/**
	 * 直接取类型，**不做 typealias 透明展开**。getType 会把别名展开后继续查目标类型，
	 * 对"目标是函数类型"的别名（如 {@code typealias Runnable = () -> void;}）展开后目标
	 * 不在 types 里会返回 null；这里拿原始 TypeSymbol 以读取 aliasTarget。
	 */
	public TypeSymbol getTypeRaw(String name){return lookupTypeRaw(name);}
	/**
	 * 跨源文件兜底查询：当前源文件查不到时，按裸名在全模块私有类型里找**唯一**同名声明。
	 * std 模板实例（如 operator_delete_array&lt;Box&gt;）物化时 currentSource=std，用户源文件
	 * 里的非 public 类（Box/CopyBox/TreeNode 等）正常 lookupTypeRaw 查不到 → 被误判非引用
	 * → delete[] 漏 release → 全局泄漏。同名多份（有歧义）时 fail-closed 返回 null。
	 */
	public TypeSymbol getTypeAcrossSources(String name){
		TypeSymbol t=getType(name);
		if(t!=null) return t;
		if(name==null) return null;
		List<TypeSymbol> cand=privateTypesByName.get(name);
		if(cand!=null&&cand.size()==1) return cand.get(0);
		return null;
	}
	public Collection<TypeSymbol> getAllTypes(){return types.values();}
	/**
	 * 模板类的所有已实例化类型（如 Array&lt;int&gt; / Array&lt;byte&gt;）
	 */
	public java.util.List<TypeSymbol> getTemplateInstancesOf(String templateName){
		java.util.List<TypeSymbol> out=new java.util.ArrayList<>();
		for(TypeSymbol t: types.values()){
			if(t.name.startsWith(templateName+"<")) out.add(t);
		}
		return out;
	}
	public FunctionSymbol getFunction(String mangledName){return functions.get(mangledName);}
	/**
	 * 删除外部注册的符号（本模块同名声明遮蔽依赖符号时调用）。
	 * 本模块符号不可删除。
	 */
	public void removeExternalFunction(String mangled){
		FunctionSymbol f=functions.get(mangled);
		if(f!=null&&f.ownerModule!=null&&!f.ownerModule.equals(moduleName)){
			functions.remove(mangled);
		}
	}
	public void removeExternalType(String name){
		TypeSymbol t=types.get(name);
		if(t!=null&&t.fromModule!=null&&!t.fromModule.equals(moduleName)){
			types.remove(name);
		}
	}
	public void removeExternalGlobal(String mangled){
		VariableSymbol v=globals.get(mangled);
		if(v!=null&&v.fromModule!=null&&!v.fromModule.equals(moduleName)){
			globals.remove(mangled);
			List<VariableSymbol> byName=globalsByOriginalName.get(v.originalName);
			if(byName!=null) byName.remove(v);
		}
	}
	public Collection<FunctionSymbol> getAllFunctions(){return functions.values();}
	public List<FunctionSymbol> findFunctionsByOriginalName(String originalName){
		List<FunctionSymbol> result=new ArrayList<>();
		for(FunctionSymbol f: functions.values()){
			if(originalName.equals(f.originalName)) result.add(f);
		}
		return result;
	}
	public FunctionSymbol resolveByOriginalName(String originalName,List<String> argTypes){
		FunctionSymbol best=null;
		int bestScore=Integer.MIN_VALUE;
		for(FunctionSymbol f: functions.values()){
			if(!originalName.equals(f.originalName)) continue;
			if(!f.matches(argTypes,this)) continue;
			int score=f.matchScore(argTypes,this);
			if(score>bestScore){
				bestScore=score;
				best=f;
			}
		}
		return best;
	}
	public VariableSymbol getGlobal(String name){return globals.get(name);}
	public Collection<VariableSymbol> getAllGlobals(){return globals.values();}
	public List<VariableSymbol> findVariablesByOriginalName(String originalName){
		return globalsByOriginalName.getOrDefault(originalName,Collections.emptyList());
	}
	// ---------- 导入 ----------
	public ImportSymbol addImport(String name,String fromModule){
		ImportSymbol s=new ImportSymbol(name,fromModule);
		imports.put(name,s);
		return s;
	}
	public ImportSymbol getImport(String name){return imports.get(name);}
	public boolean hasImport(String name){return imports.containsKey(name);}
	public Collection<ImportSymbol> getAllImports(){return imports.values();}
	public Map<String,ImportSymbol> getImports(){return imports;}
	// ---------- 通用查找（本模块内） ----------
	public Symbol lookup(String name){
		Symbol s;
		if((s=types.get(name))!=null) return s;
		if((s=imports.get(name))!=null) return s;
		List<VariableSymbol> vars=globalsByOriginalName.get(name);
		if(vars!=null&&!vars.isEmpty()) return vars.get(0);
		return null;
	}
	@Override
	public String toString(){
		return "NiuUuSymbolTable["+moduleName+"]{types="+types.size()+", functions="+functions.size()+", globals="+globals.size()+", imports="+imports.size()+"}";
	}
	/**
	 * 定义顶层类型。<code>sourceName</code> 为 null 表示 public（项目级可见），
	 * 否则是本源文件私有的类型：符号表里以 `名字@源文件` 为键，不同源文件可同名。
	 */
	public TypeSymbol defineType(String name,ASTNode decl,String sourceName){
		if(sourceName==null) return defineType(name,decl);
		String key=typeKey(name,sourceName);
		TypeSymbol t=new TypeSymbol(name,decl);
		t.sourceName=sourceName;
		types.put(key,t);
		privateTypes.computeIfAbsent(sourceName,k->new LinkedHashMap<>()).put(name,t);
		privateTypesByName.computeIfAbsent(name,k->new ArrayList<>()).add(t);
		return t;
	}
	public TypeSymbol defineType(String name,ASTNode decl){
		TypeSymbol t=defineType(name);
		t.declaration=decl;
		return t;
	}
	/**
	 * 类型在符号表里的键：public 用源码名，非 public 用 `名字@源文件`。
	 */
	public static String typeKey(String name,String sourceName){
		return sourceName==null?name:name+"@"+sourceName;
	}
	// 类型
	public TypeSymbol defineType(String name){
		TypeSymbol t=new TypeSymbol(name);
		types.put(name,t);
		return t;
	}
	/**
	 * 登记「某源文件声明了一个顶层类型」（S1 collect 时调用，按源码顺序追加）。
	 * IR 靠 {@link #getTopLevelDecls} 查询要发射哪些类型声明。
	 */
	public void registerTopLevelDecl(String sourceName,TypeSymbol type){
		if(type==null) return;
		topLevelDeclsBySource.computeIfAbsent(sourceName,k->new ArrayList<>()).add(type);
	}
	/**
	 * 某源文件声明的顶层类型（按声明顺序）；没有则空列表。
	 */
	public List<TypeSymbol> getTopLevelDecls(String sourceName){
		List<TypeSymbol> l=topLevelDeclsBySource.get(sourceName);
		return l==null?Collections.emptyList():l;
	}
	/**
	 * 按符号声明节点切换到它所在的源文件。
	 * <p>
	 * 按符号遍历（{@code getAllTypes()} / {@code getAllFunctions()} …）时没有"当前文件"
	 * 的自然来源，而签名里的类型名要按声明文件解析（非 public 类型只在该文件可见），
	 * 所以在循环体内用声明节点回溯作用域链得到源文件。
	 * 拿不到（声明为空 / 不在任何 SourceScope 下）时保持原上下文不变。
	 */
	public void enterDeclaration(ASTNode decl){
		if(decl==null) return;
		for(yzrilyzr.niuuu.scope.Scope s=decl.scope;s!=null;s=s.getParent()){
			if(s instanceof yzrilyzr.niuuu.scope.SourceScope){
				currentSource=((yzrilyzr.niuuu.scope.SourceScope)s).srcPath;
				return;
			}
		}
	}
	public FunctionSymbol defineFunction(String mangledName,ASTNode decl){
		FunctionSymbol f=defineFunction(mangledName);
		f.declaration=decl;
		return f;
	}
	// 顶层函数
	public FunctionSymbol defineFunction(String mangledName){
		FunctionSymbol f=new FunctionSymbol(mangledName);
		f.ownerModule=moduleName;
		functions.put(mangledName,f);
		return f;
	}
	public VariableSymbol defineGlobal(String mangledName,String originalName,String typeName,ASTNode decl){
		VariableSymbol v=defineGlobal(mangledName,originalName,typeName);
		v.declaration=decl;
		return v;
	}
	// 全局变量
	public VariableSymbol defineGlobal(String mangledName,String originalName,String typeName){
		VariableSymbol v=new VariableSymbol(mangledName,typeName);
		v.originalName=originalName;
		globals.put(mangledName,v);
		globalsByOriginalName.computeIfAbsent(originalName,k->new ArrayList<>()).add(v);
		return v;
	}
	// ---------- 外部依赖符号注册（跨模块） ----------
	/**
	 * 注册依赖模块的导出函数。冲突（本模块已有同名 originalName）时跳过（本模块优先）。
	 * 同一依赖模块的同名**重载**（print(int32)/print(String)...）全部注册：
	 * 只按 originalName 去重会把后注册的重载当"遮蔽"丢掉 → 主项目所有调用都解析成
	 * 第一个重载（print(String)），把 int/long 值当字符串指针 → 运行期崩溃。
	 * 注册后 ownerModule=fromModule，IR 生成时据此走跨模块调用。
	 */
	public FunctionSymbol registerExternalFunction(String originalName,String fromModule,FunctionSymbol src){
		for(FunctionSymbol f: functions.values()){
			if(originalName.equals(f.originalName)){
				// 同一外部模块的兄弟重载：不遮蔽，继续注册（mangled 名去重）。
				boolean sameExternalModule=f.ownerModule!=null&&f.ownerModule.equals(fromModule)&&!f.ownerModule.equals(moduleName);
				if(!sameExternalModule){
					return f;   // 本模块优先；不同依赖模块间的同名符号首个注册者优先
				}
			}
		}
		FunctionSymbol f=new FunctionSymbol(src.name);
		f.originalName=originalName;
		f.ownerModule=fromModule;
		f.ownerType=src.ownerType;
		f.returnType=src.returnType;
		f.isStatic=src.isStatic;
		f.isExported=src.isExported;
		f.declaration=src.declaration;   // 模板源码随摘要携带（COMDAT：使用方实例化）
		// ★ 模板参数必须随符号跨模块复制，否则使用方把模板方法当成普通方法，
		//   重载解析匹配失败、AOT 单态化也不执行（System.arraycopy<T> 曾因此报"无兼容重载"）
		f.templateParams.addAll(src.templateParams);
		f.templateConstraints.putAll(src.templateConstraints);   // 约束也随符号跨模块传递
		// ★ 实例标记随符号跨模块复制（C-139，与 copyMethods 同口径）：顶层模板实例
		//   （mono 生成的自由函数实例）丢了 isTemplateInstance/templateSubst/astSpecialized，
		//   使用方会把它当普通函数或未具体化模板，独立 VM 加载时同样解析不到。
		f.templateSubst=src.templateSubst!=null?new java.util.HashMap<>(src.templateSubst):null;
		f.isTemplateInstance=src.isTemplateInstance;
		f.astSpecialized=src.astSpecialized;
		for(ParamSymbol p: src.params){
			f.addParam(p.name,p.typeName,p.hasDefault);
			f.params.get(f.params.size()-1).isVarArg=p.isVarArg;
		}
		FunctionSymbol existing=functions.get(f.name);
		if(existing!=null) return existing;   // 完全同名（mangled）去重
		functions.put(f.name,f);
		return f;
	}
	/**
	 * 注册依赖模块的导出类型（含成员符号——字段/方法/静态成员）。
	 * 冲突（本模块已有同名类型）时跳过。
	 */
	public void registerExternalType(TypeSymbol src){
		if(types.containsKey(src.name)){
			types.get(src.name);
			return;
		}
		TypeSymbol t=new TypeSymbol(src.name);
		t.fromModule=src.fromModule;
		t.isInterface=src.isInterface;
		t.isStruct=src.isStruct;
		t.isEnum=src.isEnum;
		t.isExported=src.isExported;
		// typealias：必须把别名目标一起带过来，否则依赖方 getTypeRaw(alias) 看不到
		// aliasTarget（导出 typealias 后成员访问/展开都会失败）。
		t.aliasTarget=src.aliasTarget;
		t.size=src.size;
		// 结构体布局必须整份带过来：IR 的 structSizeOf / 字段偏移都读 typeLayout，
		// 只带 size 会让依赖方退回默认 8 字节，值拷贝/返回值按错误大小截断。
		t.typeLayout=src.typeLayout;
		t.enumValueType=src.enumValueType;
		t.interfaces.addAll(src.interfaces);
		t.templateParams.addAll(src.templateParams);
		t.templateConstraints.putAll(src.templateConstraints);
		copyFields(src.fields,t.fields);
		copyFields(src.staticFields,t.staticFields);
		copyFields(src.staticConsts,t.staticConsts);
		copyMethods(src.methods,t.methods);
		copyMethods(src.staticMethods,t.staticMethods);
		types.put(t.name,t);
	}
	private static void copyFields(Map<String,FieldSymbol> from,Map<String,FieldSymbol> to){
		for(Map.Entry<String,FieldSymbol> e: from.entrySet()){
			FieldSymbol fs=e.getValue();
			FieldSymbol nf=new FieldSymbol(fs.name,fs.typeName);
			nf.isPublic=fs.isPublic;
			nf.sourceName=fs.sourceName;
			nf.isStatic=fs.isStatic;
			nf.isConst=fs.isConst;
			nf.offset=fs.offset;
			nf.isMutable=fs.isMutable;
			// ★ 字段默认初始化器（`var x: T = expr;`）挂在 declaration 上。
			//   IR 的 emitFieldDefaults 在 `new T(...)` 处读它；以前跨模块复制字段
			//   丢了 declaration，导致依赖模块的字段默认值（如 Thread.stackSize）
			//   始终为 0。与 copyMethods 同口径，必须随摘要携带。
			nf.declaration=fs.declaration;
			// ★ 枚举成员/静态常量的编译期值必须随跨模块复制：否则使用方模块
			//   hasConstValue=false → genMemberRead 退化成读 rw 槽（未初始化=0），
			//   跨模块枚举引用值错（实测 StringEncoding.UTF8 应为 1 却传 0，
			//   String.toByte 走 null 分支返回 null → null.length 崩 / CPP 提前 HALT）。
			nf.hasConstValue=fs.hasConstValue;
			nf.constValue=fs.constValue;
			nf.hasConstString=fs.hasConstString;
			nf.constStringValue=fs.constStringValue;
			to.put(e.getKey(),nf);
		}
	}
	private static void copyMethods(Map<String,FunctionSymbol> from,Map<String,FunctionSymbol> to){
		for(Map.Entry<String,FunctionSymbol> e: from.entrySet()){
			FunctionSymbol fs=e.getValue();
			FunctionSymbol nf=new FunctionSymbol(fs.name);
			nf.originalName=fs.originalName;
			nf.ownerModule=fs.ownerModule;
			nf.ownerType=fs.ownerType;
			nf.returnType=fs.returnType;
			nf.isStatic=fs.isStatic;
			nf.isPublic=fs.isPublic;
			nf.sourceName=fs.sourceName;
			nf.isExported=fs.isExported;
			nf.isNative=fs.isNative;
			nf.declaration=fs.declaration;   // 模板方法源码随摘要携带（COMDAT：使用方实例化）
			nf.templateParams.addAll(fs.templateParams);   // ★ 模板参数随成员复制（跨模块模板方法）
			nf.templateConstraints.putAll(fs.templateConstraints);
			// ★ 模板实例方法的替换表必须随成员复制：std 物化的 Array<int32>.fill 等实例
			//   方法靠 templateSubst 把体内的原始模板参数（arr: T* 的 T）替换成实例实参。
			//   丢了它，使用方模块具体化实例时无从替换体内的原始模板参数
			//   → 下标访问按未知元素类型退化 8 字节跨步读写 → Array<int> 越界写坏堆
			//   （实测 fill(1) 后 [0,1,0,1,...] + fault trap + Heap allocation failed）。
			nf.templateSubst=fs.templateSubst!=null?new java.util.HashMap<>(fs.templateSubst):null;
			nf.isTemplateInstance=fs.isTemplateInstance;   // 实例标记随成员复制（不参与重载解析）
			// ★ AST 具体化标记也必须随成员复制（C-139）：std 里 mono/S3.0 已具体化的实例
			//   （astSpecialized=true，体里没有 T/E），拷到使用方后丢了标志 → 使用方把它
			//   当「未具体化」，要么重做一遍具体化，要么（没有本地副本时）按
			//   跨模块导入发调用 —— 而定义模块不导出实例 → 独立 VM「Failed to resolve import」。
			nf.astSpecialized=fs.astSpecialized;
			for(ParamSymbol p: fs.params){
				nf.addParam(p.name,p.typeName,p.hasDefault);
				nf.params.get(nf.params.size()-1).isVarArg=p.isVarArg;
			}
			to.put(e.getKey(),nf);
		}
	}
	/**
	 * 注册依赖模块的导出全局变量（冲突时跳过）。
	 */
	public void registerExternalGlobal(VariableSymbol src){
		for(VariableSymbol v: globals.values()){
			if(src.originalName!=null&&src.originalName.equals(v.originalName)){
				return;
			}
		}
		VariableSymbol v=new VariableSymbol(src.name,src.typeName);
		v.originalName=src.originalName;
		v.fromModule=src.fromModule;
		v.isPublic=src.isPublic;
		v.isConst=src.isConst;
		v.isExported=src.isExported;
		globals.put(v.name,v);
		globalsByOriginalName.computeIfAbsent(v.originalName,k->new ArrayList<>()).add(v);
	}
	public JsonObject toJson(){
		return JsonObject.of("moduleName",moduleName,"types",types,"functions",functions,"globals",globals,"imports",imports,"globalsByOriginalName",
							 globalsByOriginalName);
	}
}