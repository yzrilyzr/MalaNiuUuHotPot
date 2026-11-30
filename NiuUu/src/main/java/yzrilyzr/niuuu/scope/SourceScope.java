package yzrilyzr.niuuu.scope;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.symbol.Symbol;

/**
 * 单个源文件的作用域（顶层）。
 * <p>
 * 文件内查找通过 {@link Scope#resolve} 沿作用域链走；
 * 跨文件查找由 {@link ProjectScope} 负责。
 */
public class SourceScope extends Scope{
	public String srcPath;
	public SourceScope(Scope parent,NiuUuASTRoot current){
		super(parent,current);
	}
	/**
	 * 文件内顶层查找（不向上递归到 project）
	 */
	public Symbol findTopLevel(String name){
		return resolveLocal(name);
	}
	/**
	 * 文件内任意作用域查找（沿作用域链上溯，但不越过 fileScope）
	 */
	public Symbol findInFile(Scope from,String name){
		if(from==null) return null;
		for(Scope s=from;s!=null;s=s.parent){
			Symbol sym=s.resolveLocal(name);
			if(sym!=null) return sym;
			if(s==this) break;   // 到 fileScope 就停，不再往 project 走
		}
		return null;
	}
	public ASTNode findNodeByOffset(int offset){
		if(this.scopeNode==null) return null;
		return findNodeByOffsetRecursive(this.scopeNode,offset);
	}
	private ASTNode findNodeByOffsetRecursive(ASTNode node,int offset){
		if(node==null) return null;
		if(node.srcToken!=null){
			int start=node.srcToken.sourceIndex;
			int end=start+node.srcToken.string.length();
			if(start<=offset&&offset<end){
				for(ASTNode child: node.getChildren()){
					ASTNode found=findNodeByOffsetRecursive(child,offset);
					if(found!=null) return found;
				}
				return node;
			}
		}
		return null;
	}
}