package yzrilyzr.niuuu.project;
import yzrilyzr.hotpot.InstructionGenerator;
import yzrilyzr.hotpot.NativeFunctionGenerator;
import yzrilyzr.niuuu.codegen.NiuUuCodeGenerator;
import yzrilyzr.niuuu.codegen.NiuUuObjectGenerator;
import yzrilyzr.niuuu.ir.NiuUuASTToIRChecker;
import yzrilyzr.niuuu.ir.NiuUuIRCodeBlock;
import yzrilyzr.niuuu.ir.NiuUuIRGenerator;
import yzrilyzr.niuuu.ir.NiuUuIRObject;
import yzrilyzr.niuuu.ir.inst.IRInstruction;
import yzrilyzr.niuuu.linker.NiuUuLinker;
import yzrilyzr.niuuu.linker.NiuUuObjectFile;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.semantic.NiuUuSemanticAnalyzer;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.niuuu.symbol.VariableSymbol;
import yzrilyzr.util.Logger;
import yzrilyzr.util.Util;

import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

import static yzrilyzr.util.Util.UTF8;

/**
 * mala项目编译器
 */
public class MalaProjectCompiler{
	// ============================================================
	// 增量编译缓存（两层）
	//   - 模块级内存缓存：同一 JVM 内直接复用导出摘要 + vmm/vsym（IDE/连续构建最快）；
	//   - 模块级磁盘缓存：<project>/out/cache/<name>.{vmm,vsym,export.bin,key}。
	//     导出摘要包含模板声明 AST（稳定序列化），下游可直接实例化，因此命中时
	//     解析/语义/IR/代码生成/链接全部跳过。
	//   - 文件级 AST 缓存：<project>/out/cache/ast/<name>.ast，缓存“解析+前端 lowering”
	//     之后的 AST；模块内容变化时未改动源文件仍可跳过 parse/lowering。
	//   键 = 源码内容 + mala.json + 根项目的指令集/native 表 + 依赖键 + 编译器指纹。
	//   禁用：-Dmala.incremental.disable=true
	// ============================================================
	private static final String CACHE_FORMAT="mala-mod-incremental-3";
	private static final Map<String,MemCacheEntry> memCache=new ConcurrentHashMap<>();
	/**
	 * 批量驱动（如 AutoTest）预置的共享编译产物：key = 项目绝对路径（规范化），
	 * 与增量缓存无关，显式注册后总是命中。用途：一组项目共享同一个依赖（std）
	 * 时只全量编译一次，其余项目直接复用其 vmm/vsym + 导出符号。
	 */
	private static final Map<String,MemCacheEntry> sharedModules=new ConcurrentHashMap<>();

