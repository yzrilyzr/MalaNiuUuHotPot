package yzrilyzr.loosoo;
/**
 * LoOsOo 诊断级别。
 * <p>
 * Lint 只报告“不影响预期结果”的问题，因此默认全部是 {@link #WARNING}；{@link #INFO}
 * 留给纯建议类规则（例如可以使用增强 for）。真正的编译错误仍由 NiuUu 编译器负责。
 */
public enum LintSeverity{
	INFO("提示"),
	WARNING("警告");
	public final String displayName;
	LintSeverity(String displayName){
		this.displayName=displayName;
	}
}
