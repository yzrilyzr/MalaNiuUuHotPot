package yzrilyzr.niuuu.symbol;
/**
 * 字段
 */
public class FieldSymbol extends Symbol{
	/**
	 * 字段类型名。非常量字段在符号收集期定型；static const 用表达式初始化时
	 * （C-44 折叠）可能晚定型 —— foldStaticConsts 会回填，所以不能再是 final。
	 */
	public String typeName;
	public boolean isStatic;
	public boolean isConst;
	/**
	 * item 10：`mutable var x: int;` —— 该字段不算在"方法是否 const"的推断里
	 * （规范 struct/class："实例方法可以修改自身（非const），也可以不修改自身（const），
	 * 编译期推断，mutable 的字段不算在 const 内"）。
	 */
	public boolean isMutable;
	/**
	 * 声明所在源文件（{@code symbolTable.currentSource}）。null = public / 未知。
	 * 成员可见性按**源文件**判定：非 public 成员只允许本文件访问（见 S2 checkAccess）。
	 */
	public String sourceName;
	public int offset=-1;
	/**
	 * enum 成员 / 静态常量的编译期值（right 必须是字面量，编译期填充）
	 */
	public long constValue;
	public boolean hasConstValue;
	/**
	 * enum String 成员：rodata string_t 的文本（null 表示空引用字符串）
	 */
	public String constStringValue;
	public boolean hasConstString;
	public FieldSymbol(String name,String typeName){
		super(name,"field");
		this.typeName=typeName;
	}
}
