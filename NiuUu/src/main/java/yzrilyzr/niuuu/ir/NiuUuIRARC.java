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
public final class NiuUuIRARC{
	public static void arcPushScope(NiuUuIRContext ctx){
		ctx.scopes.push(new ArrayList<>());
	}

	public static void arcRegisterStructLocal(NiuUuIRContext ctx,String name,String type,String slot){
		if(ctx.scopes.isEmpty()) return;
		String[] e=new String[]{name,type,"struct",slot};
		ctx.scopes.peek().add(e);
		ctx.functionCleanupLocals.add(e);
	}

	public static void arcDropLocal(NiuUuIRContext ctx,String[] e,NiuUuIRCodeBlock block){
		if(e==null||e.length<3) return;
		if("struct".equals(e[2])){
			String slot=e.length>3?e[3]:arcLocalSlot(ctx,block,e[0]);
			NiuUuIREmit.emitStructDestroy(ctx,slot,e[1],block);
		}
		else if("structtmp".equals(e[2])){
			// 帧内 struct 临时量：e[0] 已经是帧内操作数（地址）
			NiuUuIREmit.emitStructDestroy(ctx,e[0],e[1],block);
		}
		else if("heapstruct".equals(e[2])){
			NiuUuIREmit.emitStructDestroy(ctx,e[0],e[1],block);
			NiuUuIREmit.emitFreeGuarded(ctx,e[0],block);
		}
		else if("stackarr".equals(e[2])){
			// B.9："栈上数组出作用域即销毁"：元素是引用类型时逐个 release。
			// 长度是编译期常量 → 展开（上层已保证长度合理；超大数组见 todo 的已知限制）
			String base=arcLocalSlot(ctx,block,e[0]);
			int w=NiuUuIRUtil.sizeOfTypeForWidth(ctx,e[1]);
			int len=e.length>3?Integer.parseInt(e[3]):0;
			for(int i=0;i<len;i++){
				String p=NiuUuIRUtil.newTemp(ctx);
				block.emit(new IRMemoryOp(IRMemoryOp.MemoryOp.LOAD,base+"+"+(i*w),p,IRType.I64));
				NiuUuIREmit.emitRelease(ctx,p,e[1],block);
			}
		}
		else{
			String slot=e.length>3?e[3]:arcLocalSlot(ctx,block,e[0]);
			NiuUuIREmit.emitRelease(ctx,slot,e[1],block);
			// 置空保证正常释放后再被 trap unwind 的 cleanup 重复执行也安全
		}
	}

	public static void arcDropLocalNull(NiuUuIRContext ctx,String[] e,NiuUuIRCodeBlock block){
		if(e==null||e.length<3) return;
		arcDropLocal(ctx,e,block);
		if("ref".equals(e[2])){
			String slot=e.length>3?e[3]:arcLocalSlot(ctx,block,e[0]);
			block.emit(new IRAssign(slot,IRBinaryOp.MOVE,"#0",null,IRType.I64));
		}
	}

	public static void arcReleaseAllScopesNull(NiuUuIRContext ctx,NiuUuIRCodeBlock block){
		java.util.List<java.util.List<String[]>> all=new ArrayList<>(ctx.scopes);
		for(java.util.List<String[]> layer: all){
			for(int i=layer.size()-1;i>=0;i--) arcDropLocalNull(ctx,layer.get(i),block);
		}
	}

	public static void arcPopScope(NiuUuIRContext ctx,NiuUuIRCodeBlock block){
		if(ctx.scopes.isEmpty()) return;
		java.util.List<String[]> list=ctx.scopes.pop();
		for(int i=list.size()-1;i>=0;i--){
			arcDropLocalNull(ctx,list.get(i),block);
		}
	}

	public static void arcReleaseAllScopes(NiuUuIRContext ctx,NiuUuIRCodeBlock block){
		java.util.List<java.util.List<String[]>> all=new ArrayList<>(ctx.scopes);
		for(java.util.List<String[]> layer: all){
			for(int i=layer.size()-1;i>=0;i--){
				arcDropLocal(ctx,layer.get(i),block);
			}
		}
	}

	public static void arcRegisterStructTemp(NiuUuIRContext ctx,String name,String type){
		if(ctx.scopes.isEmpty()) return;
		ctx.scopes.peek().add(new String[]{name,type,"structtmp"});
	}

	public static void arcRegisterHeapStruct(NiuUuIRContext ctx,String name,String type){
		if(ctx.scopes.isEmpty()) return;
		ctx.scopes.peek().add(new String[]{name,type,"heapstruct"});
	}

	public static String arcLocalSlot(NiuUuIRContext ctx,NiuUuIRCodeBlock block,String name){
		String s=block!=null?block.localSlots.get(name):null;
		return s!=null?s:("%l_"+name);
	}

	public static void arcReleaseTemps(NiuUuIRContext ctx,List<String> vals,List<String> types,NiuUuIRCodeBlock block){
		for(int i=vals.size()-1;i>=0;i--){
			NiuUuIREmit.emitRelease(ctx,vals.get(i),types.get(i),block);
		}
	}

}
