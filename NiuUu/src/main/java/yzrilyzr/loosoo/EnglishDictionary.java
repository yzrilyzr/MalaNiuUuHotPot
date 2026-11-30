package yzrilyzr.loosoo;
import java.io.BufferedReader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 外部英文词典（韦伯斯特新世界大学词典，约 12 万词条）。
 * <p>
 * 运行期按相对目录加载：{@code ./res/dictionary-en.txt}。也支持：
 * <ul>
 *   <li>{@code -Dmala.lint.dictionary=...} 指定路径；</li>
 *   <li>从工作目录向上找 {@code res/dictionary-en.txt}；</li>
 *   <li>从编译器 class/jar 所在目录向上找 {@code res/dictionary-en.txt}。</li>
 * </ul>
 * 词典文件里的所有英文单词都作为参考：逐行扫描词条与释义，统一小写后去重直接放进
 * {@code Set}；拼写检查只拿它判断“这个词在词典里出现过”，近似建议仍用内置的常见
 * 编程英语词表（避免专名/冷僻词产生奇怪建议）。
 * 加载失败时退回 {@link TypoCheck} 内置的小词典，不影响 Lint 可用性。
 */
public final class EnglishDictionary{
	private static final Pattern TOKEN=Pattern.compile("[A-Za-z][A-Za-z'’\\-]*");
	private static final AtomicBoolean loading=new AtomicBoolean(false);
	private static final Object LOAD_LOCK=new Object();
	private static volatile Map<Character,List<String>> byFirst;
	private static volatile Set<String> words;
	private static volatile Path loadedPath;
	private EnglishDictionary(){}
	public static boolean isLoaded(){
		return words!=null;
	}
	public static int size(){
		Set<String> w=words;
		return w==null?0:w.size();
	}
	public static Path loadedPath(){
		return loadedPath;
	}
	/**
	 * 在后台加载一次；LSP 初始化时调用，避免第一次 didChange 卡住。
	 */
	public static void preloadAsync(){
		if(words!=null||!loading.compareAndSet(false,true)) return;
		Thread t=new Thread(()->{
			try{
				synchronized(LOAD_LOCK){
					if(words==null) load();
				}
			}finally{
				loading.set(false);
			}
		},"LoOsOo-Dictionary");
		t.setDaemon(true);
		t.start();
	}
	private static void load(){
		Path path=resolve();
		if(path==null){
			words=Set.of();
			byFirst=Map.of();
			return;
		}
		Set<String> set=new HashSet<>(1<<18);
		Map<Character,List<String>> map=new HashMap<>();
		try(BufferedReader reader=Files.newBufferedReader(path,StandardCharsets.UTF_8)){
			String line;
			while((line=reader.readLine())!=null){
				// 词条 + 释义里的所有英文词都算参考词；统一小写后去重。
				Matcher m=TOKEN.matcher(line);
				while(m.find()){
					String token=m.group();
					addToken(token,set,map);
					// hyphenated word: look-up, look up
					if(token.indexOf('-')>=0){
						for(String part: token.split("-")) addToken(part,set,map);
					}
				}
			}
			loadedPath=path;
		}catch(Exception e){
			// 词典只是增强，失败时保持空集合，TypoCheck 继续用内置词典
			loadedPath=null;
		}
		for(Map.Entry<Character,List<String>> e: map.entrySet()){
			e.setValue(Collections.unmodifiableList(e.getValue()));
		}
		byFirst=Collections.unmodifiableMap(map);
		words=Collections.unmodifiableSet(set);
	}
	private static Path resolve(){
		List<File> candidates=new ArrayList<>();
		String override=System.getProperty("mala.lint.dictionary");
		if(override!=null&&!override.isBlank()) candidates.add(new File(override));
		String userDir=System.getProperty("user.dir",".");
		File cwd=new File(userDir).getAbsoluteFile();
		candidates.add(new File(cwd,"res/dictionary-en.txt"));
		candidates.add(new File("res/dictionary-en.txt").getAbsoluteFile());
		for(File d=cwd;d!=null;d=d.getParentFile()){
			candidates.add(new File(d,"res/dictionary-en.txt"));
		}
		try{
			File code=new File(EnglishDictionary.class.getProtectionDomain()
													  .getCodeSource().getLocation().toURI()).getAbsoluteFile();
			File d=code.isDirectory()?code:code.getParentFile();
			for(int i=0;i<5&&d!=null;i++,d=d.getParentFile()){
				candidates.add(new File(d,"res/dictionary-en.txt"));
			}
		}catch(Exception ignored){
		}
		// 用户给出的实际部署位置；目录存在时作为最后兜底。
		candidates.add(new File("D:/MalaLang/compiler/res/dictionary-en.txt"));
		for(File f: candidates){
			try{
				if(f.isFile()&&f.length()>1024) return f.toPath();
			}catch(Exception ignored){
			}
		}
		return null;
	}
	private static void addToken(String raw,Set<String> set,Map<Character,List<String>> map){
		if(raw==null) return;
		String token=raw.toLowerCase(Locale.ROOT);
		// 所有格 / 复数撇号：Webster's -> webster
		if(token.endsWith("'s")||token.endsWith("’s")){
			token=token.substring(0,token.length()-2);
		}
		token=token.replace("’","'");
		if(token.isEmpty()) return;
		for(int i=0;i<token.length();i++){
			char c=token.charAt(i);
			if(!(c>='a'&&c<='z')&&c!='\''&&c!='-') return;
		}
		if(set.add(token)){
			map.computeIfAbsent(token.charAt(0),k->new ArrayList<>()).add(token);
		}
	}
	/**
	 * CLI / 独立 Lint 使用：同步加载；若后台已在加载则等它完成。
	 */
	public static void preloadBlocking(){
		if(words!=null) return;
		synchronized(LOAD_LOCK){
			if(words==null) load();
		}
	}
	public static boolean contains(String word){
		if(word==null) return false;
		Set<String> w=words;
		return w!=null&&w.contains(word.toLowerCase(Locale.ROOT));
	}
	/**
	 * 在外部词典里找拼写建议。只比较首字母相同、长度差不超过 maxDistance 的词，
	 * 12 万词条下仍只扫一个首字母桶。
	 */
	public static String suggest(String word,int maxDistance){
		Map<Character,List<String>> map=byFirst;
		if(map==null||word==null||word.isEmpty()) return null;
		String lower=word.toLowerCase(Locale.ROOT);
		List<String> bucket=map.get(lower.charAt(0));
		if(bucket==null) return null;
		String best=null;
		int bestDistance=Integer.MAX_VALUE;
		for(String candidate: bucket){
			if(Math.abs(candidate.length()-lower.length())>maxDistance) continue;
			int d=LintAstUtil.editDistance(lower,candidate);
			if(d>0&&d<=maxDistance&&d<bestDistance){
				bestDistance=d;
				best=candidate;
			}
		}
		return best;
	}
}
