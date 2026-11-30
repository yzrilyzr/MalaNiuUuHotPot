package yzrilyzr.niuuu.project;
import yzrilyzr.niuuu.InterfaceSlotTable;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.symbol.FieldSymbol;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.niuuu.symbol.VariableSymbol;

import java.io.Serial;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模块导出摘要：依赖项目编译完成后提取，供主项目编译前注册跨模块符号。
 * <p>
 * 提取规则（malabehavior「模块导出」：被依赖库必须提供源码，先解析依赖图，
 * 再根据 import/export 关系确定可见性）：
 * - 顶层函数：显式 export 标记的（public 顶层函数不自动导出）；
 * - 顶层变量：public 的全局变量；
 * - 类型：public/export 的类、结构体、接口、枚举（含成员符号，布局随 S3 一致）。
 * <p>
 * 注册到主项目 symbolTable 时冲突（主项目已有同名）跳过 —— 本模块声明优先
 * （与「本源文件符号遮蔽项目级符号」语义一致）。
 */
public class ModuleExportInfo implements java.io.Serializable{
	@Serial
	private static final long serialVersionUID=1L;
	public final String moduleName;
	/**
	 * 顶层函数：originalName → FunctionSymbol 签名副本
	 */
	public final Map<String,FunctionSymbol> functions=new LinkedHashMap<>();
	/**
	 * 顶层变量：originalName → VariableSymbol
	 */
	public final Map<String,VariableSymbol> globals=new LinkedHashMap<>();
	/**
	 * 类型：类型名 → TypeSymbol 副本（含成员符号）
	 */
	public final Map<String,TypeSymbol> types=new LinkedHashMap<>();
	/**
	 * 接口槽位表（InterfaceSlotTable）导出：依赖模块的虚调用（如 std.String.valueOf →
	 * Object.toString）会分派本模块生成的 COMDAT 副本对象（如 Array&lt;String&gt;），
	 * 槽号必须两模块一致，否则 std 用它的槽号读本模块 VTable 会错位（静默跳错/崩）。
	 */
	public final Map<String,Integer> interfaceBases=new LinkedHashMap<>();
	public final Map<String,List<String>> interfaceSlots=new LinkedHashMap<>();
	public ModuleExportInfo(String moduleName){
		this.moduleName=moduleName;
	}
	/**
	 * 从编译完的 symbolTable 提取导出摘要。
	 */
	public static ModuleExportInfo extract(NiuUuSymbolTable table){
		ModuleExportInfo info=new ModuleExportInfo(table.getModuleName());
		String self=table.getModuleName();
		for(FunctionSymbol f: table.getAllFunctions()){
			if(f.ownerType!=null) continue;              // 只收顶层函数（方法随类型走）
			// 模块初始化入口不是可导入符号（VM/宿主按模块入口调用），不进依赖摘要
			if(yzrilyzr.niuuu.semantic.NiuUuModuleLoadLowering.FUNCTION_NAME
					.equals(f.originalName)) continue;
			// AST 单态化产物（__mono_*）是本模块内部实例：使用方应自己从模板实例化，
			// 不能跨模块调用本模块的实例（否则链接期找不到 import 槽）。它们继承了
			// 模板原型的 isExported，必须在这里排除。
			if(f.name!=null&&f.name.contains("__mono_")) continue;
			if(!isExportableFunction(f)) continue;
			// ★ 只收**本模块定义**的顶层函数：符号表里还有从依赖注册进来的外部副本
			//   （std.print / operator+ 等，ownerModule=std）。把外部副本放进摘要的话，
			//   使用方 registerTo 会把 ownerModule 改写成**中间模块名**（实测
			//   app→lib→std 两级依赖时 print/operator+ 的导入指向 'lib' → 运行期
			//   "Failed to resolve import ... from 'lib'"）。使用方会自己从 std 注册。
			if(f.ownerModule!=null&&!f.ownerModule.equals(self)) continue;
			// 按唯一 mangled 名收纳，保留全部同名重载（print(int32)/print(int64)...）；
			// 以前按 originalName 收会 putIfAbsent 只留第一个 → 主项目所有 print 调用
			// 都解析成第一个重载（print(String)），把 int/long 值当字符串指针 → 运行期崩溃
			info.functions.putIfAbsent(f.name,f);
		}
		for(VariableSymbol v: table.getAllGlobals()){
			// 显式 `export _x;` 的私有全局也要进依赖摘要（原逻辑只看 public）。
			if(!v.isPublic&&!v.isExported) continue;
			// 同上：只收本模块定义的全局变量（外部副本由使用方直接从定义模块注册）
			if(v.fromModule!=null&&!v.fromModule.equals(self)) continue;
			info.globals.putIfAbsent(v.originalName,v);
		}
		for(TypeSymbol t: table.getAllTypes()){
			// 只注册显式 export 的类型；未导出的类型依赖方不可见（引用 → 未找到符号，
			// 报错而不是静默成功）。以前"全部顶层类型都注册"（理由是导出函数的签名
			// 可能引用内部类型如 StringEncoding）会让依赖方静默用到未导出类型；
			// 需要公开的类型由所属模块补 export（签名引用的内部类型同样要 export）。
			if(!t.isExported) continue;
			// 同上：只收本模块定义的类型（外部副本带依赖模块的 fromModule）
			if(t.fromModule!=null&&!t.fromModule.equals(self)) continue;
			t.fromModule=table.getModuleName();
			info.types.putIfAbsent(t.name,t);
		}
		// typealias 的透明性：别名目标可能没显式 export（模板实例尤其常见），
		// 依赖方按别名使用时会重新物化出**另一份布局**（和定义模块不一致，
		// 值拷贝会按错误大小截断）。这里把已导出别名的目标类型一起带上。
		for(TypeSymbol t: new ArrayList<>(info.types.values())){
			if(t.aliasTarget==null||t.aliasTarget.isEmpty()) continue;
			TypeSymbol target=table.getType(t.aliasTarget);
			if(target==null||target==t) continue;
			if(info.types.containsKey(target.name)) continue;
			target.fromModule=self;
			info.types.putIfAbsent(target.name,target);
		}
		// 接口槽位表导出：与上面的类型遍历同一次编译结果，接口的 base/签名列表
		// 从本模块 InterfaceSlotTable（含本模块继承的依赖槽表）快照，注册方整体继承。
		// C-182：fail-closed —— 接口槽表构建失败必须中断编译。
		// 以前这里 catch 后导出空表，registerTo() 会把空表整体继承给主项目，
		// 导致跨模块虚调用按错误槽号分派（未定义行为），且退出码仍为 0。
		InterfaceSlotTable ist=new InterfaceSlotTable(table);
		for(String iface: ist.interfaceNames()){
			info.interfaceBases.put(iface,ist.base(iface));
			info.interfaceSlots.put(iface,new ArrayList<>(ist.signatures(iface)));
		}
		return info;
	}
	/**
	 * 顶层函数可导出：只有显式 export 标记的（public 顶层函数不自动导出）。
	 */
	private static boolean isExportableFunction(FunctionSymbol f){
		return f.isExported;
	}
	/**
	 * 反序列化后重建 AST 的 parent 链。{@code ASTNode.parent} 是 transient 的，
	 * 而模板单态化/IR lowering 会沿 parent 找宿主节点，必须恢复后再交给下游。
	 */
	public void rebuildParents(){
		for(FunctionSymbol f: functions.values()) rebuild(f.declaration);
		for(VariableSymbol v: globals.values()) rebuild(v.declaration);
		for(TypeSymbol t: types.values()){
			rebuild(t.declaration);
			for(FunctionSymbol f: t.methods.values()) rebuild(f.declaration);
			for(FunctionSymbol f: t.staticMethods.values()) rebuild(f.declaration);
			for(FieldSymbol f: t.fields.values()) rebuild(f.declaration);
			for(FieldSymbol f: t.staticFields.values()) rebuild(f.declaration);
			for(FieldSymbol f: t.staticConsts.values()) rebuild(f.declaration);
		}
	}
	private static void rebuild(ASTNode decl){
		if(decl!=null) decl.setParent(null);
	}
	/**
	 * 注册到目标符号表（主项目）。
	 */
	public void registerTo(NiuUuSymbolTable table){
		for(Map.Entry<String,FunctionSymbol> e: functions.entrySet()){
			FunctionSymbol src=e.getValue();
			// 注册用原始源码名（同 originalName 的多个重载靠 registerExternalFunction
			// 的"同模块重载不遮蔽"规则全部注册；mangled 名只作本 map 的唯一键）
			FunctionSymbol reg=table.registerExternalFunction(
					src.originalName!=null?src.originalName:src.name,moduleName,src);
			reg.ownerModule=moduleName;
		}
		for(Map.Entry<String,VariableSymbol> e: globals.entrySet()){
			VariableSymbol v=e.getValue();
			v.fromModule=moduleName;
			table.registerExternalGlobal(v);
		}
		for(Map.Entry<String,TypeSymbol> e: types.entrySet()){
			e.getValue().fromModule=moduleName;
			table.registerExternalType(e.getValue());
		}
		// 接口槽表整体继承（依赖的依赖已折叠进 interfaceBases/Slots）：
		// 跨模块虚调用（std 代码分派本模块 COMDAT 对象）必须用同一套槽号。
		table.inheritInterfaceSlots(interfaceBases,interfaceSlots);
	}
}