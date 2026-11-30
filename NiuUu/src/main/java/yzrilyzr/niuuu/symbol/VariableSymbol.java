package yzrilyzr.niuuu.symbol;
import yzrilyzr.niuuu.parser.ASTNode;

// ============================================================
// 全局变量
// ============================================================
public class VariableSymbol extends Symbol{
	public String typeName;
	public boolean isConst;
	public boolean isExported;//是否导出给其他模块
	/**
	 * 所属模块（外部依赖注册的全局变量填依赖模块名；本模块为 null）
	 */
	public String fromModule;
	public int rwOffset=-1;
	public String originalName;
	public VariableSymbol(String name,String typeName){
		super(name,"variable");
		this.typeName=typeName;
	}
	// ← 新增：给 ScopeBuilder 用
	public VariableSymbol(String name,ASTNode decl){
		super(name,"variable",decl);
		this.typeName="auto";     // 后续 S2 会回填
	}
}
