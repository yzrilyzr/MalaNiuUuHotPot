package yzrilyzr.niuuu.lsp;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public enum SemanticTokenType{
	MODULE,
	TYPE,
	CLASS,
	ENUM,
	INTERFACE,
	STRUCT,
	VARIABLE,
	FUNCTION,
	MACRO,
	KEYWORD,
	COMMENT,
	STRING,
	NUMBER,
	REGEXP,
	OPERATOR,
	ANNOTATION,
	LABEL;
	public static List<String> getTypeNames(){
		return Arrays
				.stream(values())
				.map(Enum::name)
				.map(String::toLowerCase)
				.collect(Collectors.toList());
	}
	public int getIndex(){
		return ordinal();
	}
}