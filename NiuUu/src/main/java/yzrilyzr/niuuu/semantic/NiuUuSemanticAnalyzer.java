package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.ProjectScope;
import yzrilyzr.niuuu.scope.ScopeBuilder;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.util.Logger;

import java.util.ArrayList;

/**
 * mala 语义分析器 —— 只做调度
 * <p>
 * 每个阶段是独立类，各自可单测：
 * <pre>
 * S1 NiuUuSemanticAnalyzerS1  名字解析
 * S2 NiuUuSemanticAnalyzerS2  类型检查
 * S3 NiuUuSemanticAnalyzerS3  对象布局
 * S4 NiuUuSemanticAnalyzerS4  引用分析
 * S5 NiuUuSemanticAnalyzerS5  Scope 展开
 * </pre>
 */
public class NiuUuSemanticAnalyzer{
	public final ProjectScope projectScope;
	final StdTranslateDict dict;
	private final MalaProjectCompiler compiler;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	/**
	 * 顶层语句降级的产物（S5 之后合成）：项目层用它算 mangle / 模块入口点
	 */
	private NiuUuModuleLoadLowering moduleLoadPass;
	public NiuUuSemanticAnalyzer(MalaProjectCompiler compiler,ArrayList<NiuUuASTRoot> astRoots){
		this.dict=compiler.project.stdDict;
		this.compiler=compiler;
		this.astRoots=astRoots;
		this.logger=compiler.logger;
		this.projectScope=new ProjectScope();
		this.symbolTable=new NiuUuSymbolTable(compiler.project.name,projectScope,compiler.project.stdDict);
	}
	/**
	 * 预注册依赖模块的导出符号（项目依赖功能）。
	 * <p>
	 * 必须在 analyze()（S1 名字解析）之前调用：依赖模块编译完成后提取的
	 * 导出函数/变量/类型会注册进本模块符号表，S1 的 identifier 绑定与
	 * IR 生成（ownerModule 判断跨模块调用）都依赖这些符号。
	 */
	public void registerExternalModule(yzrilyzr.niuuu.project.ModuleExportInfo info){
		info.registerTo(symbolTable);
	}
	private void lowerTopLevelIntrinsics(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||ast.nodes==null) continue;
			for(ASTNode n: ast.nodes){
				if(n==null) continue;
				switch(n.getType()){
					case CLASS_DECL,STRUCT_DECL,INTERFACE_DECL,ENUM_DECL,FUNC_DECL,
						 CONSTRUCTOR_DECL,DESTRUCTOR_DECL,TYPE_ALIAS,IMPORT,EXPORT,
						 ANNOTATION,MODIFIER -> { continue; }
					default -> { }
				}
				NiuUuASTIntrinsicLowering.lowerLate(dict,n,symbolTable);
			}
		}
	}
	public NiuUuSymbolTable analyze(){
		logger.i("语义分析","S0: 作用域构建");
		S0_buildScopes();
		logger.i("语义分析","S0 完成：sources="+symbolTable.projectScope.sources.size());
		// ---------- S1: 名字解析 ----------
		logger.i("语义分析","S1: 名字解析");
		new NiuUuSemanticAnalyzerS1(astRoots,symbolTable,logger).analyze();
		logger.i("语义分析","S1 完成："+symbolTable);
		// ---------- S1.5: 顶层语句里的编译期内建提前折叠 ----------
		// __niuuu_has_destructor / __niuuu_is_obj_ref 若留到 IR 前才折叠，S2 的
		// print/重载解析看到的是 FunctionCall 而不是 BooleanLiteral：顶层
		// `print(__niuuu_has_destructor(S))` 会解析到未单态化的 `print`，运行期 Fault。
		// 这里只对顶层语句做（不碰函数/类型体里的模板参数 T，那些要等 S2.1/S3.1
		// 具体化后由 lowerLateBeforeIR 处理）。
		lowerTopLevelIntrinsics();
		// ---------- S2: 类型检查 ----------
		logger.i("语义分析","S2: 类型检查");
		new NiuUuSemanticAnalyzerS2(astRoots,symbolTable).analyze();
		logger.i("语义分析","S2 完成");
		// ---------- S2.7-A: 可变参数调用点 AST 降级（必须在单态化之前） ----------
		// 目标解析依赖 S2 的重载金字塔；此时模板函数形参还是 T...，能正确识别 vararg。
		// 若放到单态化之后，实例形参已变成 SharedArray<T> 具体类型，调用点实参仍是
		// 未打包的 (a,b,c)，resolveFrom 匹配失败 → vararg 降级丢失 → IR 兜底报错。
		NiuUuSemanticVarArgLowering.lower(astRoots,symbolTable,logger);
		// ---------- S2.1: AST 级模板函数单态化 ----------
		// 在 S3/IR 之前把模板函数实例展开成具体 AST：T 已替换、调用点已改名，
		// 后面的具体语义检查 / 所有权 / ARC / IR 不再需要猜模板参数。
		logger.i("语义分析","S2.1: AST 模板单态化");
		NiuUuASTMonomorphizer mono=new NiuUuASTMonomorphizer(astRoots,symbolTable,
															 projectScope,logger);
		if(!"true".equals(System.getProperty("mala.mono.disable"))) mono.lower();
		logger.i("语义分析","S2.1 完成");
		// ---------- S2.5: 语义后 AST 降级（for-in 迭代器循环） ----------
		// 类型都已解析，才能按 iterableTarget 的静态类型选降级路径（数组 /
		// begin()/end() / Iterable）。产物是普通 for + 语句序列，S3~IR 零感知。
		NiuUuSemanticForeachLowering.lower(astRoots,symbolTable,logger);
		// ---------- S2.6: 语义后 AST 降级（三元 → if-else） ----------
		// IR 的输入里不允许出现三元（它是控制流，不是"砖块"）：这里降级成
		// 「var 临时变量 + if/else 赋值」，IR 只看到普通语句。
		NiuUuSemanticTernaryLowering.lower(astRoots,symbolTable,logger);
		// ---------- S3: 对象布局 ----------
		logger.i("语义分析","S3: 对象布局");
		NiuUuSemanticAnalyzerS3 s3=new NiuUuSemanticAnalyzerS3(compiler,symbolTable,astRoots);
		s3.analyze();
		logger.i("语义分析","S3 完成");
		// ---------- S3.0: 类模板实例方法体具体化 ----------
		// S3 只为实例复制**符号**（mangle/参数类型已替换），方法体仍指向模板的泛型 AST；
		// 这里深拷贝方法体、替换类型、重绑符号 —— 补上"类模板"那一半 AST 单态化。
		// 成员模板方法（方法级 <U>）不在此处理，留给 S3.1 按调用点实例化。
		if(!"true".equals(System.getProperty("mala.class_spec.disable"))){
			NiuUuASTClassSpecializer.lower(symbolTable,logger);
			// 实例方法体（如 Box<int32>.iterator）里克隆出的 new BoxIterator<int32> 在 S3
			// 只扫 astRoots 时还不存在 → 实例没被物化 → IR 回退到模板本体名 → ClassMeta
			// 引用未生成、链接期 failed to resolve import。这里迭代：扫描实例方法体物化
			// 新实例 → 重跑 ClassSpecializer 克隆它们的方法体 → 直到没有新实例。
			for(int i=0;i<8;i++){
				int n=s3.materializeInstanceBodyTypes();
				if(n==0) break;
				NiuUuASTClassSpecializer.lower(symbolTable,logger);
			}
		}
		logger.i("语义分析","S3.0 完成");
		// ---------- S3.1: 类模板实例方法的 AST 单态化 ----------
		// S3 创建 Box<int32> 的 TypeSymbol 和带类级 templateSubst 的实例方法；
		// 此时再做第二遍单态化，才能把类级 T 和成员模板 U 一起替换成具体类型。
		logger.i("语义分析","S3.1: 类模板实例方法单态化");
		if(!"true".equals(System.getProperty("mala.mono.disable"))) mono.lower();
		logger.i("语义分析","S3.1 完成");
		// ---------- S3.2: 运算符重载 AST Lowering ----------
		// IR 不允许再看到 operator+ / operator- 等重载调用。
		if(!"true".equals(System.getProperty("mala.mono.disable"))){
			NiuUuASTOperatorLowering.lower(astRoots,symbolTable,logger);
		}
		logger.i("语义分析","S3.2 完成");
		// ---------- S4: 引用分析 ----------
		logger.i("语义分析","S4: 引用分析");
		NiuUuSemanticAnalyzerS4 s4=new NiuUuSemanticAnalyzerS4(astRoots,symbolTable);
		S4Result s4Result=s4.analyze();
		logger.i("语义分析","S4 完成："+s4Result.summary());
		// ---------- S5: Scope 展开 ----------
		logger.i("语义分析","S5: Scope 展开");
		NiuUuSemanticAnalyzerS5 s5=new NiuUuSemanticAnalyzerS5(astRoots,symbolTable,s4Result);
		S5Result s5Result=s5.analyze();
		logger.i("语义分析","S5 完成："+s5Result.summary());
		// ---------- S6: 顶层语句降级（AST 语法糖） ----------
		// 顶层语句/顶层代码块属于"模块加载"，在 AST 阶段收进唯一的 `_module_load_` 函数：
		// 之后 IR 把它当**普通函数**生成（没有模块加载专用代码块、没有名字特判）。
		// 必须放在 S1/S2 之后（符号绑定与类型推断已完成）、IR 之前。
		moduleLoadPass=NiuUuModuleLoadLowering.lower(astRoots,symbolTable,logger);
		// ---------- S6.1: 运算符 Lowering 补跑 ----------
		// S4 引用分析 / S5 作用域展开 / S6 顶层语句合成都可能新建或重写表达式
		// （`_module_load_` 的字段初始化、`const h:St` 的默认值注入…），里面会重新
		// 出现 `arr[i]` / `a + b`。再跑一遍补齐（幂等：已展开的产物是普通函数调用
		// 和 `*p`，不含运算符形态）。
		if(!"true".equals(System.getProperty("mala.mono.disable"))){
			NiuUuASTOperatorLowering.lower(astRoots,symbolTable,logger);
		}
		// ---------- S6.2: ARC AST Lowering ----------
		// 源级 ARC 复合动作在这里拆成普通 FUNC_CALL + 指针/解引用 AST：
		// 内建只保留符号表打了 IR_EMIT 标签的基础指令；IR 不再解释 ARC。
		yzrilyzr.niuuu.semantic.NiuUuASTArcLowering.lower(astRoots,symbolTable,logger);
		// ---------- S6.3: C-153 new/delete 分配器纯编译期选择 ----------
		// 沿继承链查 operator_new/delete（默认 Object），结果挂在 AST 节点上；
		// IR 之后只发射普通 FUNC_CALL，不按类名特判分配器。
		yzrilyzr.niuuu.semantic.NiuUuASTAllocatorLowering.lower(dict,astRoots,symbolTable,logger);
		// 编译期常量内建（is_obj_ref/has_destructor）只在 IR 阶段对具体函数体/模板实例体
		// 求值：主 AST 的模板本体里 T 未具体化，提前替换会把实例体也固化为 false。
		// ---------- S6.4: 显式转换 AST Lowering ----------
		// cast<T>(e) → 内建调用 __niuuu_cast(TYPE_INFO(T), e)：IR 不再认 STATIC_CAST，
		// 只发射宽度转换 / 装箱 / 拆箱 / 恒等这几类物理操作。
		// 必须排在 S6.2 / S6.3 之后：ARC 与分配器 lowering 自己也会生成 cast<T*>(obj)。
		yzrilyzr.niuuu.semantic.NiuUuASTCastLowering.lower(astRoots,symbolTable,logger);
		// ---------- S6.5: ARC 两条规则插入（C-158 终态） ----------
		// 统一作用域回收回调：借用复制 retain / 持有者销毁 release 全部在 AST 插入
		// （__niuuu_retain IR_EMIT 内建 + __niuuu_release → __rel$obj）。
		// 必须排在 S6.4 之后：cast lowering 会生成装箱 cast（出生值判定依赖它）。
		// bisect 开关：-Darc.pass=0 整体禁用 S6.5（对照实验用，C-159）
		if(!"0".equals(System.getProperty("arc.pass","1")))
			yzrilyzr.niuuu.semantic.NiuUuASTArcOwnership.lower(astRoots,symbolTable,logger);
		return symbolTable;
	}
	/**
	 * 为每个 AST 根构建作用域树，注册到 ProjectScope。
	 * 每个 ASTNode 都会挂上 .scope 引用。
	 */
	private void S0_buildScopes(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			SourceScope fs=ScopeBuilder.buildScopes(dict,ast,symbolTable.projectScope);
			fs.srcPath=ast.sourceName;
			symbolTable.projectScope.registerSource(ast.sourceName,fs);
		}
	}
	/**
	 * 顶层语句降级的结果（合成函数 + 宿主文件）
	 */
	public NiuUuModuleLoadLowering moduleLoadPass(){
		return moduleLoadPass;
	}
}