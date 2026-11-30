package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.*;
import yzrilyzr.util.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 顶层语句 = 语法糖：在 **AST Lowering** 阶段把整个项目的顶层语句收集成唯一的
 * {@code _module_load_} 函数（用户 2026-11-11 口径）。
 * <p>
 * 规范（等价展开）：
 * <pre>
 *   var a = 1 + 1;          →  var g_src_a: int = 2;             // 常量折叠 → 全局静态初始化
 *   var b = "test";         →  var g_src_b: String;              // 运行期初始化（字面量已降级成 new String）
 *                              fn _module_load_(){ g_src_b = new String(..); }
 *   public var e = new Object(); → var e: Object;                // public 全局（无文件名前缀）
 *                                  fn _module_load_(){ e = new Object(); }
 *   const f = 1;            →  const g_src_f: int = 1;           // 常量折叠 → 静态初始化
 *   const g = new Object(); →  const g_src_g;                    // 只声明
 *                              fn _module_load_(){ g_src_g = new Object(); }  // 唯一的初始化路径
 *   const h = a + f + 6;    →  const g_src_h: int;               // 引用了变量 a → 折不出来，延迟
 *                              fn _module_load_(){ g_src_h = a + f + 6; }
 *   const i = f + 6;        →  const g_src_i: int = 7;           // f 是常量 → 折叠成 7
 *   { 顶层裸块 }             →  原样搬进函数体（块作用域独立）
 *   test().get();           →  原样搬进函数体（按源码顺序）
 *   export _module_load_;   →  链接器把模块入口/导出指向这个函数
 * </pre>
 * 上面那段展开是 **Lowering 的产物，不是可写源码**：源码里只能写顶层声明与顶层语句，
 * {@code const} 的"先声明后赋值"形态只存在于编译器内部（因此 C-50 不给它开口子 ——
 * 这些注入的赋值节点带 {@code loweredInitAssign} 标记，C-50 直接跳过）。
 * <p>
 * 语义要点：
 * <ul>
 *   <li><b>唯一性</b>：整个项目只有一个 {@code _module_load_}（挂在第一个源文件的节点表里），
 *       各文件的语句按**源码名字符串升序**拼进它的函数体（malabehavior「源码名称和加载顺序」）。</li>
 *   <li><b>每文件一个块</b>（仅多文件项目）：函数体里每个文件贡献一个 {@link CodeBlock}，块上带
 *       {@code sourceName}。IR 进块时切换 {@code symbolTable.currentSource}，所以
 *       {@code __niuuu_current_source_name()}、私有类型的可见性、{@code g_v_<文件>_} 的
 *       mangle 仍然按文件区分。单文件项目不套这层块（源码顺序直接展开，与规范示例一致）。</li>
 *   <li><b>全局声明留在顶层</b>：顶层 {@code var/const} 仍然是全局变量声明（S1 已经给它
 *       登记了符号）；只有**运行期初始化**被摘下来变成函数体内的赋值语句，
 *       因此"常量留全局静态初始化、非常量拆成声明 + 赋值"与规范一致。</li>
 *   <li><b>静态可初始化</b>的判定：字面量（数字/布尔/字符/null/字符串，与 IR 的
 *       {@code isLiteral} 同口径）**以及纯常量表达式**（{@link ConstFold} 能折出来的：
 *       `1+1`、`f+6`、`Type.MAX-8`…）。可折叠的直接换成字面量留在声明处，由链接器写
 *       rw/rodata 初值；折不出来（引用变量 / new / 调用 / 数组字面量）才拆进函数体。</li>
 *   <li><b>只折整数</b>：折出浮点结果时不折叠（浮点字面量的文本形态与 rw 槽里的
 *       float32/float64 位模式要对齐，留给运行期更稳 —— 见 todo.md）。</li>
 * </ul>
 * 之后 IR 完全把这个函数当普通函数生成：没有"模块加载"代码块、没有特判，
 * 入口点/导出由链接器按项目层给的函数身份（而不是名字）解析。
 */
