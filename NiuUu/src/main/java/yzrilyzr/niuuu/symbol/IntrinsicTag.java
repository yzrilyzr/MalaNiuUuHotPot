package yzrilyzr.niuuu.symbol;
/**
 * 编译器内建函数的处理阶段标记（用户裁定 2026-11-16）。
 *
 * <p>内建不再靠 IR 生成器按名字硬猜，而是在符号表里预先注册并打标签：
 * <ul>
 *   <li>{@link #AST_EVAL}：依赖类型系统 / 编译期常量，AST Lowering 阶段就地替换成
 *       字面量或普通 AST 子树，IR 永远看不到它；</li>
 *   <li>{@link #IR_EMIT}：纯物理操作（内存、原子、对象头地址），最终 AST 里仍是
 *       普通 {@code FUNC_CALL}，IR 查到标签后直接发射 VM 原生指令，不走 CALL。</li>
 * </ul>
 * 源码里不会出现 {@code LOW_LEVEL_OP} / {@code RETAIN} / {@code RELEASE} 这类黑盒节点。
 */
public enum IntrinsicTag{
	/**
	 * 普通函数（源码声明 / 编译器合成）
	 */
	NONE,
	/**
	 * AST 阶段求值替换：sizeof / is_trivially_copyable / has_native / current_source_name ...
	 */
	AST_EVAL,
	/**
	 * IR 阶段一对一映射成 VM 指令：memory_* / atomic_* / strong_ref / weak_ref / class_meta ...
	 */
	IR_EMIT
}
