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
/** 纯数据容器：IR 生成期的全部可变状态。无业务方法、无继承。 */
public final class NiuUuIRContext{
	public static final String UNCAUGHT_HANDLER_GLOBAL="g_v___niuuu_uncaught_handler_";
	public static final java.util.concurrent.atomic.AtomicInteger STRUCT_SEQ=new java.util.concurrent.atomic.AtomicInteger(0);
	public static final java.util.concurrent.atomic.AtomicInteger LABEL_SEQ=new java.util.concurrent.atomic.AtomicInteger();
	public static final java.util.concurrent.atomic.AtomicInteger TEMP_SEQ=new java.util.concurrent.atomic.AtomicInteger();
	public static final String ARRAY_FIELD_BUF="arr";
	public final StdTranslateDict dict;
	public final NiuUuSymbolTable symbolTable;
	public final MalaProjectCompiler compiler;
	public final SrcPosContext srcPosCtx=new SrcPosContext();
	public final Map<String,String> paramMap=new HashMap<>();
	public final Map<String,String> paramTypes=new HashMap<>();
	public final java.util.Set<String> emittedTemplateInstances=new java.util.HashSet<>();
	public final java.util.Map<String,String> closureBoxReturnTypes=new java.util.HashMap<>();
	public final java.util.Set<String> arcReleaseStack=new java.util.HashSet<>();
	public final Deque<LoopContext> loops=new ArrayDeque<>();
	public final java.util.List<String> deferredChainRecvs=new java.util.ArrayList<>();
	public final java.util.List<String> deferredChainTypes=new java.util.ArrayList<>();
	public final Map<String,String> fnRefThunks=new HashMap<>();
	public NiuUuIRObject irObject;
	public NiuUuASTRoot root;
	public String arrayLitElemOverride;
	public String lastClosureBoxType=null;
	public int templateInstanceDepth=0;
	/** 函数内段文件插入的栈槽序号 */
	public int blobSeq=0;
	public java.util.List<TryCtx> tryContext=new java.util.ArrayList<>();
	public java.util.ArrayDeque<java.util.List<String[]>> scopes=new java.util.ArrayDeque<>();
	public java.util.List<String[]> functionCleanupLocals=new java.util.ArrayList<>();
	public java.util.List<Object[]> pendingTryCleanups=new java.util.ArrayList<>();
	public yzrilyzr.niuuu.InterfaceSlotTable interfaceSlotTable;
	public String currentOwnerType;
	public String currentC153TypeName;
	public String currentFnLabel;
	public FunctionSymbol currentFnSym;
	public int currentImplicitThis=0;
	public int chainRecvDepth=0;
	public String currentReturnStructType=null;
	public String currentReturnTypeName=null;
	public NiuUuIRContext(MalaProjectCompiler compiler,NiuUuSymbolTable symbolTable){
		this.dict=symbolTable.stdDict; this.compiler=compiler; this.symbolTable=symbolTable;
	}
}
