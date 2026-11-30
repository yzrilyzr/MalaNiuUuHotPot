package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.*;

/**
 * 可能的拼写错误：把标识符按 CamelCase / snake_case 拆成单词，查
 * {@code ./res/dictionary-en.txt}（韦伯斯特词典，约 12 万词条）+ 内置小词典。
 * <p>
 * 只报告“能找到距离 1 的近似单词”的拼写（例如 lenght → length、recieve → receive），
 * 不认识的领域词、缩写直接忽略，避免输出大量噪音。
 */
public final class TypoCheck implements LintCheck{
	private static final Set<String> WORDS=words(
			"abstract access account action active adapter add address after again age aggregate all "+
			"allocate allow alpha already also always amount analysis analyze angle animal annotation "+
			"anonymous append application apply archive area argument array arrow assert assign "+
			"assignment async attribute audio auto available average axis back background backup bad "+
			"balance base basic batch before begin behavior below best between binary bind binding bit "+
			"black blank block blue board body bool boolean border bottom bound box branch break bright "+
			"buffer build builder button byte cache calculate call callback camera cancel canvas capacity "+
			"capture card case cast catch cause cell center chain change channel char character check "+
			"child choice circle class clean clear click client clock clone close code collection color "+
			"column command comment common compare compiler complete component compute condition config "+
			"connect console constant constructor consume contact contain content context continue "+
			"control convert copy core count counter create current custom data database date debug "+
			"decimal decode default define delay delete depth describe description design destroy detail "+
			"detect device digit dimension direct directory dirty disable display distance divide document "+
			"double down draw driver dump dynamic each edge edit element empty enable encode end engine "+
			"enter entity entry enum environment equal error escape event example exception exchange "+
			"execute exit expand expect export expression extend extension external extra factory fail "+
			"false field file fill filter final find first fixed flag flat float flow focus folder font "+
			"force format forward frame free frequency from front full function game generate get global "+
			"glyph good graph green grid group grow guard handle handler hash head height help hidden high "+
			"highlight hint history hit host hour hover icon id identity ignore image immediate import "+
			"index info init inline inner input insert instance integer int interface internal invalid "+
			"item iterate iterator job join keep key keyword label lambda language large last layer "+
			"layout lazy left length level library light limit line link list listen load local location "+
			"lock log logic login long loop low main make manage manager map margin mark mask match math "+
			"max maximum member memory menu merge message method middle min minimum mode model modify "+
			"module mouse move multiple name native need negative network new next node none normal note "+
			"null number object offset old open operation operator option order origin output override "+
			"owner pack package page pair panel param parameter parent parse part pass path pattern pause "+
			"payload peer percent perform period permission pixel place plain platform play plot point "+
			"pointer pool position positive power press previous primary print priority private process "+
			"produce product profile program progress property protect provider public pull push query "+
			"queue quick radius random range rate ratio read reader ready real receive record rectangle "+
			"red reduce reference refresh region register remove render repeat replace report request "+
			"require reset resize resolve resource response result return reverse right root rotate round "+
			"row rule run runtime safe sample save scale scan scene schedule screen script scroll search "+
			"second section seed select self send sequence serial serve server session set setting shadow "+
			"shape share short show side signal sign simple single size skip sleep slice slide small smooth "+
			"snapshot socket solid source space span speed split stack stage standard start state statement "+
			"static status step stop storage store stream string struct style success sum support surface "+
			"switch symbol sync system tab table tag target task team template test text texture theme "+
			"thread threshold time timeout title token tool top total touch trace track transform tree "+
			"trigger true try type unbox unit unload update upload upper url use user util valid validate "+
			"value variable vector version vertical view virtual visible void volume wait warning watch "+
			"weight white width window with word work worker wrap write writer zoom "+
			// 常见缩写 / 领域词
			"arg args buf cfg ctx dst src ptr ref ret res tmp msg err len idx num str obj val vals "+
			"arr mid sort cost ins sub dist adj peek iter rec vec iface project scoped non "+
			"bark rect cached greet quack robot doubled "+
			"api uri json xml http https sql db vm cpu gpu os fs img px xy xyz rgb rgba ascii utf base64 "+
			"mala niuuu loosoo hotpot vmm vsym blp vtable classmeta rodata rwdata zidata bytecode "+
			"desugar mangle sret npe ttl fifo lifo crc uuid sha md aes gcm rsa jit aot ir ast lsp "+
			"semantic token lexer parser linker loader codegen alloc dealloc malloc calloc realloc "+
			"struct enum const var fn func method field param generic template instance monomorph "+
			"closure capture capturelist lambda pointer reference value type cast box unbox boxing "+
			"unboxing nullable weak strong atomic thread pool task queue async await promise future");
	private static final Set<String> ABBREVIATIONS=Set.of(
			"id","idx","len","max","min","num","str","obj","ptr","ref","src","dst","buf","cfg","ctx",
			"arg","args","val","vals","res","ret","tmp","msg","err","io","ui","api","url","uri",
			"json","xml","http","https","sql","db","vm","cpu","gpu","os","fs","img","px","xy",
			"rgb","rgba","ascii","utf","mala","niuuu","loosoo","hotpot","vmm","vsym","blp");
	private static Set<String> words(String s){
		Set<String> out=new HashSet<>();
		for(String w: s.trim().split("\\s+")){
			if(!w.isEmpty()) out.add(w.toLowerCase(Locale.ROOT));
		}
		return Collections.unmodifiableSet(out);
	}
	@Override
	public String name(){
		return "typo";
	}
	@Override
	public void run(LintContext ctx){
		Set<String> checked=new HashSet<>();
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			String file=root.sourceName==null?"":root.sourceName;
			LintAstUtil.walk(root,node->{
				DeclName d=declName(node);
				if(d==null||d.name==null) return;
				if(LintAstUtil.isSyntheticName(d.name)||LintAstUtil.isOperatorName(d.name)) return;
				if(!checked.add(file+"\u0000"+d.name)) return;
				String bad=findMisspelling(d.name,ctx.config.typoMaxDistance);
				if(bad!=null){
					ctx.report(d.node,LintRule.TYPO,
							   "标识符 '"+d.name+"' 里的 '"+bad+"' 可能拼写错误，建议检查为 '"
							   +suggest(bad,ctx.config.typoMaxDistance)+"'");
				}
			});
		}
	}
	private static DeclName declName(ASTNode node){
		if(node instanceof ClassDecl c&&c.name!=null) return new DeclName(c.name.name.value,c.name.name);
		if(node instanceof StructDecl s&&s.name!=null) return new DeclName(s.name.name.value,s.name.name);
		if(node instanceof InterfaceDecl i&&i.name!=null) return new DeclName(i.name.name.value,i.name.name);
		if(node instanceof EnumDecl e&&e.name!=null) return new DeclName(e.name.value,e.name);
		if(node instanceof TypeAlias a&&a.source!=null&&a.source.name!=null) return new DeclName(a.source.name.value,a.source.name);
		if(node instanceof FunctionDecl f&&f.name!=null) return new DeclName(f.name.value,f.name);
		if(node instanceof ConstructorFuncDecl c&&c.name!=null) return new DeclName(c.name.value,c.name);
		if(node instanceof ValueDeclarator d&&d.name!=null) return new DeclName(d.name.value,d.name);
		if(node instanceof Parameter p&&p.name!=null) return new DeclName(p.name.value,p.name);
		if(node instanceof ImportIdentifier ii){
			Identifier id=ii.asName!=null?ii.asName:ii.fromName;
			if(id!=null) return new DeclName(id.value,id);
		}
		return null;
	}
	private static String findMisspelling(String name,int maxDistance){
		for(String word: splitWords(name)){
			// 太短的词多半是循环变量/领域缩写（Tpl、Impl、tmax…），不参与拼写检查
			if(word.length()<5) continue;
			if(word.matches("\\d+")) continue;
			if(ABBREVIATIONS.contains(word.toLowerCase())) continue;
			if(isKnown(word)) continue;
			String suggestion=suggest(word,maxDistance);
			if(suggestion!=null) return word;
		}
		return null;
	}
	private static String suggest(String word,int maxDistance){
		String lower=word.toLowerCase(Locale.ROOT);
		// 建议只用内置的“常见编程英语”词表：外部韦伯词典里冷僻词/专名太多，
		// 拿它做近似匹配会把 collatz、deleg 这类领域名建议成 collat、dele。
		char first=lower.charAt(0);
		String best=null;
		int bestDist=Integer.MAX_VALUE;
		for(String candidate: WORDS){
			if(candidate.isEmpty()||candidate.charAt(0)!=first) continue;
			if(Math.abs(candidate.length()-lower.length())>maxDistance) continue;
			int d=LintAstUtil.editDistance(lower,candidate);
			if(d>0&&d<=maxDistance&&d<bestDist){
				bestDist=d;
				best=candidate;
			}
		}
		return best;
	}
	private static List<String> splitWords(String name){
		List<String> out=new ArrayList<>();
		for(String part: name.split("_+")){
			if(part.isEmpty()) continue;
			int start=0;
			for(int i=1;i<part.length();i++){
				char prev=part.charAt(i-1);
				char cur=part.charAt(i);
				boolean boundary=Character.isLowerCase(prev)&&Character.isUpperCase(cur)
								 ||Character.isLetter(prev)&&Character.isDigit(cur);
				if(boundary){
					out.add(part.substring(start,i));
					start=i;
				}
			}
			out.add(part.substring(start));
		}
		return out;
	}
	private static boolean isKnown(String word){
		String lower=word.toLowerCase(Locale.ROOT);
		if(WORDS.contains(lower)||ABBREVIATIONS.contains(lower)) return true;
		if(EnglishDictionary.contains(lower)) return true;
		// 常见复数 / 时态 / 派生
		for(String suffix: List.of("s","es","ed","ing","er","ly","ers","ies")){
			if(lower.length()>suffix.length()+2&&lower.endsWith(suffix)){
				String stem=lower.substring(0,lower.length()-suffix.length());
				if(WORDS.contains(stem)||WORDS.contains(stem+"e")
				   ||EnglishDictionary.contains(stem)||EnglishDictionary.contains(stem+"e")) return true;
				if(suffix.equals("ies")&&(WORDS.contains(stem+"y")
										  ||EnglishDictionary.contains(stem+"y"))) return true;
			}
		}
		return false;
	}
	private static final class DeclName{
		final String name;
		final ASTNode node;
		DeclName(String name,ASTNode node){
			this.name=name;
			this.node=node;
		}
	}
}
