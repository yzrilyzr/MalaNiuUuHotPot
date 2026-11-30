package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 语义分析阶段的纯工具方法。
 * 不持有状态，可被 S1~S5 任意调用。
 */
public final class SemanticUtil{
	private SemanticUtil(){}
	public static int alignUp(int offset,int align){
		return (offset+align-1)&-align;
	}
	/**
	 * 从类型名里抽出所有模板实例化名。
	 * SharedPtr&lt;SharedPtr&lt;MyClass&gt;&gt; → ["SharedPtr&lt;MyClass&gt;", "SharedPtr&lt;SharedPtr&lt;MyClass&gt;&gt;"]
	 */
	public static List<String> extractTemplateInstances(String typeName){
		List<String> result=new ArrayList<>();
		int i=0;
		while(i<typeName.length()){
			int lt=typeName.indexOf('<',i);
			if(lt<0) break;
			int depth=0;
			int j=lt;
			while(j<typeName.length()){
				char c=typeName.charAt(j);
				if(c=='<') depth++;
				else if(c=='>'){
					depth--;
					if(depth==0) break;
				}
				j++;
			}
			if(j<typeName.length()){
				result.add(typeName.substring(i,j+1));
			}
			i=j+1;
		}
		return result;
	}
	/**
	 * 替换类型名里出现的模板参数。
	 */
	public static String substituteType(String typeName,Map<String,String> subst){
		if(typeName==null) return null;
		StringBuilder sb=new StringBuilder();
		int i=0;
		while(i<typeName.length()){
			char c=typeName.charAt(i);
			if(Character.isLetter(c)||c=='_'){
				int j=i;
				while(j<typeName.length()&&(Character.isLetterOrDigit(typeName.charAt(j))||typeName.charAt(j)=='_')){
					j++;
				}
				String ident=typeName.substring(i,j);
				String rep=subst.get(ident);
				sb.append(rep!=null?rep:ident);
				i=j;
			}
			else{
				sb.append(c);
				i++;
			}
		}
		return sb.toString();
	}
	/**
	 * 按顶层逗号切分模板实参列表（忽略嵌套尖括号内的逗号）。
	 */
	public static List<String> splitTopLevel(String s){
		List<String> result=new ArrayList<>();
		int depth=0;
		int start=0;
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c=='<') depth++;
			else if(c=='>') depth--;
			else if(c==','&&depth==0){
				result.add(s.substring(start,i).trim());
				start=i+1;
			}
		}
		if(start<s.length()) result.add(s.substring(start).trim());
		return result;
	}
	public static void error(String message,ASTNode node){
		throw new SemanticException(message+"  "+(node==null?"":node.toSource(new ToSourceConfig(),0)));
	}
}