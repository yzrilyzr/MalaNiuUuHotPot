package yzrilyzr.niuuu;
import yzrilyzr.FAQ.db.impl.SimpleFileDB;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.util.Logger;

import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class Main{
	public static void main(String[] args) throws Exception{
		System.setOut(new PrintStream(System.out,true,StandardCharsets.UTF_8));
		System.setErr(new PrintStream(System.err,true,StandardCharsets.UTF_8));
		Logger.setEnabled(true);
		Logger.setColor(false);
		Logger.setPrintException(true);
		Logger.setPrintToConsole(true);
		Logger.getDef().setLevel(Logger.LogType.INFO);
		// 只看 INFO 及以上；-Dmala.quiet=true 可彻底关掉控制台日志（测编译耗时用）
		if(Boolean.getBoolean("mala.quiet")) Logger.setPrintToConsole(false);
		if(args.length==0){
			Logger.getDef().w("没有提供项目路径");
			System.exit(-1);
		}
		File projectPath=new File(args[0]);
		if(!projectPath.isDirectory()||!projectPath.exists()){
			Logger.getDef().w("项目路径无效");
			System.exit(-1);
		}
		MalaProjectCompiler cfg=new MalaProjectCompiler(projectPath.getAbsolutePath());
		File outputPath=new File(args[1]);
		if(!outputPath.exists()) outputPath.mkdirs();
		try{
			// 1. 编译
			while(cfg.hasNextProjectToCompile()){
				MalaProjectCompiler.CompileResult result=cfg.compileWithSym();
				Files.write(Paths.get(new File(outputPath,result.projectName+".vmm").getAbsolutePath()),result.vmm);
				if(result.dbg!=null) Files.write(Paths.get(new File(outputPath,result.projectName+".dbg").getAbsolutePath()),result.dbg);
			}
			System.exit(0);
		}catch(Exception e){
			e.printStackTrace();
		}finally{
			cfg.shutdown();
			System.exit(-1);
		}
	}
}
