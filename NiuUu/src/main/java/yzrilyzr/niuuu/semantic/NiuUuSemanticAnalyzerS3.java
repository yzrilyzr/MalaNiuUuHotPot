package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.util.*;

import static yzrilyzr.mala.CodeUtil.sizeOfPrimitiveType;
import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.semantic.SemanticUtil.*;

/**
 * S3 —— 对象布局
 * <p>
 * 三件事：
 * <ol>
 *   <li>为每个非模板、非接口类型计算字段偏移</li>
 *   <li>实例化所有被字段引用的模板类型并补算布局</li>
 *   <li>校验所有类型的 size 与 typeLayout.size 一致</li>
 * </ol>
 * 只需要符号表，不需要 AST。
 * <p>
 * 	 对象布局为：{
 * 	 u64 __strong_ref;
 * 	 u64 __weak_ref;
 * 	 u64 __class_meta_ptr;
 * 	 ...UserDef
 *     }
 * <p>
 * 	 class_meta{
 * 	 u64 type_id
 * 	 u64[4] interface_implement_mask
 *     }
 * 	 <p>
 * 	 vtable{
 * 	 <p>
 *     }
 */
public class NiuUuSemanticAnalyzerS3{
	final StdTranslateDict dict;
	private final NiuUuSymbolTable symbolTable;
	/**
	 * AST 根：用于扫描函数体内的模板类型引用（局部变量声明、new 表达式等），
	 * 否则 `var s: Array&lt;Box&gt; = new Array&lt;Box&gt;(2);` 这种只在函数体里出现的
	 * 模板实例不会被单态化，析构调用会落到模板名（未生成代码）→ 链接成 0。
	 */
	private final java.util.ArrayList<yzrilyzr.niuuu.parser.NiuUuASTRoot> astRoots;
	/**
	 * 正在物化的模板实例：防 `HashSet<E>` 的 addAll(HashSet<E>) 签名自引用递归。
	 */
	private final Set<String> materializingInstances=new HashSet<>();
	public NiuUuSemanticAnalyzerS3(MalaProjectCompiler compiler,
								   NiuUuSymbolTable symbolTable){
		this(compiler,symbolTable,null);
	}
	public NiuUuSemanticAnalyzerS3(MalaProjectCompiler compiler,
								   NiuUuSymbolTable symbolTable,
								   java.util.ArrayList<yzrilyzr.niuuu.parser.NiuUuASTRoot> astRoots){
		this.dict=compiler.project.stdDict;
		this.symbolTable=symbolTable;
		this.astRoots=astRoots;
	}
	public void analyze(){
		layoutTypes();
		verifyLayouts();
	}
	/**
	 * IR 阶段按模板函数实例的实参替换表补物化类型实例（如模板形参 `Array<T>` →
	 * 实例 `Array<int64>`）。S3 扫描模板体时只能看到 `Array<T>`（含模板参数，不物化），
	 * 所以模板函数实例化后必须把签名里的具体实例补上，否则 Array 实例方法查不到。
	 */
	public void ensureTemplateType(String typeName){
		instantiateInType(typeName);
	}
	/**
	 * 扫描**模板实例方法体**（S3.0 ClassSpecializer 深拷贝出的具体 AST）里出现的模板类型，
	 * 物化其中还没登记的实例。
	 * <p>
	 * {@link #instantiateTemplatesInBodies()} 只扫 astRoots，扫不到模板实例方法体里克隆出的
	 * {@code new BoxIterator<int32>}（它藏在 Box<int32>.iterator() 的方法体里）。结果 IR 的
	 * constructTypeNameOf 查不到 BoxIterator<int32>，回退到模板本体名 BoxIterator → ClassMeta
	 * 引用指向"定义模块的模板本体"（纯模板库不生成）→ 链接期 failed to resolve import。
	 * <p>
	 * 返回本次新物化的实例数量，调用方迭代到稳定（新实例的方法体又要再跑一次 ClassSpecializer）。
	 */
	public int materializeInstanceBodyTypes(){
		int[] added={0};
		for(TypeSymbol owner: new ArrayList<>(symbolTable.getAllTypes())){
			if(owner==null||owner.name==null||!owner.name.contains("<")) continue;
			scanInstanceBodies(owner,added);
		}
		return added[0];
	}
	private void scanInstanceBodies(TypeSymbol owner,int[] added){
		List<FunctionSymbol> methods=new ArrayList<>();
		methods.addAll(owner.methods.values());
		methods.addAll(owner.staticMethods.values());
		for(FunctionSymbol m: methods){
			if(m==null||m.declaration==null) continue;
			yzrilyzr.niuuu.parser.ASTNode body=null;
			if(m.declaration instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl fd) body=fd.code;
			else if(m.declaration instanceof yzrilyzr.niuuu.parser.nodes.ConstructorFuncDecl cd) body=cd.code;
			else if(m.declaration instanceof yzrilyzr.niuuu.parser.nodes.DestructorFuncDecl dd) body=dd.code;
			if(body==null) continue;
			Set<String> before=new HashSet<>();
			for(TypeSymbol t: symbolTable.getAllTypes()) if(t!=null&&t.name!=null) before.add(t.name);
			body.visit(node->{
				if(node instanceof yzrilyzr.niuuu.parser.nodes.TypeInfo ti){
					String name=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti);
					if(name!=null&&name.contains("<")) instantiateInType(name);
				}
				return true;
			});
			for(TypeSymbol t: symbolTable.getAllTypes()){
				if(t!=null&&t.name!=null&&!before.contains(t.name)) added[0]++;
			}
		}
	}
	// ============================================================
	// 布局计算
	// ============================================================
	private void layoutTypes(){
		// 第一遍：非模板、非接口类型算布局
		for(TypeSymbol t: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(t.declaration);
			if(t.isInterface) continue;
			if(!t.templateParams.isEmpty()) continue;
			computeLayout(t,new HashSet<>());
		}
		// 第二遍：实例化所有被字段引用的模板类型
		for(TypeSymbol t: new ArrayList<>(symbolTable.getAllTypes())){
			symbolTable.enterDeclaration(t.declaration);
			instantiateTemplatesInFields(t);
		}
		// 第三遍：实例化函数签名（参数/返回类型）与全局变量引用的模板类型
		instantiateTemplatesInSignatures();
		// 第三·五遍：函数体内出现的模板类型（局部变量 / new / cast 等）
		instantiateTemplatesInBodies();
		// 第三·六遍：typealias 目标引用的模板实例（malabehavior「模板」：
		// `typealias VectorF = Vector<float>;` 声明本身即触发单态化，即使从未使用）
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t.aliasTarget!=null&&t.aliasTarget.contains("<")) instantiateInType(t.aliasTarget);
		}
		// 第四遍：**补齐所有已实例化模板类型的布局**
		// （模板实例也可能只出现在局部变量声明里，前几遍不会为它算布局，
		//   否则字段偏移 f.offset 一直是 -1，访问会退化成硬编码偏移）
		for(TypeSymbol t: new ArrayList<>(symbolTable.getAllTypes())){
			symbolTable.enterDeclaration(t.declaration);
			if(t.isInterface||t.typeLayout!=null) continue;
			if(!t.templateParams.isEmpty()) continue;
			computeLayout(t,new HashSet<>());
		}
	}
	/**
	 * 扫描所有 AST 里出现的 TypeInfo（局部变量声明、new、cast、参数、字段…），
	 * 为其中的模板实例做 AOT 单态化 + 布局。
	 */
	private void instantiateTemplatesInBodies(){
		if(astRoots==null) return;
		for(yzrilyzr.niuuu.parser.NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.visit(node->{
				if(node instanceof yzrilyzr.niuuu.parser.nodes.TypeInfo ti){
					String name=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti);
					if(name!=null&&name.contains("<")) instantiateInType(name);
				}
				return true;
			});
		}
	}
	private void instantiateTemplatesInSignatures(){
		for(FunctionSymbol fn: new ArrayList<>(symbolTable.getAllFunctions())){
			symbolTable.enterDeclaration(fn.declaration);
			instantiateInType(fn.returnType);
			for(ParamSymbol p: fn.params) instantiateInType(p.typeName);
		}
		for(VariableSymbol v: new ArrayList<>(symbolTable.getAllGlobals())){
			symbolTable.enterDeclaration(v.declaration);
			instantiateInType(v.typeName);
		}
	}
	private void instantiateInType(String typeName){
		if(typeName==null||!typeName.contains("<")) return;
		for(String inst: extractTemplateInstances(typeName)){
			TypeSymbol existing=symbolTable.getType(inst);
			if(existing!=null&&existing.typeLayout!=null) continue;
			TypeSymbol newType=materializeTemplateInstance(inst);
			if(newType!=null){
				computeLayout(newType,new HashSet<>());
			}
		}
	}
	// ============================================================
	// 布局一致性校验
	// ============================================================
	private void verifyLayouts(){
		for(TypeSymbol t: symbolTable.getAllTypes()){
			symbolTable.enterDeclaration(t.declaration);
			if(t.typeLayout==null) continue;
			if(t.size!=t.typeLayout.size){
				error("类型 "+t.name+" 的布局与缓存不一致（size="+t.size
					  +" vs layout.size="+t.typeLayout.size+"）",null);
			}
		}
	}
	private TypeLayout computeLayout(TypeSymbol t,Set<String> visiting){
		if(t==null) return null;
		if(t.typeLayout!=null) return t.typeLayout;
		if(t.isInterface) return null;
		if(visiting.contains(t.name)){
			error("类型 "+t.name+" 的字段布局存在循环依赖（自引用必须是 A* 而不是 A）",null);
			return null;
		}
		visiting.add(t.name);
		TypeLayout layout=new TypeLayout();
		layout.headerSize=t.isStruct?0:24;
		layout.fieldOffsets=new LinkedHashMap<>();
		int offset=layout.headerSize;
		for(FieldSymbol f: t.fields.values()){
			if(f.isStatic) continue;
			int size=sizeOfFieldType(f.typeName,t,visiting);
			// malabehavior「结构体布局」：字段间 4 字节对齐，结构体整体 8 字节对齐
			offset=alignUp(offset,4);
			layout.fieldOffsets.put(f.name,offset);
			f.offset=offset;
			offset+=size;
		}
		layout.size=alignUp(offset,8);
		layout.alignment=8;
		layout.isComplete=true;
		t.typeLayout=layout;
		t.size=layout.size;
		visiting.remove(t.name);
		return layout;
	}
	// ============================================================
	// 模板实例化
	// ============================================================
	private void instantiateTemplatesInFields(TypeSymbol t){
		if(t==null||t.isInterface) return;
		for(FieldSymbol f: t.fields.values()){
			String typeName=f.typeName;
			if(typeName==null) continue;
			if(!typeName.contains("<")) continue;
			for(String inst: extractTemplateInstances(typeName)){
				TypeSymbol existing=symbolTable.getType(inst);
				if(existing!=null&&existing.typeLayout!=null) continue;
				TypeSymbol newType=materializeTemplateInstance(inst);
				if(newType!=null){
					computeLayout(newType,new HashSet<>());
				}
			}
		}
	}
	private int sizeOfFieldType(String typeName,TypeSymbol owner,Set<String> visiting){
		if(typeName==null||typeName.isEmpty()) return 8;
		if(typeName.endsWith("*")) return 8;
		if(owner!=null&&owner.templateParams.contains(typeName)) return 8;
		String base=stripGenerics(typeName);
		if(base==null||base.isEmpty()) return 8;
		int siz=sizeOfPrimitiveType(base);
		if(siz!=-1) return siz;
		// 值语义 struct 字段：必须用它**自己的布局大小**，否则含 struct 字段的类型布局会算错。
		// 实测（本轮 24/25）：闭包结构体 {v: CsVec2(16 字节), __fn} 被算成 {v@0(8), __fn@8}
		// —— `__fn` 的偏移直接盖掉 `v.s`，捕获的 struct 被截断成 8 字节（值拷贝语义失效）。
		TypeSymbol ft=symbolTable.getType(base);
		if(ft!=null&&ft.isStruct&&!visiting.contains(base)){
			TypeLayout fl=computeLayout(ft,visiting);
			if(fl!=null&&fl.size>0) return fl.size;
		}
		return 8;
	}
	private TypeSymbol materializeTemplateInstance(String instanceName){
		if(materializingInstances.contains(instanceName)){
			return symbolTable.getType(instanceName);   // 正在物化：返回已登记的占位类型
		}
		int lt=instanceName.indexOf('<');
		int gt=instanceName.lastIndexOf('>');
		if(lt<0||gt<=lt) return null;
		String templateName=instanceName.substring(0,lt);
		String argsStr=instanceName.substring(lt+1,gt);
		TypeSymbol template=symbolTable.getType(templateName);
		if(template==null){
			// 模板声明在别的源文件（非 public）：RangeIterator.mala 的
			// `new Range<int>` 实例化时其继承子句 Iterable<T> 要替换为 Iterable<int>
			// 并 materialize —— Iterable 声明在 ICollection.mala（非 public），
			// 按文件可见性解析不到，用「模块内唯一同名」兜底
			template=symbolTable.lookupTypeModuleUnique(templateName);
		}
		if(template==null) return null;
		List<String> args=splitTopLevel(argsStr);
		if(args.size()!=template.templateParams.size()) return null;
		// 实参里出现模板参数名（如 Array<T>）说明这是模板体内的泛型引用，不是具体实例
		for(String a: args){
			if(template.templateParams.contains(a)) return null;
			// 宏式替换语义：实参必须能解析成具体类型（基本类型 / 已声明类型 / 依赖模块类型）。
			// 否则它也是某个外层模板的形式参数（如 Range<T> 继承子句里的 Iterable<T>，
			// instantiateTemplatesInBodies 扫 TypeInfo 时会扫到）—— 物化它会产生名为
			// `Iterable<T>` 的假实例，IR 还会为它生成一份形式泛型代码（hasNext 解析失败）
			if(!isConcreteTypeArg(a)) return null;
		}
		// 模板参数约束（malabehavior「模板泛型」）：拿到具体实参时才校验
		String bad=yzrilyzr.niuuu.semantic.TemplateConstraints.check(symbolTable,
																	 template.templateConstraints,new ArrayList<>(template.templateParams),args,
																	 "类型模板 "+templateName+"<"+String.join(", ",template.templateParams)+">");
		if(bad!=null) error("[模板约束] "+bad+"（实例化 "+instanceName+"）",template.declaration);
		TypeSymbol instance=symbolTable.defineType(instanceName);
		materializingInstances.add(instanceName);
		instance.isStruct=template.isStruct;
		// 模板来自依赖模块（项目依赖）：实例继承外部标记，
		// 其方法实现不在本模块（VTable 槽按外部类型处理，跨模块模板方法后续支持）
		instance.fromModule=template.fromModule;
		// 接口的实例化仍然是**接口**。以前这里硬写成 false，导致 `b.giGet()`（b 的静态类型是
		// `GiBox<int>`）不走接口虚分派，而是按"模板实例的普通方法"直调
		// `i_m_GiBox<int32>_...` —— 那个函数不会生成代码 → 调用拿到垃圾值（本轮 26）。
		instance.isInterface=template.isInterface;
		instance.isExported=template.isExported;
		Map<String,String> subst=new HashMap<>();
		int idx=0;
		for(String param: template.templateParams){
			// enum 模板实参展开为其值类型（默认 int32）：ArrayList<Track>(Track:int)
			// 生成的代码与 ArrayList<int32> 等价，get() 不能再返回 enum 引用类型
			// （否则 __rel$obj(Track) 无匹配重载）。
			subst.put(param,symbolTable.expandEnumValueType(args.get(idx++)));
		}
		for(Map.Entry<String,FieldSymbol> e: template.fields.entrySet()){
			FieldSymbol src=e.getValue();
			FieldSymbol dst=instance.defineField(src.name,substituteType(src.typeName,subst));
			dst.isStatic=src.isStatic;
		}
		// 继承子句也要复制（含模板实参替换）：`class Box<T>:Iterable<T>` 的实例 `Box<int>`
		// 必须照样登记 `Iterable`，否则 VTable 里没有它的槽位 → `InterfaceSlotTable.base`
		// 找不到 → 以前静默按 0 分派（本轮 26 改成显式报错）。
		for(String parent: template.interfaces){
			String inst=substituteType(parent,subst);
			if(inst!=null&&!inst.isEmpty()&&!instance.interfaces.contains(inst)){
				instance.interfaces.add(inst);
			}
			// 父接口的**实例**（Iterable<int32>）也要 materialize：InterfaceSlotTable、
			// 链接器的实例默认实现查找（i_m_Iterable<int32>_...）都按原始名（带实参）
			// getType —— 只登记字符串不建类型符号会报「接口不存在」
			if(inst!=null&&inst.contains("<")){
				materializeTemplateInstance(inst);
			}
		}
		// AOT 单态化：复制方法 / 构造 / 析构 / 静态方法符号（mangle 带实例名，参数类型 T→实例参数）
		copyInstanceMethods(template,instance,instanceName,subst,template.methods,false);
		copyInstanceMethods(template,instance,instanceName,subst,template.staticMethods,true);
		// 复制后的方法签名里引用的模板实例（如 iterator(): Iterator<E> → Iterator<int32>）
		// 也要 materialize —— 否则实例接收者（_it.hasNext()）解析不到方法。
		// instantiateTemplatesInSignatures 在这里之前跑过，覆盖不到后面才出现的实例
		for(FunctionSymbol m: instance.methods.values()){
			if(m==null) continue;
			instantiateInType(m.returnType);
			for(ParamSymbol p: m.params) instantiateInType(p.typeName);
		}
		materializingInstances.remove(instanceName);
		return instance;
	}
	/**
	 * 模板实参是否为可解析的具体类型（宏式替换语义）：
	 * 基本类型 / 指针 / 本模块或依赖模块已声明的类型。解析不到 = 形式泛型引用。
	 */
	private boolean isConcreteTypeArg(String a){
		if(a==null||a.isEmpty()) return false;
		String base=stripGenerics(a);
		if(base==null||base.isEmpty()) return false;
		if(base.endsWith("*")) base=base.substring(0,base.length()-1).trim();
		if(yzrilyzr.mala.CodeUtil.isPrimitiveType(base)) return true;
		if(symbolTable.getType(base)!=null) return true;
		return symbolTable.lookupTypeModuleUnique(base)!=null;
	}
	private void copyInstanceMethods(TypeSymbol template,TypeSymbol instance,String instanceName,Map<String,String> subst,Map<String,FunctionSymbol> srcTable,
									 boolean isStatic){
		for(Map.Entry<String,FunctionSymbol> e: srcTable.entrySet()){
			FunctionSymbol src=e.getValue();
			String instMangle=instanceMethodMangle(src.name,template.name,instanceName,subst);
			FunctionSymbol dst=isStatic
					?instance.defineStaticMethod(instMangle,src.declaration)
					:instance.defineMethod(instMangle,src.declaration);
			dst.originalName=src.originalName;
			// COMDAT：模板实例方法由使用方生成代码 → ownerModule 归使用方（本模块），
			// 不继承模板的依赖模块（否则调用被误判为跨模块）
			dst.ownerModule=null;
			dst.ownerType=instanceName;
			dst.returnType=substituteType(src.returnType,subst);
			dst.isNative=src.isNative;
			dst.isStatic=src.isStatic;
			dst.templateSubst=new HashMap<>(subst);
			// ★ 成员模板方法（`class Box<T>{ fn twice<U>(a:U):U }`）：实例方法保留**方法级**
			//   模板参数，否则 `bx.twice<int>(5)` 在 IR 里被当成普通方法，不做单态化 →
			//   调用静默丢失（实测 print(bx.twice<int>(5)) 什么都不打）。
			dst.templateParams.addAll(src.templateParams);
			dst.templateConstraints.putAll(src.templateConstraints);
			for(ParamSymbol p: src.params){
				dst.addParam(p.name,substituteType(p.typeName,subst),p.hasDefault,p.declaration);
				dst.params.get(dst.params.size()-1).isVarArg=p.isVarArg;
			}
		}
	}
	/**
	 * 模板方法 mangle → 实例方法 mangle：
	 * 把类名段（c_m_Array_ / c_init_Array_ / c_dsty_Array）替换为实例名，
	 * 再把方法签名里的模板参数名（T）替换为实例实参。
	 */
	private String instanceMethodMangle(String srcMangle,String templateName,String instanceName,
										Map<String,String> subst){
		String m=srcMangle;
		String prefix="_"+templateName;
		int idx=m.indexOf(prefix);
		if(idx>=0){
			m=m.substring(0,idx)+"_"+instanceName+m.substring(idx+prefix.length());
		}
		// ★ 模板参数替换只能作用于**方法签名段**（最后一个 `_f_` 之后），且必须按标识符
		//   边界匹配。早先对整串做 `m.replace("T","int32")`，把类名段与源文件路径里的
		//   同名字母一起替换掉了 —— 产物实证：`class TplBox<T>` 的实例名变成
		//   `int32plBox<int32>`、源文件 `testlang/TemplateTest` 变成
		//   `testlang/int32emplateint32est`（见 MyMalaProject.asm）。全链路都走这一条
		//   替换，所以链接对得上、测试也能过，但类名/文件名被污染后极易和真实类型撞名
		//   （模板参数取 `K`/`V`/`E` 这类常见字母时更糟），产物也不可读。
		int sig=m.lastIndexOf("_f_");
		if(sig<0) return m;
		String head=m.substring(0,sig);
		String tail=m.substring(sig);
		for(Map.Entry<String,String> s: subst.entrySet()){
			String k=s.getKey();
			if(k==null||k.isEmpty()) continue;
			tail=tail.replaceAll("(?<![A-Za-z0-9_])"+java.util.regex.Pattern.quote(k)
								 +"(?![A-Za-z0-9_])",
								 java.util.regex.Matcher.quoteReplacement(s.getValue()));
		}
		return head+tail;
	}
}