package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

/**
 * 当前上下文里多余的可见性修饰符：
 * <ul>
 *   <li>interface 成员默认 public；</li>
 *   <li>struct 成员默认 public；</li>
 *   <li>override 隐含 public，所以 {@code public override} 的 public 冗余。</li>
 * </ul>
 */
public final class RedundantModifierCheck implements LintCheck{
	@Override
	public String name(){
		return "redundant-modifier";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->{
				if(node instanceof InterfaceDecl i) checkInterface(ctx,i);
				else if(node instanceof StructDecl s) checkStruct(ctx,s);
				else if(node instanceof ClassDecl c) checkClass(ctx,c);
			});
		}
	}
	private void checkInterface(LintContext ctx,InterfaceDecl i){
		for(FunctionDecl m: i.methods){
			reportModifier(ctx,m.modifiers,"public","interface 方法默认 public，public 修饰符是冗余的");
		}
		for(ValueDeclStatement f: i.staticConstList){
			reportModifierNodes(ctx,f.modifiers,"public","interface 常量默认 public，public 修饰符是冗余的");
			reportModifierNodes(ctx,f.modifiers,"static","interface 常量默认 static，static 修饰符是冗余的");
		}
	}
	private void checkStruct(LintContext ctx,StructDecl s){
		for(ASTNode f: s.fields){
			if(f instanceof ValueDeclStatement v){
				reportModifierNodes(ctx,v.modifiers,"public","struct 字段默认 public，public 修饰符是冗余的");
			}
		}
		for(FunctionDecl m: s.methods){
			reportModifier(ctx,m.modifiers,"public","struct 方法默认 public，public 修饰符是冗余的");
		}
		for(ConstructorFuncDecl c: s.constructors){
			if(c.isPublicOrPrivate!=null&&"public".equals(c.isPublicOrPrivate.name)){
				// 可见性修饰符节点没有挂 parent，直接报在构造函数上才能拿到源文件/行号
				ctx.report(c,LintRule.REDUNDANT_MODIFIER,
						   "struct 构造函数默认所有文件可见，public 修饰符是冗余的");
			}
		}
		if(s.destructor!=null&&s.destructor.isPublic!=null){
			ctx.report(s.destructor,LintRule.REDUNDANT_MODIFIER,
					   "析构函数只能是 public，显式 public 修饰符是冗余的");
		}
	}
	private void checkClass(LintContext ctx,ClassDecl c){
		for(ConstructorFuncDecl ctor: c.constructors){
			// class 构造函数默认本源文件可见（等价 private），显式 private 冗余；public 有实际作用。
			if(ctor.isPublicOrPrivate!=null&&"private".equals(ctor.isPublicOrPrivate.name)){
				ctx.report(ctor,LintRule.REDUNDANT_MODIFIER,
						   "class 构造函数默认仅本源文件可见，private 修饰符是冗余的");
			}
		}
		for(FunctionDecl m: c.methods){
			boolean pub=false, override=false;
			for(ASTNode n: m.modifiers){
				if(n instanceof Modifier mod){
					if("public".equals(mod.name)) pub=true;
					if("override".equals(mod.name)) override=true;
				}
			}
			if(pub&&override){
				reportModifier(ctx,m.modifiers,"public","override 隐含 public，public 修饰符是冗余的");
			}
		}
	}
	private void reportModifier(LintContext ctx,java.util.List<? extends ASTNode> modifiers,
								String name,String message){
		for(ASTNode n: modifiers){
			if(n instanceof Modifier m&&name.equals(m.name)){
				ctx.report(m,LintRule.REDUNDANT_MODIFIER,message);
			}
		}
	}
	private void reportModifierNodes(LintContext ctx,java.util.List<? extends ASTNode> modifiers,
									 String name,String message){
		reportModifier(ctx,modifiers,name,message);
	}
}
