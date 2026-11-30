// platformimpl/x86_64/JITCompiler.cpp —— 基于 Xbyak 的 x86_64 函数级 JIT。
// 平台相关实现：机器码生成、运行时 helper、递归 stub 修补。
#include "JITCompiler.h"
#include "HotPotVM.h"
#include "VMModule.h"
#include "VMControlRegisters.h"
#include "vmcustom/vm_instructions.h"
#include "xbyak.h"
#include "xbyak_util.h"
#include <cmath>
#include <cstring>
#include <cstdio>
#include <vector>
#include <unordered_map>
#include <unordered_set>

#if defined(_WIN32)
#include <windows.h>
#endif

using namespace Xbyak;
using namespace yzrilyzr_hotpotvm;

namespace {
// ========== TEMP-DIAG：崩溃 RIP 打印（仅定位用，调试完删除） ==========
// JIT 缓冲基址/大小（编译时更新；缓冲不移动，地址跨运行可变 → 一律打相对偏移）
// static uint8_t *g_jit_buf_base = nullptr;
// static size_t g_jit_buf_size = 0;
// #if defined(_WIN32)
// static LONG WINAPI jitFaultHandler(PEXCEPTION_POINTERS ep) {
//     if (ep->ExceptionRecord->ExceptionCode == EXCEPTION_ACCESS_VIOLATION) {
//         auto *ctx = ep->ContextRecord;
//         uint64_t rip = (uint64_t)ctx->Rip;
//         uint64_t jit_off = (g_jit_buf_base && rip >= (uint64_t)g_jit_buf_base && rip < (uint64_t)g_jit_buf_base + g_jit_buf_size)
//                                ? rip - (uint64_t)g_jit_buf_base
//                                : 0xFFFFFFFFFFFFFFFFULL;
//         fprintf(stderr, "[JIT-FAULT] rip=%llx jit_off=%llx (buf=%llx+%zx) rw=%d fault=%llx\n",
//                 (unsigned long long)rip, (unsigned long long)jit_off,
//                 (unsigned long long)(uintptr_t)g_jit_buf_base, g_jit_buf_size,
//                 (int)ep->ExceptionRecord->ExceptionInformation[0],
//                 (unsigned long long)ep->ExceptionRecord->ExceptionInformation[1]);
//         fprintf(stderr, "[JIT-FAULT] r10=%llx r11=%llx r12=%llx r13=%llx rbx=%llx rbp=%llx rcx=%llx rdx=%llx r8=%llx r9=%llx rax=%llx rsp=%llx\n",
//                 (unsigned long long)ctx->R10, (unsigned long long)ctx->R11,
//                 (unsigned long long)ctx->R12, (unsigned long long)ctx->R13,
//                 (unsigned long long)ctx->Rbx, (unsigned long long)ctx->Rbp,
//                 (unsigned long long)ctx->Rcx, (unsigned long long)ctx->Rdx,
//                 (unsigned long long)ctx->R8, (unsigned long long)ctx->R9,
//                 (unsigned long long)ctx->Rax, (unsigned long long)ctx->Rsp);
//         // 返回链 + 附近栈窗口（最多 32 个 qword），标注是否落在 JIT 缓冲内
//         uint64_t sp = (uint64_t)ctx->Rsp;
//         for (int i = 0; i < 32; ++i) {
//             uint64_t v = 0;
//             if (sp + (uint64_t)i * 8 + 8 >= sp && sp + (uint64_t)i * 8 + 8 < sp + 0x800) {
//                 memcpy(&v, (const void *)(sp + (uint64_t)i * 8), 8);
//             }
//             uint64_t off = (g_jit_buf_base && v >= (uint64_t)g_jit_buf_base && v < (uint64_t)g_jit_buf_base + g_jit_buf_size)
//                                ? v - (uint64_t)g_jit_buf_base
//                                : 0xFFFFFFFFFFFFFFFFULL;
//             fprintf(stderr, "[JIT-FAULT] stk[%d]=%llx jit_off=%llx\n", i, (unsigned long long)v, (unsigned long long)off);
//         }
//         MEMORY_BASIC_INFORMATION mbi;
//         if (VirtualQuery((LPCVOID)rip, &mbi, sizeof(mbi))) {
//             HMODULE h = (HMODULE)mbi.AllocationBase;
//             wchar_t name[MAX_PATH];
//             if (h && GetModuleFileNameW(h, name, MAX_PATH) > 0) {
//                 fprintf(stderr, "[JIT-FAULT] in module: %ls base=%llx off=%llx\n", name, (unsigned long long)(uintptr_t)h,
//                         (unsigned long long)(rip - (uint64_t)(uintptr_t)h));
//             } else {
//                 fprintf(stderr, "[JIT-FAULT] rip not in module base=%llx\n", (unsigned long long)(uintptr_t)mbi.AllocationBase);
//             }
//         }
//     }
//     return EXCEPTION_CONTINUE_SEARCH;
// }
// static void installJitFaultHandler() {
//     static std::once_flag flag;
//     std::call_once(flag, []() { AddVectoredExceptionHandler(1, jitFaultHandler); });
// }
// #else
// static void installJitFaultHandler() {}
// #endif

// ========== 线程上下文（解释器通过 jitSetThreadContext 设置，JIT prologue 读取） ==========
thread_local uint64_t t_mem_base = 0;
thread_local uint64_t t_stack_base = 0;
thread_local uint64_t t_tls_base = 0;

// JIT prologue 调用的上下文获取函数（参数：uint64_t* mem, uint64_t* stack, uint64_t* tls）
extern "C" void jit_get_context(uint64_t *mem, uint64_t *stack, uint64_t *tls) {
    *mem = t_mem_base;
    *stack = t_stack_base;
    *tls = t_tls_base;
}
// 原生函数调用桥（NativeFunc 签名）
extern "C" void jit_call_native(HotPotVM *vm, VMModule *mod, uint64_t *regs, uint64_t func, uint8_t argc) {
    // TEMP-DBG:
    // fprintf(stderr, "[DBG-NATIVE] vm=%p mod=%p func=%llx argc=%u ra=%llx\n", (void *)vm, (void *)mod,
    //         (unsigned long long)func, (unsigned)argc, (unsigned long long)_ReturnAddress());
    ((NativeFunc)func)(vm, mod, &regs[1], argc, &regs[0]);
}
// 与解释器 CodeDispatch.inc 一致：分配块前 8 字节存调用点 pc，VM 侧偏移为 mem+8。
extern "C" uint64_t jit_vm_allocate(HotPotVM *vm, uint64_t size, uint64_t instrPc) {
    uint64_t mem = vm->allocateHeapMemory(size + 8);
    memcpy(vm->getMemoryData() + mem, &instrPc, 8);
    return mem + 8;
}
// 运行时入口日志（临时诊断，已禁用）。
// TEMP-DBG:
// extern "C" void jit_dbg_entry(uint64_t entry_addr, uint64_t vm, uint64_t mod, uint64_t regs, uint64_t state) {
//     fprintf(stderr, "[DBG-ENTRY] entry=%llx vm=%llx mod=%llx regs=%llx state=%llx\n",
//             (unsigned long long)entry_addr, (unsigned long long)vm, (unsigned long long)mod,
//             (unsigned long long)regs, (unsigned long long)state);
// }
extern "C" uint64_t jit_vm_reallocate(HotPotVM *vm, uint64_t old_off, uint64_t new_size, uint64_t instrPc) {
    uint64_t mem = vm->reallocateHeapMemory(old_off - 8, new_size + 8);
    memcpy(vm->getMemoryData() + mem, &instrPc, 8);
    return mem + 8;
}
extern "C" void jit_vm_free(HotPotVM *vm, uint64_t off) { vm->freeHeapMemory(off - 8); }
extern "C" void jit_memcpy_vm(HotPotVM *vm, uint64_t mem_base, uint64_t dst, uint64_t src, uint64_t size) {
    memcpy((void *)(mem_base + dst), (const void *)(mem_base + src), size);
}
extern "C" void jit_memmove_vm(HotPotVM *vm, uint64_t mem_base, uint64_t dst, uint64_t src, uint64_t size) {
    memmove((void *)(mem_base + dst), (const void *)(mem_base + src), size);
}

}  // namespace

