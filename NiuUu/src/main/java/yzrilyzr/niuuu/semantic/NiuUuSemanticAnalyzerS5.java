package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;

import java.util.ArrayList;
import java.util.List;

/**
 * S5 —— Scope 展开 + Drop 插入
 * <p>
 * 目标：把 {@link CodeBlock} 显式化为带清理逻辑的形式。
 * <p>
 * 目前实现的策略（最小可用版）：
 * <ul>
 *   <li>遍历 AST，为每个 CodeBlock 建立清理列表（基于 S4 的 scopeDrops）</li>
 *   <li>为提前 return 建立独立的清理序列</li>
 *   <li>不修改 AST 结构（保留 ArrayLiteral 等节点）；具体汇编级展开交给 IR 生成</li>
 * </ul>
 */
public class NiuUuSemanticAnalyzerS5{
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final S4Result s4;
	private final S5Result result=new S5Result();
	public NiuUuSemanticAnalyzerS5(ArrayList<NiuUuASTRoot> astRoots,
								   NiuUuSymbolTable symbolTable,
								   S4Result s4){
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.s4=s4;
	}
	public S5Result analyze(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			walk(ast.nodes,null);
		}
		return result;
	}
	// ============================================================
	// 递归遍历
	// ============================================================
	private void walk(List<ASTNode> nodes,List<ValueDeclarator> outerScopeRefs){
		if(nodes==null) return;
		for(ASTNode node: nodes){
			walkNode(node,outerScopeRefs);
		}
	}
	private void walkNode(ASTNode node,List<ValueDeclarator> outerRefs){
		if(node==null) return;
		switch(node.getType()){
			case BLOCK -> {
				CodeBlock blk=(CodeBlock)node;
				// 建立清理序列
				List<ASTNode> cleanup=new ArrayList<>();
				List<ValueDeclarator> drops=s4.scopeDrops.get(blk);
				if(drops!=null){
					for(ValueDeclarator v: drops){
						if(Boolean.TRUE.equals(s4.varHoldsRef.get(v))){
							cleanup.add(makeReleasePlaceholder(v));
						}
					}
				}
				result.finalCleanup.put(blk,cleanup);
				// 递归处理内部节点
				walk(blk.nodes,outerRefs);
			}
			case RETURN_STMT -> {
				ReturnStatement rs=(ReturnStatement)node;
				if(outerRefs!=null&&!outerRefs.isEmpty()){
					List<ASTNode> cleanup=new ArrayList<>();
					for(int i=outerRefs.size()-1;i>=0;i--){
						ValueDeclarator v=outerRefs.get(i);
						if(Boolean.TRUE.equals(s4.varHoldsRef.get(v))){
							cleanup.add(makeReleasePlaceholder(v));
						}
					}
					if(!cleanup.isEmpty()){
						result.earlyReturnCleanup.put(rs,cleanup);
					}
				}
				if(rs.expr!=null) walkNode(rs.expr,null);
			}
			case IF_STMT -> {
				IfStatement is=(IfStatement)node;
				walkNode(is.condition,outerRefs);
				walkNode(is.thenPart,outerRefs);
				walkNode(is.elsePart,outerRefs);
			}
			case WHILE_STMT -> {
				WhileStatement ws=(WhileStatement)node;
				walkNode(ws.condition,outerRefs);
				walkNode(ws.body,outerRefs);
			}
			case FOR_STMT -> {
				ForStatement fs=(ForStatement)node;
				walkNode(fs.initializer,outerRefs);
				walkNode(fs.condition,outerRefs);
				walkNode(fs.increment,outerRefs);
				walkNode(fs.body,outerRefs);
			}
			case TRY_STMT -> {
				TryStatement ts=(TryStatement)node;
				if(ts.tryBlock!=null) walkNode(ts.tryBlock,outerRefs);
				for(CatchCause cc: ts.catchCauses){
					if(cc!=null) walkNode(cc.block,outerRefs);
				}
				if(ts.finallyBlock!=null) walkNode(ts.finallyBlock,outerRefs);
			}
			case FUNC_CALL -> {
				FunctionCall fc=(FunctionCall)node;
				if(fc.callee!=null) walkNode(fc.callee,outerRefs);
				if(fc.args!=null){
					for(ASTNode a: fc.args.args) walkNode(a,outerRefs);
				}
			}
			case EXPR_BINARY -> {
				BinaryExpr be=(BinaryExpr)node;
				// 标注赋值动作（不修改 AST，只在结果里记录）
				S4Result.AssignAction action=s4.assignActions.get(be);
				if(action!=null){
					// 将来 IR 生成时按 action 决定是否插 retain/release
					result.rewritten=true;
				}
				walkNode(be.left,outerRefs);
				walkNode(be.right,outerRefs);
			}
			case EXPR_UNARY -> {
				walkNode(((UnaryExpr)node).operand,outerRefs);
			}
			case EXPR_TERNARY -> {
				TernaryExpr te=(TernaryExpr)node;
				walkNode(te.condition,outerRefs);
				walkNode(te.trueExpr,outerRefs);
				walkNode(te.falseExpr,outerRefs);
			}
			case MEMBER_ACCESS -> {
				walkNode(((MemberAccessExpr)node).object,outerRefs);
			}
			case SUBSCRIPT_EXPR -> {
				SubscriptExpr se=(SubscriptExpr)node;
				walkNode(se.array,outerRefs);
				walkNode(se.index,outerRefs);
			}
			case STATIC_CAST -> {
				walkNode(((StaticCast)node).expr,outerRefs);
			}
			case EXPR_NEW -> {
				NewExpr ne=(NewExpr)node;
				if(ne.args!=null){
					for(ASTNode a: ne.args.args) walkNode(a,outerRefs);
				}
			}
			default -> {
			}
		}
	}
	// ============================================================
	// 占位节点：release 调用标记
	// ============================================================
	/**
	 * 目前用一个 FUNC_CALL 节点占位表示"obj_release(var)"。
	 * 将来 IR 生成器会把它翻译成具体指令。
	 */
	private ASTNode makeReleasePlaceholder(ValueDeclarator v){
		FunctionCall fc=new FunctionCall();
		fc.callee=new Identifier("obj_release");
		ArgumentList args=new ArgumentList();
		args.args.add(new Identifier(v.name.value));
		fc.args=args;
		return fc;
	}
}