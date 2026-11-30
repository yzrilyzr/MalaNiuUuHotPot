package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.scope.Scope;
import yzrilyzr.niuuu.scope.SourceScope;
import yzrilyzr.niuuu.symbol.*;

import java.util.*;

import static yzrilyzr.mala.CodeUtil.*;
import static yzrilyzr.niuuu.semantic.SemanticUtil.error;

/**
 * S1 —— 名字解析
 * <p>
 * 三件事：
 * <ol>
 *   <li>收集所有顶层声明（class / interface / struct / func / global var / import）</li>
 *   <li>处理 export 语句</li>
 *   <li>遍历 AST，为每个 Identifier 绑定 resolvedType</li>
 * </ol>
 * 输出：填充完整的 {@link NiuUuSymbolTable}。
 */
public class NiuUuSemanticAnalyzerS1{
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final yzrilyzr.util.Logger logger;
	private final List<PendingConstFold> pendingConstFolds=new ArrayList<>();
	private final List<PendingExpansion> pendingExpansions=new ArrayList<>();
	// ============================================================
	// C-44：静态常量 / enum 成员的编译期常量折叠
	// ============================================================
	private final Set<String> reportedExpansionErrors=new HashSet<>();
	private TypeSymbol foldOwner;
	public NiuUuSemanticAnalyzerS1(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,
								   yzrilyzr.util.Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	private static boolean withinInt32(long v){
		return v>=Integer.MIN_VALUE&&v<=Integer.MAX_VALUE;
	}
	/**
	 * 报错文案里的表达式摘要（裸 AST 描述，不要求 toSource 可逆）
	 */
	private static String describeExpr(ASTNode n){
		if(n==null) return "(空)";
		if(n instanceof NumberLiteral nl) return nl.value;
		if(n instanceof StringLiteral sl) return "\""+sl.value+"\"";
		if(n instanceof Identifier id) return id.value;
		if(n instanceof BinaryExpr be){
			return describeExpr(be.left)+" "+be.op+" "+describeExpr(be.right);
		}
		if(n instanceof UnaryExpr u) return u.op+describeExpr(u.operand);
		if(n instanceof MemberAccessExpr ma){
			return describeExpr(ma.object)+"."+ma.member.value;
		}
		return "<表达式>";
	}
	/**
	 * 字段声明上是否写了 private（可见性校验暂缓，但展开必须按规范跳过 private 字段）
	 */
	private static boolean isPrivateField(FieldSymbol f){
		ASTNode decl=f.declaration;
		if(decl==null) return false;
		ASTNode p=decl.parent;
		if(p instanceof ValueDeclStatement){
			return ASTUtil.hasModifier(((ValueDeclStatement)p).modifiers,"private");
		}
		return false;
	}
	// ============================================================
	// 展开字段 `...A;`（规范 struct 第 232 行 / B.20）
	// ============================================================
	// ============================================================
	// 全局变量
	// ============================================================
	private static boolean hasReturnValue(ASTNode n){
		if(n==null) return false;
		if(n instanceof LambdaExpr) return false;
		if(n instanceof ReturnStatement rs&&rs.expr!=null) return true;
		for(ASTNode c: n.getChildren()){
			if(hasReturnValue(c)) return true;
		}
		return false;
	}
	/**
	 * 成员可见性（用户裁定）：显式 public/private 修饰优先；
	 * 否则按所属类型默认 —— struct 成员默认 public、class 成员默认 private、
	 * interface/enum 成员默认 public。实现接口的 override 方法默认 public（规范 L795）。
	 */
	private static boolean memberVisibility(TypeSymbol owner,ArrayList<? extends ASTNode> modifiers){
		if(ASTUtil.hasModifier(modifiers,"public")) return true;
		if(ASTUtil.hasModifier(modifiers,"private")) return false;
		if(ASTUtil.hasModifier(modifiers,"override")) return true;
		return owner.isStruct||owner.isInterface||owner.isEnum;
	}
	/**
	 * 构造函数可见性（malabehavior L752/L816）：显式修饰优先；否则 class 默认本文件可见
	 * （private）、struct 默认 public。
	 */
	private static boolean constructorVisibility(TypeSymbol owner,ConstructorFuncDecl c){
		if(c!=null&&c.isPublicOrPrivate!=null){
			return "public".equals(c.isPublicOrPrivate.name);
		}
		return owner!=null&&owner.isStruct;
	}
	/**
	 * #5：从常量字段 initializer 提取字符串文本。字符串字面量在 lowering 后是
	 * `new String("...", UTF8)`（NewExpr，首参 string_t 字面量），不是 StringLiteral，
	 * 两种形态都认。
	 */
	private String stringConstTextOf(ASTNode init){
		if(init instanceof StringLiteral sl){
			return sl.value;
		}
		if(init instanceof NewExpr ne&&ne.type!=null&&ne.type.name!=null
		   &&dict.req(StdTranslateDict.K_STRING_NAME).equals(ne.type.name.value)&&ne.args!=null
		   &&ne.args.args!=null&&!ne.args.args.isEmpty()){
			ASTNode a0=ne.args.args.get(0);
			if(a0 instanceof StringLiteral sl) return sl.value;
		}
		return null;
	}
	// ============================================================
	// 共享方法
	// ============================================================
	private void collectParamsInto(FunctionSymbol fn,ParameterList args){
		if(args==null) return;
		for(Parameter p: args.params){
			if(p==null||p.type==null) continue;
			// 无名形参（如 `fn f(null)` 的 null 字面量签名，B.7）：用类型名占位，
			// 作为独立的"null 类型"签名参与重载解析
			String pname=p.name!=null?p.name.value:typeNameOf(dict,p.type);
			// 变长形参 `v: int...`：符号类型记成 `Array<int>`（见 CodeUtil.declTypeName），
			// isVarArg 另行标记 —— 匹配时按元素类型逐位判，mangle 打 [varg] 区分签名。
			fn.addParam(pname,yzrilyzr.mala.CodeUtil.declTypeName(dict,p),p.defVal!=null,p);
			fn.params.get(fn.params.size()-1).isVarArg=p.isVarArg;
		}
	}
	public void analyze(){
		collectTopLevelDeclarations();
		collectExports();
		resolveStructExpansions();   // B.20/A2.18：`...A;` 展开字段（必须在所有结构体收集完之后）
		foldStaticConsts();          // C-44：静态常量 / enum 成员的常量表达式折叠
		bindIdentifiers();
	}
	/**
	 * 折叠期间的常量查找：裸名 → 当前所属类型（foldOwner）；`Type.MEMBER` → 限定类型。
	 * 只认已折叠完成的常量（hasConstValue / hasConstString），
	 * 还没折叠出来的前向引用返回 null（下一轮迭代再试）。
	 */
	private FieldSymbol lookupConstForFold(String owner,String name){
		TypeSymbol t=owner!=null?symbolTable.getType(owner):foldOwner;
		if(t==null) return null;
		FieldSymbol f=t.staticFields.get(name);
		if(f==null) return null;
		if(!f.hasConstValue&&!f.hasConstString) return null;
		return f;
	}
	/**
	 * 多轮折叠到不动点。失败（折叠不出来 / 除 0）一律编译错误：
	 * <ul>
	 *   <li>enum 成员：`enum 成员值必须是编译期可折叠的常量表达式`；</li>
	 *   <li>静态 const：`静态常量初始化器必须是编译期可折叠的常量表达式`
	 *       （const 字段不分配 rw 槽，折叠不出来只能报错，不能静默读 0）。</li>
	 * </ul>
	 */
	private void foldStaticConsts(){
		boolean changed=true;
		int rounds=0;
		while(changed&&rounds++<128){
			changed=false;
			java.util.Iterator<PendingConstFold> it=pendingConstFolds.iterator();
			while(it.hasNext()){
				PendingConstFold p=it.next();
				if(p.field.hasConstValue||p.field.hasConstString){
					it.remove();                       // 上一轮已填
					continue;
				}
				foldOwner=p.owner;
				ConstFold.Result r;
				try{
					r=ConstFold.fold(p.expr,(owner,fname)->{
						FieldSymbol c=lookupConstForFold(owner,fname);
						if(c==null) return null;
						if(c.hasConstString) return ConstFold.ConstValue.str(c.constStringValue);
						if(c.hasConstValue){
							// 浮点常量的 constValue 存的是 IEEE-754 位模式（与
							// CodeUtil.literalBits 约定一致），引用时还原成数值参与运算
							String bt=yzrilyzr.mala.CodeUtil.normalizeTypeName(c.typeName);
							if("float32".equals(bt)) return ConstFold.ConstValue.fp(
									Float.intBitsToFloat((int)c.constValue));
							if("float64".equals(bt)) return ConstFold.ConstValue.fp(
									Double.longBitsToDouble(c.constValue));
							return ConstFold.ConstValue.num(c.constValue);
						}
						return null;
					});
				}catch(ConstFold.FoldException e){
					error((p.isEnumMember?"enum 成员值折叠失败: "+p.owner.name+"."
										  +p.field.name:"静态常量折叠失败: "+p.owner.name+"."
														+p.field.name)+"（"+e.getMessage()+"）",p.expr);
					it.remove();
					continue;
				}
				if(r==null) continue;                  // 依赖的常量还没折叠出来 → 下一轮
				String key=ConstFold.resultKey(r);
				if(key!=null&&!p.owner.usedConstValueKeys.add(key)){
					error("编译期常量值重复: "+p.owner.name+"."+p.field.name+" = "+key,p.expr);
					it.remove();
					continue;
				}
				if(key!=null) p.owner.usedConstValueKeys.add(key);
				if(r.stringValue!=null){
					p.field.constStringValue=r.stringValue;
					p.field.hasConstString=true;
				}
				else if(r.doubleValue!=null){
					// 浮点常量：constValue 存 IEEE-754 位模式（&v: 直接用，与
					// CodeUtil.literalBits 的 float32/float64 约定一致）
					boolean f32="float32".equals(yzrilyzr.mala.CodeUtil.normalizeTypeName(
							p.field.typeName));
					p.field.constValue=f32
							?Integer.toUnsignedLong(Float.floatToIntBits(
							(float)(double)r.doubleValue))
							:Double.doubleToLongBits(r.doubleValue);
					p.field.hasConstValue=true;
				}
				else{
					p.field.constValue=r.longValue;
					p.field.hasConstValue=true;
				}
				// 隐式类型的 const（`const A = 100 - 8;`）按折叠结果补类型
				if(!p.isEnumMember&&(p.field.typeName==null||"auto".equals(p.field.typeName))){
					if(r.stringValue!=null) p.field.typeName=dict.req(StdTranslateDict.K_STRING_NAME);
					else if(r.doubleValue!=null) p.field.typeName="float64";
					else p.field.typeName=withinInt32(r.longValue)?"int32":"int64";
				}
				it.remove();
				changed=true;
			}
		}
		for(PendingConstFold p: pendingConstFolds){
			String what=p.isEnumMember?"enum 成员值":"静态常量初始化器";
			error(what+"必须是编译期可折叠的常量表达式: "+p.owner.name+"."
				  +p.field.name+" = "+describeExpr(p.expr),p.expr);
		}
		pendingConstFolds.clear();
	}
	/**
	 * B.20 / A2.18：展开字段 `...A;`
	 * <ul>
	 *   <li>只能展开<b>结构体</b>（class / interface / enum 报错），只展开它的<b>默认 public 实例字段</b>
	 *       （private 跳过；static 在 staticFields 里，天然不参与）；</li>
	 *   <li>字段按 `...A` 在源码里的位置插入：这里按声明顺序 defineField，S3 再按 fields 顺序算布局；</li>
	 *   <li>命名冲突（与被展开者、别的展开点、本结构体自己的字段）是编译错误；</li>
	 *   <li>目标结构体可能后声明，展开也可能链式，所以"有新字段就再来一轮"迭代到不动点。</li>
	 * </ul>
	 * 注意：只改符号表，<b>不动 AST</b>（AST 要保持 `...A` 原样，否则 toSource 的
	 * round-trip 自检会失败）。
	 */
	private void resolveStructExpansions(){
		boolean changed=true;
		int rounds=0;
		while(changed&&rounds++<128){
			changed=false;
			for(PendingExpansion pe: pendingExpansions){
				if(pe.owner.name.equals(pe.targetName)){
					reportExpansionOnce("self:"+pe.owner.name,"结构体不能展开自己: "+pe.owner.name,pe.site);
					continue;
				}
				TypeSymbol target=symbolTable.getType(pe.targetName);
				if(target==null) continue;                       // 可能后面才声明，下一轮再说
				if(!target.isStruct){
					reportExpansionOnce("notstruct:"+pe.owner.name+":"+pe.targetName,
										"只有结构体可以展开，不能展开: "+pe.targetName,pe.site);
					continue;
				}
				if(pe.site.templateTypeName!=null&&!pe.site.templateTypeName.isEmpty()){
					reportExpansionOnce("tpl:"+pe.owner.name+":"+pe.targetName,
										"暂不支持展开带模板实参的结构体: "+pe.targetName,pe.site);
					continue;
				}
				for(FieldSymbol tf: target.fields.values()){
					if(tf==null||tf.name==null) continue;
					if(pe.imported.contains(tf.name)) continue;  // 本展开点已搬过 → 幂等
					if(isPrivateField(tf)) continue;             // 只展开默认 public 字段
					if(pe.owner.fields.containsKey(tf.name)){
						reportExpansionOnce("conflict:"+pe.owner.name+":"+tf.name,
											"展开字段命名冲突: "+pe.owner.name+"."+tf.name,pe.site);
						pe.imported.add(tf.name);                // 只报一次，别每轮重复
						continue;
					}
					// 必须新建 FieldSymbol：offset 是每个类型各自的布局，不能共用
					FieldSymbol nf=pe.owner.defineField(tf.name,tf.typeName,tf.declaration);
					nf.isConst=tf.isConst;
					nf.isPublic=tf.isPublic;
					pe.imported.add(tf.name);
					changed=true;
				}
			}
		}
		for(PendingExpansion pe: pendingExpansions){
			if(symbolTable.getType(pe.targetName)==null){
				error("展开字段的目标类型未定义: "+pe.targetName,pe.site);
			}
		}
		pendingExpansions.clear();
	}
	private void reportExpansionOnce(String key,String msg,ASTNode site){
		if(reportedExpansionErrors.add(key)) error(msg,site);
	}
	// ============================================================
	// 步骤 1：收集顶层声明
	// ============================================================
	private void collectTopLevelDeclarations(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||ast.nodes==null) continue;
			// 顶层可见性：本文件的非 public 类型只在当前源文件内可见
			symbolTable.currentSource=ast.sourceName;
			for(ASTNode node: ast.nodes){
				if(node==null) continue;
				switch(node.getType()){
					case TYPE_ALIAS -> collectTypeAlias(ast,(TypeAlias)node);
					case CLASS_DECL -> collectClass(ast,(ClassDecl)node);
					case ENUM_DECL -> collectEnum(ast,(EnumDecl)node);
					case INTERFACE_DECL -> collectInterface(ast,(InterfaceDecl)node);
					case STRUCT_DECL -> collectStruct(ast,(StructDecl)node);
					case FUNC_DECL -> collectFunction(ast,(FunctionDecl)node);
					case VAR_STMT -> collectGlobalVariable(ast,(ValueDeclStatement)node);
					case IMPORT -> collectImport((ImportStatement)node);
					default -> {
					}
				}
			}
		}
	}
	// ============================================================
	// 步骤 2：export
	// ============================================================
	private void collectExports(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null||ast.nodes==null) continue;
			symbolTable.currentSource=ast.sourceName;
			for(ASTNode node: ast.nodes){
				if(node!=null&&node.getType()==ASTType.EXPORT){
					collectExport((ExportStatement)node);
				}
			}
		}
	}
	// ============================================================
	// 步骤 3：Identifier 绑定
	// ============================================================
	private void bindIdentifiers(){
		IdentifierBinderVisitor visitor=new IdentifierBinderVisitor();
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			ast.visit(visitor);
		}
	}
	/**
	 * 定义顶层类型（类 / 结构体 / 枚举 / 接口 / typealias）。
	 * <p>
	 * malabehavior「顶层可见性修饰」：非 public 的类型只在本源文件可见，
	 * 因此符号表里以 {@code 名字@源文件} 为键登记 —— 不同源文件的同名非 public
	 * 声明互不冲突；同一源文件内同名才报重复声明。
	 * 本模块声明仍可遮蔽依赖模块注册的同名 public 类型（保持旧行为）。
	 */
	private TypeSymbol defineTopLevelType(NiuUuASTRoot ast,String name,ASTNode decl,boolean isPublic){
		String source=isPublic?null:(ast!=null?ast.sourceName:null);
		String key=NiuUuSymbolTable.typeKey(name,source);
		if(symbolTable.hasTypeKey(key)){
			TypeSymbol prev=symbolTable.getTypeRaw(key);
			if(prev!=null&&prev.fromModule!=null
			   &&!prev.fromModule.equals(symbolTable.getModuleName())){
				// 外部依赖注册的同名类型：本模块声明优先（遮蔽）
				symbolTable.removeExternalType(key);
			}
			else{
				error("类型重复声明: "+name,decl);
				return null;
			}
		}
		TypeSymbol type=symbolTable.defineType(name,decl,source);
		type.isPublic=isPublic;
		// IR 不再从 AST 认 CLASS_DECL/STRUCT_DECL/INTERFACE_DECL/ENUM_DECL：
		// 声明节点会被 NiuUuASTToIRPrep 摘掉，IR 改为按「源文件 → 顶层类型列表」查询发射。
		// 这里按源码顺序登记（public 与文件私有都记，按物理源文件分桶），
		// 保证发射顺序与旧的 AST 遍历顺序一致。
		symbolTable.registerTopLevelDecl(ast!=null?ast.sourceName:null,type);
		return type;
	}
	private void collectTypeAlias(NiuUuASTRoot root,TypeAlias node){
		TypeInfo src=node.source;
		if(src==null||src.name==null||src.name.value==null){
			error("类型别名缺少名称",node);
			return;
		}
		TypeSymbol type=defineTopLevelType(root,src.name.value,node,node.isPublic!=null);
		if(type==null) return;
		// 别名目标类型（malabehavior：typealias 透明展开，例如 typealias Vector2F=Vector2<float>;）
		if(node.target!=null){
			type.aliasTarget=typeNameOf(dict,node.target);
		}
		// malabehavior「类型别名」：左侧也是类型语法。Callable<T: IBox> 的模板参数
		// 与约束从 TypeInfo.templateTypeName 取；约束登记走通用模板参数约束通道，
		// 具体实参出现时由 S3/AST mono 的 TemplateConstraints.check 校验。
		if(src.templateTypeName!=null){
			for(TypeInfo tp: src.templateTypeName){
				if(tp==null||tp.name==null||tp.name.value==null) continue;
				if(!type.templateParams.add(tp.name.value)){
					error("模板参数重复: "+tp.name.value,tp);
				}
			}
			collectTemplateConstraints(type.templateConstraints,src.templateTypeName);
		}
	}
	// ============================================================
	// 类
	// ============================================================
	private void collectClass(NiuUuASTRoot ast,ClassDecl node){
		if(node.name==null||node.name.name==null){
			error("类缺少名称",node);
			return;
		}
		String name=node.name.name.value;
		TypeSymbol type=defineTopLevelType(ast,name,node,node.isPublic!=null);
		if(type==null) return;
		if(node.name.templateTypeName!=null){
			for(TypeInfo tp: node.name.templateTypeName){
				if(tp==null||tp.name==null||tp.name.value==null) continue;
				if(!type.templateParams.add(tp.name.value)){
					error("模板参数重复: "+tp.name.value,tp);
				}
			}
			collectTemplateConstraints(type.templateConstraints,node.name.templateTypeName);
		}
		for(TypeInfo t: node.implementsList){
			if(t!=null&&t.name!=null) type.interfaces.add(typeNameOf(dict,t));
		}
		// B.4/A1.7：所有 class 隐式继承（实现）Object —— 显式登记进 interfaces，
		// 这样类自己的 VTable 会填上 Object 的槽位（toString/hashCode/getClass 的
		// 默认实现），`b.toString()` 这类"只在接口里有实现"的调用才能虚分派；
		// 不登记的话按类方法表找不到 → 静默降级成常量 0。
		// 自定义 std（StdTranslateDict.interface.object.name）下 Object 不叫 "Object"，
		// 必须从字典取名，否则 type.interfaces 里塞进符号表不存在的 "Object" →
		// 链接期 InterfaceSlotTable.collectInterfaces 报「接口 Object 在符号表里不存在」。
		String objectName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME);
		if(objectName!=null&&!objectName.isEmpty()&&!objectName.equals(name)
		   &&!type.interfaces.contains(objectName)){
			type.interfaces.add(objectName);
		}
		for(ValueDeclStatement stmt: node.fields){
			collectFieldStatement(type,stmt);
		}
		for(ConstructorFuncDecl c: node.constructors){
			if(c==null) continue;
			String ctorKey=MangleUtil.mangleClassConstructor(dict,type.runtimeName(),c);
			if(type.methods.containsKey(ctorKey)){
				error("构造函数签名重复: "+ctorKey,c);
				continue;
			}
			FunctionSymbol m=type.defineMethod(ctorKey,c);
			m.originalName="<init>";
			m.isPublic=constructorVisibility(type,c);
			m.sourceName=memberSourceName(m.isPublic);
			m.ownerModule=symbolTable.getModuleName();
			m.ownerType=name;
			m.returnType="void";
			collectParamsInto(m,c.arguments);
		}
		for(FunctionDecl m: node.methods){
			collectClassMethod(ast,type,m);
		}
		if(node.destructor!=null){
			String dtorKey=MangleUtil.mangleClassDestructor(type.runtimeName());
			FunctionSymbol m=type.defineMethod(dtorKey,node.destructor);
			m.originalName="<destroy>";
			m.isPublic=true;
			m.ownerModule=symbolTable.getModuleName();
			m.ownerType=name;
			m.returnType="void";
		}
	}
	private void collectEnum(NiuUuASTRoot ast,EnumDecl node){
		if(node.name==null||node.name.value==null){
			error("enum 缺少名称",node);
			return;
		}
		String name=node.name.value;
		TypeSymbol type=defineTopLevelType(ast,name,node,node.isPublic!=null);
		if(type==null) return;
		type.isEnum=true;
		// 值类型：<int> / <String>，默认 int32
		if(node.type!=null&&node.type.name!=null){
			type.enumValueType=typeNameOf(dict,node.type);
		}
		else{
			type.enumValueType="int32";
		}
		boolean isNumeric=isNumericEnumValueType(type.enumValueType);
		long autoCounter=1;                            // 自增计数器（与 C++ 一致：显式赋值后从该值继续递增）
		Set<String> usedValues=type.usedConstValueKeys; // C-44：判重集合挂在类型上（延迟折叠的成员也要查）
		String lastMemberName=null;                   // 延迟自动值链用：前一个成员名
		boolean lastDeferred=false;                   // 前一个显式成员是否被延迟折叠
		for(ASTNode m: node.enums){
			if(m==null) continue;
			Identifier memberName=null;
			ASTNode valueExpr=null;
			boolean isAuto=false;
			if(m.getType()==ASTType.IDENTIFIER){
				memberName=(Identifier)m;
				isAuto=true;                          // 无显式赋值
			}
			else if(m.getType()==ASTType.EXPR_BINARY){
				BinaryExpr be=(BinaryExpr)m;
				if(be.left instanceof Identifier) memberName=(Identifier)be.left;
				valueExpr=be.right;
			}
			if(memberName==null||memberName.value==null) continue;
			String mname=memberName.value;
			if(type.staticFields.containsKey(mname)){
				error("enum 成员重复: "+name+"."+mname,m);
				continue;
			}
			// ★ 自动值推断
			if(isAuto){
				if(isNumeric){
					if(lastDeferred){
						// C-44：前面的显式值是表达式、还没折叠出来 → 本自动成员
						// 也延迟，值 = 前一个成员 + 1（折叠期由前向引用解析）
						valueExpr=new BinaryExpr(new Identifier(lastMemberName),"+",
												 new NumberLiteral("1"));
					}
					else{
						valueExpr=new NumberLiteral(String.valueOf(autoCounter));
						autoCounter++;
					}
				}
				else{
					valueExpr=new NullValue();
				}
			}
			// ★ 值唯一性检测
			String key=staticValueKey(valueExpr);
			if(key!=null&&!usedValues.add(key)){
				error("enum 成员值重复: "+name+"."+mname+" = "+key,m);
				continue;
			}
			FieldSymbol f=type.defineStaticField(mname,name,valueExpr);
			f.isConst=true;
			f.isStatic=true;
			f.isPublic=true;   // enum 成员只能是 public
			// ★ enum 值编译期填充：字面量直接填；表达式挂折叠队列（C-44），
			//   折叠不出来在 foldStaticConsts 里报错
			if(valueExpr instanceof NumberLiteral){
				try{
					f.constValue=yzrilyzr.mala.CodeUtil.parseLongLiteral(
							((NumberLiteral)valueExpr).value);
					f.hasConstValue=true;
					// B.1：显式赋值后，后续自动成员从该值继续递增（同 C++）
					autoCounter=f.constValue+1;
					lastDeferred=false;
				}catch(NumberFormatException e){
					error("enum 成员值必须是整数: "+name+"."+mname+" = "+
						  ((NumberLiteral)valueExpr).value,m);
				}
			}
			else if(valueExpr instanceof NullValue){
				lastDeferred=false;
				if(dict.req(StdTranslateDict.K_STRING_NAME).equals(type.enumValueType)){
					// String 枚举 null 成员（D）：空引用字符串
					f.constStringValue=null;
					f.hasConstString=true;
				}
				else{
					f.constValue=0;
					f.hasConstValue=true;
				}
			}
			else if(valueExpr instanceof StringLiteral){
				// String 枚举成员：文本存 rodata string_t（null 成员走 NullValue 分支）
				f.constStringValue=((StringLiteral)valueExpr).value;
				f.hasConstString=true;
				lastDeferred=false;
			}
			else{
				// C-44：常量表达式（`A = 100 - 8`、`B = A * 2`、`MAX = Other.MAX_VALUE - 1`）
				pendingConstFolds.add(new PendingConstFold(type,f,valueExpr,true));
				lastDeferred=true;
			}
			lastMemberName=mname;
			if(m.getType()==ASTType.IDENTIFIER){
				f.declaration=m;
			}
			else if(m.getType()==ASTType.EXPR_BINARY){
				assert m instanceof BinaryExpr;
				BinaryExpr be=(BinaryExpr)m;
				f.declaration=be.left;
			}
		}
	}
	// ============================================================
	// 接口
	// ============================================================
	private void collectInterface(NiuUuASTRoot ast,InterfaceDecl node){
		if(node.name==null||node.name.name==null){
			error("接口缺少名称",node);
			return;
		}
		String name=node.name.name.value;
		TypeSymbol type=defineTopLevelType(ast,name,node,node.isPublic!=null);
		if(type==null) return;
		type.isInterface=true;
		if(node.name.templateTypeName!=null){
			for(TypeInfo tp: node.name.templateTypeName){
				if(tp==null||tp.name==null||tp.name.value==null) continue;
				if(!type.templateParams.add(tp.name.value)){
					error("模板参数重复: "+tp.name.value,tp);
				}
			}
			collectTemplateConstraints(type.templateConstraints,node.name.templateTypeName);
		}
		for(TypeInfo t: node.extendsList){
			if(t!=null&&t.name!=null) type.interfaces.add(typeNameOf(dict,t));
		}
		for(ValueDeclStatement stmt: node.staticConstList){
			if(stmt==null||stmt.values==null) continue;
			if(ASTUtil.hasModifier(stmt.modifiers,"private")){
				error("接口成员只能是 public（可省略修饰符）：不能声明 private 静态常量",stmt);
			}
			for(ValueDeclarator v: stmt.values){
				if(v==null||v.name==null) continue;
				String cname=v.name.value;
				String ctype=(v.type!=null)?typeNameOf(dict,v.type):"auto";
				if(type.staticConsts.containsKey(cname)){
					error("静态常量重复声明: "+type.name+"."+cname,v);
					continue;
				}
				type.defineStaticConst(cname,ctype,v).isPublic=true;
			}
		}
		for(FunctionDecl m: node.methods){
			if(m==null||m.name==null||m.name.value==null) continue;
			// C-188：虚函数模板 fail-closed（malabehavior「虚函数模板」）。
			// 只拦方法自身声明的模板参数 <U>；接口的类型形参 MyIf<T> 是合法的。
			checkVirtualTemplate(m);
			if(ASTUtil.hasModifier(m.modifiers,"private")){
				error("接口成员只能是 public（可省略修饰符）：不能声明 private 方法",m);
			}
			// C-153：接口的 static fn 是编译期静态调用的普通函数，不参与虚分派，
			// 因此不能进 methods（VTable 槽表只枚举 methods）。过去不分 static
			// 一律 defineMethod，一旦给 Object 加 operator_* 就会把槽数撑大、导致
			// 跨模块接口槽基址整体后移（C-06）。这里与 collectClassMethod 对齐。
			boolean isStatic=ASTUtil.hasModifier(m.modifiers,"static");
			String original=m.name.value;
			String mangled=MangleUtil.mangleInterfaceMethod(dict,ast,type.runtimeName(),m);
			Map<String,FunctionSymbol> table=isStatic?type.staticMethods:type.methods;
			if(table.containsKey(mangled)){
				error("方法签名重复: "+type.name+"."+mangled,m);
				return;
			}
			FunctionSymbol fn=isStatic?type.defineStaticMethod(mangled,m):type.defineMethod(mangled,m);
			fn.originalName=original;
			fn.isPublic=memberVisibility(type,m.modifiers);
			fn.isExplicitConst=ASTUtil.hasModifier(m.modifiers,"const"); // #13
			// 泛型接口方法（fn reduce<U>(...)）：模板形参加进符号（validateTypeReferences
			// 放行 + IR 单态化按调用点实例生成）。以前只 collectClassMethod 有这里漏了 →
			// 函数指针形参 `(U,E)->U` 里的 U 在 S2 报「未定义的类型 'U'」
			checkTemplateParamShadowing(type,m);
			for(TypeInfo tp: m.templateTypeName){
				if(tp!=null&&tp.name!=null) fn.templateParams.add(tp.name.value);
			}
			fn.ownerModule=symbolTable.getModuleName();
			fn.ownerType=name;
			fn.returnType=(m.returnType!=null&&m.returnType.name!=null)?typeNameOf(
					dict,m.returnType):"void";
			collectParamsInto(fn,m.arguments);
		}
	}
	// ============================================================
	// 结构体
	// ============================================================
	private void collectStruct(NiuUuASTRoot ast,StructDecl node){
		if(node.name==null||node.name.name.value==null){
			error("结构体缺少名称",node);
			return;
		}
		String name=node.name.name.value;
		TypeSymbol type=defineTopLevelType(ast,name,node,node.isPublic!=null);
		if(type==null) return;
		type.isStruct=true;
		if(node.name.templateTypeName!=null){
			for(TypeInfo tp: node.name.templateTypeName){
				if(tp==null||tp.name==null||tp.name.value==null) continue;
				if(!type.templateParams.add(tp.name.value)){
					error("模板参数重复: "+tp.name.value,tp);
				}
			}
			collectTemplateConstraints(type.templateConstraints,node.name.templateTypeName);
		}
		for(ASTNode field: node.fields){
			if(field==null) continue;
			switch(field.getType()){
				case TYPE_INFO -> {
					TypeInfo t=(TypeInfo)field;
					if(t.name==null||t.name.value==null) continue;
					if(t.isExpand){
						// B.20/A2.18：`...A;` 是展开字段（把 A 的默认 public 实例字段按声明位置展开进来），
						// 不是"嵌入一个 A 类型的字段"。目标可能后声明，所以记下来统一解析。
						pendingExpansions.add(new PendingExpansion(type,t.name.value,t));
					}
					else{
						// 老的嵌入式写法 `A;`：当成一个名为 A、类型为 A 的字段（保持原行为）
						String fname=t.name.value;
						String ftype=typeNameOf(dict,t);
						if(type.fields.containsKey(fname)){
							error("嵌入字段重复: "+type.name+"."+fname,t);
							continue;
						}
						type.defineField(fname,ftype,t).isPublic=true;
					}
				}
				case VAR_STMT -> {
					ValueDeclStatement stmt=(ValueDeclStatement)field;
					if(stmt.values==null) continue;
					boolean isStatic=stmt.isStatic();
					for(ValueDeclarator v: stmt.values){
						if(v==null||v.name==null) continue;
						String fname=v.name.value;
						String ftype=(v.type!=null)?typeNameOf(dict,v.type):"auto";
						if(type.fields.containsKey(fname)||type.staticFields.containsKey(fname)){
							error("字段重复声明: "+type.name+"."+fname,v);
							continue;
						}
						// static 字段：和顶层全局变量一样（不占对象空间）
						if(isStatic){
							FieldSymbol f=type.defineStaticField(fname,ftype,v);
							f.isConst=stmt.isConst;
							f.isMutable=ASTUtil.hasModifier(stmt.modifiers,"mutable");
							f.isPublic=memberVisibility(type,stmt.modifiers);
							f.sourceName=memberSourceName(f.isPublic);
						}
						else{
							FieldSymbol f=type.defineField(fname,ftype,v);
							f.isMutable=ASTUtil.hasModifier(stmt.modifiers,"mutable");
							f.isPublic=memberVisibility(type,stmt.modifiers);
							f.sourceName=memberSourceName(f.isPublic);
						}
					}
				}
				default -> {
				}
			}
		}
		for(ConstructorFuncDecl c: node.constructors){
			if(c==null) continue;
			String key=MangleUtil.mangleStructConstructor(dict,type.runtimeName(),c);
			if(type.methods.containsKey(key)){
				error("构造函数签名重复: "+key,c);
				continue;
			}
			FunctionSymbol m=type.defineMethod(key,c);
			m.originalName="<init>";
			m.isPublic=constructorVisibility(type,c);
			m.sourceName=memberSourceName(m.isPublic);
			m.ownerModule=symbolTable.getModuleName();
			m.ownerType=name;
			m.returnType="void";
			collectParamsInto(m,c.arguments);
		}
		for(FunctionDecl m: node.methods){
			if(m==null||m.name==null||m.name.value==null) continue;
			// C-188：虚函数模板 fail-closed（struct 理论上无 virtual，统一兜底）。
			checkVirtualTemplate(m);
			String original=m.name.value;
			String mangled=MangleUtil.mangleStructMethod(dict,ast,type.runtimeName(),m);
			if(type.methods.containsKey(mangled)){
				error("方法签名重复: "+type.name+"."+mangled,m);
				continue;
			}
			FunctionSymbol fn=type.defineMethod(mangled,m);
			fn.originalName=original;
			fn.isPublic=memberVisibility(type,m.modifiers);
			fn.sourceName=memberSourceName(fn.isPublic);
			fn.isExplicitConst=ASTUtil.hasModifier(m.modifiers,"const"); // #13
			// 泛型结构体方法（fn m<T>(...)）：同 collectClassMethod（模板形参加进符号）
			checkTemplateParamShadowing(type,m);
			for(TypeInfo tp: m.templateTypeName){
				if(tp!=null&&tp.name!=null) fn.templateParams.add(tp.name.value);
			}
			fn.ownerModule=symbolTable.getModuleName();
			fn.ownerType=name;
			fn.returnType=(m.returnType!=null&&m.returnType.name!=null)?typeNameOf(
					dict,m.returnType):"void";
			fn.isNative=m.isNative();
			fn.isStatic=m.isStatic();
			collectParamsInto(fn,m.arguments);
		}
		// 结构体析构（malabehavior：只有显式声明析构才会调用析构函数）
		if(node.destructor!=null){
			String dtorKey=MangleUtil.mangleStructDestructor(type.runtimeName());
			FunctionSymbol m=type.defineMethod(dtorKey,node.destructor);
			m.originalName="<destroy>";
			m.isPublic=true;
			m.ownerModule=symbolTable.getModuleName();
			m.ownerType=name;
			m.returnType="void";
		}
	}
	// ============================================================
	// 顶层函数
	// ============================================================
	private void collectFunction(NiuUuASTRoot ast,FunctionDecl node){
		if(node.name==null||node.name.value==null){
			error("函数缺少名称",node);
			return;
		}
		String mangled=MangleUtil.mangleFunction(dict,ast,node);
		FunctionSymbol prev=symbolTable.getFunction(mangled);
		if(prev!=null){
			// 外部依赖注册的同名符号：本模块声明优先（遮蔽），先删外部符号再注册
			if(prev.ownerModule!=null&&!prev.ownerModule.equals(symbolTable.getModuleName())){
				symbolTable.removeExternalFunction(mangled);
			}
			else{
				error("函数重复声明: "+mangled,node);
				return;
			}
		}
		FunctionSymbol fn=symbolTable.defineFunction(mangled,node);
		fn.originalName=node.name.value;
		// 模板参数：fn arraycopy<T>(...)（AOT 单态化）
		for(TypeInfo tp: node.templateTypeName){
			if(tp!=null&&tp.name!=null) fn.templateParams.add(tp.name.value);
		}
		collectTemplateConstraints(fn.templateConstraints,node.templateTypeName);
		// 非 public 函数归属当前源文件（本文件同名函数遮蔽全局 public 同名函数）；
		// public 与 native 都是全局可见，不受文件限制
		boolean isPublic=ASTUtil.hasModifierFlag(node,"public")||node.isNative();
		// C-180：符号上的 isPublic 必须同步标记，否则 S2 顶层可见性检查把 public
		// 函数也当成文件私有；native 顶层函数与 public 同为项目级可见。
		fn.isPublic=isPublic;
		fn.sourceName=isPublic?null:ast.sourceName;
		fn.returnType=(node.returnType!=null&&node.returnType.name!=null)?typeNameOf(
				dict,node.returnType):"void";
		// 没有返回类型注解 = void；void 函数不能 `return 表达式`。
		// 以前这里直接放过，IR 按 void 生成，调用点不接管返回值 -> 运行期泄漏。
		if(!"void".equals(normalizeTypeName(fn.returnType))
		   &&!"auto".equals(normalizeTypeName(fn.returnType))){ /* 显式返回类型 */ }
		else if(hasReturnValue(node.code)) error("返回值为 void 的函数不能返回内容",node);
		fn.isNative=node.isNative();
		fn.isStatic=node.isStatic();
		collectParamsInto(fn,node.arguments);
	}
	private void collectGlobalVariable(NiuUuASTRoot root,ValueDeclStatement node){
		if(node.values==null) return;
		for(ValueDeclarator v: node.values){
			if(v==null||v.name==null) continue;
			String originalName=v.name.value;
			String mangled=MangleUtil.mangleGlobalVariable(root,v);
			VariableSymbol prevGlobal=symbolTable.getGlobal(mangled);
			if(prevGlobal!=null){
				if(prevGlobal.fromModule!=null
				   &&!prevGlobal.fromModule.equals(symbolTable.getModuleName())){
					// 外部依赖注册的同名全局：本模块声明优先（遮蔽）
					symbolTable.removeExternalGlobal(mangled);
				}
				else{
					error("符号重复声明: "+mangled,v);
					continue;
				}
			}
			String typeName=(v.type!=null)?typeNameOf(dict,v.type):"auto";
			VariableSymbol var=symbolTable.defineGlobal(mangled,originalName,typeName,v);
			var.isConst=node.isConst;
			// C-41 余项：public 顶层全局要标记可见性，ModuleExportInfo / 使用方
			// registerExternalGlobal 才能把它带进依赖摘要（否则跨模块查不到）。
			var.isPublic=ASTUtil.hasModifierFlag(node,"public");
			// 本文件私有全局遮蔽项目级/依赖模块同名符号时给出提示（语义仍是本地私有优先）。
			for(VariableSymbol old: symbolTable.findVariablesByOriginalName(originalName)){
				if(old!=var&&old.fromModule!=null
				   &&!old.fromModule.equals(symbolTable.getModuleName())
				   &&logger!=null){
					logger.i("名称遮蔽","本文件的全局 '"+originalName+"' 遮蔽了模块 "
									+old.fromModule+" 导出的同名全局；本文件内使用本地私有项");
				}
			}
		}
	}
	// ============================================================
	// import
	// ============================================================
	private void collectImport(ImportStatement node){
		if(node.moduleName==null||node.moduleName.value==null){
			error("import 缺少模块名",node);
			return;
		}
		String moduleName=node.moduleName.value;
		if(node.imports.isEmpty()){
			error("import 缺少导入符号",node);
			return;
		}
		if(node.isStar()){
			symbolTable.addImport("*",moduleName);
			return;
		}
		for(ImportIdentifier imp: node.imports){
			if(imp==null||imp.fromName==null||imp.fromName.value==null) continue;
			String originalName=imp.fromName.value;
			String localName=(imp.asName!=null&&imp.asName.value!=null)?imp.asName.value:originalName;
			if(symbolTable.hasImport(localName)){
				error("导入符号重复: "+localName,imp);
				continue;
			}
			ImportSymbol s=symbolTable.addImport(localName,moduleName);
			s.originalName=originalName;
		}
	}
	// ============================================================
	// export
	// ============================================================
	private void collectExport(ExportStatement node){
		if(node.exports.isEmpty()){
			error("export 语句为空",node);
			return;
		}
		for(Identifier id: node.exports){
			if(id==null||id.value==null) continue;
			String name=id.value;
			// 签名限定 export（消除重载歧义）：operator==(String, String)->boolean ——
			// 只导出签名匹配的那个重载（参数类型顺序一致 + 可选返回类型一致），
			// 其它同名重载（如 operator==(null)）不受影响。
			int paren=name.indexOf('(');
			if(paren>0){
				String base=name.substring(0,paren);
				String sig=name.substring(paren);
				List<FunctionSymbol> fs=symbolTable.findFunctionsByOriginalName(base);
				for(FunctionSymbol f: fs){
					if(exportSigMatches(f,sig)) f.isExported=true;
				}
				continue;
			}
			// 用 getTypeRaw：typealias 的 getType 会透明展开目标，别名指向基本类型
			// （typealias Handle = long）或尚未物化的模板实例时 getType 返回 null，
			// 会被误报「export 导出的符号未定义」。
			TypeSymbol type=symbolTable.getTypeRaw(name);
			if(type!=null){
				type.isExported=true;
				continue;
			}
			List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(name);
			if(!vars.isEmpty()){
				for(VariableSymbol v: vars) v.isExported=true;
				continue;
			}
			List<FunctionSymbol> funcs=symbolTable.findFunctionsByOriginalName(name);
			if(!funcs.isEmpty()){
				for(FunctionSymbol f: funcs) f.isExported=true;
				continue;
			}
			int dot=name.indexOf('.');
			if(dot>0){
				String typeName=name.substring(0,dot);
				String methodName=name.substring(dot+1);
				TypeSymbol t=symbolTable.getType(typeName);
				if(t!=null){
					boolean found=false;
					for(FunctionSymbol m: t.methods.values()){
						if(methodName.equals(m.originalName)){
							m.isExported=true;
							found=true;
						}
					}
					if(found) continue;
				}
			}
			error("export 引用了未声明的符号: "+name,node);
		}
	}
	/**
	 * 签名限定 export 的匹配：sig 形如 "(A,B)->R"（无空格，参数类型逗号分隔，->R 可选）。
	 * 参数类型必须与函数实参类型列表完全一致（归一化后比较）；返回类型给出时也必须一致
	 * （bool/boolean 归一化成 bool，故 ->boolean 与声明 : boolean 匹配）。
	 */
	private boolean exportSigMatches(FunctionSymbol f,String sig){
		int arrow=sig.indexOf("->");
		String paramsPart=arrow>=0?sig.substring(0,arrow):sig;
		String retPart=arrow>=0?sig.substring(arrow+2):null;
		String p=paramsPart.startsWith("(")&&paramsPart.endsWith(")")
				?paramsPart.substring(1,paramsPart.length()-1):paramsPart;
		String[] pts=p.isEmpty()?new String[0]:p.split(",");
		java.util.List<String> at=f.argTypes();
		if(at.size()!=pts.length) return false;
		for(int i=0;i<pts.length;i++){
			if(!yzrilyzr.mala.CodeUtil.normalizeTypeName(pts[i])
									  .equals(yzrilyzr.mala.CodeUtil.normalizeTypeName(at.get(i)))) return false;
		}
		return retPart==null||CodeUtil.normalizeTypeName(retPart)
									  .equals(CodeUtil.normalizeTypeName(f.returnType));
	}
	private void collectFieldStatement(TypeSymbol type,ValueDeclStatement stmt){
		if(stmt==null||stmt.values==null) return;
		boolean isStatic=stmt.isStatic();
		boolean isConst=stmt.isConst;
		for(ValueDeclarator v: stmt.values){
			if(v==null||v.name==null) continue;
			String fname=v.name.value;
			String ftype=(v.type!=null)?typeNameOf(dict,v.type):"auto";
			// #5：const 字段（static 或实例）无显式类型时从 initializer 推断类型——
			// 否则 ftype 停留 "auto"：读路径类型推断不出（吞后续输出/崩）且槽/默认值
			// 宽度不对。与顶层 `const x = 5`（S1 全局变量路径）同规则。
			// 字符串字面量在 lowering 后是 `new String("...", UTF8)`（NewExpr），
			// 不是 StringLiteral，所以用 stringConstTextOf 统一提取。
			if(isConst&&v.type==null&&v.initializer!=null){
				if(v.initializer instanceof NumberLiteral){
					ftype=yzrilyzr.mala.CodeUtil.literalTypeOf(
							((NumberLiteral)v.initializer).value);
				}
				else if(stringConstTextOf(v.initializer)!=null){
					ftype=dict.req(StdTranslateDict.K_STRING_NAME);
				}
			}
			FieldSymbol fs;
			if(isStatic){
				if(type.staticFields.containsKey(fname)){
					error("静态字段重复声明: "+type.name+"."+fname,v);
					continue;
				}
				fs=type.defineStaticField(fname,ftype,v);
			}
			else{
				if(type.fields.containsKey(fname)){
					error("字段重复声明: "+type.name+"."+fname,v);
					continue;
				}
				fs=type.defineField(fname,ftype,v);
			}
			fs.isConst=isConst;
			fs.isMutable=ASTUtil.hasModifier(stmt.modifiers,"mutable");
			fs.isPublic=memberVisibility(type,stmt.modifiers);
			fs.sourceName=memberSourceName(fs.isPublic);
			// #5：静态 const 字段编译期填充（同 enum 路径）——值放 rodata（&v:常量），
			// 否则 genMemberRead 走 rw 槽（未初始化 → 读到 0）。
			// C-44：单个整数字面量直接填；其余表达式挂折叠队列，
			// 折叠不出来在 foldStaticConsts 里报错（const 不分配 rw 槽，不能静默读 0）。
			if(isStatic&&isConst&&v.initializer instanceof NumberLiteral){
				try{
					fs.constValue=yzrilyzr.mala.CodeUtil.parseLongLiteral(
							((NumberLiteral)v.initializer).value);
					fs.hasConstValue=true;
				}catch(NumberFormatException e){
					// 非整数字面量（如 1.5）不填 constValue，留给普通静态槽
				}
			}
			else if(isStatic&&isConst){
				String stext=stringConstTextOf(v.initializer);
				if(stext!=null){
					fs.constStringValue=stext;
					fs.hasConstString=true;
				}
				else if(v.initializer!=null){
					pendingConstFolds.add(new PendingConstFold(type,fs,v.initializer,false));
				}
			}
		}
	}
	/**
	 * 成员符号的声明源文件：public 成员不限制，非 public 记本源文件名。
	 */
	private String memberSourceName(boolean isPublic){
		return isPublic?null:symbolTable.currentSource;
	}
	/**
	 * 把模板参数上的约束（`T: A &amp; B | C`）收集到符号上。
	 * <p>外层 = OR 分支、内层 = AND 组；约束名规范化成 `int32` 这类内部类型名，
	 * 实例化时按名字/接口实现关系校验（见 TemplateConstraints）。
	 */
	private void collectTemplateConstraints(
			java.util.Map<String,java.util.List<java.util.List<String>>> dst,
			java.util.List<TypeInfo> params){
		if(dst==null||params==null) return;
		for(TypeInfo tp: params){
			if(tp==null||tp.name==null||tp.name.value==null) continue;
			if(tp.constraintGroups==null||tp.constraintGroups.isEmpty()) continue;
			java.util.List<java.util.List<String>> groups=new java.util.ArrayList<>();
			for(java.util.List<TypeInfo> g: tp.constraintGroups){
				java.util.List<String> and=new java.util.ArrayList<>();
				for(TypeInfo c: g){
					if(c==null||c.name==null||c.name.value==null) continue;
					and.add(normalizeTypeName(typeNameOf(dict,c)));
				}
				if(!and.isEmpty()) groups.add(and);
			}
			if(!groups.isEmpty()) dst.put(tp.name.value,groups);
		}
	}
	/**
	 * 模板参数遮蔽检查（malabehavior「模板」）：外部（所属类型）已有模板参数时，
	 * 内部方法**不能声明与外部同名的模板参数**（`class MyClass<T>{ fn test2<T>(...); }`
	 * 非法 —— 两个 T 无法区分，宏式替换语义会串）。
	 */
	private void checkTemplateParamShadowing(TypeSymbol type,FunctionDecl m){
		if(type==null||type.templateParams.isEmpty()) return;
		for(TypeInfo tp: m.templateTypeName){
			if(tp==null||tp.name==null) continue;
			if(type.templateParams.contains(tp.name.value)){
				error("不能在内部声明与外部同名的模板参数: "+tp.name.value
					  +"（类型 "+type.name+" 已声明同名模板参数）",m);
			}
		}
	}
	/**
	 * C-188：虚函数不能是函数模板（malabehavior「虚函数模板」，fail-closed）。
	 * <p>虚方法靠 VTable 在运行期按固定槽签名分派，模板则由编译器在调用点
	 * 单态化生成独立实例，两者机制冲突。仅检查**方法自身**声明的模板参数
	 * （{@code m.templateTypeName}）；所属 class/interface 的类型形参
	 * （{@code interface MyIf<T>}）不是方法模板，虚方法签名里使用 T 合法。
	 */
	private void checkVirtualTemplate(FunctionDecl m){
		if(m==null||m.templateTypeName.isEmpty()) return;
		if(!ASTUtil.hasModifierFlag(m,"virtual")) return;
		String name=m.name!=null&&m.name.value!=null?m.name.value:"?";
		error("虚函数不能声明模板参数（virtual fn "+name+"<...>）："
			  +"虚分派依赖固定 VTable 槽，与编译期模板实例化冲突",m);
	}
	private void collectClassMethod(NiuUuASTRoot ast,TypeSymbol type,FunctionDecl m){
		if(m==null||m.name==null||m.name.value==null) return;
		// C-188：虚函数模板 fail-closed（malabehavior「虚函数模板」）。
		// 方法级模板 <U> 无法在 VTable 里表示，virtual fn m<U>() 一律编译错误；
		// 类级模板参数（class C<T>）不在此列，虚方法签名里用 T 仍合法。
		checkVirtualTemplate(m);
		boolean isStatic=ASTUtil.hasModifier(m.modifiers,"static");
		String original=m.name.value;
		String mangled=MangleUtil.mangleClassMethod(dict,ast,type.runtimeName(),m);
		Map<String,FunctionSymbol> table=isStatic?type.staticMethods:type.methods;
		if(table.containsKey(mangled)){
			error("方法签名重复: "+type.name+"."+mangled,m);
			return;
		}
		FunctionSymbol fn=isStatic?type.defineStaticMethod(mangled,m):type.defineMethod(mangled,m);
		fn.originalName=original;
		fn.isPublic=memberVisibility(type,m.modifiers);
		fn.sourceName=memberSourceName(fn.isPublic);
		fn.isExplicitConst=ASTUtil.hasModifier(m.modifiers,"const"); // #13
		// 模板方法：static fn arraycopy<T>(...)（AOT 单态化）
		checkTemplateParamShadowing(type,m);
		for(TypeInfo tp: m.templateTypeName){
			if(tp!=null&&tp.name!=null) fn.templateParams.add(tp.name.value);
		}
		collectTemplateConstraints(fn.templateConstraints,m.templateTypeName);
		fn.ownerModule=symbolTable.getModuleName();
		fn.ownerType=type.name;
		fn.returnType=(m.returnType!=null&&m.returnType.name!=null)?typeNameOf(dict,m.returnType):"void";
		fn.isNative=m.isNative();
		fn.isStatic=m.isStatic();
		collectParamsInto(fn,m.arguments);
	}
	/**
	 * 一个待折叠的编译期常量：收集阶段初始化器不是「单个字面量」时挂到这里，
	 * 由 {@link #foldStaticConsts()} 多轮迭代折叠（常量之间允许前向引用，
	 * 折到不动点后仍折叠不出来的报编译错误 —— const 不分配 rw 槽，
	 * 留到运行期只能读到 0，必须 fail-closed）。
	 */
	private static final class PendingConstFold{
		final TypeSymbol owner;
		final FieldSymbol field;
		final ASTNode expr;
		final boolean isEnumMember;
		PendingConstFold(TypeSymbol owner,FieldSymbol field,ASTNode expr,boolean isEnumMember){
			this.owner=owner;
			this.field=field;
			this.expr=expr;
			this.isEnumMember=isEnumMember;
		}
	}
	/**
	 * 一个待解析的展开点：把结构体 {@code targetName} 的默认 public 实例字段
	 * 按 {@code ...A} 在源码里的位置展开进 {@code owner}。
	 */
	private static final class PendingExpansion{
		final TypeSymbol owner;
		final String targetName;
		final TypeInfo site;
		/**
		 * 本展开点已经搬过来的字段名：保证多轮迭代幂等、链式展开能收敛
		 */
		final Set<String> imported=new HashSet<>();
		PendingExpansion(TypeSymbol owner,String targetName,TypeInfo site){
			this.owner=owner;
			this.targetName=targetName;
			this.site=site;
		}
	}
	// ============================================================
	// 内部 visitor：Identifier 绑定
	// ============================================================
	private class IdentifierBinderVisitor implements ASTNodeVisitor{
		@Override
		public boolean visit(ASTNode node){
			if(node==null) return true;
			if(node.getType()==ASTType.IDENTIFIER){
				bindIdentifier((Identifier)node);
			}
			return true;
		}
		private void bindIdentifier(Identifier node){
			if(node.value==null) return;
			// ★ 新增：如果这个 Identifier 是 MemberAccess 的 member，跳过
			//   this.xxx / a.xxx / MyClass.xxx 里的 xxx 都交给 S2 处理
			if(isMemberAccessMember(node)) return;
			// 1) 本文件作用域链
			Scope scope=node.scope;
			if(scope!=null){
				Symbol sym=scope.resolve(node.value);
				if(sym!=null){
					node.resolvedSymbol=sym;                 // ← 关键
					TypeInfo resolved=typeFromSymbol(sym);
					if(resolved!=null) node.resolvedType=resolved;
					if(sym instanceof VariableSymbol&&isTopLevelGlobal((VariableSymbol)sym)){
						warnGlobalShadowing(node,node.value);
					}
					return;
				}
			}
			// 2) 查当前类的字段（this.x 的隐式形式）
			Symbol fieldSym=resolveThisField(node);
			if(fieldSym!=null){
				node.resolvedSymbol=fieldSym;
				TypeInfo resolved=typeFromSymbol(fieldSym);
				if(resolved!=null) node.resolvedType=resolved;
				return;
			}
			// 2) 本模块 symbolTable
			String name=node.value;
			TypeSymbol type=symbolTable.getType(name);
			if(type!=null){
				node.resolvedSymbol=type;                    // ← 类型名也记上
				node.resolvedType=parseTypeString(type.name);
				return;
			}
			List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(name);
			if(!vars.isEmpty()){
				node.resolvedSymbol=vars.get(0);             // ← 全局变量
				node.resolvedType=parseTypeString(vars.get(0).typeName);
				return;
			}
			ImportSymbol imp=symbolTable.getImport(name);
			if(imp!=null){
				node.resolvedSymbol=imp;                     // ← import 别名
				node.resolvedType=parseTypeString(imp.originalName);
				return;
			}
			// 3) 跨文件（只 public）
			Symbol crossFile=symbolTable.projectScope.findPublicSymbol(name);
			if(crossFile!=null){
				node.resolvedSymbol=crossFile;               // ← 跨文件符号
				TypeInfo resolved=typeFromSymbol(crossFile);
				if(resolved!=null) node.resolvedType=resolved;
			}
		}
		/**
		 * 判断这个 Identifier 是否是 MemberAccessExpr 的 member。
		 */
		private boolean isMemberAccessMember(Identifier id){
			ASTNode parent=id.parent;
			return parent instanceof MemberAccessExpr&&((MemberAccessExpr)parent).member==id;
		}
		/**
		 * 从 Symbol 的 declaration 反推它对应的 TypeInfo。
		 * <p>
		 * 规则：
		 * ValueDeclarator → v.type（可能是 auto）
		 * Parameter       → p.type
		 * FunctionDecl    → f.returnType
		 * ConstructorFuncDecl → void
		 * DestructorFuncDecl  → void
		 * TypeSymbol      → 该类型名本身
		 * 其它            → null
		 */
		private TypeInfo typeFromSymbol(Symbol sym){
			if(sym==null) return null;
			ASTNode decl=sym.declaration;
			if(decl==null) return null;
			switch(decl.getType()){
				case VAR_DECL:{
					ValueDeclarator v=(ValueDeclarator)decl;
					return v.type;
				}
				case PARAMETER:{
					Parameter p=(Parameter)decl;
					return p.type;
				}
				case FUNC_DECL:{
					FunctionDecl f=(FunctionDecl)decl;
					return f.returnType;
				}
				case CONSTRUCTOR_DECL:
				case DESTRUCTOR_DECL:{
					// 构造/析构返回 void
					TypeInfo t=new TypeInfo();
					t.name=new Identifier("void");
					return t;
				}
				case CLASS_DECL:
				case STRUCT_DECL:
				case INTERFACE_DECL:
				case TYPE_INFO:{
					return parseTypeString(sym.name);
				}
				default:
					return null;
			}
		}
		/**
		 * 判断 VariableSymbol 是否是顶层全局变量（ValueDeclarator → ValueDeclStatement → NiuUuASTRoot）。
		 * 函数内局部变量 / 参数不满足。
		 */
		private boolean isTopLevelGlobal(VariableSymbol sym){
			ASTNode d=sym.declaration;
			if(d==null) return false;
			ASTNode stmt=d.parent;
			if(stmt==null) return false;
			return stmt.parent instanceof NiuUuASTRoot;
		}
		/**
		 * 遮蔽警告（规范「顶层可见性修饰」45 行）：本源文件的全局变量遮蔽项目级 public 同名
		 * 全局变量 → 编译器弹警告（取值仍按本文件优先，既有行为不变）。
		 */
		private void warnGlobalShadowing(ASTNode node,String name){
			List<VariableSymbol> vars=symbolTable.findVariablesByOriginalName(name);
			if(vars.size()<2) return;
			String cur=currentSourceName(node);
			if(cur==null) return;
			String prefix="g_v_"+cur+"_";
			boolean hasLocal=false, hasPublic=false;
			for(VariableSymbol v: vars){
				if(v.name==null) continue;
				if(v.name.startsWith(prefix)) hasLocal=true;
				else if(v.name.startsWith("g_v__")) hasPublic=true;
			}
			if(hasLocal&&hasPublic&&logger!=null){
				logger.i("语义分析","全局变量 '"+name+"' 遮蔽了项目级 public 同名符号（本文件优先取值）");
			}
		}
		/**
		 * 沿作用域链找当前所在的类，再查该类的字段。
		 * 静态方法里只能查静态字段。
		 */
		private Symbol resolveThisField(Identifier id){
			Scope s=id.scope;
			while(s!=null){
				ASTNode scopeNode=s.scopeNode;
				// 找到所属的类 / 结构体
				if(scopeNode instanceof ClassDecl){
					String className=((ClassDecl)scopeNode).name.name.value;
					TypeSymbol type=symbolTable.getType(className);
					if(type==null) return null;
					boolean isStatic=isInsideStaticMethod(id);
					if(!isStatic){
						// 实例方法：先查实例字段，再查静态字段
						FieldSymbol f=type.fields.get(id.value);
						if(f!=null) return f;
					}
					// 静态方法：只查静态字段
					return type.staticFields.get(id.value);
				}
				if(scopeNode instanceof StructDecl){
					String structName=((StructDecl)scopeNode).name.name.value;
					TypeSymbol type=symbolTable.getType(structName);
					if(type==null) return null;
					FieldSymbol f=type.fields.get(id.value);
					if(f!=null) return f;
					return type.staticFields.get(id.value);
				}
				s=s.getParent();
			}
			return null;
		}
		/**
		 * 沿 scope 链找当前源文件作用域（SourceScope），返回其 srcPath。
		 */
		private String currentSourceName(ASTNode node){
			for(Scope s=node.scope;s!=null;s=s.getParent()){
				if(s instanceof SourceScope){
					return ((SourceScope)s).srcPath;
				}
			}
			return null;
		}
		/**
		 * 判断 id 是否在静态方法内。
		 */
		private boolean isInsideStaticMethod(Identifier id){
			Scope s=id.scope;
			while(s!=null){
				ASTNode scopeNode=s.scopeNode;
				if(scopeNode instanceof FunctionDecl){
					return ASTUtil.hasModifier(((FunctionDecl)scopeNode).modifiers,"static");
				}
				if(scopeNode instanceof ClassDecl||scopeNode instanceof StructDecl){
					return false;   // 到类边界还没找到函数，不算静态
				}
				s=s.getParent();
			}
			return false;
		}
	}
}