void yzrilyzr_hotpotvm::jitSetThreadContext(uint64_t mem_base, uint64_t stack_base, uint64_t tls_base) {
    t_mem_base = mem_base;
    t_stack_base = stack_base;
    t_tls_base = tls_base;
}

namespace yzrilyzr_hotpotvm {
namespace {

// ========== 持久寄存器分配 ==========
// Win64 非易失寄存器：r12 = sp, r13 = fp, r14 = regs, r15 = state,
//                     rbx = mem_base, rbp = stack_base。
// vm 不占寄存器，存在 state.vm（+48），helper/native 调用时按需加载；
// sp/fp 放非易失寄存器后，native 调用不再需要 push/pop 保存。
// 每个 JIT 函数在 prologue 一次性预留 0x28（32B shadow + 8B 对齐），
// 函数体内 rsp 恒 ≡0，helper/native 调用无需反复 sub/add rsp。

class JITCompilerImpl : public CodeGenerator {
    HotPotVM *vm;
    VMModule *mod;
    // TEMP-DIAG（崩溃 RIP 定位用，现已注释）：size_t allocSize;  // 构造函数传入的缓冲总大小
    // 跨函数持久：目标 abs_addr -> 指向它的 stub 位置（该函数编译完成后统一 patch）
    std::unordered_map<uint64_t, std::vector<uint8_t *>> stub_targets;
    // 跨函数持久：abs_addr -> 内部入口 tail_entry（JIT 内部调用 jmp 目标，继承 sp/fp）
    std::unordered_map<uint64_t, uint8_t *> tail_entries;
    // 单次编译的独立上下文（嵌套编译时互不污染）
    struct CompileCtx {
        std::unordered_map<uint32_t, Label> jump_labels;
        std::unordered_map<uint64_t, Label> ret_labels;  // ret_pc -> CALL 之后的继续点
        Label back_to_interp;
    };
    bool failed;
    Xbyak::util::Cpu cpu;
    // TEMP-DBG: uint64_t cur_entry_abs;

   public:
    NO_DEFAULT_COPY(JITCompilerImpl)
    JITCompilerImpl(HotPotVM *vm, size_t size) : CodeGenerator(size), vm(vm), mod(nullptr), failed(false) {
        // TEMP-DIAG: allocSize(size),
        // 默认 NEAR 跳转：函数代码较长时短跳（disp8）易超出范围抛 ERR_LABEL_IS_TOO_FAR
        setDefaultJmpNEAR(true);
        resetXmmCache();
    }

