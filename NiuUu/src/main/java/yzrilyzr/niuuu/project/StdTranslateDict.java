package yzrilyzr.niuuu.project;
import yzrilyzr.util.Util;

import java.io.File;
import java.util.*;

import static yzrilyzr.util.Util.UTF8;

/**
 * 标准库翻译词典（{@code std.properties}）。
 *
 * <p>编译器把 AST 语法糖（字符串字面量、装箱、for-each、JSON 字面量等）翻译成
 * 标准库调用时，目标类名/方法名不再硬编码，而是从本词典读取。词典由每个项目的
 * {@code mala.json} 的 {@code stdTranslate} 字段指定，附着在本次编译的
 * {@link yzrilyzr.niuuu.symbol.NiuUuSymbolTable} 上，保证多项目并发编译互不串扰。
 *
 * <p>两层失败：
 * <ol>
 *   <li>加载时：{@link #REQUIRED_KEYS} 中任一 key 缺失 → 抛出 {@link StdTranslateException}，
 *       列出所有缺失 key；</li>
 *   <li>使用时：翻译出的目标类在符号表里找不到 → 对应使用点由语义分析报编译错误。</li>
 * </ol>
 */
public class StdTranslateDict{
	// ---- key 常量（所有 AST 语法糖翻译目标的键） ----
	public static final String K_OBJECT_NAME="interface.object.name";
	public static final String K_OBJECT_TO_STRING="interface.object.method.to_string";
	public static final String K_OBJECT_CLONE="interface.object.method.clone";
	public static final String K_CLASS_NAME="class.class.name";
	public static final String K_EXCEPTION_ACCESS_VIOLATION="class.exception.access_violation";
	public static final String K_EXCEPTION_ARITHMETIC="class.exception.arithmetic";
	public static final String K_ARRAY_NAME="class.array.name";
	public static final String K_ARRAY_WRAP_REF="class.array.static_method.wrap_ref";
	public static final String K_ARRAY_FIELD_LENGTH="class.array.field.length";
	public static final String K_STRING_NAME="class.string.name";
	public static final String K_STRING_VALUE_OF="class.string.static_method.value_of";
	public static final String K_STRING_ENCODING_NAME="enum.string_encoding.name";
	public static final String K_STRING_ENCODING_UTF8="enum.string_encoding.member.utf8";
	public static final String K_STRING_BUILDER_NAME="class.string_builder.name";
	public static final String K_STRING_BUILDER_APPEND="class.string_builder.method.append";
	public static final String K_BOX_BYTE="class.boxing.byte.name";
	public static final String K_BOX_SHORT="class.boxing.short.name";
	public static final String K_BOX_CHARACTER="class.boxing.character.name";
	public static final String K_BOX_INTEGER="class.boxing.integer.name";
	public static final String K_BOX_LONG="class.boxing.long.name";
	public static final String K_BOX_FLOAT="class.boxing.float.name";
	public static final String K_BOX_DOUBLE="class.boxing.double.name";
	public static final String K_BOX_BOOLEAN="class.boxing.boolean.name";
	public static final String K_NUMBER_BYTE_VALUE="interface.boxing.number.method.as_byte_value";
	public static final String K_NUMBER_DOUBLE_VALUE="interface.boxing.number.method.as_double_value";
	public static final String K_NUMBER_FLOAT_VALUE="interface.boxing.number.method.as_float_value";
	public static final String K_NUMBER_INT_VALUE="interface.boxing.number.method.as_int_value";
	public static final String K_NUMBER_LONG_VALUE="interface.boxing.number.method.as_long_value";
	public static final String K_NUMBER_SHORT_VALUE="interface.boxing.number.method.as_short_value";
	public static final String K_BIG_INTEGER_NAME="class.big_integer.name";
	public static final String K_BIG_INTEGER_VALUE_OF="class.big_integer.static_method.value_of";
	public static final String K_BIG_DECIMAL_NAME="class.big_decimal.name";
	public static final String K_BIG_DECIMAL_VALUE_OF="class.big_decimal.static_method.value_of";
	public static final String K_REGEX_PATTERN_NAME="class.regex.pattern.name";
	public static final String K_REGEX_PATTERN_COMPILE="class.regex.pattern.static_method.compile";
	public static final String K_ASYNC_TASK_MANAGER_NAME="class.async.task_manager.name";
	public static final String K_ASYNC_GET_GLOBAL="class.async.task_manager.static_method.get_global";
	public static final String K_ASYNC_GET_POOL="class.async.task_manager.static_method.get_pool_by_name";
	public static final String K_ASYNC_POST="class.async.task_manager.method.post";
	public static final String K_ASYNC_FUTURE_NAME="class.async.future.name";
	public static final String K_ASYNC_FUTURE_GET="class.async.future.method.get";
	public static final String K_ITERABLE_NAME="interface.iterable.name";
	public static final String K_ITERABLE_ITERATOR="interface.iterable.method.iterator";
	public static final String K_ITERATOR_NAME="interface.iterator.name";
	public static final String K_ITERATOR_HAS_NEXT="interface.iterator.method.has_next";
	public static final String K_ITERATOR_NEXT="interface.iterator.method.next";
	public static final String K_JSON_OBJECT_NAME="class.json.object.name";
	public static final String K_JSON_OBJECT_PUT="class.json.object.method.put";
	public static final String K_JSON_ARRAY_NAME="class.json.array.name";
	public static final String K_JSON_ARRAY_ADD="class.json.array.method.add";
	/**
	 * 加载时必须全部存在的 key（缺一即报错）。
	 */
	public static final List<String> REQUIRED_KEYS=List.of(
			K_OBJECT_NAME,K_OBJECT_TO_STRING,K_OBJECT_CLONE,K_CLASS_NAME,
			K_EXCEPTION_ACCESS_VIOLATION,K_EXCEPTION_ARITHMETIC,
			K_ARRAY_NAME,K_ARRAY_WRAP_REF,K_ARRAY_FIELD_LENGTH,
			K_STRING_NAME,K_STRING_VALUE_OF,
			K_STRING_ENCODING_NAME,K_STRING_ENCODING_UTF8,
			K_STRING_BUILDER_NAME,K_STRING_BUILDER_APPEND,
			K_BOX_BYTE,K_BOX_SHORT,K_BOX_CHARACTER,K_BOX_INTEGER,K_BOX_LONG,K_BOX_FLOAT,K_BOX_DOUBLE,K_BOX_BOOLEAN,
			K_NUMBER_BYTE_VALUE,K_NUMBER_DOUBLE_VALUE,K_NUMBER_FLOAT_VALUE,
			K_NUMBER_INT_VALUE,K_NUMBER_LONG_VALUE,K_NUMBER_SHORT_VALUE,
			K_BIG_INTEGER_NAME,K_BIG_INTEGER_VALUE_OF,K_BIG_DECIMAL_NAME,K_BIG_DECIMAL_VALUE_OF,
			K_REGEX_PATTERN_NAME,K_REGEX_PATTERN_COMPILE,K_ASYNC_TASK_MANAGER_NAME,K_ASYNC_GET_GLOBAL,K_ASYNC_GET_POOL,
			K_ASYNC_POST,K_ASYNC_FUTURE_NAME,K_ASYNC_FUTURE_GET,
			K_ITERABLE_NAME,K_ITERABLE_ITERATOR,K_ITERATOR_NAME,K_ITERATOR_HAS_NEXT,K_ITERATOR_NEXT,
			K_JSON_OBJECT_NAME,K_JSON_OBJECT_PUT,K_JSON_ARRAY_NAME,K_JSON_ARRAY_ADD);
	private final Map<String,String> entries;
	private final String source;
	private StdTranslateDict(Map<String,String> entries,String source){
		this.entries=Collections.unmodifiableMap(entries);
		this.source=source;
	}
	/**
	 * 从 mala.json 的 stdTranslate 路径加载并校验。
	 */
	public static StdTranslateDict load(String path){
		if(path==null||path.isBlank())
			throw new StdTranslateException("mala.json 缺少 stdTranslate 配置");
		File f=new File(path);
		if(!f.isFile())
			throw new StdTranslateException("stdTranslate 文件不存在: "+path);
		String text=UTF8(Util.read(f));
		Map<String,String> map=new LinkedHashMap<>();
		for(String raw: text.split("\\R")){
			String line=raw.trim();
			if(line.isEmpty()||line.startsWith("#")||line.startsWith("!")) continue;
			int eq=line.indexOf('=');
			if(eq<0) continue;
			String key=line.substring(0,eq).trim();
			String val=line.substring(eq+1).trim();
			if(!key.isEmpty()) map.put(key,val);
		}
		List<String> missing=new ArrayList<>();
		for(String key: REQUIRED_KEYS) if(!map.containsKey(key)) missing.add(key);
		if(!missing.isEmpty())
			throw new StdTranslateException("stdTranslate 词典缺少 key: "+String.join(", ",missing)
											+" (文件: "+path+")");
		return new StdTranslateDict(map,path);
	}
	/**
	 * 必填项查找：理论上加载时已校验，这里保留兜底。
	 */
	public String req(String key){
		String v=entries.get(key);
		if(v==null||v.isEmpty())
			throw new StdTranslateException("stdTranslate 词典缺少 key: "+key);
		return v;
	}
	/**
	 * 可选项查找（没有则返回 null）。
	 */
	public String opt(String key){
		return entries.get(key);
	}
	/**
	 * 词典源文件路径（诊断用）。
	 */
	public String source(){return source;}
	/**
	 * 词典加载/缺 key 错误。
	 */
	public static final class StdTranslateException extends RuntimeException{
		public StdTranslateException(String msg){super(msg);}
	}
}
