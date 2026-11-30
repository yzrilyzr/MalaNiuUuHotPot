package yzrilyzr.niuuu.parser;
import yzrilyzr.ast.TokenPattern;

public class NiuUuASTPattern{
	static final String TEMPLATE="\\< ![.*] \\>";
	static final String OPNAME="( operator ![Symbol]+ | ![ID] ("+TEMPLATE+")? )";
	static final String PARAMS="\\( ![.*] \\)";
	static final String BODY="( \\{ ![.*] \\} | ; )";
	static final String E="( \\( ![.*] \\) | \\[ ![.*] \\] | ![^,;] )+";  // 表达式
	// 类型名：`&` 是**类型本身**的后缀（引用类型 `T&`），与 `*` / `[]` 同级，
	// 因此并进 T 而不是按声明位置（变量 / 返回类型）分别处理。
	static final String T="![ID] ( "+TEMPLATE+" | \\* | & | \\[ ![.*] \\] )*";
	static final String D="![ID] ( : "+T+" )? ( = "+E+" )?";        // 单个声明器
	static final String Ds=D+" ( , "+D+" )*";                        // 逗号分隔列表
	static final String DE="( = "+E+" )?";   // 可选默认值
	// 继承子句里的单个基类型：允许模板实参（`Map<K, V>` / `Iterator<E>`）。
	// 解析函数本来就用 parseTypeInfo（能吃掉 <...>），只有 TokenPattern 这道门没放行，
	// 导致 `interface ListIterator<E>: Iterator<E> {}` 匹配不上 classDecl/interfaceDecl
	// → 落到 parseStatement → 整个文件被静默丢弃（本轮 26）。
	static final String BASE="![ID] ("+TEMPLATE+")?";
	static final String BASES="(: "+BASE+" (, "+BASE+")*)?";
	public final TokenPattern classDecl=new TokenPattern(
			"public? class ![ID] ("+TEMPLATE+")? "+BASES+" \\{ ![.*] \\}");
	public final TokenPattern structDecl=new TokenPattern(
			"public? struct ![ID] ("+TEMPLATE+")? \\{ ![.*] \\}");
	public final TokenPattern enumDecl=new TokenPattern(
			"public? enum ![ID] (: "+T+" )? \\{ ![.*] \\}");
	public final TokenPattern interfaceDecl=new TokenPattern(
			"public? interface ![ID] ("+TEMPLATE+")? "+BASES+" \\{ ![.*] \\}");
	public final TokenPattern typeAliasDecl=new TokenPattern(
			"public? typealias ![ID] ("+TEMPLATE+")? =");
	// native 声明（无函数体）
	public final TokenPattern nativeFuncDecl=new TokenPattern(
			"@[public,private,protected,static,override,async,const]* "+"native "+"( "+T+" )? "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? ;");
	// virtual 声明（无函数体版）：`override virtual fn f();` 表示在子接口里重新抽象化
	// 父接口的默认实现（`interface DuplexStream: InputStream, OutputStream{ override virtual fn close(); }`）
	public final TokenPattern virtualFuncDecl=new TokenPattern(
			"@[public,private,const,override]* "+"virtual "+"( "+T+" )? "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? ;");
	// 带池名的 async：`async("Pool") fn f(){}`（parseFuncDeclaration 已支持池名）
	public final TokenPattern funcDeclAsyncPool=new TokenPattern(
			"async \\( ![ID] \\) @[fn,function] "+"( "+T+" )? "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? "+"\\{ ![.*] \\}");
	public final TokenPattern funcDeclAsyncPoolMod=new TokenPattern(
			"@[public,private,protected,static,virtual,override,const,volatile]* "+"async \\( ![ID] \\) "+"@[fn,function] "+"( "+T+" )? "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? "+"\\{ ![.*] \\}");
	// 带 fn / function 的普通函数定义（#13：const 修饰成员方法 = 承诺不修改本对象状态）
	public final TokenPattern funcDeclWithFn=new TokenPattern(
			"@[public,private,protected,static,virtual,override,async,const,volatile]* "+"@[fn,function] "+"( "+T+" )? "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? "+"\\{ ![.*] \\}");
	// 类 C 风格（无 fn，有前置类型）—— 必须有函数体
	public final TokenPattern funcDeclCStyle=new TokenPattern(
			"@[public,private,protected,static,virtual,override,async,const,volatile]* "+"( "+T+" ) "+OPNAME+" "+PARAMS+" "+"( : "+T+" )? "+"\\{ ![.*] \\}");
	//前置类型探测
	public final TokenPattern funcPreRetunType=new TokenPattern(
			"( "+T+" ) "+OPNAME+" "+PARAMS+" "+BODY);
	public final TokenPattern templateFunctionCall=new TokenPattern(
			"![ID] "+TEMPLATE+" \\( ![.*] \\)");
	public final TokenPattern templateClassFunctionCall=new TokenPattern(
			"![ID] "+TEMPLATE+" . ![ID] \\( ![.*] \\)");
	public final TokenPattern valueDecl=new TokenPattern(
			"@[public,private,protected,static,mutable,const,volatile]* ( var "+Ds+" ;"+"| const ( "+T+" )? "+Ds+" ;"+"| "+T+" "+Ds+" ; )");
	// 形态 5 / 6：T N [= E]
	// ★ T 已经含后缀，所以 [ ] / < > / * 全吃；后面跟名字
	final TokenPattern P_PRE=new TokenPattern(T+" ![ID] "+DE);
}