public class NiuUuModuleLoadLowering{
	/**
	 * 合成函数名（模块加载入口）。导出的裸名 = 这个名字。
	 */
	public static final String FUNCTION_NAME="_module_load_";
	/**
	 * 合成函数名（模块卸载入口）：逐个 release 对象引用类型的全局，VM 卸载模块前调用。
	 */
	public static final String UNLOAD_FUNCTION_NAME="_module_unload_";
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	/**
	 * 模块卸载时逐个 release 的引用表达式（顶层全局 + static 字段）
	 */
	private final List<ASTNode> unloadTargets=new ArrayList<>();
	/**
	 * 函数指针/闭包全局：闭包 box 是静态存储期对象，模块卸载时 free（C++ 路线）。
	 */
	private final List<ASTNode> unloadFreeTargets=new ArrayList<>();
	/**
	 * 已确定值的全局 const（键 = 全局 mangle 名）。常量折叠只能引用**已有值**的常量，
	 * 多轮迭代解决前向引用（`const j = i + 1;` 写在 `const i = 1;` 前面）。
	 */
	private final java.util.Map<String,ConstFold.ConstValue> constValues=new java.util.HashMap<>();
	/**
	 * 合成出来的模块加载函数（没有顶层语句时也会建一个空体）
	 */
	private FunctionDecl moduleLoad;
	/**
	 * 函数挂在哪个源文件的节点表里（算 mangle 要用它的 sourceName 上下文）
	 */
	private NiuUuASTRoot hostRoot;
	private int movedStatements=0;
	private int splitInits=0;
	private int foldedInits=0;
	/**
	 * 降级后才出现、由本类补登记符号的顶层变量数（S2.5/S2.6 的合成临时量）
	 */
	private int lateGlobals=0;
	private NiuUuModuleLoadLowering(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,
									Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	/**
	 * 在 S5 之后、IR 之前调用（此时 S1/S2 的符号绑定、S2.5/S2.6 的语句级降级都已完成）。
	 * 返回的实例上可以取到合成函数与宿主文件（项目层据此算 mangle / 入口点）。
	 */
	public static NiuUuModuleLoadLowering lower(ArrayList<NiuUuASTRoot> astRoots,
												NiuUuSymbolTable symbolTable,Logger logger){
		NiuUuModuleLoadLowering pass=new NiuUuModuleLoadLowering(astRoots,symbolTable,logger);
		pass.run();
		return pass;
	}
	/**
	 * 字面量节点的常量值（能为后续折叠所用）；null = 这个字面量不参与常量传播。
	 */
	private static ConstFold.ConstValue literalConstValue(ASTNode n){
		if(n instanceof NumberLiteral nl){
			try{
				return ConstFold.ConstValue.num(CodeUtil.parseLongLiteral(nl.value));
			}catch(NumberFormatException e){
				return null;                  // 浮点/大数：不参与整数折叠
			}
		}
		if(n instanceof BooleanLiteral b) return ConstFold.ConstValue.num(b.value?1L:0L);
		if(n instanceof CharLiteral c){
			String v=CodeUtil.unescapeJava(c.value);
			return v!=null&&!v.isEmpty()?ConstFold.ConstValue.num(v.charAt(0)):null;
		}
		return null;
	}
	/**
	 * 类型静态常量已折叠好的值（浮点按字段类型还原成数值，与 S1 的 foldStaticConsts 同口径）。
	 */
	private static ConstFold.ConstValue fieldConstValue(yzrilyzr.niuuu.symbol.FieldSymbol f){
		if(f==null) return null;
		if(f.hasConstString) return ConstFold.ConstValue.str(f.constStringValue);
		if(!f.hasConstValue) return null;
		String bt=CodeUtil.normalizeTypeName(f.typeName);
		if("float32".equals(bt)) return ConstFold.ConstValue.fp(Float.intBitsToFloat((int)f.constValue));
		if("float64".equals(bt)) return ConstFold.ConstValue.fp(Double.longBitsToDouble(f.constValue));
		return ConstFold.ConstValue.num(f.constValue);
	}
	/**
	 * 只折叠整数/布尔目标（浮点、字符串、引用类型一律留给运行期）。
	 */
	private static boolean isIntegerFoldTarget(String typeName){
		if(typeName==null) return false;
		String t=CodeUtil.normalizeTypeName(typeName);
		return switch(t){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64","char","bool" -> true;
			default -> false;
		};
	}
	private static boolean isFloatFoldTarget(String typeName){
		if(typeName==null) return false;
		String t=CodeUtil.normalizeTypeName(typeName);
		return "float32".equals(t)||"float64".equals(t);
	}
	/**
	 * 复制一个字面量节点（回到默认值时用）；非字面量返回 null。
	 */
	private static ASTNode copyLiteral(ASTNode n){
		if(n instanceof NumberLiteral nl) return new NumberLiteral(nl.value);
		if(n instanceof BooleanLiteral bl) return new BooleanLiteral(bl.value);
		if(n instanceof CharLiteral cl){
			CharLiteral c=new CharLiteral();
			c.value=cl.value;
			return c;
		}
		if(n instanceof NullValue) return new NullValue();
		return null;
	}
	/**
	 * 静态可初始化：链接器能直接把值写进 rw/rodata（与 IR 的 {@code isLiteral} 同口径）。
	 * 其它（new / 调用 / 运算 / 数组字面量 / 变量引用）都要在模块加载时求值。
	 */
	private static boolean isStaticallyInitializable(ASTNode init){
		return switch(init.getType()){
			case LITERAL_NUMBER,LITERAL_STRING,LITERAL_BOOL,LITERAL_CHAR,VALUE_NULL -> true;
			default -> false;
		};
	}
	/**
	 * 顶层"声明"节点：留在原处，不进模块加载函数体。
	 */
	private static boolean isDeclaration(ASTNode n){
		return switch(n.getType()){
			case CLASS_DECL,STRUCT_DECL,INTERFACE_DECL,ENUM_DECL,FUNC_DECL,
					TYPE_ALIAS,IMPORT,EXPORT,ANNOTATION,MODIFIER -> true;
			default -> false;
		};
	}
	private void run(){
		if(astRoots==null||astRoots.isEmpty()) return;
		// ① 先做常量折叠：可折叠的初始化器换成字面量，留在声明处当静态初值
		foldTopLevelInitializers();
		// ② 再把折不出来的运行期初始化与顶层语句搬进 _module_load_
		boolean multiFile=countSourceFiles()>1;
		List<ASTNode> bodyNodes=new ArrayList<>();
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||ast.nodes==null) continue;
			if(hostRoot==null) hostRoot=ast;
			symbolTable.currentSource=ast.sourceName;
			List<ASTNode> stmts=new ArrayList<>();
			List<ASTNode> decls=new ArrayList<>(ast.nodes.size());
			for(ASTNode n: ast.nodes){
				if(n==null) continue;
				if(n.getType()==ASTType.VAR_STMT){
					ValueDeclStatement vs=(ValueDeclStatement)n;
					ensureLoweredGlobalSymbols(ast,vs);
					// 收集对象引用类型的全局：模块卸载时逐个 release（VM 在卸载前
					// 调 _module_unload_），否则全局持有的对象引用计数永不归零。
					collectRefGlobals(ast,vs);
					decls.add(n);
					splitTopLevelVars(ast,vs,stmts);
					continue;
				}
				if(isDeclaration(n)){
					// C-185：类/结构体的 static var 与顶层全局变量同语义 —— 折不出来的
					// 运行期初始化器要拆成 _module_load_ 里的 `Type.field = init`。
					// 以前这里只把声明留在原处，IR 直接读 rw 槽的零值 → new 初始化的
					// 静态字段运行期恒 null（编译器静默接受 = fail-open）。
					splitStaticFieldInitializers(n,stmts);
					decls.add(n);
					continue;
				}
				// 收集对 static 字段（对象引用类型）的赋值：模块卸载时也要 release。
				// 如 AAAEarlyInit 里 `System.out = new PrintStream(new StdOut())`。
				collectStaticFieldTarget(n);
				stmts.add(n);
			}
			ast.nodes=decls;
			if(!stmts.isEmpty()){
				if(multiFile){
					// 跨文件合成时每个文件包一层块：块上的 sourceName 让 IR 切回该文件的
					// 上下文（current_source_name / 私有可见性 / 全局 mangle 都按文件）
					CodeBlock fileBlock=new CodeBlock();
					fileBlock.sourceName=ast.sourceName;
					fileBlock.nodes.addAll(stmts);
					bodyNodes.add(fileBlock);
				}
				else{
					bodyNodes.addAll(stmts);
				}
				movedStatements+=stmts.size();
			}
		}
		if(hostRoot==null) return;
		buildFunction(bodyNodes);
		buildUnloadFunction();
		logger.i("语义分析","顶层语句降级：合成 "+FUNCTION_NAME+"（源文件 "+countSourceFiles()
						+" / 语句 "+movedStatements+" / 拆分初始化 "+splitInits
						+" / 常量折叠 "+foldedInits+" / 补登记全局 "+lateGlobals+"）");
	}
	private int countSourceFiles(){
		int n=0;
		for(NiuUuASTRoot ast: astRoots) if(ast!=null) n++;
		return n;
	}
	/**
	 * 顶层 `var/const` 的初始化器做编译期常量折叠（多轮迭代到不动点，解决前向引用）。
	 * <p>
	 * 能折的只有"纯常量表达式"：字面量、它们的算术/比较/逻辑/三元、以及**其它常量**的引用
	 * （裸名引用本文件的全局 const，或 `Type.CONST` 引用类型静态常量）。一旦表达式里出现
	 * 变量（`const h = a + f + 6` 的 `a`）、new、函数调用，就折不出来 → 留给运行期。
	 * <p>
	 * 折出来只接受**整数结果**（含布尔 1/0）：浮点字面量的文本形态要和 rw 槽里的
	 * float32/float64 位模式对齐，交给运行期更稳；字符串拼接同理（`"a"+"b"` 在 IR 里是
	 * 对象构造，不是 rodata 裸指针）。
	 */
	private void foldTopLevelInitializers(){
		for(int round=0;round<8;round++){
			boolean changed=false;
			for(NiuUuASTRoot ast: astRoots){
				if(ast==null||ast.nodes==null) continue;
				symbolTable.currentSource=ast.sourceName;
				for(ASTNode n: ast.nodes){
					if(n==null||n.getType()!=ASTType.VAR_STMT) continue;
					ValueDeclStatement stmt=(ValueDeclStatement)n;
					if(stmt.values==null) continue;
					for(ValueDeclarator vd: stmt.values){
						if(foldOne(ast,stmt,vd)) changed=true;
					}
				}
			}
			if(!changed) break;
		}
	}
	/**
	 * 折叠单个顶层声明；返回 true = 这一轮改了东西（要继续迭代）。
	 */
	private boolean foldOne(NiuUuASTRoot ast,ValueDeclStatement stmt,ValueDeclarator vd){
		if(vd==null||vd.name==null||vd.initializer==null) return false;
		ASTNode init=vd.initializer;
		String mangled=MangleUtil.mangleGlobalVariable(ast,vd);
		if(isStaticallyInitializable(init)){
			// 字面量：不用折，但**常量**的值要登记（别的常量可能引用它）
			if(stmt.isConst&&!constValues.containsKey(mangled)){
				ConstFold.ConstValue v=literalConstValue(init);
				if(v!=null){
					constValues.put(mangled,v);
					return true;
				}
			}
			return false;
		}
		String typeName=declaredTypeName(vd);
		boolean intTarget=isIntegerFoldTarget(typeName);
		boolean floatTarget=isFloatFoldTarget(typeName);
		if(!intTarget&&!floatTarget) return false;
		ConstFold.Result r;
		try{
			r=ConstFold.fold(init,this::lookupConstForFold);
		}catch(ConstFold.FoldException e){
			return false;                     // 除 0 之类：留给运行期（VM 有除零 trap）
		}
		if(floatTarget){
			Double dv=r!=null?(r.doubleValue!=null?r.doubleValue
					:(r.longValue!=null?(double)r.longValue:null)):null;
			if(dv==null||dv.isNaN()||dv.isInfinite()) return false;
			String text=Double.toString(dv);
			if("float32".equals(CodeUtil.normalizeTypeName(typeName))) text=text+"f";
			NumberLiteral flit=new NumberLiteral(text);
			if(init.srcToken!=null) flit.setSourceIndex(init.srcToken);
			flit.setParent(vd);
			vd.initializer=flit;
			foldedInits++;
			if(stmt.isConst) constValues.put(mangled,ConstFold.ConstValue.fp(dv));
			return true;
		}
		if(r==null||r.longValue==null) return false;
		NumberLiteral lit=new NumberLiteral(Long.toString(r.longValue));
		if(init.srcToken!=null) lit.setSourceIndex(init.srcToken);
		lit.setParent(vd);
		vd.initializer=lit;
		foldedInits++;
		if(stmt.isConst){
			constValues.put(mangled,ConstFold.ConstValue.num(r.longValue));
		}
		return true;
	}
	/**
	 * 常量折叠的引用解析（{@link ConstFold.ConstLookup}）。
	 * <p>
	 * 裸名：先查本文件的私有全局（`g_v_&lt;文件&gt;_&lt;名字&gt;`），再查 public 全局
	 * （`g_v__&lt;名字&gt;`）。限定名 `Type.MEMBER`：查该类型的静态常量（C-44 已折叠好）。
	 * 查不到就返回 null → 整个表达式"不可折叠"。
	 */
	private ConstFold.ConstValue lookupConstForFold(String owner,String name){
		if(name==null) return null;
		if(owner==null){
			String src=symbolTable.currentSource;
			if(src!=null){
				ConstFold.ConstValue local=constValues.get("g_v_"+src+"_"+name);
				if(local!=null) return local;
			}
			return constValues.get("g_v__"+name);
		}
		for(yzrilyzr.niuuu.symbol.TypeSymbol t: symbolTable.getAllTypes()){
			if(!owner.equals(t.name)&&!owner.equals(t.simpleName)) continue;
			yzrilyzr.niuuu.symbol.FieldSymbol f=t.staticFields.get(name);
			if(f==null) f=t.staticConsts.get(name);
			return fieldConstValue(f);
		}
		return null;
	}
	/**
	 * 声明里的类型名（优先 AST 上的显式类型，再退回符号表里推断出来的类型）。
	 */
	private String declaredTypeName(ValueDeclarator vd){
		if(vd.type!=null){
			String t=CodeUtil.typeNameOf(dict,vd.type);
			if(t!=null&&!t.isEmpty()&&!"auto".equals(t)) return t;
		}
		if(vd.name!=null&&vd.name.resolvedSymbol instanceof VariableSymbol vs){
			return vs.typeName;
		}
		return null;
	}
	/**
	 * 给"降级之后才出现的"顶层变量补登记全局符号。
	 * <p>
	 * S2.5（for-in）/ S2.6（三元）会用合成临时量改写顶层语句，形如 `var __teN: T;` ——
	 * 这些声明是 S1 之后插进来的，符号表里没有它们。以前靠项目层的
	 * {@code registerLoweredTopLevelVars} 补（C-48 的治标补丁）；现在合成与降级都在本类里，
	 * 就地补登记：本文件私有全局（mangle `g_v_&lt;源文件&gt;_&lt;名字&gt;`），IR 零改动。
	 */
	private void ensureLoweredGlobalSymbols(NiuUuASTRoot ast,ValueDeclStatement stmt){
		if(stmt==null||stmt.values==null) return;
		for(ValueDeclarator vd: stmt.values){
			if(vd==null||vd.name==null) continue;
			if(globalSymbolOf(ast,vd)!=null) continue;
			String mangled=MangleUtil.mangleGlobalVariable(ast,vd);
			String typeName=vd.type!=null?CodeUtil.typeNameOf(dict,vd.type):"auto";
			VariableSymbol var=symbolTable.defineGlobal(mangled,vd.name.value,typeName,vd);
			var.isConst=stmt.isConst;
			vd.name.resolvedSymbol=var;
			lateGlobals++;
		}
	}
	/**
	 * 顶层 var/const：运行期初始化拆成"函数体内的赋值"，声明本身留在顶层当全局。
	 */
	private void splitTopLevelVars(NiuUuASTRoot ast,ValueDeclStatement stmt,List<ASTNode> stmts){
		for(ValueDeclarator vd: stmt.values){
			if(vd==null||vd.name==null) continue;
			ASTNode init=vd.initializer;
			if(init==null){
				// 结构体全局没有初始化器：字段声明处的常量默认值要在模块加载时补上
				// （rw 槽是零填充，不补的话 `struct S{ var b:int = 5; } const s: S;` 的 s.b 是 0）
				injectStructFieldDefaults(globalSymbolOf(ast,vd),stmts);
				continue;
			}
			if(isStaticallyInitializable(init)) continue;
			String name=vd.name.value;
			VariableSymbol global=globalSymbolOf(ast,vd);
			if(global==null){
				throw new RuntimeException("[顶层降级] 全局变量 "+name
										   +" 在符号表里找不到（S1 未登记），无法把初始化拆进 "
										   +FUNCTION_NAME);
			}
			TypeInfo type=vd.type;
			if(type==null&&global.typeName!=null&&!"auto".equals(global.typeName)){
				type=CodeUtil.parseTypeString(global.typeName);
				vd.type=type;
			}
			// 声明的静态类型必须落到 Identifier 上：IR 的赋值路径（数组字面量元素类型、
			// struct 整块拷贝的判定）读的是 resolvedType，而不是重新做推断。
			Identifier lhs=new Identifier(name);
			if(vd.name.srcToken!=null) lhs.setSourceIndex(vd.name.srcToken);
			lhs.resolvedType=type;
			lhs.resolvedSymbol=global;
			BinaryExpr assign=new BinaryExpr(lhs,"=",init);
			// 打标记：这是 const 的唯一初始化路径，C-50 不能当成"重新赋值"报错
			assign.loweredInitAssign=true;
			if(init.srcToken!=null) assign.setSourceIndex(init.srcToken);
			vd.initializer=null;
			stmts.add(assign);
			splitInits++;
		}
	}
	/**
	 * 类/结构体的 static 字段：把运行期初始化器拆进 {@link #FUNCTION_NAME}。
	 * <p>
	 * 规范（malabehavior「有静态字段（和顶层全局变量一样）」）：static 字段与顶层全局
	 * 同语义。顶层 `var g = new Object()` 走 C-52 的「声明 + 模块加载赋值」，但类里的
	 * `static var arr = new int[2]` 以前只留下 rw 槽的零值 —— 编译器静默接受、运行期
	 * 读到 null，属于 fail-open。这里按同一规则处理：字面量留在声明处给链接器做静态
	 * 初值，其余（new / 调用 / 运算 / 数组字面量 / 变量引用）摘下来合成
	 * `Type.field = init`，并把引用类型的字段 LHS 登记进 unloadTargets。
	 */
	private void splitStaticFieldInitializers(ASTNode decl,List<ASTNode> stmts){
		List<? extends ASTNode> fields=null;
		if(decl instanceof ClassDecl cd) fields=cd.fields;
		else if(decl instanceof StructDecl sd) fields=sd.fields;
		if(fields==null||fields.isEmpty()) return;
		TypeSymbol owner=typeSymbolOfDecl(decl);
		if(owner==null){
			// 声明节点与符号表对不上：不能静默跳过（否则又回到 rw 槽零值的 fail-open）。
			String tname="?";
			if(decl instanceof ClassDecl cd&&cd.name!=null&&cd.name.name!=null) tname=cd.name.name.value;
			else if(decl instanceof StructDecl sd&&sd.name!=null&&sd.name.name!=null) tname=sd.name.name.value;
			throw new RuntimeException("[静态字段降级] 类型 "+tname
									   +" 在符号表里找不到，无法把初始化拆进 "+FUNCTION_NAME);
		}
		for(ASTNode field: fields){
			if(!(field instanceof ValueDeclStatement stmt)) continue;
			if(stmt==null||!stmt.isStatic()||stmt.values==null) continue;
			for(ValueDeclarator vd: stmt.values){
				if(vd==null||vd.name==null||vd.initializer==null) continue;
				ASTNode init=vd.initializer;
				if(isStaticallyInitializable(init)) continue;
				FieldSymbol fs=owner.staticFields.get(vd.name.value);
				if(fs==null){
					FieldSymbol fc=owner.staticConsts.get(vd.name.value);
					if(fc!=null&&(fc.hasConstValue||fc.hasConstString)) continue;
					throw new RuntimeException("[静态字段降级] 静态字段 "+owner.name+"."
											   +vd.name.value+" 在符号表里找不到（S1 未登记）");
				}
				if(fs.hasConstValue||fs.hasConstString) continue;
				// IR 的静态字段写分支要求 object 是 Identifier，且 `.value` 是源码类型名
				// （见 NiuUuIRGen.genStore: ma.object instanceof Identifier → getType(value)）。
				Identifier obj=new Identifier(owner.name);
				if(vd.name.srcToken!=null) obj.setSourceIndex(vd.name.srcToken);
				Identifier mem=new Identifier(vd.name.value);
				if(vd.name.srcToken!=null) mem.setSourceIndex(vd.name.srcToken);
				mem.resolvedSymbol=fs;
				mem.resolvedType=CodeUtil.parseTypeString(fs.typeName);
				MemberAccessExpr ma=new MemberAccessExpr(obj,mem);
				ma.accessKind=MemberAccessExpr.AccessKind.STATIC_FIELD;
				BinaryExpr assign=new BinaryExpr(ma,"=",init);
				assign.loweredInitAssign=true;
				if(init.srcToken!=null) assign.setSourceIndex(init.srcToken);
				vd.initializer=null;
				stmts.add(assign);
				collectStaticFieldTarget(assign);
				splitInits++;
			}
		}
	}
	/**
	 * 按 AST 节点同一性找类型符号（模板实例的多个实例共享声明节点时取第一个）。
	 */
	private TypeSymbol typeSymbolOfDecl(ASTNode decl){
		if(decl==null) return null;
		for(TypeSymbol t: symbolTable.getAllTypes()) if(t.declaration==decl) return t;
		return null;
	}
	/**
	 * 结构体全局变量的**字段默认值**补成 `g.f = 字面量` 赋值（用户口径：`const e: St;` 属"编译期
	 * 能直接算出数据"的类型）。
	 * <p>
	 * rw 槽是零填充的，字段声明处的默认值（`struct S{ var b: int = 5; }`）不会自动生效 ——
	 * 结果就是 `const s: S;` 的 `s.b` 读 0。这里把每个带**字面量**初始器的字段补一条赋值，
	 * 让值和源码一致。
	 * <p>
	 * 为什么不写进 rw 段的初始镜像：VM 的 rw 段按**每个符号一个 8 字节单元**做大端→本机转换
	 * （`VMModule::convertRwdataToNative`），多字段结构体镜像会被当成一个 8 字节整数整体翻转；
	 * 而 VM 是预编译的（本阶段不改 VM）。所以字段值走模块加载赋值 —— 时机晚一点，但值正确。
	 * <p>
	 * 字段默认值不是字面量（`var a: int = f();`）时不补（那条表达式需要运行期上下文），
	 * 只告警；见 `todo.md`「结构体全局的非字面量字段默认值」。
	 */
	private void injectStructFieldDefaults(VariableSymbol global,List<ASTNode> stmts){
		TypeSymbol ts=structTypeOf(global);
		if(ts==null) return;
		for(FieldSymbol fs: ts.fields.values()){
			if(!(fs.declaration instanceof ValueDeclarator fvd)||fvd.initializer==null) continue;
			ASTNode lit=copyLiteral(fvd.initializer);
			if(lit==null){
				logger.w("语义分析","结构体全局变量 "+global.name+" 的字段 "+fs.name
								+" 的默认值不是字面量，模块加载时不会应用（见 todo.md）");
				continue;
			}
			Identifier obj=new Identifier(global.name);
			obj.resolvedSymbol=global;
			obj.resolvedType=CodeUtil.parseTypeString(ts.name);
			Identifier mem=new Identifier(fs.name);
			mem.resolvedSymbol=fs;
			mem.resolvedType=CodeUtil.parseTypeString(fs.typeName);
			MemberAccessExpr ma=new MemberAccessExpr(obj,mem);
			BinaryExpr assign=new BinaryExpr(ma,"=",lit);
			assign.loweredInitAssign=true;      // 与 const 初始化同性质：不是源码里的赋值
			lit.setParent(assign);
			stmts.add(assign);
			splitInits++;
		}
	}
	/**
	 * 全局变量的 struct 类型（非 struct / 找不到 → null）。
	 */
	private TypeSymbol structTypeOf(VariableSymbol global){
		if(global==null||global.typeName==null) return null;
		String base=global.typeName;
		int lt=base.indexOf('<');
		if(lt>=0) base=base.substring(0,lt);
		TypeSymbol ts=symbolTable.getType(base);
		return ts!=null&&ts.isStruct&&ts.typeLayout!=null?ts:null;
	}
	/**
	 * 顶层全局变量对应的符号（先按 mangle 名精确查，再按原始名兜底）。
	 */
	private VariableSymbol globalSymbolOf(NiuUuASTRoot ast,ValueDeclarator vd){
		String mangled=MangleUtil.mangleGlobalVariable(ast,vd);
		VariableSymbol direct=symbolTable.getGlobal(mangled);
		if(direct!=null) return direct;
		if(vd.name.resolvedSymbol instanceof VariableSymbol vs) return vs;
		for(VariableSymbol g: symbolTable.findVariablesByOriginalName(vd.name.value)){
			if(g.name!=null&&g.name.equals(mangled)) return g;
		}
		return null;
	}
	/**
	 * 扫描顶层语句里对 static 字段的赋值（System.out = ...），收集对象引用类型的
	 * 字段 LHS 作为模块卸载 release 目标。递归进入块/if/for 等容器。
	 */
	private void collectStaticFieldTarget(ASTNode n){
		if(n==null) return;
		if(n instanceof BinaryExpr be&&"=".equals(be.op)
		   &&be.left instanceof MemberAccessExpr ma
		   &&ma.accessKind==MemberAccessExpr.AccessKind.STATIC_FIELD
		   &&ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol fs){
			String tn=fs.typeName;
			if(isRefTypeName(tn)){
				// 克隆 LHS 引用表达式（不与原赋值节点共享，避免卸载函数与 load 函数互相污染）。
				// ★ 必须保留语义字段：slotTypeOf(MemberAccessExpr) 依赖 ma.member.resolvedSymbol
				//   取 FieldSymbol.typeName 才能判定 refSlot=true、生成"读旧值 + release"杀旧。
				//   普通 clone() 会丢 resolvedSymbol → lt=null → 只 store null 不 release →
				//   static 全局 System.out/err/in 泄漏 SRef=1。
				ASTNode ref=yzrilyzr.niuuu.semantic.ASTCloner.cloneKeepSemantic(ma);
				unloadTargets.add(ref);
			}
		}
		for(ASTNode c: n.getChildren()) collectStaticFieldTarget(c);
	}
	/**
	 * 收集对象引用类型的顶层全局（class/interface 实例；struct/enum/primitive/指针/引用不算）。
	 */
	private void collectRefGlobals(NiuUuASTRoot ast,ValueDeclStatement vs){
		if(vs.values==null) return;
		for(ValueDeclarator vd: vs.values){
			if(vd==null||vd.name==null||vd.name.value==null) continue;
			VariableSymbol g=globalSymbolOf(ast,vd);
			if(g==null) continue;
			String tn=g.typeName!=null?g.typeName:(vd.type!=null?CodeUtil.typeNameOf(dict,vd.type):null);
			VariableSymbol authoritative=symbolTable.getGlobal(g.name);
			if(authoritative!=null) g=authoritative;   // 用符号表里的权威对象，保证 == 比较通过
			// 字面量初始化的顶层 const 放 rodata，linker 的 isLiteralConst 不给它分配 rw 槽
			// （NiuUuLinker.assignRwOffsets）。若把它当引用全局加入 unloadTargets，卸载时会
			// 生成 `store [g],0 + release` 引用这个不存在的 rw 槽 → 链接期「未解析全局变量」。
			// 这些常量的值由 constGlobalValue 内联成 &v:N，无需运行时槽，也不能 unload 释放。
			if(g.isConst&&g.declaration instanceof yzrilyzr.niuuu.parser.nodes.ValueDeclarator cvd
			   &&cvd.initializer!=null&&isStaticallyInitializable(cvd.initializer)
			   &&cvd.initializer.getType()!=yzrilyzr.niuuu.parser.ASTType.LITERAL_STRING)
				continue;
			if(isFnPtrTypeName(tn)){
				// 函数指针/闭包全局：值是闭包 box 地址（堆/静态存储），卸载时 free。
				Identifier ref=new Identifier(g.name);
				ref.resolvedSymbol=g;
				ref.resolvedType=CodeUtil.parseTypeString(tn);
				unloadFreeTargets.add(ref);
			}
			else if(isRefTypeName(tn)){
				Identifier ref=new Identifier(g.name);   // mangle 名
				ref.resolvedSymbol=g;
				ref.resolvedType=CodeUtil.parseTypeString(tn);
				unloadTargets.add(ref);
			}
		}
	}
	/**
	 * 类型名是否为函数指针（typealias 透明展开后形如 `(int32)->int32`）。
	 */
	private boolean isFnPtrTypeName(String tn){
		if(tn==null||tn.isEmpty()) return false;
		String cur=tn;
		for(int i=0;i<8;i++){
			yzrilyzr.niuuu.symbol.TypeSymbol raw=symbolTable.getTypeRaw(cur);
			Map<String,String> subst=null;
			if((raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty())&&cur.indexOf('<')>0){
				// 带泛型实参的 alias（FuncWithTpl<int32>）：getTypeRaw 命中的是模板实例
				// （aliasTarget 为空），必须按裸名查到 alias 本体，再把实参替换进 aliasTarget。
				String base=CodeUtil.stripGenerics(cur);
				yzrilyzr.niuuu.symbol.TypeSymbol baseRaw=symbolTable.getTypeRaw(base);
				if(baseRaw!=null&&baseRaw.aliasTarget!=null&&!baseRaw.aliasTarget.isEmpty()){
					raw=baseRaw;
					if(!raw.templateParams.isEmpty()){
						List<String> args=yzrilyzr.niuuu.semantic.SemanticUtil.splitTopLevel(
								cur.substring(cur.indexOf('<')+1,cur.lastIndexOf('>')));
						subst=new LinkedHashMap<>();
						int k=0;
						for(String tp: raw.templateParams) if(k<args.size()) subst.put(tp,args.get(k++));
					}
				}
			}
			if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
			String next=raw.aliasTarget.trim();
			if(subst!=null&&!subst.isEmpty()) next=yzrilyzr.niuuu.semantic.SemanticUtil.substituteType(next,subst);
			if(next.equals(cur)) break;
			cur=next;
		}
		cur=cur.replaceAll("\\s","");
		return cur.startsWith("(")&&cur.lastIndexOf(")->")>0;
	}
	/**
	 * 类型名是否为对象引用类型（模板实参去掉；指针/引用后缀排除）。
	 */
	private boolean isRefTypeName(String tn){
		if(tn==null||tn.isEmpty()||"auto".equals(tn)) return false;
		if(tn.endsWith("*")||tn.endsWith("&")) return false;
		String base=CodeUtil.stripGenerics(tn);
		if(CodeUtil.isPrimitiveType(base)) return false;
		// 装箱类型（Integer/Double/...）是真正的 class 对象，必须 release；不能排除。
		// 统一到 TypeTraits（接跨源兜底）：跨文件私有类的全局也要进 unloadTargets，
		// 否则 unload 时漏释放（MyMalaProject 剩余泄漏根因之一）。enumAsRef=false 保留原语义。
		return TypeTraits.isRef(symbolTable,tn,false);
	}
	/**
	 * 合成 _module_unload_：对每个对象引用全局发 __niuuu_release(g)。
	 */
	private void buildUnloadFunction(){
		if(unloadTargets.isEmpty()&&unloadFreeTargets.isEmpty()) return;
		FunctionDecl fd=new FunctionDecl();
		fd.name=new Identifier(UNLOAD_FUNCTION_NAME);
		Modifier exp=new Modifier("export");
		exp.setSourceIndex(hostRoot!=null?hostRoot.srcToken:null);
		fd.modifiers.add(exp);
		fd.arguments=new ParameterList();
		CodeBlock body=new CodeBlock();
		for(ASTNode target: unloadTargets){
			// 把全局/static 字段引用置 null，让后面的 ARC ownership（S6.5）生成标准的
			// "读旧值 + release 一份 + 置 null" 序列。每个槽只释放它自己持有的那一份，
			// 别名对象（别的全局的字段也指向它）由各自持有者级联释放，不会二次释放。
			// 动态按 strong_ref 次数循环 release 会把别名对象提前 free，导致二次释放。
			BinaryExpr nullAssign=new BinaryExpr(target,"=",new NullValue());
			// 标记：unload 的全局置 null 必须走杀旧（collectRefGlobals 已确认是引用类型）。
			// ArcOwnership 处理时 currentSource=host，跨文件私有类型（如 DuckTypeTest 的
			// Duck）查不到会被误判非引用 → 只 store null 不 release → 全局泄漏。
			nullAssign.modifierFlags=new java.util.HashSet<>();
			nullAssign.modifierFlags.add("__niuuu_unload_release");
			body.nodes.add(nullAssign);
		}
		// 函数指针/闭包全局：静态存储期，卸载时 free 闭包 box（emitFreeGuarded 自带 null 守卫）。
		for(ASTNode target: unloadFreeTargets){
			FunctionCall fr=new FunctionCall();
			fr.callee=new Identifier("__c153$free");
			fr.c153DeallocatorCall=true;
			fr.args=new ArgumentList();
			fr.args.args.add(target);
			body.nodes.add(fr);
		}
		fd.code=body;
		fd.setParent(hostRoot);
		hostRoot.nodes.add(fd);
		if(hostRoot!=null){
			String saved=symbolTable.currentSource;
			symbolTable.currentSource=hostRoot.sourceName;
			try{
				String label=MangleUtil.mangleFunction(dict,hostRoot,fd);
				FunctionSymbol sym=symbolTable.defineFunction(label,fd);
				sym.originalName=UNLOAD_FUNCTION_NAME;
				sym.returnType="void";
				sym.isExported=true;
				sym.ownerModule=symbolTable.getModuleName();
			}finally{symbolTable.currentSource=saved;}
		}
	}
	private void buildFunction(List<ASTNode> bodyNodes){
		FunctionDecl fd=new FunctionDecl();
		fd.name=new Identifier(FUNCTION_NAME);
		// 模块入口按普通导出函数处理：挂 export 修饰符，由链接器普通导出路径
		// 识别 `_module_load_` 的裸名约定（VM 按裸名找模块入口）。
		Modifier exp=new Modifier("export");
		exp.setSourceIndex(hostRoot!=null?hostRoot.srcToken:null);
		fd.modifiers.add(exp);
		fd.arguments=new ParameterList();
		CodeBlock body=new CodeBlock();
		body.nodes.addAll(bodyNodes);
		fd.code=body;
		// 顶层代码块里的 `var a: T[N];` 在 EarlyLowering 时 fnDepth==0 被跳过；
		// 现在已收进 _module_load_ 函数帧，补跑栈数组降级（与普通函数体同序列）。
		yzrilyzr.niuuu.parser.NiuUuASTEarlyLowering.lowerStackArraysIn(symbolTable.stdDict,body.nodes);
		fd.setParent(hostRoot);
		hostRoot.nodes.add(fd);
		// S1 已跑完：合成的入口函数要自己登记符号，链接器才能走普通导出循环。
		if(hostRoot!=null){
			String saved=symbolTable.currentSource;
			symbolTable.currentSource=hostRoot.sourceName;
			try{
				String label=MangleUtil.mangleFunction(dict,hostRoot,fd);
				FunctionSymbol sym=symbolTable.defineFunction(label,fd);
				sym.originalName=FUNCTION_NAME;
				sym.returnType="void";
				sym.isExported=true;
				sym.ownerModule=symbolTable.getModuleName();
			}finally{
				symbolTable.currentSource=saved;
			}
		}
		moduleLoad=fd;
	}
	/**
	 * 合成出来的 {@code _module_load_} 函数（总是非 null，除非项目没有源文件）。
	 */
	public FunctionDecl moduleLoadFunction(){
		return moduleLoad;
	}
	/**
	 * 函数挂在哪个源文件上（项目层算 mangle 用）。
	 */
	public NiuUuASTRoot hostRoot(){
		return hostRoot;
	}
}
