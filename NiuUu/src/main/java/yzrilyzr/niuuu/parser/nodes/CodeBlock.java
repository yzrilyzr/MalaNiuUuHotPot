package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.*;

import java.util.ArrayList;
import java.util.List;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;
import static yzrilyzr.niuuu.parser.ToSourceConfig.removeIndent;

public class CodeBlock extends ASTNode{
	public final ArrayList<Modifier> modifiers=new ArrayList<>();
	public List<ASTNode> nodes=new ArrayList<>();
	/**
	 * 这个块属于哪个源文件（可空）。
	 * <p>
	 * 只有"跨文件合成的块"才填：顶层语句降级把每个文件的顶层语句各包一层块塞进同一个
	 * {@code _module_load_} 函数体（见 {@code NiuUuModuleLoadLowering}）。IR 进这类块时
	 * 切换 {@code symbolTable.currentSource}，于是 {@code __niuuu_current_source_name()}、
	 * 私有类型可见性、{@code g_v_<文件>_} 的 mangle 仍然按文件区分 —— 不需要 IR 认识
	 * 哪个函数是"模块加载"。
	 */
	public String sourceName;
	public boolean isUnsafe(){
		return yzrilyzr.niuuu.parser.ASTUtil.hasModifierFlag(this,"unsafe");
	}
	@Override
	public ASTType getType(){
		return ASTType.BLOCK;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNodes(nodes,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		if(nodes.isEmpty()){
			if(comments.isEmpty()) return "{}";
			makeIndent(sb,depth);
			for(ASTNode n: modifiers){
				sb.append(n.toSource(cfg,depth)).append(" ");
			}
			sb.append("{\n");
			for(Trivia c: comments){
				sb.append(c.toSource(cfg,depth+1)).append("\n");
			}
			makeIndent(sb,depth);
			sb.append("}");
			return sb.toString();
		}
		makeIndent(sb,depth);
		for(ASTNode n: modifiers){
			sb.append(n.toSource(cfg,depth)).append(" ");
		}
		sb.append("{\n");
		ASTUtil.emitNodesWithComments(sb,comments,nodes,cfg,depth+1,(o,n)->{
			makeIndent(o,depth+1);
			o.append(removeIndent(n.toSource(cfg,depth+1)));
			if(!isCompleteStatementNode(n)){
				o.append(";");
			}
		});
		makeIndent(sb,depth);
		sb.append("}");
		return sb.toString();
	}
	public static boolean isCompleteStatementNode(ASTNode n){
		return switch(n.getType()){
			case VAR_STMT,FUNC_CALL,EXPR_BINARY,EXPR_UNARY,EXPR_TERNARY,RETURN_STMT,DELETE_STMT,BREAK_STMT,CONTINUE_STMT,GOTO_STMT,MATCH_EXPR ->
					false;
			default -> true;
		};
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			visitNodes(nodes,v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray mods=new JsonArray();
		for(ASTNode m: modifiers) mods.add(m.toJson());
		JsonArray arr=new JsonArray();
		for(ASTNode n: nodes) arr.add(n.toJson());
		return JsonObject.of("astType",getType().name(),"modifiers",mods,"nodes",arr);
	}
}
