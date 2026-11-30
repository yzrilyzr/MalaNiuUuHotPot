package yzrilyzr.niuuu.symbol;
import yzrilyzr.niuuu.parser.ASTNode;

// ============================================================
// 导入符号
// ============================================================
public class ImportSymbol extends Symbol{
	public final String fromModule;
	public String originalName;
	public ImportSymbol(String name,String fromModule){
		super(name,"import");
		this.fromModule=fromModule;
		this.originalName=name;
	}
	public ImportSymbol(String name,String fromModule,ASTNode decl){
		super(name,"import",decl);
		this.fromModule=fromModule;
		this.originalName=name;
	}
}
