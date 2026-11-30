package yzrilyzr.loosoo;
import yzrilyzr.util.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * 一次 Lint 的完整结果。
 */
public final class LintReport{
	private final List<LintIssue> issues=new ArrayList<>();
	/**
	 * 被检查过的源文件数（用于摘要）。
	 */
	public int checkedFiles;
	public void addAll(List<LintIssue> list){
		if(list!=null) issues.addAll(list);
	}
	public List<LintIssue> issues(){
		issues.sort(null);
		return Collections.unmodifiableList(issues);
	}
	public List<LintIssue> issuesOf(String file){
		List<LintIssue> out=new ArrayList<>();
		for(LintIssue i: issues){
			if(i.file.equals(file)) out.add(i);
		}
		out.sort(null);
		return out;
	}
	/**
	 * 复制一份，只保留指定文件的诊断。
	 */
	public LintReport filter(String file){
		LintReport out=new LintReport();
		out.checkedFiles=1;
		for(LintIssue i: issues){
			if(i.file.equals(file)) out.add(i);
		}
		return out;
	}
	public void add(LintIssue issue){
		if(issue!=null) issues.add(issue);
	}
	public boolean isEmpty(){
		return issues.isEmpty();
	}
	public int size(){
		return issues.size();
	}
	public void print(){
		System.out.println(toText());
	}
	public void print(Logger logger){
		if(logger==null){
			print();
			return;
		}
		for(String line: toText().split("\\R")){
			if(!line.isEmpty()) logger.w("LoOsOo",line);
		}
	}
	public void writeTo(File file) throws IOException{
		File parent=file.getParentFile();
		if(parent!=null&&!parent.exists()&&!parent.mkdirs()){
			throw new IOException("无法创建目录: "+parent);
		}
		Files.writeString(file.toPath(),toText(),StandardCharsets.UTF_8);
	}
	public String toText(){
		List<LintIssue> sorted=new ArrayList<>(issues);
		sorted.sort(null);
		StringBuilder sb=new StringBuilder();
		String lastFile=null;
		for(LintIssue i: sorted){
			if(!i.file.equals(lastFile)){
				if(lastFile!=null) sb.append('\n');
				sb.append("== ").append(i.file.isEmpty()?"<unknown>":i.file).append(" ==\n");
				lastFile=i.file;
			}
			sb.append(i.format()).append('\n');
		}
		if(!sorted.isEmpty()) sb.append('\n');
		sb.append("LoOsOo: 检查 ").append(checkedFiles).append(" 个源文件，")
		  .append(issues.size()).append(" 条提示");
		if(!issues.isEmpty()){
			sb.append("（");
			boolean first=true;
			for(Map.Entry<LintRule,Integer> e: countByRule().entrySet()){
				if(!first) sb.append(", ");
				sb.append(e.getKey().title).append(' ').append(e.getValue());
				first=false;
			}
			sb.append("）");
		}
		return sb.toString();
	}
	public Map<LintRule,Integer> countByRule(){
		Map<LintRule,Integer> out=new EnumMap<>(LintRule.class);
		for(LintIssue i: issues) out.merge(i.rule,1,Integer::sum);
		return out;
	}
}
