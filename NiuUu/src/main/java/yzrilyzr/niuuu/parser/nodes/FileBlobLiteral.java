package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;

import java.util.Base64;

/**
 * 编译期段文件插入（__niuuu_import_file_bytes）的降级产物。
 * <p>
 * {@link #data} 已是 byte_arr_t 布局：varint 小端长度 + 数据（可选压缩）。
 * 放置段由声明上下文决定：RO=rodata / RW=rwdata / STACK=函数栈。
 */
public class FileBlobLiteral extends ASTNode{
	public enum Placement{RO,RW,STACK}
	public String path;
	public byte[] data;
	public String algorithm="raw";
	public Placement placement=Placement.RO;

	public FileBlobLiteral(){}
	public FileBlobLiteral(String path,byte[] data,String algorithm,Placement placement){
		this.path=path;
		this.data=data;
		this.algorithm=algorithm;
		this.placement=placement;
	}
	@Override
	public ASTType getType(){return ASTType.LITERAL_FILE_BLOB;}
	@Override
	public void setParent(ASTNode newParent){parent=newParent;}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		return "__niuuu_import_file_bytes(\""+path+"\")";
	}
	@Override
	public void visit(yzrilyzr.niuuu.parser.ASTNodeVisitor v){v.visit(this);}
	@Override
	public JsonObject toJson(){
		return JsonObject.of("astType",getType().name(),"path",path,
							"algorithm",algorithm,"placement",placement.name(),
							"data",Base64.getEncoder().encodeToString(data==null?new byte[0]:data));
	}
	/** 段内标签用的 base64（URL 安全、无填充），链接器按它还原字节。 */
	public String labelToken(){
		return Base64.getUrlEncoder().withoutPadding().encodeToString(data==null?new byte[0]:data);
	}
}
