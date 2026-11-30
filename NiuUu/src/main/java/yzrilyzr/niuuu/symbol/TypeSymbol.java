package yzrilyzr.niuuu.symbol;
import yzrilyzr.niuuu.parser.ASTNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class TypeSymbol extends Symbol{
	public final List<String> interfaces=new ArrayList<>();
	// 实例成员
	public final Map<String,FieldSymbol> fields=new LinkedHashMap<>();
	public final Map<String,FunctionSymbol> methods=new LinkedHashMap<>();
	// 静态成员（新增）
	public final Map<String,FieldSymbol> staticFields=new LinkedHashMap<>();
	public final Map<String,FunctionSymbol> staticMethods=new LinkedHashMap<>();
	// 静态常量（原有，保留兼容）
	public final Map<String,FieldSymbol> staticConsts=new LinkedHashMap<>();
	/**
	 * C-44：本类型编译期常量值判重（enum 成员 + 静态 const 的折叠结果共用）。
	 * key 形如 `num:92` / `str:abc`（与 CodeUtil.staticValueKey 对齐）。
	 */
	public final java.util.Set<String> usedConstValueKeys=new java.util.HashSet<>();
	// 模板参数（按声明顺序）；非空 = 模板类型
	public final java.util.Set<String> templateParams=new java.util.LinkedHashSet<>();
	/**
	 * 模板参数约束：参数名 → OR 分支列表（每个分支是 AND 类型名列表）。
	 * 例：`class Box<T: A &amp; B | C>` → T=[[A,B],[C]]
	 */
	public final java.util.Map<String,java.util.List<java.util.List<String>>>
			templateConstraints=new java.util.LinkedHashMap<>();
	/**
	 * 源码里写的类型名（不含文件限定）；{@link #name} 可能被外部注册改写
	 */
	public final String simpleName;
	/**
	 * typealias 的目标类型名（透明展开用；null = 不是别名）
	 */
	public String aliasTarget;
	public boolean isInterface;
	public boolean isStruct;
	public boolean isEnum;
	public boolean isExported;//是否导出给其他模块
	/**
	 * 所属模块（外部依赖注册的类型填依赖模块名；本模块类型为 null）。
	 * 跨模块判断：fromModule != null 且 != 当前模块名 → 外部类型。
	 */
	public String fromModule;
	/**
	 * 声明所在源文件（{@code root.sourceName}）。null = public（项目级可见）。
	 * <p>
	 * malabehavior「顶层可见性修饰」：非 public 的顶层类型只在本源文件可见，
	 * 不同源文件可以各自声明同名类型。可见性用本字段 + 符号表按文件的查找实现，
	 * {@link #name} 保持源码里的名字（mangle / 类型比较都依赖它），
	 * 需要运行期唯一标识时用 {@link #runtimeName()}。
	 */
	public String sourceName;
	public int size=-1;
	public TypeLayout typeLayout;
	public String enumValueType;
	public TypeSymbol(String name){
		super(name,"type");
		this.simpleName=name;
	}
	public TypeSymbol(String name,ASTNode decl){
		super(name,"type",decl);
		this.simpleName=name;
	}
	/**
	 * 运行期唯一名：ClassMeta / VTable / 静态字段 / 方法 mangle 用。
	 * <p>
	 * 非 public 类型在不同源文件可以同名，因此这些运行期标识必须带文件限定，
	 * 否则两个文件的同名类型会共用一份 ClassMeta/type_id、方法名也会撞车
	 * （链接器 functionOffsets 后者覆盖前者 → 调错方法）。
	 */
	public String runtimeName(){
		return sourceName==null?name:name+"@"+sourceName;
	}
	public FieldSymbol defineField(String name,String typeName,ASTNode decl){
		FieldSymbol f=defineField(name,typeName);
		f.declaration=decl;
		return f;
	}
	// 实例字段
	public FieldSymbol defineField(String name,String typeName){
		FieldSymbol f=new FieldSymbol(name,typeName);
		fields.put(name,f);
		return f;
	}
	public FieldSymbol defineStaticField(String name,String typeName,ASTNode decl){
		FieldSymbol f=defineStaticField(name,typeName);
		f.declaration=decl;
		return f;
	}
	// 静态字段
	public FieldSymbol defineStaticField(String name,String typeName){
		FieldSymbol f=new FieldSymbol(name,typeName);
		f.isStatic=true;
		staticFields.put(name,f);
		return f;
	}
	public FieldSymbol defineStaticConst(String name,String typeName,ASTNode decl){
		FieldSymbol f=defineStaticConst(name,typeName);
		f.declaration=decl;
		return f;
	}
	// 静态常量
	public FieldSymbol defineStaticConst(String name,String typeName){
		FieldSymbol f=new FieldSymbol(name,typeName);
		f.isStatic=true;
		staticConsts.put(name,f);
		return f;
	}
	public FunctionSymbol defineMethod(String mangledName,ASTNode decl){
		FunctionSymbol fn=defineMethod(mangledName);
		fn.declaration=decl;
		return fn;
	}
	// 实例方法
	public FunctionSymbol defineMethod(String mangledName){
		FunctionSymbol fn=new FunctionSymbol(mangledName);
		methods.put(mangledName,fn);
		return fn;
	}
	public FunctionSymbol defineStaticMethod(String mangledName,ASTNode decl){
		FunctionSymbol fn=defineStaticMethod(mangledName);
		fn.declaration=decl;
		return fn;
	}
	// 静态方法
	public FunctionSymbol defineStaticMethod(String mangledName){
		FunctionSymbol fn=new FunctionSymbol(mangledName);
		fn.isStatic=true;
		staticMethods.put(mangledName,fn);
		return fn;
	}
}