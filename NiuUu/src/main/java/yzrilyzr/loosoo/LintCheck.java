package yzrilyzr.loosoo;
/**
 * 单条 Lint 规则。
 * <p>
 * 每条规则独立、无状态；{@link LoOsOoLinter} 逐条运行并隔离异常，
 * 保证某条规则写错时不会影响编译器本身。
 */
public interface LintCheck{
	String name();
	void run(LintContext ctx);
}
