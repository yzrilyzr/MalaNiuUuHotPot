package yzrilyzr.niuuu.semantic;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.nodes.*;

/**
 * 编译期常量折叠（C-44）。
 * <p>静态常量 / enum 成员的初始化器以前只认「单个字面量」（S1 直接填
 * {@code constValue}），`100 - 8`、`Integer.MAX_VALUE - 8` 这类表达式既不折叠、
 * 也不生成赋值代码 → 读出来永远是 0。本类把可折叠的表达式在编译期算出值：
 * <ul>
 *   <li>整数字面量（含 0x / 0b / l/L 后缀）、char、boolean（true=1/false=0）——
 *       64 位长整型语义；</li>
 *   <li>浮点字面量（1.5 / 1.0f / 2e-16）—— double 语义，任一操作数是浮点
 *       整条表达式按 double 求值（最终写 rodata 时按字段类型取 float32/float64
 *       位模式，与 {@code CodeUtil.literalBits} 约定一致）；</li>
 *   <li>一元 {@code - + ~ !}（~ ! 只对整数）；</li>
 *   <li>二元算术 {@code + - * / % << >> >>> & | ^}（除/模 0 报错）；</li>
 *   <li>比较 {@code == != < <= > >=} 与逻辑 {@code && ||} → 1/0；</li>
 *   <li>三元 {@code cond ? a : b}；</li>
 *   <li>字符串字面量与拼接 {@code +}（数字操作数按十进制文本拼入）；</li>
 *   <li>其它常量的引用：裸名（本类型内的静态常量）或
 *       {@code Type.MEMBER} 限定名（跨类型 / 跨 enum 引用）。</li>
 * </ul>
 * <p>引用其它常量时，被引用者必须<b>已经</b>填好 {@code hasConstValue} /
 * {@code hasConstString}（调用方用多轮迭代到不动点解决前向引用）。
 * 折叠只读符号表、<b>不改 AST</b>（round-trip 校验要求源码原样）。
 */
