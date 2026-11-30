package yzrilyzr.loosoo;
import java.util.Objects;

/**
 * 一条 Lint 诊断。
 * <p>
 * 约定：{@link #line} / {@link #column} 是给人和 IDE 看的 1 基坐标；AST 的 Token
 * 坐标是 0 基，转换在 {@link LintContext} 里完成。
 */
public final class LintIssue implements Comparable<LintIssue>{
	public final LintRule rule;
	public final LintSeverity severity;
	public final String file;
	public final int line;
	public final int column;
	public final String message;
	/**
	 * 出问题的源码行（裁剪过），便于日志里直接看到上下文。
	 */
	public final String snippet;
	public LintIssue(LintRule rule,LintSeverity severity,String file,int line,int column,
					 String message,String snippet){
		this.rule=Objects.requireNonNull(rule);
		this.severity=severity==null?rule.defaultSeverity:severity;
		this.file=file==null?"":file;
		this.line=Math.max(1,line);
		this.column=Math.max(1,column);
		this.message=message==null?"":message;
		this.snippet=snippet==null?"":snippet;
	}
	@Override
	public String toString(){
		return format();
	}
	/**
	 * 编译器日志 / 终端使用的单行格式：
	 * {@code path/file.mala:12:5: warning [LOO002] 未使用的符号: 'x'（已赋值但从未读取）}
	 */
	public String format(){
		StringBuilder sb=new StringBuilder();
		sb.append(file.isEmpty()?"<unknown>":file)
		  .append(':').append(line)
		  .append(':').append(column)
		  .append(": ").append(severity.name().toLowerCase())
		  .append(" [").append(rule.code).append("] ")
		  .append(message);
		if(!snippet.isEmpty()){
			sb.append("\n    ").append(snippet);
		}
		return sb.toString();
	}
	@Override
	public int compareTo(LintIssue o){
		int c=file.compareTo(o.file);
		if(c!=0) return c;
		c=Integer.compare(line,o.line);
		if(c!=0) return c;
		c=Integer.compare(column,o.column);
		if(c!=0) return c;
		c=rule.code.compareTo(o.rule.code);
		if(c!=0) return c;
		return message.compareTo(o.message);
	}
}
