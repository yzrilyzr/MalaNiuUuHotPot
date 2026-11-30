package yzrilyzr.niuuu.ir;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.InterfaceSlotTable;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.ir.inst.*;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.semantic.SemanticUtil;
import yzrilyzr.niuuu.semantic.TypeTraits;
import yzrilyzr.niuuu.symbol.*;
import java.util.*;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.typeNameOf;
/** IR 生成门面：组装数据 Context 并委托静态过程模块。 */
public class NiuUuIRGenerator{
	public static final String UNCAUGHT_HANDLER_GLOBAL="g_v___niuuu_uncaught_handler_";
	public static final java.util.concurrent.atomic.AtomicInteger STRUCT_SEQ=new java.util.concurrent.atomic.AtomicInteger(0);
	public static final java.util.concurrent.atomic.AtomicInteger LABEL_SEQ=new java.util.concurrent.atomic.AtomicInteger();
	public static final java.util.concurrent.atomic.AtomicInteger TEMP_SEQ=new java.util.concurrent.atomic.AtomicInteger();
	public static final String ARRAY_FIELD_BUF="arr";
	final NiuUuIRContext ctx;
	public NiuUuIRGenerator(MalaProjectCompiler compiler,NiuUuSymbolTable symbolTable){ ctx=new NiuUuIRContext(compiler,symbolTable); }
	public NiuUuIRObject generate(NiuUuASTRoot root){
		return NiuUuIRUtil.generate(ctx,root);
	}
}
