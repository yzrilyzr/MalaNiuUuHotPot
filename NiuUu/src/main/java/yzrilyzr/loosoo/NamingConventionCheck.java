package yzrilyzr.loosoo;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTUtil;
import yzrilyzr.niuuu.parser.NiuUuASTRoot;
import yzrilyzr.niuuu.parser.nodes.*;

import java.util.regex.Pattern;

/**
 * Java 命名规范：
 * <ul>
 *   <li>类型 / 接口 / 类型别名：UpperCamelCase；</li>
 *   <li>函数 / 方法 / 变量 / 字段 / 参数：lowerCamelCase；</li>
 *   <li>常量（const / 枚举成员）：UPPER_SNAKE_CASE；</li>
 *   <li>模板参数：单个大写字母（T / U / K / V …）。</li>
 * </ul>
 */
public final class NamingConventionCheck implements LintCheck{
	private static final Pattern TYPE=Pattern.compile("[A-Z][A-Za-z0-9]*");
	private static final Pattern MEMBER=Pattern.compile("[a-z][A-Za-z0-9]*");
	private static final Pattern CONSTANT=Pattern.compile("[A-Z][A-Z0-9]*(_[A-Z0-9]+)*");
	private static final Pattern TYPEPARAM=Pattern.compile("[A-Z][A-Za-z0-9]*");
	private static String ownerKind(ASTNode p){
		for(ASTNode n=p;n!=null;n=n.parent){
			if(n instanceof LambdaExpr) return "lambda ";
			if(n instanceof FunctionDecl) return "函数";
			if(n instanceof ConstructorFuncDecl) return "构造函数";
		}
		return "";
	}
	@Override
	public String name(){
		return "naming-convention";
	}
	@Override
	public void run(LintContext ctx){
		for(NiuUuASTRoot root: ctx.rawRoots.values()){
			LintAstUtil.walk(root,node->check(ctx,node));
		}
	}
	private void check(LintContext ctx,ASTNode node){
		if(node instanceof ClassDecl c){
			checkType(ctx,c.name==null?null:c.name.name);
			checkTypeParams(ctx,c.name);
		}
		else if(node instanceof StructDecl s){
			checkType(ctx,s.name==null?null:s.name.name);
			checkTypeParams(ctx,s.name);
		}
		else if(node instanceof InterfaceDecl i){
			checkType(ctx,i.name==null?null:i.name.name);
			checkTypeParams(ctx,i.name);
		}
		else if(node instanceof EnumDecl e){
			checkType(ctx,e.name);
			for(ASTNode m: e.enums){
				String name=EnumDecl.getEnumMemberName(m);
				ASTNode nameNode=m instanceof BinaryExpr b?b.left:m;
				checkConstant(ctx,name,nameNode);
			}
		}
		else if(node instanceof TypeAlias a){
			checkType(ctx,a.source!=null?a.source.name:null);
			checkTypeParams(ctx,a.source);
		}
		else if(node instanceof FunctionDecl f){
			if(f.name==null) return;
			checkMember(ctx,f.name.value,f.name,"方法/函数");
			for(TypeInfo tp: f.templateTypeName){
				if(tp.name!=null) checkTypeParam(ctx,tp.name);
			}
		}
		else if(node instanceof ValueDeclStatement stmt){
			boolean isConst=stmt.isConst||ASTUtil.hasModifier(stmt.modifiers,"const");
			// 常量上下文：顶层 const（模块级常量）、static const、interface 常量。
			// 局部 const 和实例 const 字段按 Java 习惯仍用 lowerCamelCase。
			boolean constantContext=isConst&&(stmt.parent instanceof NiuUuASTRoot
											  ||stmt.isStatic()
											  ||stmt.parent instanceof InterfaceDecl);
			for(ValueDeclarator d: stmt.values){
				if(d.name==null) continue;
				if(constantContext) checkConstant(ctx,d.name.value,d.name);
				else checkMember(ctx,d.name.value,d.name,"变量/字段");
			}
		}
		else if(node instanceof Parameter p){
			if(p.name==null) return;
			String owner=ownerKind(p);
			checkMember(ctx,p.name.value,p.name,owner+"参数");
		}
	}
	private void checkType(LintContext ctx,ASTNode nameNode){
		if(nameNode instanceof Identifier id) checkType(ctx,id);
	}
	private void checkType(LintContext ctx,Identifier id){
		if(id==null||skip(id.value)) return;
		if(!TYPE.matcher(id.value).matches()){
			ctx.report(id,LintRule.NAMING_CONVENTION,
					   "类型名 '"+id.value+"' 不符合 UpperCamelCase（Java 命名规范）");
		}
	}
	private static boolean skip(String name){
		return name==null||name.isEmpty()||LintAstUtil.isSyntheticName(name)
			   ||LintAstUtil.isOperatorName(name);
	}
	private void checkTypeParams(LintContext ctx,TypeInfo type){
		if(type==null) return;
		for(TypeInfo tp: type.templateTypeName){
			if(tp.name!=null) checkTypeParam(ctx,tp.name);
		}
	}
	private void checkTypeParam(LintContext ctx,Identifier id){
		if(id==null||skip(id.value)) return;
		if(!TYPEPARAM.matcher(id.value).matches()){
			ctx.report(id,LintRule.NAMING_CONVENTION,
					   "模板参数 '"+id.value+"' 建议使用单个大写字母（如 T / U / K / V）");
		}
		else if(id.value.length()>3){
			ctx.report(id,LintRule.NAMING_CONVENTION,
					   "模板参数 '"+id.value+"' 建议使用单个大写字母（如 T / U / K / V）");
		}
	}
	private void checkMember(LintContext ctx,String name,ASTNode node,String what){
		if(name==null||skip(name)) return;
		if(!MEMBER.matcher(name).matches()){
			ctx.report(node,LintRule.NAMING_CONVENTION,
					   what+"名 '"+name+"' 不符合 lowerCamelCase（Java 命名规范）");
		}
	}
	private void checkConstant(LintContext ctx,String name,ASTNode node){
		if(name==null||skip(name)) return;
		if(!CONSTANT.matcher(name).matches()){
			ctx.report(node,LintRule.NAMING_CONVENTION,
					   "常量名 '"+name+"' 不符合 UPPER_SNAKE_CASE（Java 命名规范）");
		}
	}
}
