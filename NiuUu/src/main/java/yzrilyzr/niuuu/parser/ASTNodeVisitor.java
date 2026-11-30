package yzrilyzr.niuuu.parser;
public interface ASTNodeVisitor{
	// 只能在 AST 节点内调用，禁止外部包调用
	boolean visit(ASTNode node);
}