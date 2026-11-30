#pragma once
#include "hpvm.h"
#include <mutex>
#include <unordered_map>
#include <unordered_set>

namespace yzrilyzr_hotpotvm {
class HotPotVM;
class VMModule;

// JIT 与解释器之间的运行时状态桥（平台无关）。
// 解释器调用 JIT 时传 regs + state；RETURN 到入口边界或中途退出时，
// 写回 sp/fp/module/pc，解释器从精确位置继续。内部调用使用原生 CALL/RET。
struct JitState {
    uint64_t sp;
    uint64_t fp;
    VMModule* module;
    uint64_t pc = 0;       // 精确的解释器继续位置（RETURN 或中途退出），vm_mem 绝对偏移。
    uint64_t native_sp = 0; // 本次解释器→JIT 入口的硬件栈边界。
    uint64_t tls = 0;      // 线程 TLS 基址（BASE_TLS 计算 tls_base - vm_mem_base 用）。
    HotPotVM* vm = nullptr; // JIT prologue 写入；JIT 代码从 state 取 vm 调用 helper。
    uint64_t* control = nullptr; // 解释器传入的控制寄存器数组（CSR 指令用）。
};

// JIT 函数入口约定（平台实现内部另有寄存器分配，入口/出口与解释器一致）。
typedef void (*JitFunc)(HotPotVM* vm, VMModule* mod, uint64_t* regs, JitState* state);

// 平台实现提供的线程上下文：解释器在调用 JIT 前把 vm 内存基址与线程栈基址
// 交给平台实现（JIT 生成的机器码入口处读取）。
void jitSetThreadContext(uint64_t mem_base, uint64_t stack_base, uint64_t tls_base);

// 单函数编译器：compileFunction 由平台实现（platformimpl/<structureName>/JITCompiler.cpp）
// 提供，把模块内偏移 entry_pc 起的函数编译为可执行机器码。
EBCLASS(JITCompiler) {
   public:
    HotPotVM* vm;
    void* implData;

   public:
    JITCompiler(HotPotVM * vm, size_t initial_size = 1024 * 1024);
    ~JITCompiler();
    // 成功返回可执行入口（调用方负责缓存），失败返回 nullptr。
    void* compileFunction(VMModule * mod, uint64_t entry_pc);
};

// JIT 运行时管理器：以组合方式封装 JIT 的全部运行时状态（编译器实例、已编译缓存、
// 编译互斥、非 JIT 标记、编译中防递归集合）。HotPotVM 只持有一个本类实例。
EBCLASS(JITManager) {
   public:
    // abs_addr(mod->code_base + pc) -> 机器码入口
    std::unordered_map<uint64_t, void*> jit_cache;
    std::mutex jit_mutex;
    // 已确认无法 JIT 的函数（abs_addr）
    std::unordered_set<uint64_t> non_jit_set;
    // 正在编译（防递归编译）
    std::unordered_set<uint64_t> compiling_set;
    std::recursive_mutex compiling_mutex;

   private:
    HotPotVM* vm;
    JITCompiler* compiler;
    bool emission_disabled = false;
    std::unordered_map<uint64_t, void*> pending_entries;

   public:
    explicit JITManager(HotPotVM * vm);
    ~JITManager();

    // 取 entry_pc 的 JIT 入口；未编译则尝试编译（失败返回 nullptr）。
    void* getOrCompile(VMModule * mod, uint64_t entry_pc);
    // 仅查缓存。
    void* getEntry(VMModule * mod, uint64_t entry_pc);
    // entry_pc 是否已确认无法 JIT（non_jit_set 命中）。
    bool isNonJit(VMModule * mod, uint64_t entry_pc);
    // 尝试编译 entry_pc（已编译/非 JIT/编译中则直接返回）。
    void compile(VMModule * mod, uint64_t entry_pc);
    // 模块卸载时清理该模块的全部 JIT 状态。
    void invalidateModule(VMModule * mod);
    bool isEnabled() const { return compiler != nullptr; }
};

}  // namespace yzrilyzr_hotpotvm
