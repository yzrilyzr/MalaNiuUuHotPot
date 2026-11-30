package yzrilyzr.niuuu.ir;
import yzrilyzr.mala.CodeUtil;
import yzrilyzr.niuuu.InterfaceSlotTable;
import yzrilyzr.niuuu.MangleUtil;
import yzrilyzr.niuuu.TypeMeta;
import yzrilyzr.niuuu.ir.inst.*;
import yzrilyzr.niuuu.parser.*;
import yzrilyzr.niuuu.parser.nodes.*;
import yzrilyzr.niuuu.project.MalaProjectCompiler;
import yzrilyzr.niuuu.project.StdTranslateDict;
import yzrilyzr.niuuu.semantic.SemanticUtil;
import yzrilyzr.niuuu.semantic.TypeTraits;
import yzrilyzr.niuuu.symbol.*;
import java.util.*;
import static yzrilyzr.mala.CodeUtil.normalizeTypeName;
import static yzrilyzr.mala.CodeUtil.typeNameOf;
/** 静态过程函数集合（DOP）：所有状态经 ctx 显式传递，无实例字段。 */
public final class NiuUuIRResolve{
	public static VariableSymbol resolveGlobalByName(NiuUuIRContext ctx,String originalName){
		List<VariableSymbol> vars=ctx.symbolTable.findVariablesByOriginalName(originalName);
		if(vars.isEmpty()) return null;
		if(vars.size()==1) return vars.get(0);
		String cur=ctx.symbolTable.currentSource!=null?ctx.symbolTable.currentSource:(ctx.root!=null?ctx.root.sourceName:null);
		if(cur!=null){
			String prefix="g_v_"+cur+"_";
			for(VariableSymbol v: vars){
				if(v.name!=null&&v.name.startsWith(prefix)) return v;
			}
		}
		for(VariableSymbol v: vars){
			if(v.name!=null&&v.name.startsWith("g_v__")) return v;
		}
		// 找不到本文件的、也不是 public：不要退化成"别的文件的私有全局"
		// （否?ArcTest 的局部变?a 会串?StructTest 的全局 a?
		return null;
	}

	public static VariableSymbol resolveGlobalByName(NiuUuIRContext ctx,Identifier id){
		if(id!=null&&id.resolvedSymbol instanceof VariableSymbol vs&&vs.name!=null&&ctx.symbolTable.getGlobal(vs.name)==vs){
			return vs;
		}
		return resolveGlobalByName(ctx,id!=null?id.value:null);
	}

	public static FunctionSymbol resolveStructCtor(NiuUuIRContext ctx,TypeSymbol ts,List<String> argTypes,int argCount){
		return resolveStructCtor(ctx,ts,argTypes,argCount,null);
	}

