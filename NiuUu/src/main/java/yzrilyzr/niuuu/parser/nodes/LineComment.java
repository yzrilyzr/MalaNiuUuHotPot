package yzrilyzr.niuuu.parser.nodes;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class LineComment extends Trivia{
	public String comment;
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		sb.append("//").append(comment);
		return sb.toString();
	}
	@Override
	public String toString(){
		return "LineComment{"+
			   "comment='"+comment+'\''+
			   '}';
	}
}
