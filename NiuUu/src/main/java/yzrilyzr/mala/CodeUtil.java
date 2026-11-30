package yzrilyzr.mala;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.StdTranslateDict;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

public class CodeUtil{
	public static String[] encodeKey1={"o","i","a","0","O","I","l"};
	public static String[] encodeKey2={"😀","😁","😂","🤣","😃","😄","😅","😆","😉","😊","😋","😎","😍","😘","🥰","😗","😙","😚","☺","🙂","🤗","🤩","🤔","🤨","😐","😑","😶","🙄","😏","😣","😥","😮","🤐","😯","😪","😫","🥱","😴","😌","😛","😜","😝","🤤","😒","😓","😔","😕","🙃","🤑","😲","☹","🙁","😖","😞","😟","😤","😢","😭","😦","😧","😨","😩","🤯","😬","😰","😱","🥵","🥶","😳","🤪","😵","🥴","😠","😡","🤬","😷","🤒","🤕","🤢","🤮","🤧","😇","🥳","🥺","🤠","🤡","🤥","🤫","🤭","🧐","🤓"};
	static SecureRandom random=new SecureRandom();
	/**
	 * 字典数组类型名 ArrayName&lt;elem&gt;。
	 */
	public static String arrayOf(StdTranslateDict d,String elem){
		return d.req(StdTranslateDict.K_ARRAY_NAME)+"<"+elem+">";}
	public static String generateRandomName(int length){
		if(length<=0){
			return "";
		}
		// 直接用 StringBuilder 避免在循环里用 + 拼接导致内存爆炸
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<length;i++){
			// 获取 0, 1, 2 的随机整数
			int roll=random.nextInt(3);
			if(roll==0){
				sb.append('o');
			}
			else if(roll==1){
				sb.append('i');
			}
			else{
				sb.append('a');
			}
		}
		return sb.toString();
	}
	/**
	 * 名称混淆
	 */
	public static String encodeName(String name,String[] strings){
		StringBuilder sb=new StringBuilder();
		sb.append("_");
		int base=strings.length; // 进制基数
		for(int i=0;i<name.length();i++){
			int ch=name.codePointAt(i);
			if(ch==0){
				sb.appendCodePoint(strings[0].codePointAt(0));
			}
			else{
				while(ch>0){
					int remainder=ch%base;
					if(remainder==1){
						sb.appendCodePoint(strings[i%base].codePointAt(0));
					}
					else{
						sb.appendCodePoint(strings[remainder].codePointAt(0));
					}
					ch=ch/base;
				}
			}
		}
		return sb.toString();
	}
	public static String readEncodedString(byte[] p,int off){
		if(off<0||off+3>p.length){
			throw new RuntimeException("<bad:"+off+">");
		}
		int len=((p[off]&0xff)<<8)|(p[off+1]&0xff);
		int key=p[off+2]&0xff;
		if(off+3+len>p.length){
			throw new RuntimeException("<bad len>");
		}
		var res=new byte[len];
		int prev=key;
		for(int i=0;i<len;i++){
			int c=p[i+off+3]&0xFF;
			int k=key*31+i*0x3B+0x7F+prev&0xFF;
			res[i]=(byte)(c^k);
			prev=c;
		}
		return new String(res,StandardCharsets.UTF_8);
	}
	/**
	 * 标准小端优先 varint（低 7 位在前，最高位为续位标志）。byte_arr_t 的长度前缀。
	 * 规范限制 1~4 字节；-1（0xFFFFFFFF）表示 null 数组。
	 */
	public static void writeVarInt(OutputStream sp,long value){
		try{
			long v=value&0xFFFFFFFFL;
			for(int i=0;i<4;i++){
				int b=(int)((v>>> (i*7))&0x7F);
				if(i<3&&(v>>>((i+1)*7))!=0) b|=0x80;
				sp.write(b);
				if((b&0x80)==0) return;
			}
		}catch(IOException e){
			throw new RuntimeException(e);
		}
	}
	public static byte[] encodeVarInt(long value){
		java.io.ByteArrayOutputStream bos=new java.io.ByteArrayOutputStream();
		writeVarInt(bos,value);
		return bos.toByteArray();
	}
	public static void writeEncodedString(OutputStream sp,String str){
		try{
			byte[] bytes=str.getBytes(StandardCharsets.UTF_8);
			int key=stringEncodeKey(bytes);
			int prev=key;
			int bLen=bytes.length;
			byte[] encBytes=new byte[bLen];
			sp.write((bLen>>8)&0xFF);
			sp.write(bLen&0xFF);
			sp.write(key&0xFF);
			for(int i=0;i<bLen;i++){
				int k=(key*31+i*0x3B+0x7F+prev)&0xFF;
				int c=((bytes[i]&0xff)^k)&0xFF;
				encBytes[i]=(byte)(c&0xFF);
				prev=c;
			}
			sp.write(encBytes,0,encBytes.length);
		}catch(IOException e){
			throw new RuntimeException(e);
		}
	}
	private static int stringEncodeKey(byte[] bytes){
		int h=0x811C9DC5;
		int n=Math.min(bytes.length,2);
		for(int i=0;i<n;i++){
			h^=bytes[i]&0xFF;
			h*=0x01000193;
		}
		h^=h >>> 16;
		return h&0xFF;
	}
	/**
	 * 把源码里的类型别名归一化为内部规范名
	 * int / int32       → int32
	 * long / int64      → int64
	 * short / int16     → int16
	 * byte / int8       → int8
	 * float / float32   → float32
	 * double / float64  → float64
	 * bool / boolean    → bool
	 * uint / uint32     → uint32
	 * ulong / uint64    → uint64
	 * <p>
	 * 大小写敏感，只处理精确匹配；未匹配的原样返回
	 */
	public static String normalizeTypeName(String name){
		if(name==null) return null;
		return switch(name){
			case "int","int32" -> "int32";
			case "long","int64" -> "int64";
			case "short","int16" -> "int16";
			case "byte","int8" -> "int8";
			case "uint","uint32" -> "uint32";
			case "ulong","uint64" -> "uint64";
			case "ushort","uint16","char" -> "uint16";
			case "ubyte","uint8" -> "uint8";
			case "float","float32" -> "float32";
			case "double","float64" -> "float64";
			case "bool","boolean" -> "bool";
			default -> name;
		};
	}
	public static boolean isPrimitiveType(String normalizedName){
		return switch(normalizedName){
			case "void","bool","char","int8","int16","int32","int64","uint8","uint16","uint32","uint64","float32","float64","fnptr" -> true;
			default -> false;
		};
	}
	/**
	 * 装箱类型判定：类名从本次编译的 stdTranslate 词典 class.boxing.*.name 读取，
	 * 不硬编码（自定义 std 可重命名装箱类）。词典未设置时无法判定，返回 false。
	 */
	public static boolean isBoxedType(StdTranslateDict dict,String normalizedName){
		if(normalizedName==null||normalizedName.isEmpty()) return false;
		if(dict==null){
			throw new RuntimeException("std not found");
		}
		String[] keys={StdTranslateDict.K_BOX_BYTE,StdTranslateDict.K_BOX_SHORT,StdTranslateDict.K_BOX_CHARACTER,StdTranslateDict.K_BOX_INTEGER,StdTranslateDict.K_BOX_LONG,StdTranslateDict.K_BOX_FLOAT,StdTranslateDict.K_BOX_DOUBLE,StdTranslateDict.K_BOX_BOOLEAN};
		for(String k: keys){
			String n=dict.opt(k);
			if(n!=null&&n.equals(normalizedName)) return true;
		}
		return false;
	}
	/**
	 * 拓宽基本类型转换（同 Java：byte→short→int→long→float→double 的传递闭包）：
	 * <pre>
	 *   int8  → int16 int32 int64 float32 float64
	 *   int16 → int32 int64 float32 float64
	 *   int32 → int64 float32 float64
	 *   int64 → float32 float64
	 *   float32 → float64
	 * </pre>
	 * 无符号整型按同宽度归类。注意 malabehavior「类型推断」要求 `byte+byte → byte`
	 * （不像 Java 提升到 int）：二元运算取"较宽者"，同宽度保持原类型。
	 */
	/**
	 * 同宽有符号/无符号等价：`uint64`↔`int64`、`uint32`↔`int32`、`uint16`↔`int16`、
	 * `uint8`↔`int8`、`char`↔`int32`。
	 * <p>
	 * 位宽与数值表示一致，隐式转换不丢信息，在<b>重载打分</b>里应当优于"拓宽到浮点"。
	 * 不加这一条时 `isPrimitiveWidening("uint64","int64")` 因为同 rank 返回 false，
	 * 于是 `print(ulong)` 会选到 `print(double)`（50 分）打出 `7.000000`。
	 */
	public static boolean isSameWidthSignedEquiv(String from,String to){
		if(from==null||to==null||from.equals(to)) return false;
		String f=signedEquiv(from);
		String t=signedEquiv(to);
		return f!=null&&f.equals(t);
	}
	private static String signedEquiv(String t){
		return switch(t){
			case "uint8" -> "int8";
			case "uint16" -> "int16";
			case "uint32" -> "int32";
			case "uint64" -> "int64";
			// char：Unicode 码点，4 字节（doc/languagebasics/datatypes.md），按 int32 参与数值运算
			case "char" -> "int32";
			default -> isNumericPrimitive(t)?t:null;
		};
	}
	private static boolean isNumericPrimitive(String t){
		return switch(t){
			case "int8","int16","int32","int64","float32","float64","char" -> true;
			default -> false;
		};
	}
	/**
	 * 两个数值类型取"较宽者"（相等取自身）；无法互转返回 null。
	 * malabehavior：`1+2`→int、`cast&lt;byte&gt;(1)+cast&lt;byte&gt;(2)`→byte、
	 * `1+2.0`→double、`1+2.0f`→float、`1+2L`→long。
	 */
	public static String numericWider(String a,String b){
		if(a==null) return b;
		if(b==null) return a;
		if(a.equals(b)) return a;
		if(isPrimitiveWidening(a,b)) return b;
		if(isPrimitiveWidening(b,a)) return a;
		return null;
	}
	public static boolean isPrimitiveWidening(String from,String to){
		if(from==null||to==null||from.equals(to)) return false;
		String f=signedEquiv(from);
		String t=signedEquiv(to);
		if(f==null||t==null) return false;
		int fi=rankOf(f);
		int ti=rankOf(t);
		if(fi<0||ti<0) return false;
		return ti>fi;
	}
	/**
	 * 数值拓宽序：int8 &lt; int16 &lt; int32(char) &lt; int64 &lt; float32 &lt; float64
	 */
	private static int rankOf(String t){
		return switch(t){
			case "int8" -> 0;
			case "int16" -> 1;
			case "int32","char" -> 2;
			case "int64" -> 3;
			case "float32" -> 4;
			case "float64" -> 5;
			default -> -1;
		};
	}
	/**
	 * 是否为浮点字面量（含小数点/指数/f 后缀）
	 */
	public static boolean isFloatLiteral(String lit){
		String t=literalTypeOf(lit);
		return "float32".equals(t)||"float64".equals(t);
	}
	/**
	 * 数字字面量（含后缀）的类型（malabehavior「数字字面量与装箱拆箱」/B.13 同 Java）：
	 * <pre>
	 *   123     → int32
	 *   123L    → int64
	 *   123.0   → float64
	 *   123.0f  → float32
	 *   123.0d  → float64
	 *   1e3     → float64
	 *   0x1F    → int32
	 * </pre>
	 */
	public static String literalTypeOf(String lit){
		if(lit==null||lit.isEmpty()) return "int32";
		char last=lit.charAt(lit.length()-1);
		// 0x / 0b 前缀：末尾的 f/F/d/D 是进制数字而不是浮点后缀
		// （malabehavior：`0xff` = int32、`0x1F` = int32；只有带 l/L 才是 int64）
		if(isRadixLiteral(lit)){
			return (last=='l'||last=='L')?"int64":"int32";
		}
		if(last=='l'||last=='L') return "int64";
		if(last=='f'||last=='F') return "float32";
		if(last=='d'||last=='D') return "float64";
		if(lit.indexOf('.')>=0) return "float64";
		if(lit.indexOf('e')>=0||lit.indexOf('E')>=0) return "float64";
		return "int32";
	}
	/**
	 * 是否为 0x / 0X / 0b / 0B 前缀（允许前置正负号）的进制字面量。
	 */
	public static boolean isRadixLiteral(String lit){
		if(lit==null||lit.isEmpty()) return false;
		int i=0;
		char c0=lit.charAt(0);
		if(c0=='-'||c0=='+') i=1;
		if(lit.length()-i<2) return false;
		char h0=lit.charAt(i), h1=lit.charAt(i+1);
		return h0=='0'&&(h1=='x'||h1=='X'||h1=='b'||h1=='B');
	}
	/**
	 * 数字字面量 → 64 位寄存器表示（A1.5/B.13）：
	 * 整数为原值；float32 为 IEEE-754 单精度位模式（零扩展）；float64 为双精度位模式。
	 * rodata 常量与 rw 初值都用这个表示。
	 */
	public static long literalBits(String lit){
		String t=literalTypeOf(lit);
		if("float32".equals(t)){
			return Integer.toUnsignedLong(Float.floatToIntBits(Float.parseFloat(stripLiteralSuffix(lit))));
		}
		if("float64".equals(t)){
			return Double.doubleToLongBits(Double.parseDouble(stripLiteralSuffix(lit)));
		}
		return parseLongLiteral(lit);
	}
	/**
	 * 去掉数字字面量尾部后缀（l/L/f/F/d/D）
	 */
	public static String stripLiteralSuffix(String lit){
		if(lit==null||lit.isEmpty()) return lit;
		char last=lit.charAt(lit.length()-1);
		// 进制字面量只剥 l/L（`0xff` 的 f、`0xd` 的 d 都是进制数字）
		if(isRadixLiteral(lit)){
			if(last=='l'||last=='L') return lit.substring(0,lit.length()-1);
			return lit;
		}
		if(last=='l'||last=='L'||last=='f'||last=='F'||last=='d'||last=='D'){
			return lit.substring(0,lit.length()-1);
		}
		return lit;
	}
	/**
	 * 解析整数字面量（支持 0x / 0b 前缀与 l/L 后缀）。
	 *
	 * @throws NumberFormatException 非整数（含浮点）字面量
	 */
	public static long parseLongLiteral(String lit){
		String s=literalImm(lit);
		if(s==null||s.isEmpty()) throw new NumberFormatException("empty");
		boolean neg=s.charAt(0)=='-';
		String body=neg?s.substring(1):s;
		long v;
		if(body.contains("_")){
			body=body.replace("_","");
		}
		if(body.startsWith("0x")||body.startsWith("0X")){
			v=Long.parseUnsignedLong(body.substring(2),16);
		}
		else if(body.startsWith("0b")||body.startsWith("0B")){
			v=Long.parseUnsignedLong(body.substring(2),2);
		}
		else{
			v=Long.parseLong(body);
		}
		return neg?-v:v;
	}
	/**
	 * 数字字面量的 IR 立即数形式：剥掉整型后缀（L），保留浮点标记（. / f / d）。
	 */
	public static String literalImm(String lit){
		if(lit==null||lit.isEmpty()) return lit;
		char last=lit.charAt(lit.length()-1);
		// 进制字面量只允许 l/L 后缀：`0xd` 的 d 是十六进制数字，不能当成 float64 后缀剥掉
		if(isRadixLiteral(lit)){
			if(last=='l'||last=='L') return lit.substring(0,lit.length()-1);
			return lit;
		}
		if(last=='l'||last=='L') return lit.substring(0,lit.length()-1);
		if(last=='d'||last=='D') return lit.substring(0,lit.length()-1);
		return lit;
	}
	/**
	 * Java 字面量转义解码（JLS 3.10.6 / 3.10.7，B.13「与 java 一样」）。
	 * 词法器保留引号内**原文**（这样 toSource 能原样打印、round-trip 成立），
	 * 因此凡是"值真正生效"的地方（rodata 字节、字符值、常量折叠）都要先过这里。
	 * <pre>
	 *   &#92;b &#92;t &#92;n &#92;f &#92;r &#92;" &#92;' &#92;&#92;   标准转义
	 *   &#92;0 .. &#92;377                 八进制（1~3 位）
	 *   &#92;uXXXX                     4 位十六进制
	 *   &#92;xNN                       2 位十六进制字节（JS 风格）
	 * </pre>
	 * 未知转义（如 `\q`）按 Java 属于编译错误，但"编译提示"本轮押后，这里保持原样（反斜杠 + 字符）。
	 */
	public static String unescapeJava(String raw){
		if(raw==null||raw.isEmpty()) return raw;
		if(raw.indexOf('\\')<0) return raw;
		StringBuilder sb=new StringBuilder(raw.length());
		for(int i=0;i<raw.length();i++){
			char c=raw.charAt(i);
			if(c!='\\'||i+1>=raw.length()){
				sb.append(c);
				continue;
			}
			char n=raw.charAt(i+1);
			switch(n){
				case 'b' -> {
					sb.append('\b');
					i++;
				}
				case 't' -> {
					sb.append('\t');
					i++;
				}
				case 'n' -> {
					sb.append('\n');
					i++;
				}
				case 'f' -> {
					sb.append('\f');
					i++;
				}
				case 'r' -> {
					sb.append('\r');
					i++;
				}
				case '"' -> {
					sb.append('"');
					i++;
				}
				case '\'' -> {
					sb.append('\'');
					i++;
				}
				case '\\' -> {
					sb.append('\\');
					i++;
				}
				case 's' -> {
					sb.append(' ');
					i++;
				}        // Java 15+ 的 \s
				case 'u' -> {
					if(i+5<raw.length()&&isHex4(raw,i+2)){
						sb.append((char)Integer.parseInt(raw.substring(i+2,i+6),16));
						i+=5;
					}
					else{
						sb.append(c);
					}
				}
				case 'x' -> {
					if(i+3<raw.length()&&isHex2(raw,i+2)){
						sb.append((char)Integer.parseInt(raw.substring(i+2,i+4),16));
						i+=3;
					}
					else{
						sb.append(c);
					}
				}
				default -> {
					if(n>='0'&&n<='7'){
						int v=0, k=i+1, digits=0;
						while(k<raw.length()&&digits<3&&raw.charAt(k)>='0'&&raw.charAt(k)<='7'){
							int nv=v*8+(raw.charAt(k)-'0');
							if(nv>255) break;                  // Java：八进制转义最大 \377
							v=nv;
							k++;
							digits++;
						}
						sb.append((char)v);
						i=k-1;
					}
					else{
						sb.append(c);                          // 未知转义：原样保留
					}
				}
			}
		}
		return sb.toString();
	}
	private static boolean isHex4(String s,int from){
		for(int i=from;i<from+4;i++){
			char c=s.charAt(i);
			boolean hex=(c>='0'&&c<='9')||(c>='a'&&c<='f')||(c>='A'&&c<='F');
			if(!hex) return false;
		}
		return true;
	}
	private static boolean isHex2(String s,int from){
		for(int i=from;i<from+2;i++){
			char c=s.charAt(i);
			boolean hex=(c>='0'&&c<='9')||(c>='a'&&c<='f')||(c>='A'&&c<='F');
			if(!hex) return false;
		}
		return true;
	}
	public static int sizeOfPrimitiveType(String type){
		return switch(type){
			case "bool","int8","uint8" -> 1;
			case "int16","uint16" -> 2;
			case "char","int32","uint32","float32" -> 4;
			case "int64","uint64","float64","fnptr" -> 8;
			default -> -1;
		};
	}
	public static boolean isNumericEnumValueType(String t){
		if(t==null) return false;
		String base=stripGenerics(t);
		if(base==null) return false;
		return switch(base){
			case "int8","int16","int32","int64","uint8","uint16","uint32","uint64","float32","float64" -> true;
			default -> false;
		};
	}
	/**
	 * 从类型名里剥掉所有修饰符，得到基底类型名。
	 * T<U>    → T
	 * T*      → T
	 * T**     → T
	 * T[]     → T
	 * T<U>*[] → T
	 */
	public static String stripGenerics(String name){
		if(name==null) return null;
		String s=name;
		// 剥 <...>（只剥最外层）
		int lt=s.indexOf('<');
		if(lt>=0){
			int depth=0;
			int end=-1;
			for(int i=lt;i<s.length();i++){
				char c=s.charAt(i);
				if(c=='<') depth++;
				else if(c=='>'){
					depth--;
					if(depth==0){
						end=i;
						break;
					}
				}
			}
			if(end>0) s=s.substring(0,lt)+s.substring(end+1);
			else s=s.substring(0,lt);
		}
		// 剥尾部修饰符 * / & / []
		while(true){
			if(s.endsWith("[]")){
				s=s.substring(0,s.length()-2);
				continue;
			}
			if(s.endsWith("*")){
				s=s.substring(0,s.length()-1);
				continue;
			}
			if(s.endsWith("&")){
				s=s.substring(0,s.length()-1);
				continue;
			}
			break;
		}
		return s;
	}
	/**
	 * 静态可判值的字面量 → 唯一 key；非常量表达式返回 null（不做判重）
	 */
	public static String staticValueKey(ASTNode expr){
		if(expr==null) return null;
		return switch(expr.getType()){
			case LITERAL_NUMBER -> "num:"+((NumberLiteral)expr).value;
			case LITERAL_STRING -> "str:"+((StringLiteral)expr).value;
			case LITERAL_BOOL -> "bool:"+((BooleanLiteral)expr).value;
			case VALUE_NULL -> "null";
			default -> null;
		};
	}
	/**
	 * TypeInfo → 字符串形式，基础类型名归一化。
	 */
	public static String typeNameOf(StdTranslateDict dict,TypeInfo t){
		if(t==null) return null;
		if(t.funcType!=null){
			// A1.8/B.19：函数指针类型 `(argsType,...)->returnType` 的类型名字符串。
			// 以 '(' 开头是它的标志（isRefType 查不到这个类型名 → 不当 ARC 引用）。
			// 注意 funcType 优先于 name：解析器可能同时填了两者（见 parseFuncType）。
			StringBuilder fb=new StringBuilder("(");
			for(int i=0;i<t.funcType.paramTypes.size();i++){
				if(i>0) fb.append(',');
				String p=typeNameOf(dict,t.funcType.paramTypes.get(i));
				fb.append(p!=null?p:"auto");
			}
			if(t.funcType.isVarArg){
				if(!t.funcType.paramTypes.isEmpty()) fb.append(',');
				fb.append("...");
			}
			fb.append(")->");
			fb.append(t.funcType.returnType!=null?typeNameOf(dict,t.funcType.returnType):"void");
			return fb.toString();
		}
		StringBuilder sb=new StringBuilder(normalizeTypeName(t.name.value));
		if(t.templateTypeName!=null&&!t.templateTypeName.isEmpty()){
			sb.append('<');
			for(int i=0;i<t.templateTypeName.size();i++){
				sb.append(typeNameOf(dict,t.templateTypeName.get(i)));
				if(i<t.templateTypeName.size()-1) sb.append(',');
			}
			sb.append('>');
		}
		if(t.isRawPtr){
			// A6：指针层级（`T**` 指针的指针）；ptrDepth==0 的旧 AST 视作单指针
			int depthP=t.ptrDepth>0?t.ptrDepth:1;
			for(int i=0;i<depthP;i++) sb.append('*');
		}
		// 引用后缀 `&`（`fn operator[](i: int): int&`）：引用返回/写回靠这个后缀识别，
		// 以前只解析不落进类型名，导致 `&` 一路丢失、被当成普通值。
		if(t.isRefer) sb.append('&');
		else if(t.isArr&&t.arrLen==null){
			// int[] / byte[] 与 <class.array.name><int> 等价（malabehavior 数组章节）
			// 目标类名走字典，不硬编码 "Array"。
			return dict.req(StdTranslateDict.K_ARRAY_NAME)+"<"+sb+">";
		}
		else if(t.isArr){
			// 定长栈上数组（var a:int[32]）保留原样（暂不支持）
			sb.append("[]");
		}
		return sb.toString();
	}
	/**
	 * 字符串 → 简单 TypeInfo（只填 name）。
	 */
	public static TypeInfo parseTypeString(String name){
		if(name==null) return null;
		TypeInfo t=new TypeInfo();
		t.name=new Identifier(name);
		return t;
	}
	/**
	 * 形参在**函数体内**的类型名。
	 * <p>
	 * 变长参数（`fn f(v: int...)`）的语义（用户 2026-11-10 裁定）：调用点把尾部实参打包成
	 * 标准库容器 {@code Array<int>} 传进来，所以函数体内 `v` 就是 `Array<int>`
	 * （`v.length` / `v[i]` 直接可用）；空实参 → 长度 0 的数组，不是 null。
	 * 声明侧的类型名仍保留元素类型（{@link Parameter#type}）+ {@link Parameter#isVarArg}，
	 * mangle 用后者打 `[varg]` 标记，二者不会撞签名。
	 */
	public static String declTypeName(StdTranslateDict dict,Parameter p){
		if(p==null) return null;
		String base=typeNameOf(dict,p.type);
		if(!p.isVarArg||base==null) return base;
		// 已经是数组形态（`v: int[]...`）→ 不再套一层
		String an=dict.req(StdTranslateDict.K_ARRAY_NAME);
		if(base.startsWith(an+"<")||base.endsWith("[]")||base.endsWith("*")) return base;
		return an+"<"+base+">";
	}
}
