package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.symbol.FunctionSymbol;
import yzrilyzr.niuuu.symbol.ParamSymbol;
import yzrilyzr.niuuu.symbol.Symbol;
import yzrilyzr.niuuu.symbol.TypeSymbol;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 按值拷贝大型 struct：变量初始化 / 赋值 / 实参 / 返回值。
 * <p>
 * 大小优先用 S3 算好的 {@link TypeSymbol#size}；LSP / 独立 Lint 只跑到 S2 时，
 * 按 C ABI（声明顺序、字段对齐、整体对齐）现场估算。
 */
public final class LargeStructCopyCheck implements LintCheck{
	private static long alignUp(long value,long align){
		if(align<=1) return value;
		long rem=value%align;
		return rem==0?value:value+(align-rem);
	}
	@Override
	public String name(){
		return "large-struct-copy";
	}
	@Override
	public void run(LintContext ctx){
		Map<String,StructDecl> structs=new HashMap<>();
		for(NiuUuASTRoot root: ctx.semanticRoots){
			LintAstUtil.walk(root,node->{
				if(node instanceof StructDecl s&&s.name!=null&&s.name.name!=null){
					structs.putIfAbsent(s.name.name.value,s);
				}
			});
		}
		SizeCache cache=new SizeCache(ctx,structs);
		for(NiuUuASTRoot root: ctx.semanticRoots){
			LintAstUtil.walk(root,node->check(ctx,cache,node));
		}
	}
	private void check(LintContext ctx,SizeCache cache,ASTNode node){
		if(node instanceof ValueDeclarator d&&d.initializer!=null){
			String type=d.type!=null?LintAstUtil.typeName(d.type):ctx.typeOf(d.initializer);
			if(!isCopySource(d.initializer)) return;
			reportIfLarge(ctx,cache,d.name!=null?d.name:d,type,"变量初始化");
		}
		else if(node instanceof BinaryExpr b&&"=".equals(b.op)){
			String type=ctx.typeOf(b.left);
			if(type==null) type=ctx.typeOf(b.right);
			if(!isCopySource(b.right)) return;
			reportIfLarge(ctx,cache,b,type,"赋值");
		}
		else if(node instanceof FunctionCall call){
			FunctionSymbol target=calleeSymbol(ctx,call);
			if(target==null||call.args==null) return;
			for(int i=0;i<call.args.args.size();i++){
				ASTNode arg=call.args.args.get(i);
				if(!isCopySource(arg)) continue;
				String type=ctx.typeOf(arg);
				if(type==null) continue;
				String paramType=paramType(target,i,call.args.args.size());
				if(paramType!=null&&(LintAstUtil.isPointerOrRef(paramType)
									 ||LintAstUtil.isArrayType(paramType))) continue;
				reportIfLarge(ctx,cache,arg,type,"按值传参");
			}
		}
		else if(node instanceof ReturnStatement r&&r.expr!=null){
			String type=ctx.typeOf(r.expr);
			if(type==null||!isCopySource(r.expr)) return;
			FunctionDecl owner=enclosingFunction(r);
			if(owner!=null&&owner.returnType!=null){
				String rt=LintAstUtil.typeName(owner.returnType);
				if(LintAstUtil.isPointerOrRef(rt)||LintAstUtil.isArrayType(rt)) return;
			}
			reportIfLarge(ctx,cache,r.expr,type,"返回值");
		}
	}
	private static boolean isCopySource(ASTNode e){
		return e instanceof Identifier||e instanceof MemberAccessExpr
			   ||e instanceof SubscriptExpr||e instanceof FunctionCall;
	}
	private static void reportIfLarge(LintContext ctx,SizeCache cache,ASTNode node,String type,
									  String where){
		if(type==null) return;
		String base=LintAstUtil.baseTypeName(type);
		if(base==null||LintAstUtil.isPointerOrRef(type)||LintAstUtil.isArrayType(type)) return;
		long size=cache.sizeOf(base);
		if(size<0||size<ctx.config.largeStructBytes) return;
		ctx.report(node,LintRule.LARGE_STRUCT_COPY,
				   where+"按值拷贝大型 struct '"+base+"'（约 "+size
				   +" 字节）；建议改用引用参数/返回 T&，或只传需要的字段");
	}
	private static FunctionSymbol calleeSymbol(LintContext ctx,FunctionCall call){
		if(call.callee instanceof MemberAccessExpr ma){
			Symbol s=ma.member==null?null:ma.member.resolvedSymbol;
			return s instanceof FunctionSymbol f?f:null;
		}
		if(call.callee instanceof Identifier id){
			Symbol s=ctx.resolveSymbol(id);
			return s instanceof FunctionSymbol f?f:null;
		}
		return null;
	}
	private static String paramType(FunctionSymbol f,int index,int argc){
		if(index<f.params.size()) return f.params.get(index).typeName;
		if(!f.params.isEmpty()){
			ParamSymbol last=f.params.get(f.params.size()-1);
			if(last.isVarArg) return last.typeName+"[]";
		}
		return null;
	}
	private static FunctionDecl enclosingFunction(ASTNode node){
		for(ASTNode n=node;n!=null;n=n.parent){
			if(n instanceof FunctionDecl f) return f;
		}
		return null;
	}
	// ============================================================
	// struct 布局估算
	// ============================================================
	private static final class SizeCache{
		private final LintContext ctx;
		private final Map<String,StructDecl> structs;
		private final Map<String,Long> sizes=new HashMap<>();
		private final Set<String> visiting=new HashSet<>();
		SizeCache(LintContext ctx,Map<String,StructDecl> structs){
			this.ctx=ctx;
			this.structs=structs;
		}
		long sizeOf(String type){
			if(type==null) return -1;
			if(LintAstUtil.isPointerOrRef(type)) return 8;
			if(LintAstUtil.isArrayType(type)) return 8;
			String base=LintAstUtil.baseTypeName(type);
			if(base==null) return -1;
			int primitive=LintAstUtil.primitiveSize(base);
			if(primitive>0) return primitive;
			TypeSymbol t=ctx.findType(base);
			if(t!=null&&!t.isStruct&&!(t.declaration instanceof StructDecl)) return -1;
			if(t!=null&&t.isStruct&&t.size>0) return t.size;
			Long cached=sizes.get(base);
			if(cached!=null) return cached;
			StructDecl decl=structs.get(base);
			if(decl==null&&t!=null&&t.declaration instanceof StructDecl sd) decl=sd;
			if(decl==null) return base.equals("String")||base.equals("Object")?8:-1;
			if(!visiting.add(base)) return -1;
			try{
				Layout l=layout(decl);
				sizes.put(base,l.size);
				return l.size;
			}finally{
				visiting.remove(base);
			}
		}
		private Layout layout(StructDecl decl){
			long offset=0;
			long maxAlign=1;
			for(ASTNode field: decl.fields){
				if(field instanceof ValueDeclStatement stmt){
					String type=stmt.values.isEmpty()?null
							:(stmt.values.get(0).type!=null
							?LintAstUtil.typeName(stmt.values.get(0).type):null);
					Layout l=fieldLayout(type,stmt.values.isEmpty()?null:stmt.values.get(0).type);
					long align=Math.max(1,l.align);
					offset=alignUp(offset,align);
					offset+=Math.max(0,l.size);
					maxAlign=Math.max(maxAlign,align);
				}
				else if(field instanceof TypeInfo embedded){
					Layout l=fieldLayout(LintAstUtil.typeName(embedded),embedded);
					long align=Math.max(1,l.align);
					offset=alignUp(offset,align);
					offset+=Math.max(0,l.size);
					maxAlign=Math.max(maxAlign,align);
				}
			}
			long size=alignUp(Math.max(1,offset),maxAlign);
			return new Layout(size,maxAlign);
		}
		private Layout fieldLayout(String type,TypeInfo info){
			if(info!=null&&info.isArr){
				long elem=info.name==null?-1:sizeOf(info.name.value);
				long count=1;
				if(info.arrLen instanceof NumberLiteral n){
					try{
						count=Long.parseLong(n.value.replace("_","").replaceAll("[lL]$",""));
					}catch(Exception ignored){
					}
				}
				if(elem>0) return new Layout(elem*count,elem);
			}
			if(type==null) return new Layout(8,8);
			long size=sizeOf(type);
			if(size<=0) size=8;
			long align=Math.min(8,Math.max(1,size));
			if(LintAstUtil.isPrimitiveType(type)){
				int p=LintAstUtil.primitiveSize(type);
				if(p>0){
					size=p;
					align=Math.min(8,p);
				}
			}
			return new Layout(size,align);
		}
	}
	private record Layout(long size,long align){
	}
}
