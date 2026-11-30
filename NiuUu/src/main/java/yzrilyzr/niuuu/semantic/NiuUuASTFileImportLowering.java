package yzrilyzr.niuuu.semantic;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.hotpot.module.LzssCodec;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.ToSourceConfig;
import yzrilyzr.niuuu.parser.nodes.FileBlobLiteral;
import yzrilyzr.niuuu.parser.nodes.FunctionCall;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.parser.nodes.StringLiteral;
import yzrilyzr.niuuu.parser.nodes.ValueDeclarator;
import yzrilyzr.niuuu.symbol.NiuUuSymbolTable;
import yzrilyzr.util.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 段文件插入 lowering：把 __niuuu_import_file_bytes("path"[, "lzss"]) 就地替换成
 * {@link FileBlobLiteral}（varint 小端长度 + 数据）。文件在编译期读取并直接写进模块段。
 * <p>
 * 放置位置按声明上下文决定：函数体内 → 栈；类型级 const byte* → rodata；其余 → rwdata。
 */
public final class NiuUuASTFileImportLowering{
	public static final String NAME="__niuuu_import_file_bytes";
	private final String projectPath;
	private final NiuUuSymbolTable st;
	private final Logger logger;
	private final int[] count=new int[1];

	private NiuUuASTFileImportLowering(String projectPath,NiuUuSymbolTable st,Logger logger){
		this.projectPath=projectPath;
		this.st=st;
		this.logger=logger;
	}
	public static void lower(List<NiuUuASTRoot> roots,String projectPath,NiuUuSymbolTable st,Logger logger){
		if(roots==null||projectPath==null) return;
		NiuUuASTFileImportLowering p=new NiuUuASTFileImportLowering(projectPath,st,logger);
		for(NiuUuASTRoot root: roots) if(root!=null) p.walk(root,new IdentityHashMap<>());
		if(p.count[0]>0&&logger!=null) logger.i("AST Lowering","段文件插入 "+p.count[0]+" 处");
	}
	private void walk(ASTNode node,IdentityHashMap<ASTNode,Boolean> seen){
		if(node==null||seen.put(node,Boolean.TRUE)!=null) return;
		if(node instanceof FunctionCall fc&&fc.callee instanceof Identifier id&&NAME.equals(id.value)){
			FileBlobLiteral rep=convert(fc);
			if(rep!=null){
				replaceChild(node,rep);
				count[0]++;
				return;
			}
		}
		for(Class<?> c=node.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(java.lang.reflect.Field f:c.getDeclaredFields()){
				int mod=f.getModifiers();
				if(java.lang.reflect.Modifier.isStatic(mod)||f.isSynthetic()) continue;
				String n=f.getName();
				if("parent".equals(n)||"scope".equals(n)||"comments".equals(n)
				   ||"srcToken".equals(n)||"modifierFlags".equals(n)) continue;
				try{
					f.setAccessible(true);
					Object val=f.get(node);
					if(val instanceof ASTNode child) walk(child,seen);
					else if(val instanceof List<?> list){
						for(Object o:new ArrayList<>(list)) if(o instanceof ASTNode child) walk(child,seen);
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("[段文件插入] AST 遍历失败: "+node.getClass().getName(),e);
				}
			}
		}
	}
	private void replaceChild(ASTNode old,ASTNode rep){
		ASTNode parent=old.parent;
		if(parent==null) throw new RuntimeException("[段文件插入] 调用点没有 parent，无法替换");
		for(Class<?> c=parent.getClass();c!=null&&ASTNode.class.isAssignableFrom(c);c=c.getSuperclass()){
			for(java.lang.reflect.Field f:c.getDeclaredFields()){
				int mod=f.getModifiers();
				if(java.lang.reflect.Modifier.isStatic(mod)||f.isSynthetic()) continue;
				try{
					f.setAccessible(true);
					Object val=f.get(parent);
					if(val==old){ f.set(parent,rep); rep.setParent(parent); return; }
					if(val instanceof List<?> list){
						List<Object> raw=(List<Object>)list;
						for(int i=0;i<raw.size();i++) if(raw.get(i)==old){
							raw.set(i,rep); rep.setParent(parent); return;
						}
					}
				}catch(IllegalAccessException e){
					throw new RuntimeException("[段文件插入] AST 替换失败: "+parent.getClass().getName(),e);
				}
			}
		}
		throw new RuntimeException("[段文件插入] 在 "+parent.getClass().getSimpleName()+" 中找不到调用点");
	}
	private FileBlobLiteral convert(FunctionCall fc){
		if(fc.args==null||fc.args.args.isEmpty()) throw new RuntimeException("[段文件插入] 缺少文件路径参数");
		ASTNode arg=fc.args.args.get(0);
		if(!(arg instanceof StringLiteral sl)) throw new RuntimeException("[段文件插入] 文件路径必须是字符串字面量: "+arg.toSource(new ToSourceConfig(),0));
		String path=CodeUtil.unescapeJava(sl.value);
		String alg="raw";
		if(fc.args.args.size()>=2){
			ASTNode a2=fc.args.args.get(1);
			if(a2 instanceof StringLiteral al) alg=CodeUtil.unescapeJava(al.value);
			else throw new RuntimeException("[段文件插入] 压缩算法参数必须是字符串字面量");
		}
		File file=new File(path);
		if(!file.isAbsolute()){
			File inRes=new File(new File(projectPath,"res"),path);
			file=inRes.isFile()?inRes:new File(projectPath,path);
		}
		if(!file.isFile()) throw new RuntimeException("[段文件插入] 文件不存在: "+file+"（相对路径基准：项目路径/res）");
		try{
			byte[] raw=Files.readAllBytes(file.toPath());
			byte[] payload="lzss".equalsIgnoreCase(alg)?LzssCodec.compress(raw):raw;
			ByteArrayOutputStream bos=new ByteArrayOutputStream();
			CodeUtil.writeVarInt(bos,payload.length);
			bos.write(payload);
			FileBlobLiteral.Placement place=placementOf(fc);
			FileBlobLiteral lit=new FileBlobLiteral(path,bos.toByteArray(),alg,place);
			lit.srcToken=fc.srcToken;
			lit.comments.addAll(fc.comments);
			return lit;
		}catch(Exception e){
			throw new RuntimeException("[段文件插入] 读取文件失败: "+file,e);
		}
	}
	private FileBlobLiteral.Placement placementOf(ASTNode node){
		ASTNode parent=node.parent;
		ValueDeclarator ownerVd=null;
		while(parent!=null){
			if(parent instanceof yzrilyzr.niuuu.parser.nodes.FunctionDecl
			   ||parent instanceof yzrilyzr.niuuu.parser.nodes.ConstructorFuncDecl
			   ||parent instanceof yzrilyzr.niuuu.parser.nodes.DestructorFuncDecl
			   ||parent instanceof yzrilyzr.niuuu.parser.nodes.LambdaExpr) return FileBlobLiteral.Placement.STACK;
			if(parent instanceof ValueDeclarator vd){ ownerVd=vd; break; }
			parent=parent.parent;
		}
		if(ownerVd!=null&&ownerVd.type!=null&&ownerVd.type.isConst()) return FileBlobLiteral.Placement.RO;
		return FileBlobLiteral.Placement.RW;
	}
}
