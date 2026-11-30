package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static yzrilyzr.mala.CodeUtil.isPrimitiveType;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.stripGenerics;
import static yzrilyzr.niuuu.parser.ASTUtil.isLiteral;

/**
 * S4 —— 引用分析
 * <p>
 * 目标：为每个变量/表达式标注是否持有 ARC 引用，找出所有 retain / release 位置。
 * <p>
 * 规则（针对本项目）：
 * <ul>
 *   <li>指针类型 T* / T** / T[N]  → 不持有 ARC 引用（原始指针）</li>
 *   <li>基础类型（int/long/bool/...）    → 不持有</li>
 *   <li>struct 值类型                    → 不持有（值语义）</li>
 *   <li>class   → 持有 ARC 引用</li>
 * </ul>
 */
public class NiuUuSemanticAnalyzerS4{
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final S4Result result=new S4Result();
	public NiuUuSemanticAnalyzerS4(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
	}
	// ============================================================
	// 块级分析
	// ============================================================
	public S4Result analyze(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			analyzeBlock(ast.nodes,null);
		}
		return result;
	}
	/**
	 * 分析一个语句列表：
	 * - 收集直接子级的 ValueDeclarator，生成 drops 列表（逆序）
	 * - 递归到嵌套块
	 */
	private void analyzeBlock(List<ASTNode> nodes,CodeBlock ownerBlock){
		if(nodes==null) return;
		List<ValueDeclarator> locals=new ArrayList<>();
		for(ASTNode node: nodes){
			if(node==null) continue;
			analyzeNode(node,locals);
		}
		// drops 列表：逆序（后声明先释放）
		if(ownerBlock!=null&&!locals.isEmpty()){
			List<ValueDeclarator> drops=new ArrayList<>(locals);
			Collections.reverse(drops);
			result.scopeDrops.put(ownerBlock,drops);
		}
	}
	/**
	 * 分析单个节点
	 */
	private void analyzeNode(ASTNode node,List<ValueDeclarator> currentScopeLocals){
		if(node==null) return;
		switch(node.getType()){
			case VAR_STMT -> {
				ValueDeclStatement stmt=(ValueDeclStatement)node;
				if(stmt.values!=null){
					for(ValueDeclarator v: stmt.values){
						markVar(v);
						if(currentScopeLocals!=null) currentScopeLocals.add(v);
					}
				}
			}
			case BLOCK -> {
				CodeBlock blk=(CodeBlock)node;
				// 递归：新块有自己的作用域
				analyzeBlock(blk.nodes,blk);
			}
			case EXPR_BINARY -> {
				BinaryExpr be=(BinaryExpr)node;
				analyzeAssign(be);
				// 继续深入
				analyzeNode(be.left,null);
				analyzeNode(be.right,null);
			}
			case RETURN_STMT -> {
				ReturnStatement rs=(ReturnStatement)node;
				if(rs.expr!=null){
					// 简化：任何非字面量返回值都需要 retain（待 S5 细化）
					if(!isLiteral(rs.expr)){
						result.returnNeedsRetain.add(rs);
					}
					analyzeNode(rs.expr,null);
				}
			}
			case IF_STMT -> {
				IfStatement is=(IfStatement)node;
				analyzeNode(is.condition,null);
				analyzeNode(is.thenPart,null);
				analyzeNode(is.elsePart,null);
			}
			case WHILE_STMT -> {
				WhileStatement ws=(WhileStatement)node;
				analyzeNode(ws.condition,null);
				analyzeNode(ws.body,null);
			}
			case FOR_STMT -> {
				ForStatement fs=(ForStatement)node;
				analyzeNode(fs.initializer,null);
				analyzeNode(fs.condition,null);
				analyzeNode(fs.increment,null);
				analyzeNode(fs.body,null);
			}
			case TRY_STMT -> {
				TryStatement ts=(TryStatement)node;
				if(ts.tryBlock!=null) analyzeNode(ts.tryBlock,null);
				for(CatchCause cc: ts.catchCauses){
					if(cc!=null&&cc.block!=null) analyzeNode(cc.block,null);
				}
				if(ts.finallyBlock!=null) analyzeNode(ts.finallyBlock,null);
			}
			case FUNC_CALL -> {
				FunctionCall fc=(FunctionCall)node;
				if(fc.callee!=null) analyzeNode(fc.callee,null);
				if(fc.args!=null){
					for(ASTNode a: fc.args.args) analyzeNode(a,null);
				}
			}
			case EXPR_UNARY -> {
				analyzeNode(((UnaryExpr)node).operand,null);
			}
			case EXPR_TERNARY -> {
				TernaryExpr te=(TernaryExpr)node;
				analyzeNode(te.condition,null);
				analyzeNode(te.trueExpr,null);
				analyzeNode(te.falseExpr,null);
			}
			case MEMBER_ACCESS -> {
				analyzeNode(((MemberAccessExpr)node).object,null);
			}
			case SUBSCRIPT_EXPR -> {
				SubscriptExpr se=(SubscriptExpr)node;
				analyzeNode(se.array,null);
				analyzeNode(se.index,null);
			}
			case STATIC_CAST -> {
				analyzeNode(((StaticCast)node).expr,null);
			}
			default -> {
			}
		}
	}
	// ============================================================
	// 单个变量：判断是否持有 ARC 引用
	// ============================================================
	private void markVar(ValueDeclarator v){
		if(v==null) return;
		boolean holds=isRefType(v.type);
		result.varHoldsRef.put(v,holds);
	}
	/**
	 * 是否 ARC 引用类型（需要 retain/release）：
	 * - 指针 T* / T** → 否
	 * - 基础类型     → 否
	 * - struct 值类型 → 否
	 * - class  → 是
	 */
	private boolean isRefType(TypeInfo t){
		if(t==null||t.name==null||t.name.value==null) return true;
		if(t.isRawPtr) return false;
		String base=t.name.value;
		if(isPrimitiveType(normalizeTypeName(base))) return false;
		// 统一到 TypeTraits.resolve（接跨源兜底）。
		TypeSymbol ts=TypeTraits.resolve(symbolTable,stripGenerics(base));
		if(ts!=null){
			if(ts.isStruct) return false;
			if(ts.isEnum) return !isPrimitiveType(ts.enumValueType);
		}
		return !"void".equals(base);
	}
	private boolean isRefTypeByString(String typeName){
		if(typeName==null) return true;
		if(isPrimitiveType(typeName)) return false;
		// 统一到 TypeTraits.resolve（接跨源兜底）。
		TypeSymbol ts=TypeTraits.resolve(symbolTable,stripGenerics(typeName));
		if(ts!=null){
			if(ts.isStruct) return false;
			if(ts.isEnum){
				// enum 的引用性取决于它的值类型
				return !isPrimitiveType(ts.enumValueType);
			}
		}
		return !"void".equals(typeName);
	}
	// ============================================================
	// 赋值：分析是否触发 retain/release
	// ============================================================
	private void analyzeAssign(BinaryExpr be){
		if(be==null||be.op==null) return;
		if(!"=".equals(be.op)) return;
		S4Result.AssignAction action=new S4Result.AssignAction();
		// 简化规则：
		//   - 右侧是引用类型 → retainNew
		//   - 左侧目标原本可能有旧引用（变量或字段）→ releaseOld
		TypeInfo rightType=exprTypeOf(be.right);
		if(isRefType(rightType)){
			action.retainNew=true;
		}
		// 目标非 null 且是引用类型 → 需要 release 旧值
		if(isLValueRef(be.left)){
			action.releaseOld=true;
		}
		if(action.retainNew||action.releaseOld){
			result.assignActions.put(be,action);
		}
	}
	private boolean isLValueRef(ASTNode left){
		if(left==null) return false;
		switch(left.getType()){
			case IDENTIFIER:{
				Identifier id=(Identifier)left;
				List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(id.value);
				if(!vars.isEmpty()){
					return isRefTypeByString(vars.get(0).typeName);
				}
				return true;    // 未知变量保守判定为引用
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)left;
				if(ma.member!=null&&ma.member.resolvedType!=null){
					return isRefType(ma.member.resolvedType);
				}
				return true;    // 未知字段保守判定为引用
			}
			case SUBSCRIPT_EXPR:{
				return true;    // 数组元素默认引用
			}
			default:
				return false;
		}
	}
	private TypeInfo exprTypeOf(ASTNode expr){
		if(expr==null) return null;
		switch(expr.getType()){
			case EXPR_NEW:{
				NewExpr n=(NewExpr)expr;
				return n.type;
			}
			case IDENTIFIER:{
				Identifier id=(Identifier)expr;
				return id.resolvedType;
			}
			case MEMBER_ACCESS:{
				MemberAccessExpr ma=(MemberAccessExpr)expr;
				return ma.member!=null?ma.member.resolvedType:null;
			}
			case LITERAL_STRING:
			case LITERAL_TEMPLATE_STRING:{
				// String 是 ARC 引用类型
				TypeInfo t=new TypeInfo();
				t.name=new Identifier(dict.req(StdTranslateDict.K_STRING_NAME));
				return t;
			}
			case LITERAL_JSON:{
				TypeInfo t=new TypeInfo();
				t.name=new Identifier("JSON"+dict.req(StdTranslateDict.K_OBJECT_NAME));
				return t;
			}
			case LITERAL_ARRAY:{
				ArrayLiteral al=(ArrayLiteral)expr;
				String elem=null;
				if(al.array!=null){
					for(ASTNode e: al.array){
						String t=NiuUuSemanticAnalyzerS2.inferExprType(dict,e);
						if(t==null||(elem!=null&&!elem.equals(t))){
							elem=dict.req(StdTranslateDict.K_OBJECT_NAME);
							break;
						}
						if(elem==null) elem=t;
					}
				}
				TypeInfo t=new TypeInfo();
				t.name=new Identifier(dict.req(StdTranslateDict.K_ARRAY_NAME));
				TypeInfo arg=new TypeInfo();
				arg.name=new Identifier(elem!=null?elem:dict.req(StdTranslateDict.K_OBJECT_NAME));
				t.templateTypeName.add(arg);
				return t;
			}
			default:
				return null;
		}
	}
}