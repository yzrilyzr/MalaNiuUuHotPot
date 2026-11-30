package yzrilyzr.niuuu.parser;
import java.util.HashMap;
import java.util.Map;

public class OperatorPrecedence{
	private static final Map<String,Integer> precedenceMap=new HashMap<>();
	static{
		// 优先级 1（左结合）
		precedenceMap.put("(",1);
		precedenceMap.put("[",1);
		precedenceMap.put(".",1);
		precedenceMap.put("?.",1);
		// 优先级 2（后置 ++/-- 此处不映射，由语法单独处理）
		// 优先级 3（前置）
		precedenceMap.put("await",3);   // 前置
		precedenceMap.put("++",3);   // 前置
		precedenceMap.put("--",3);   // 前置
		precedenceMap.put("~",3);
		precedenceMap.put("!",3);
		// 优先级 4
		precedenceMap.put("*",4);
		precedenceMap.put("/",4);
		precedenceMap.put("%",4);
		// 优先级 5
		precedenceMap.put("+",5);    // 二元加
		precedenceMap.put("-",5);    // 二元减
		// 优先级 6
		precedenceMap.put("<<",6);
		precedenceMap.put(">>",6);
		precedenceMap.put(">>>",6);
		// 优先级 7
		precedenceMap.put("<",7);
		precedenceMap.put("<=",7);
		precedenceMap.put(">",7);
		precedenceMap.put(">=",7);
		precedenceMap.put("instanceof",7);
		precedenceMap.put("is",7);
		// 优先级 8
		precedenceMap.put("==",8);
		precedenceMap.put("!=",8);
		// 优先级 9
		precedenceMap.put("&",9);
		// 优先级 10
		precedenceMap.put("^",10);
		// 优先级 11
		precedenceMap.put("|",11);
		// 优先级 12
		precedenceMap.put("&&",12);
		// 优先级 13
		precedenceMap.put("||",13);
		// 优先级 14
		precedenceMap.put("?",14);
		precedenceMap.put(":",14);
		// 优先级 15
		precedenceMap.put("=",15);
		precedenceMap.put("+=",15);
		precedenceMap.put("-=",15);
		precedenceMap.put("*=",15);
		precedenceMap.put("/=",15);
		precedenceMap.put("%=",15);
		precedenceMap.put("&=",15);
		precedenceMap.put("^=",15);
		precedenceMap.put("|=",15);
		precedenceMap.put("<<=",15);
		precedenceMap.put(">>=",15);
		precedenceMap.put(">>>=",15);
		precedenceMap.put(":=",15);
		precedenceMap.put("...",16);
	}
	/**
	 * 返回运算符的优先级（数值越小优先级越高）
	 *
	 * @param op 运算符字符串
	 * @return 优先级数字，若未找到返回 -1
	 */
	public static int getPrecedence(String op){
		return precedenceMap.getOrDefault(op,-1);
	}
	/**
	 * 判断运算符是否为右结合
	 *
	 * @param op 运算符字符串
	 * @return 右结合返回 true，左结合返回 false，未找到返回 false
	 */
	public static boolean isRightAssociative(String op){
		// 根据表，优先级14（?:）和15（赋值类）是右结合
		switch(op){
			case "?:":
			case "=":
			case "+=":
			case "-=":
			case "*=":
			case "/=":
			case "%=":
			case "&=":
			case "^=":
			case "|=":
			case "<<=":
			case ">>=":
				return true;
			default:
				return false;
		}
	}
}