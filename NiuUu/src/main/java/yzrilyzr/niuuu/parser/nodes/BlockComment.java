package yzrilyzr.niuuu.parser.nodes;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class BlockComment extends Trivia{
	public String comment;
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("/*").append(comment).append("*/");
		return sb.toString();
	}
	@Override
	public String toString(){
		return "BlockComment{"+"comment='"+comment+'\''+'}';
	}
}