    void *compile(VMModule *m, uint64_t entry_pc) {
        if (!m || entry_pc >= m->code.length) return nullptr;
        // 嵌套编译（A 编译中同步编译 B）时保护/恢复 mod 成员
        struct ModGuard {
            VMModule *&ref;
            VMModule *saved;
            ModGuard(VMModule *&r, VMModule *m) : ref(r), saved(r) { ref = m; }
            ~ModGuard() { ref = saved; }
        } mg(mod, m);
        // 嵌套编译时保存/恢复 XMM 缓存的编译期状态（运行时状态由 spill/invalidate 保证）
        struct XmmGuard {
            int (*reg)[XMM_COUNT];
            bool (*dirty)[XMM_COUNT];
            int savedReg[XMM_COUNT];
            bool savedDirty[XMM_COUNT];
            XmmGuard(int (*r)[XMM_COUNT], bool (*d)[XMM_COUNT]) : reg(r), dirty(d) {
                memcpy(savedReg, r, sizeof(savedReg));
                memcpy(savedDirty, d, sizeof(savedDirty));
            }
            ~XmmGuard() { memcpy(*reg, savedReg, sizeof(savedReg)); memcpy(*dirty, savedDirty, sizeof(savedDirty)); }
        } xg(&xmmReg, &xmmDirty);
        failed = false;
        // TEMP-DBG: cur_entry_abs = m->code_base + entry_pc;
        // TEMP-DIAG:
        // installJitFaultHandler();
        // g_jit_buf_base = (uint8_t *)getCode();
        // g_jit_buf_size = allocSize;
        CompileCtx ctx;
        Label body_label;
        uint8_t *tail_entry = nullptr;  // 内部入口（JIT 内部调用 jmp 目标）
        uint8_t *func_entry = (uint8_t *)getCurr();  // 本函数入口（嵌套编译共享缓冲，不能依赖 getCode()）

        const uint8_t *cbase = vm->getMemoryData() + mod->code_base;
        uint32_t code_size = mod->code.length;

        // ===== 第一遍：控制流扫描（可达块 + 跳转目标 + 调用点返回地址） =====
        std::unordered_set<uint32_t> reachable;
        std::unordered_set<uint32_t> scanned;
        std::vector<uint32_t> worklist;
        worklist.push_back((uint32_t)entry_pc);
        reachable.insert((uint32_t)entry_pc);
        ctx.jump_labels[(uint32_t)entry_pc] = Label();
        while (!worklist.empty()) {
            uint32_t pc = worklist.back();
            worklist.pop_back();
            if (scanned.count(pc)) continue;
            scanned.insert(pc);
            // 线性扫描本块直到 RETURN/HALT
            while (pc < code_size) {
                uint8_t op = cbase[pc];
                if (op == VMI::HALT || op == VMI::RETURN) break;
                const OpFormat& fmt = InstructionFormat::get(op);
                if (fmt.count == 0) {
                    // LEAVE and other valid zero-operand instructions must not reject a function.
                    if (op != VMI::MEMORY_FENCE && op != VMI::NO_OPERATION && op != VMI::LEAVE) break;
                }
                uint32_t after = pc + 1;
                bool has_jump = false;
                int64_t jtarget = 0;
                for (uint8_t i = 0; i < fmt.count; ++i) {
                    OperandType t = (OperandType)fmt.types[i];
                    uint32_t sz = fmt.sizes[i];
                    if (after > code_size || sz > code_size - after) return nullptr;
                    // 跳转偏移为 rel32：目标 = 偏移操作数末尾 + 有符号偏移。
                    if (t == OperandType::MODULE_INTERNAL_OFFSET && isJumpOp(op)) {
                        uint32_t off;
                        memcpy(&off, cbase + after, 4);
                        has_jump = true;
                        jtarget = (int64_t)(after + sz) + (int32_t)off;
                    }
                    after += sz;
                }
                // 新调用约定：CALL 只压 8 字节返回地址，返回点 = 操作数末尾。
                if (op == VMI::CALL_RELATIVE_32 || op == VMI::CALL_ABSOLUTE_64) {
                    if (!ctx.ret_labels.count(after)) ctx.ret_labels[after] = Label();
                }
                if (has_jump) {
                    if (jtarget < 0 || jtarget >= code_size) { failed = true; return nullptr; }
                    uint32_t jt = (uint32_t)jtarget;
                    if (!ctx.jump_labels.count(jt)) ctx.jump_labels[jt] = Label();
                    if (!reachable.count(jt)) { reachable.insert(jt); worklist.push_back(jt); }
                }
                pc = after;
                if (op == VMI::JUMP) break;
            }
        }

        // ===== 第二遍：生成机器码 =====
        // 主入口 func_entry（解释器进入）：完整 prologue，从 state 读 sp/fp。
        // Windows x64 ABI：参数 = rcx(vm), rdx(mod), r8(regs), r9(state)
        push(rbp);
        push(rbx);
        push(r12);
        push(r13);
        push(r14);
        push(r15);
        mov(r14, r8);   // regs
        mov(r15, r9);   // state
        mov(qword[r15 + 48], rcx);  // vm 存入 state，供 helper/native 调用取用
        // TEMP-DBG: 记录 func_entry 运行时入口（此时 r12/r13 尚未装载，仍 push/pop 保护）
        // push(r12);
        // push(r13);
        // sub(rsp, 0x28);
        // mov(rax, (uint64_t)func_entry);
        // mov(rcx, rax);
        // mov(rdx, r12);
        // mov(r8, r13);
        // mov(r9, r14);
        // mov(qword[rsp + 0x20], r15);  // 第 5 参数 state
        // mov(rax, (uint64_t)(void *)jit_dbg_entry);
        // call(rax);
        // add(rsp, 0x28);
        // pop(r13);
        // pop(r12);
        // 调 jit_get_context(&mem, &stack, &tls)：32B shadow + 3 槽 + 对齐（进入 rsp≡8，push6 后仍≡8 → sub 0x38 → rsp≡0）
        sub(rsp, 0x38);
        lea(rax, ptr[rsp + 0x20]);
        mov(rcx, rax);  // &mem 槽
        lea(rax, ptr[rsp + 0x28]);
        mov(rdx, rax);  // &stack 槽
        lea(rax, ptr[rsp + 0x30]);
        mov(r8, rax);   // &tls 槽
        mov(rax, (uint64_t)(void *)jit_get_context);
        call(rax);
        mov(rbx, ptr[rsp + 0x20]);      // mem_base
        mov(rbp, ptr[rsp + 0x28]);      // stack_base
        mov(rax, ptr[rsp + 0x30]);
        mov(qword[r15 + 40], rax);      // tls_base（BASE_TLS 计算 tls-mem 偏移用）
        add(rsp, 0x38);
        mov(r12, ptr[r15]);      // sp（非易失）
        mov(r13, ptr[r15 + 8]);  // fp（非易失）
        sub(rsp, 0x28);          // 预留 shadow + 对齐；函数体内 rsp≡0
        mov(qword[r15 + 32], rsp);  // native_sp = 函数体 rsp
        jmp(ctx.jump_labels[(uint32_t)entry_pc]);
        // 内部入口：共享 VM 寄存器，仅保留 CALL 的原生返回地址。
        tail_entry = (uint8_t *)getCurr();
        // CALL 压了返回地址（rsp≡8），sub 0x28 后 rsp≡0，与 root 函数体一致。
        sub(rsp, 0x28);
        jmp(ctx.jump_labels[(uint32_t)entry_pc]);
        L(body_label);

        // 块遍历（按 pc 排序，保证确定性）
        std::vector<uint32_t> blocks(reachable.begin(), reachable.end());
        std::sort(blocks.begin(), blocks.end());
        for (uint32_t bpc : blocks) {
            auto jl = ctx.jump_labels.find(bpc);
            if (jl != ctx.jump_labels.end()) L(jl->second);
            uint32_t pc = bpc;
            while (pc < code_size) {
                // 进入其他块起点时停下，交给该块遍历（避免 Label 重复定义/代码重复）
                if (pc != bpc && ctx.jump_labels.count(pc)) break;
                uint8_t op = cbase[pc];
                if (op == VMI::HALT) { emitSideExit(ctx, pc); break; }
                uint32_t after = pc + 1;
                // 解析操作数（与第一遍一致的顺序）
                const OpFormat& fmt = InstructionFormat::get(op);
                std::vector<uint32_t> operands;  // 操作数在模块字节码中的偏移
                uint32_t jtarget = 0xFFFFFFFFU;
                bool has_jump = false;
                for (uint8_t i = 0; i < fmt.count; ++i) {
                    OperandType t = (OperandType)fmt.types[i];
                    uint32_t sz = fmt.sizes[i];
                    if (after > code_size || sz > code_size - after) return nullptr;
                    // 跳转偏移为 rel32：目标 = 偏移操作数末尾 + 有符号偏移（与第一遍一致）。
                    if (t == OperandType::MODULE_INTERNAL_OFFSET && isJumpOp(op)) {
                        uint32_t off;
                        memcpy(&off, cbase + after, 4);
                        has_jump = true;
                        jtarget = (uint32_t)((int64_t)(after + sz) + (int32_t)off);
                    }
                    operands.push_back(after);
                    after += sz;
                }
                uint32_t ret_pc = after;  // CALL 之后的 pc

                if (!emitInstruction(op, operands, jtarget, has_jump, ret_pc, ctx)) {
                    // Preserve compiled prefixes; interpret the unsupported instruction.
                    emitSideExit(ctx, pc);
                    break;
                }
                pc = after;
                // RETURN and unconditional JUMP terminate this block after emission.
                if (op == VMI::RETURN || op == VMI::JUMP) break;
            }
        }

        // 回解释器 epilogue（共享）
        L(ctx.back_to_interp);
        mov(ptr[r15], r12);      // sp
        mov(ptr[r15 + 8], r13);  // fp
        // module（state+16）由解释器入口设置，JIT 内不切换模块，无需写回。
        mov(rsp, qword[r15 + 32]);
        add(rsp, 0x28);          // 释放函数体预留的 shadow/对齐区
        pop(r15);
        pop(r14);
        pop(r13);
        pop(r12);
        pop(rbx);
        pop(rbp);
        ret();

        // ===== 收尾：记录内部入口 + patch 指向本函数的 stub =====
        uint64_t self_abs = mod->code_base + entry_pc;
        // TEMP-DBG:
        // fprintf(stderr, "[JIT-DBG] compile done abs=%llx func=%p tail=%p\n",
        //         (unsigned long long)self_abs, func_entry, tail_entry);
        // {
        //     // TEMP-DUMP: 整个已用缓冲写到文件（最后一次编译=最外层函数，内容最全；bin/ 已在 .gitignore）
        //     char dump_path[256];
        //     snprintf(dump_path, sizeof(dump_path), "D:/Projects/CPP/libs_cpp/bin/jit_dump_%llx.bin", (unsigned long long)self_abs);
        //     FILE *dumpf = fopen(dump_path, "wb");
        //     if (dumpf) {
        //         const uint8_t *base = (const uint8_t *)getCode();
        //         const uint8_t *cur = (const uint8_t *)getCurr();
        //         fwrite(base, 1, (size_t)(cur - base), dumpf);
        //         fclose(dumpf);
        //     }
        // }
        if (tail_entry) tail_entries[self_abs] = tail_entry;
        auto sit = stub_targets.find(self_abs);
        if (sit != stub_targets.end()) {
            uint8_t *target = tail_entry ? tail_entry : func_entry;
            for (uint8_t *stub : sit->second) {
                int32_t rel = (int32_t)(target - (stub + 5));
                *(uint32_t *)(stub + 1) = (uint32_t)rel;
            }
            stub_targets.erase(sit);
        }
        return (void *)func_entry;
    }