	public static FunctionSymbol resolveStructCtor(NiuUuIRContext ctx,TypeSymbol ts,List<String> argTypes,int argCount,boolean[] stringLiteralArgs){
		List<FunctionSymbol> ctors=new ArrayList<>();
		for(FunctionSymbol m: ts.methods.values()){
			if("<init>".equals(m.originalName)) ctors.add(m);
		}
		// 1) 类型兼容的候选（不过滤 native：有些类型的构造本身就是 native 实现的）
		List<FunctionSymbol> matched=new ArrayList<>();
		for(FunctionSymbol m: ctors){
			if(m.matches(argTypes,ctx.symbolTable)) matched.add(m);
		}
		NiuUuIRUtil.checkNullLiteralAmbiguity(ctx,matched,argTypes,NiuUuIRUtil.ctorName(ctx,ts));
		FunctionSymbol hit=NiuUuIRUtil.pickBestScored(ctx,NiuUuIRUtil.scoredCandidates(ctx,matched,argTypes),argTypes,NiuUuIRUtil.ctorName(ctx,ts));
		if(hit!=null) return hit;
		// 2) 兜底：形参个数恰好对上的候选**唯一**时无歧义，仍可安全绑定。
		//    合法场景例如 `new String("字面量", UTF8)`——字面量在 rodata 里就是
		//    string_t(byte*)，推断类型却是 String，匹配不到 `String(byte*, encoding)`。
		//    个数同一档有多个不同签名 → 以前取第一个（等于替用户猜），现在报歧义。
		List<FunctionSymbol> byArity=new ArrayList<>();
		for(FunctionSymbol m: ctors){
			if(m.params.size()!=argCount) continue;
			boolean dup=false;
			for(FunctionSymbol d: byArity){
				if(d.sameSignatureAs(m)){
					dup=true;
					break;
				}
			}
			if(!dup) byArity.add(m);
		}
		if(byArity.size()==1) return byArity.get(0);
		if(byArity.size()>1){
			// 多个同个数候选：字面量位置在 IR 里是**裸指针**实参，允许换成候选自己的裸指针
			// 形参 —— 这是唯一能救回来的情况（`new String(rodata_ptr, UTF8)` →
			// `String(byte*, encoding)`）。救回来仍并列 → 照样报歧义。
			List<FunctionSymbol> rescued=new ArrayList<>();
			for(FunctionSymbol m: byArity){
				List<String> probe=new ArrayList<>(argTypes);
				for(int i=0;i<probe.size()&&i<m.params.size();i++){
					if(stringLiteralArgs==null||i>=stringLiteralArgs.length||!stringLiteralArgs[i]) continue;
					String pt=m.params.get(i).typeName;
					if(pt!=null&&pt.endsWith("*")) probe.set(i,pt);
				}
				if(m.matches(probe,ctx.symbolTable)) rescued.add(m);
			}
			if(rescued.size()==1) return rescued.get(0);
			if(rescued.size()>1) byArity=rescued;
			throw new RuntimeException(
					"重载歧义：类型 "+ts.name+" 有 "+byArity.size()+" 个形参个数相同但签名不同的构造函数，实参类型 "+argTypes+" 无法判定该用哪个 —— "+NiuUuIRUtil.describeCandidates(ctx,byArity,NiuUuIRUtil.ctorName(ctx,
							ts))+"；请显式 cast 实参，或去掉其中一个构造函数");
		}
		// 隐式默认构造：类型没声明任何构造函数 + 零实参（对象已清零 + 字段默认值）
		if(ctors.isEmpty()&&argCount==0) return null;
		// 有构造函数但没有一个能接受这些实参 → 编译期硬错误。以前这里返回 null，调用点
		// **静默跳过构造调用**：`new Box(1, 2)`（Box 只有 `Box(int)`）能编译通过，运行期
		// 拿到一个字段全是 0/默认值的对象；`new NoCtor(5)` 的实参被直接丢弃。
		// S2 的 validateConstructorCalls 已按实参个数先挡一次，这里是模板实例 / 跨模块等
		// S2 跳过路径的兜底（fail-closed）。
		StringBuilder sb=new StringBuilder();
		for(FunctionSymbol m: ctors){
			if(sb.length()>0) sb.append("、");
			sb.append(ts.name).append("(");
			for(int i=0;i<m.params.size();i++){
				if(i>0) sb.append(", ");
				sb.append(m.params.get(i).typeName);
			}
			sb.append(")");
		}
		throw new RuntimeException(
				"[IR] 类型 "+ts.name+" 没有匹配的构造函数（实参 "+argCount+" 个，类型 "+argTypes+"）；可用构造："+(sb.length()==0?"（未声明任何构造函数）":sb.toString()));
	}

