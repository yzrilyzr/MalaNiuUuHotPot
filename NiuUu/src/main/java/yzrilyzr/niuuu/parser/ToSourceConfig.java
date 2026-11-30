package yzrilyzr.niuuu.parser;
import yzrilyzr.niuuu.parser.nodes.CodeBlock;

public class ToSourceConfig{
	public boolean typeFirst=false;
	public static void appendStmtOrCodeBlock(StringBuilder sb,ASTNode n,ToSourceConfig cfg,int depth){
		if(n==null){
			sb.append(";");
			return;
		}
		if(n.getType()==ASTType.BLOCK){
			sb.append(removeFirstIndent((CodeBlock)n,cfg,depth));
			return;
		}
		sb.append("\n");
		makeIndent(sb,depth+1);
		sb.append(removeIndent(n.toSource(cfg,depth))).append(";");
	}
	public static String removeFirstIndent(CodeBlock code,ToSourceConfig cfg,int depth){
		String s2=code.toSource(cfg,depth);
		if(s2.startsWith("\t")){
			for(int i=0;i<s2.length();i++){
				if(s2.charAt(i)=='{'){
					s2=s2.substring(i);
					break;
				}
			}
		}
		return s2;
	}
	public static void makeIndent(StringBuilder sb,int s){
		for(int i=0;i<s;i++){
			sb.append("\t");
		}
	}
	public static String removeIndent(String s){
		if(s==null) return null; // 安全防 NPE
		int idx=0;
		// 只要没越界且当前字符是 \t，索引就往前推
		while(idx<s.length()&&s.charAt(idx)=='\t'){
			idx=idx+1;
		}
		// 如果全是 \t，或者根本没有 \t，直接返回原对象（省去一次分配）
		if(idx==0||idx==s.length()){
			return s;
		}
		// 只做一次真正的字符串切片！时间复杂度 O(n)，只分配一次内存
		return s.substring(idx);
	}
}
