package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.symbol.FieldSymbol;
import yzrilyzr.niuuu.symbol.Symbol;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.niuuu.symbol.VariableSymbol;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 很小的常量折叠器：只用于判断“条件是不是恒真/恒假”和“数组填充值是不是常量”。
 * 不是编译器的常量折叠，不追求覆盖所有情形；算不出来就返回 {@link Value#UNKNOWN}。
 */
public final class ConstEval{
	private ConstEval(){}
	public static boolean isTrue(ASTNode expr,LintContext ctx){
		Value v=eval(expr,ctx);
		return v.kind==Kind.BOOL&&v.bool;
	}
	public static boolean isFalse(ASTNode expr,LintContext ctx){
		Value v=eval(expr,ctx);
		return v.kind==Kind.BOOL&&!v.bool;
	}
	public static Value eval(ASTNode expr,LintContext ctx){
		return eval(expr,ctx,0,Collections.newSetFromMap(new IdentityHashMap<>()));
	}
	private static Value eval(ASTNode expr,LintContext ctx,int depth,Set<ASTNode> visited){
		if(expr==null||depth>12) return Value.UNKNOWN;
		if(expr instanceof BooleanLiteral b) return Value.bool(b.value);
		if(expr instanceof NullValue) return Value.nullValue();
		if(expr instanceof StringLiteral s) return Value.string(s.value);
		if(expr instanceof CharLiteral c){
			if(c.value!=null&&c.value.length()==1) return Value.number(c.value.charAt(0));
			return Value.UNKNOWN;
		}
		if(expr instanceof NumberLiteral n) return number(n.value);
		if(expr instanceof TemplateStringLiteral t){
			// 只有全静态片段才视为字符串常量
			StringBuilder sb=new StringBuilder();
			for(ASTNode n: t.nodes){
				if(n instanceof StringLiteral s) sb.append(s.value);
				else return Value.UNKNOWN;
			}
			return Value.string(sb.toString());
		}
		if(expr instanceof Identifier id){
			if(!visited.add(expr)) return Value.UNKNOWN;
			try{
				return evalIdentifier(id,ctx,depth,visited);
			}finally{
				visited.remove(expr);
			}
		}
		if(expr instanceof StaticCast cast){
			Value v=eval(cast.expr,ctx,depth+1,visited);
			if(!v.isKnown()) return v;
			String target=LintAstUtil.baseTypeName(LintAstUtil.typeName(cast.type));
			if("bool".equals(target)||"boolean".equals(target)){
				return Value.bool(v.kind==Kind.BOOL?v.bool:v.number!=0);
			}
			if(v.kind==Kind.NUMBER) return v;
			if(v.kind==Kind.BOOL) return Value.number(v.bool?1:0);
			return Value.UNKNOWN;
		}
		if(expr instanceof UnaryExpr u){
			Value v=eval(u.operand,ctx,depth+1,visited);
			if(!v.isKnown()) return v;
			return switch(u.op){
				case "!" -> v.kind==Kind.BOOL?Value.bool(!v.bool):Value.UNKNOWN;
				case "-" -> v.kind==Kind.NUMBER?Value.number(-v.number):Value.UNKNOWN;
				case "+" -> v;
				case "~" -> v.kind==Kind.NUMBER?Value.number(~(long)v.number):Value.UNKNOWN;
				default -> Value.UNKNOWN;
			};
		}
		if(expr instanceof BinaryExpr b){
			if(LintAstUtil.isAssignment(b.op)) return Value.UNKNOWN;
			if("&&".equals(b.op)||"||".equals(b.op)){
				Value l=eval(b.left,ctx,depth+1,visited);
				if(l.kind!=Kind.BOOL) return Value.UNKNOWN;
				if("&&".equals(b.op)&&!l.bool) return Value.bool(false);
				if("||".equals(b.op)&&l.bool) return Value.bool(true);
				Value r=eval(b.right,ctx,depth+1,visited);
				return r.kind==Kind.BOOL?Value.bool(r.bool):Value.UNKNOWN;
			}
			Value l=eval(b.left,ctx,depth+1,visited);
			Value r=eval(b.right,ctx,depth+1,visited);
			if(!l.isKnown()||!r.isKnown()) return Value.UNKNOWN;
			if("+".equals(b.op)&&(l.kind==Kind.STRING||r.kind==Kind.STRING)){
				return Value.string(stringOf(l)+stringOf(r));
			}
			if("==".equals(b.op)||"!=".equals(b.op)){
				boolean eq=equalsValue(l,r);
				return Value.bool("==".equals(b.op)==eq);
			}
			if(l.kind==Kind.BOOL&&r.kind==Kind.BOOL){
				return switch(b.op){
					case "&" -> Value.bool(l.bool&r.bool);
					case "|" -> Value.bool(l.bool|r.bool);
					case "^" -> Value.bool(l.bool^r.bool);
					default -> Value.UNKNOWN;
				};
			}
			if(l.kind!=Kind.NUMBER||r.kind!=Kind.NUMBER) return Value.UNKNOWN;
			return switch(b.op){
				case "+" -> Value.number(l.number+r.number);
				case "-" -> Value.number(l.number-r.number);
				case "*" -> Value.number(l.number*r.number);
				case "/" -> r.number==0?Value.UNKNOWN:Value.number(l.number/r.number);
				case "%" -> r.number==0?Value.UNKNOWN:Value.number(l.number%r.number);
				case "<" -> Value.bool(l.number<r.number);
				case "<=" -> Value.bool(l.number<=r.number);
				case ">" -> Value.bool(l.number>r.number);
				case ">=" -> Value.bool(l.number>=r.number);
				case "&" -> Value.number((long)l.number&(long)r.number);
				case "|" -> Value.number((long)l.number|(long)r.number);
				case "^" -> Value.number((long)l.number^(long)r.number);
				case "<<" -> Value.number((long)l.number<<(long)r.number);
				case ">>" -> Value.number((long)l.number>>(long)r.number);
				case ">>>" -> Value.number((long)l.number >>> (long)r.number);
				default -> Value.UNKNOWN;
			};
		}
		if(expr instanceof TernaryExpr t){
			Value c=eval(t.condition,ctx,depth+1,visited);
			if(c.kind!=Kind.BOOL) return Value.UNKNOWN;
			return eval(c.bool?t.trueExpr:t.falseExpr,ctx,depth+1,visited);
		}
		if(expr instanceof MemberAccessExpr ma){
			return evalMember(ma,ctx,depth,visited);
		}
		return Value.UNKNOWN;
	}
	private static Value evalIdentifier(Identifier id,LintContext ctx,int depth,Set<ASTNode> visited){
		Symbol sym=id.resolvedSymbol;
		if(sym==null&&id.scope!=null) sym=id.scope.resolve(id.value);
		if(sym instanceof FieldSymbol f){
			if(f.hasConstString) return Value.string(f.constStringValue);
			if(f.hasConstValue) return Value.number(f.constValue);
			if(f.declaration instanceof ValueDeclarator d&&d.initializer!=null){
				return eval(d.initializer,ctx,depth+1,visited);
			}
			return Value.UNKNOWN;
		}
		if(sym instanceof VariableSymbol v&&v.declaration instanceof ValueDeclarator d
		   &&d.initializer!=null){
			return eval(d.initializer,ctx,depth+1,visited);
		}
		if(sym instanceof TypeSymbol) return Value.UNKNOWN;
		if(ctx!=null){
			Value raw=ctx.rawConstant(id.value);
			if(raw!=null) return raw;
		}
		return Value.UNKNOWN;
	}
	private static Value evalMember(MemberAccessExpr ma,LintContext ctx,int depth,Set<ASTNode> visited){
		Symbol sym=ma.member==null?null:ma.member.resolvedSymbol;
		if(sym instanceof FieldSymbol f){
			if(f.hasConstString) return Value.string(f.constStringValue);
			if(f.hasConstValue) return Value.number(f.constValue);
			return Value.UNKNOWN;
		}
		if(ctx!=null&&ma.object instanceof Identifier owner&&ma.member!=null){
			TypeSymbol t=ctx.symbols()==null?null:ctx.symbols().getType(owner.value);
			if(t!=null){
				FieldSymbol f=t.staticConsts.get(ma.member.value);
				if(f==null) f=t.staticFields.get(ma.member.value);
				if(f!=null){
					if(f.hasConstString) return Value.string(f.constStringValue);
					if(f.hasConstValue) return Value.number(f.constValue);
				}
			}
		}
		return Value.UNKNOWN;
	}
	private static Value number(String text){
		if(text==null||text.isEmpty()) return Value.UNKNOWN;
		String s=text.replace("_","");
		char last=s.charAt(s.length()-1);
		if(last=='n'||last=='N'||last=='m'||last=='M'){
			// BigInteger / BigDecimal：超出普通数值范围，不参与恒真/恒假判断
			return Value.UNKNOWN;
		}
		boolean floating=last=='f'||last=='F'||last=='d'||last=='D'||s.indexOf('.')>=0
						 ||s.indexOf('e')>=0||s.indexOf('E')>=0;
		if(last=='l'||last=='L') s=s.substring(0,s.length()-1);
		try{
			if(floating){
				if(last=='f'||last=='F'||last=='d'||last=='D') s=s.substring(0,s.length()-1);
				return Value.number(Double.parseDouble(s));
			}
			boolean neg=s.startsWith("-");
			String body=neg?s.substring(1):s;
			int radix=10;
			if(body.startsWith("0x")||body.startsWith("0X")){
				radix=16;
				body=body.substring(2);
			}
			else if(body.startsWith("0b")||body.startsWith("0B")){
				radix=2;
				body=body.substring(2);
			}
			else if(body.startsWith("0o")||body.startsWith("0O")){
				radix=8;
				body=body.substring(2);
			}
			long v=Long.parseLong(body,radix);
			return Value.number(neg?-v:v);
		}catch(Exception e){
			return Value.UNKNOWN;
		}
	}
	private static String stringOf(Value v){
		return switch(v.kind){
			case STRING -> v.string;
			case BOOL -> Boolean.toString(v.bool);
			case NUMBER -> v.toString();
			case NULL -> "null";
			case UNKNOWN -> "?";
		};
	}
	private static boolean equalsValue(Value a,Value b){
		if(a.kind==Kind.NULL||b.kind==Kind.NULL) return a.kind==b.kind;
		if(a.kind!=b.kind) return false;
		return switch(a.kind){
			case BOOL -> a.bool==b.bool;
			case NUMBER -> a.number==b.number;
			case STRING -> a.string.equals(b.string);
			default -> false;
		};
	}
	public enum Kind{
		BOOL,
		NUMBER,
		STRING,
		NULL,
		UNKNOWN
	}
	public static final class Value{
		public static final Value UNKNOWN=new Value(Kind.UNKNOWN,false,0,"");
		public final Kind kind;
		public final boolean bool;
		public final double number;
		public final String string;
		private Value(Kind kind,boolean bool,double number,String string){
			this.kind=kind;
			this.bool=bool;
			this.number=number;
			this.string=string==null?"":string;
		}
		public static Value bool(boolean b){return new Value(Kind.BOOL,b,0,"");}
		public static Value number(double n){return new Value(Kind.NUMBER,false,n,"");}
		public static Value string(String s){return new Value(Kind.STRING,false,0,s);}
		public static Value nullValue(){return new Value(Kind.NULL,false,0,"");}
		public boolean isKnown(){return kind!=Kind.UNKNOWN;}
		@Override
		public String toString(){
			return switch(kind){
				case BOOL -> Boolean.toString(bool);
				case NUMBER -> number==Math.rint(number)&&!Double.isInfinite(number)
						?Long.toString((long)number):Double.toString(number);
				case STRING -> '"'+string+'"';
				case NULL -> "null";
				case UNKNOWN -> "?";
			};
		}
	}
}
