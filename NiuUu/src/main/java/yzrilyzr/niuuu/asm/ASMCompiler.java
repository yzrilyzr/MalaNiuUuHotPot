package yzrilyzr.niuuu.asm;
import yzrilyzr.ast.CharReader;
import yzrilyzr.ast.Token;
import yzrilyzr.ast.TokenReader;
import yzrilyzr.ast.TokenType;
import yzrilyzr.hotpot.*;
import yzrilyzr.hotpot.module.ExportEntry;
import yzrilyzr.hotpot.module.GlobalDataEntry;
import yzrilyzr.hotpot.module.VMModuleBuilder;
import yzrilyzr.hotpot.module.info.ConstantInfo;
import yzrilyzr.hotpot.module.info.ExportInfo;
import yzrilyzr.hotpot.module.info.ImportInfo;
import yzrilyzr.util.Logger;
import yzrilyzr.util.ResetableBAOSWithDOS;

import java.io.IOException;
import java.util.*;

import static yzrilyzr.hotpot.module.RelocationEntry.*;

public class ASMCompiler{
	// ==================== 核心数据结构 ====================
	/**
	 * 标签映射 (标签名 -> code 段地址)
	 */
	private final Map<String,Integer> labelMap=new HashMap<>();
	/**
	 * 指令生成器
	 */
	private final InstructionGenerator generator;
	/**
	 * 模块构建器：所有模块数据写入的唯一入口
	 */
	private final VMModuleBuilder vmModuleBuilder;
	// ==================== 状态变量 ====================
	private boolean inCodeSection=false;
	private String sourceCode;
	public ASMCompiler(InstructionGenerator generator){
		this.generator=generator;
		this.vmModuleBuilder=new VMModuleBuilder(generator);
	}
	public static void printResult(String type,byte[] result){
		if(result.length==0) return;
		// 测试压缩效果用
		//byte[] c=LzssCodec.compress(result);
		//Logger.getDef().i("Generated "+result.length+" bytes, compressed="+c.length+", type="+type+": ");
		Logger.getDef().i("Generated "+result.length+" bytes, type="+type+": ");
		//		StringBuilder hex=new StringBuilder();
		//		for(byte b: result){
		//			hex.append(String.format("%02X ",b&0xFF));
		//		}
		//		Logger.getDef().d(hex.toString());
	}
	public byte[] compile(String moduleName,String asmCode){
		this.sourceCode=asmCode;
		vmModuleBuilder.setModuleName(moduleName);
		TokenReader tokens=asmTokenize(asmCode);
		try{
			// ========== 第一阶段：解析标签和常量 ==========
			firstPass(tokens);
			System.out.println("Labels: "+labelMap);
			System.out.println("Consts: "+vmModuleBuilder.getConstants());
			// ========== 第二阶段：生成字节码 ==========
			tokens=asmTokenize(asmCode);
			inCodeSection=false;
			secondPass(tokens);
			System.out.println("Relocations: "+vmModuleBuilder.getRelocations());
			// ========== 第三阶段：应用重定位 ==========
			vmModuleBuilder.applyRelocations(labelMap::get);
			// ========== 第四阶段：收集导出/导入元数据 ==========
			collectExports();
			collectImports();
			// ========== 第五阶段：序列化模块 ==========
			return vmModuleBuilder.build();
		}catch(Exception e){
			printException(tokens,e);
			return null;
		}
	}
	// ============================================================
	// 词法分析
	// ============================================================
	private TokenReader asmTokenize(String s){
		CharReader reader=new CharReader(s.toCharArray());
		TokenReader tokens=new TokenReader();
		while(reader.has()){
			char c=reader.get();
			try{
				if((c=='-'||c=='+')&&reader.has()&&isDigit(reader.get(1))){
					StringBuilder num=new StringBuilder();
					num.append(c);
					reader.next();
					while(reader.has()&&isDigit(reader.get())){
						num.append(reader.get());
						reader.next();
					}
					if(reader.has()&&reader.get()=='.'){
						num.append('.');
						reader.next();
						while(reader.has()&&isDigit(reader.get())){
							num.append(reader.get());
							reader.next();
						}
					}
					tokens.add(reader,TokenType.NumberLiteral,num.toString());
					continue;
				}
				if((c<'0'||c>'9')&&isWord(c)){
					tokens.add(reader,TokenType.ID,readWord(reader));
				}
				else if(c>='0'&&c<='9'||(c=='.'&&reader.get(1)>='0'&&reader.get(1)<='9')){
					tokens.add(reader,TokenType.NumberLiteral,readNumber(reader));
				}
				else if(c=='"'||c=='`'||c=='\''){
					tokens.add(reader,TokenType.StringLiteral,readString(reader,c));
				}
				else if(c==';'){
					while(reader.has()&&reader.get()!='\n') reader.next();
					if(reader.has()) reader.next();
				}
				else{
					if(!skipChar(reader,c)){
						tokens.add(reader,TokenType.Symbol,readSymbol(reader));
					}
				}
			}catch(Exception e){
				throw new RuntimeException("Tokenization error: "+e.getMessage());
			}
		}
		return tokens;
	}
	// ============================================================
	// 第一阶段：只记录标签位置和常量
	// ============================================================
	private void firstPass(TokenReader tokens) throws IOException{
		int pc=0;
		labelMap.clear();
		inCodeSection=false;
		while(tokens.has()){
			Token token=tokens.getToken();
			// 汇编指令 (directive)
			if(token.type==TokenType.Symbol&&token.string.equals(".")){
				tokens.next();
				if(!tokens.has()) break;
				token=tokens.getToken();
				if(token.type==TokenType.ID){
					String directive=token.string.toLowerCase();
					tokens.next();
					switch(directive){
						case "rodata" -> {
							inCodeSection=false;
							parseConstDirective(tokens);
						}
						case "text" -> inCodeSection=true;
						case "export" -> {
							inCodeSection=false;
							parseExportDirective(tokens);
						}
						case "import" -> {
							inCodeSection=false;
							parseImportDirective(tokens);
						}
						case "rwdata" -> {
							inCodeSection=false;
							parseRwDirective(tokens);
						}
						default -> {
						}
					}
				}
				continue;
			}
			// 标签定义（仅代码段记录 PC）
			if(token.type==TokenType.ID&&token.string.endsWith(":")){
				String label=token.string.substring(0,token.string.length()-1);
				if(inCodeSection){
					if("_module_load_".equals(label)){
						vmModuleBuilder.setEntryPoint(pc);
					}
					labelMap.put(label,pc);
					System.out.println("Label "+label+" -> "+pc);
				}
				tokens.next();
				continue;
			}
			// 指令（仅代码段累加 PC）
			if(token.type==TokenType.ID&&inCodeSection){
				String mnemonic=token.string.toLowerCase();
				if(resolveVMI(mnemonic)==null){
					throw new RuntimeException("Unknown instruction: "+mnemonic);
				}
				InstructionFormat format=getInstructionFormat(mnemonic);
				pc+=format.getSize();
				tokens.next();
				if(tokens.has()&&tokens.is(TokenType.Symbol,",")) tokens.next();
				for(int i=0;i<format.getOperandCount();i++){
					if(!tokens.has()) break;
					tokens.next();
					if(tokens.has()&&tokens.is(TokenType.Symbol,",")) tokens.next();
				}
			}
			else{
				tokens.next();
			}
		}
	}
	// ============================================================
	// 第二阶段：生成实际字节码
	// ============================================================
	private void secondPass(TokenReader tokens) throws IOException{
		vmModuleBuilder.resetCode();
		vmModuleBuilder.clearRelocations();
		inCodeSection=false;
		while(tokens.has()){
			Token token=tokens.getToken();
			// directive
			if(token.type==TokenType.Symbol&&token.string.equals(".")){
				tokens.next();
				if(!tokens.has()) break;
				token=tokens.getToken();
				if(token.type==TokenType.ID){
					String directive=token.string.toLowerCase();
					tokens.next();
					switch(directive){
						case "rodata" -> skipConstDirective(tokens);
						case "text" -> inCodeSection=true;
						default -> {
						}
					}
				}
				continue;
			}
			// 跳过标签定义
			if(token.type==TokenType.ID&&token.string.endsWith(":")){
				tokens.next();
				continue;
			}
			// 指令
			if(token.type==TokenType.ID&&inCodeSection){
				String mnemonic=token.string.toLowerCase();
				// ---- call_module 特殊处理 ----
				if(mnemonic.equals("call_module")||mnemonic.equals("call_over_module")){
					tokens.next();
					if(!tokens.has()){
						throw new RuntimeException("Expected module name after call_module");
					}
					String modName=tokens.getToken().string;
					tokens.next();
					if(!tokens.has()||!tokens.is(TokenType.Symbol,",")){
						throw new RuntimeException("Expected ',' after module name");
					}
					tokens.next();
					if(!tokens.has()){
						throw new RuntimeException("Expected function name after ','");
					}
					String funcName=tokens.getToken().string;
					tokens.next();
					Integer opcode=getOpcode("call_module");
					if(opcode==null){
						throw new RuntimeException("call_module instruction not found");
					}
					vmModuleBuilder.writeByte(opcode);
					vmModuleBuilder.addRelocation(modName+"::"+funcName,RELOC_CALL_MODULE,8);
					vmModuleBuilder.writeLong(0);
					vmModuleBuilder.writeInt(0);
					continue;
				}
				// ---- 普通指令 ----
				Integer opcode=getOpcode(mnemonic);
				if(opcode!=null){
					vmModuleBuilder.writeByte(opcode);
					InstructionFormat format=getInstructionFormat(mnemonic);
					tokens.next();
					if(tokens.has()&&tokens.is(TokenType.Symbol,",")) tokens.next();
					for(int i=0;i<format.getOperandCount();i++){
						while(tokens.has()&&tokens.is(TokenType.Symbol,",")) tokens.next();
						if(!tokens.has()){
							throw new RuntimeException("Missing operand "+(i+1)+" for "+mnemonic);
						}
						parseOperand(tokens,format.getOperandType(i),i);
					}
					if(tokens.has()&&tokens.is(TokenType.Symbol,",")) tokens.next();
					continue;
				}
			}
			tokens.next();
		}
	}
	// ============================================================
	// 构建辅助
	// ============================================================
	private void printException(TokenReader tokens,Exception e){
		e.printStackTrace();
		if(tokens==null||!tokens.has()){
			System.err.println("Syntax Error: "+e.getMessage());
			return;
		}
		Token token=tokens.getToken();
		int sourceIndex=token.sourceIndex-token.string.length();
		String source=sourceCode;
		if(source==null||sourceIndex<0||sourceIndex>=source.length()){
			System.err.println("Syntax Error at position "+sourceIndex+": "+e.getMessage());
			System.err.println("  Token: "+token.string+" (type: "+token.type+")");
			return;
		}
		int line=1;
		int column=1;
		for(int i=0;i<sourceIndex;i++){
			if(source.charAt(i)=='\n'){
				line++;
				column=1;
			}
			else{
				column++;
			}
		}
		int start=Math.max(0,sourceIndex-10);
		int end=Math.min(source.length(),sourceIndex+40);
		String before=source.substring(start,sourceIndex);
		String after=source.substring(sourceIndex,end);
		System.err.println("Syntax Error: "+e.getMessage());
		System.err.println("  at line "+line+", column "+column);
		System.err.println("  ... "+before+"[ERROR->"+after+" ...");
		System.err.println("  Token: "+token.string+" (type: "+token.type+")");
	}
	private boolean isDigit(char c){
		return c>='0'&&c<='9';
	}
	private boolean isWord(char c){
		if((c|0b100000)>='a'&&(c|0b100000)<='z') return true;
		if(c>='0'&&c<='9') return true;
		return c=='_'||c==':';
	}
	private boolean isNumber(char c){
		if((c|0b100000)>='a'&&(c|0b100000)<='z') return true;
		if(c>='0'&&c<='9') return true;
		return c=='x'||c=='.'||c=='-';
	}
	private String readWord(CharReader reader){
		StringBuilder token=new StringBuilder();
		char c=reader.get();
		do{
			token.append(c);
			reader.next();
			if(!reader.has()) break;
			c=reader.get();
		}while(isWord(c));
		return token.toString();
	}
	private String readNumber(CharReader reader){
		StringBuilder token=new StringBuilder();
		char c=reader.get();
		do{
			token.append(c);
			reader.next();
			if(!reader.has()) break;
			c=reader.get();
		}while(isNumber(c));
		return token.toString();
	}
	private String readString(CharReader reader,char quote){
		StringBuilder token=new StringBuilder();
		reader.next();
		while(reader.has()){
			char c=reader.get();
			if(c==quote&&reader.get(-1)!='\\'){
				reader.next();
				return token.toString();
			}
			token.append(c);
			reader.next();
		}
		throw new RuntimeException("Unclosed string");
	}
	private boolean skipChar(CharReader reader,char c){
		char[] skip={' ','\t','\n','\r'};
		for(char s: skip){
			if(c==s){
				reader.next();
				return true;
			}
		}
		return false;
	}
	private String readSymbol(CharReader reader){
		char c=reader.get();
		reader.next();
		return String.valueOf(c);
	}
	// ============================================================
	// 常量定义解析
	// ============================================================
	private void parseConstDirective(TokenReader tokens){
		while(tokens.has()){
			Token nameToken=tokens.getToken();
			if(nameToken.type!=TokenType.ID) break;
			String constName=nameToken.string;
			tokens.next();
			if(!tokens.has()||!tokens.getToken().string.equals("=")) break;
			tokens.next();
			if(!tokens.has()) throw new RuntimeException("Expected constant value");
			Token valueToken=tokens.getToken();
			tokens.next();
			if(Objects.equals(valueToken.string,"#")){
				double val=Double.parseDouble(tokens.getToken().string);
				tokens.next();
				vmModuleBuilder.addConstant(constName,GlobalDataEntry.TYPE_FLOAT,val);
				System.out.println("Float constant "+constName+" = "+val);
			}
			else if(valueToken.type==TokenType.NumberLiteral){
				long val=parseLongValue(valueToken);
				vmModuleBuilder.addConstant(constName,GlobalDataEntry.TYPE_INT,val);
				System.out.println("Int constant "+constName+" = "+val);
			}
			else if(valueToken.type==TokenType.StringLiteral){
				vmModuleBuilder.addConstant(constName,GlobalDataEntry.TYPE_STRING,valueToken.string);
				System.out.println("String constant "+constName+" = \""+valueToken.string+"\"");
			}
			else if(valueToken.type==TokenType.ID&&"addr".equals(valueToken.string)){            // ← 新增
				if(!tokens.has()) throw new RuntimeException("Expected label after 'addr'");
				Token target=tokens.getToken();
				tokens.next();
				vmModuleBuilder.addConstant(constName,GlobalDataEntry.TYPE_ADDR,target.string);          // 传 label 字符串
			}
			else{
				throw new RuntimeException("Invalid constant value");
			}
		}
	}
	private void skipConstDirective(TokenReader tokens){
		if(tokens.has()) tokens.next();
		if(tokens.has()&&tokens.getToken().string.equals("=")) tokens.next();
		if(tokens.has()) tokens.next();
	}
	// ============================================================
	// .export
	// ============================================================
	private void parseExportDirective(TokenReader tokens){
		byte kind=ExportEntry.KIND_FUNCTION;
		Token firstToken=tokens.getToken();
		if(firstToken.type==TokenType.ID&&firstToken.string.endsWith(":")){
			tokens.next();
			String typeName=firstToken.string.substring(0,firstToken.string.length()-1);
			switch(typeName){
				case "fn":
				case "func":
				case "function":
					break;
				case "rodata":
				case "constant":
					kind=ExportEntry.KIND_CONSTANT;
					break;
				case "rwdata":
				case "data":
					kind=ExportEntry.KIND_RW_DATA;
					break;
				case "vtable":
					kind=ExportEntry.KIND_VTABLE;
					break;
				default:
					throw new RuntimeException("Unknown export type: "+typeName);
			}
		}
		while(tokens.has()){
			if(tokens.is(TokenType.ID)){
				String exportName=tokens.getString();
				if(vmModuleBuilder.findExport(exportName)!=null){
					throw new RuntimeException("Duplicate export: "+exportName);
				}
				if(kind==ExportEntry.KIND_CONSTANT&&!vmModuleBuilder.hasConstant(exportName)){
					throw new RuntimeException("Export constant not found: "+exportName);
				}
				vmModuleBuilder.addExport(exportName,kind);
				tokens.next();
			}
			else if(tokens.is(TokenType.Symbol,",")){
				tokens.next();
			}
			else break;
		}
	}
	// ============================================================
	// .import
	// ============================================================
	private void parseImportDirective(TokenReader tokens){
		if(!tokens.has()) return;
		Token moduleToken=tokens.getToken();
		if(moduleToken.type!=TokenType.ID){
			throw new RuntimeException("Expected module name after .import");
		}
		String moduleName=moduleToken.string;
		tokens.next();
		if(tokens.has()&&tokens.is(TokenType.Symbol,"{")){
			tokens.next();
			while(tokens.has()){
				if(tokens.is(TokenType.Symbol,"}")){
					tokens.next();
					break;
				}
				if(tokens.is(TokenType.Symbol,",")) tokens.next();
				if(!tokens.is(TokenType.ID)){
					throw new RuntimeException("Expected symbol name in import");
				}
				vmModuleBuilder.addImport(tokens.getString(),moduleName);
				tokens.next();
			}
		}
		else{
			while(tokens.has()){
				Token symbolToken=tokens.getToken();
				if(symbolToken.type==TokenType.Symbol&&symbolToken.string.equals(";")){
					break;
				}
				if(symbolToken.type!=TokenType.ID) break;
				vmModuleBuilder.addImport(symbolToken.string,moduleName);
				tokens.next();
			}
		}
	}
	// ============================================================
	// .rw
	// ============================================================
	private void parseRwDirective(TokenReader tokens) throws IOException{
		while(tokens.has()){
			Token token=tokens.getToken();
			if(token.type!=TokenType.ID) break;
			String symName=token.string;
			tokens.next();
			if(!tokens.has()){
				throw new RuntimeException("Expected size for RW symbol: "+symName);
			}
			int size=(int)parseLongValue(tokens.getToken());
			tokens.next();
			long initialValue=0;
			if(tokens.has()){
				Token initToken=tokens.getToken();
				if(initToken.type==TokenType.NumberLiteral){
					initialValue=parseLongValue(initToken);
					tokens.next();
				}
			}
			vmModuleBuilder.addRwSymbol(symName,size,initialValue);
			if(tokens.has()&&tokens.is(TokenType.Symbol,",")){
				tokens.next();
				continue;
			}
			break;
		}
	}
	// ============================================================
	// 助记符 → VMI / 格式 / 操作码
	// ============================================================
	private VMI resolveVMI(String mnemonic){
		if(mnemonic==null) return null;
		VMI alias=InstructionAliasMap.get(mnemonic);
		if(alias!=null) return alias;
		try{
			return VMI.valueOf(mnemonic.trim().toUpperCase());
		}catch(IllegalArgumentException e){
			return null;
		}
	}
	private Integer getOpcode(String mnemonic){
		VMI i=resolveVMI(mnemonic);
		if(i==null) return null;
		return generator.getOpCodes().get(i);
	}
	private InstructionFormat getInstructionFormat(String mnemonic){
		VMI instruction=resolveVMI(mnemonic);
		if(instruction==null){
			throw new RuntimeException("Unknown instruction: "+mnemonic);
		}
		InstructionFormat format=InstructionFormatMap.get(instruction);
		if(format==null){
			throw new RuntimeException("Unknown instruction format: "+mnemonic);
		}
		return format;
	}
	// ============================================================
	// 操作数解析
	// ============================================================
	private void parseOperand(TokenReader tokens,OperandType type,int idx) throws IOException{
		while(tokens.has()&&tokens.is(TokenType.Symbol,",")){
			tokens.next();
		}
		if(!tokens.has()){
			throw new RuntimeException("Missing operand at position "+idx);
		}
		Token token=tokens.getToken();
		switch(type){
			case REGISTER:
				parseRegister(token);
				tokens.next();
				break;
			case MEM_BASE_ID:
				switch(token.string){
					case "HEAP" -> writeImmediate(OperandType.IMMEDIATE8,0);
					case "RODATA" -> writeImmediate(OperandType.IMMEDIATE8,1);
					case "RWDATA" -> writeImmediate(OperandType.IMMEDIATE8,2);
					case "STACK" -> writeImmediate(OperandType.IMMEDIATE8,3);
					case "TLS" -> writeImmediate(OperandType.IMMEDIATE8,4);
					case "FRAME" -> writeImmediate(OperandType.IMMEDIATE8,5);
					default -> throw new RuntimeException("Unsupported memory base type");
				}
				break;
			case IMMEDIATE8:
			case IMMEDIATE16:
			case IMMEDIATE32:{
				long imm=parseLongValue(token);
				writeImmediate(type,imm);
				tokens.next();
			}
			break;
			case IMMEDIATE64:{
				try{
					long imm=parseLongValue(token);
					writeImmediate(type,imm);
					tokens.next();
				}catch(Exception e){
					String label=token.string;
					int size=OperandType.getOperandSize(type);
					if(size!=8){
						throw new RuntimeException("Operand size check failed");
					}
					writeLabel(label,size);
					tokens.next();
				}
				break;
			}
			case ABSOLUTE_ADDRESS:{
				// call_native 的第二操作数（module 槽）：数字直接写，标签发 RELOC_ABS64
				int size=OperandType.getOperandSize(type);
				if(token.type==TokenType.NumberLiteral){
					vmModuleBuilder.writeLong(parseLongValue(token));
				}
				else{
					vmModuleBuilder.addRelocation(token.string,RELOC_ABS64,size);
					vmModuleBuilder.writeLong(0);
				}
				tokens.next();
				break;
			}
			case NATIVE_ID:{
				int size=OperandType.getOperandSize(type);
				if(size!=8){
					throw new RuntimeException("Operand size check failed");
				}
				vmModuleBuilder.addRelocation(token.string,RELOC_CALL_NATIVE,size);
				ConstantInfo nativeId=vmModuleBuilder.getConstant(token.string);
				if(nativeId==null){
					throw new RuntimeException("Unknown native ID: "+token.string);
				}
				vmModuleBuilder.writeLong(((Number)nativeId.value).longValue());
				tokens.next();
				break;
			}
			case MODULE_INTERNAL_OFFSET:{
				String label=token.string;
				int size=OperandType.getOperandSize(type);
				if(size!=4){
					throw new RuntimeException("Operand size check failed");
				}
				writeLabel(label,size);
				tokens.next();
				break;
			}
			default:
				throw new RuntimeException("Unsupported operand type: "+type);
		}
	}
	private void parseRegister(Token token) throws IOException{
		String regName=token.string;
		if(!regName.startsWith("r")){
			throw new RuntimeException("Invalid register: "+regName);
		}
		int regNum;
		try{
			regNum=Integer.parseInt(regName.substring(1));
		}catch(NumberFormatException e){
			throw new RuntimeException("Invalid register number: "+regName);
		}
		if(regNum<0||regNum>63){
			throw new RuntimeException("Register out of range: "+regName);
		}
		vmModuleBuilder.writeByte(regNum);
	}
	private void writeImmediate(OperandType type,long value) throws IOException{
		switch(type){
			case IMMEDIATE8 -> vmModuleBuilder.writeByte((int)value);
			case IMMEDIATE16 -> vmModuleBuilder.writeShort((int)value);
			case IMMEDIATE32 -> vmModuleBuilder.writeInt((int)value);
			case IMMEDIATE64 -> vmModuleBuilder.writeLong(value);
			default -> throw new RuntimeException("Invalid immediate type: "+type);
		}
	}
	private long parseLongValue(Token token){
		String s=token.string;
		if(s.startsWith("0x")){
			return Long.parseUnsignedLong(s.substring(2),16);
		}
		if(s.toLowerCase().endsWith("l")){
			s=s.substring(0,s.length()-1);
		}
		return Long.parseLong(s);
	}
	// ============================================================
	// 标签写出
	// ============================================================
	private void writeLabel(String label,int size) throws IOException{
		if(label.startsWith("&c:")){
			// A1.8/B.19：函数地址（函数指针值）。标签形如 "&c:<函数名>"，链接器按
			// RELOC_CODE_REF 解析成**模块内 code 偏移** —— 与 VTable 槽里的值同语义，
			// 正是 VM CALL_INDIRECT 直接赋给 pc 的形式。
			vmModuleBuilder.addRelocation(label.substring(3),RELOC_CODE_REF,size);
			if(size==4) vmModuleBuilder.writeInt(0);
			else if(size==8) vmModuleBuilder.writeLong(0);
		}
		else if(vmModuleBuilder.hasConstant(label)){
			vmModuleBuilder.addRelocation(label,RELOC_RODATA_REF,size);
			if(size==4) vmModuleBuilder.writeInt(0);
			else if(size==8) vmModuleBuilder.writeLong(0);
		}
		else if(vmModuleBuilder.hasRwSymbol(label)){
			vmModuleBuilder.addRelocation(label,RELOC_RWDATA_REF,size);
			if(size==4) vmModuleBuilder.writeInt(0);
			else if(size==8) vmModuleBuilder.writeLong(0);
		}
		else if(labelMap.containsKey(label)){
			// 4 字节跳转目标是 rel32（VM 按“下一条指令 + 偏移”解释），必须走
			// RELOC_LABEL 由链接器换算；8 字节函数地址仍用 RELOC_CODE_REF。
			vmModuleBuilder.addRelocation(label,size==4?RELOC_LABEL:RELOC_CODE_REF,size);
			if(size==4) vmModuleBuilder.writeInt(0);
			else if(size==8) vmModuleBuilder.writeLong(0);
		}
		else if(vmModuleBuilder.isImportSymbol(label)){
			int importIdx=vmModuleBuilder.findImportIndex(label);
			if(importIdx<0){
				throw new RuntimeException("Import constant not found: "+label);
			}
			vmModuleBuilder.addRelocation(label,RELOC_IMPORT_CONSTANT,size);
			System.out.println("    -> import constant "+label+" (idx="+importIdx+", patch="+vmModuleBuilder.getCurrentCodePc()+")");
			if(size==4) vmModuleBuilder.writeInt(importIdx);
			else if(size==8) vmModuleBuilder.writeLong(importIdx);
		}
		else{
			throw new RuntimeException("Unknown label: "+label);
		}
	}
	// ============================================================
	// 导出/导入元数据收集
	// ============================================================
	private void collectExports(){
		for(ExportInfo info: vmModuleBuilder.getExports()){
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(info.name);
			switch(info.entry.kind){
				case ExportEntry.KIND_FUNCTION -> {
					Integer addr=labelMap.get(info.name);
					if(addr==null) throw new RuntimeException("Export function not found: "+info.name);
					info.entry.address=addr;
				}
				case ExportEntry.KIND_CONSTANT -> {
					long off=vmModuleBuilder.getConstantOffset(info.name);
					if(off<0) throw new RuntimeException("Export constant not found: "+info.name);
					info.entry.address=(int)off;
				}
				case ExportEntry.KIND_RW_DATA -> {
					Long rwAddr=vmModuleBuilder.getRwSymbolOffset(info.name);
					if(rwAddr==null) throw new RuntimeException("Export RW symbol not found: "+info.name);
					info.entry.address=rwAddr.intValue();
				}
				case ExportEntry.KIND_VTABLE -> {
					Integer vtAddr=labelMap.get(info.name);
					if(vtAddr==null) throw new RuntimeException("Export vtable not found: "+info.name);
					info.entry.address=vtAddr;
				}
				default -> throw new RuntimeException("Unknown export kind: "+info.entry.kind);
			}
		}
	}
	private void collectImports(){
		for(ImportInfo info: vmModuleBuilder.getImports()){
			info.entry.nameOffset=vmModuleBuilder.addStringToPool(info.name);
			if(info.moduleName!=null&&!info.moduleName.isEmpty()){
				info.entry.moduleNameOffset=vmModuleBuilder.addStringToPool(info.moduleName);
			}
			else{
				info.entry.moduleNameOffset=0;
			}
		}
	}
	// ============================================================
	// 编译 + 符号文件
	// ============================================================
	public ASMResult compileWithSym(String moduleName,String asmCode){
		byte[] vmm=compile(moduleName,asmCode);
		if(vmm==null) return null;
		try{
			byte[] vsym=buildSymFile(moduleName);
			return new ASMResult(vmm,vsym);
		}catch(Exception e){
			e.printStackTrace();
			return null;
		}
	}
	/**
	 * 构建 .vsym 符号文件字节
	 * <p>
	 * 格式（全部大端序）：
	 * [4]  magic       = "VSYM"
	 * [4]  version     = 1
	 * [UTF] moduleName
	 * [4]  labelCount
	 * foreach:
	 * [4]  offset
	 * [UTF] name
	 */
	private byte[] buildSymFile(String moduleName) throws IOException{
		// 1. 收集导出名（已在 .vmm exports 表里，不再放进 .vsym）
		Set<String> exportedNames=new HashSet<>();
		for(ExportInfo info: vmModuleBuilder.getExports()){
			exportedNames.add(info.name);
		}
		// 2. 本地标签
		List<Map.Entry<String,Integer>> locals=new ArrayList<>();
		for(Map.Entry<String,Integer> e: labelMap.entrySet()){
			if(!exportedNames.contains(e.getKey())){
				locals.add(e);
			}
		}
		locals.sort(Map.Entry.comparingByValue());
		// 3. 写入
		ResetableBAOSWithDOS out=ResetableBAOSWithDOS.get();
		out.writeBytes("VSYM");
		out.writeInt(1);
		out.writeUTF(moduleName);
		out.writeInt(locals.size());
		for(Map.Entry<String,Integer> e: locals){
			out.writeInt(e.getValue());
			out.writeUTF(e.getKey());
		}
		out.flush();
		return out.toByteArray();
	}
}