public final class ConstFold{
	private ConstFold(){}
	/**
	 * 折叠一个表达式。
	 *
	 * @throws FoldException 表达式本身是常量但求值非法（除 0）
	 */
	public static Result fold(ASTNode expr,ConstLookup lookup){
		try{
			return foldNode(expr,lookup,false);
		}catch(FoldException e){
			throw e;
		}catch(RuntimeException e){
			// parseLongLiteral / parseDouble 对畸形字面量抛 NumberFormatException → 不可折叠
			return null;
		}
	}
	private static Result foldNode(ASTNode n,ConstLookup lookup,boolean inStringCtx){
		if(n==null) return null;
		if(n instanceof NumberLiteral nl){
			return foldNumberLiteral(nl.value);
		}
		if(n instanceof BooleanLiteral b){
			return Result.of(b.value?1L:0L);
		}
		if(n instanceof CharLiteral c){
			String v=c.value;
			if(v!=null&&v.length()>=2&&v.charAt(0)=='\''
			   &&v.charAt(v.length()-1)=='\''){
				String body=v.substring(1,v.length()-1);
				if(body.length()==1) return Result.of(body.charAt(0));
				if(body.charAt(0)=='\\'){
					return Result.of(simpleEscape(body.charAt(1)));
				}
			}
			return null;
		}
		if(n instanceof StringLiteral s){
			return Result.of(s.value);
		}
		if(n instanceof NullValue){
			return inStringCtx?Result.of(null):Result.of(0L);
		}
		if(n instanceof UnaryExpr u){
			if(!u.isPrefix) return null;
			Result r=foldNode(u.operand,lookup,inStringCtx);
			if(r==null) return null;
			if(r.stringValue!=null) return null;
			if(r.doubleValue!=null){
				return switch(u.op){
					case "-" -> Result.of(-r.doubleValue);
					case "+" -> r;
					default -> null;                   // ~ / ! 只对整数
				};
			}
			return switch(u.op){
				case "-" -> Result.of(-r.longValue);
				case "+" -> r;
				case "~" -> Result.of(~r.longValue);
				case "!" -> Result.of(r.longValue==0?1L:0L);
				default -> null;
			};
		}
		if(n instanceof BinaryExpr be){
			return foldBinary(be,lookup,inStringCtx);
		}
		if(n instanceof TernaryExpr t){
			Result c=foldNode(t.condition,lookup,inStringCtx);
			if(c==null||c.stringValue!=null) return null;
			boolean cond=c.doubleValue!=null?c.doubleValue!=0:c.longValue!=0;
			return foldNode(cond?t.trueExpr:t.falseExpr,lookup,inStringCtx);
		}
		if(n instanceof Identifier id){
			return resolveRef(null,id.value,lookup);
		}
		if(n instanceof MemberAccessExpr ma){
			if(ma.object==null||ma.object.getType()!=ASTType.IDENTIFIER) return null;
			return resolveRef(((Identifier)ma.object).value,ma.member.value,lookup);
		}
		return null;
	}
	/**
	 * 数字字面量：整数（含 0x/0b/l/L）→ long；浮点（. / e / f / d 后缀）→ double。
	 * 解析失败抛 NumberFormatException（fold 统一转成"不可折叠"）。
	 */
	private static Result foldNumberLiteral(String v){
		if(v==null||v.isEmpty()) return null;
		if(!yzrilyzr.mala.CodeUtil.isRadixLiteral(v)){
			char last=v.charAt(v.length()-1);
			boolean floatLike=last=='f'||last=='F'||last=='d'||last=='D'
							  ||v.indexOf('.')>=0||v.indexOf('e')>=0||v.indexOf('E')>=0;
			if(floatLike){
				return Result.of(Double.parseDouble(
						yzrilyzr.mala.CodeUtil.stripLiteralSuffix(v)));
			}
		}
		else{
			// 进制字面量只可能是整数（0x/0b，f/d 是数字）
			char last=v.charAt(v.length()-1);
			if(last=='f'||last=='F'||last=='d'||last=='D'){
				// 0x1f 这种：f 是十六进制数字，按整数走
			}
		}
		return Result.of(yzrilyzr.mala.CodeUtil.parseLongLiteral(v));
	}
	private static Result foldBinary(BinaryExpr be,ConstLookup lookup,boolean inStringCtx){
		String op=be.op;
		if("&&".equals(op)||"||".equals(op)){
			Result l=foldNode(be.left,lookup,inStringCtx);
			if(l==null||l.stringValue!=null) return null;
			boolean lb=l.doubleValue!=null?l.doubleValue!=0:l.longValue!=0;
			if("&&".equals(op)&&!lb) return Result.of(0L);
			if("||".equals(op)&&lb) return Result.of(1L);
			Result r=foldNode(be.right,lookup,inStringCtx);
			if(r==null||r.stringValue!=null) return null;
			boolean rb=r.doubleValue!=null?r.doubleValue!=0:r.longValue!=0;
			return Result.of(rb?1L:0L);
		}
		Result l=foldNode(be.left,lookup,inStringCtx);
		Result r=foldNode(be.right,lookup,inStringCtx);
		// 字符串拼接 / 字符串比较
		if(l!=null&&r!=null&&(l.stringValue!=null||r.stringValue!=null)){
			if("+".equals(op)){
				if(l.stringValue==null||r.stringValue==null) return null;
				return Result.of(l.stringValue+r.stringValue);
			}
			if(("==".equals(op)||"!=".equals(op))
			   &&l.stringValue!=null&&r.stringValue!=null){
				boolean eq=l.stringValue.equals(r.stringValue);
				return Result.of("==".equals(op)==eq?1L:0L);
			}
			return null;
		}
		if(l==null||r==null) return null;
		// 浮点提升：任一侧是 double → 整条按 double（移位/位运算对 double 无意义 → 不可折叠）
		boolean fp=l.doubleValue!=null||r.doubleValue!=null;
		if(fp){
			double a=l.doubleValue!=null?l.doubleValue:l.longValue;
			double b=r.doubleValue!=null?r.doubleValue:r.longValue;
			return switch(op){
				case "+" -> Result.of(a+b);
				case "-" -> Result.of(a-b);
				case "*" -> Result.of(a*b);
				case "/" -> {
					if(b==0) throw new FoldException("常量表达式折叠时除以 0");
					yield Result.of(a/b);
				}
				case "%" -> {
					if(b==0) throw new FoldException("常量表达式折叠时模 0");
					yield Result.of(a%b);
				}
				case "==" -> Result.of(a==b?1L:0L);
				case "!=" -> Result.of(a!=b?1L:0L);
				case "<" -> Result.of(a<b?1L:0L);
				case "<=" -> Result.of(a<=b?1L:0L);
				case ">" -> Result.of(a>b?1L:0L);
				case ">=" -> Result.of(a>=b?1L:0L);
				default -> null;                   // << >> & | ^ ~ 对浮点无意义
			};
		}
		long a=l.longValue, b=r.longValue;
		return switch(op){
			case "+" -> Result.of(a+b);
			case "-" -> Result.of(a-b);
			case "*" -> Result.of(a*b);
			case "/" -> {
				if(b==0) throw new FoldException("常量表达式折叠时除以 0");
				yield Result.of(a/b);
			}
			case "%" -> {
				if(b==0) throw new FoldException("常量表达式折叠时模 0");
				yield Result.of(a%b);
			}
			case "<<" -> Result.of(a<<b);
			case ">>" -> Result.of(a>>b);
			case ">>>" -> Result.of(a >>> b);
			case "&" -> Result.of(a&b);
			case "|" -> Result.of(a|b);
			case "^" -> Result.of(a^b);
			case "==" -> Result.of(a==b?1L:0L);
			case "!=" -> Result.of(a!=b?1L:0L);
			case "<" -> Result.of(a<b?1L:0L);
			case "<=" -> Result.of(a<=b?1L:0L);
			case ">" -> Result.of(a>b?1L:0L);
			case ">=" -> Result.of(a>=b?1L:0L);
			default -> null;
		};
	}
	private static Result resolveRef(String owner,String name,ConstLookup lookup){
		if(lookup==null) return null;
		ConstValue f=lookup.lookupConst(owner,name);
		if(f==null) return null;
		if(f.stringValue!=null) return Result.of(f.stringValue);
		if(f.doubleValue!=null) return Result.of(f.doubleValue);
		if(f.longValue!=null) return Result.of(f.longValue);
		return null;
	}
	private static long simpleEscape(char c){
		return switch(c){
			case 'n' -> '\n';
			case 't' -> '\t';
			case 'r' -> '\r';
			case '0' -> 0;
			case '\\' -> '\\';
			case '\'' -> '\'';
			case '"' -> '"';
			default -> c;
		};
	}
	/**
	 * 折叠结果的判重 key（与 CodeUtil.staticValueKey 的字面量 key 对齐）；
	 * 不可折叠返回 null。浮点按 double 位模式（float32 字段再由填充方决定），
	 * 这里统一用 doubleToLongBits 文本，能稳定判重即可。
	 */
	public static String resultKey(Result r){
		if(r==null) return null;
		if(r.stringValue!=null) return "str:"+r.stringValue;
		if(r.doubleValue!=null) return "num:"+Double.doubleToLongBits(r.doubleValue);
		if(r.longValue!=null) return "num:"+r.longValue;
		return null;
	}
	/**
	 * 常量查找回调：返回已折叠完成的常量值；查不到或还没折叠出来返回 null。
	 */
	public interface ConstLookup{
		ConstValue lookupConst(String owner,String name);
	}
	/**
	 * 已折叠完成的常量值（long / double / String 三选一）
	 */
	public static final class ConstValue{
		public final Long longValue;
		public final Double doubleValue;
		public final String stringValue;
		private ConstValue(Long l,Double d,String s){
			longValue=l;
			doubleValue=d;
			stringValue=s;
		}
		public static ConstValue num(long v){return new ConstValue(v,null,null);}
		public static ConstValue fp(double v){return new ConstValue(null,v,null);}
		public static ConstValue str(String s){return new ConstValue(null,null,s);}
	}
	/**
	 * 折叠失败（除 0、未知节点等）时抛出；调用方决定报错文案
	 */
	public static final class FoldException extends RuntimeException{
		public FoldException(String msg){super(msg);}
	}
	/**
	 * 折叠结果：longValue / doubleValue / stringValue 三选一；
	 * 返回 null = 不可折叠（表达式里有非常量、未折叠出来的引用等）。
	 */
	public static final class Result{
		public final Long longValue;
		public final Double doubleValue;
		public final String stringValue;
		private Result(Long l,Double d,String s){
			longValue=l;
			doubleValue=d;
			stringValue=s;
		}
		public static Result of(long v){return new Result(v,null,null);}
		public static Result of(double v){return new Result(null,v,null);}
		public static Result of(String s){return new Result(null,null,s);}
	}
}