	public static String resolveInstanceTypeName(NiuUuIRContext ctx,TypeInfo ti){
		if(ti==null||ti.name==null) return null;
		String base=normalizeTypeName(ti.name.value);
		// 模板体内的 `new T()`：基名本身是模板参数，按当前实例替换表落成具体类型。
		if(ti.templateTypeName==null||ti.templateTypeName.isEmpty()) return base;
		StringBuilder sb=new StringBuilder(base).append("<");
		for(int i=0;i<ti.templateTypeName.size();i++){
			if(i>0) sb.append(",");
			String a=typeNameOf(ctx.dict,ti.templateTypeName.get(i));
			sb.append(a);
		}
		sb.append(">");
		return sb.toString();
	}

	public static int resolveFieldOffset(NiuUuIRContext ctx,MemberAccessExpr ma,NiuUuIRCodeBlock block){
		String fieldName=ma.member!=null?ma.member.value:null;
		String ownerGlobal=NiuUuIRUtil.inferOwnerType(ctx,ma.object);
		String ownerBlock=NiuUuIRUtil.inferOwnerTypeInBlock(ctx,ma.object,block);
		// 仅在块内 owner 与全局 owner 不一致（发生了同名遮蔽）时才采用块内结果，
		// 避免改动其它路径（枚举常量等）的既有行为。
		if(ownerBlock!=null&&!ownerBlock.equals(ownerGlobal)){
			int byBlock=NiuUuIRUtil.fieldOffsetOfType(ctx,ownerBlock,fieldName);
			if(byBlock>=0) return byBlock;
		}
		// 模板实例（LRS<int>，或展开后指向实例的别名 R）优先用**实例的字段偏移**：
		// S2 的 resolvedSymbol 可能绑定到模板本体的 FieldSymbol（T 按 8 字节算偏移，
		// 例如 right@8），而实例布局是 int32 → right@4、整体 8 字节。
		// 不优先实例会让值拷贝按 8 字节截断，读到 0/栈垃圾。
		if(ownerGlobal!=null){
			TypeSymbol ot=ctx.symbolTable.getType(ownerGlobal);
			if(ot!=null&&ot.name!=null&&ot.name.contains("<")){
				int byInst=NiuUuIRUtil.fieldOffsetOfType(ctx,ownerGlobal,fieldName);
				if(byInst>=0) return byInst;
			}
		}
		// 语义分析已解析的字段符号
		if(ma.member!=null&&ma.member.resolvedSymbol instanceof FieldSymbol){
			FieldSymbol rs=(FieldSymbol)ma.member.resolvedSymbol;
			if(rs.offset>=0) return rs.offset;
		}
		int byGlobal=NiuUuIRUtil.fieldOffsetOfType(ctx,ownerGlobal,fieldName);
		return Math.max(byGlobal,0);
	}

	public static FunctionSymbol resolveFunction(NiuUuIRContext ctx,String originalName,int argCount,List<String> argTypes){
		List<FunctionSymbol> all=NiuUuIRUtil.localFirstOverloads(ctx,originalName);
		// ★ 模板单态化实例**不参与重载解析**：它是某次调用的产物，不是源码里的重载。
		//   参与进来会让 `print(null)` 绑上先前生成的 `print<String>`（null 可赋给任何
		//   引用类型），从而绕过"null 不能推导模板形参"的规则 —— 正确行为是查不到重载
		//   并报编译错误。实例复用走 instantiateTemplateFunction 的 mangle 查找。
		List<FunctionSymbol> overloads=new ArrayList<>();
		for(FunctionSymbol f: all) if(!f.isTemplateInstance) overloads.add(f);
		return resolveFunctionAmong(ctx,overloads,argCount,argTypes);
	}

