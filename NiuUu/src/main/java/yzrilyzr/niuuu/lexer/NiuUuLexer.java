package yzrilyzr.niuuu.lexer;
import yzrilyzr.ast.CharReader;
import yzrilyzr.ast.TokenReader;
import yzrilyzr.ast.TokenType;

public class NiuUuLexer{
	public TokenReader parse(String source){
		TokenReader tokenReader=new TokenReader();
		CharReader charReader=new CharReader(source.toCharArray());
		StringBuilder sb;
		while(charReader.has()){
			char c=charReader.get();
			if(c=='\r'||c=='\n'){
				if(charReader.isSeq(0,'\r','\n')){
					charReader.next();
				}
				charReader.next();
				charReader.nextLine();
				continue;
			}
			if(isIDStart(c)){
				charReader.markTokenStart();
				sb=new StringBuilder();
				while(charReader.has()){
					c=charReader.get();
					if(isValidIDChar(c)){
						sb.append(c);
						charReader.next();
					}
					else{
						break;
					}
				}
				//TokenType type=isKeyWord(sb.toString())?TokenType.KeyWord:TokenType.ID;
				tokenReader.add(charReader,TokenType.ID,sb.toString());
			}
			else if(isDigitStart(c,charReader)){
				charReader.markTokenStart();
				String numStr=readNumber(charReader);
				tokenReader.add(charReader,TokenType.NumberLiteral,numStr);
			}
			else if(isSymbol(c)){
				sb=new StringBuilder();
				if(c=='/'&&!charReader.isSeq(0,'/','/')&&!charReader.isSeq(0,'/','*')&&!tokenReader.is(tokenReader.size()-1,
																									   TokenType.ID)&&!tokenReader.is(
						tokenReader.size()-1,TokenType.StringLiteral)&&!tokenReader.is(
						tokenReader.size()-1,TokenType.RegExpLiteral)&&!tokenReader.is(
						tokenReader.size()-1,TokenType.NumberLiteral)&&!isExprEndToken(
						tokenReader)){
					//正则字面量
					charReader.mark();
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					while(charReader.has()&&(!charReader.is('/','\r','\n')||charReader.isSeq(-1,
																							 '\\',
																							 '/'))){
						sb.append(charReader.get());
						charReader.next();
					}
					if(!charReader.is('/')){
						//行末尾没有终止符：不是正则，回退后按普通符号处理
						charReader.markReset();
						sb.setLength(0);   // 清掉正则体残留，避免污染后续符号 token
					}
					else{
						charReader.next();
						tokenReader.add(charReader,TokenType.RegExpLiteral,sb.toString());
						continue;
					}
				}
				if(charReader.isSeq(0,'"','"','"')){
					//多行字符串
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					charReader.next();
					charReader.next();
					while(charReader.has()&&(!charReader.isSeq(0,'"','"','"')||charReader.isSeq(-1,
																								'\\',
																								'"'))){
						if(consumeMultiLine(charReader,sb)) continue;
						sb.append(charReader.get());
						charReader.next();
					}
					charReader.next();
					charReader.next();
					charReader.next();
					tokenReader.add(charReader,TokenType.MultiLineStringLiteral,sb.toString());
					continue;
				}
				if(c=='"'){
					//单行字符串
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					while(charReader.has()&&(!charReader.is('"','\r','\n')||charReader.isSeq(-1,
																							 '\\',
																							 '"'))){
						sb.append(charReader.get());
						charReader.next();
					}
					if(!charReader.is('"'))
						throw new NiuUuLexerException(charReader,"unclosed string");
					charReader.next();
					tokenReader.add(charReader,TokenType.StringLiteral,sb.toString());
					continue;
				}
				if(c=='\''){
					//字符
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					while(charReader.has()&&(!charReader.is('\'')||charReader.isSeq(-1,'\\',
																					'\'')&&!charReader.isSeq(
							-2,'\\','\\','\''))){
						sb.append(charReader.get());
						charReader.next();
					}
					charReader.next();
					tokenReader.add(charReader,TokenType.CharLiteral,sb.toString());
					continue;
				}
				if(c=='`'){
					//模板字符串
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					while(charReader.has()&&(!charReader.is('`','\n','\n')||charReader.isSeq(-1,
																							 '\\',
																							 '`'))){
						sb.append(charReader.get());
						charReader.next();
					}
					charReader.next();
					tokenReader.add(charReader,TokenType.TemplateStringLiteral,sb.toString());
					continue;
				}
				if(charReader.isSeq(0,'/','*')){
					//块注释
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					charReader.next();
					while(charReader.has()&&!charReader.isSeq(0,'*','/')){
						if(consumeMultiLine(charReader,sb)) continue;
						sb.append(charReader.get());
						charReader.next();
					}
					charReader.next();
					charReader.next();
					tokenReader.add(charReader,TokenType.BlockComment,sb.toString());
					continue;
				}
				if(charReader.isSeq(0,'/','/')){
					//行注释
					charReader.markTokenStart();
					sb.setLength(0);   // 独立缓冲：注释/字符串不能累积上一次的文本
					charReader.next();
					charReader.next();
					while(charReader.has()&&!charReader.is('\r','\n')){
						sb.append(charReader.get());
						charReader.next();
					}
					tokenReader.add(charReader,TokenType.LineComment,sb.toString());
					continue;
				}
				charReader.markTokenStart();
				readAvailableSymbol(charReader,sb);
				tokenReader.add(charReader,TokenType.Symbol,sb.toString());
			}
			else{
				charReader.next();
			}
		}
		return tokenReader;
	}
	public static boolean isIDStart(char c){
		if((c|0b100000)>='a'&&(c|0b100000)<='z') return true;
		if(c>='\u4E00'&&c<='\u9fff') return true;
		return c=='_'||c=='$';
	}
	public static boolean isValidIDChar(char c){
		if((c|0b100000)>='a'&&(c|0b100000)<='z') return true;
		if(c>='0'&&c<='9') return true;
		if(c=='_'||c=='$') return true;
		return c>='\u4E00'&&c<='\u9fff';
	}
	public static boolean isDigitStart(char c,CharReader charReader){
		return isDigit(c)||c=='.'&&charReader.available()>1&&isDigit(charReader.get(1));
	}
	private static String readNumber(CharReader cr){
		StringBuilder sb=new StringBuilder();
		char first=cr.get();
		// 处理以 '.' 开头的浮点数（已经确保后面是数字）
		if(first=='.'){
			sb.append('.');
			cr.next();
			// 小数部分
			while(cr.has()&&isDigit(cr.get())){
				sb.append(cr.get());
				cr.next();
			}
			// 科学计数法部分
			if(cr.has()&&cr.is('e','E')){
				sb.append(cr.get());
				cr.next();
				if(cr.has()&&cr.is('+','*')){
					sb.append(cr.get());
					cr.next();
				}
				while(cr.has()&&isDigit(cr.get())){
					sb.append(cr.get());
					cr.next();
				}
			}
			return sb.toString();
		}
		// 处理可能的前缀：0x, 0b
		if(first=='0'&&cr.available()>=2){
			char next=cr.get(1);
			if(next=='x'||next=='X'){
				sb.append("0x");
				cr.next();
				cr.next();
				while(cr.has()&&isHexDigit(cr.get())){
					sb.append(cr.get());
					cr.next();
				}
				// 进制字面量只允许 l/L 后缀；f/F/d/D 在 16 进制里是数字，不能当浮点后缀
				// （CodeUtil.isRadixLiteral / literalTypeOf 按 `0xffL` = int64 处理）
				if(cr.is('l','L')){
					sb.append(cr.get());
					cr.next();
				}
				return sb.toString();
			}
			else if(next=='b'||next=='B'){
				sb.append("0b");
				cr.next();
				cr.next();
				while(cr.has()&&cr.is('0','1')){
					sb.append(cr.get());
					cr.next();
				}
				if(cr.is('l','L')){
					sb.append(cr.get());
					cr.next();
				}
				return sb.toString();
			}
		}
		// 普通十进制整数部分
		while(cr.has()&&(isDigit(cr.get())||cr.is('_'))){
			sb.append(cr.get());
			cr.next();
		}
		// 小数部分
		if(cr.has()&&cr.is('.')){
			sb.append('.');
			cr.next();
			while(cr.has()&&isDigit(cr.get())){
				sb.append(cr.get());
				cr.next();
			}
		}
		// 科学计数法
		if(cr.has()&&cr.is('e','E')){
			sb.append(cr.get());
			cr.next();
			if(cr.has()&&cr.is('+','-')){
				sb.append(cr.get());
				cr.next();
			}
			while(cr.has()&&isDigit(cr.get())){
				sb.append(cr.get());
				cr.next();
			}
		}
		// 数字字面量后缀（B.13 同 Java）：
		//   l/L → long(int64)   f/F → float(float32)   d/D → double(float64)
		if(cr.is('l','L','f','F','d','D','N','M','n','m')){
			sb.append(cr.get());
			cr.next();
		}
		return sb.toString();
	}
	private static boolean isSymbol(char c){
		char[] chars={';','"','\'',':','<',',','.','>','/','?','[',']','{','}','+','-','*','=','(',')','&','^','%','!','~','`','|','@'};
		for(char a: chars){
			if(c==a) return true;
		}
		return false;
	}
	/**
	 * 前一个 token 是否结束了某个表达式（`(expr)` / `arr[i]` / `{...}`）。
	 * 这些位置后面的 `/` 是除法而不是正则字面量起始。
	 */
	private static boolean isExprEndToken(TokenReader tr){
		if(tr.size()==0) return false;
		String s=tr.getToken(tr.size()-1).string;
		return ")".equals(s)||"]".equals(s)||"}".equals(s);
	}
	private boolean consumeMultiLine(CharReader charReader,StringBuilder sb){
		if(charReader.is('\r','\n')){
			if(charReader.isSeq(0,'\r','\n')){
				charReader.next();
			}
			charReader.next();
			charReader.nextLine();
			sb.append("\n");
			return true;
		}
		return false;
	}
	private static void readAvailableSymbol(CharReader charReader,StringBuilder sb){
		// 预定义的符号集合（按长度分组）
		String[] oneSymbol={";","\"","'",":","<",",",".",">","/","?","[","]","{","}","+","-","*","=","(",")","&","^","%","!","~","`","|","@"};
		String[] twoSymbol={"++","--","<<",">>","<=",">=","==","!=","&&","||","+=","-=","*=","/=","%=","&=","^=","|=","->",":="};
		String[] threeSymbol={"<<=",">>=","...","\"\"\""};
		// 1. 尝试匹配三个字符的符号（最长）
		for(String sym: threeSymbol){
			if(charReader.available()>=3){
				boolean match=true;
				for(int i=0;i<3;i++){
					if(charReader.get(i)!=sym.charAt(i)){
						match=false;
						break;
					}
				}
				if(match){
					for(int i=0;i<3;i++){
						sb.append(charReader.get());
						charReader.next();
					}
					return;
				}
			}
		}
		// 2. 尝试匹配两个字符的符号
		for(String sym: twoSymbol){
			if(charReader.available()>=2){
				boolean match=true;
				for(int i=0;i<2;i++){
					if(charReader.get(i)!=sym.charAt(i)){
						match=false;
						break;
					}
				}
				if(match){
					for(int i=0;i<2;i++){
						sb.append(charReader.get());
						charReader.next();
					}
					return;
				}
			}
		}
		// 3. 至少匹配一个字符的符号（必定存在，因为调用时已确认当前字符为符号起始）
		if(charReader.available()>=1){
			sb.append(charReader.get());
			charReader.next();
		}
	}
	public static boolean isDigit(char c){
		return c>='0'&&c<='9';
	}
	private static boolean isHexDigit(char c){
		return (c>='0'&&c<='9')||(c>='a'&&c<='f')||(c>='A'&&c<='F');
	}
}
