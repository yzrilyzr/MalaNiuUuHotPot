package yzrilyzr.niuuu.symbol;
import yzrilyzr.niuuu.parser.ASTNode;

// ============================================================
// 符号基类
// ============================================================
public abstract class Symbol implements java.io.Serializable{
	public final String name;   // mangled 名或原始名
	public final String kind;
	// 模板单态化需要源码 AST，随模块导出摘要一起离线序列化。
	// ASTNode 现在实现 Serializable，Token/Scope/parent 是非语义字段，标 transient，
	// 反序列化后由 ModuleExportInfo.rebuildParents() 重建 parent 链。
	public ASTNode declaration; // 指向源码声明节点
	public boolean isPublic; //同项目内跨文件可见性
	protected Symbol(String name,String kind){
		this.name=name;
		this.kind=kind;
	}
	protected Symbol(String name,String kind,ASTNode declaration){
		this.name=name;
		this.kind=kind;
		this.declaration=declaration;
	}
	@Override
	public String toString(){return kind+":"+name;}
}
