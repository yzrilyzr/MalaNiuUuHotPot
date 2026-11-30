package yzrilyzr.niuuu.codegen;
import yzrilyzr.niuuu.ir.NiuUuIRCodeBlock;
import yzrilyzr.niuuu.linker.NiuUuObjectFile;

public interface NiuUuCodeGenerator{
	NiuUuObjectFile generate(NiuUuIRCodeBlock func);
}
