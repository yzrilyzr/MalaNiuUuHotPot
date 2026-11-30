package yzrilyzr.niuuu.parser;
import org.sjf4j.JsonObject;
import yzrilyzr.ast.Token;
import yzrilyzr.ast.TokenReader;
import yzrilyzr.niuuu.parser.nodes.Trivia;
import yzrilyzr.niuuu.scope.Scope;

import java.util.ArrayList;
import java.util.List;

public abstract class ASTNode implements java.io.Serializable{
	public final List<Trivia> comments=new ArrayList<>();
	/**
	 * 修饰符名字集合（{@code public} / {@code native} / {@code static} / {@code const} …）。
	 * <p>
	 * 语义阶段（S1~S5）之前，修饰符是 {@code MODIFIER} 子节点；进入 IR 之前由
	 * {@code ir.NiuUuASTToIRPrep} 把子节点剥离，名称缓存到这里 —— 因为 {@code MODIFIER}
	 * 是纯前端节点（IR 输入里不允许出现），但其中少数几条仍会影响代码生成：
	 * {@code public} 参与符号名修饰、{@code native} 决定调用约定、{@code static}
	 * 决定是否需要隐式 this。
	 */
	public java.util.Set<String> modifierFlags;
	public transient Token srcToken;
	public transient ASTNode parent;
	public transient Scope scope;
	public final void setSourceIndex(TokenReader tokens){
		this.srcToken=tokens.getToken();
	}
	public final void setSourceIndex(Token token){
		this.srcToken=token;
	}
	public abstract ASTType getType();
	public abstract void setParent(ASTNode newParent);
	public void addComment(Trivia c){
		comments.add(c);
	}
	public final void setSourceIndex(ASTNode node){
		this.srcToken=node.srcToken;
	}
	public List<ASTNode> getChildren(){
		List<ASTNode> l=new ArrayList<>();
		visit(node->{
			if(node==null) return false;
			if(node==ASTNode.this) return true;
			l.add(node);
			return false;
		});
		return l;
	}
	public abstract void visit(ASTNodeVisitor v);
	@Override
	public String toString(){
		return toSource(new ToSourceConfig(),0)+"\n\n"+toJson().toJson();
	}
	public abstract String toSource(ToSourceConfig cfg,int depth);
	public abstract JsonObject toJson();
	public int getPrecedence(){
		return Integer.MIN_VALUE;
	}
}