   private:
    static bool isJumpOp(uint8_t op) {
        return op == VMI::JUMP || op == VMI::JUMP_IF_ZERO || op == VMI::JUMP_IF_NON_ZERO ||
               op == VMI::JUMP_IF_EQUAL || op == VMI::JUMP_IF_NOT_EQUAL || op == VMI::JUMP_IF_LESS_INT ||
               op == VMI::JUMP_IF_LESS_EQUAL_INT || op == VMI::JUMP_IF_GREATER_INT || op == VMI::JUMP_IF_GREATER_EQUAL_INT ||
               op == VMI::JUMP_IF_LESS_UNSIGNED || op == VMI::JUMP_IF_LESS_EQUAL_UNSIGNED ||
               op == VMI::JUMP_IF_GREATER_UNSIGNED || op == VMI::JUMP_IF_GREATER_EQUAL_UNSIGNED ||
               op == VMI::JUMP_IF_EQUAL_IMM || op == VMI::JUMP_IF_NOT_EQUAL_IMM || op == VMI::JUMP_IF_LESS_INT_IMM ||
               op == VMI::JUMP_IF_GREATER_INT_IMM ||
               op == VMI::JUMP_IF_EQUAL_FLOAT_64 || op == VMI::JUMP_IF_NOT_EQUAL_FLOAT_64 ||
               op == VMI::JUMP_IF_LESS_FLOAT_64 || op == VMI::JUMP_IF_LESS_EQUAL_FLOAT_64 ||
               op == VMI::JUMP_IF_GREATER_FLOAT_64 || op == VMI::JUMP_IF_GREATER_EQUAL_FLOAT_64;
    }
    // ========== VM 浮点寄存器缓存（xmm6~xmm15 在 Win64 下非易失） ==========
    // 缓存的 VM 寄存器值保持在宿主 XMM 里，避免每条浮点指令都读写 regs[] 数组。
    // 在原生调用/helper/侧退出前 spillAll() 写回，调用后 invalidateAll() 失效。
    static constexpr int XMM_BASE = 6, XMM_COUNT = 10;
    int xmmReg[XMM_COUNT];
    bool xmmDirty[XMM_COUNT];
    void resetXmmCache() {
        for (int i = 0; i < XMM_COUNT; ++i) { xmmReg[i] = -1; xmmDirty[i] = false; }
    }
    int findXmm(int n) const {
        for (int i = 0; i < XMM_COUNT; ++i) if (xmmReg[i] == n) return i;
        return -1;
    }
    void spillXmm(int i) {
        if (xmmDirty[i]) {
            mov(qword[r14 + xmmReg[i] * 8], Xmm(XMM_BASE + i));
            xmmDirty[i] = false;
        }
    }
    void spillAll() { for (int i = 0; i < XMM_COUNT; ++i) spillXmm(i); }
    void invalidateReg(int n) {
        int i = findXmm(n);
        if (i >= 0) { xmmReg[i] = -1; xmmDirty[i] = false; }
    }
    void invalidateAll() { resetXmmCache(); }
    // 分配一个缓存槽给 VM 寄存器 n（如已缓存直接复用；槽满则溢出最旧的一个）。
    int allocXmm(int n) {
        int i = findXmm(n);
        if (i >= 0) return i;
        for (i = 0; i < XMM_COUNT; ++i) if (xmmReg[i] < 0) break;
        if (i == XMM_COUNT) { i = 0; spillXmm(i); }
        xmmReg[i] = n;
        xmmDirty[i] = false;
        return i;
    }
    void loadD(int n, const Xmm &dst) {
        int i = findXmm(n);
        if (i >= 0) movsd(dst, Xmm(XMM_BASE + i));
        else movsd(dst, qword[r14 + n * 8]);
    }
    void storeD(int n, const Xmm &src) {
        int i = allocXmm(n);
        movsd(Xmm(XMM_BASE + i), src);
        xmmDirty[i] = true;
    }
    // 读 VM 寄存器到 rax / 指定 GPR：若该寄存器已作为 double 缓存，从 XMM 取位模式。
    void ldReg(int n) { ldRegTo(n, rax); }
    void ldRegTo(int n, const Reg64 &r) {
        int i = findXmm(n);
        if (i >= 0) movq(r, Xmm(XMM_BASE + i));
        else mov(r, qword[r14 + n * 8]);
    }
    void stReg(int n) { stRegFrom(n, rax); }
    void stRegFrom(int n, const Reg64 &r) { mov(qword[r14 + n * 8], r); invalidateReg(n); }
    // 读操作数（op 的操作数原始偏移列表）
    uint8_t opU8(const std::vector<uint32_t> &ops, int idx) { return *(const uint8_t *)(vm->getMemoryData() + mod->code_base + ops[idx]); }
    uint16_t opU16(const std::vector<uint32_t> &ops, int idx) { uint16_t v; memcpy(&v, vm->getMemoryData() + mod->code_base + ops[idx], 2); return v; }
    uint32_t opU32(const std::vector<uint32_t> &ops, int idx) { uint32_t v; memcpy(&v, vm->getMemoryData() + mod->code_base + ops[idx], 4); return v; }
    uint64_t opU64(const std::vector<uint32_t> &ops, int idx) { uint64_t v; memcpy(&v, vm->getMemoryData() + mod->code_base + ops[idx], 8); return v; }

