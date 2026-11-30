package yzrilyzr.niuuu.scope;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.nodes.ClassDecl;
import yzrilyzr.niuuu.parser.nodes.InterfaceDecl;
import yzrilyzr.niuuu.parser.nodes.StructDecl;
import yzrilyzr.niuuu.symbol.Symbol;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.LinkedHashMap;

/**
 * 项目级作用域。
 * <p>
 * 持有所有 SourceScope。跨文件查找（类型 / 函数 / 全局变量）统一从这里走，
 * 且只返回 isPublic 为真的符号。
 */
public class ProjectScope extends Scope{
	/**
	 * sourceName → SourceScope
	 * <p>
	 * 用 LinkedHashMap 保持注册顺序：编译器按源码名排序注册（确定性），
	 * LSP 依赖注册顺序做「本模块优先」查找。
	 */
	public final LinkedHashMap<String,SourceScope> sources=new LinkedHashMap<>();
	public ProjectScope(){
		super(null,null);
	}
	// ============================================================
	// 跨文件查找（只返回 public 符号）
	// ============================================================
	/**
	 * 跨文件查找类型声明的 AST 节点（只返回 public）
	 */
	public ASTNode findPublicTypeDecl(String typeName){
		TypeSymbol t=findPublicType(typeName);
		return t==null?null:t.declaration;
	}
	/**
	 * 跨文件查找类型声明（只返回 public）
	 */
	public TypeSymbol findPublicType(String typeName){
		Symbol sym=findPublicSymbol(typeName);
		return (sym instanceof TypeSymbol)?(TypeSymbol)sym:null;
	}
	/**
	 * 在所有源文件的顶层作用域中查找符号。
	 * 只返回 isPublic 的符号。
	 */
	public Symbol findPublicSymbol(String name){
		for(SourceScope s: sources.values()){
			Symbol sym=s.resolveLocal(name);
			if(sym!=null&&sym.isPublic){
				return sym;
			}
		}
		return null;
	}
	/**
	 * 注册一个源文件作用域。
	 */
	public void registerSource(String sourceName,SourceScope scope){
		if(sourceName==null) sourceName="<anonymous>";
		sources.put(sourceName,scope);
	}
	// ---------- 保留原有的 checkPublic 辅助 ----------
	private boolean checkPublic(ASTNode t){
		if(t==null) return false;
		return (switch(t.getType()){
			case CLASS_DECL -> ((ClassDecl)t).isPublic;
			case INTERFACE_DECL -> ((InterfaceDecl)t).isPublic;
			case STRUCT_DECL -> ((StructDecl)t).isPublic;
			default -> false;
		})!=null;
	}
}