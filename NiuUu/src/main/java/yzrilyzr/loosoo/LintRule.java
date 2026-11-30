package yzrilyzr.loosoo;
/**
 * LoOsOo Lint 规则清单（对应 malabehavior.md「LoOsOo Lint 检查器」一节）。
 * <p>
 * 编号稳定，便于在配置里禁用单条规则：{@code -Dmala.lint.disable=LOO005,LOO012}。
 */
public enum LintRule{
	/**
	 * 类实例字段互相引用，形成 ARC 环。
	 */
	CIRCULAR_REFERENCE("LOO001","循环引用",LintSeverity.WARNING),
	/**
	 * 声明后从未读取的变量 / 字段 / 函数 / 类型 / 导入。
	 */
	UNUSED_SYMBOL("LOO002","未使用的符号",LintSeverity.WARNING),
	/**
	 * 条件恒真/恒假导致的死分支。
	 */
	DEAD_BRANCH("LOO003","恒定的条件分支",LintSeverity.WARNING),
	/**
	 * return / throw / break / continue 之后不可达的语句。
	 */
	UNREACHABLE_CODE("LOO004","不可达代码",LintSeverity.WARNING),
	/**
	 * 循环体内用 + 拼接字符串。
	 */
	STRING_CONCAT_IN_LOOP("LOO005","循环内字符串拼接",LintSeverity.WARNING),
	/**
	 * 访问很可能为 null 的引用。
	 */
	POSSIBLE_NULL_ACCESS("LOO006","可能为空的引用访问",LintSeverity.WARNING),
	/**
	 * 按值拷贝大 struct。
	 */
	LARGE_STRUCT_COPY("LOO007","大型 struct 拷贝",LintSeverity.INFO),
	/**
	 * 重复的函数 / 方法 / 代码块（支持跨类、跨源文件）。
	 */
	DUPLICATE_CODE("LOO008","重复代码",LintSeverity.WARNING),
	/**
	 * 不符合 Java 命名规范。
	 */
	NAMING_CONVENTION("LOO009","命名规范",LintSeverity.WARNING),
	/**
	 * 注释量明显超过代码量。
	 */
	EXCESSIVE_COMMENTS("LOO010","大量注释",LintSeverity.INFO),
	/**
	 * 标识符里的单词不在字典内，且能给出近似建议。
	 */
	TYPO("LOO011","可能的拼写错误",LintSeverity.WARNING),
	/**
	 * 条件里赋值、自赋值、两侧名字高度相似等可疑赋值。
	 */
	SUSPICIOUS_ASSIGNMENT("LOO012","可疑赋值",LintSeverity.WARNING),
	/**
	 * 循环逐个填充数组，可以改用 Arrays.fill。
	 */
	ARRAY_FILL("LOO013","可改用 Arrays.fill",LintSeverity.INFO),
	/**
	 * 经典 for 只是顺序访问数组，可以改用增强 for。
	 */
	ENHANCED_FOR("LOO014","可使用增强 for",LintSeverity.INFO),
	/**
	 * 当前上下文里多余的可见性修饰符。
	 */
	REDUNDANT_MODIFIER("LOO015","冗余修饰符",LintSeverity.INFO),
	/**
	 * 装箱值未判空 / 未使用 fallback 就拆箱，或强制 cast 拆箱。
	 */
	UNSAFE_UNBOXING("LOO016","不安全的拆箱",LintSeverity.WARNING);
	public final String code;
	public final String title;
	public final LintSeverity defaultSeverity;
	LintRule(String code,String title,LintSeverity defaultSeverity){
		this.code=code;
		this.title=title;
		this.defaultSeverity=defaultSeverity;
	}
}
