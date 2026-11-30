package yzrilyzr.niuuu.linker;
import yzrilyzr.hotpot.module.ExportEntry;
import yzrilyzr.hotpot.module.GlobalDataEntry;
import yzrilyzr.hotpot.module.RelocationEntry;
import yzrilyzr.hotpot.module.VMModuleBuilder;
import yzrilyzr.hotpot.module.info.ExportInfo;
import yzrilyzr.hotpot.module.info.RelocationInfo;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.debug.DebugInfo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.ValueDeclarator;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 链接器 —— 把多个 NiuUuObjectFile 合并成一个 .vmm 文件
 * <p>
 * 职责：
 * 1. 分配每个函数在 code 段中的偏移
 * 2. 分配全局变量在 rw 段中的偏移
 * 3. 合并 code 段，应用重定位（把符号引用填成真实偏移）
 * 4. 构建导出/导入表
 * 5. 输出带 AES 加密的 .vmm 文件
 */
public class NiuUuLinker{
	/**
	 * resolveSymbol 的哨兵：跨模块 rodata 引用已在内部注册 import + reloc，无需写字节
	 */
	private static final long RESOLVE_DONE=-1;
	final StdTranslateDict dict;
	private final MalaProjectCompiler compiler;
	private final List<NiuUuObjectFile> objects;
	private final NiuUuSymbolTable symbolTable;
	private final VMModuleBuilder vmModuleBuilder;
	/**
	 * 重定位实际引用的导入表索引（pruneImports 只保留这些条目）
	 */
	private final java.util.Set<Integer> usedImportIdx=new java.util.HashSet<>();
	private int entryPoint=-1;
	/**
	 * 模块卸载入口（_module_unload_）的 code 偏移，-1 表示没有。
	 */
	private int unloadEntryPoint=-1;
	/**
	 * 模块入口函数的 mangled 名（= AST Lowering 合成的 `_module_load_`）。
	 * <p>
	 * 由项目层在链接前设置：链接器按**身份**取入口点与导出名，不按函数名字面量猜。
	 * 导出名固定为 {@code _module_load_}（VM/依赖方按裸名查），但那是"模块初始化入口"
	 * 这个对外约定，与函数在模块内部叫什么无关。
	 */
	private String moduleEntryFunction;
	/**
	 * 模块代码总大小（= HALT 指令在 code 段中的偏移）
	 */
	private int moduleEndOffset=-1;
	// ============================================================
	// 入口
	// ============================================================
	/**
	 * B.16 接口全局槽位表（生成 VTable / InterfaceSlot 用）
	 */
	private yzrilyzr.niuuu.InterfaceSlotTable interfaceSlots;
	public NiuUuLinker(MalaProjectCompiler compiler,List<NiuUuObjectFile> objects,NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict;
		this.compiler=compiler;
		this.objects=objects;
		this.symbolTable=symbolTable;
		// 链接是模块级视角：没有"当前源文件"。清掉语义分析/IR 阶段留下的文件上下文，
		// 否则非 public 类型会按上一个文件的可见性解析（接口名 / 字段类型名在链接期
		// 还要按名字回查符号表，如 VTable 填槽、fieldTypeId）
		symbolTable.currentSource=null;
		vmModuleBuilder=new VMModuleBuilder(compiler.instruction);
		vmModuleBuilder.setModuleName(compiler.project.name);
	}
	private static List<String> slotArgTypes(String[] parts){
		List<String> out=new ArrayList<>();
		if(parts==null) return out;
		out.addAll(Arrays.asList(parts).subList(2,parts.length));
		return out;
	}
	private static boolean looksTemplateType(String t){
		if(t==null||t.isEmpty()) return false;
		return java.util.regex.Pattern.compile("\\b[A-Z]\\b").matcher(t).find();
	}
	/**
	 * native 符号（宿主注册）：isNative 标记，或名字以 vm_ 开头（依赖模块侧标记可能不传递）
	 */
	private static boolean isNativeSymbol(FunctionSymbol fn){
		if(fn.isNative) return true;
		String nm=fn.originalName!=null?fn.originalName:fn.name;
		return nm.startsWith("vm_");
	}
	/**
	 * 跨模块符号的方法签名（参数类型列表）：{@code "(type1,type2)"}。
	 * 同名重载（如 StringBuilder.<init() / .<init(String) / .<init(int)）靠它区分，
	 * 导出表（export_map 按名字唯一）与 import 解析必须使用同一签名。
	 */
	private static String methodSig(FunctionSymbol m){
		return "("+String.join(",",m.argTypes())+")";
	}
	/**
	 * 从元数据常量名（"cm:T" / "vt:T" / "is:T" / "fi:T" / "cn:T" / "fn:T:f"）提取类型名。
	 * 非元数据常量返回 null。
	 */
	private static String metaConstTypeName(String constName){
		int colon=constName.indexOf(':');
		if(colon<=0) return null;
		String prefix=constName.substring(0,colon);
		String rest=constName.substring(colon+1);
		switch(prefix){
			case "cm":
			case "vt":
			case "is":
			case "fi":
			case "cn":
				return rest;
			case "fn":
				int c2=rest.indexOf(':');
				return c2>0?rest.substring(0,c2):null;
			default:
				return null;
		}
	}
	private static byte[] decodeBlob(String label){
		String token=label.substring(2);
		try{
			return java.util.Base64.getUrlDecoder().decode(token);
		}catch(IllegalArgumentException e){
			throw new RuntimeException("[段文件插入] 非法字节标签: "+label,e);
		}
	}
	/**
	 * 项目层告诉链接器：哪个函数是本模块的初始化入口（顶层语句合成的那个）。
	 */
	public void setModuleEntryFunction(String mangledName){
		this.moduleEntryFunction=mangledName;
	}
	public byte[] link(){
		try{
			assignCodeOffsets();
			// 模块级异常分发入口：trap_entry 指向编译器生成的 _trap_dispatch_ 段
			Integer trapOff=vmModuleBuilder.functionOffsets.get("_trap_dispatch_");
			if(trapOff!=null) vmModuleBuilder.setTrapEntry(trapOff);
			// B.16：类型元数据要在 code 偏移分配之后（VTable 槽填 code 偏移）、
			// 重定位解析之前（元数据标签要先注册好）生成
			generateTypeMeta();
			assignRwOffsets();
			// 跨模块符号（项目依赖）的 import 表必须在重定位解析前注册
			// （RELOC_CALL_MODULE 需要按 (module, symbol) 找 import 槽索引）
			registerImports();
			mergeAndRelocate();
			buildImportsExports();
			// 只保留重定位实际引用的导入表条目（外部类型全方法注册是"潜在"符号，
			// 大部分没有真实跨模块调用；残留未导出条目会让 VM resolveImports 失败）
			vmModuleBuilder.pruneImports(usedImportIdx);
			if(entryPoint>=0){
				vmModuleBuilder.setEntryPoint(entryPoint);
			}
			else{
				System.err.println("[Linker] 未找到模块入口函数 "
								   +moduleEntryFunction+"（顶层语句降级应合成它）");
			}
			if(unloadEntryPoint>=0) vmModuleBuilder.setUnloadEntryPoint(unloadEntryPoint);
			return vmModuleBuilder.build();
		}catch(Exception e){
			// 链接错误不能吞成 null（调用方后续 NPE「result.vmm is null」丢失原始错误）——
			// 直接抛，编译失败且错误链完整。
			e.printStackTrace();
			throw new RuntimeException("链接失败",e);
		}
	}
	/**
	 * 链接完成的明文段（未加密）。toByte 序列化时整份 vmm 才做 AES-GCM 加密，
	 * 这三段是加密前的原始字节码 / 只读数据 / 可写数据，供 out/log 的字节码 hex 日志。
	 */
	public byte[] getPlainCode(){return vmModuleBuilder.getCodeBytes();}
	public byte[] getPlainRodata(){return vmModuleBuilder.getRodataBytes();}
	public byte[] getPlainRwdata(){return vmModuleBuilder.getRwdataBytes();}
	// ============================================================
	// 1. 分配 code 段偏移
	// ============================================================
	private void assignCodeOffsets(){
		// ★ code 偏移 0 保留：VTable 空槽的哨兵值是 0（B.16「槽空 → 调用返回 0」），
		//   分派把 fn==0 当空槽跳过。若某函数的真实偏移恰好是 0（模板实例方法常被排到
		//   objects 最前，如 Array<String>.toString），分派会把它误判为空槽 → valueOf 返回 null。
		//   从偏移 8 起分配，任何函数的偏移都 > 0，与空槽哨兵不再冲突。
		int offset=8;
		for(NiuUuObjectFile obj: objects){
			if(obj==null||obj.code==null) continue;
			vmModuleBuilder.functionOffsets.put(obj.functionName,offset);
			offset+=obj.code.length;
		}
	}
	// ============================================================
	// 2.5 B.16 类型元数据（ClassMeta / VTable / InterfaceSlot / FieldInfo）
	// ============================================================
	// ============================================================
	// 2. 分配 rw 段偏移（每个全局变量 8 字节）
	// ============================================================
	private void assignRwOffsets() throws IOException{
		for(VariableSymbol var: symbolTable.getAllGlobals()){
			// 顶层 const 且字面量初始化 → 编译期常量，放 rodata（不占 rw）
			if(var.fromModule!=null&&!var.fromModule.equals(symbolTable.getModuleName())) continue;
			if(isLiteralConst(var)) continue;
			long init=initialValueOf(var);
			int size=rwSizeOf(var);
			vmModuleBuilder.addRwSymbol(var.name,size,init);
		}
		// 类的静态字段（和顶层全局变量一样）
		// ★ 只分配**本模块拥有**的类型：外部依赖类型的静态字段槽在定义模块的 rw 段里，
		//   本模块再分配一份只会得到另一块内存（各模块 rw 段独立）——写入定义模块的槽、
		//   读本模块的槽 → 永远读到 0（System.out 跨模块为 null 的根因）。
		//   跨模块的静态字段读/写由 IR 降级成访问器调用（见 NiuUuIRGenerator
		//   emitStaticFieldAccessors / externalStaticFieldAccessor）。
		java.util.Map<String,java.util.Set<String>> depTypes=compiler.dependencyTypeNames();
		for(yzrilyzr.niuuu.symbol.TypeSymbol t: symbolTable.getAllTypes()){
			if(yzrilyzr.niuuu.TypeMeta.isExternallyOwned(t,symbolTable,depTypes)) continue;
			for(yzrilyzr.niuuu.symbol.FieldSymbol f: t.staticFields.values()){
				// 枚举成员/静态常量是 rodata 常量，不占 rw
				if(f.hasConstValue||f.hasConstString) continue;
				String label=yzrilyzr.niuuu.MangleUtil.mangleStaticField(t.runtimeName(),f.name);
				long init=0;
				if(f.declaration instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator){
					init=literalInitialValue(f.typeName,
											 ((yzrilyzr.niuuu.parser.nodes.ValueDeclarator)f.declaration).initializer);
				}
				// item A2.8：值语义 struct 静态字段按布局大小分配（否则只写前 8 字节，
				// 与顶层全局 struct 的 rwSizeOf 对齐）
				int fsize=8;
				if(f.typeName!=null){
					String fbase=stripGenerics(f.typeName);
					yzrilyzr.niuuu.symbol.TypeSymbol fts=symbolTable.getType(fbase);
					if(fts!=null&&fts.isStruct&&fts.typeLayout!=null) fsize=fts.typeLayout.size;
				}
				vmModuleBuilder.addRwSymbol(label,fsize,init);
			}
		}
	}
	/**
	 * 字面量初始化的顶层 const（编译期常量 → rodata，不进 rwdata）
	 */
	private boolean isLiteralConst(VariableSymbol var){
		if(var==null||!var.isConst) return false;
		if(!(var.declaration instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator)) return false;
		yzrilyzr.niuuu.parser.ASTNode init=
				((yzrilyzr.niuuu.parser.nodes.ValueDeclarator)var.declaration).initializer;
		if(init==null) return false;
		return switch(init.getType()){
			case LITERAL_NUMBER,LITERAL_BOOL,LITERAL_CHAR,VALUE_NULL -> true;
			default -> false;
		};
	}
	/**
	 * 字面量初始值（非字面量为 0，运行时初始化）
	 */
	private long literalInitialValue(String declaredType,yzrilyzr.niuuu.parser.ASTNode initExpr){
		return literalValueAs(declaredType,initExpr);
	}
	/**
	 * rw 段占用：struct 值语义全局变量按布局大小（16 字节对齐整体），其余标量/引用 8 字节。
	 */
	private int rwSizeOf(VariableSymbol var){
		if(var.typeName!=null){
			String base=stripGenerics(var.typeName);
			TypeSymbol ts=symbolTable.getType(base);
			if(ts!=null&&ts.isStruct&&ts.typeLayout!=null) return ts.typeLayout.size;
		}
		return 8;
	}
	/**
	 * 全局变量字面量初始值（供 rw 段填充）；
	 * new 表达式 / 引用等复杂初始化由模块入口函数（{@code _module_load_}）在运行时完成，此处为 0。
	 */
	private long initialValueOf(VariableSymbol var){
		ASTNode decl=var.declaration;
		if(decl instanceof ValueDeclarator){
			// C-56：按**声明类型**取位模式 —— `var d: double = 5;` 的静态初值是
			// 5.0 的 IEEE 位模式，不是整数 5（按位写进去运行期读成 0.000000）
			return literalValueAs(var.typeName,((ValueDeclarator)decl).initializer);
		}
		return 0;
	}
	/**
	 * 字面量按声明类型取静态初值位模式（C-56）。
	 * <p>
	 * 声明类型是 float32/float64 时做**数值转换**（整数 5 → 5.0 的 IEEE 位模式；
	 * float32 字面量 `1.5f` → float64 位模式）。其余口径不变：浮点字面量进浮点槽
	 * 用 literalBits（本就是 IEEE 位模式），整数字面量进整型槽取原值。
	 */
	private long literalValueAs(String declaredType,ASTNode initExpr){
		if(initExpr instanceof yzrilyzr.niuuu.parser.nodes.NumberLiteral){
			String lit=((yzrilyzr.niuuu.parser.nodes.NumberLiteral)initExpr).value;
			String target=declaredType!=null
					?yzrilyzr.mala.CodeUtil.normalizeTypeName(declaredType):null;
			String litType=yzrilyzr.mala.CodeUtil.literalTypeOf(lit);
			boolean intLit=!"float32".equals(litType)&&!"float64".equals(litType);
			if("float64".equals(target)){
				if(intLit){
					return Double.doubleToLongBits(
							(double)yzrilyzr.mala.CodeUtil.parseLongLiteral(lit));
				}
				if("float32".equals(litType)){
					return Double.doubleToLongBits(
							Float.parseFloat(yzrilyzr.mala.CodeUtil.stripLiteralSuffix(lit)));
				}
			}
			else if("float32".equals(target)&&intLit){
				return Integer.toUnsignedLong(Float.floatToIntBits(
						(float)yzrilyzr.mala.CodeUtil.parseLongLiteral(lit)));
			}
			try{
				return yzrilyzr.mala.CodeUtil.literalBits(lit);
			}catch(NumberFormatException e){
				// C-182：常量求值失败 → 编译错误，不再静默写 0
				throw new RuntimeException("[Linker] 常量字面量无法解析："+lit,e);
			}
		}
		if(initExpr instanceof yzrilyzr.niuuu.parser.nodes.BooleanLiteral){
			return ((yzrilyzr.niuuu.parser.nodes.BooleanLiteral)initExpr).value?1:0;
		}
		if(initExpr instanceof yzrilyzr.niuuu.parser.nodes.CharLiteral){
			String v=((yzrilyzr.niuuu.parser.nodes.CharLiteral)initExpr).value;
			// 转义解码后再取值：'\n' 是 10 而不是反斜杠 92（B.13「与 java 一样」）
			v=yzrilyzr.mala.CodeUtil.unescapeJava(v);
			return v!=null&&!v.isEmpty()?v.charAt(0):0;
		}
		return 0;
	}
	/**
	 * 为每个类型生成 4 张 rodata 表，布局见 {@link yzrilyzr.niuuu.TypeMeta}。
	 * <p>
	 * VTable 槽放的是 <b>模块内 code 偏移</b>：{@code CALL_INDIRECT} 直接吃模块内偏移，
	 * 所以整张表不需要任何重定位。ClassMeta 的 4 个指针字段先留 0，
	 * 由模块入口函数（{@code _module_load_}）最前面的自重定位代码写入绝对地址（VM 不支持 rodata 内部重定位）。
	 */
	private void generateTypeMeta(){
		interfaceSlots=new yzrilyzr.niuuu.InterfaceSlotTable(symbolTable);
		// type_id 冲突检查（FNV-1a 63 位，正常不会撞；撞了接口分派会错，必须报出来）
		Map<Long,String> seen=new HashMap<>();
		for(TypeSymbol t: yzrilyzr.niuuu.TypeMeta.metaTypes(symbolTable,
															compiler.dependencyTypeNames())){
			String old=seen.put(yzrilyzr.niuuu.TypeMeta.typeId(t.runtimeName()),t.runtimeName());
			if(old!=null){
				// #12：type_id 冲突（FNV-1a 63 位）→ 接口分派会错，硬错误不再只警告
				throw new RuntimeException("[Linker] type_id 冲突 "+old+" / "+t.name);
			}
		}
		for(TypeSymbol t: yzrilyzr.niuuu.TypeMeta.metaTypes(symbolTable,
															compiler.dependencyTypeNames())){
			// ---- 类名字符串 + FieldInfo 表（反射 / 序列化） ----
			List<FieldSymbol> fields=new ArrayList<>(t.fields.values());
			if(!fields.isEmpty()){
				int per=yzrilyzr.niuuu.TypeMeta.FI_ENTRY_SIZE/8;
				long[] fi=new long[fields.size()*per];
				for(int i=0;i<fields.size();i++){
					FieldSymbol f=fields.get(i);
					vmModuleBuilder.addConstant(
							yzrilyzr.niuuu.TypeMeta.rodataLabel(
									yzrilyzr.niuuu.TypeMeta.fieldNameConst(t.runtimeName(),f.name)),
							GlobalDataEntry.TYPE_STRING,f.name);
					int b=i*per;
					fi[b+yzrilyzr.niuuu.TypeMeta.FI_NAME/8]=0;   // 加载期自重定位写绝对地址
					fi[b+yzrilyzr.niuuu.TypeMeta.FI_OFFSET/8]=Math.max(f.offset,0);
					fi[b+yzrilyzr.niuuu.TypeMeta.FI_SIZE/8]=fieldSizeOf(f);
					fi[b+yzrilyzr.niuuu.TypeMeta.FI_TYPE_ID/8]=fieldTypeIdOf(t,f);
				}
				vmModuleBuilder.addFieldsConstant(
						yzrilyzr.niuuu.TypeMeta.rodataLabel(
								yzrilyzr.niuuu.TypeMeta.fieldInfoName(t.runtimeName())),fi);
				// 诊断开关：`MALA_LAYOUT_DUMP=<类型名子串>` 打印该类型的实例字段布局
				// （= 运行时 FieldInfo 表里的真值：偏移 / 大小 / type_id，0 表示原生类型）。
				// 泄露可达性、反射、序列化都吃这张表，对不上时先看这里。
				String layoutDump=System.getenv("MALA_LAYOUT_DUMP");
				if(layoutDump!=null&&!layoutDump.isEmpty()&&t.runtimeName().contains(layoutDump)){
					StringBuilder lb=new StringBuilder("[layout] "+t.runtimeName()+" instanceSize="+instanceSizeOf(t));
					for(FieldSymbol f: fields){
						lb.append("\n[layout]   ").append(f.name)
						  .append(" offset=").append(f.offset)
						  .append(" size=").append(fieldSizeOf(f))
						  .append(" typeId=").append(fieldTypeIdOf(t,f));
					}
					System.err.println(lb);
				}
			}
			vmModuleBuilder.addConstant(
					yzrilyzr.niuuu.TypeMeta.rodataLabel(
							yzrilyzr.niuuu.TypeMeta.classNameConst(t.runtimeName())),
					GlobalDataEntry.TYPE_STRING,t.name);
			// ---- VTable / InterfaceSlot / ClassMeta ----
			long[] vt=buildVTable(t);
			int vtableOffset=vmModuleBuilder.addFieldsConstant(
					yzrilyzr.niuuu.TypeMeta.rodataLabel(
							yzrilyzr.niuuu.TypeMeta.vtableName(t.runtimeName())),vt);
			// 方案 A（pc 全局化）：VTable 槽是"模块内 code 偏移"，加载期由 RELOC_ABS64
			// 加上本模块 code_base 变成绝对偏移，CALL_INDIRECT 不切模块直接跳，跨模块
			// 分派（std 分派用户模块的 Array<MyClass>）不再需要知道对象模块。
			for(int i=1;i<vt.length;i++){
				if(vt[i]!=0){
					vmModuleBuilder.addRelocation(vtableOffset+TypeMeta.VT_SLOTS+(i-1)*8,
												  "vt:"+t.runtimeName()+":槽"+(i-1),RelocationEntry.RELOC_ABS64,8);
				}
			}
			vmModuleBuilder.addFieldsConstant(
					yzrilyzr.niuuu.TypeMeta.rodataLabel(
							yzrilyzr.niuuu.TypeMeta.interfaceSlotName(t.runtimeName())),
					buildInterfaceSlots(t));
			long[] cm=new long[yzrilyzr.niuuu.TypeMeta.META_SIZE/8];
			cm[yzrilyzr.niuuu.TypeMeta.META_TYPE_ID/8]=yzrilyzr.niuuu.TypeMeta.typeId(t.runtimeName());
			cm[yzrilyzr.niuuu.TypeMeta.META_INSTANCE_SIZE/8]=instanceSizeOf(t);
			cm[yzrilyzr.niuuu.TypeMeta.META_FIELD_COUNT/8]=fields.size();
			int cmOffset=vmModuleBuilder.addFieldsConstant(
					yzrilyzr.niuuu.TypeMeta.rodataLabel(
							yzrilyzr.niuuu.TypeMeta.classMetaName(t.runtimeName())),cm);
			// 导出 ClassMeta（KIND_CONSTANT）：依赖模块引用模板实例化类型（如 Array<int32>）
			// 的对象头时 import 本模块的副本，避免每个模块各生成一份偏移不同的元数据
			// （虚调用在 std 执行时用本模块 VTable 槽偏移解释会跳错地址直接崩）。
			String cmExport=yzrilyzr.niuuu.TypeMeta.classMetaName(t.runtimeName());
			if(vmModuleBuilder.findExport(cmExport)==null){
				ExportInfo ce=vmModuleBuilder.addExport(cmExport,ExportEntry.KIND_CONSTANT);
				ce.entry.nameOffset=vmModuleBuilder.addStringToPool(cmExport);
				ce.entry.address=cmOffset;
			}
		}
	}
	/**
	 * VTable：全局统一槽位（接口槽号由 {@link yzrilyzr.niuuu.InterfaceSlotTable} 决定），
	 * 槽值 = 实现函数的模块内 code 偏移（类自己的实现优先，其次接口默认实现，最后 0）。
	 */
	private long[] buildVTable(TypeSymbol t){
		Map<Integer,Long> slots=new TreeMap<>();
		int max=-1;
		if(!t.isInterface){
			for(String ifaceName: interfaceSlots.implementedInterfaces(t)){
				List<String> sigs=interfaceSlots.signatures(ifaceName);
				int base=interfaceSlots.base(ifaceName);
				for(int j=0;j<sigs.size();j++){
					String[] parts=yzrilyzr.niuuu.InterfaceSlotTable.splitSignature(sigs.get(j));
					int slot=base+j;
					slots.put(slot,
							  methodCodeOffset(t,ifaceName,parts[0],slotArgTypes(parts)));
					max=Math.max(max,slot);
				}
			}
		}
		else{
			// A1.7：接口自身也要填自己的槽位。内置根类型 Object 在源码里就是 interface，
			// 但 `new Object()` 会真的造对象 —— 不填的话它的 vtable 只有 {0}（槽数 0），
			// 分派读 vtable+slot*8 越界拿到垃圾地址，`o.toString()` 直接崩在 call_indirect。
			List<String> sigs=interfaceSlots.signatures(t.name);
			int base=interfaceSlots.base(t.name);
			for(int j=0;j<sigs.size();j++){
				String[] parts=yzrilyzr.niuuu.InterfaceSlotTable.splitSignature(sigs.get(j));
				List<String> argTypes=slotArgTypes(parts);
				FunctionSymbol m=findClassMethod(t,parts[0],argTypes);
				if(m==null) m=interfaceSlots.defaultImpl(t.name,parts[0],argTypes);
				Integer off=m!=null?vmModuleBuilder.functionOffsets.get(m.name):null;
				if(off==null){
					// 实例化的泛型接口（`GiBox<int32>`）会复制出 `i_m_GiBox<int32>_...` 这类
					// 方法符号，但它**不会单独生成代码** —— 回退到模板接口自己的默认实现
					// （`i_m_GiBox_...`，有代码）。不回退的话这里就是"静默填 0"。
					FunctionSymbol d=interfaceSlots.defaultImpl(t.name,parts[0],argTypes);
					if(d!=null) off=vmModuleBuilder.functionOffsets.get(d.name);
				}
				if(off==null&&!t.isInterface){
					// C-182：fail-closed —— 实现代码缺失一律编译错误。
					// 以前外部依赖类型只打印警告并把 VTable 槽填 0，运行期虚调用跳到 0
					// 或返回 0（静默未定义行为），且退出码仍为 0。
					throw new RuntimeException("[Linker] 接口 "+t.name+" 的 `"+parts[0]+"/"+argTypes.size()
											   +"` 没有可用的实现代码，VTable 槽无法填充"
											   +"（类型 `"+t.name+"` 实现接口 `"+t.name+"`）");
				}
				int slot=base+j;
				slots.put(slot,off!=null?(long)off:0L);
				max=Math.max(max,slot);
			}
		}
		long[] vt=new long[1+Math.max(max+1,0)];
		vt[0]=max+1;
		for(Map.Entry<Integer,Long> e: slots.entrySet()){
			vt[1+e.getKey()]=e.getValue();
		}
		// C-146：末尾追加「释放桩」槽（**不计入** slot_count）。ARC release 读
		// `vt + VT_SLOTS + slot_count*8` 拿到桩地址，按对象的实际类型释放字段 ——
		// 解决「经 Object/接口释放时派生类析构不执行」。VM 的虚调用只看 slot_count，
		// 多出来的这一格对不上任何接口槽，既有分派完全不受影响。
		long[] withStub=java.util.Arrays.copyOf(vt,vt.length+1);
		withStub[vt.length]=releaseStubOffset(t);
		return withStub;
	}
	/**
	 * 释放桩在本模块 code 段里的偏移（没有 = 0，release 时会跳过动态析构）。
	 */
	private long releaseStubOffset(TypeSymbol t){
		Integer off=vmModuleBuilder.functionOffsets.get(
				yzrilyzr.niuuu.TypeMeta.releaseStubName(t.runtimeName()));
		// 0 = 本模块没有这个类型的桩（接口不造对象；外部类型的桩在它的定义模块里，
		// 使用方若自己也生成了这份 VTable，槽就是 0 → 运行期退回自由 free）。
		return off!=null?off.longValue():0L;
	}
	private long methodCodeOffset(TypeSymbol t,String ifaceName,String methodName,List<String> argTypes){
		// ★ 按接口槽的完整形参类型选实现：同名同参个数的 write(int)/write(byte[]) 必须
		//   各填各的实现，不能靠"引用参数优先"猜（曾把 write(65) 分派到 write(byte[]) 崩）。
		FunctionSymbol m=findClassMethod(t,methodName,argTypes,
										 interfaceMethodsByName(ifaceName,methodName,argTypes));
		if(m==null){
			m=ownInterfaceImpl(ifaceName,methodName,argTypes);
		}
		if(m==null){
			m=instanceDefaultImpl(t,ifaceName,methodName,argTypes);
		}
		if(m==null){
			m=pickDefaultImpl(ifaceName,methodName,argTypes);
		}
		if(m==null) return 0;
		// 选中的默认实现**本身没有实现体**（纯虚 `virtual fn f();` 或空体
		// `virtual fn reduce(...): E{}`）：没有代码可填，槽填 0 是合法语义
		// （B.16：槽空 → 调用返回 0）。这不是"漏生成代码"，因此不报错。
		if(!hasBody(m)) return 0;
		Integer off=vmModuleBuilder.functionOffsets.get(m.name);
		if(off==null){
			// C-182：fail-closed —— 外部类型实现代码缺失也编译错误，禁止 VTable 槽填 0。
			throw new RuntimeException("[Linker] 方法 `"+m.name+"` 没有生成代码，VTable 槽无法填充"
									   +"（类型 `"+t.name+"` 实现接口 `"+ifaceName+"` 的 `"
									   +methodName+"/"+argTypes.size()+"`）");
		}
		return off;
	}
	/**
	 * 实现的接口列表（interface_id + 全局槽位基址），末尾补一项 interface_id=0 终止
	 * <p>
	 * interface_id 必须与 IR 侧 {@code instanceof}/{@code cast} 比较的值一致：IR 用
	 * {@code typeIdOf(名字)} → {@code TypeMeta.typeId(symbolTable.getType(名字).runtimeName())}，
	 * 即**非 public 接口带 "名字@源文件"**。这里如果直接用源码名算 id，同名的私有接口会
	 * 与运行期 id 对不上，`x instanceof ISomePrivateIface` 恒为 false（静默错）。
	 * 解析接口名需要 t 的声明文件上下文（非 public 接口只在其声明文件可见）。
	 */
	private long[] buildInterfaceSlots(TypeSymbol t){
		java.util.LinkedHashSet<String> ifaces=interfaceSlots.implementedInterfaces(t);
		int per=yzrilyzr.niuuu.TypeMeta.IS_ENTRY_SIZE/8;
		long[] is=new long[(ifaces.size()+1)*per];
		String savedSource=symbolTable.currentSource;
		symbolTable.enterDeclaration(t.declaration);
		try{
			int i=0;
			for(String ifaceName: ifaces){
				TypeSymbol it=symbolTable.getType(ifaceName);
				String runtimeId=it!=null?it.runtimeName():ifaceName;
				is[i*per+yzrilyzr.niuuu.TypeMeta.IS_IFACE_ID/8]=
						yzrilyzr.niuuu.TypeMeta.typeId(runtimeId);
				is[i*per+yzrilyzr.niuuu.TypeMeta.IS_VTABLE_OFFSET/8]=
						interfaceSlots.base(ifaceName);
				i++;
			}
		}finally{
			symbolTable.currentSource=savedSource;
		}
		return is;
	}
	private int instanceSizeOf(TypeSymbol t){
		if(t.typeLayout!=null) return t.typeLayout.size;
		return Math.max(t.size,0);
	}
	private int fieldSizeOf(FieldSymbol f){
		String tn=f.typeName;
		if(tn==null) return 8;
		if(tn.endsWith("*")) return 8;
		TypeSymbol ft=symbolTable.getType(tn);
		if(ft!=null&&(ft.isStruct||ft.isEnum)) return instanceSizeOf(ft);
		int s=yzrilyzr.mala.CodeUtil.sizeOfPrimitiveType(tn);
		return s>0?s:8;
	}
	/**
	 * 字段类型的 type_id：与 IR 侧 {@code typeIdOf()} 同一口径（非 public 类型带
	 * "名字@源文件"），否则反射/序列化按 id 比类型时对不上。
	 */
	private long fieldTypeIdOf(TypeSymbol owner,FieldSymbol f){
		String tn=f.typeName;
		if(tn==null) return 0;
		String base=yzrilyzr.mala.CodeUtil.stripGenerics(tn);
		if(base!=null&&yzrilyzr.mala.CodeUtil.isPrimitiveType(base)) return 0;
		String savedSource=symbolTable.currentSource;
		symbolTable.enterDeclaration(owner!=null?owner.declaration:null);
		try{
			TypeSymbol ft=symbolTable.getType(base!=null?base:tn);
			return yzrilyzr.niuuu.TypeMeta.typeId(ft!=null?ft.runtimeName():tn);
		}finally{
			symbolTable.currentSource=savedSource;
		}
	}
	/**
	 * 选接口默认实现。接口可能有多个同名同参数个数的方法（OutputStream.write(int) 与
	 * write(byte[]) 都是 write/1）：同名同参个数的调用会共享同一个 VTable 槽，
	 * 默认实现的选择决定槽里填哪个 —— 实参是引用/数组的调用（write(utf8)）需要
	 * write(byte[]) 这类引用参数的实现，否则会分派到 write(int) → 内部 write(arr)
	 * 自递归 → 栈溢出。因此<b>参数含引用/数组类型的默认实现优先</b>。
	 */
	/**
	 * 泛型接口的**实例**默认实现：类实现 `Iterable&lt;int&gt;` 时，forEach 的默认实现是
	 * 实例接口 `Iterable&lt;int&gt;` 上的方法符号（`i_m_Iterable&lt;int&gt;_...`，
	 * emitInterfaceInstance 已为它生成代码），而**不是**模板本体（`i_m_Iterable_...`
	 * —— 模板本体不再生成代码）。沿继承子句的原始名字（带模板实参）递归查找。
	 */
	private FunctionSymbol findClassMethod(TypeSymbol t,String methodName,List<String> argTypes){
		return findClassMethod(t,methodName,argTypes,null);
	}
	/**
	 * 在类的实例方法表里找「同名 + 形参类型完全一致」的实现。
	 * 同名同参个数但类型不同的方法（write(String) vs write(int)）绝不顶替槽位。
	 */
	private FunctionSymbol findClassMethod(TypeSymbol t,String methodName,List<String> argTypes,
										   List<FunctionSymbol> ifaceMethods){
		if(t==null) return null;
		FunctionSymbol firstByName=null;
		for(FunctionSymbol m: t.methods.values()){
			if(methodName.equals(m.originalName)&&sameArgTypes(m.params,argTypes)){
				if(firstByName==null) firstByName=m;
				if(ifaceMethods==null||ifaceMethods.isEmpty()) return m;
				for(FunctionSymbol im: ifaceMethods){
					if(implMatchesIface(m,im)) return m;
				}
			}
		}
		if(ifaceMethods!=null&&!ifaceMethods.isEmpty()) return null;
		return firstByName;
	}
	private boolean sameArgTypes(List<ParamSymbol> params,List<String> argTypes){
		if(params==null||argTypes==null||params.size()!=argTypes.size()) return false;
		for(int i=0;i<argTypes.size();i++){
			String a=params.get(i).typeName;
			if(a==null) return false;
			String na=normalizeTypeName(a), nb=normalizeTypeName(argTypes.get(i));
			if(na.equals(nb)) continue;
			// 泛型接口槽签名可能带模板形参（如 Iterable<E>.forEach((E)->void)），
			// 实例方法上是具体实参（(String)->void）；这类形参按通配处理，不能因类型名
			// 不同就把 VTable 槽填 0（旧 name/argCount 口径能填，切精确签名后需保留）。
			if(looksTemplateType(na)||looksTemplateType(nb)) continue;
			return false;
		}
		return true;
	}
	/**
	 * 接口（含父接口）里「同名 + 参数个数」的方法列表（可多个：write(int)、write(byte[])）。
	 */
	private List<FunctionSymbol> interfaceMethodsByName(String ifaceName,String methodName,List<String> argTypes){
		List<FunctionSymbol> out=new ArrayList<>();
		TypeSymbol it=symbolTable.getType(stripGenerics(ifaceName));
		if(it!=null) collectInterfaceMethods(it,methodName,argTypes,out,new HashSet<>());
		return out;
	}
	private void collectInterfaceMethods(TypeSymbol it,String methodName,List<String> argTypes,
										 List<FunctionSymbol> out,Set<String> visited){
		if(it==null||!visited.add(it.name)) return;
		for(String parent: it.interfaces){
			collectInterfaceMethods(symbolTable.getType(parent),methodName,argTypes,out,visited);
		}
		for(FunctionSymbol m: it.methods.values()){
			if(m!=null&&methodName.equals(m.originalName)&&sameArgTypes(m.params,argTypes)) out.add(m);
		}
	}
	/**
	 * 接口**自己**声明、且覆盖了父接口同签名方法的实现（即 `interface I3: I1, I2{ override virtual fn
	 * test(){} }` 这种）。实现类的 VTable 槽必须填 I3 的版本，不能因为父接口先被遍历到就用 I1 的默认实现。
	 * <p>
	 * 只处理「确实覆盖了父接口同名方法」的情形：普通接口自己声明的方法（如 `Iterable.forEach`）
	 * 仍走原有默认实现查找路径，避免踩到泛型接口实例方法不生成代码的坑。
	 */
	private FunctionSymbol ownInterfaceImpl(String ifaceName,String methodName,List<String> argTypes){
		String base=stripGenerics(ifaceName);
		TypeSymbol iface=symbolTable.getType(base);
		if(iface==null||!iface.isInterface) return null;
		if(!parentDeclares(iface,methodName,argTypes,new HashSet<>())) return null;  // 不是覆盖
		for(FunctionSymbol im: iface.methods.values()){
			if(!methodName.equals(im.originalName)||!sameArgTypes(im.params,argTypes)) continue;
			if(im.ownerType==null) continue;
			if(!base.equals(stripGenerics(im.ownerType))) continue;   // 只认本接口声明的方法
			if(hasBody(im)) return im;
		}
		return null;
	}
	/**
	 * 接口的祖先里有没有同签名的方法（用于判断「本接口是否在覆盖父接口」）。
	 */
	private boolean parentDeclares(TypeSymbol iface,String methodName,List<String> argTypes,Set<String> visited){
		for(String raw: iface.interfaces){
			String base=stripGenerics(raw);
			if(dict.req(StdTranslateDict.K_OBJECT_NAME).equals(base)||!visited.add(base)) continue;
			TypeSymbol parent=symbolTable.getType(base);
			if(parent==null||!parent.isInterface) continue;
			for(FunctionSymbol pm: parent.methods.values()){
				if(methodName.equals(pm.originalName)&&sameArgTypes(pm.params,argTypes)) return true;
			}
			if(parentDeclares(parent,methodName,argTypes,visited)) return true;
		}
		return false;
	}
	private FunctionSymbol instanceDefaultImpl(TypeSymbol t,String ifaceName,String methodName,
											   List<String> argTypes){
		if(t==null) return null;
		String raw=findInterfaceInstanceName(t,ifaceName,new HashSet<>());
		if(raw==null||!raw.contains("<")) return null;
		TypeSymbol inst=symbolTable.getType(raw);
		if(inst==null) return null;
		for(FunctionSymbol m: inst.methods.values()){
			if(!methodName.equals(m.originalName)||!sameArgTypes(m.params,argTypes)) continue;
			if(m.declaration instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl fd
			   &&fd.code!=null&&!fd.code.nodes.isEmpty()){
				return m;
			}
		}
		return null;
	}
	/**
	 * 在 t 的继承子句（原始名字，可带模板实参）里递归找剥离泛型后等于 ifaceName 的名字
	 */
	private String findInterfaceInstanceName(TypeSymbol t,String ifaceName,Set<String> visited){
		if(t==null||!visited.add(t.name)) return null;
		for(String raw: t.interfaces){
			if(raw==null) continue;
			if(ifaceName.equals(yzrilyzr.mala.CodeUtil.stripGenerics(raw))) return raw;
			TypeSymbol it=symbolTable.getType(raw);
			if(it!=null){
				String r=findInterfaceInstanceName(it,ifaceName,visited);
				if(r!=null) return r;
			}
		}
		return null;
	}
	private FunctionSymbol pickDefaultImpl(String ifaceName,String methodName,List<String> argTypes){
		for(FunctionSymbol im: interfaceMethodsByName(ifaceName,methodName,argTypes)){
			if(hasBody(im)) return im;
		}
		return null;
	}
	private boolean hasBody(FunctionSymbol f){
		if(f==null||f.declaration==null) return false;
		if(f.declaration instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl){
			yzrilyzr.niuuu.parser.nodes.CodeBlock code=
					((yzrilyzr.niuuu.parser.nodes.FunctionDecl)f.declaration).code;
			// 空体 `{}` 与纯虚同口径（InterfaceSlotTable.defaultImpl 一致）：
			// `virtual fn reduce(...): E{}` 没有实现代码，不能当默认实现填槽
			//（否则模板接口实例化后 formal 方法没有代码 → 「没有生成代码」硬错误）
			return code!=null&&code.nodes!=null&&!code.nodes.isEmpty();
		}
		return false;
	}
	private String stripGenerics(String t){
		int i=t.indexOf('<');
		return i<0?t:t.substring(0,i);
	}
	/**
	 * 类实现方法与接口方法「形参类型兼容」（接口形参 → 实现形参可接受）。
	 */
	private boolean implMatchesIface(FunctionSymbol m,FunctionSymbol im){
		if(m.params.size()!=im.params.size()) return false;
		for(int i=0;i<m.params.size();i++){
			if(!paramAccept(im.params.get(i).typeName,m.params.get(i).typeName)) return false;
		}
		return true;
	}
	private boolean paramAccept(String from,String to){
		if(from==null||to==null) return false;
		String nf=normalizeTypeName(from), nt=normalizeTypeName(to);
		if(nf.equals(nt)) return true;
		String fa=arrayElementType(from), ta=arrayElementType(to);
		if(fa!=null&&fa.equals(ta)) return true;
		if(isPrimitiveWidening(nf,nt)) return true;
		return dict.req(StdTranslateDict.K_OBJECT_NAME).equals(nt);
	}
	private String normalizeTypeName(String t){
		if(t==null) return null;
		String s=t.trim();
		if(s.endsWith("*")) return normalizeTypeName(s.substring(0,s.length()-1))+"*";
		if(s.endsWith("[]")) return normalizeTypeName(s.substring(0,s.length()-2))+"[]";
		String b=stripGenerics(s);
		switch(b){
			case "byte":
			case "int8":
				return "int8";
			case "char":
			case "int16":
				return "int16";
			case "int":
			case "int32":
				return "int32";
			case "long":
			case "int64":
				return "int64";
			case "float":
			case "float32":
				return "float32";
			case "double":
			case "float64":
				return "float64";
			case "bool":
			case "boolean":
				return "bool";
		}
		return s;
	}
	private String arrayElementType(String t){
		if(t==null) return null;
		String s=t.trim();
		if(s.endsWith("[]")) return normalizeTypeName(s.substring(0,s.length()-2));
		return null;
	}
	/**
	 * 基本类型拓宽（FunctionSymbol.isPrimitiveWidening 的简化副本，只用于填槽兼容判断）
	 */
	private boolean isPrimitiveWidening(String from,String to){
		int r=primitiveRank(normalizeTypeName(from)), t=primitiveRank(normalizeTypeName(to));
		return r>=0&&t>=0&&r<t;
	}
	private int primitiveRank(String n){
		return switch(n){
			case "int8" -> 1;
			case "int16" -> 2;
			case "int32" -> 3;
			case "int64" -> 4;
			case "float32" -> 5;
			case "float64" -> 6;
			default -> -1;
		};
	}
	/**
	 * 未知类型的元数据兜底：合成一份最小 ClassMeta（type_id + 空表）。
	 * <p>
	 * 不能把 0 当地址返回：对象头 +16 拿到 0 之后立刻会被读 [meta+40]，
	 * 直接变成空指针访问。合成后接口分派读到空 VTable，按"未实现"返回 0。
	 */
	private String synthesizeTypeMeta(String label){
		if(label==null||!label.startsWith("a:cm:")) return null;
		String name=label.substring(5);
		if(name.isEmpty()) return null;
		// #12：类型未登记 ClassMeta = 编译器内部错误（所有 metaTypes 都在 generateTypeMeta
		// 登记过），不再合成空元数据静默降级（合成后接口分派读空 VTable 返回 0 = 静默错）
		throw new RuntimeException("[Linker] 类型 "+name+" 未登记 ClassMeta（引用 "+label+"）");
	}
	// ============================================================
	// 3. 合并 code 段 + 应用重定位
	// ============================================================
	private void mergeAndRelocate(){
		// 预计算总代码大小：HALT 会被追加在所有函数之后
		// ★ 偏移 0 是 8 字节空洞（assignCodeOffsets 从 8 起）：任何函数偏移 > 0，
		//   与 VTable 空槽哨兵 0（B.16「槽空 → 调用返回 0」）不冲突。
		moduleEndOffset=8;
		vmModuleBuilder.writeBytes(new byte[8]);
		for(NiuUuObjectFile obj: objects){
			if(obj!=null&&obj.code!=null) moduleEndOffset+=obj.code.length;
		}
		for(NiuUuObjectFile obj: objects){
			if(obj==null||obj.code==null) continue;
			Integer startOffset=vmModuleBuilder.functionOffsets.get(obj.functionName);
			if(startOffset==null) continue;
			byte[] code=obj.code.clone();
			for(RelocationInfo relInfo: obj.relocations){
				RelocationEntry rel=relInfo.entry;
				if(rel.offset<0||rel.offset+rel.size>code.length){
					// #12：重定位越界 = 编译器内部错误（生成器算错偏移），不再跳过静默
					throw new RuntimeException("[Linker] 重定位越界: "+relInfo.label);
				}
				// ============ native：不改字节码，只写重定位表 ============
				if(rel.type==RelocationEntry.RELOC_CALL_NATIVE){
					vmModuleBuilder.addRelocation(startOffset+rel.offset,relInfo.label,RelocationEntry.RELOC_CALL_NATIVE,rel.size);
					continue;
				}
				// ============ 跨模块调用（项目依赖）：写 import 槽索引，VM 链接期 patch ============
				if(rel.type==RelocationEntry.RELOC_CALL_MODULE){
					String[] parts=relInfo.label.split("::",2);
					if(parts.length!=2){
						throw new RuntimeException("Invalid call_module symbol: "+relInfo.label);
					}
					int importIdx=vmModuleBuilder.findImportIndex(parts[0],parts[1]);
					if(importIdx<0){
						throw new RuntimeException("跨模块符号未在导入表注册: "+relInfo.label);
					}
					usedImportIdx.add(importIdx);
					RelocationInfo vmmReloc=vmModuleBuilder.addRelocation(
							startOffset+rel.offset,relInfo.label,rel.type,rel.size);
					vmmReloc.entry.importEntryIndex=importIdx+1;
					continue;
				}
				// ============ 其它：解析符号 + 改写字节码 ============
				long value=resolveSymbol(relInfo,obj,startOffset);
				if(value==RESOLVE_DONE) continue;  // 跨模块 rodata：已注册 import + reloc，占位 0
				writeValue(code,rel.offset,value,rel.size);
				boolean resolvedLocally=false;
				if(rel.type==RelocationEntry.RELOC_LABEL){
					if(rel.size==4){
						// rel32（贴近真机 jcc/call rel32）：填相对下一条指令的偏移
						// value=目标模块内绝对偏移；字段结束位置=startOffset+rel.offset+4
						writeValue(code,rel.offset,value-(startOffset+rel.offset+4),4);
					}
					else{
						// size=8（handlerLabel——LOAD_IMM 的 imm）：保持绝对偏移（模块内），
						// 留 reloc 由 VM 加载期 +code_base 绝对化（handler 是绝对 pc，
						// CONTEXT_RESTORE 直接 pc=REG(1)，模块概念已删）
						vmModuleBuilder.addRelocation(startOffset+rel.offset,relInfo.label,
													  RelocationEntry.RELOC_LABEL,8);
					}
					resolvedLocally=true;
				}
				else if(rel.type==RelocationEntry.RELOC_CODE_REF&&rel.size==4&&vmModuleBuilder.functionOffsets.containsKey(
						relInfo.label)){
					// CALL_RELATIVE_32（贴近真机 call rel32）：填相对下一条指令的偏移，
					// VM 读 u32 后 pc 已在下一条，pc=pc+offset 命中目标
					writeValue(code,rel.offset,value-(startOffset+rel.offset+4),4);
					resolvedLocally=true;
				}
				// 注意：RODATA_REF / RWDATA_REF 不能本地解析——
				// 只把段内偏移写进代码，重定位必须留给 VM 在运行时加 rodata_base / rw_base
				if(!resolvedLocally){
					vmModuleBuilder.addRelocation(startOffset+rel.offset,relInfo.label,rel.type,
												  rel.size);
				}
			}
			vmModuleBuilder.writeBytes(code);
			if(moduleEntryFunction!=null&&moduleEntryFunction.equals(obj.functionName)){
				entryPoint=startOffset;
			}
			// 模块卸载入口（AST 合成的 _module_unload_）：VM 卸载模块前调用它
			// release 对象引用类型的全局。mangled 名含 __module_unload_。
			if(obj.functionName!=null&&obj.functionName.contains("__module_unload_")
			   &&unloadEntryPoint<0){
				unloadEntryPoint=startOffset;
			}
		}
	}
	// ============================================================
	// 4. 构建导出/导入表
	// ============================================================
	private void buildImportsExports(){
		for(FunctionSymbol fn: symbolTable.getAllFunctions()){
			// 外部依赖注册的符号不导出（属于依赖模块）
			if(fn.ownerModule!=null&&!fn.ownerModule.equals(symbolTable.getModuleName())) continue;
			// 导出：只有显式 export 标记的顶层函数才导出（public 顶层函数不自动导出）
			if(!fn.isExported) continue;
			// 导出名用原始源码名（宿主按此名调用），地址指向 mangled 函数；
			// 顶层函数重载（print(int)/print(String) 等）同样带签名，避免导出表同名覆盖；
			// native（vm_ 前缀，宿主注册）不带签名；模块入口 `_module_load_` 也要求裸名。
			String exportName=fn.originalName!=null?fn.originalName:fn.name;
			if(!isNativeSymbol(fn)&&!yzrilyzr.niuuu.semantic.NiuUuModuleLoadLowering.FUNCTION_NAME
					.equals(fn.originalName)){
				exportName+=methodSig(fn);
			}
			ExportInfo info=vmModuleBuilder.addExport(exportName,ExportEntry.KIND_FUNCTION);
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(exportName);
			Integer off=vmModuleBuilder.functionOffsets.get(fn.name);
			info.entry.address=off!=null?off:0;
		}
		for(VariableSymbol var: symbolTable.getAllGlobals()){
			// public 或显式 export 的顶层全局都要有导出表项（私有名会带源文件 mangle）。
			if(!var.isPublic&&!var.isExported) continue;
			ExportInfo info=vmModuleBuilder.addExport(var.name,ExportEntry.KIND_RW_DATA);
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(var.name);
			Integer off=vmModuleBuilder.globalOffsets.get(var.name);
			info.entry.address=off!=null?off:0;
			// 显式 `export _x;` / public 源码名对宿主也可见：额外导出一条裸名别名，
			// 指向同一个 rw 槽；内部 mangle 名仍保留给编译器生成的重定位。
			if(var.originalName!=null&&!var.originalName.equals(var.name)
			   &&vmModuleBuilder.findExport(var.originalName)==null){
				ExportInfo alias=vmModuleBuilder.addExport(var.originalName,
														   ExportEntry.KIND_RW_DATA);
				alias.entry.nameOffset=vmModuleBuilder.addStringToPool(var.originalName);
				alias.entry.address=off!=null?off:0;
			}
		}
		// 导出依赖可见的方法（public/export）：导出名 = 模块名.类型名.方法名（std.String.valueOf）
		String mod=symbolTable.getModuleName();
		for(TypeSymbol t: symbolTable.getAllTypes()){
			if(t.fromModule!=null&&!t.fromModule.equals(mod)) continue;
			exportVisibleMethods(t.methods.values(),t.name,mod);
			exportVisibleMethods(t.staticMethods.values(),t.name,mod);
		}
		for(ImportSymbol imp: symbolTable.getAllImports()){
			yzrilyzr.hotpot.module.info.ImportInfo info=addImportIfAbsent(imp.originalName,
																		  imp.fromModule);
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(imp.originalName);
			info.entry.moduleNameOffset=vmModuleBuilder.addStringToPool(imp.fromModule);
		}
	}
	private void exportVisibleMethods(Iterable<FunctionSymbol> methods,String typeName,String mod){
		for(FunctionSymbol m: methods){
			if(!m.isExported&&!m.isPublic) continue;
			if(m.ownerModule!=null&&!m.ownerModule.equals(mod)) continue;
			String exportName=mod+"."+typeName+"."
							  +(m.originalName!=null?m.originalName:m.name)
							  +methodSig(m);
			ExportInfo info=vmModuleBuilder.addExport(exportName,ExportEntry.KIND_FUNCTION);
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(exportName);
			Integer off=vmModuleBuilder.functionOffsets.get(m.name);
			info.entry.address=off!=null?off:0;
		}
	}
	/**
	 * 注册跨模块符号的 import 表项（重定位解析前调用）。
	 * <p>
	 * 来源：symbolTable 中 ownerModule 为外部模块的顶层函数（autoImport 注册的依赖符号），
	 * 以及显式 import 语句（ImportSymbol）。按 (module, symbol) 去重。
	 */
	private void registerImports(){
		for(FunctionSymbol fn: symbolTable.getAllFunctions()){
			if(fn.ownerModule==null||fn.ownerModule.equals(symbolTable.getModuleName())) continue;
			String symbol=fn.originalName!=null?fn.originalName:fn.name;
			if(!isNativeSymbol(fn)){
				symbol+=methodSig(fn);
			}
			if(vmModuleBuilder.findImportIndex(fn.ownerModule,symbol)<0){
				yzrilyzr.hotpot.module.info.ImportInfo info=
						vmModuleBuilder.addImport(symbol,fn.ownerModule);
				info.entry.nameOffset=vmModuleBuilder.addStringToPool(symbol);
				info.entry.moduleNameOffset=vmModuleBuilder.addStringToPool(fn.ownerModule);
			}
		}
		// 外部依赖类型的方法（跨模块方法调用）：导入符号 = 模块名.类型名.方法名（std.String.valueOf）
		for(TypeSymbol t: symbolTable.getAllTypes()){
			registerExternalMethodImports(t.methods.values());
			registerExternalMethodImports(t.staticMethods.values());
		}
		for(ImportSymbol imp: symbolTable.getAllImports()){
			addImportIfAbsent(imp.originalName,imp.fromModule);
		}
	}
	// ============================================================
	// 符号解析
	// ============================================================
	private void registerExternalMethodImports(Iterable<FunctionSymbol> methods){
		String mod=symbolTable.getModuleName();
		for(FunctionSymbol m: methods){
			if(m.ownerModule==null||m.ownerModule.equals(mod)) continue;
			// ★ mono 实例不登记导入（C-139）：定义模块的导出表**不含**模板实例
			//   （每模块各生成一份 COMDAT 副本，惰性发射/emitClassInstance 落在使用方），
			//   登记了独立 VM 加载也解析不到（Failed to resolve import），纯属占表。
			//   本地没副本的实例会在 IR 生成/链接期报「未解析」—— 诚实的失败。
			if(m.isTemplateInstance) continue;
			String symbol=m.ownerModule+"."+m.ownerType+"."
						  +(m.originalName!=null?m.originalName:m.name)
						  +methodSig(m);
			if(vmModuleBuilder.findImportIndex(m.ownerModule,symbol)<0){
				yzrilyzr.hotpot.module.info.ImportInfo info=
						vmModuleBuilder.addImport(symbol,m.ownerModule);
				info.entry.nameOffset=vmModuleBuilder.addStringToPool(symbol);
				info.entry.moduleNameOffset=vmModuleBuilder.addStringToPool(m.ownerModule);
			}
		}
	}
	private yzrilyzr.hotpot.module.info.ImportInfo addImportIfAbsent(String symbol,String module){
		int idx=vmModuleBuilder.findImportIndex(module,symbol);
		if(idx>=0){
			return vmModuleBuilder.getImports().get(idx);
		}
		return vmModuleBuilder.addImport(symbol,module);
	}
	private long resolveSymbol(RelocationInfo relInfo,NiuUuObjectFile obj,int functionStart){
		RelocationEntry rel=relInfo.entry;
		switch(rel.type){
			case RelocationEntry.RELOC_LABEL:{
				// 特殊标签：模块末尾的 HALT（导出函数跳到它来安全结束顶层帧）
				if("__module_end__".equals(relInfo.label)){
					return moduleEndOffset;
				}
				// 模块级异常分发入口（trap_entry）：THROW/RETHROW 的 imm64 引用（size8，加载期 +codeBase）
				if("_trap_dispatch_".equals(relInfo.label)){
					Integer off=vmModuleBuilder.functionOffsets.get("_trap_dispatch_");
					if(off!=null) return off;
				}
				Integer labelOffset=obj.labels.get(relInfo.label);
				if(labelOffset==null){
					// #12：未解析本地标签 = 编译器内部错误，不再降级为 0
					throw new RuntimeException("[Linker] 未解析本地标签: "+relInfo.label);
				}
				return functionStart+labelOffset;
			}
			case RelocationEntry.RELOC_CODE_REF:{
				Integer funcOffset=vmModuleBuilder.functionOffsets.get(relInfo.label);
				if(funcOffset!=null){
					return funcOffset;
				}
				List<FunctionSymbol> overloads=symbolTable.findFunctionsByOriginalName(
						relInfo.label);
				for(FunctionSymbol f: overloads){
					Integer off=vmModuleBuilder.functionOffsets.get(f.name);
					if(off!=null) return off;
				}
				// 同模块函数调用必须在链接期解析（CALL_THIS_MODULE）。
				// 静默留给 VM 解析会让 VM 落到错误偏移直接崩（实测 `new WeakRef(c)`
				// 的模板构造器 mangledName 解析成了 Array<int8>::operator[] 的执行流）。
				throw new RuntimeException("链接失败：未解析的同模块函数引用: "+relInfo.label
										   +"（函数 "+obj.functionName+"）");
			}
			case RelocationEntry.RELOC_RODATA_REF:{
				if(relInfo.label.startsWith("b:")){
					// 段文件插入：byte_arr_t 原始字节直接写入 rodata
					return vmModuleBuilder.addRawRodataBlob(relInfo.label,decodeBlob(relInfo.label));
				}
				// label 形如 "s:text" → 注册 rodata 字符串常量并返回其偏移；
				// "v:<值>" → 注册 rodata 8 字节 int 常量（enum 值）
				if(relInfo.label.startsWith("v:")){
					String val=relInfo.label.substring(2);
					yzrilyzr.hotpot.module.info.ConstantInfo ci=
							vmModuleBuilder.addConstant(relInfo.label,GlobalDataEntry.TYPE_INT,
														Long.parseLong(val));
					return ci.entry.offset;
				}
				if(relInfo.label.startsWith("a:")){
					// B.16 类型元数据（"a:cm:T" / "a:vt:T" / "a:is:T" / "a:fi:T" / "a:cn:T" / "a:fn:T:f"）
					// 与其它 rodata 实体：返回段内偏移；加载时由 RELOC_RODATA_REF 加上 rodata_base
					// 得到绝对地址（调用方把这个地址当指针存/读）。
					String constName=relInfo.label.substring(2);
					// 外部依赖类型（模板实例化副本，如 Array<int32>）：若定义模块确实生成了它
					// （malabehavior COMDAT——std 自己也实例化了），元数据主副本在定义模块，
					// 走跨模块 rodata 引用（RELOC_IMPORT_CONSTANT）——加载期 patch 成
					// 定义模块的 rodata_base + 段内偏移。否则对象头 ClassMeta 指向本模块副本，
					// 虚调用（std.String.valueOf → v.toString()）在 std 执行时用本模块 VTable
					// 槽偏移（模块内偏移）解释 → 跳到错误地址直接崩。
					// 定义模块没有它（std 不认识项目类型）→ 本模块本地副本（COMDAT）。
					String extType=metaConstTypeName(constName);
					if(extType!=null){
						TypeSymbol extT=symbolTable.getType(extType);
						if(extT!=null&&extT.fromModule!=null
						   &&!extT.fromModule.equals(symbolTable.getModuleName())){
							// 仅当定义模块（fromModule）的已编译导出类型集真的包含该类型才走
							// 跨模块引用（如 std 也实例化了 Array<int32>）；否则 std 不认识
							// CopyBox 等就不可能生成 Array<CopyBox>，import 会「Failed to
							// resolve」——此时本模块已按 COMDAT 生成副本（metaTypes 不跳过），
							// 走本地 getConstantOffset 解析。
							java.util.Map<String,java.util.Set<String>> depTypes=
									compiler.dependencyTypeNames();
							java.util.Set<String> names=
									depTypes==null?null:depTypes.get(extT.fromModule);
							if(names!=null&&names.contains(extType)){
								int importIdx=vmModuleBuilder.findImportIndex(
										extT.fromModule,constName);
								if(importIdx<0){
									yzrilyzr.hotpot.module.info.ImportInfo info=
											vmModuleBuilder.addImport(constName,extT.fromModule);
									info.entry.nameOffset=vmModuleBuilder.addStringToPool(constName);
									info.entry.moduleNameOffset=vmModuleBuilder.addStringToPool(
											extT.fromModule);
									importIdx=vmModuleBuilder.findImportIndex(
											extT.fromModule,constName);
								}
								usedImportIdx.add(importIdx);
								RelocationInfo vmmReloc=vmModuleBuilder.addRelocation(
										functionStart+rel.offset,extT.fromModule+"::"+constName,
										RelocationEntry.RELOC_IMPORT_CONSTANT,rel.size);
								vmmReloc.entry.importEntryIndex=importIdx+1;
								return RESOLVE_DONE;
							}
						}
					}
					long off=vmModuleBuilder.getConstantOffset(relInfo.label);
					if(off>=0) return off;
					String synth=synthesizeTypeMeta(relInfo.label);
					if(synth!=null){
						off=vmModuleBuilder.getConstantOffset(synth);
						if(off>=0) return off;
					}
					// #12：未解析 rodata 实体 = 编译器内部错误（重定位引用不存在的实体），
					// 不再降级为 0（否则运行期读到 0 地址静默错）
					throw new RuntimeException("[Linker] 未解析 rodata 实体: "+relInfo.label);
				}
				String text=relInfo.label.startsWith("s:")?relInfo.label.substring(2):relInfo.label;
				// B.13「与 java 一样」：词法器保留引号内原文（toSource 才能原样打印、round-trip 成立），
				// 字符串真正变成 rodata 字节只在这里发生，所以转义解码也只做这一次。
				text=yzrilyzr.mala.CodeUtil.unescapeJava(text);
				yzrilyzr.hotpot.module.info.ConstantInfo ci=
						vmModuleBuilder.addConstant(relInfo.label,GlobalDataEntry.TYPE_STRING,
													text);
				return ci.entry.offset;
			}
			case RelocationEntry.RELOC_RWDATA_REF:{
				if(relInfo.label.startsWith("B:")){
					// 段文件插入：byte_arr_t 原始字节直接写入 rwdata
					return vmModuleBuilder.addRawRwdataBlob(relInfo.label,decodeBlob(relInfo.label));
				}
				Integer gOffset=vmModuleBuilder.globalOffsets.get(relInfo.label);
				if(gOffset!=null) return gOffset;
				List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(relInfo.label);
				for(VariableSymbol v: vars){
					Integer off=vmModuleBuilder.globalOffsets.get(v.name);
					if(off!=null) return off;
				}
				// #12：未解析全局变量 = 编译器内部错误（rwdata 引用不存在），不再降级为 0
				throw new RuntimeException("[Linker] 未解析全局变量: "+relInfo.label);
			}
			default:
				return 0;
		}
	}
	private void writeValue(byte[] code,int offset,long value,int size){
		switch(size){
			case 1 -> code[offset]=(byte)(value&0xFF);
			case 2 -> {
				code[offset]=(byte)((value>>8)&0xFF);
				code[offset+1]=(byte)(value&0xFF);
			}
			case 4 -> {
				code[offset]=(byte)((value>>24)&0xFF);
				code[offset+1]=(byte)((value>>16)&0xFF);
				code[offset+2]=(byte)((value>>8)&0xFF);
				code[offset+3]=(byte)(value&0xFF);
			}
			case 8 -> {
				code[offset]=(byte)((value>>56)&0xFF);
				code[offset+1]=(byte)((value>>48)&0xFF);
				code[offset+2]=(byte)((value>>40)&0xFF);
				code[offset+3]=(byte)((value>>32)&0xFF);
				code[offset+4]=(byte)((value>>24)&0xFF);
				code[offset+5]=(byte)((value>>16)&0xFF);
				code[offset+6]=(byte)((value>>8)&0xFF);
				code[offset+7]=(byte)(value&0xFF);
			}
			default -> throw new RuntimeException("不支持的重定位大小: "+size);
		}
	}
	// ============================================================
	// .dbg 调试文件
	// ============================================================
	/**
	 * 生成 PDB-like 调试文件：函数表 + PC→源码行表。
	 * <p>
	 * 地址一律用模块内 pcOff（= VM 泄露日志 @off），不写绝对地址：
	 * 模块每次加载的 code base 可能不同。异常栈/泄露日志按 module+pcOff 查表即可。
	 */
	public byte[] buildDebugFile(){
		StringBuilder sb=new StringBuilder();
		sb.append(DebugInfo.MAGIC).append('\t').append(DebugInfo.escape(compiler.project.name)).append('\n');
		Map<String,NiuUuObjectFile> objByFn=new HashMap<>();
		for(NiuUuObjectFile obj: objects){
			if(obj!=null&&obj.functionName!=null) objByFn.put(obj.functionName,obj);
		}
		List<Map.Entry<String,Integer>> funcs=new ArrayList<>(vmModuleBuilder.functionOffsets.entrySet());
		funcs.sort(Map.Entry.comparingByValue());
		// 1. 函数映射表
		for(Map.Entry<String,Integer> e: funcs){
			String mangled=e.getKey();
			int start=e.getValue();
			NiuUuObjectFile obj=objByFn.get(mangled);
			int end=start+(obj!=null&&obj.code!=null?obj.code.length:0);
			FunctionSymbol fs=symbolTable!=null?symbolTable.getFunction(mangled):null;
			String display=debugDisplayName(mangled,fs);
			String src=debugSourceName(fs,obj);
			int line=debugDeclLine(fs);
			sb.append("F\t").append(start).append('\t').append(end).append('\t')
			  .append(DebugInfo.escape(mangled)).append('\t')
			  .append(DebugInfo.escape(display)).append('\t')
			  .append(DebugInfo.escape(src)).append('\t').append(line).append('\n');
		}
		// 2. PC→源码行表
		for(Map.Entry<String,Integer> e: funcs){
			NiuUuObjectFile obj=objByFn.get(e.getKey());
			if(obj==null) continue;
			int base=e.getValue();
			for(NiuUuObjectFile.LineEntry le: obj.lineMap){
				if(le.line<0) continue; // 函数末尾哨兵
				String src=le.sourceName!=null?le.sourceName:obj.sourceName;
				if(src==null&&symbolTable!=null) src=symbolTable.getModuleName();
				sb.append("L\t").append(base+le.pc).append('\t').append(le.line).append('\t')
				  .append(DebugInfo.escape(src)).append('\n');
			}
		}
		// 3. 局部变量/参数表（尽力而为：栈槽偏移 → 源码名/类型）
		for(Map.Entry<String,Integer> e: funcs){
			NiuUuObjectFile obj=objByFn.get(e.getKey());
			if(obj==null||obj.localSlots.isEmpty()) continue;
			int start=e.getValue();
			int end=start+(obj.code!=null?obj.code.length:0);
			FunctionSymbol fs=symbolTable!=null?symbolTable.getFunction(e.getKey()):null;
			String src=debugSourceName(fs,obj);
			int line=debugDeclLine(fs);
			List<Map.Entry<String,Integer>> locals=new ArrayList<>(obj.localSlots.entrySet());
			locals.sort(Map.Entry.comparingByValue());
			for(Map.Entry<String,Integer> le: locals){
				debugLocal debug=debugLocalOf(le.getKey(),fs,obj);
				if(debug==null) continue;
				sb.append("V\t").append(start).append('\t').append(end).append('\t')
				  .append(le.getValue()).append('\t')
				  .append(DebugInfo.escape(debug.name)).append('\t')
				  .append(DebugInfo.escape(debug.type)).append('\t')
				  .append(DebugInfo.escape(src)).append('\t').append(line).append('\n');
			}
		}
		return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
	}
	private static String debugDisplayName(String mangled,FunctionSymbol f){
		if(f==null) return mangled;
		String n=f.originalName!=null?f.originalName:f.name;
		if(f.ownerType!=null&&!f.ownerType.isEmpty()) n=f.ownerType+"."+n;
		return n;
	}
	private static String debugSourceName(FunctionSymbol f,NiuUuObjectFile obj){
		if(f!=null&&f.sourceName!=null) return f.sourceName;
		return obj==null?null:obj.sourceName;
	}
	private static int debugDeclLine(FunctionSymbol f){
		if(f==null||f.declaration==null||f.declaration.srcToken==null) return -1;
		int line=f.declaration.srcToken.sourceStartLine;
		return line>=0?line+1:-1;
	}
	private static debugLocal debugLocalOf(String irName,FunctionSymbol f,NiuUuObjectFile obj){
		if(irName==null) return null;
		if(irName.startsWith("%l_")){
			String n=irName.substring(3);
			// 隐藏临时量/ARC 辅助槽不是源码变量，不进调试文件。
			if(n.isEmpty()||n.startsWith("__")||n.contains("_exc_")) return null;
			String type=obj.localTypes.get(n);
			if(type==null) return null;
			return new debugLocal(n,type);
		}
		if(irName.startsWith("%p")&&f!=null){
			int idx=parseIntSafe(irName.substring(2));
			if(idx<0) return null;
			boolean hasThis=!f.isStatic&&f.ownerType!=null;
			if(hasThis&&idx==0) return new debugLocal("this",f.ownerType);
			int pi=hasThis?idx-1:idx;
			if(pi<f.params.size()){
				return new debugLocal(f.params.get(pi).name,f.params.get(pi).typeName);
			}
		}
		return null;
	}
	private static int parseIntSafe(String s){
		try{return Integer.parseInt(s);}catch(Exception e){return -1;}
	}
	// ============================================================
	// .vsym 符号文件
	// ============================================================
	public byte[] buildSymFile() throws IOException{
		ByteArrayOutputStream baos=new ByteArrayOutputStream();
		DataOutputStream out=new DataOutputStream(baos);
		out.writeBytes("VSYM");
		out.writeInt(2);
		out.writeUTF(compiler.project.name);
		// 1. 本地标签（非导出函数）
		Set<String> exportedNames=new HashSet<>();
		for(ExportInfo info: vmModuleBuilder.getExports()){
			exportedNames.add(info.name);
		}
		List<Map.Entry<String,Integer>> locals=new ArrayList<>();
		for(Map.Entry<String,Integer> e: vmModuleBuilder.functionOffsets.entrySet()){
			if(!exportedNames.contains(e.getKey())){
				locals.add(e);
			}
		}
		locals.sort(Map.Entry.comparingByValue());
		out.writeInt(locals.size());
		for(Map.Entry<String,Integer> e: locals){
			out.writeInt(e.getValue());
			out.writeUTF(e.getKey());
		}
		// 2. rw 变量
		List<Map.Entry<String,Integer>> rwVars=new ArrayList<>(vmModuleBuilder.globalOffsets.entrySet());
		rwVars.sort(Map.Entry.comparingByValue());
		out.writeInt(rwVars.size());
		for(Map.Entry<String,Integer> e: rwVars){
			out.writeInt(e.getValue());
			String str=e.getKey();
			out.writeInt(str.length());
			out.write(str.getBytes(StandardCharsets.UTF_8));
		}
		out.flush();
		return baos.toByteArray();
	}
	private static final class debugLocal{
		final String name;
		final String type;
		debugLocal(String name,String type){
			this.name=name;
			this.type=type;
		}
	}
}