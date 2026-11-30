package yzrilyzr.niuuu.symbol;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.project.StdTranslateDict;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static yzrilyzr.mala.CodeUtil.isPrimitiveType;
import static yzrilyzr.mala.CodeUtil.isPrimitiveWidening;
import static yzrilyzr.mala.CodeUtil.isSameWidthSignedEquiv;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;

// ============================================================
// 函数 / 方法
// ============================================================
public class FunctionSymbol extends Symbol{
	public final List<ParamSymbol> params=new ArrayList<>();
	// 模板参数（按声明顺序）；非空 = 模板函数/方法（AOT 单态化）
	public final java.util.Set<String> templateParams=new java.util.LinkedHashSet<>();
	/**
	 * 模板参数约束（同 TypeSymbol.templateConstraints）：`fn f<T: A&amp;B|C>`
	 */
	public final java.util.Map<String,java.util.List<java.util.List<String>>>
			templateConstraints=new java.util.LinkedHashMap<>();
	// 单态化实例：模板参数 → 具体类型（供实例代码生成时替换 T）
	public java.util.Map<String,String> templateSubst;
	/**
	 * 是否为**模板单态化实例**（AOT 模板：由某次调用投影出的具体函数）。
	 * <p>
	 * 实例不是源码里的重载，不能参与重载解析：`print(null)` 若命中先前生成的
	 * `print<String>`（null 可赋给任意引用类型）就不会按模板推出 T=Object，
	 * 而是走 `String.valueOf(v: String)` 原样返回 null → `write(null)` 空指针。
	 * 实例由 {@code instantiateTemplateFunction} 按 mangle 复用，不需要靠解析命中。
	 */
	public boolean isTemplateInstance;
	public String originalName;      // 原始源码名（用于错误信息、export）
	public String sourceName;        // 所属源文件（去 .mala 后缀；null=public 全局可见）
	public String returnType="void";
	public String ownerModule;
	public String ownerType;         // 所属类/结构体（顶层函数为 null）
	public boolean isExported;        //是否导出给其他模块
	public boolean isNative;
	public boolean isStatic;
	/**
	 * 内建函数处理阶段标记；NONE=普通函数（见 {@link IntrinsicTag}）。
	 */
	public IntrinsicTag intrinsicTag=IntrinsicTag.NONE;
	/**
	 * 类模板实例方法的方法体是否已在 AST 层具体化（{@code NiuUuASTClassSpecializer}）。
	 * <p>
	 * 具体化后 {@code declaration} 指向"类型已替换、符号已重绑"的深拷贝 AST，
	 * IR 不再需要 {@code currentTemplateSubst} 现场替换。幂等标记，避免重复克隆。
	 */
	public boolean astSpecialized;
	/**
	 * item 10：实例方法的 const 性（规范 struct/class："实例方法可以修改自身（非const），
	 * 也可以不修改自身（const），编译期推断，mutable 的字段不算在 const 内"）。
	 * 由 `NiuUuSemanticAnalyzerS2.inferMethodConstness()` 推断：**不改 this 的方法为 const**。
	 * 只用于以后的 const 校验/诊断，不影响代码生成。
	 */
	public boolean isConstMethod=true;
	/**
	 * #13：用户显式 `const` 修饰的方法（规范「const & mutable」：const 修饰成员方法代表
	 * 该方法承诺不修改本对象状态）。显式 const 方法若方法体修改非 mutable 字段 →
	 * S2 校验报编译错误；推断 const（无显式修饰）不校验。
	 */
	public boolean isExplicitConst=false;
	public int codeOffset=-1;
	transient StdTranslateDict dict;
	public FunctionSymbol(String mangledName){super(mangledName,"function");}
	public FunctionSymbol(String mangledName,ASTNode decl){super(mangledName,"function",decl);}
	/**
	 * 变长形参的**元素类型**（`Array&lt;int&gt;` → `int`）；不是数组形态返回 null。
	 */
	public static String varArgElementType(String arrayTypeName){
		return varArgElementType(arrayTypeName,null);
	}
	/**
	 * 数组元素类型（T[] / 字典 class.array.name<T>）；symtab 用于自定义 std 的数组类名。
	 */
	public static String varArgElementType(String arrayTypeName,NiuUuSymbolTable symtab){
		if(arrayTypeName==null) return null;
		if(arrayTypeName.endsWith("[]")) return arrayTypeName.substring(0,arrayTypeName.length()-2);
		// 字典数组类 SharedArray<E> / Array<E>：取第一个模板实参 E。
		int lt=arrayTypeName.indexOf('<');
		if(lt>0&&arrayTypeName.endsWith(">")){
			String base=arrayTypeName.substring(0,lt);
			String arrayName=symtab!=null&&symtab.stdDict!=null
					?symtab.stdDict.req(yzrilyzr.niuuu.project.StdTranslateDict.K_ARRAY_NAME):null;
			if(base.equals(arrayName))
				return arrayTypeName.substring(lt+1,arrayTypeName.length()-1).trim();
		}
		return null;
	}
	/**
	 * typealias 裸别名（无指针/数组/泛型后缀）递归展开到目标类型名；非别名原样返回。
	 */
	private static String expandAliasName(String t,NiuUuSymbolTable symtab){
		if(t==null||symtab==null) return t;
		String cur=t;
		for(int i=0;i<8;i++){
			if(cur.indexOf('<')>=0||cur.endsWith("*")||cur.endsWith("&")||cur.endsWith("[]")) break;
			TypeSymbol raw=symtab.getTypeRaw(cur);
			if(raw==null||raw.aliasTarget==null||raw.aliasTarget.isEmpty()) break;
			String next=raw.aliasTarget.trim();
			if(next.equals(cur)) break;
			cur=next;
		}
		return cur;
	}
	private static boolean isTypeParamName(String t){
		return t!=null&&t.length()==1&&Character.isUpperCase(t.charAt(0));
	}
	public static boolean isAssignable(StdTranslateDict dict,String from,String to,NiuUuSymbolTable symtab){
		if(from==null||to==null) return false;
		if(from.equals(to)) return true;
		// 别名/指针/数组语法糖归一：byte* ≡ int8*、byte[] ≡ Array<byte> ≡ Array<int8>
		// （否则 `new String(byteArray, UTF8)` 会因匹配失败退化成“按参数个数取第一个构造”，
		//   把 byte[] 当成 byte* 用，运行期读到垃圾。）
		String nf=normalizeFullType(from,symtab), nt=normalizeFullType(to,symtab);
		// typealias 透明展开：`typealias Handle = long` 的实参必须能匹配 long 形参，
		// 否则 `print(h)` 会误选 `print<T>`（T=Handle），进了泛型体再按 Handle 找
		// println 重载失败（输出丢失/崩溃）。只展开裸别名，带 */[]/泛型后缀的保守不动。
		if(symtab!=null){
			nf=expandAliasName(nf,symtab);
			nt=expandAliasName(nt,symtab);
		}
		if(nf.equals(nt)) return true;
		// 引用形参（`T&`，putParam 已限制只支持 struct）：实参 S 传地址绑定（S → S&）
		if(nt.endsWith("&")&&nf.equals(nt.substring(0,nt.length()-1))) return true;
		String fe=arrayElementType(from,symtab), te=arrayElementType(to,symtab);
		if(fe!=null&&fe.equals(te)) return true;
		if(isSameWidthSignedEquiv(nf,nt)) return true;
		if(isPrimitiveWidening(nf,nt)) return true;
		if("int32".equals(nf)&&"Integer".equals(nt)) return true;
		// 函数指针类型（"(...)->..."）可作数值传址：native 入口参数（globalEntry: long）
		// 接收 `&方法`/`&函数`，Thread.spawn 的形参是 long
		if(("long".equals(nt)||"int64".equals(nt))
		   &&from.startsWith("(")&&from.contains("->")) return true;
		// 函数指针统一表示（2026-11-05）：具体闭包 struct（__Closure_*）实参 →
		// 函数指针类型形参。闭包对象就是函数指针的统一表示（值=结构体地址，
		// [v+0]=__fn），ABI 兼容。形参类型可能是 typealias（TestFuncPtrType），
		// 有符号表时透明展开再判断。
		if(isClosureStructName(nf)){
			String ntExp=nt;
			if(!ntExp.startsWith("(")&&symtab!=null){
				TypeSymbol raw=symtab.getTypeRaw(to);
				if(raw!=null&&raw.aliasTarget!=null) ntExp=raw.aliasTarget.replaceAll("\\s","");
			}
			if(ntExp.startsWith("(")&&ntExp.contains(")->")) return true;
		}
		// A1.6：装箱类型可以隐式拆箱成原始类型形参
		String bp=boxedPrimitiveOf(nf);
		if(bp!=null&&isPrimitiveType(nt)) return bp.equals(nt)||isPrimitiveWidening(bp,nt);
		// **值类型不能当 Object 传**：struct / 底层为原始类型的 enum 没有对象头、没有 ClassMeta、
		// 没有 VTable，一旦被 `Object` 形参接住，IR 会把那份值（几个整数）当对象指针去调
		// `toString()` → Fault Trap（`print(枚举字段)` / `print(struct值)` 都踩这个）。
		// 原始类型走上面的装箱路径（int → Integer → Object），值类型没有对应的装箱类 → 拒绝。
		// 底层是引用类型的 enum（`enum Color: String`）不受影响：它的值就是一个引用。
		// 形参是根类型 Object：用字典真实名判断（显式字典上下文 symtab，不用 ThreadLocal）。
		// 旧代号 HardEncoded556 也兼容，避免依赖模块摘要里尚未翻译的名字。
		boolean isRootObj=(symtab!=null&&symtab.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME).equals(nt))
						  ||"HardEncoded556".equals(nt);
		if(isRootObj){
			// C-184：单大写字母不再无条件当模板形参。若符号表里真有一个同名的
			// 值类型（例如 `struct T{}`），T 就是具体类型而不是通配符 —— 让下面
			// 的 isValueTypeName 判定拒绝它，否则 `take(T值)` 会把几个整数当
			// 对象指针传给 Object 形参（运行期 Fault Trap）。
			if(isTypeParamName(nf)&&!isValueTypeName(nf,symtab)) return true;
			return symtab==null||!isValueTypeName(from,symtab);
		}
		// enum 兼容（需要符号表）：S2 把 enum 成员解析成底层值类型（如 Direction.East → int32），
		// 参数是 enum 名时无法从字符串判断归属，这里按符号表放宽：
		// 实参=enum 底层值 → 形参=该 enum；实参=enum → 形参=该 enum 底层值
		if(symtab!=null){
			TypeSymbol te2=symtab.getType(to);
			if(te2!=null&&te2.isEnum&&te2.enumValueType!=null
			   &&nf.equals(normalizeTypeName(te2.enumValueType))) return true;
			TypeSymbol fe2=symtab.getType(from);
			if(fe2!=null&&fe2.isEnum&&fe2.enumValueType!=null
			   &&normalizeTypeName(fe2.enumValueType).equals(nt)) return true;
		}
		// 类/结构体 → 它实现的接口（含祖先接口）：`StdOut implements OutputStream`
		if(symtab!=null){
			TypeSymbol ft=symtab.getType(from);
			if(implementsInterface(ft,to,symtab)) return true;
		}
		return "null".equals(from)&&!isPrimitiveType(nt);
	}
	/**
	 * 该类型名是否是**值语义**（struct，或底层为原始类型的 enum）。
	 * <p>
	 * 值语义的值没有对象头 / ClassMeta / VTable，把几个整数当对象指针用就是 Fault Trap。
	 * 指针（`T*`）、引用（`T&`）、数组（`T[]`）、类实例、接口引用都不算值语义。
	 */
	public static boolean isValueTypeName(String typeName,NiuUuSymbolTable symtab){
		if(typeName==null||symtab==null) return false;
		if(typeName.endsWith("*")||typeName.endsWith("&")||typeName.endsWith("[]")) return false;
		TypeSymbol ts=symtab.getType(typeName);
		if(ts==null) return false;
		if(ts.isStruct) return true;
		return ts.isEnum&&ts.enumValueType!=null
			   &&isPrimitiveType(normalizeTypeName(ts.enumValueType));
	}
	/**
	 * 类型 `t` 是否实现了接口 `iface`（含祖先接口）。用于重载/构造函数签名匹配：
	 * `new PrintStream(new StdOut())` 的 `StdOut implements OutputStream` 必须算兼容，
	 * 以前 isAssignable 只认 Object，类 → 接口一律判不兼容 → 退化到"按参数个数取第一个构造"。
	 */
	private static boolean implementsInterface(TypeSymbol t,String iface,NiuUuSymbolTable symtab){
		if(t==null||iface==null||symtab==null) return false;
		String target=normalizeTypeName(iface);
		java.util.ArrayDeque<TypeSymbol> queue=new java.util.ArrayDeque<>();
		java.util.Set<String> seen=new java.util.HashSet<>();
		queue.add(t);
		while(!queue.isEmpty()){
			TypeSymbol cur=queue.poll();
			if(cur==null) continue;
			for(String name: cur.interfaces){
				if(name==null) continue;
				String norm=normalizeTypeName(name);
				if(!seen.add(norm)) continue;
				if(norm.equals(target)) return true;
				TypeSymbol it=symtab.getType(name);
				if(it!=null) queue.add(it);
			}
		}
		return false;
	}
	/**
	 * 归一化完整类型名：剥掉指针/数组语法糖后分别归一，再拼回
	 */
	private static String normalizeFullType(String t,NiuUuSymbolTable symtab){
		if(t==null) return null;
		if(t.endsWith("*")) return normalizeFullType(t.substring(0,t.length()-1),symtab)+"*";
		if(t.endsWith("[]")) return normalizeFullType(t.substring(0,t.length()-2),symtab)+"[]";
		// 泛型类型（ArrayName<elem> / SharedArray<byte>）：递归归一化每个模板实参，
		// 否则 SharedArray<byte> ≡ SharedArray<int8> 因元素名不同而误判不兼容。
		int lt=t.indexOf('<');
		if(lt>0&&t.endsWith(">")){
			String base=normalizeTypeName(t.substring(0,lt));
			String inner=t.substring(lt+1,t.length()-1);
			StringBuilder sb=new StringBuilder(base).append('<');
			int depth=0, start=0;
			for(int i=0;i<inner.length();i++){
				char c=inner.charAt(i);
				if(c=='<'||c=='(') depth++;
				else if(c=='>'||c==')') depth--;
				else if(c==','&&depth==0){
					if(sb.length()>base.length()+1) sb.append(',');
					sb.append(normalizeFullType(inner.substring(start,i).trim(),symtab));
					start=i+1;
				}
			}
			if(sb.length()>base.length()+1) sb.append(',');
			sb.append(normalizeFullType(inner.substring(start).trim(),symtab));
			return sb.append('>').toString();
		}
		return normalizeTypeName(t);
	}
	/**
	 * 数组形态（`T[]` 或 `Array<T>`）的元素类型；非数组返回 null
	 */
	private static String arrayElementType(String t,NiuUuSymbolTable symtab){
		if(t==null) return null;
		if(t.endsWith("[]")) return normalizeTypeName(t.substring(0,t.length()-2));
		return null;
	}
	/**
	 * A1.6：装箱类型 → 拆箱后的原始类型（归一化名）；不是装箱类型返回 null。
	 * 与 `NiuUuIRGenerator.unboxedTypeOf` 保持一致（malabehavior 装箱表）。
	 */
	private static String boxedPrimitiveOf(String normalized){
		if(normalized==null) return null;
		return switch(normalized){
			case "Byte" -> "int8";
			case "Short" -> "int16";
			case "Character" -> "int16";
			case "Integer" -> "int32";
			case "Long" -> "int64";
			case "Float" -> "float32";
			case "Double" -> "float64";
			case "Boolean" -> "bool";
			default -> null;
		};
	}
	public static boolean isClosureStructName(String t){
		return t!=null&&t.startsWith("__Closure_")&&!t.startsWith("__Closure_make_");
	}
	/**
	 * `from` 类型的值能否赋给 `to` 类型的槽/形参（**不加显式 cast**）。
	 * <p>
	 * 语义与重载匹配共用一套（拓宽 / 装箱拆箱 / 类→接口 / enum↔底层值 / 数组元素 /
	 * 同宽有符号等价 / 闭包→函数指针）。S2 的「声明类型 vs 初始化器类型」校验
	 * （{@code validateVariableInitializers}）也用这个，避免两处口径漂移。
	 * 窄化（int64→int32）一律返回 false —— 窄化只能靠显式 cast 或字面量常量。
	 */
	/**
	 * 数值拓宽的"距离"（层内更近者优先，如 int32→int64 优于 int32→float64）
	 */
	private static int wideningDistance(String from,String to){
		int r=primitiveRank(from), t=primitiveRank(to);
		return (r>=0&&t>r)?(t-r):0;
	}
	private static int primitiveRank(String n){
		return switch(n==null?"":n){
			case "int8" -> 1;
			case "int16" -> 2;
			case "int32" -> 3;
			case "int64" -> 4;
			case "float32" -> 5;
			case "float64" -> 6;
			default -> -1;
		};
	}
	/**
	 * 是否 AST 阶段求值并替换掉调用节点
	 */
	public boolean isAstEvalIntrinsic(){return intrinsicTag==IntrinsicTag.AST_EVAL;}
	/**
	 * 是否 IR 阶段直接发射 VM 指令（普通 FUNC_CALL → 原生指令）
	 */
	public boolean isIrEmitIntrinsic(){return intrinsicTag==IntrinsicTag.IR_EMIT;}
	public void addParam(String name,String typeName,boolean hasDefault){
		params.add(new ParamSymbol(name,typeName,hasDefault));
	}
	public void addParam(String name,String typeName,boolean hasDefault,ASTNode decl){
		ParamSymbol p=new ParamSymbol(name,typeName,hasDefault);
		p.declaration=decl;
		params.add(p);
	}
	public List<String> argTypes(){
		List<String> list=new ArrayList<>(params.size());
		for(ParamSymbol p: params) list.add(p.typeName);
		return list;
	}
	public boolean matches(List<String> callTypes){
		return matches(callTypes,null);
	}
	/**
	 * 变长形参的下标（`fn f(v: int...)`）；没有返回 -1。
	 */
	public int varArgIndex(){
		for(int i=0;i<params.size();i++) if(params.get(i).isVarArg) return i;
		return -1;
	}
	/**
	 * 第 i 个实参对应的**形参类型**：变长位置按元素类型判，整数组转发时按数组类型判。
	 * <p>
	 * 变长形参存储的类型名是 `Array&lt;elem&gt;`（函数体内 `v` 就是 Array，见
	 * {@code CodeUtil.declTypeName}），但调用点写 `f(1,2,3)` 时每位实参要按 **elem** 判；
	 * 写 `f(arr)`（arr 是 `Array&lt;int&gt;` / `int[]`）时是整数组转发，按数组类型判。
	 */
	private String effectiveParamType(int i,List<String> callTypes,int va,NiuUuSymbolTable symtab){
		if(i<params.size()&&(va<0||i<va)) return params.get(i).typeName;
		if(va<0) return null;                    // 实参比形参多，且没有变长形参
		String arr=params.get(va).typeName;
		if(i==va&&callTypes.size()==params.size()&&isAssignable(symtab.stdDict,callTypes.get(i),arr,symtab)){
			return arr;                          // 整数组转发（Java 口径）
		}
		String elem=varArgElementType(arr,symtab);
		return elem!=null?elem:arr;
	}
	public boolean matches(List<String> callTypes,NiuUuSymbolTable symtab){
		int va=varArgIndex();
		int required=0;
		for(int i=0;i<params.size();i++){
			if(i==va) continue;                  // 变长形参不要求实参（f() → 空数组）
			if(!params.get(i).hasDefault) required++;
		}
		if(callTypes.size()<required) return false;
		if(va<0&&callTypes.size()>params.size()) return false;
		for(int i=0;i<callTypes.size();i++){
			String at=callTypes.get(i);
			String pt=effectiveParamType(i,callTypes,va,symtab);
			if(pt==null) return false;
			// ★ null 字面量**不匹配模板形参**（`fn f<T>(v: T)` 的 T）：
			//   T 只能由有类型的实参推导，用 null 推出来的 T 是"null 类型"这种伪类型
			//   （`print(null)` 曾因此生成 print<null>，进而在 String.valueOf/valueOf(String)
			//   里把 null 当 String 用 → write(null) 空指针）。要接受 null 请显式声明
			//   `fn f(null)`（parser 形态 2 / S2 B.7 支持）或用 cast 给出类型。
			if("null".equals(at)&&templateParams.contains(pt)) return false;
			if(!isAssignable(symtab.stdDict,at,pt,symtab)) return false;
		}
		return true;
	}
	/**
	 * 重载解析打分（用户裁定的"重载解析金字塔"，2026-11-10）：
	 * <pre>
	 *   第 1 级 精确匹配    6000+  ：类型完全相同 / 语法糖归一（byte[]≡Array<int8>）/ T&amp; 借用绑定
	 *   第 2 级 数值拓宽    5000+  ：int8→int16→int32→int64→float32→float64（越近得分越高）
	 *   第 3 级 引用子类型  4000+  ：类→其接口 &gt; 任意引用→Object；null→引用；闭包→函数指针
	 *   第 4 级 装箱/拆箱   3000+
	 *   第 5 级 泛型推导    ——     ：**不参与打分**。具体重载永远碾压泛型：
	 *                              {@link #matches} 对模板形参只认"实参同类型且非 null"，
	 *                              真正的泛型调用由 IR 的 AOT 单态化路径兜底。
	 * </pre>
	 * 层与层之间用 1000 分差隔开（层内再比精细度），保证"上层任意一条 &gt; 下层最优一条"。
	 * 同级并列由调用方做"更具体者优先"判定，判不出来就必须报歧义（不许静默取第一个）。
	 */
	public int matchScore(List<String> callTypes){
		return matchScore(callTypes,null);
	}
	public int matchScore(List<String> callTypes,NiuUuSymbolTable symtab){
		int va=varArgIndex();
		// 变长参数是第 6 级：只要尾部实参需要**打包**，整体就落到 1000+ 这一档，
		// 永远低于精确(6000+)/拓宽(5000+)/子类型(4000+)/装箱(3000+)。
		// 档内用 `每位匹配级别` 求和（再压缩到 900 以内）保留"哪个变长重载更贴合"的信息。
		boolean packed=false;
		if(va>=0&&callTypes.size()>va){
			if(callTypes.size()>params.size()) packed=true;
			else{
				String arr=params.get(va).typeName;
				if(!isAssignable(symtab.stdDict,callTypes.get(va),arr,symtab)) packed=true;
			}
		}
		int score=0;
		for(int i=0;i<callTypes.size();i++){
			score+=paramScore(callTypes.get(i),effectiveParamType(i,callTypes,va,symtab),symtab);
		}
		if(packed) return 1000+Math.min(score/1000,900);
		return score;
	}
	/**
	 * 单个性参的匹配级别分（第 1~4 级；认不出来给 1 分，第 5 级泛型不在这里打分）
	 */
	private int paramScore(String from,String to,NiuUuSymbolTable symtab){
		if(from==null||to==null) return 1;
		String nf=normalizeFullType(from,symtab), nt=normalizeFullType(to,symtab);
		if(from.equals(to)) return 6000;
		if(nf.equals(nt)) return 5900;
		// 引用形参（`T&`）：实参 S 传地址绑定，属精确匹配
		if(nt.endsWith("&")&&nf.equals(nt.substring(0,nt.length()-1))) return 5900;
		String fe=arrayElementType(from,symtab), te=arrayElementType(to,symtab);
		if(fe!=null&&fe.equals(te)) return 5800;
		// —— enum 与它的底层值类型是**同一份表示**（enum 成员在 S2 就解析成底层值）——
		// 必须给到"几乎精确"这一级：否则 `sb.append(枚举值)` 在这里只拿 1 分，
		// 输给第 3 级的 `append(Object)`（4000）→ IR 把 int 当对象指针调 toString → Fault Trap。
		if(symtab!=null){
			TypeSymbol te3=symtab.getType(to);
			if(te3!=null&&te3.isEnum&&te3.enumValueType!=null
			   &&nf.equals(normalizeTypeName(te3.enumValueType))) return 5900;
			TypeSymbol fe3=symtab.getType(from);
			if(fe3!=null&&fe3.isEnum&&fe3.enumValueType!=null
			   &&normalizeTypeName(fe3.enumValueType).equals(nt)) return 5900;
		}
		// —— 第 2 级：数值（同宽有符号等价比"更宽的"更接近精确）——
		if(isSameWidthSignedEquiv(nf,nt)) return 5200;
		if(isPrimitiveWidening(nf,nt)) return 5100-wideningDistance(nf,nt);
		// —— 第 3 级：引用子类型 ——
		if("null".equals(nf)&&!isPrimitiveType(nt)){
			// null 没有自己的"最具体"父类型：Object 最远，其它引用类型优先（具体优先）
			return (symtab!=null?symtab.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME):"Object").equals(nt)?3900:4200;
		}
		// 基础类型 → Object 不是"子类型"，得**先装箱**再向上转：按第 4 级算（且低于
		// 精确装箱到 Integer/Long 等），否则 `f(int 实参)` 会在 `f(Integer)` 与
		// `f(Object)` 之间错选 Object（Java 同口径：装箱阶段比"更具体"）。
		if((symtab!=null?symtab.stdName(yzrilyzr.niuuu.project.StdTranslateDict.K_OBJECT_NAME):"Object").equals(nt))
			return isTypeParamName(nf)?4050:(isPrimitiveType(nf)?3300:4000);
		if(isClosureStructName(nf)&&(nt.startsWith("(")||nt.contains(")->"))) return 4300;
		if(symtab!=null&&implementsInterface(symtab.getType(from),nt,symtab)) return 4400;
		// —— 第 4 级：装箱/拆箱（拆箱优于装箱，精确优于拓宽）——
		if(boxedPrimitiveOf(nf)!=null&&isPrimitiveType(nt)
		   &&boxedPrimitiveOf(nf).equals(nt)) return 3400;
		if(isPrimitiveType(nf)&&nf.equals(boxedPrimitiveOf(nt))) return 3300;
		if(boxedPrimitiveOf(nf)!=null&&isPrimitiveType(nt)
		   &&isPrimitiveWidening(boxedPrimitiveOf(nf),nt)) return 3200;
		if(isPrimitiveType(nf)&&boxedPrimitiveOf(nt)!=null
		   &&isPrimitiveWidening(nf,boxedPrimitiveOf(nt))) return 3100;
		return 1;
	}
	/**
	 * 同级候选的"更具体者优先"判定（金字塔的歧义处理）：
	 * 每个形参 `a[i]` 都能传给 `b[i]`（a 不比 b 宽），且至少一个严格更窄 → a 更具体。
	 * 两边互不兼容（如 `f(Animal)` vs `f(Pet)` 传 Dog）→ 返回 false（调用方报歧义）。
	 */
	public boolean isMoreSpecificThan(FunctionSymbol o,NiuUuSymbolTable symtab){
		if(o==null||params.size()!=o.params.size()) return false;
		boolean strictly=false;
		for(int i=0;i<params.size();i++){
			String a=params.get(i).typeName, b=o.params.get(i).typeName;
			// 两边都是变长形参：比**元素类型**（`f(int...)` 比 `f(long...)` 更具体），
			// 形参槽本身是 `Array<int>` vs `Array<long>`，直接比会判成互不兼容。
			if(params.get(i).isVarArg&&o.params.get(i).isVarArg){
				String ea=varArgElementType(a,symtab), eb=varArgElementType(b,symtab);
				if(ea!=null&&eb!=null){
					a=ea;
					b=eb;
				}
			}
			if(a==null||b==null||a.equals(b)) continue;
			if(!isAssignable(symtab.stdDict,a,b,symtab)) return false;   // a 传不进 b → 不比它更具体
			strictly=true;
		}
		return strictly;
	}
	/**
	 * 形参表完全相同（跨模块重复注册的同签名副本，不算歧义）
	 */
	public boolean sameSignatureAs(FunctionSymbol o){
		if(o==null||params.size()!=o.params.size()) return false;
		for(int i=0;i<params.size();i++){
			String a=params.get(i).typeName, b=o.params.get(i).typeName;
			if(!Objects.equals(a,b)) return false;
		}
		return true;
	}
}
