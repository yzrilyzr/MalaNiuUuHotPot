package yzrilyzr.niuuu.project;
import org.sjf4j.JsonObject;
import yzrilyzr.util.Util;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static yzrilyzr.util.Util.UTF8;
import static yzrilyzr.util.Util.readJsonObject;

public class MalaProjectInfo{
	public final List<DependenceModuleInfo> dependencies=new ArrayList<>();
	public final List<RepositoryInfo> repositories=new ArrayList<>();
	public String name;
	public String version;
	public String srcPath;
	public String instructionFile;
	public String nativeFunctionFile;
	public boolean independentSymbolFile;
	public boolean useObfuscator;
	public int optimizeLevel;
	/**
	 * mala.json 的 stdTranslate 字段：AST 语法糖 → 标准库目标词典路径。必填。
	 */
	public StdTranslateDict stdDict;
	public MalaProjectInfo(String projectPath){
		File configFile=new File(projectPath,"mala.json");
		if(!configFile.exists()){
			throw new RuntimeException("配置文件不存在");
		}
		JsonObject cfg=readJsonObject(UTF8(Util.read(configFile)));
		srcPath=new File(projectPath,"src").getAbsolutePath();
		name=cfg.getString("name");
		version=cfg.getString("version");
		instructionFile=new File(cfg.getString("instruction")).getAbsolutePath();
		nativeFunctionFile=new File(cfg.getString("nativeFunctions")).getAbsolutePath();
		independentSymbolFile=cfg.getBoolean("independentSymbolFile",false);
		useObfuscator=cfg.getBoolean("obfuscator",false);
		optimizeLevel=cfg.getInt("optimizeLevel",0);
		// ---- std 翻译词典（必填，缺配置/缺 key 都报错） ----
		stdDict=StdTranslateDict.load(cfg.getString("stdTranslate"));
		// ---- dependencies ----
		Object[] deps=cfg.getArray("dependencies");
		if(deps!=null){
			for(Object o: deps){
				// C-182：非法配置 → 编译错误，不再静默跳过（依赖"消失"会离根因很远）
				if(!(o instanceof Map)){
					throw new RuntimeException("[配置] "+configFile+" dependencies 条目必须是对象");
				}
				Map<?,?> m=(Map<?,?>)o;
				DependenceModuleInfo d=new DependenceModuleInfo();
				if(m.get("name")==null){
					throw new RuntimeException("[配置] "+configFile+" dependencies 条目缺少 name");
				}
				d.name=String.valueOf(m.get("name"));
				d.type=String.valueOf(m.get("type"));
				d.version=String.valueOf(m.get("version"));
				d.autoImport=Boolean.TRUE.equals(m.get("autoImport"));
				Object p=m.get("path");
				d.path=p!=null?String.valueOf(p):null;
				dependencies.add(d);
			}
		}
		// ---- repositories ----
		Object[] repos=cfg.getArray("repositories");
		if(repos!=null){
			for(Object o: repos){
				// C-182：非法配置 → 编译错误，不再静默跳过
				if(!(o instanceof Map)){
					throw new RuntimeException("[配置] "+configFile+" repositories 条目必须是对象");
				}
				Map<?,?> m=(Map<?,?>)o;
				RepositoryInfo r=new RepositoryInfo();
				r.name=String.valueOf(m.get("name"));
				r.type=String.valueOf(m.get("type"));
				Object p=m.get("path");
				r.path=p!=null?String.valueOf(p):null;
				repositories.add(r);
			}
		}
	}
	private void collectFiles(ArrayList<File> files,File file){
		if(file.isFile()&&file.getName().endsWith(".mala")){
			files.add(file);
		}
		else if(file.isDirectory()){
			File[] fs=file.listFiles();
			assert fs!=null;
			for(File f: fs){
				collectFiles(files,f);
			}
		}
	}
	public List<File> collectSourceFiles(){
		File path=new File(srcPath);
		ArrayList<File> files=new ArrayList<>();
		collectFiles(files,path);
		return files;
	}
}
