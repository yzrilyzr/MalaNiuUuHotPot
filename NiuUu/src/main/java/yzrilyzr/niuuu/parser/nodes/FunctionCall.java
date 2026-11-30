package yzrilyzr.niuuu.parser.nodes;
import org.sjf4j.JsonArray;
import org.sjf4j.JsonObject;
import yzrilyzr.niuuu.parser.ASTNode;
import yzrilyzr.niuuu.parser.ASTNodeVisitor;
import yzrilyzr.niuuu.parser.ASTType;
import yzrilyzr.niuuu.parser.ToSourceConfig;
import yzrilyzr.niuuu.symbol.Symbol;

import java.util.ArrayList;

import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNode;
import static yzrilyzr.niuuu.parser.ASTUtil.setParentForNodes;
import static yzrilyzr.niuuu.parser.ASTUtil.visitNodes;
import static yzrilyzr.niuuu.parser.ToSourceConfig.makeIndent;

public class FunctionCall extends ASTNode{
	// 模板实参：System.arraycopy<int>(...) 里的 <int>
	public final ArrayList<TypeInfo> templateTypeName=new ArrayList<>();
	public ASTNode callee;
	public ArgumentList args;
	/**
	 * `&test<int>` 的模板函数**引用**（不是调用）：toSource 输出 `test<int>` 不带 `()`，
	 * IR 的取地址路径按显式模板实参实例化并取地址。
	 */
	public boolean templateRef;
	/**
	 * C-153：类型名构造调用（`new T(args)` 去糖结果，或源码里的 `T(args)`）。
	 * 分配器、对象头/清零/构造调用都已由 AST Lowering 生成，IR 只按顺序发射。
	 */
	public boolean c153ConstructorCall;
	/**
	 * C-153：delete/delete[] 去糖出的释放调用（IR 复用 emitFreeGuarded 的 null 守卫）。
	 */
	public boolean c153DeallocatorCall;
	/**
	 * `newraw MyClass()` 的标量原始分配：只调 operator_new 拿裸内存，
	 * 不写对象头、不跑构造，返回值按 long 使用。
	 */
	public boolean rawObjectNew;
	public Symbol allocatorSymbol;
	public String classMetaSymbol;
	public ArrayList<ASTNode> initNodes;
	public String ptrLocal;
	/**
	 * `newraw T[n]` 去糖：只有分配，没有对象头/构造。
	 */
	public boolean rawArrayNew;
	public ASTNode rawArrayLength;
	public int rawElemWidth=8;
	@Override
	public ASTType getType(){
		return ASTType.FUNC_CALL;
	}
	@Override
	public void setParent(ASTNode newParent){
		parent=newParent;
		setParentForNode(callee,this);
		setParentForNodes(templateTypeName,this);
		setParentForNode(args,this);
	}
	@Override
	public String toSource(ToSourceConfig cfg,int depth){
		StringBuilder sb=new StringBuilder();
		makeIndent(sb,depth);
		if(callee.getType()==ASTType.LAMBDA_EXPR){
			sb.append("(").append(callee.toSource(cfg,depth)).append(")");
		}
		else{
			sb.append(callee.toSource(cfg,depth));
		}
		if(!templateTypeName.isEmpty()){
			sb.append("<");
			for(int i=0;i<templateTypeName.size();i++){
				sb.append(templateTypeName.get(i).toSource(cfg,depth));
				if(i<templateTypeName.size()-1) sb.append(",");
			}
			sb.append(">");
		}
		if(!templateRef){
			sb.append(args.toSource(cfg,0));
		}
		return sb.toString();
	}
	@Override
	public void visit(ASTNodeVisitor v){
		if(v.visit(this)){
			if(callee!=null) callee.visit(v);
			visitNodes(templateTypeName,v);
			if(args!=null) args.visit(v);
		}
	}
	@Override
	public JsonObject toJson(){
		JsonArray tps=new JsonArray();
		for(TypeInfo tp: templateTypeName) tps.add(tp.toJson());
		return JsonObject.of("astType",getType().name(),"callee",callee!=null?callee.toJson():null,
							 "templateTypeName",tps,"args",args!=null?args.toJson():null,
							 "templateRef",templateRef);
	}
}