	/** 当前正在编译的项目绝对路径（批量驱动用它把 CompileResult 对回项目）。 */
	private volatile String currentCompilePath;
	/**
	 * 模块编译锁（按项目路径）。同一个模块可能被**同一 JVM 里的多个编译器**同时编译
	 * （并行回归、并行构建）：不加锁的话共享依赖（std）会被 N 个线程各编一遍，
	 * 而且会一起写同一份 {@code out/cache/*.vmm}，读的一方可能拿到半截文件。
	 * 拿到锁之后 {@link #compileWithSymLocked} 会重算增量键并再查一次内存缓存，
	 * 后来的线程直接命中缓存返回。
	 */
	private static final Map<String,Object> projectLocks=new ConcurrentHashMap<>();
	private static String compilerFingerprint;
	// 一个项目及其依赖，它们的指令集和native都是固定的
	public final InstructionGenerator instruction;
	public final NativeFunctionGenerator nativeFunctionGenerator;
	/**
	 * B.14「拓宽隐式、窄化必须显式 cast&lt;T&gt;(x)」的违规登记。
	 * 与 round-trip 一样是"先收集、等所有检查跑完再中断编译"，
	 * 这样一次编译就能拿到全部需要改的位置，而不是改一个报一个。
	 */
	public final java.util.List<String> narrowingViolations=java.util.Collections.synchronizedList(new java.util.ArrayList<>());
	public final Logger logger=new Logger(this);
	public final ExecutorService pool=Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
	/**
	 * 主项目路径（构造参数）。依赖队列按此项目递归展开。
	 */
	private final String rootProjectPath;
	/**
	 * 编译队列：依赖先、主项目最后（拓扑序，禁止循环依赖）。
	 * 元素为项目绝对路径。
	 */
	private final List<String> compileQueue=new ArrayList<>();
	/**
	 * 已编译完成的模块导出摘要（moduleName → 导出符号），
	 * 供依赖它的项目编译时注册跨模块符号。
	 */
	private final List<ModuleExportInfo> builtModules=new ArrayList<>();
	private final Map<String,String> projectKeys=new HashMap<>();
	private final boolean incremental=!Boolean.getBoolean("mala.incremental.disable");
	private final byte[] rootToolchainBytes;
	/**
	 * AST round-trip 自检失败的源文件。round-trip 失败说明**编译器自身**的
	 * 打印/解析不对称（例如 toSource 写漏），继续编译只会产出悄悄少了内容的模块，
	 * 所以等所有源文件都解析、检查完之后直接中断整个编译流程。
	 */
	private final java.util.List<String> roundTripFailures=java.util.Collections.synchronizedList(new java.util.ArrayList<>());
	/**
	 * LoOsOo Lint 可选的编译器内入口（{@code -Dmala.lint=true}）。
	 * <p>
	 * Lint 只产生警告、不改变编译产物；默认关闭，避免正常构建日志被提示淹没。
	 */
	private final boolean lintEnabled=Boolean.parseBoolean(System.getProperty("mala.lint","false"));
	/**
	 * 原始 AST（EarlyLowering 之前），供 Lint 对照分析。
	 */
	private final Map<String,NiuUuASTRoot> lintRawAsts=new ConcurrentHashMap<>();
	/**
	 * 源文件文本，供 Lint 输出源码行。
	 */
	private final Map<String,String> lintSources=new ConcurrentHashMap<>();
	public MalaProjectInfo project;
	private int queuePos=0;
	public MalaProjectCompiler(String projectPath) throws Exception{
		rootProjectPath=new File(projectPath).getAbsolutePath();
		project=new MalaProjectInfo(projectPath);
		logger.setName(project.name);
		instruction=new InstructionGenerator();
		instruction.load(project.instructionFile);
		nativeFunctionGenerator=new NativeFunctionGenerator();
		nativeFunctionGenerator.load(project.nativeFunctionFile);
		// 增量键的公共部分：根项目的指令集/native 表（队列里所有模块共用根配置）
		rootToolchainBytes=readBytesQuietly(project.instructionFile,project.nativeFunctionFile,instruction.cryptoPath(project.instructionFile));
		logger.i("MalaCompiler","项目配置读取成功");
		// 依赖图（拓扑序，循环依赖报错）：依赖先编译，主项目最后
		buildDependencyQueue();
		logger.i("MalaCompiler","依赖队列: "+compileQueue);
	}
	private static byte[] readBytesQuietly(String... paths){
		try(java.io.ByteArrayOutputStream bos=new java.io.ByteArrayOutputStream()){
			for(String p: paths){
				if(p==null) continue;
				File f=new File(p);
				if(f.isFile()) bos.write(Files.readAllBytes(f.toPath()));
			}
			return bos.toByteArray();
		}catch(IOException e){
			return new byte[0];
		}
	}
	private static String sha256(byte[]... chunks){
		try{
			MessageDigest md=MessageDigest.getInstance("SHA-256");
			for(byte[] b: chunks){
				if(b!=null) md.update(b);
			}
			StringBuilder sb=new StringBuilder();
			for(byte b: md.digest()){
				sb.append(Character.forDigit((b>>4)&0xF,16));
				sb.append(Character.forDigit(b&0xF,16));
			}
			return sb.toString();
		}catch(Exception e){
			throw new RuntimeException("增量缓存: SHA-256 不可用",e);
		}
	}
	/**
	 * 编译器自身指纹：classpath 里目录下 .class 的 (路径,大小,时间) + jar 的 (路径,大小,时间)。
	 */
	private static synchronized String compilerFingerprint(){
		if(compilerFingerprint!=null) return compilerFingerprint;
		try{
			MessageDigest md=MessageDigest.getInstance("SHA-256");
			String cp=System.getProperty("java.class.path","");
			for(String entry: cp.split(java.io.File.pathSeparator)){
				if(entry==null||entry.isEmpty()) continue;
				File f=new File(entry);
				if(f.isDirectory()){
					java.util.List<File> files=new ArrayList<>();
					collectFiles(f,files);
					files.sort(java.util.Comparator.comparing(File::getAbsolutePath));
					for(File c: files){
						if(!c.getName().endsWith(".class")) continue;
						md.update(c.getAbsolutePath().getBytes(java.nio.charset.StandardCharsets.UTF_8));
						md.update(Long.toString(c.length()).getBytes());
						md.update(Long.toString(c.lastModified()).getBytes());
					}
				}
				else if(f.isFile()){
					md.update(f.getAbsolutePath().getBytes(java.nio.charset.StandardCharsets.UTF_8));
					md.update(Long.toString(f.length()).getBytes());
					md.update(Long.toString(f.lastModified()).getBytes());
				}
			}
			md.update(CACHE_FORMAT.getBytes());
			StringBuilder sb=new StringBuilder();
			for(byte b: md.digest()){
				sb.append(Character.forDigit((b>>4)&0xF,16));
				sb.append(Character.forDigit(b&0xF,16));
			}
			compilerFingerprint=sb.toString();
		}catch(Exception e){
			compilerFingerprint=CACHE_FORMAT+":unknown";
		}
		return compilerFingerprint;
	}
	private static void collectFiles(File dir,java.util.List<File> out){
		File[] fs=dir.listFiles();
		if(fs==null) return;
		for(File f: fs){
			if(f.isDirectory()) collectFiles(f,out);
			else out.add(f);
		}
	}
	private static String sharedKey(String projectPath){
		if(projectPath==null) return "";
		try{
			return new File(projectPath).getCanonicalPath();
		}catch(IOException e){
			return new File(projectPath).getAbsolutePath();
		}
	}
	/**
	 * 注册一个已编译好的共享模块（供 AutoTest 依赖图复用，避免重复全量编译 std）。
	 * 注册后任何编译器编译到该项目路径时都会直接复用这些产物。
	 */
	public static void registerSharedModule(String projectPath,CompileResult result,ModuleExportInfo export){
		if(result==null||export==null) return;
		sharedModules.put(sharedKey(projectPath),
				new MemCacheEntry("shared",result.vmm,result.vsym,result.dbg,export));
	}
	/** 批量驱动读取：本编译器到目前为止编译/复用的全部模块导出摘要。 */
	public List<ModuleExportInfo> builtModules(){
		return java.util.Collections.unmodifiableList(builtModules);
	}
	/** 批量驱动读取：最近一次 {@link #compileWithSym()} 对应的项目绝对路径。 */
	public String currentCompilePath(){
		return currentCompilePath;
	}
	private static String cacheBaseName(String moduleName){
		return moduleName==null?"module":moduleName.replaceAll("[^A-Za-z0-9_.-]","_");
	}
	/**
	 * 登记一处隐式窄化（B.14）
	 */
	public void reportNarrowing(String where,String from,String to){
		narrowingViolations.add(where+"："+from+" → "+to);
	}
	/**
	 * 解析依赖图并建立编译队列（DFS 后序 = 拓扑序：依赖在前、主项目最后）。
	 * 循环依赖直接中断（malabehavior「禁止循环依赖」）。
	 */
	private void buildDependencyQueue(){
		java.util.Set<String> visiting=new java.util.HashSet<>();
		java.util.Set<String> done=new java.util.HashSet<>();
		collectDeps(rootProjectPath,visiting,done);
	}
	private void collectDeps(String path,java.util.Set<String> visiting,java.util.Set<String> done){
		if(done.contains(path)) return;
		if(visiting.contains(path)){
			throw new RuntimeException("项目依赖存在循环: "+path);
		}
		visiting.add(path);
		MalaProjectInfo info=new MalaProjectInfo(path);
		for(DependenceModuleInfo dep: info.dependencies){
			String depPath=resolveDepPath(path,dep);
			if(depPath==null){
				throw new RuntimeException("依赖无法解析（仅支持 type=file 的本地路径）: "+dep.type+" "+dep.name+"（项目 "+path+"）");
			}
			collectDeps(depPath,visiting,done);
		}
		visiting.remove(path);
		done.add(path);
		compileQueue.add(path);
	}
	/**
	 * 解析依赖路径：file:// 前缀剥掉；相对路径相对父项目目录。
	 * repository/network 类型暂未实现（拉取仓库）→ 返回 null。
	 */
	private String resolveDepPath(String parentProjectPath,DependenceModuleInfo dep){
		if(dep.type!=null&&!dep.type.equals("file")) return null;
		if(dep.path==null) return null;
		String p=dep.path;
		if(p.startsWith("file://")) p=p.substring(7);
		File f=new File(p);
		if(!f.isAbsolute()){
			f=new File(new File(parentProjectPath).getParentFile(),p);
		}
		return f.getAbsolutePath();
	}
	public void shutdown(){
		pool.shutdown();
	}
	public long getNativeFunctionID(String name,int argCount){
		return nativeFunctionGenerator.getID(name,argCount);
	}
	private String incrementalKey(String path,MalaProjectInfo info){
		String cached=projectKeys.get(path);
		if(cached!=null) return cached;
		try{
			MessageDigest md=MessageDigest.getInstance("SHA-256");
			md.update(CACHE_FORMAT.getBytes());
			md.update(compilerFingerprint().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			md.update(rootToolchainBytes);
			// mala.json 原文
			File cfg=new File(path,"mala.json");
			if(cfg.isFile()) md.update(Files.readAllBytes(cfg.toPath()));
			// 源码：按相对路径排序，路径 + 内容
			List<File> files=new ArrayList<>(info.collectSourceFiles());
			files.sort(java.util.Comparator.comparing(File::getAbsolutePath));
			String base=new File(info.srcPath).getAbsolutePath();
			for(File f: files){
				String rel=f.getAbsolutePath().substring(base.length());
				md.update(rel.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				md.update(Files.readAllBytes(f.toPath()));
			}
			// 依赖键（依赖内容变化 → 本模块缓存失效）
			for(DependenceModuleInfo dep: info.dependencies){
				String depPath=resolveDepPath(path,dep);
				if(depPath==null) continue;
				String depKey=projectKeys.get(depPath);
				if(depKey==null){
					MalaProjectInfo depInfo=new MalaProjectInfo(depPath);
					depKey=incrementalKey(depPath,depInfo);
				}
				md.update(dep.name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				md.update(depKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			}
			StringBuilder sb=new StringBuilder();
			for(byte b: md.digest()){
				sb.append(Character.forDigit((b>>4)&0xF,16));
				sb.append(Character.forDigit(b&0xF,16));
			}
			String key=sb.toString();
			projectKeys.put(path,key);
			return key;
		}catch(Exception e){
			throw new RuntimeException("增量缓存: 计算键失败 "+path,e);
		}
	}
	private File cacheDir(String projectPath){
		return new File(new File(projectPath),"out/cache");
	}
	/** 文件级 AST 缓存键：内容 + 编译器指纹 + 工具链 + 配置（AST 缓存只依赖前端 lowering 输入） */
	private String sourceAstKey(String name,String content){
		try{
			MessageDigest md=MessageDigest.getInstance("SHA-256");
			md.update(CACHE_FORMAT.getBytes());
			md.update(compilerFingerprint().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			md.update(rootToolchainBytes);
			md.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			md.update(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			File cfg=new File(new File(project.srcPath).getParent(),"mala.json");
			if(cfg.isFile()) md.update(Files.readAllBytes(cfg.toPath()));
			StringBuilder sb=new StringBuilder();
			for(byte b:md.digest()) sb.append(Character.forDigit((b>>4)&0xF,16)).append(Character.forDigit(b&0xF,16));
			return sb.toString();
		}catch(Exception e){ return null; }
	}
	private File astCacheFile(String name){
		return new File(new File(cacheDir(new File(project.srcPath).getParent().toString()),"ast"),cacheBaseName(name)+".ast");
	}
	private NiuUuASTRoot readAstCache(String name,String key){
		if(!incremental||key==null) return null;
		File f=astCacheFile(name);
		File k=new File(f.getAbsolutePath()+".key");
		try{
			if(!f.isFile()||!k.isFile()) return null;
			if(!new String(Files.readAllBytes(k.toPath()),java.nio.charset.StandardCharsets.UTF_8).trim().equals(key)) return null;
			try(ObjectInputStream in=new ObjectInputStream(new BufferedInputStream(Files.newInputStream(f.toPath())))){
				NiuUuASTRoot root=(NiuUuASTRoot)in.readObject();
				root.setParent(null);   // 反序列化后重建 parent 链
				root.sourceName=name;
				root.isProjectSource=true;
				return root;
			}
		}catch(Exception e){ return null; }
	}
	private void writeAstCache(String name,String key,NiuUuASTRoot root){
		if(!incremental||key==null||root==null) return;
		try{
			File dir=astCacheFile(name).getParentFile();
			if(!dir.isDirectory()&&!dir.mkdirs()) return;
			File f=astCacheFile(name);
			try(ObjectOutputStream out=new ObjectOutputStream(new BufferedOutputStream(Files.newOutputStream(f.toPath())))){
				out.writeObject(root);
			}
			Files.write(new File(f.getAbsolutePath()+".key").toPath(),key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}catch(Exception ignored){}
	}
	private DiskCacheEntry readDiskCache(String projectPath,String moduleName,String key){
		File dir=cacheDir(projectPath);
		File k=new File(dir,cacheBaseName(moduleName)+".key");
		File vmm=new File(dir,cacheBaseName(moduleName)+".vmm");
		File vsym=new File(dir,cacheBaseName(moduleName)+".vsym");
		File dbg=new File(dir,cacheBaseName(moduleName)+".dbg");
		File exp=new File(dir,cacheBaseName(moduleName)+".export.bin");
		try{
			if(!k.isFile()||!vmm.isFile()||!vsym.isFile()||!dbg.isFile()||!exp.isFile()) return null;
			if(!new String(Files.readAllBytes(k.toPath()),java.nio.charset.StandardCharsets.UTF_8).trim().equals(key)) return null;
			byte[] vo=Files.readAllBytes(vmm.toPath());
			byte[] so=Files.readAllBytes(vsym.toPath());
			byte[] do_=Files.readAllBytes(dbg.toPath());
			if(vo.length==0||so.length==0) return null;
			ModuleExportInfo info;
			try(java.io.ObjectInputStream in=new java.io.ObjectInputStream(new java.io.BufferedInputStream(Files.newInputStream(exp.toPath())))){
				info=(ModuleExportInfo)in.readObject();
			}
			return new DiskCacheEntry(vo,so,do_,info);
		}catch(Exception e){
			return null;
		}
	}
	private void writeDiskCache(String projectPath,String moduleName,String key,byte[] vmm,byte[] vsym,byte[] dbg,ModuleExportInfo export){
		try{
			File dir=cacheDir(projectPath);
			if(!dir.isDirectory()&&!dir.mkdirs()) return;
			String base=cacheBaseName(moduleName);
			Files.write(new File(dir,base+".vmm").toPath(),vmm);
			Files.write(new File(dir,base+".vsym").toPath(),vsym);
			if(dbg!=null) Files.write(new File(dir,base+".dbg").toPath(),dbg);
			Files.write(new File(dir,base+".key").toPath(),key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			try(java.io.ObjectOutputStream out=new java.io.ObjectOutputStream(
					new java.io.BufferedOutputStream(Files.newOutputStream(new File(dir,base+".export.bin").toPath())))){
				out.writeObject(export);
			}
		}catch(IOException e){
			logger.i("MalaCompiler","增量缓存写入失败（忽略）: "+e.getMessage());
		}
	}
	/**
	 * .dbg 是辅助调试产物：无论 AutoTest / IDE / 命令行驱动是否主动保存 CompileResult.dbg，
	 * 都在模块项目目录下留一份 <project>/out/debug/<module>.dbg，方便按 module 名反查泄露日志。
	 */
	private void writeDebugFile(String projectPath,String moduleName,byte[] dbg){
		if(dbg==null) return;
		try{
			File dir=new File(new File(projectPath),"out/debug");
			if(!dir.isDirectory()&&!dir.mkdirs()) return;
			Files.write(new File(dir,cacheBaseName(moduleName)+".dbg").toPath(),dbg);
		}catch(IOException e){
			logger.w("MalaCompiler","调试文件写入失败（忽略）: "+e.getMessage());
		}
	}
	private CompileResult cachedResult(String moduleName,byte[] vmm,byte[] vsym,byte[] dbg){
		CompileResult r=new CompileResult();
		r.projectName=moduleName;
		r.vmm=vmm;
		r.vsym=vsym;
		r.dbg=dbg;
		return r;
	}
	public CompileResult compileWithSym() throws Exception{
		if(queuePos>=compileQueue.size()){
			return null;
		}
		// 切换到当前队列项（依赖项目先编译，主项目最后）
		String currentPath=compileQueue.get(queuePos++);
		currentCompilePath=currentPath;
		// 同一模块在并行调用下只允许一个线程在编（见 projectLocks 注释）
		Object lock=projectLocks.computeIfAbsent(currentPath,k->new Object());
		synchronized(lock){
			return compileWithSymLocked(currentPath);
		}
	}
	private CompileResult compileWithSymLocked(String currentPath) throws Exception{
		// CodeUtil.typeNameOf 等静态工具用 ThreadLocal 桥读取本次编译的 stdTranslate
		// 词典：数组语法糖 T[] 的目标类名必须走字典（自定义 std 下是 SharedArray），
		// 不硬编码 "Array"。整个编译期（S1~S6/IR/codegen）都可能有 typeNameOf 调用，
		// 故在此设置，finally 恢复（并发编译各线程独立，互不串扰）。
		return compileWithSymLockedInner(new MalaProjectInfo(currentPath).stdDict,currentPath);
	}
	private CompileResult compileWithSymLockedInner(StdTranslateDict dict,String currentPath) throws Exception{
		project=new MalaProjectInfo(currentPath);
		logger.setName(project.name);
		logger.i("MalaCompiler","开始编译项目 "+project.name+" ("+currentPath+")");
		// ---- 批量驱动预置的共享产物（优先于一切编译）：依赖只全量编译一次 ----
		MemCacheEntry shared=sharedModules.get(sharedKey(currentPath));
		if(shared!=null){
			logger.i("MalaCompiler","[共享] 复用已编译模块: "+project.name+"（跳过解析/语义/IR/代码生成/链接）");
			builtModules.add(shared.info);
			writeDebugFile(currentPath,project.name,shared.dbg);
			return cachedResult(project.name,shared.vmm,shared.vsym,shared.dbg);
		}
		// ---- 模块级增量编译：先算键 ----
		String incKey=null;
		DiskCacheEntry disk=null;
		if(incremental){
			incKey=incrementalKey(currentPath,project);
			MemCacheEntry mem=memCache.get(currentPath);
			if(mem!=null&&incKey.equals(mem.key)){
				logger.i("MalaCompiler","[增量] 命中内存缓存: "+project.name+"（跳过解析/语义/IR/代码生成/链接）");
				builtModules.add(mem.info);
				writeDebugFile(currentPath,project.name,mem.dbg);
				return cachedResult(project.name,mem.vmm,mem.vsym,mem.dbg);
			}
			disk=readDiskCache(currentPath,project.name,incKey);
			if(disk!=null){
				// 模板声明已随导出摘要持久化：缓存命中时无需重新解析/语义分析，
				// 直接把摘要交给下游做模板实例化。
				disk.export.rebuildParents();
				builtModules.add(disk.export);
				memCache.put(currentPath,new MemCacheEntry(incKey,disk.vmm,disk.vsym,disk.dbg,disk.export));
				logger.i("MalaCompiler","[增量] 命中磁盘缓存: "+project.name+"（跳过解析/语义/IR/代码生成/链接）");
				writeDebugFile(currentPath,project.name,disk.dbg);
				return cachedResult(project.name,disk.vmm,disk.vsym,disk.dbg);
			}
		}
		// 依赖摘要：编译前注册（S1 名字解析需要依赖导出符号）
		List<ModuleExportInfo> depInfos=dependencyInfosFor(project);
		// 复用现有的五阶段流程
		List<File> files=project.collectSourceFiles();
		ArrayList<Future<NiuUuASTRoot>> astRootFutures=new ArrayList<>(files.size());
		String srcAbsPath=new File(project.srcPath).getAbsolutePath();
		for(File f: files){
			String str=UTF8(Util.read(f));
			if(Util.isNull(str)) continue;
			String srcName=f.getAbsolutePath().substring(srcAbsPath.length()+1).replace("\\","/");
			if(srcName.endsWith(".mala")){
				srcName=srcName.substring(0,srcName.length()-5);
			}
			astRootFutures.add(pool.submit(new ASTParserTask(srcName,str)));
		}
		ArrayList<NiuUuASTRoot> astRoots=new ArrayList<>(astRootFutures.size());
		for(Future<NiuUuASTRoot> f: astRootFutures){
			astRoots.add(f.get());
		}
		// 编译阶段日志（out/log）：源 AST（解析 + 语法展开后）
		dumpAstLog(currentPath,"1_source_ast.txt",astRoots);
		// 所有源文件的 AST 检查都已结束：round-trip 失败即编译器自身 bug，
		// 此时直接中断整个编译流程（不再悄悄丢掉文件后继续产出模块）。
		if(!roundTripFailures.isEmpty()){
			throw new RuntimeException("AST round-trip 检查失败（编译器自身的 toSource/parser 不对称），已中断编译："+roundTripFailures);
		}
		// malabehavior「源码名称和加载顺序」：各源文件的顶层语句按源码名称字符串升序拼进唯一的
		// _module_load_（AST Lowering 阶段完成，见 NiuUuModuleLoadLowering）。
		// （ASCII/字节序比较，大小写敏感）。文件系统枚举顺序不确定，必须显式排序，
		// 否则多文件的顶层语句执行顺序会随目录顺序变化。
		astRoots.sort((a,b)->{
			String na=a==null||a.sourceName==null?"":a.sourceName;
			String nb=b==null||b.sourceName==null?"":b.sourceName;
			return na.compareTo(nb);
		});
		NiuUuSemanticAnalyzer semantic=new NiuUuSemanticAnalyzer(this,astRoots);
		// 项目依赖：注册依赖模块的导出符号（跨模块调用/类型引用的编译期可见性）
		for(ModuleExportInfo info: depInfos){
			logger.i("MalaCompiler","注册依赖模块导出符号: "+info.moduleName+"（函数 "+info.functions.size()+" / 类型 "+info.types.size()+"）");
			semantic.registerExternalModule(info);
		}
		NiuUuSymbolTable symbolTable=semantic.analyze();
		// 顶层语句降级的结果：合成出来的 `_module_load_`（普通函数）+ 它的宿主源文件
		yzrilyzr.niuuu.semantic.NiuUuModuleLoadLowering moduleLoadPass=semantic.moduleLoadPass();
		// ---------- LoOsOo Lint（可选，只警告） ----------
		if(lintEnabled){
			try{
				yzrilyzr.loosoo.LintReport lintReport=yzrilyzr.loosoo.LoOsOoLinter.lint(astRoots,lintRawAsts,lintSources,symbolTable,
																						semantic.projectScope,project,
																						yzrilyzr.loosoo.LintConfig.fromSystemProperties(),logger);
				java.io.File lintOut=new java.io.File(new java.io.File(currentPath,"out/log"),"lint.txt");
				lintReport.writeTo(lintOut);
				logger.i("LoOsOo","Lint 完成："+lintReport.size()+" 条提示"+"（报告: "+lintOut.getAbsolutePath()+"）");
			}catch(Throwable t){
				logger.w("LoOsOo","Lint 执行失败（已忽略，不影响编译）: "+t);
			}
		}
		dumpSymbolTable(currentPath,"symbol_table.txt",symbolTable);
		// 编译阶段日志（out/log）：lower 后的 AST（语义分析已改写，如 auto 填充）
		dumpAstLog(currentPath,"2_lowered_ast.txt",astRoots);
		// ========== IR 生成 ==========
		logger.i("STEP IR-GEN");
		List<NiuUuIRObject> irObjects=new ArrayList<>();
		for(NiuUuASTRoot root: astRoots){
			if(root==null) continue;
			NiuUuIRGenerator irGen=new NiuUuIRGenerator(this,symbolTable);
			// IR 前置：摘掉纯前端节点（import/export/typealias/modifier/非运行期注解），
			// 修饰符里仍影响代码生成的（public/native/static）转存到 ASTNode.modifierFlags
			yzrilyzr.niuuu.ir.NiuUuASTToIRPrep.prepare(dict,root);
			// IR 合规性检查：语法糖必须全部在 AST Lowering 消掉，IR 只吃"砖块"节点。
			// 传符号表是为了查「这个类型是不是定义了 operator<op>」—— 运算符重载一旦
			// 漏降级（还停在 `a + b` / `x[i]` 形态），就在这里炸，IR 不再现场解析。
			root.visit(new NiuUuASTToIRChecker(symbolTable));
			irObjects.add(irGen.generate(root));
		}
		// 编译阶段日志（out/log）：IR（每源文件一份，含 globals / module load / 函数）
		dumpIrLog(currentPath,"3_ir.txt",irObjects,astRoots);
		// ========== 合并所有 irObject（函数 + 模块加载）==========
		logger.i("STEP IR-GEN-DONE");
		// B.14：所有源文件的 IR 都生成完了，此时才中断 —— 一次给出全部隐式窄化位置
		if(!narrowingViolations.isEmpty()){
			throw new RuntimeException(
					"B.14 隐式窄化（必须写成显式 cast<T>(x)），已中断编译，共 "+narrowingViolations.size()+" 处：\n  "+String.join("\n  ",narrowingViolations));
		}
		Map<String,NiuUuIRCodeBlock> allCodes=new LinkedHashMap<>();
		// 顶层语句已经在 AST Lowering 阶段收进 `_module_load_` 函数（普通函数），
		// 这里只是把各源文件的函数表合到一起，没有"合并模块加载代码块"这一步。
		// 唯一需要单独处理的是**模块入口函数**：它由 Lowering 合成，函数名经过 mangle，
		// 项目层知道它的身份（不是按名字猜），把它排到最后 + 前面插 ClassMeta 自重定位。
		String moduleEntryKey=null;
		NiuUuIRCodeBlock moduleEntryBlock=null;
		if(moduleLoadPass!=null&&moduleLoadPass.moduleLoadFunction()!=null){
			moduleEntryKey=yzrilyzr.niuuu.MangleUtil.mangleFunction(dict,moduleLoadPass.hostRoot(),moduleLoadPass.moduleLoadFunction());
		}
		for(NiuUuIRObject irObj: irObjects){
			for(Map.Entry<String,NiuUuIRCodeBlock> e: irObj.codes.entrySet()){
				if(moduleEntryKey!=null&&moduleEntryKey.equals(e.getKey())){
					moduleEntryBlock=e.getValue();
					continue;
				}
				// ★ ODR：同一模板实例可能被不同 root（如 file:main 与合成 file:null）各发射
				//   一份，且 ARC 完整性不同（走 ensureTemplateInstanceCode0 的带 subst 完整，
				//   走 emitClass 遍历的缺 subst 不完整）。合并时若后者覆盖前者，COMDAT/
				//   functionOffsets 最终指向缺 ARC 的版本 → 元素赋值漏 retain/release（实测
				//   System.arraycopy<AAAA> 2 个对象泄漏 + double free）。这里保留原子操作
				//   （atomicAdd/__rel$obj）更多的那份，保证同名符号只有一份且 ARC 完整。
				NiuUuIRCodeBlock prev=allCodes.get(e.getKey());
				if(prev!=null&&arcScore(prev)>arcScore(e.getValue())) continue;
				allCodes.put(e.getKey(),e.getValue());
			}
		}
		if(moduleEntryBlock!=null){
			// B.16：类型元数据加载期自重定位（rodata 内部指针无法由 VM 重定位，
			// 必须最先执行 —— 任何顶层语句/构造对象之前 ClassMeta 就得是完整的）
			List<IRInstruction> metaInit=yzrilyzr.niuuu.ir.ClassMetaInit.build(symbolTable,dependencyTypeNames());
			if(!metaInit.isEmpty()){
				moduleEntryBlock.irInstructions.addAll(0,metaInit);
			}
			// 异常链初始化（tls[0]=0）在 metaInit 之后、任何顶层语句/调用之前，
			// 必须最先 —— TLS 未初始化（debug 0xcc 填充）会被 IRExcPush/trap 当成链顶。
			moduleEntryBlock.irInstructions.addAll(0,java.util.List.of(new yzrilyzr.niuuu.ir.inst.IRExcInit()));
			allCodes.put(moduleEntryKey,moduleEntryBlock);
		}
		// 模块级异常分发入口（trap_entry）：THROW/硬件故障统一跳到这里的固定段。
		// 链空（无捕获者）时 HALT 退出 dispatch —— 不抛宿主异常，语义=结束执行。
		NiuUuIRCodeBlock trapBlock=new NiuUuIRCodeBlock();
		trapBlock.functionName="_trap_dispatch_";
		// 硬件异常对象化的类型名从符号表查：自定义 std / 库工程可能没有这些类型，
		// 此时传 null，codegen 跳过对象化（handler 收到原始 HW_MARKER 打包值）。
		String avT=yzrilyzr.niuuu.ir.RuntimeTypes.ACCESS_VIOLATION_EXCEPTION;
		String dvT=yzrilyzr.niuuu.ir.RuntimeTypes.ARITHMETIC_EXCEPTION;
		if(symbolTable.getType(avT)==null) avT=null;
		if(symbolTable.getType(dvT)==null) dvT=null;
		trapBlock.irInstructions.add(new yzrilyzr.niuuu.ir.inst.IRExcDispatch(avT,dvT));
		allCodes.put("_trap_dispatch_",trapBlock);
		// ========== 代码生成 ==========
		logger.i("STEP CODEGEN");
		NiuUuCodeGenerator codeGen=new NiuUuObjectGenerator(this);
		ArrayList<NiuUuObjectFile> objectFiles=new ArrayList<>();
		for(Map.Entry<String,NiuUuIRCodeBlock> e: allCodes.entrySet()){
			String funcName=e.getKey();
			NiuUuIRCodeBlock block=e.getValue();
			block.functionName=funcName;
			NiuUuObjectFile obj=codeGen.generate(block);
			if(obj.code.length>0){
				objectFiles.add(obj);
			}
		}
		// ========== 链接 ==========
		logger.i("STEP LINK");
		NiuUuLinker linker=new NiuUuLinker(this,objectFiles,symbolTable);
		// 模块入口 = 顶层语句降级合成的那个函数（链接器按**身份**取入口点与导出名，
		// 不在 IR/链接器里按函数名字面量猜）
		linker.setModuleEntryFunction(moduleEntryKey);
		CompileResult result=new CompileResult();
		result.projectName=project.name;
		result.vmm=linker.link();
		result.vsym=linker.buildSymFile();
		result.dbg=linker.buildDebugFile();
		logger.i("链接完成: vmm="+result.vmm.length+" 字节, vsym="+result.vsym.length+" 字节, dbg="+(result.dbg==null?0:result.dbg.length)+" 字节");
		writeDebugFile(currentPath,project.name,result.dbg);
		// 编译阶段日志（out/log）：字节码 hex（加密前的明文 code / ro / rw 段）
		dumpHexLog(currentPath,"4_bytecode.txt",linker.getPlainCode(),linker.getPlainRodata(),linker.getPlainRwdata());
		// 提取本模块导出摘要（供依赖它的项目编译时注册）
		ModuleExportInfo info=ModuleExportInfo.extract(symbolTable);
		builtModules.add(info);
		logger.i("MalaCompiler","模块导出摘要: "+info.moduleName+"（函数 "+info.functions.size()+" / 类型 "+info.types.size()+"）");
		if(incremental){
			writeDiskCache(currentPath,project.name,incKey,result.vmm,result.vsym,result.dbg,info);
			memCache.put(currentPath,new MemCacheEntry(incKey,result.vmm,result.vsym,result.dbg,info));
			logger.i("MalaCompiler","[增量] 已写入缓存: "+cacheDir(currentPath));
		}
		return result;
	}
	/**
	 * 当前项目声明的依赖 → 已编译模块摘要（依赖先编译，所以此时全部可用）。
	 */
	private List<ModuleExportInfo> dependencyInfosFor(MalaProjectInfo info){
		List<ModuleExportInfo> out=new ArrayList<>();
		for(DependenceModuleInfo dep: info.dependencies){
			if(dep.name==null){
				throw new RuntimeException("[依赖] mala.json 声明了没有 name 的依赖");
			}
			ModuleExportInfo found=null;
			for(ModuleExportInfo m: builtModules){
				if(dep.name.equals(m.moduleName)){
					found=m;
					break;
				}
			}
			// C-182：依赖已声明但找不到导出摘要 → 编译错误。
			// 以前静默跳过，后续符号解析失败离根因很远，或被别的兜底错绑。
			if(found==null){
				throw new RuntimeException("[依赖] 模块 "+info.name+" 声明依赖 "+dep.name+" 的导出摘要不可用（依赖未编译成功或 moduleName 不匹配）");
			}
			out.add(found);
		}
		return out;
	}
	/**
	 * AST 日志：每源文件一段，JSON（toJson）+ 恢复源码（toSource），与 printAST 一致。
	 */
	private void dumpAstLog(String projectPath,String name,java.util.List<NiuUuASTRoot> roots){
		// 验收提速开关：默认关闭（行为不变）；NIUUU_SKIP_LOG=1 时跳过调试日志
		// 序列化（toJson+toSource 对 std 全量 AST 开销极大）。不参与语义，仅影响 out/log。
		if("1".equals(System.getenv("NIUUU_SKIP_LOG"))) return;
		StringBuilder sb=new StringBuilder();
		for(NiuUuASTRoot r: roots){
			if(r==null) continue;
			sb.append("==================== file: ").append(r.sourceName).append(" ====================\n");
			sb.append(r.toJson().toJson()).append("\n\n");
			sb.append(r.toSource(new ToSourceConfig(),0)).append("\n\n");
		}
		writeLogFile(logDir(projectPath),name,sb.toString());
	}
	private void dumpSymbolTable(String projectPath,String name,NiuUuSymbolTable symbolTable){
		if("1".equals(System.getenv("NIUUU_SKIP_LOG"))) return;
		writeLogFile(logDir(projectPath),name,symbolTable.toJson().toString());
	}
	/**
	 * IR 日志：每源文件一段（irObjects 与 astRoots 同序，用 astRoots 的 sourceName 标注）。
	 */
	/** IR code 的 ARC 原子操作数（用于同名模板实例合并时保留完整版本）。 */
	private static int arcScore(NiuUuIRCodeBlock cb){
		if(cb==null||cb.irInstructions==null) return 0;
		int n=0;
		for(yzrilyzr.niuuu.ir.inst.IRInstruction i: cb.irInstructions){
			String s=i.toString();
			if(s.contains("atomicAdd")||s.contains("__rel$obj")) n++;
		}
		return n;
	}
	private void dumpIrLog(String projectPath,String name,java.util.List<NiuUuIRObject> irs,java.util.List<NiuUuASTRoot> roots){
		if("1".equals(System.getenv("NIUUU_SKIP_LOG"))) return;
		StringBuilder sb=new StringBuilder();
		for(int i=0;i<irs.size();i++){
			NiuUuIRObject o=irs.get(i);
			if(o==null) continue;
			String srcName=(i<roots.size()&&roots.get(i)!=null)?roots.get(i).sourceName:"?";
			sb.append("==================== file: ").append(srcName).append(" ====================\n");
			sb.append(o).append("\n");
		}
		writeLogFile(logDir(projectPath),name,sb.toString());
	}
	/**
	 * 已编译依赖模块的类型名集（模块名 → 该模块符号表里的全部顶层类型名）。
	 * <p>
	 * 链接器 / 元数据生成用它判定"定义模块是否真的生成某个类型"：模板实例化
	 * （如 {@code Array<CopyBox>}）的元数据归属要看定义模块（std）有没有该类型——
	 * std 不认识 {@code CopyBox} 就永远不会实例化它，此时使用模块必须本地生成 COMDAT
	 * 副本而不是 import 一个不存在的导出（否则 VM resolveImports 失败）。
	 */
	public java.util.Map<String,java.util.Set<String>> dependencyTypeNames(){
		java.util.Map<String,java.util.Set<String>> out=new java.util.LinkedHashMap<>();
		for(ModuleExportInfo m: builtModules){
			out.put(m.moduleName,new java.util.HashSet<>(m.types.keySet()));
		}
		return out;
	}
	/**
	 * 字节码 hex 日志：链接后 vmm 整文件是 AES-GCM 加密的（密文没有阅读价值），
	 * 这里输出**加密前**的明文段：code / rodata / rwdata，每段一段，hexdump -C 风格。
	 */
	private void dumpHexLog(String projectPath,String name,byte[] code,byte[] rodata,byte[] rwdata){
		StringBuilder sb=new StringBuilder();
		appendHexSegment(sb,"code 段（明文，加密前）",code);
		appendHexSegment(sb,"ro 段（明文，加密前）",rodata);
		appendHexSegment(sb,"rw 段（明文，加密前）",rwdata);
		writeLogFile(logDir(projectPath),name,sb.toString());
	}
	private void writeLogFile(File dir,String name,String content){
		try{
			java.nio.file.Files.write(new File(dir,name).toPath(),content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}catch(java.io.IOException e){
			logger.w("MalaCompiler","写编译日志失败: "+name+"（"+e.getMessage()+"）");
		}
	}
	// ============================================================
	// 编译阶段日志（out/log）
	// 每个阶段一个独立文本文件：源 AST / lower 后 AST / IR / 字节码 hex。
	// 按当前编译的项目路径写 <项目>/out/log/，依赖项目（如 std）各自写自己的。
	// 写日志失败只警告不中断编译（日志是辅助调试产物）。
	// ============================================================
	private File logDir(String projectPath){
		File dir=new File(projectPath,"out/log");
		if(!dir.exists()&&!dir.mkdirs()){
			logger.w("MalaCompiler","无法创建编译日志目录: "+dir.getAbsolutePath());
		}
		return dir;
	}
	private void appendHexSegment(StringBuilder sb,String title,byte[] data){
		sb.append("==================== ").append(title).append("：共 ").append(data==null?0:data.length).append(" 字节 ====================\n");
		if(data==null) return;
		for(int i=0;i<data.length;i+=16){
			sb.append(String.format("%08x  ",i));
			for(int j=0;j<16;j++){
				if(i+j<data.length) sb.append(String.format("%02x ",data[i+j]&0xff));
				else sb.append("   ");
			}
			sb.append('|');
			for(int j=0;j<16&&i+j<data.length;j++){
				byte b=data[i+j];
				sb.append(b>=32&&b<127?(char)b:'.');
			}
			sb.append("|\n");
		}
		sb.append('\n');
	}
	public boolean hasNextProjectToCompile(){
		return queuePos<compileQueue.size();
	}
	// ============================================================
	// 增量编译：键计算 / 缓存读写
	// ============================================================
	static final class MemCacheEntry{
		final String key;
		final byte[] vmm;
		final byte[] vsym;
		final byte[] dbg;
		final ModuleExportInfo info;
		MemCacheEntry(String key,byte[] vmm,byte[] vsym,byte[] dbg,ModuleExportInfo info){
			this.key=key;
			this.vmm=vmm;
			this.vsym=vsym;
			this.dbg=dbg;
			this.info=info;
		}
	}
	static final class DiskCacheEntry{
		final byte[] vmm;
		final byte[] vsym;
		final byte[] dbg;
		final ModuleExportInfo export;
		DiskCacheEntry(byte[] vmm,byte[] vsym,byte[] dbg,ModuleExportInfo export){
			this.vmm=vmm;
			this.vsym=vsym;
			this.dbg=dbg;
			this.export=export;
		}
	}
	/**
	 * 编译结果：vmm + vsym + dbg
	 */
	public static class CompileResult{
		public String projectName;
		public byte[] vmm;
		public byte[] vsym;
		/**
		 * PDB-like 调试信息（函数表 + PC→源码行表）；缓存命中时同样非 null。
		 */
		public byte[] dbg;
	}
	private class ASTParserTask implements Callable<NiuUuASTRoot>{
		private final String str;
		private final String name;
		public ASTParserTask(String name,String str){
			this.name=name;
			this.str=str;
		}
		@Override
		public NiuUuASTRoot call(){
			// 解析在线程池线程上跑，编译配置（project.stdDict）不会通过主线程
			// 的 ThreadLocal 传过来。这里在建 AST 前手动设置本次编译的词典，
			// 让 EarlyLowering/BuiltinLowering 里的 CodeUtil.typeNameOf 把 T[]
			// 降级成字典数组名（SharedArray），而不是默认值 "Array"。
			try{
				if(project.stdDict==null) throw new NumberFormatException("项目没有设置字典");
				String astKey=sourceAstKey(name,str);
				NiuUuASTRoot cached=readAstCache(name,astKey);
				if(cached!=null) return cached;
				NiuUuASTParser astParser=new NiuUuASTParser(str);
				NiuUuASTRoot astRoot=astParser.parse();
				//round-trip test
				try{
					String src1=astRoot.toSource(new ToSourceConfig(),0);
					String src2=new NiuUuASTParser(src1).parse().toSource(new ToSourceConfig(),0);
					if(!src1.equals(src2)){
						logger.i("AST round-trip test failed: "+name);
						roundTripFailures.add(name);
						return null;
					}
				}catch(Exception e){
					logger.i("AST round-trip test failed: "+name);
					roundTripFailures.add(name);
					return null;
				}
				logger.i("源文件解析成功: "+name);
				if(lintEnabled){
					// Lint 需要 Lowering 之前的原始结构（for-in / 三元 / 注释 / 源码死代码）。
					// 多解析一次只在 -Dmala.lint=true 时发生，正常编译零开销。
					try{
						NiuUuASTRoot raw=new NiuUuASTParser(str).parse();
						raw.sourceName=name;
						lintRawAsts.put(name,raw);
						lintSources.put(name,str);
					}catch(Exception ignored){
					}
				}
				// 段文件插入必须在 EarlyLowering 之前：后者会把字符串字面量降级成
				// new String(rodata, enc)，内建参数就不再是裸 StringLiteral。
				yzrilyzr.niuuu.semantic.NiuUuASTFileImportLowering.lower(
						java.util.List.of(astRoot),
						new File(project.srcPath).getAbsoluteFile().getParent(),null,logger);
				// has_native 编译期求值（按 native 表）：字符串字面量尚未被降级
				yzrilyzr.niuuu.semantic.NiuUuASTHasNativeLowering.lower(
						java.util.List.of(astRoot),nativeFunctionGenerator);
				NiuUuASTEarlyLowering.lower(astRoot,project.stdDict);
				logger.i("执行语法展开成功: "+name);
				astRoot.sourceName=name;
				astRoot.isProjectSource=true;
				NiuUuASTBuiltinLowering.lower(astRoot,project.stdDict);
				writeAstCache(name,astKey,astRoot);
				return astRoot;
			}catch(yzrilyzr.niuuu.parser.NiuUuTypeError te){
				// AST lowering 阶段发现的类型错误（如数组字面量元素类型不一致）——
				// 与语法错误区分开，给出准确的报错前缀。
				throw new RuntimeException("类型错误: "+name+" —— "+te.getMessage(),te);
			}catch(Exception e){
				// 语法/解析错误：不能静默丢文件继续编译（退出码仍 0）——
				// 直接中断编译（Future.get 抛 ExecutionException → 编译失败）。
				throw new RuntimeException("解析失败（语法错误）: "+name,e);
			}
		}
	}
}