    // 生成一条指令。operands[i] 是操作数在模块字节码中的偏移。
    bool emitInstruction(uint8_t op, const std::vector<uint32_t> &ops, uint32_t jtarget, bool has_jump,
                         uint32_t ret_pc, CompileCtx &ctx) {
        switch (op) {
            case VMI::NO_OPERATION:
                return true;
            case VMI::MOVE_BETWEEN_REG: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_IMM_64_TO_REG: {
                int rd = opU8(ops, 0);
                uint64_t imm = opU64(ops, 1);
                mov(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_BASE: {
                int rd = opU8(ops, 0);
                uint8_t base_id = opU8(ops, 1);
                switch (base_id) {
                    case BASE_HEAP: mov(rax, 0); break;
                    case BASE_RODATA: mov(rax, mod->rodata_base); break;
                    case BASE_RWDATA:
                        mov(rax, mod->rwdata_base);
                        break;
                    case BASE_TLS:
                        // tls_base - vm_mem_base：prologue 存于 state.tls（r15+40）。
                        mov(rax, qword[r15 + 40]);
                        sub(rax, rbx);
                        break;
                    default: return false;  // 其余 base id 解释器也不支持
                }
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_BASE_STACK: {
                // stack_base - vm_mem_base（贴近真机 lea rax,[rsp]）
                int rd = opU8(ops, 0);
                mov(rax, rbp);
                sub(rax, rbx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::READ_WRITE_CONTROL_REGISTER: {
                uint8_t rd = opU8(ops, 0), rs = opU8(ops, 2);
                uint16_t csr = opU16(ops, 1);
                if (csr >= VM_CONTROL_REGISTER_COUNT) return false;
                mov(rax, ptr[r15 + 56]);  // control_registers
                mov(rcx, ptr[rax + csr * 8]);
                ldRegTo(rs, rdx);
                mov(ptr[rax + csr * 8], rdx);
                stRegFrom(rd, rcx);
                return true;
            }
            case VMI::SET_CONTROL_REGISTER_BITS: {
                uint8_t rd = opU8(ops, 0), rs = opU8(ops, 2);
                uint16_t csr = opU16(ops, 1);
                if (csr >= VM_CONTROL_REGISTER_COUNT) return false;
                mov(rax, ptr[r15 + 56]);
                mov(rcx, ptr[rax + csr * 8]);
                ldRegTo(rs, rdx);
                or_(rdx, rcx);
                mov(ptr[rax + csr * 8], rdx);
                stRegFrom(rd, rcx);
                return true;
            }
            case VMI::CLEAR_CONTROL_REGISTER_BITS: {
                uint8_t rd = opU8(ops, 0), rs = opU8(ops, 2);
                uint16_t csr = opU16(ops, 1);
                if (csr >= VM_CONTROL_REGISTER_COUNT) return false;
                mov(rax, ptr[r15 + 56]);
                mov(rcx, ptr[rax + csr * 8]);
                ldRegTo(rs, rdx);
                not_(rdx);
                and_(rdx, rcx);
                mov(ptr[rax + csr * 8], rdx);
                stRegFrom(rd, rcx);
                return true;
            }
            case VMI::LOAD_SP: {
                int rd = opU8(ops, 0);
                mov(rax, r12);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_FP: {
                int rd = opU8(ops, 0);
                mov(rax, r13);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_BASE_FRAME: {
                // stack_base + fp - vm_mem_base（贴近真机 lea rax,[rbp]）
                int rd = opU8(ops, 0);
                lea(rax, ptr[rbp + r13]);
                sub(rax, rbx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_EFFECTIVE_ADDRESS: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                int32_t off = (int32_t)opU32(ops, 2);
                ldRegTo(rs, rax);
                add(rax, off);  // imm32 符号扩展，与解释器 int32 偏移一致（帧槽在 fp 之下为负）
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_TO_REG_64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rs, rax);
                mov(rax, qword[rbx + rax + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_TO_REG_32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rs, rax);
                mov(eax, dword[rbx + rax + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_TO_REG_16: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rs, rax);
                movzx(rax, word[rbx + rax + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::LOAD_MEM_TO_REG_8: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rs, rax);
                movzx(rax, byte[rbx + rax + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::STORE_REG_TO_MEM_64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rd, rax);
                mov(rcx, rax);
                ldRegTo(rs, rax);
                mov(qword[rbx + rcx + off], rax);
                return true;
            }
            case VMI::STORE_REG_TO_MEM_32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rd, rax);
                mov(rcx, rax);
                ldRegTo(rs, rax);
                mov(dword[rbx + rcx + off], eax);
                return true;
            }
            case VMI::STORE_REG_TO_MEM_16: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rd, rax);
                mov(rcx, rax);
                ldRegTo(rs, rax);
                mov(word[rbx + rcx + off], ax);
                return true;
            }
            case VMI::STORE_REG_TO_MEM_8: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t off = opU16(ops, 2);
                ldRegTo(rd, rax);
                mov(rcx, rax);
                ldRegTo(rs, rax);
                mov(byte[rbx + rcx + off], al);
                return true;
            }
            // ========== 标量浮点（SSE/SSE2） ==========
            case VMI::ADD_FLOAT_64:
            case VMI::SUBTRACT_FLOAT_64:
            case VMI::MULTIPLY_FLOAT_64:
            case VMI::DIVIDE_FLOAT_64:
            case VMI::MIN_FLOAT_64:
            case VMI::MAX_FLOAT_64: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                loadD(r1, xmm0);
                loadD(r2, xmm1);
                switch (op) {
                    case VMI::ADD_FLOAT_64: addsd(xmm0, xmm1); break;
                    case VMI::SUBTRACT_FLOAT_64: subsd(xmm0, xmm1); break;
                    case VMI::MULTIPLY_FLOAT_64: mulsd(xmm0, xmm1); break;
                    case VMI::DIVIDE_FLOAT_64: divsd(xmm0, xmm1); break;
                    // Equal/unordered operands select r2, including its signed zero/NaN bits.
                    case VMI::MIN_FLOAT_64: minsd(xmm0, xmm1); break;
                    case VMI::MAX_FLOAT_64: maxsd(xmm0, xmm1); break;
                }
                storeD(rd, xmm0);
                return true;
            }
            case VMI::ADD_FLOAT_32:
            case VMI::SUBTRACT_FLOAT_32:
            case VMI::MULTIPLY_FLOAT_32:
            case VMI::DIVIDE_FLOAT_32: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                loadD(r1, xmm0);
                loadD(r2, xmm1);
                switch (op) {
                    case VMI::ADD_FLOAT_32: addss(xmm0, xmm1); break;
                    case VMI::SUBTRACT_FLOAT_32: subss(xmm0, xmm1); break;
                    case VMI::MULTIPLY_FLOAT_32: mulss(xmm0, xmm1); break;
                    case VMI::DIVIDE_FLOAT_32: divss(xmm0, xmm1); break;
                }
                // Every interpreter float32 result clears the upper half of the VM register.
                movd(eax, xmm0);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SQRT_FLOAT_64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                loadD(rs, xmm0);
                sqrtsd(xmm0, xmm0);
                storeD(rd, xmm0);
                return true;
            }
            case VMI::SQRT_FLOAT_32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                loadD(rs, xmm0);
                sqrtss(xmm0, xmm0);
                movd(eax, xmm0);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::NEGATE_FLOAT_64:
            case VMI::ABS_FLOAT_64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                if (op == VMI::NEGATE_FLOAT_64) btc(rax, 63);
                else btr(rax, 63);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::NEGATE_FLOAT_32:
            case VMI::ABS_FLOAT_32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                loadD(rs, xmm1);
                movd(eax, xmm1);
                if (op == VMI::NEGATE_FLOAT_32) xor_(eax, 0x80000000U);
                else and_(eax, 0x7FFFFFFFU);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_EQUAL_FLOAT_64:
            case VMI::COMPARE_NOT_EQUAL_FLOAT_64:
            case VMI::COMPARE_LESS_FLOAT_64:
            case VMI::COMPARE_LESS_EQUAL_FLOAT_64:
            case VMI::COMPARE_GREATER_FLOAT_64:
            case VMI::COMPARE_GREATER_EQUAL_FLOAT_64:
            case VMI::COMPARE_EQUAL_FLOAT_32:
            case VMI::COMPARE_NOT_EQUAL_FLOAT_32:
            case VMI::COMPARE_LESS_FLOAT_32:
            case VMI::COMPARE_LESS_EQUAL_FLOAT_32:
            case VMI::COMPARE_GREATER_FLOAT_32:
            case VMI::COMPARE_GREATER_EQUAL_FLOAT_32: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                bool is32 = op == VMI::COMPARE_EQUAL_FLOAT_32 || op == VMI::COMPARE_NOT_EQUAL_FLOAT_32 ||
                            op == VMI::COMPARE_LESS_FLOAT_32 || op == VMI::COMPARE_LESS_EQUAL_FLOAT_32 ||
                            op == VMI::COMPARE_GREATER_FLOAT_32 || op == VMI::COMPARE_GREATER_EQUAL_FLOAT_32;
                loadD(r1, xmm0);
                loadD(r2, xmm1);
                if (is32) {
                    ucomiss(xmm0, xmm1);
                } else {
                    ucomisd(xmm0, xmm1);
                }
                // Unordered sets ZF/PF/CF: equality and < / <= must exclude it;
                // inequality includes it. > / >= already exclude it via CF.
                switch (op) {
                    case VMI::COMPARE_EQUAL_FLOAT_64:
                    case VMI::COMPARE_EQUAL_FLOAT_32:
                        sete(al); setnp(cl); and_(al, cl); break;
                    case VMI::COMPARE_NOT_EQUAL_FLOAT_64:
                    case VMI::COMPARE_NOT_EQUAL_FLOAT_32:
                        setne(al); setp(cl); or_(al, cl); break;
                    case VMI::COMPARE_LESS_FLOAT_64:
                    case VMI::COMPARE_LESS_FLOAT_32:
                        setb(al); setnp(cl); and_(al, cl); break;
                    case VMI::COMPARE_LESS_EQUAL_FLOAT_64:
                    case VMI::COMPARE_LESS_EQUAL_FLOAT_32:
                        setbe(al); setnp(cl); and_(al, cl); break;
                    case VMI::COMPARE_GREATER_FLOAT_64:
                    case VMI::COMPARE_GREATER_FLOAT_32:
                        seta(al); break;
                    case VMI::COMPARE_GREATER_EQUAL_FLOAT_64:
                    case VMI::COMPARE_GREATER_EQUAL_FLOAT_32:
                        setae(al); break;
                }
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::CONVERT_I64_TO_FLOAT64:
            case VMI::CONVERT_I32_TO_FLOAT64:
            case VMI::CONVERT_I64_TO_FLOAT32:
            case VMI::CONVERT_I32_TO_FLOAT32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                switch (op) {
                    case VMI::CONVERT_I64_TO_FLOAT64: cvtsi2sd(xmm0, rax); break;
                    case VMI::CONVERT_I32_TO_FLOAT64: cvtsi2sd(xmm0, eax); break;
                    case VMI::CONVERT_I64_TO_FLOAT32: cvtsi2ss(xmm0, rax); break;
                    case VMI::CONVERT_I32_TO_FLOAT32: cvtsi2ss(xmm0, eax); break;
                }
                if (op == VMI::CONVERT_I64_TO_FLOAT32 || op == VMI::CONVERT_I32_TO_FLOAT32) {
                    movd(eax, xmm0);
                    stRegFrom(rd, rax);
                } else {
                    storeD(rd, xmm0);
                }
                return true;
            }
            case VMI::CONVERT_FLOAT64_TO_I64:
            case VMI::CONVERT_FLOAT32_TO_I64:
            case VMI::CONVERT_FLOAT64_TO_I32:
            case VMI::CONVERT_FLOAT32_TO_I32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                // CVTT matches the interpreter's truncation toward zero, independent of MXCSR rounding.
                loadD(rs, xmm0);
                switch (op) {
                    case VMI::CONVERT_FLOAT64_TO_I64: cvttsd2si(rax, xmm0); break;
                    case VMI::CONVERT_FLOAT32_TO_I64: cvttss2si(rax, xmm0); break;
                    case VMI::CONVERT_FLOAT64_TO_I32: cvttsd2si(eax, xmm0); break;
                    case VMI::CONVERT_FLOAT32_TO_I32: cvttss2si(eax, xmm0); break;
                }
                if (op == VMI::CONVERT_FLOAT64_TO_I32 || op == VMI::CONVERT_FLOAT32_TO_I32)
                    movsxd(rax, eax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::FMA_FLOAT_64:
            case VMI::FMSUB_FLOAT_64: {
                int rd = opU8(ops, 0), a = opU8(ops, 1), b = opU8(ops, 2), c = opU8(ops, 3);
                loadD(a, xmm0);
                loadD(b, xmm1);
                if (cpu.has(Xbyak::util::Cpu::tFMA) && cpu.has(Xbyak::util::Cpu::tAVX)) {
                    loadD(c, xmm2);
                    if (op == VMI::FMA_FLOAT_64) vfmadd213sd(xmm0, xmm1, xmm2);
                    else vfmsub213sd(xmm0, xmm1, xmm2);
                } else {
                    loadD(c, xmm2);
                    if (op == VMI::FMSUB_FLOAT_64) {
                        mov(rax, 0x8000000000000000ULL);
                        movq(xmm3, rax);
                        xorpd(xmm2, xmm3);
                    }
                    spillAll();
                    mov(rax, (uint64_t)(double (*)(double, double, double))std::fma);
                    call(rax);  // rsp 已在函数体预留对齐，r12/r13 非易失
                }
                storeD(rd, xmm0);
                return true;
            }
            // roundsd 的 imm 模式不受 MXCSR 影响，与解释器 std::floor/ceil/trunc/nearbyint 一致
            case VMI::ROUND_FLOOR_FLOAT_64:
            case VMI::ROUND_CEIL_FLOAT_64:
            case VMI::ROUND_TRUNC_FLOAT_64:
            case VMI::ROUND_NEAREST_FLOAT_64: {
                if (!cpu.has(Xbyak::util::Cpu::tSSE41)) return false;
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint8_t imm = op == VMI::ROUND_NEAREST_FLOAT_64 ? 0
                              : op == VMI::ROUND_FLOOR_FLOAT_64 ? 1
                              : op == VMI::ROUND_CEIL_FLOAT_64 ? 2
                                                               : 3;
                loadD(rs, xmm0);
                roundsd(xmm0, xmm0, imm);
                storeD(rd, xmm0);
                return true;
            }
            case VMI::CONVERT_FLOAT64_TO_FLOAT32: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                loadD(rs, xmm1);
                cvtsd2ss(xmm0, xmm1);
                movd(eax, xmm0);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::CONVERT_FLOAT32_TO_FLOAT64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                loadD(rs, xmm1);
                cvtss2sd(xmm0, xmm1);
                storeD(rd, xmm0);
                return true;
            }
            // Integer division/modulo need runtime side exits for zero/overflow.
            // Rounding and fused arithmetic remain interpreter-only (SSE4.1/FMA or helpers needed).
            case VMI::DIVIDE_INT:
            case VMI::MODULO_INT:
            case VMI::DIVIDE_INT_IMM:
            case VMI::MODULO_INT_IMM:
            case VMI::DIVIDE_UNSIGNED_INT:
            case VMI::MODULO_UNSIGNED_INT: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                bool immediate = op == VMI::DIVIDE_INT_IMM || op == VMI::MODULO_INT_IMM;
                bool unsign = op == VMI::DIVIDE_UNSIGNED_INT || op == VMI::MODULO_UNSIGNED_INT;
                bool remainder = op == VMI::MODULO_INT || op == VMI::MODULO_INT_IMM || op == VMI::MODULO_UNSIGNED_INT;
                ldRegTo(rs, rax);
                if (immediate) mov(rcx, (uint64_t)(int64_t)(int16_t)opU16(ops, 2));
                else ldRegTo(opU8(ops, 2), rcx);
                Label fallback, done;
                test(rcx, rcx);
                jz(fallback);
                if (!unsign) {
                    Label divide;
                    mov(rdx, 0x8000000000000000ULL);
                    cmp(rax, rdx);
                    jne(divide);
                    cmp(rcx, -1);
                    je(fallback);
                    L(divide);
                    cqo();
                    idiv(rcx);
                } else {
                    xor_(edx, edx);
                    div(rcx);
                }
                stRegFrom(rd, remainder ? rdx : rax);
                jmp(done);
                L(fallback);
                emitSideExit(ctx, ops[0] - 1);
                L(done);
                return true;
            }
            // ========== 整数算术 ==========
            case VMI::ADD_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); add(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SUBTRACT_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); sub(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::MULTIPLY_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); imul(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_AND: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); and_(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_OR: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); or_(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_XOR: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); xor_(rax, rcx);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_LEFT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx);
                shl(rax, cl);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_RIGHT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx);
                sar(rax, cl);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_RIGHT_UNSIGNED: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx);
                shr(rax, cl);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::ADD_INT_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                int16_t imm = (int16_t)opU16(ops, 2);
                ldRegTo(rs, rax);
                add(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SUBTRACT_INT_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                int16_t imm = (int16_t)opU16(ops, 2);
                ldRegTo(rs, rax);
                sub(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::MULTIPLY_INT_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                int16_t imm = (int16_t)opU16(ops, 2);
                ldRegTo(rs, rax);
                imul(rax, rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_AND_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t imm = opU16(ops, 2);
                ldRegTo(rs, rax);
                and_(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_OR_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t imm = opU16(ops, 2);
                ldRegTo(rs, rax);
                or_(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::BITWISE_XOR_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint16_t imm = opU16(ops, 2);
                ldRegTo(rs, rax);
                xor_(rax, imm);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_LEFT_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint8_t imm = opU8(ops, 2);
                ldRegTo(rs, rax);
                shl(rax, imm & 63);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_RIGHT_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint8_t imm = opU8(ops, 2);
                ldRegTo(rs, rax);
                sar(rax, imm & 63);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::SHIFT_RIGHT_UNSIGNED_IMM: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                uint8_t imm = opU8(ops, 2);
                ldRegTo(rs, rax);
                shr(rax, imm & 63);
                stRegFrom(rd, rax);
                return true;
            }
            // ========== 比较 ==========
            case VMI::COMPARE_EQUAL: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                sete(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_NOT_EQUAL: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setne(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_LESS_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setl(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_LESS_EQUAL_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setle(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_GREATER_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setg(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_GREATER_EQUAL_INT: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setge(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_LESS_UNSIGNED: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setb(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_LESS_EQUAL_UNSIGNED: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setbe(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_GREATER_UNSIGNED: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                seta(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::COMPARE_GREATER_EQUAL_UNSIGNED: {
                int rd = opU8(ops, 0), r1 = opU8(ops, 1), r2 = opU8(ops, 2);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                setae(al);
                movzx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            // ========== 转换 ==========
            case VMI::CONVERT_I64_TO_I32:
            case VMI::CONVERT_I32_TO_I64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                movsxd(rax, eax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::CONVERT_I64_TO_I16:
            case VMI::CONVERT_I16_TO_I64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                movsx(rax, ax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::CONVERT_I64_TO_I8:
            case VMI::CONVERT_I8_TO_I64: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                movsx(rax, al);
                stRegFrom(rd, rax);
                return true;
            }
            // ========== 跳转 ==========
            case VMI::JUMP: {
                jmp(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_ZERO: {
                int rs = opU8(ops, 0);
                ldRegTo(rs, rcx); cmp(rcx, 0);
                je(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_NON_ZERO: {
                int rs = opU8(ops, 0);
                ldRegTo(rs, rcx); cmp(rcx, 0);
                jne(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_EQUAL: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                je(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_NOT_EQUAL: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jne(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_LESS_INT: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jl(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_LESS_EQUAL_INT: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jle(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_GREATER_INT: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jg(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_GREATER_EQUAL_INT: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jge(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_LESS_UNSIGNED: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jb(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_LESS_EQUAL_UNSIGNED: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jbe(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_GREATER_UNSIGNED: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                ja(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_GREATER_EQUAL_UNSIGNED: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                ldRegTo(r1, rax);
                ldRegTo(r2, rcx); cmp(rax, rcx);
                jae(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_EQUAL_IMM: {
                int rs = opU8(ops, 0);
                int16_t imm = (int16_t)opU16(ops, 1);
                ldRegTo(rs, rcx); cmp(rcx, imm);
                je(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_NOT_EQUAL_IMM: {
                int rs = opU8(ops, 0);
                int16_t imm = (int16_t)opU16(ops, 1);
                ldRegTo(rs, rcx); cmp(rcx, imm);
                jne(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_LESS_INT_IMM: {
                int rs = opU8(ops, 0);
                int16_t imm = (int16_t)opU16(ops, 1);
                ldRegTo(rs, rcx); cmp(rcx, imm);
                jl(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_GREATER_INT_IMM: {
                int rs = opU8(ops, 0);
                int16_t imm = (int16_t)opU16(ops, 1);
                ldRegTo(rs, rcx); cmp(rcx, imm);
                jg(ctx.jump_labels[jtarget]);
                return true;
            }
            case VMI::JUMP_IF_EQUAL_FLOAT_64:
            case VMI::JUMP_IF_NOT_EQUAL_FLOAT_64:
            case VMI::JUMP_IF_LESS_FLOAT_64:
            case VMI::JUMP_IF_LESS_EQUAL_FLOAT_64:
            case VMI::JUMP_IF_GREATER_FLOAT_64:
            case VMI::JUMP_IF_GREATER_EQUAL_FLOAT_64: {
                int r1 = opU8(ops, 0), r2 = opU8(ops, 1);
                loadD(r1, xmm0);
                loadD(r2, xmm1);
                ucomisd(xmm0, xmm1);
                Label ordered_done;
                if (op == VMI::JUMP_IF_NOT_EQUAL_FLOAT_64) {
                    jp(ctx.jump_labels[jtarget]);
                    jne(ctx.jump_labels[jtarget]);
                } else {
                    // NaNs make every ordered relation (including equality) false.
                    jp(ordered_done);
                    switch (op) {
                        case VMI::JUMP_IF_EQUAL_FLOAT_64: je(ctx.jump_labels[jtarget]); break;
                        case VMI::JUMP_IF_LESS_FLOAT_64: jb(ctx.jump_labels[jtarget]); break;
                        case VMI::JUMP_IF_LESS_EQUAL_FLOAT_64: jbe(ctx.jump_labels[jtarget]); break;
                        case VMI::JUMP_IF_GREATER_FLOAT_64: ja(ctx.jump_labels[jtarget]); break;
                        case VMI::JUMP_IF_GREATER_EQUAL_FLOAT_64: jae(ctx.jump_labels[jtarget]); break;
                    }
                    L(ordered_done);
                }
                return true;
            }
            // ========== 栈操作 ==========
            case VMI::PUSH: {
                int rs = opU8(ops, 0);
                sub(r12, 8);
                ldRegTo(rs, rax);
                mov(qword[rbp + r12], rax);
                return true;
            }
            case VMI::POP: {
                int rd = opU8(ops, 0);
                mov(rax, qword[rbp + r12]);
                stRegFrom(rd, rax);
                add(r12, 8);
                return true;
            }
            case VMI::ADD_TO_STACK_POINTER: {
                uint16_t imm = opU16(ops, 0);
                add(r12, imm);
                return true;
            }
            case VMI::SUBTRACT_FROM_STACK_POINTER: {
                uint16_t imm = opU16(ops, 0);
                sub(r12, imm);
                return true;
            }
            case VMI::LOAD_FROM_STACK_POINTER: {
                int rd = opU8(ops, 0);
                int16_t off = (int16_t)opU16(ops, 1);
                mov(rax, qword[rbp + r12 + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::STORE_TO_STACK_POINTER: {
                int16_t off = (int16_t)opU16(ops, 0);
                int rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                mov(qword[rbp + r12 + off], rax);
                return true;
            }
            case VMI::LOAD_FROM_FRAME_POINTER: {
                int rd = opU8(ops, 0);
                int16_t off = (int16_t)opU16(ops, 1);
                mov(rax, qword[rbp + r13 + off]);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::STORE_TO_FRAME_POINTER: {
                int16_t off = (int16_t)opU16(ops, 0);
                int rs = opU8(ops, 1);
                ldRegTo(rs, rax);
                mov(qword[rbp + r13 + off], rax);
                return true;
            }
            // ========== 调用 ==========
            case VMI::CALL_RELATIVE_32:
            case VMI::CALL_ABSOLUTE_64: {
                // 新调用约定：只压 8 字节字节码返回地址；pc 全程为 vm_mem 绝对偏移；
                // 模块概念已从分发层删除（CALL 不再切换模块，r13 保持不变）。
                uint64_t call_abs;
                if (op == VMI::CALL_ABSOLUTE_64) {
                    call_abs = opU64(ops, 0);
                } else {
                    call_abs = mod->code_base + (uint64_t)((int64_t)(int32_t)ret_pc + (int32_t)opU32(ops, 0));
                }
                sub(r12, 8);
                // ret_pc 是模块内相对偏移；VM 的 pc/返回地址是 vm_mem 绝对偏移。
                mov(rax, mod->code_base + ret_pc);
                mov(qword[rbp + r12], rax);
                auto it = tail_entries.find(call_abs);
                if (it != tail_entries.end()) {
                    spillAll();  // 被调函数也用 xmm6~15 缓存，调用前写回并失效
                    mov(rax, (uint64_t)it->second);
                    call(rax);
                    invalidateAll();
                } else {
                    // 未编译：stub 先指向"回解释器、从被调函数入口继续"的出口，
                    // 嵌套编译成功后统一 patch 成 tail_entry（E8 原生返回到 ret_label）。
                    uint8_t *site = createStubFor(call_abs);
                    jmp(ctx.ret_labels[ret_pc]);
                    uint8_t *fallback = (uint8_t *)getCurr();
                    emitSideExit(ctx, call_abs - mod->code_base);
                    int32_t rel = (int32_t)(fallback - (site + 5));
                    memcpy(site + 1, &rel, 4);
                    vm->getOrCompileJitByAddress(call_abs);
                }
                L(ctx.ret_labels[ret_pc]);
                return true;
            }
            case VMI::CALL_NATIVE: {
                // 编码：func(u64) + 目标模块指针(u64) + argc(u8)
                uint64_t func = opU64(ops, 0);
                uint64_t native_module = opU64(ops, 1);
                uint8_t argc = opU8(ops, 2);
                // rsp 在函数体已预留 shadow+对齐；sp/fp 在非易失寄存器里，无需保存。
                // JIT 不区分具体 native 函数，统一按 NativeFunc 签名调用。
                spillAll();  // native 函数直接读写 regs[]，缓存值必须先写回
                mov(rcx, ptr[r15 + 48]);  // vm
                mov(rdx, (uint64_t)native_module);  // 目标模块指针（加载期重定位）
                lea(r8, ptr[r14 + 8]);    // &regs[1]
                mov(r9, argc);            // arg_count
                lea(rax, ptr[r14]);       // &regs[0]
                mov(ptr[rsp + 0x20], rax);  // 第 5 参
                mov(rax, func);
                call(rax);
                invalidateReg(0);  // native 的返回值写在 regs[0]
                return true;
            }
            // ========== 帧/内存管理 ==========
            case VMI::ENTER: {
                // push rbp；mov rbp, rsp；sub rsp, N
                uint16_t frame = opU16(ops, 0);
                sub(r12, 8);
                mov(qword[rbp + r12], r13);
                mov(r13, r12);
                sub(r12, frame);
                return true;
            }
            case VMI::LEAVE: {
                // mov rsp, rbp；pop rbp
                mov(r12, r13);
                mov(r13, qword[rbp + r12]);
                add(r12, 8);
                return true;
            }
            case VMI::VM_MEM_ALLOCATE: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1);
                spillAll();
                mov(rcx, ptr[r15 + 48]);  // vm
                ldRegTo(rs, rdx);  // size
                mov(r8, mod->code_base + ops[0] - 1);  // 指令 pc，写入分配块头
                mov(rax, (uint64_t)(void *)jit_vm_allocate);
                call(rax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::VM_MEM_REALLOCATE: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1), rt = opU8(ops, 2);
                spillAll();
                mov(rcx, ptr[r15 + 48]);  // vm
                ldRegTo(rs, rdx);  // old_off（VM 指针，块头在其前 8 字节）
                ldRegTo(rt, r8);   // new_size
                mov(r9, mod->code_base + ops[0] - 1);  // 指令 pc，写入分配块头
                mov(rax, (uint64_t)(void *)jit_vm_reallocate);
                call(rax);
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::VM_MEM_FREE: {
                int rs = opU8(ops, 0);
                spillAll();
                mov(rcx, ptr[r15 + 48]);  // vm
                ldRegTo(rs, rdx);  // off
                mov(rax, (uint64_t)(void *)jit_vm_free);
                call(rax);
                xor_(rax, rax);
                stRegFrom(rs, rax);
                return true;
            }
            case VMI::VM_MEMORY_COPY:
            case VMI::VM_MEMORY_MOVE: {
                int rd = opU8(ops, 0), rs = opU8(ops, 1), rt = opU8(ops, 2);
                spillAll();
                mov(rcx, ptr[r15 + 48]);  // vm
                mov(rdx, rbx);  // mem_base
                ldRegTo(rd, rax);
                mov(r8, rax);   // dst（偏移）
                ldRegTo(rs, rax);
                mov(r9, rax);   // src（偏移）
                ldRegTo(rt, rax);
                mov(ptr[rsp + 0x20], rax);  // size（第 5 参）
                mov(rax, (uint64_t)(void *)(op == VMI::VM_MEMORY_COPY ? (void *)jit_memcpy_vm : (void *)jit_memmove_vm));
                call(rax);
                return true;
            }
            // ========== 原子 ==========
            case VMI::ATOMIC_ADD: {
                int rd = opU8(ops, 0), rs_addr = opU8(ops, 1), rs_delta = opU8(ops, 2);
                ldRegTo(rs_addr, rax);
                add(rax, rbx);
                mov(r8, rax);
                ldRegTo(rs_delta, rcx);
                lock();
                xadd(qword[r8], rcx);  // rcx = old
                stRegFrom(rd, rcx);
                return true;
            }
            case VMI::ATOMIC_CAS: {
                int rd = opU8(ops, 0), rs_addr = opU8(ops, 1), rs_expect = opU8(ops, 2), rs_new = opU8(ops, 3);
                ldRegTo(rs_addr, rax);
                add(rax, rbx);
                mov(r8, rax);
                ldRegTo(rs_expect, rax);
                ldRegTo(rs_new, rdx);
                mov(rcx, rax);  // expected 暂存（cmpxchg 需要 rax）
                mov(rax, rcx);
                lock();
                cmpxchg(qword[r8], rdx);
                // rax = 旧值；解释器 SET_REG(rd, expected)（失败时 expected=旧值）→ 同为旧值
                stRegFrom(rd, rax);
                return true;
            }
            case VMI::MEMORY_FENCE:
                mfence();
                return true;
            // ========== RETURN ==========
            case VMI::RETURN: {
                emitReturn(ctx);
                return true;
            }
            default:
                return false;  // Unsupported instruction: resume its exact PC in the interpreter.
        }
    }

    // E8 rel32 call site, initially patched to a safe local interpreter exit.
    uint8_t *createStubFor(uint64_t abs) {
        uint8_t *stub = (uint8_t *)getCurr();
        db(0xE8);
        dd(0);
        stub_targets[abs].push_back(stub);
        return stub;
    }

    // Side exit preserves the virtual call stack and unwinds to the active interpreter boundary.
    // pc 为模块内相对偏移，写回时转为 vm_mem 绝对偏移（分发层 pc 已全局化）。
    void emitSideExit(CompileCtx &ctx, uint64_t pc) {
        spillAll();
        mov(rax, mod->code_base + pc);
        mov(qword[r15 + 24], rax);
        jmp(ctx.back_to_interp);
    }

    void emitReturn(CompileCtx &ctx) {
        spillAll();
        // 新 RETURN 语义：pc = stack[sp]（8 字节返回地址），sp += 8。
        mov(rcx, qword[rbp + r12]);
        add(r12, 8);
        // 原生栈边界区分 JIT 内部调用（native ret）与解释器入口边界（回解释器继续）。
        cmp(rsp, qword[r15 + 32]);
        Label internal;
        jne(internal);
        mov(qword[r15 + 24], rcx);
        jmp(ctx.back_to_interp);
        L(internal);
        add(rsp, 0x28);  // 释放本帧 shadow/对齐区；ret 再弹掉 CALL 压的返回地址
        ret();
    }

};

}  // namespace

JITCompiler::JITCompiler(HotPotVM *vm, size_t initial_size) : vm(vm) {
    implData = new JITCompilerImpl(vm, initial_size);
}
JITCompiler::~JITCompiler() { delete (JITCompilerImpl *)implData; }
void *JITCompiler::compileFunction(VMModule *mod, uint64_t entry_pc) {
    return ((JITCompilerImpl *)implData)->compile(mod, entry_pc);
}

}  // namespace yzrilyzr_hotpotvm
