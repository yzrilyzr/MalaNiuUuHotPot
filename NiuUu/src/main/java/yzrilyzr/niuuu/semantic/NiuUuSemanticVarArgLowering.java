package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S2.7 —— 可变参数调用点 AST 降级。
 * <p>
 * 把 `f(a, b, c)`（目标函数最后一个形参是 `T...`）改写成
 * `f(a, [b, c])`，数组字面量用 {@link ArrayLiteral#elemTypeOverride} 固定元素类型。
 * 之后的 IR 只看到普通数组实参，不再负责打包。
 * <p>
 * 目标解析复用重载金字塔（{@link FunctionSymbol#matches}/{@link FunctionSymbol#matchScore}），
 * 模板用局部实参推导；无法确定目标时留给 IR（IR 仍有兜底打包，但正常源码都会在这里降级）。
 */
public class NiuUuSemanticVarArgLowering{
	final StdTranslateDict dict;
	private final ArrayList<NiuUuASTRoot> astRoots;
	private final NiuUuSymbolTable symbolTable;
	private final Logger logger;
	/**
	 * 当前语句里 vararg 打包产生的「临时声明 + 逐元素赋值」前置语句。
	 * walk 处理 CodeBlock 时逐语句收集并插到该语句之前。
	 */
	private final List<ASTNode> pendingPrelude=new ArrayList<>();
	private int rewritten;
	private TypeSymbol currentOwner;
	private int varArgTmpSeq;
	private NiuUuSemanticVarArgLowering(ArrayList<NiuUuASTRoot> astRoots,
										NiuUuSymbolTable symbolTable,Logger logger){
		this.dict=symbolTable.stdDict;
		this.astRoots=astRoots;
		this.symbolTable=symbolTable;
		this.logger=logger;
	}
	public static void lower(ArrayList<NiuUuASTRoot> astRoots,NiuUuSymbolTable symbolTable,Logger logger){
		if(astRoots==null) return;
		new NiuUuSemanticVarArgLowering(astRoots,symbolTable,logger).run();
	}
	/**
	 * 按顶层逗号切分模板实参列表（保留嵌套 &lt;...&gt; 不切）。
	 */
	private static List<String> splitTopLevelArgs(String s){
		List<String> out=new ArrayList<>();
		if(s==null||s.isEmpty()) return out;
		int depth=0, start=0;
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			if(c=='<'||c=='('||c=='[') depth++;
			else if(c=='>'||c==')'||c==']') depth--;
			else if(c==','&&depth==0){
				out.add(s.substring(start,i).trim());
				start=i+1;
			}
		}
		out.add(s.substring(start).trim());
		return out;
	}
	/**
	 * 函数名里的非法字符替换成下划线，用于临时变量名。
	 */
	private static String safeName(String s){
		if(s==null) return "vararg";
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<s.length();i++){
			char c=s.charAt(i);
			sb.append(Character.isLetterOrDigit(c)||c=='_'?c:'_');
		}
		return sb.length()==0?"vararg":sb.toString();
	}
	private static boolean isFloatType(String t){
		String n=CodeUtil.normalizeTypeName(t);
		return "float32".equals(n)||"float64".equals(n);
	}
	private static boolean isIntType(String t){
		String n=CodeUtil.normalizeTypeName(t);
		return switch(n){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64","char" -> true;
			default -> false;
		};
	}
	private static Map<String,String> subst(FunctionSymbol f,List<String> targs){
		Map<String,String> m=new LinkedHashMap<>();
		if(targs==null) return m;
		int i=0;
		for(String p: f.templateParams){
			if(i<targs.size()) m.put(p,targs.get(i++));
		}
		return m;
	}
	private void run(){
		for(NiuUuASTRoot ast: astRoots){
			if(ast==null) continue;
			symbolTable.currentSource=ast.sourceName;
			// root 顶层语句同样要插入 vararg 临时声明（顶层语句此时还没被包进 _module_load_）
			List<ASTNode> rebuilt=new ArrayList<>();
			List<ASTNode> snapshot=new ArrayList<>(ast.nodes);
			for(ASTNode stmt: snapshot){
				pendingPrelude.clear();
				walk(stmt);
				rebuilt.addAll(pendingPrelude);
				rebuilt.add(stmt);
			}
			pendingPrelude.clear();
			ast.nodes=rebuilt;
		}
		if(rewritten>0) logger.i("语义分析","S2.7: 可变参数 AST 降级完成，改写 "+rewritten+" 处");
	}
	/**
	 * 后序遍历：先处理子表达式（实参/接收者）里的调用，再打包当前调用。
	 */
	private void walk(ASTNode n){
		if(n==null) return;
		TypeSymbol savedOwner=currentOwner;
		if(n instanceof ClassDecl cd&&cd.name!=null&&cd.name.name!=null){
			currentOwner=symbolTable.getType(cd.name.name.value);
		}
		else if(n instanceof StructDecl sd&&sd.name!=null&&sd.name.name!=null){
			currentOwner=symbolTable.getType(sd.name.name.value);
		}
		else if(n instanceof InterfaceDecl id&&id.name!=null&&id.name.name!=null){
			currentOwner=symbolTable.getType(id.name.name.value);
		}
		try{
			if(n instanceof CodeBlock cb){
				// 逐语句处理：每条语句打包产生的 prelude（临时数组声明 + 逐元素赋值）
				// 插到该语句之前，保证临时变量先构造、再传给调用。
				List<ASTNode> rebuilt=new ArrayList<>();
				List<ASTNode> snapshot=new ArrayList<>(cb.nodes);
				for(ASTNode stmt: snapshot){
					pendingPrelude.clear();
					walk(stmt);
					rebuilt.addAll(pendingPrelude);
					rebuilt.add(stmt);
				}
				pendingPrelude.clear();
				cb.nodes=rebuilt;
				return;
			}
			List<ASTNode> children=n.getChildren();
			for(ASTNode c: children) walk(c);
			if(n instanceof FunctionCall fc) lowerCall(fc);
			else if(n instanceof NewExpr ne) lowerNew(ne);
			// 运行期数组字面量统一动态装配：EarlyLowering 在表达式位置（ARG_LIST /
			// VAR_DECL initializer）生成的 `new Array<T>(lit, len, true)` 是手工装配模式
			// （IR 按字段名写 length/data/canDelete），改为「临时变量 + new Array<T>(len)
			// + 逐元素 operator[] 赋值」，让 Array 自己的构造函数分配数据缓冲，IR 不再
			// 碰对象布局。
			lowerArrayAssembleChildren(n);
		}finally{
			currentOwner=savedOwner;
		}
	}
	private void lowerCall(FunctionCall fc){
		if(fc==null||fc.callee==null||fc.args==null) return;
		// this(...) 构造委托目前 IR 不支持打包，保持原样由 IR 报错
		if(fc.callee.getType()==ASTType.VALUE_THIS) return;
		List<String> argTypes=argTypes(fc.args);
		Target t=resolve(fc,argTypes);
		if(t!=null) validateFloatArgs(fc.args.args,t.fn,t.subst,fc);
		if(t==null||t.fn.varArgIndex()<0) return;
		pack(fc.args.args,t.fn,t.subst,fc);
	}
	private void lowerNew(NewExpr ne){
		if(ne==null||ne.isRaw||ne.type==null||ne.args==null) return;
		String tn=CodeUtil.typeNameOf(dict,ne.type);
		TypeSymbol ts=tn!=null?symbolTable.getType(tn):null;
		if(ts==null&&ne.type.name!=null) ts=symbolTable.getType(ne.type.name.value);
		if(ts==null) return;
		List<String> argTypes=argTypes(ne.args);
		Target t=resolveCtors(ts,argTypes);
		if(t==null) return;
		validateFloatArgs(ne.args.args,t.fn,t.subst,ne);
		pack(ne.args.args,t.fn,t.subst,ne);
	}
	private List<String> argTypes(ArgumentList args){
		List<String> out=new ArrayList<>();
		if(args!=null&&args.args!=null){
			for(ASTNode a: args.args) out.add(NiuUuSemanticAnalyzerS2.inferExprType(dict,a));
		}
		return out;
	}
	private Target resolve(FunctionCall fc,List<String> argTypes){
		ASTNode callee=fc.callee;
		List<String> explicit=templateArgsOf(fc);
		if(callee.getType()==ASTType.IDENTIFIER){
			String name=((Identifier)callee).value;
			if(explicit!=null){
				FunctionSymbol tpl=findTemplateFunction(name);
				if(tpl==null) return null;
				Map<String,String> subst=subst(tpl,explicit);
				return new Target(tpl,subst);
			}
			Target t=resolveFrom(symbolTable.findFunctionsByOriginalName(name),argTypes);
			// C-153 构造调用 `SumBox(1,2,3)`：callee 是类型名，构造函数不在 functions 表里。
			// 当普通函数没命中时，把 name 当 struct/class 类型名查它的构造函数（vararg 形参
			// 在构造函数上），否则 vararg 打包会漏掉所有 struct/class 构造调用。
			if(t==null){
				TypeSymbol cts=symbolTable.getType(name);
				if(cts!=null) t=resolveCtors(cts,argTypes);
			}
			if(t==null&&currentOwner!=null&&currentOwner.templateParams.isEmpty()){
				List<FunctionSymbol> cands=new ArrayList<>();
				for(FunctionSymbol m: currentOwner.methods.values()){
					if(name.equals(m.originalName)) cands.add(m);
				}
				for(FunctionSymbol m: currentOwner.staticMethods.values()){
					if(name.equals(m.originalName)) cands.add(m);
				}
				t=resolveFrom(cands,argTypes);
			}
			return t;
		}
		if(callee.getType()==ASTType.TYPE_INFO){
			TypeInfo ti=(TypeInfo)callee;
			if(ti.name==null) return null;
			FunctionSymbol tpl=findTemplateFunction(ti.name.value);
			if(tpl==null||explicit==null) return null;
			return new Target(tpl,subst(tpl,explicit));
		}
		if(callee.getType()==ASTType.MEMBER_ACCESS){
			MemberAccessExpr ma=(MemberAccessExpr)callee;
			if(ma.object==null||ma.member==null||ma.member.value==null) return null;
			String ownerType=NiuUuSemanticAnalyzerS2.inferExprType(dict,ma.object);
			if(ownerType==null&&ma.object.getType()==ASTType.TYPE_INFO){
				// `TBox<long>.staticMethod(...)`：object 是 TYPE_INFO，infer 给 null
				ownerType=yzrilyzr.mala.CodeUtil.typeNameOf(dict,(TypeInfo)ma.object);
			}
			if(ownerType==null&&ma.object.getType()==ASTType.IDENTIFIER){
				// `Type.method` 的 object 是一个类型名，infer 可能给 null
				ownerType=((Identifier)ma.object).value;
			}
			if(ownerType==null) return null;
			TypeSymbol ts=symbolTable.getType(ownerType);
			if(ts==null&&ma.object.getType()==ASTType.IDENTIFIER){
				ts=symbolTable.getType(((Identifier)ma.object).value);
			}
			if(ts==null){
				// 模板类实例（TBox<int64>）没按 normalize 名注册到 symbolTable → ts 为 null，
				// 但 S2 已把 member 绑到具体方法符号。直接用它，并从 ownerType 解析 class
				// 模板实参构造 subst（T→int64），让 pack 把 `Array<T>` 具体化成 `Array<int64>`。
				// 否则这类 vararg 调用漏过 AST 降级，落到 IR genVarArgArray 手工装配 → 泄漏。
				if(ma.member.resolvedSymbol instanceof FunctionSymbol){
					FunctionSymbol fm=(FunctionSymbol)ma.member.resolvedSymbol;
					if(fm.varArgIndex()>=0) return new Target(fm,classTemplateSubst(ownerType));
				}
				return null;
			}
			List<FunctionSymbol> cands=new ArrayList<>();
			for(FunctionSymbol m: ts.methods.values()){
				if(ma.member.value.equals(m.originalName)) cands.add(m);
			}
			for(FunctionSymbol m: ts.staticMethods.values()){
				if(ma.member.value.equals(m.originalName)) cands.add(m);
			}
			return resolveFrom(cands,argTypes);
		}
		return null;
	}
	/**
	 * 从 `TBox<int64>` 解析出 class 模板实参替换 {T→int64}，供模板类实例方法的 vararg 打包用。
	 */
	private Map<String,String> classTemplateSubst(String ownerType){
		Map<String,String> subst=new LinkedHashMap<>();
		if(ownerType==null) return subst;
		int lt=ownerType.indexOf('<');
		if(lt<=0||!ownerType.endsWith(">")) return subst;
		String base=ownerType.substring(0,lt);
		String inner=ownerType.substring(lt+1,ownerType.length()-1);
		TypeSymbol baseTs=symbolTable.getType(base);
		java.util.Collection<String> tp=baseTs!=null?baseTs.templateParams:null;
		if(tp==null||tp.isEmpty()) return subst;
		List<String> tplNames=new ArrayList<>(tp);   // Set 无稳定下标 → 按声明顺序（LinkedHashSet）
		List<String> actual=splitTopLevelArgs(inner);
		for(int i=0;i<tplNames.size()&&i<actual.size();i++) subst.put(tplNames.get(i),actual.get(i));
		return subst;
	}
	private Target resolveCtors(TypeSymbol ts,List<String> argTypes){
		List<FunctionSymbol> cands=new ArrayList<>();
		for(FunctionSymbol m: ts.methods.values()){
			if("<init>".equals(m.originalName)) cands.add(m);
		}
		return resolveFrom(cands,argTypes);
	}
	/**
	 * 具体重载优先；没有具体命中才尝试模板推导。
	 */
	private Target resolveFrom(List<FunctionSymbol> cands,List<String> argTypes){
		if(cands==null||cands.isEmpty()) return null;
		FunctionSymbol best=null;
		int bestScore=Integer.MIN_VALUE;
		for(FunctionSymbol f: cands){
			if(!f.templateParams.isEmpty()) continue;
			if(!f.matches(argTypes,symbolTable)) continue;
			int s=f.matchScore(argTypes,symbolTable);
			if(s>bestScore){
				bestScore=s;
				best=f;
			}
		}
		if(best!=null) return new Target(best,null);
		for(FunctionSymbol f: cands){
			if(f.templateParams.isEmpty()) continue;
			List<String> targs=deduce(f,argTypes);
			if(targs==null) continue;
			Map<String,String> subst=subst(f,targs);
			if(matchesSubst(f,subst,argTypes)) return new Target(f,subst);
		}
		return null;
	}
	private boolean matchesSubst(FunctionSymbol f,Map<String,String> subst,List<String> argTypes){
		int va=f.varArgIndex();
		int required=0;
		for(int i=0;i<f.params.size();i++){
			if(i==va) continue;
			if(!f.params.get(i).hasDefault) required++;
		}
		if(argTypes.size()<required) return false;
		if(va<0&&argTypes.size()>f.params.size()) return false;
		for(int i=0;i<argTypes.size();i++){
			String pt=i<f.params.size()?f.params.get(i).typeName:null;
			pt=SemanticUtil.substituteType(pt,subst);
			if(va>=0&&i>=va){
				String arrType=SemanticUtil.substituteType(f.params.get(va).typeName,subst);
				boolean wholeArray=i==va&&argTypes.size()==f.params.size()
								   &&FunctionSymbol.isAssignable(dict,argTypes.get(i),arrType,symbolTable);
				pt=wholeArray?arrType:FunctionSymbol.varArgElementType(arrType,symbolTable);
			}
			if(pt==null) return false;
			if(!FunctionSymbol.isAssignable(dict,argTypes.get(i),pt,symbolTable)) return false;
		}
		return true;
	}
	/**
	 * 把 args[va..] 替换成一个 ArrayLiteral（元素类型固定）。
	 */
	private void pack(List<ASTNode> args,FunctionSymbol f,Map<String,String> subst,ASTNode owner){
		if(args==null) return;
		int va=f.varArgIndex();
		if(va<0||va>args.size()) return;
		List<String> ats=argTypesOf(args);
		String arr=SemanticUtil.substituteType(f.params.get(va).typeName,subst);
		if(args.size()==f.params.size()&&va<ats.size()
		   &&FunctionSymbol.isAssignable(dict,ats.get(va),arr,symbolTable)){
			return;   // 整数组转发
		}
		String elem=FunctionSymbol.varArgElementType(arr,symbolTable);
		if(elem==null) return;
		List<ASTNode> tail=va<args.size()?new ArrayList<>(args.subList(va,args.size())):new ArrayList<>();
		int len=tail.size();
		// 运行期字面量统一「动态装配」：var __tmp_<fn>_vararg: Array<elem> = new Array<elem>(len);
		// 然后 __tmp[i] = tail[i]。这样 Array 走自己的构造函数（内部 newraw 数据缓冲 +
		// 正确设置 internalRawArray/length/canDelete），IR 不再手工装配对象布局。
		String tmpName="__tmp_"+safeName(f.originalName!=null?f.originalName
												 :f.name)+"_vararg_"+(varArgTmpSeq++);
		String arrayName=symbolTable.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME);
		TypeInfo elemType=new TypeInfo();
		elemType.name=new Identifier(elem);
		TypeInfo arrayType=new TypeInfo();
		arrayType.name=new Identifier(arrayName);
		arrayType.templateTypeName=new ArrayList<>();
		arrayType.templateTypeName.add(elemType);
		// var __tmp: Array<elem> = new Array<elem>(len);
		ValueDeclarator decl=new ValueDeclarator();
		decl.name=new Identifier(tmpName);
		decl.type=arrayType;
		NewExpr arrayNew=new NewExpr();
		arrayNew.type=arrayType;
		arrayNew.isRaw=false;
		ArgumentList newArgs=new ArgumentList();
		newArgs.args=new ArrayList<>();
		newArgs.args.add(new NumberLiteral(String.valueOf(len)));
		arrayNew.args=newArgs;
		decl.initializer=arrayNew;
		ValueDeclStatement declStmt=new ValueDeclStatement();
		declStmt.values=new ArrayList<>();
		declStmt.values.add(decl);
		if(owner!=null) declStmt.setSourceIndex(owner.srcToken);
		pendingPrelude.add(declStmt);
		// __tmp[i] = tail[i];
		// sub.array 带 resolvedType：S3.2 operator lowering 的 typeOf 靠它把下标
		// 降级成 operator[] 调用（本 pass 在 S1/S2 之后，符号不会自动回填）。
		for(int i=0;i<len;i++){
			SubscriptExpr sub=new SubscriptExpr();
			Identifier arrRef=new Identifier(tmpName);
			arrRef.resolvedType=arrayType;
			sub.array=arrRef;
			sub.index=new NumberLiteral(String.valueOf(i));
			BinaryExpr assign=new BinaryExpr(sub,"=",tail.get(i));
			if(owner!=null) assign.setSourceIndex(owner.srcToken);
			pendingPrelude.add(assign);
		}
		// 实参替换成临时变量标识符（也带 resolvedType，供后续类型推断）
		Identifier argRef=new Identifier(tmpName);
		argRef.resolvedType=arrayType;
		List<ASTNode> fixed=new ArrayList<>(args.subList(0,va));
		fixed.add(argRef);
		args.clear();
		args.addAll(fixed);
		for(ASTNode a: args) if(a!=null) a.setParent(owner);
		for(ASTNode p: pendingPrelude) p.setParent(owner);
		rewritten++;
	}
	/**
	 * 检测「数组字面量装配 NewExpr」——EarlyLowering 的 lowerArrayLiteral 产物
	 * {@code new Array<T>(ArrayLiteral, len, true)}——降级成：
	 * <pre>
	 *   var __tmp: Array&lt;T&gt; = null;
	 *   __tmp = new Array&lt;T&gt;(len);
	 *   __tmp[0] = e0; ...
	 * </pre>
	 * 返回替代该 NewExpr 的临时变量 Identifier（非该模式返回 null）。
	 * 显式 {@code = null} 初始化避免局部变量未初始化时 release 垃圾指针（double free）。
	 */
	private ASTNode tryLowerArrayAssemble(ASTNode a){
		if(!(a instanceof NewExpr ne)) return null;
		if(ne.args==null||ne.args.args==null||ne.args.args.size()<2) return null;
		ASTNode first=ne.args.args.get(0);
		if(!(first instanceof ArrayLiteral)) return null;   // 必须带 ArrayLiteral 数据缓冲参数
		ArrayLiteral lit=(ArrayLiteral)first;
		TypeInfo arrayType=ne.type;
		if(arrayType==null||arrayType.name==null||arrayType.name.value==null) return null;
		List<ASTNode> elems=lit.array!=null?new ArrayList<>(lit.array):new ArrayList<>();
		int len=elems.size();
		String tmpName="__tmp_arr_"+safeName(arrayType.name.value)+"_"+(varArgTmpSeq++);
		// var __tmp: Array<T> = null;
		ValueDeclarator decl=new ValueDeclarator();
		decl.name=new Identifier(tmpName);
		decl.type=arrayType;
		decl.initializer=new NullValue();
		ValueDeclStatement ds=new ValueDeclStatement();
		ds.values=new ArrayList<>();
		ds.values.add(decl);
		pendingPrelude.add(ds);
		// __tmp = new Array<T>(len);
		Identifier arrRef0=new Identifier(tmpName);
		arrRef0.resolvedType=arrayType;
		NewExpr fresh=new NewExpr();
		fresh.type=arrayType;
		fresh.isRaw=false;
		ArgumentList na=new ArgumentList();
		na.args=new ArrayList<>();
		na.args.add(new NumberLiteral(String.valueOf(len)));
		fresh.args=na;
		pendingPrelude.add(new BinaryExpr(arrRef0,"=",fresh));
		// __tmp[i] = elems[i];
		for(int i=0;i<len;i++){
			SubscriptExpr sub=new SubscriptExpr();
			Identifier arrRef=new Identifier(tmpName);
			arrRef.resolvedType=arrayType;
			sub.array=arrRef;
			sub.index=new NumberLiteral(String.valueOf(i));
			pendingPrelude.add(new BinaryExpr(sub,"=",elems.get(i)));
		}
		Identifier ref=new Identifier(tmpName);
		ref.resolvedType=arrayType;
		rewritten++;
		return ref;
	}
	/**
	 * 对常见容器节点的子节点做「数组装配 NewExpr」降级 + 替换。
	 */
	private void lowerArrayAssembleChildren(ASTNode n){
		if(n instanceof ArgumentList al&&al.args!=null){
			for(int i=0;i<al.args.size();i++){
				ASTNode r=tryLowerArrayAssemble(al.args.get(i));
				if(r!=null) al.args.set(i,r);
			}
		}
		else if(n instanceof ValueDeclStatement vds&&vds.values!=null){
			for(ValueDeclarator d: vds.values){
				ASTNode r=tryLowerArrayAssemble(d.initializer);
				if(r!=null) d.initializer=r;
			}
		}
		else if(n instanceof BinaryExpr be){
			ASTNode r=tryLowerArrayAssemble(be.right);
			if(r!=null) be.right=r;
			r=tryLowerArrayAssemble(be.left);
			if(r!=null) be.left=r;
		}
	}
	private List<String> argTypesOf(List<ASTNode> args){
		List<String> out=new ArrayList<>();
		for(ASTNode a: args) out.add(NiuUuSemanticAnalyzerS2.inferExprType(dict,a));
		return out;
	}
	/**
	 * C-55 调用实参补查：目标形参是浮点时，实参里不允许出现**整数除法**
	 * （`f(5/2)` 在 f 收 double 时必须编译错误，不能静默按 int 折成 2）。
	 * 只在目标解析成功时检查（解析不到留给 IR/其他检查）。
	 */
	private void validateFloatArgs(List<ASTNode> args,FunctionSymbol f,Map<String,String> subst,
								   ASTNode site){
		if(args==null||f==null) return;
		int va=f.varArgIndex();
		for(int i=0;i<args.size();i++){
			String pt;
			if(va>=0&&i>=va){
				String arr=SemanticUtil.substituteType(f.params.get(va).typeName,subst);
				pt=FunctionSymbol.varArgElementType(arr,symbolTable);
			}
			else{
				pt=i<f.params.size()?SemanticUtil.substituteType(f.params.get(i).typeName,subst):null;
			}
			if(pt==null||!isFloatType(pt)) continue;
			if(containsIntDivision(args.get(i))){
				SemanticUtil.error("调用 "+f.originalName+" 的第 "+(i+1)
								   +" 个实参对应浮点形参 "+pt+"，不能写整数除法（C-55）；"
								   +"请显式 cast 成浮点或改用浮点字面量",site);
			}
		}
	}
	/**
	 * 表达式里是否有"整数 / 整数"的除法（递归左右子树）。
	 * 显式 cast 到浮点的子树不查（用户已经明确要求浮点除法）。
	 */
	private boolean containsIntDivision(ASTNode e){
		if(e==null) return false;
		if(e instanceof StaticCast sc&&sc.type!=null&&sc.type.name!=null
		   &&isFloatType(sc.type.name.value)) return false;
		if(e instanceof BinaryExpr be&&"/".equals(be.op)){
			String l=NiuUuSemanticAnalyzerS2.inferExprType(dict,be.left);
			String r=NiuUuSemanticAnalyzerS2.inferExprType(dict,be.right);
			if(isIntType(l)&&isIntType(r)) return true;
		}
		for(ASTNode c: e.getChildren()){
			if(containsIntDivision(c)) return true;
		}
		return false;
	}
	private FunctionSymbol findTemplateFunction(String name){
		for(FunctionSymbol f: symbolTable.findFunctionsByOriginalName(name)){
			if(!f.templateParams.isEmpty()) return f;
		}
		return null;
	}
	private List<String> templateArgsOf(FunctionCall fc){
		if(!fc.templateTypeName.isEmpty()){
			List<String> out=new ArrayList<>();
			for(TypeInfo ti: fc.templateTypeName) out.add(CodeUtil.typeNameOf(dict,ti));
			return out;
		}
		if(fc.callee!=null&&fc.callee.getType()==ASTType.TYPE_INFO){
			TypeInfo ti=(TypeInfo)fc.callee;
			if(!ti.templateTypeName.isEmpty()){
				List<String> out=new ArrayList<>();
				for(TypeInfo a: ti.templateTypeName) out.add(CodeUtil.typeNameOf(dict,a));
				return out;
			}
		}
		return null;
	}
	/**
	 * 模板实参推导（与 IR 的 deduceTemplateArgs 同口径：T / Array<T>）。
	 */
	private List<String> deduce(FunctionSymbol tpl,List<String> callTypes){
		List<String> params=new ArrayList<>(tpl.templateParams);
		if(params.isEmpty()) return null;
		Map<String,String> subst=new LinkedHashMap<>();
		int va=tpl.varArgIndex();
		for(int i=0;i<tpl.params.size()&&i<callTypes.size();i++){
			String pt=tpl.params.get(i).typeName;
			// vararg 形参 `T...` 的类型名是数组/带 ... 后缀，直接用它推导不出 T；
			// 必须取元素类型。否则模板 vararg 调用漏过 AST 降级，落到 IR genVarArgArray
			// 手工装配（内部数据缓冲无释放 → 泄漏）。
			if(i==va) pt=FunctionSymbol.varArgElementType(pt,symbolTable);
			String at=callTypes.get(i);
			if(pt==null||at==null||"null".equals(at)) continue;
			String arrayPrefix=dict.req(StdTranslateDict.K_ARRAY_NAME)+"<";
			for(String p: params){
				if(subst.containsKey(p)) continue;
				if(pt.equals(p)) subst.put(p,at);
				else if(pt.startsWith(arrayPrefix)&&pt.endsWith(">")
						&&pt.substring(arrayPrefix.length(),pt.length()-1).equals(p)
						&&at.startsWith(arrayPrefix)&&at.endsWith(">")){
					subst.put(p,at.substring(arrayPrefix.length(),at.length()-1));
				}
			}
		}
		if(subst.size()!=params.size()) return null;
		List<String> out=new ArrayList<>();
		for(String p: params) out.add(subst.get(p));
		return out;
	}
	private static final class Target{
		final FunctionSymbol fn;
		final Map<String,String> subst;
		Target(FunctionSymbol fn,Map<String,String> subst){
			this.fn=fn;
			this.subst=subst!=null?subst:java.util.Collections.emptyMap();
		}
	}
}
