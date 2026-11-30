package yzrilyzr.niuuu.ir;
import yzrilyzr.niuuu.ir.inst.IRInstruction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class NiuUuIRCodeBlock{
	/**
	 * 局部变量名 → IR 操作数（简化策略下由代码生成器映射到栈帧槽位）
	 */
	public final Map<String,String> localSlots=new HashMap<>();
	/**
	 * 已经用掉的局部槽名（整个函数范围内唯一）。
	 * <p>
	 * 同名局部在不同块里重复声明（遮蔽、或顶层语句从多个源文件并进同一个函数体）时，
	 * 后声明的槽加 `_2`/`_3` 后缀，避免两个不相干的变量共用同一帧槽。
	 */
	public final java.util.Set<String> usedLocalSlots=new java.util.HashSet<>();
	/**
	 * 局部变量名 → 类型名（ARC 用：判断是否需要 retain/release、release 时找析构）
	 */
	public final Map<String,String> localTypes=new HashMap<>();
	/**
	 * 显式引用别名局部变量（`var r: T& = a;`）：槽里存的是**被引用对象的地址**。
	 * <p>
	 * 别名语义（malabehavior「迭代器for循环」MyData2 形态）：读 r → 解引用出值；
	 * 写 r = v → 穿透写回被引用者。与「auto 推断出 T& 的迭代器变量」（begin() 返回值，
	 * 指针语义：!= 比较地址、++ 步进、* 显式解引用）用本集合区分。
	 */
	public final java.util.Set<String> refAliasNames=new java.util.HashSet<>();
	public ArrayList<IRInstruction> irInstructions=new ArrayList<>();
	/**
	 * 函数级异常清理：入口压入一条 exc 记录，正常 return 时弹出；
	 * 硬件 fault / 未捕获异常展开到该记录时，跳到 functionCleanupLabel
	 * 执行所有 ARC 局部的 release，然后 RETHROW 给调用方。
	 */
	public boolean functionExc;
	public String functionCleanupLabel;
	public java.util.List<String[]> functionCleanupLocals=new java.util.ArrayList<>();
	/**
	 * 栈上定长数组的槽名（{@code %l_名字}）→ 元素个数。
	 * <p>
	 * B.9/A2.16：栈上数组的值就是 {@code T*}，当它作为 {@code Array<T>} 形参的实参时，
	 * 编译器自动插入 {@code Array<T>.wrap_ref(ptr, len)} 包装——长度只能从这张表里取
	 * （编译期常量，运行时对象里没有）。
	 */
	/**
	 * 所属函数 mangled 名（代码生成阶段填入）
	 */
	public String functionName;
	/** 共享的源码位置上下文（由 IRGenerator 注入，所有 block 共用，无 ThreadLocal）。 */
	public SrcPosContext srcCtx=null;
	public void emit(IRInstruction i){
		// 显式打标：从 IRGenerator 持有的共享 context 取当前位置（替代原 ThreadLocal 栈）。
		// 用共享 context 而非 block 私有字段：模板实例发射会切换到另一个 block，
		// 若位置存在 block 上会丢失（实测 .dbg L 表少 15 条）。
		if(i!=null&&srcCtx!=null){
			if(i.sourceName==null&&srcCtx.sourceName!=null) i.sourceName=srcCtx.sourceName;
			if(i.line<0&&srcCtx.line>=0) i.line=srcCtx.line;
		}
		irInstructions.add(i);
	}
	@Override
	public String toString(){
		StringBuilder sb=new StringBuilder();
		for(IRInstruction inst: irInstructions){
			sb.append("  ").append(inst.toString()).append('\n');
		}
		return sb.toString();
	}
}