	public static FunctionSymbol resolveFunctionAmong(NiuUuIRContext ctx,List<FunctionSymbol> overloads,int argCount,List<String> argTypes){
		// 1) 非 native：类型匹配，取分数最高的（同级并列 → 更具体者优先 / 判不出来报歧义）
		List<FunctionSymbol> matched=NiuUuIRUtil.matchingCandidates(ctx,overloads,argTypes,false);
		NiuUuIRUtil.checkNullLiteralAmbiguity(ctx,matched,argTypes);
		FunctionSymbol hit=NiuUuIRUtil.pickBestScored(ctx,NiuUuIRUtil.scoredCandidates(ctx,matched,argTypes),argTypes);
		if(hit!=null) return hit;
		// 2) native：类型匹配，取分数最高的
		matched=NiuUuIRUtil.matchingCandidates(ctx,overloads,argTypes,true);
		hit=NiuUuIRUtil.pickBestScored(ctx,NiuUuIRUtil.scoredCandidates(ctx,matched,argTypes),argTypes);
		if(hit!=null) return hit;
		// ★ 不再做"取第一个同名函数"的静默降级（曾把 int 实参绑到 print(String)，
		//   把整数当字符串指针 → 运行期 0xc0000005；write(utf8) 被绑到 write(String) 递归崩溃）。
		//   类型匹配失败时：参数个数匹配的候选**唯一** → 目标无歧义，仍可安全绑定
		//   （decodeUTF8ToCodePoint 等唯一同名函数在实参类型推断不出时也必须可用）；
		//   候选多个（print(int)/print(String)/... 歧义）→ 返回 null，由调用方立即报错。
		// ★ 唯一候选兜底只允许"实参类型含未推断（null）"时生效：实参类型全部明确但
		//   类型不兼容 → 返回 null 报错，不得静默绑定
		//   （assertEqual(res, expect) 传 Array<int32> 给 assertEqual(long,long) 曾静默通过）。
		List<FunctionSymbol> byArity=new ArrayList<>();
		for(FunctionSymbol f: overloads){
			if(f.params.size()==argCount) byArity.add(f);
		}
		if(byArity.size()!=1) return null;
		boolean hasUnknown=false;
		for(String a: argTypes){
			if(a==null){
				hasUnknown=true;
				break;
			}
		}
		return hasUnknown?byArity.get(0):null;
	}

	public static String resolverArgType(NiuUuIRContext ctx,ASTNode a,NiuUuIRCodeBlock block){
		if(a!=null&&a.getType()==ASTType.MEMBER_ACCESS){
			String ect=NiuUuIRUtil.enumConstType(ctx,(MemberAccessExpr)a);
			if(ect!=null) return (ect);
		}
		// 枚举变量/形参：inferTypeInBlock 按 enumValueType 给底层整型（如 FsOpenMode→int32），
		// 但接口槽签名要按源码声明的枚举类型匹配，否则 open(String,FsOpenMode) 查不到槽。
		if(a instanceof Identifier id){
			String declared=block!=null?block.localTypes.get(id.value):null;
			if(declared==null){
				FunctionSymbol cf=ctx.symbolTable.getFunction(ctx.currentFnLabel);
				if(cf!=null){
					for(ParamSymbol p: cf.params){
						if(id.value.equals(p.name)){
							declared=p.typeName;
							break;
						}
					}
				}
			}
			if(NiuUuIRUtil.isEnumTypeName(ctx,declared)) return normalizeTypeName(declared);
		}
		// 枚举位运算组合：`FsOpenMode.CREATE | FsOpenMode.WRITE` 仍是枚举实参。
		if(a instanceof BinaryExpr be){
			String lt=resolverArgType(ctx,be.left,block), rt=resolverArgType(ctx,be.right,block);
			if(lt!=null&&lt.equals(rt)&&NiuUuIRUtil.isEnumTypeName(ctx,lt)) return lt;
		}
		return NiuUuIRUtil.inferTypeInBlock(ctx,a,block);
	}

	public static FunctionSymbol resolveTypeMethod(NiuUuIRContext ctx,TypeSymbol ts,String originalName,List<String> argTypes){
		return resolveTypeMethod(ctx,ts,originalName,argTypes,null);
	}

