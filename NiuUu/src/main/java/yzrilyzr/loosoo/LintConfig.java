package yzrilyzr.loosoo;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Lint 阈值与规则开关。
 * <p>
 * 可以通过系统属性覆盖（不传则使用下面的默认值）：
 * <ul>
 *   <li>{@code -Dmala.lint.disable=LOO005,LOO012} —— 禁用指定规则</li>
 *   <li>{@code -Dmala.lint.largeStructBytes=64} —— 大 struct 阈值</li>
 *   <li>{@code -Dmala.lint.commentRatio=0.5} —— 注释/代码行数比阈值</li>
 *   <li>{@code -Dmala.lint.minCommentLines=20} —— 触发“大量注释”的最少注释行</li>
 *   <li>{@code -Dmala.lint.duplicateMinStatements=3} —— 重复代码块最少语句数</li>
 * </ul>
 */
public final class LintConfig{
	/**
	 * 被禁用的规则编号。
	 */
	public final Set<String> disabledRules=new HashSet<>();
	/**
	 * 超过该字节数的 struct 按值拷贝时提示。
	 */
	public int largeStructBytes=64;
	/**
	 * 注释行数 >= 代码行数 * 该比例时提示。
	 */
	public double commentRatio=0.5;
	/**
	 * 少于该注释行数不触发“大量注释”。
	 */
	public int minCommentLines=20;
	/**
	 * 连续注释达到该行数时单独提示。
	 */
	public int maxConsecutiveCommentLines=15;
	/**
	 * 重复代码块最少语句数。
	 */
	public int duplicateMinStatements=3;
	/**
	 * 重复代码块规范化后的最少字符数。
	 */
	public int duplicateMinChars=60;
	/**
	 * 拼写检查允许的最大编辑距离。
	 */
	public int typoMaxDistance=1;
	public static LintConfig defaults(){
		return new LintConfig();
	}
	public static LintConfig fromSystemProperties(){
		LintConfig c=new LintConfig();
		c.largeStructBytes=intProp("mala.lint.largeStructBytes",c.largeStructBytes);
		c.commentRatio=doubleProp("mala.lint.commentRatio",c.commentRatio);
		c.minCommentLines=intProp("mala.lint.minCommentLines",c.minCommentLines);
		c.maxConsecutiveCommentLines=intProp("mala.lint.maxConsecutiveCommentLines",
											 c.maxConsecutiveCommentLines);
		c.duplicateMinStatements=intProp("mala.lint.duplicateMinStatements",
										 c.duplicateMinStatements);
		c.duplicateMinChars=intProp("mala.lint.duplicateMinChars",c.duplicateMinChars);
		c.typoMaxDistance=intProp("mala.lint.typoMaxDistance",c.typoMaxDistance);
		String disabled=System.getProperty("mala.lint.disable","");
		for(String s: disabled.split(",")){
			s=s.trim();
			if(!s.isEmpty()) c.disabledRules.add(s);
		}
		return c;
	}
	private static int intProp(String key,int def){
		try{
			String v=System.getProperty(key);
			return v==null?def:Integer.parseInt(v.trim());
		}catch(Exception e){
			return def;
		}
	}
	private static double doubleProp(String key,double def){
		try{
			String v=System.getProperty(key);
			return v==null?def:Double.parseDouble(v.trim());
		}catch(Exception e){
			return def;
		}
	}
	public static LintConfig none(){
		LintConfig c=new LintConfig();
		for(LintRule r: LintRule.values()) c.disabledRules.add(r.code);
		return c;
	}
	public boolean isEnabled(LintRule rule){
		return !disabledRules.contains(rule.code);
	}
	public Set<String> disabledRules(){
		return Collections.unmodifiableSet(disabledRules);
	}
}
