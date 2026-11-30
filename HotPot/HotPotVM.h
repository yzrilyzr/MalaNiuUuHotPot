#pragma once
#include <atomic>
#include <memory>
#include <thread>
#include <mutex>
#include <optional>
#include <unordered_map>
#include <unordered_set>

#include "JITCompiler.h"
#include "VMFaultGuard.h"
#include "VMHostResource.h"
#include "VMModule.h"
#include "VMoptions.h"
#include "allocator/IAllocator.h"
#include "array/Array.hpp"
#include "hpvm.h"
#include "io/File.h"
#include "lang/String.h"
#include "protection/IDemandPageFault.h"
#include "protection/IPageProtector.h"
#include "protection/IProcessProtector.h"

#define HOTPOTVM_REGISTER_COUNT 28

namespace yzrilyzr_hotpotvm {

struct VMExecThreadParam {
    uint64_t threadID;
    yzrilyzr_array::UByteArray stack;
    yzrilyzr_array::UByteArray threadLocalStorage;
    uint64_t userDefParam = 0;
};

struct ModuleExport {
    VMModule* module;
    uint32_t moduleExport;
    uint64_t codeGlobal() const { return module->code_base + moduleExport; }
    uint64_t rodataGlobal() const { return module->rodata_base + moduleExport; }
    uint64_t rwdataGlobal() const { return module->rwdata_base + moduleExport; }
};

class HotPotVM;

typedef void (*NativeFunc)(HotPotVM* vm, VMModule* modu, uint64_t* args, uint8_t arg_count, uint64_t* ret);
typedef void (*JitFunc)(HotPotVM* vm, VMModule* mod, uint64_t* regs, JitState* state);

enum BaseId : uint8_t {
    BASE_HEAP = 0,
    BASE_RODATA = 1,
    BASE_RWDATA = 2,
    BASE_STACK = 3,
    BASE_TLS = 4,
    // 当前帧基址（stack_base + fp 的 vm_mem 偏移，贴近真机 lea rax,[rbp]；
    // fp 指向 ENTER 压的旧 fp 槽，局部/struct 槽在 fp 之下，LOAD_EFFECTIVE_ADDRESS 用负偏移）。
    // 供编译器把 struct 值放在栈帧内并取其地址（LOAD_MEM_BASE + LOAD_EFFECTIVE_ADDRESS）。
    BASE_FRAME = 5,
    // Raw execution context values, usable with CONTEXT_RESTORE.
    BASE_FRAME_OFFSET = 6,
    BASE_STACK_OFFSET = 7,
    BASE_MODULE = 8,
};

ECLASS(VMRAIIHeapMemory, public yzrilyzr_array::UByteArray) {
   private:
    HotPotVM* vm;
    uint64_t offset;

   public:
    VMRAIIHeapMemory(HotPotVM * vm, uint8_t* arr, uint64_t offset, u_index length);
    ~VMRAIIHeapMemory();
    VMRAIIHeapMemory(const VMRAIIHeapMemory&) = delete;
    VMRAIIHeapMemory& operator=(const VMRAIIHeapMemory&) = delete;
    VMRAIIHeapMemory(VMRAIIHeapMemory && other) noexcept;
    VMRAIIHeapMemory& operator=(VMRAIIHeapMemory&& other) noexcept;
};

EBCLASS(HotPotVM) {
   public:
    std::unordered_map<yzrilyzr_lang::String, u_sp<VMModule>> modules;
    std::unordered_map<uint64_t, NativeFunc> native_funcs;
    std::atomic<uint64_t> next_thread_id = {0};
    VMOptions options;
    std::unordered_map<uint32_t, u_sp<VMModule>> modules_by_id;
    VMHostResource hostResource;

   private:
    // jit：全部 JIT 运行时状态组合封装在 JITManager（JITCompiler.h）
    std::unique_ptr<JITManager> jit;
    u_sp<yzrilyzr_allocator::IAllocator> heapAllocator;
    // Keep the source allocation alive while memory is an aligned non-owning view.
    yzrilyzr_array::UByteArray memoryBacking;
    yzrilyzr_allocator::AllocatorDoubleFreeCallback doubleFreeCallback = nullptr;
    bool nullPageProtected = false;
    yzrilyzr_array::UByteArray memory;  // 包含堆和栈，堆是模块申请的，栈是线程栈分配
    std::unordered_map<yzrilyzr_lang::String, uint32_t> module_name_to_id;
    uint32_t next_module_id = 1;  // 0 保留为无效 ID
    std::mutex heapMutex;
    u_sp<IPageProtector> pageProtector;
    u_sp<IProcessProtector> hardening;
    u_sp<IDemandPageFault> demandPageFault;
    std::vector<u_sp<yzrilyzr_lang::Object>> demandContexts;
    std::atomic<uint32_t> activeExecCount{0};
    std::atomic<uint64_t> execCallCounter{0};
    std::atomic<bool> suppressReclaim{false};
    std::atomic<bool> reclaimThreadStop{false};
    std::thread reclaimThread;
    bool hardeningApplied = false;
    void applyHardeningOnce();
    void corruptVmMemory();
    void ensureDemandConversionMap(VMModule& module);
    void reclaimLoop();
    void reclaimDemandPages(bool all, uint64_t maxIdleMs, u_index maxPages);
    void unprotectAllPage();
    void protectModuleRodata(VMModule & module, bool protect);
    void protectSection(uint64_t offset, uint64_t length, bool protect);
    // 重定位模块
    bool relocateModule(VMModule & module);
    // 解析模块的导入
    bool resolveImports(VMModule & module);
    // 应用模块的重定位
    void applyRelocations(VMModule & module);
    void growMemory(uint64_t needed);

   public:
    HotPotVM() = default;
    ~HotPotVM();
    void setOptions(VMOptions & options);
    //
    void unloadModules();
    void loadModuleFile(yzrilyzr_io::File f);
    void loadModule(u_sp<VMModule> module);

    u_sp<VMModule> getModule(const yzrilyzr_lang::String& moduleName);
    // 通过运行时 ID 获取模块
    u_sp<VMModule> getModuleById(uint32_t id);
    // 通过名称获取模块 ID（用于解析导入表）
    uint32_t getModuleIdByName(const yzrilyzr_lang::String& name);
    u_sp<VMModule> findModuleByAddress(uint64_t addr) const;
    std::optional<ModuleExport> findModuleExport(const yzrilyzr_lang::String& moduleName, const yzrilyzr_lang::String& functionName);

    // 执行 _module_load_ 加载函数
    void runModuleLoad(VMModule & module, const VMExecThreadParam& tenv);
    void runModuleUnload(VMModule & module, const VMExecThreadParam& tenv);
    //
    uint64_t getDefaultStackMemorySize() const;
    void startVM();
    void stopVM();
    void setMemorySource(yzrilyzr_array::UByteArray src);
    void registerNativeFunction(uint64_t vmAddress, NativeFunc func);

    // 执行代码，需要传入栈内存，可以被多线程调用（线程安全的）
    int32_t execCodeByModuleExport(const ModuleExport& entry, const VMExecThreadParam& tenv);
    // 实现位于CodeExecute.cpp
    int32_t execCode(VMModule * entryModule, uint64_t globalEntry, const VMExecThreadParam& tenv);
    // 缺页 handler 解密单页后写回 VM 内存（实现位于 HotPotVM.cpp）
    void writeDemandPage(const ModulePage& page, const yzrilyzr_array::UByteArray& plain);
    // VEH 回调入口：解密单页并写回 VM 内存。
    bool decryptDemandPageInternal(ModulePage& page, VMModule& module);
    // execCode 的活跃计数；冷页回收只在没有其他 VM 线程执行时进行。
    void beginExecScope();
    void endExecScope();

    // 获取 entry 的 JIT 入口（未编译则尝试编译）；nullptr = 无 JIT/编译失败
    void* getOrCompileJit(VMModule * mod, uint64_t entry);
    // 方案 A：按绝对偏移反查模块后取 JIT 入口（JUMP backedge 触发点用，模块是加载时概念）
    void* getOrCompileJitByAddress(uint64_t entry);
    // entry 是否已确认无法 JIT 编译（供 JIT 编译期放弃连锁调用）
    bool isNonJitJit(VMModule * mod, uint64_t entry);

    // heap
    uint64_t allocateHeapMemory(uint64_t size);
    uint64_t reallocateHeapMemory(u_index old_offset, u_index new_size);
    void freeHeapMemory(uint64_t offset);
    VMRAIIHeapMemory allocateRAIIHeapMemory(uint64_t size);                                         // 只在函数内生命周期使用，禁止存到其他地方
    void dumpLeaks(const yzrilyzr_allocator::AllocatorBlockVisitor v = nullptr);                    // 打印当前未释放的分配
    void setDoubleFreeCallback(const yzrilyzr_allocator::AllocatorDoubleFreeCallback v = nullptr);  // 双重释放回调
    //
    uint8_t* getMemoryData() { return memory.data(); }
    uint64_t getMemorySize() const { return memory.length; }
};

}  // namespace yzrilyzr_hotpotvm