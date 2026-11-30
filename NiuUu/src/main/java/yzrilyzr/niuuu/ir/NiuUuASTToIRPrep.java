package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * IR 前置：把「只服务于前端/语义阶段」的 AST 节点从树里摘掉。
 * <p>
 * {@link NiuUuASTToIRChecker} 规定 IR 的输入里不允许出现 {@code MODIFIER} / {@code IMPORT} /
 * {@code EXPORT} / {@code TYPE_ALIAS} / 非运行期注解 —— 它们对代码生成没有意义：
 * <ul>
 *   <li>{@code IMPORT}/{@code EXPORT}/{@code TYPE_ALIAS}：只影响编译期可见性，
 *       S1 已经登记进符号表（{@code ImportSymbol} / {@code aliasTarget}），IR 用不到；</li>
 *   <li>{@code MODIFIER}：语义阶段已消费。少数几条仍影响代码生成，摘除前把名字缓存到
 *       {@link ASTNode#modifierFlags}（{@code public} → 名字修饰、{@code native} → 调用约定、
 *       {@code static} → 是否需要隐式 this），IR 一律通过
 *       {@code ASTUtil.hasModifierFlag(node,name)} 读取；</li>
 *   <li>{@code ANNOTATION}（非运行期）：只给前端看的标记（{@code @NonJIT} 等），
 *       没有运行期表示 —— 直接丢弃。</li>
 * </ul>
 * 必须在语义分析全部完成后调用（S1 还要读 import/export/typealias），
 * 在 IR 生成之前，且与 {@link NiuUuASTToIRChecker} 成对出现：先 {@code prepare} 再 {@code check}。
 */
public final class NiuUuASTToIRPrep{
	private NiuUuASTToIRPrep(){
	}
	/**
	 * 就地净化 AST：摘除编译期节点，保留仍需参与代码生成的修饰符名字。
	 */
	public static void prepare(StdTranslateDict dict,NiuUuASTRoot root){
		if(root==null) return;
		stripRootDecls(root);
		root.visit(node->{
			stripNode(dict,node);
			return true;
		});
	}
	/**
	 * 顶层只保留会产生代码/布局信息的声明
	 */
	private static void stripRootDecls(NiuUuASTRoot root){
		if(root.nodes==null) return;
		List<ASTNode> kept=new ArrayList<>(root.nodes.size());
		for(ASTNode n: root.nodes){
			if(n==null) continue;
			// 模板函数声明本体：不产生代码（AOT 只发调用点实例），且模板体里的
			// `cast<U>(a)` 这类形态只对具体实例才成立 —— 不能进 IR 前置检查。
			if(isGenericFunctionDecl(n)) continue;
			switch(n.getType()){
				case IMPORT,EXPORT,TYPE_ALIAS -> {
					// 编译期可见性，已进符号表；IR 无对应代码
				}
				// 类型声明（类/结构体/接口/枚举）：IR 不再认这些节点。
				// 声明信息已进符号表（TypeSymbol.declaration 持有原节点，
				// 并由 NiuUuSymbolTable.getTopLevelDecls 按源文件+源码顺序供 IR 查询），
				// IR 只认 FUNC_DECL / VAR_STMT / TYPE_INFO / GLOBAL_VAR。
				// 构造/析构声明是类/结构体的子节点，随宿主一起离开 AST；这里再兜一层。
				case CLASS_DECL,STRUCT_DECL,INTERFACE_DECL,ENUM_DECL,
						CONSTRUCTOR_DECL,DESTRUCTOR_DECL -> {
					// 由符号表发射，AST 里不再保留
				}
				default -> kept.add(n);
			}
		}
		root.nodes=kept;
	}
	private static void stripNode(StdTranslateDict dict,ASTNode node){
		switch(node.getType()){
			case FUNC_DECL -> stripFunctionModifiers(((FunctionDecl)node).modifiers,node);
			case VAR_STMT -> stripModifierSlots(((ValueDeclStatement)node).modifiers,node);
			case PARAMETER -> stripModifierSlots(((Parameter)node).modifiers,node);
			case TYPE_INFO -> lowerFuncType(dict,(yzrilyzr.niuuu.parser.nodes.TypeInfo)node);
			default -> {
			}
		}
	}
	/**
	 * 模板函数的**声明本体**不产生代码（AOT 单态化只按调用点实例发代码，见
	 * {@code NiuUuIRGenerator.emitGlobalFunction} 里 `templateParams` 非空即 return），
	 * 它留在 AST 里只会让 IR 前置检查看到「未解析的泛型参数 T」并在模板体里
	 * 撞上 `cast<U>(a)` 这类按实例才成立的形态。这里直接摘掉，IR 输入里就不再有它。
	 */
	private static boolean isGenericFunctionDecl(ASTNode n){
		if(n.getType()!=ASTType.FUNC_DECL) return false;
		FunctionDecl fd=(FunctionDecl)n;
		return !fd.templateTypeName.isEmpty();
	}
	/**
	 * 函数声明的修饰符槽：除了 {@code MODIFIER} 还可能挂着注解，
	 * 非运行期注解丢弃，运行期注解保留（后续代码生成/元数据要用）。
	 */
	private static void stripFunctionModifiers(ArrayList<ASTNode> modifiers,ASTNode owner){
		if(modifiers==null||modifiers.isEmpty()) return;
		Set<String> flags=new LinkedHashSet<>();
		ArrayList<ASTNode> kept=new ArrayList<>(modifiers.size());
		for(ASTNode m: modifiers){
			if(m==null) continue;
			switch(m.getType()){
				case MODIFIER -> {
					if(((Modifier)m).name!=null) flags.add(((Modifier)m).name);
				}
				case ANNOTATION -> {
					if(((AnnotationNode)m).isAtRuntime) kept.add(m);
				}
				default -> kept.add(m);
			}
		}
		record(owner,flags);
		modifiers.clear();
		modifiers.addAll(kept);
	}
	/**
	 * 修饰符槽（参数/变量声明）：列表里只可能有 {@code MODIFIER} 节点，整体清空即可
	 */
	private static void stripModifierSlots(ArrayList<Modifier> modifiers,ASTNode owner){
		if(modifiers==null||modifiers.isEmpty()) return;
		Set<String> flags=new LinkedHashSet<>();
		for(Modifier m: modifiers){
			if(m!=null&&m.name!=null) flags.add(m.name);
		}
		record(owner,flags);
		modifiers.clear();
	}
	/**
	 * 函数指针类型降级：`TypeInfo.funcType`（FUNC_PTR_TYPE 子节点）是纯语法形态，
	 * {@link NiuUuASTToIRChecker} 禁止它进 IR（注释要求"转成 TYPE_INFO 节点"）。
	 * IR/codegen 全程不访问 funcType 节点，只经 {@code CodeUtil.typeNameOf} 拿规范化
	 * 字符串（"(int32)->int32"），{@code isFunctionPointerTypeName} 也按该字符串识别
	 * 函数指针统一表示。故这里把 funcType 拍平成 TYPE_INFO 的 name 即可，语义等价：
	 * - typeNameOf：转换后走 name 分支，normalizeTypeName 对 "(int32)->int32" 原样返回；
	 * - toSource/visit：funcType=null 后走 name 分支，输出同一函数指针类型文本。
	 */
	private static void lowerFuncType(StdTranslateDict dict,TypeInfo ti){
		if(ti==null||ti.funcType==null) return;
		String fn=yzrilyzr.mala.CodeUtil.typeNameOf(dict,ti);
		if(fn==null) return;
		ti.name=new yzrilyzr.niuuu.parser.nodes.Identifier(fn);
		ti.funcType=null;
	}
	private static void record(ASTNode owner,Set<String> flags){
		if(owner==null||flags.isEmpty()) return;
		if(owner.modifierFlags==null){
			owner.modifierFlags=flags;
		}
		else{
			owner.modifierFlags.addAll(flags);
		}
	}
}
