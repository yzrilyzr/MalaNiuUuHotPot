package yzrilyzr.niuuu.scope;
import org.jetbrains.annotations.NotNull;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.nodes.Identifier;
import yzrilyzr.niuuu.symbol.Symbol;
import yzrilyzr.niuuu.symbol.TypeSymbol;
import yzrilyzr.util.Pair;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class Scope{
	public final Scope parent;
	public final ASTNode scopeNode;              // 产生该作用域的 AST 节点
	public final List<Scope> children=new ArrayList<>();
	public final Map<String,Symbol> symbols=new LinkedHashMap<>(); // 符号表
	public Scope(Scope parent,ASTNode scopeNode){
		this.parent=parent;
		this.scopeNode=scopeNode;
		if(parent!=null){
			parent.children.add(this);
		}
	}
	// 注册符号（如果已存在，可根据需求决定是否覆盖或报错）
	public void declare(Symbol sym){
		if(symbols.containsKey(sym.name)){
			// 可以抛出异常或记录错误，这里简单忽略（后续可增加重复声明检查）
			// 更好的做法是记录错误信息到错误收集器
			return;
		}
		symbols.put(sym.name,sym);
	}
	// 在当前作用域查找符号（不向上递归）
	public Symbol resolveLocal(String name){
		return symbols.get(name);
	}
	// 沿父链查找符号
	public Symbol resolve(String name){
		Symbol sym=resolveLocal(name);
		if(sym!=null) return sym;
		if(parent!=null) return parent.resolve(name);
		return null;
	}
	// 获取作用域对应的 AST 节点
	public ASTNode getScopeNode(){return scopeNode;}
	// 获取父作用域
	public Scope getParent(){return parent;}
	// 获取所有子作用域
	public List<Scope> getChildren(){return children;}
	// 打印作用域树（调试用）
	public void dump(int indent){
		String indentStr="  ".repeat(indent);
		System.out.println(
				indentStr+"Scope: "+(scopeNode!=null?scopeNode.getType():"ROOT")+" symbols: "+symbols.keySet());
		for(Scope child: children){
			child.dump(indent+1);
		}
	}
	// 在 Scope 类中添加以下方法
	/**
	 * 根据行号和列号查找该位置对应的最内层 AST 节点。
	 *
	 * @param line 行号（从 0 开始）
	 * @param col  列号（从 0 开始）
	 * @return Pair<所在作用域,节点>，若未找到则节点为 null
	 */
	@NotNull
	public Pair<Scope,ASTNode> findNodeInSource(int line,int col){
		// 1. 优先在子作用域中查找（更内层）
		for(Scope child: children){
			Pair<Scope,ASTNode> result=child.findNodeInSource(line,col);
			if(result.second!=null){
				return result;
			}
		}
		// 2. 在当前作用域的 current 节点子树中查找
		ASTNode found=findDeepestNodeAtPosition(scopeNode,line,col);
		if(found!=null){
			return new Pair<>(this,found);
		}
		// 3. 未找到
		return new Pair<>(this,null);
	}
	/**
	 * 递归查找以 node 为根的子树中包含指定位置的最深（最内层）节点。
	 */
	private ASTNode findDeepestNodeAtPosition(ASTNode node,int line,int col){
		if(node==null) return null;
		// 1. 先遍历所有子节点（深度优先），不依赖父节点是否包含位置
		for(ASTNode child: node.getChildren()){
			ASTNode found=findDeepestNodeAtPosition(child,line,col);
			if(found!=null){
				// 只要子节点找到了（无论多深），直接返回，不再继续搜索父节点
				return found;
			}
		}
		// 2. 如果所有子节点都没命中，再检查当前节点本身是否包含该位置
		if(ASTUtil.isInSource(node,line,col,true)){
			return node;
		}
		// 3. 都不匹配，返回 null
		return null;
	}
	public Pair<Scope,ASTNode> findIdentifierDecl(Identifier id){
		Symbol sym=resolve(id.value); // resolve 沿父链查找
		if(sym==null) return new Pair<>(null,null);
		// 查找符号所在的作用域（需要遍历父链比较）
		Scope s=this;
		while(s!=null){
			if(s.symbols.containsKey(id.value)){
				return new Pair<>(s,sym.declaration);
			}
			s=s.parent;
		}
		return new Pair<>(null,null);
	}
	public Pair<Scope,ASTNode> findTypeDecl(String typeName){
		Symbol sym=resolve(typeName);
		if(!(sym instanceof TypeSymbol)) return new Pair<>(null,null);
		Scope s=this;
		while(s!=null){
			if(s.symbols.containsKey(typeName)&&s.symbols.get(typeName) instanceof TypeSymbol){
				return new Pair<>(s,sym.declaration);
			}
			s=s.parent;
		}
		return new Pair<>(null,null);
	}
	public Map<String,Symbol> getSymbols(){
		return symbols;
	}
}