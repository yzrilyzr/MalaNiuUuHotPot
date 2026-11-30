package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.ClassDecl;
import yzrilyzr.niuuu.parser.nodes.ValueDeclStatement;
import yzrilyzr.niuuu.parser.nodes.ValueDeclarator;

import java.util.*;

/**
 * 类实例字段互相引用形成 ARC 环：{@code class A { var b: B; } class B { var a: A; }}。
 * <p>
 * 编译器不负责回收环（没有 GC），所以这是“不影响预期结果、但会泄漏”的典型 Lint。
 * 用原始 AST 的类声明与字段类型构图；{@code WeakRef<T>} 的字段类型是 WeakRef，
 * 不会连到 T，因此天然被视为打破环。
 */
public final class CircularReferenceCheck implements LintCheck{
	/**
	 * Tarjan 强连通分量。
	 */
	private static List<List<String>> tarjan(Map<String,Set<String>> graph){
		Map<String,Integer> index=new HashMap<>();
		Map<String,Integer> low=new HashMap<>();
		Deque<String> stack=new ArrayDeque<>();
		Set<String> onStack=new HashSet<>();
		List<List<String>> out=new ArrayList<>();
		int[] counter={0};
		for(String v: graph.keySet()){
			if(!index.containsKey(v)) strongConnect(v,graph,index,low,stack,onStack,out,counter);
		}
		return out;
	}
	private static void strongConnect(String v,Map<String,Set<String>> graph,
									  Map<String,Integer> index,Map<String,Integer> low,
									  Deque<String> stack,Set<String> onStack,
									  List<List<String>> out,int[] counter){
		index.put(v,counter[0]);
		low.put(v,counter[0]);
		counter[0]++;
		stack.push(v);
		onStack.add(v);
		for(String w: graph.getOrDefault(v,Set.of())){
			if(!index.containsKey(w)){
				strongConnect(w,graph,index,low,stack,onStack,out,counter);
				low.put(v,Math.min(low.get(v),low.get(w)));
			}
			else if(onStack.contains(w)){
				low.put(v,Math.min(low.get(v),index.get(w)));
			}
		}
		if(low.get(v).equals(index.get(v))){
			List<String> scc=new ArrayList<>();
			String w;
			do{
				w=stack.pop();
				onStack.remove(w);
				scc.add(w);
			}while(!w.equals(v));
			out.add(scc);
		}
	}
	private static String findCyclePath(Map<String,Set<String>> graph,String start,List<String> scc){
		Set<String> allowed=new HashSet<>(scc);
		Deque<String> path=new ArrayDeque<>();
		Set<String> seen=new HashSet<>();
		List<String> found=dfsPath(graph,start,start,allowed,path,seen,0);
		if(found==null) return String.join(" → ",scc)+" → "+start;
		return String.join(" → ",found);
	}
	private static List<String> dfsPath(Map<String,Set<String>> graph,String start,String cur,
										Set<String> allowed,Deque<String> path,Set<String> seen,
										int depth){
		if(depth>64) return null;
		path.addLast(cur);
		for(String next: graph.getOrDefault(cur,Set.of())){
			if(!allowed.contains(next)) continue;
			if(next.equals(start)){
				path.addLast(start);
				return new ArrayList<>(path);
			}
			if(seen.add(next)){
				List<String> r=dfsPath(graph,start,next,allowed,path,seen,depth+1);
				if(r!=null) return r;
			}
		}
		path.removeLast();
		return null;
	}
	@Override
	public String name(){
		return "circular-reference";
	}
	@Override
	public void run(LintContext ctx){
		Map<String,ClassDecl> classes=new LinkedHashMap<>();
		Map<String,Set<String>> edges=new LinkedHashMap<>();
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(node instanceof ClassDecl c&&c.name!=null&&c.name.name!=null){
					String name=c.name.name.value;
					classes.putIfAbsent(name,c);
					edges.putIfAbsent(name,new LinkedHashSet<>());
				}
			});
		}
		for(Map.Entry<String,ClassDecl> e: classes.entrySet()){
			ClassDecl c=e.getValue();
			for(ValueDeclStatement stmt: c.fields){
				if(stmt.isStatic()) continue;
				for(ValueDeclarator d: stmt.values){
					if(d.type==null) continue;
					String raw=LintAstUtil.typeName(d.type);
					if(LintAstUtil.isPointerOrRef(raw)||LintAstUtil.isArrayType(raw)) continue;
					String base=LintAstUtil.baseTypeName(raw);
					if(base!=null&&classes.containsKey(base)){
						edges.get(e.getKey()).add(base);
					}
				}
			}
		}
		List<List<String>> sccs=tarjan(edges);
		Set<String> reported=new HashSet<>();
		for(List<String> scc: sccs){
			if(scc.size()==1){
				String only=scc.get(0);
				if(!edges.getOrDefault(only,Set.of()).contains(only)) continue;
				if(!reported.add(only)) continue;
				ClassDecl c=classes.get(only);
				ctx.report(c.name!=null?c.name:c,LintRule.CIRCULAR_REFERENCE,
						   "类型 '"+only+"' 的实例字段引用自身，会形成 ARC 循环引用（内存泄漏）；建议改用 WeakRef");
				continue;
			}
			List<String> sorted=new ArrayList<>(scc);
			Collections.sort(sorted);
			String name=sorted.get(0);
			if(!reported.add(name)) continue;
			ClassDecl c=classes.get(name);
			String path=findCyclePath(edges,name,scc);
			ctx.report(c.name!=null?c.name:c,LintRule.CIRCULAR_REFERENCE,
					   "检测到循环引用："+path+"，可能造成 ARC 内存泄漏；建议把其中一条引用改成 WeakRef");
		}
	}
}