	public static FunctionSymbol resolveTypeMethod(NiuUuIRContext ctx,TypeSymbol ts,String originalName,List<String> argTypes,Boolean wantStatic){
		// ★ 模板单态化实例不参与重载解析（同 resolveFunction）：它是某次调用的产物，
		//   不是源码里的重载；复用由 instantiateTemplateFunction 按 mangle 完成。
		return resolveTypeMethodAmong(ctx,ts,originalName,argTypes,wantStatic,false);
	}

	public static FunctionSymbol resolveTypeMethodAmong(NiuUuIRContext ctx,TypeSymbol ts,String originalName,List<String> argTypes,Boolean wantStatic,boolean allowInstances){
		if(ts==null) return null;
		List<FunctionSymbol> sameName=new ArrayList<>();
		for(FunctionSymbol m: NiuUuIRUtil.allMethodsOf(ctx,ts)){
			if(!allowInstances&&m.isTemplateInstance) continue;
			if(wantStatic!=null&&m.isStatic!=wantStatic) continue;
			if(!originalName.equals(m.originalName)) continue;
			sameName.add(m);
		}
		List<FunctionSymbol> matchedMethods=NiuUuIRUtil.matchingCandidates(ctx,sameName,argTypes,false);
		NiuUuIRUtil.checkNullLiteralAmbiguity(ctx,matchedMethods,argTypes);
		FunctionSymbol best=NiuUuIRUtil.pickBestScored(ctx,NiuUuIRUtil.scoredCandidates(ctx,matchedMethods,argTypes),argTypes);
		if(best!=null) return best;
		// ★ 继承链也要参与类型匹配：基类/接口的方法同样是可以命中的重载候选。
		//   否则 PrintStream.write(String) 里裸调 write(utf8)（Array<byte>）会因
		//   本类方法表里没有 write(Array<int8>) 而落到下面的"仅参数个数"兜底，
		//   错误绑到 write(String) → 把字节数组当 String 递归调用 → data() 读到
		//   分配器魔数 → 运行期 Invalid memory access（实测崩溃）。
		for(String iname: ts.interfaces){
			TypeSymbol it=ctx.symbolTable.getType(iname);
			if(it==null) continue;
			FunctionSymbol b=resolveTypeMethodAmong(ctx,it,originalName,argTypes,wantStatic,allowInstances);
			if(b!=null) return b;
		}
		// 兜底：按"同名 + 参数个数"匹配。**类型全部已知时不再允许静默绑定不兼容的方法**：
		// `write(utf8)`（Array<byte>）曾因这里无类型检查而绑到 write(String)（1 参）→
		// 把字节数组当 String 递归调用 → data() 读分配器魔数 → 运行期崩溃。
		// 现在类型已知却无兼容候选 → 返回 null，由调用方立即报编译错误。
		for(FunctionSymbol m: NiuUuIRUtil.allMethodsOf(ctx,ts)){
			if(!allowInstances&&m.isTemplateInstance) continue;
			if(wantStatic!=null&&m.isStatic!=wantStatic) continue;
			if(originalName.equals(m.originalName)&&m.params.size()==argTypes.size()){
				if(NiuUuIRUtil.hasUnknownType(ctx,argTypes)) return m;
				if(m.matches(argTypes,ctx.symbolTable)) return m;
			}
		}
		return null;
	}

	public static FunctionSymbol resolveInterfaceDefaultMethod(NiuUuIRContext ctx,TypeSymbol ownerTs,String originalName,List<String> argTypes){
		if(ownerTs==null) return null;
		for(String iname: ownerTs.interfaces){
			TypeSymbol it=ctx.symbolTable.getType(iname);
			if(it==null) continue;
			FunctionSymbol m=resolveTypeMethod(ctx,it,originalName,argTypes);
			if(m!=null) return m;
			FunctionSymbol inherited=resolveInterfaceDefaultMethod(ctx,it,originalName,argTypes);
			if(inherited!=null) return inherited;
		}
		return null;
	}

}
