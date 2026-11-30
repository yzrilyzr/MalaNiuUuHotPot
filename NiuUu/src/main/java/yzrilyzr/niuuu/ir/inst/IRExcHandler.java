package yzrilyzr.niuuu.ir.inst;
import java.util.List;

/**
 * catch 分发：按顺序匹配 catch 子句（r0 = 异常值）。
 * <p>
 * 匹配规则（malabehavior）：
 * <ul>
 * <li>catch(...)（typeName=null）始终匹配（只能放最后）；</li>
 * <li>catch(Object)（matchesObject）匹配一切（含硬件故障 / 基本类型装箱值）；</li>
 * <li>硬件故障（r0 高位 MARKER）：AV → matchesAV 的 catch；除零 → matchesDiv0 的 catch；</li>
 * <li>对象：对象头 ClassMeta type_id 精确匹配，T 为接口时遍历接口表；</li>
 * </ul>
 * 匹配成功后绑定异常变量（varOperand）并跳 catchLabel；全部不匹配跳 propagateLabel。
 */
public class IRExcHandler extends IRInstruction{
	public final List<CatchInfo> catches;
	public final String propagateLabel;   // 全不匹配 → 弹链 + finally + RETHROW
	public IRExcHandler(List<CatchInfo> catches,String propagateLabel){
		this.catches=catches;
		this.propagateLabel=propagateLabel;
	}
	@Override
	public void accept(IRVisitor visitor){
		visitor.visit(this);
	}
	@Override
	public String toString(){
		return "exc_handler(catches="+catches.size()+")";
	}
	public static class CatchInfo{
		public final String typeName;      // null = catch-all（catch(...)）
		public final long typeId;          // TypeMeta.typeId(T)，catch-all 时为 -1
		public final boolean isInterface;  // T 是接口（需接口表匹配）
		public final boolean matchesAV;    // T 匹配 AV 硬件故障（NullPointerException 或其祖先接口）
		public final boolean matchesDiv0;  // T 匹配除零硬件故障（ArithmeticException 或其祖先接口）
		public final boolean matchesObject;// T == Object（匹配一切）
		public final String catchLabel;    // 跳转目标（catch 块入口）
		public final String varOperand;    // 异常变量操作数（%l_x），null 不绑定
		public final int unboxOffset;      // 基本类型拆箱字段偏移（如 Integer.value），-1 无
		public final String hwTypeName;    // A5：硬件故障对象化的异常类名（AV→AccessViolationException 等），null=不对象化
		public final int hwSize;           // A5：对象化异常对象的分配 size（含头），-1=未知
		/**
		 * C-149：把**原始 r0**（异常对象/装箱对象）另存一份的隐藏槽，null = 不另存。
		 * <p>
		 * `catch(e: int)` 的 varOperand 里放的是**拆箱后的基本类型值**，r0 那个装箱对象
		 * （`throw 7` 的 Integer）就没人引用了 → 必须单独留一份供块尾释放。
		 * catch(...) 也用它（没有用户变量名，直接拿它当唯一绑定）。
		 */
		public final String rawOperand;
		public CatchInfo(String typeName,long typeId,boolean isInterface,boolean matchesAV,
						 boolean matchesDiv0,boolean matchesObject,String catchLabel,
						 String varOperand,int unboxOffset,String hwTypeName,int hwSize,
						 String rawOperand){
			this.typeName=typeName;
			this.typeId=typeId;
			this.isInterface=isInterface;
			this.matchesAV=matchesAV;
			this.matchesDiv0=matchesDiv0;
			this.matchesObject=matchesObject;
			this.catchLabel=catchLabel;
			this.varOperand=varOperand;
			this.unboxOffset=unboxOffset;
			this.hwTypeName=hwTypeName;
			this.hwSize=hwSize;
			this.rawOperand=rawOperand;
		}
	}
}
