package yzrilyzr.niuuu.ir.inst;
/**
 * 取地址：{@code dest = &src}（IR 层的 LEA）。
 * <p>
 * 为什么需要单独的指令：局部变量/形参的槽在 IR 里只表示"存放值的位置"，
 * 把它当操作数用等于**读值**（{@code regOf("%l_a")} 会 LOAD 一次）。
 * 引用语义（{@code T&} 形参传参、{@code var r: T& = a} 绑定、{@code &a}）需要的是
 * 槽的**地址**，只有这里显式声明"这是地址运算"才能让对象生成器发 LEA 而不是 LOAD。
 * <p>
 * src 的形态：
 * <ul>
 *   <li>{@code %l_x} / {@code %pN} —— 帧槽（基本类型 / 值语义 struct），发
 *       {@code LOAD_MEM_BASE_FRAME + LOAD_EFFECTIVE_ADDRESS}；</li>
 *   <li>{@code @name} —— 全局变量，地址由 RWDATA_REF 重定位得到；</li>
 *   <li>其它（临时量 / 已是地址的表达式） —— 直接取该操作数的值。</li>
 * </ul>
 */
public class IRAddrOf extends IRInstruction{
	/**
	 * 结果临时变量（%tN；也允许 %l_/%p 槽）
	 */
	public final String dest;
	/**
	 * 被取地址的操作数
	 */
	public final String src;
	public IRAddrOf(String dest,String src){
		this.dest=dest;
		this.src=src;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "addrOf "+dest+", &"+src;
	}
}
