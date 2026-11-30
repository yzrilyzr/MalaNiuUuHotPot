// CodeExecute.cpp

#ifdef UTIL_PLATFORM_WIN32
#include <windows.h>
#endif

#include "HotPotVM.h"
#include "VMControlRegisters.h"
#include "VMExceptions.h"
#include "VMFaultGuard.h"
#include "lang/System.h"
#include "util/Convert.h"
#include "vmcustom/vm_instructions.h"
#include "yzrutil.h"

using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;
using namespace yzrilyzr_util;
using namespace yzrilyzr_hotpotvm;

// MSVC C2712: a __try/__except function cannot itself throw an exception that
// needs unwinding. Dispatch throws go through this external helper, which has
// no __try and may throw freely.
[[noreturn]] static void throwMemoryException(const char *msg) { throw VMMemoryException(msg); }

#define HOTPOTVM_DISPATCH_CODE_SUCCESS 0
#define HOTPOTVM_DISPATCH_CODE_NO_TRAP -1
#define HOTPOTVM_DISPATCH_CODE_UNEXPECTED -2
#define HOTPOTVM_DISPATCH_CODE_INVALID_BASE_ID -3
#define HOTPOTVM_DISPATCH_CODE_HAS_PROBLEM 1

#include "CodeDebugCheck.hpp"

// 读取指令操作数的辅助宏，直接访问，避免解码耗时。
// 方案 A（pc 全局化）：pc 是 vm_mem 内的绝对偏移，READ_* 直接索引 vm_mem_base。
#define READ_U8() (vm_mem_base[pc++])
#define READ_U16() (pc += 2, *(uint16_t *)(vm_mem_base + pc - 2))
#define READ_U32() (pc += 4, *(uint32_t *)(vm_mem_base + pc - 4))
#define READ_U64() (pc += 8, *(uint64_t *)(vm_mem_base + pc - 8))

// 寄存器访问宏 - 直接操作 stack->registers 数组
#define REG(n) (registers[n])
#define SET_REG(n, v) (registers[n] = (v))

// ========== 贴近真机：module 变量删除（PC/槽/栈帧全部绝对化） ==========
// VM_TRAP / SWITCH_MODULE 已删：THROW/RETHROW 由指令 imm64 trap_entry 提供目标，
// JUMP/CALL 全部绝对偏移或 rel32，不需要模块切换。

#define PUSH_CALL(return_address)                          \
    do {                                                   \
        STACK_OVERFLOW_CHECK(8);                           \
        sp -= 8;                                           \
        *(uint64_t *)(stack_base + sp) = (return_address); \
    } while (0)

// Hardware-fault recovery: null-page loads/stores and integer division by
// zero fault natively inside dispatch. Windows uses SEH (__try/__except,
// a compile-time table with zero hot-path cost); the __except block keeps
// direct access to dispatch locals, so op/pc are exact fault-site values.
// Unix uses arm()/disarm() with a recovery label inside this function.
// Windows: ordinary locals; the __except block reads them exactly.
// Unix: volatile; the recovery label is dead code to the compiler and
// must reload the fault-site values from memory.
static void recordHardwareTrap(uint64_t *control_registers, VMTrapFrame *trap_frame, uint64_t *registers, uint64_t pc, uint64_t sp, uint64_t fp, const VMFaultInfo &fault) {
    if (trap_frame) {
        trap_frame->program_counter = pc;
        trap_frame->stack_pointer = sp;
        trap_frame->frame_pointer = fp;
        trap_frame->status = control_registers[TRAP_STATUS];
        trap_frame->cause = (fault.osCode == 0xC0000094u) ? TRAP_CAUSE_INTEGER_DIVIDE_BY_ZERO : TRAP_CAUSE_MEMORY_ACCESS_VIOLATION;
        trap_frame->value = fault.faultAddr;
        for (int i = 0; i < 28; ++i) trap_frame->registers[i] = registers[i];
    }
    control_registers[TRAP_CAUSE] = (fault.osCode == 0xC0000094u) ? TRAP_CAUSE_INTEGER_DIVIDE_BY_ZERO : TRAP_CAUSE_MEMORY_ACCESS_VIOLATION;
    control_registers[TRAP_VALUE] = fault.faultAddr;
    control_registers[TRAP_PROGRAM_COUNTER] = pc;
    control_registers[TRAP_STATUS] |= TRAP_STATUS_IN_TRAP_HANDLER;
    control_registers[TRAP_STATUS] &= ~TRAP_STATUS_TRAPS_ENABLED;
    control_registers[TRAP_DEPTH] += 1;
}

#define VM_FAULT_RECOVER()                                                                                                                            \
    do {                                                                                                                                              \
        const VMFaultInfo fault = guard->info(); /* 先读（info 存于恢复点）*/                                                                         \
        PRINT_TRAP_INFO                                                                                                                               \
        EXEC_INFO                                                                                                                                     \
        guard->disarm(); /* 再弹出恢复点 */                                                                                                           \
        recordHardwareTrap(control_registers, trap_frame, registers, pc, sp, fp, fault);                                                              \
        uint64_t trap_abs = control_registers[TRAP_VECTOR_ADDRESS];                                                                                   \
        if (trap_abs == 0) trap_abs = (module->trap_entry == 0xffffffffU) ? 0xffffffffffffffffULL : (uint64_t)module->code_base + module->trap_entry; \
        if (trap_abs == 0xffffffffffffffffULL) return HOTPOTVM_DISPATCH_CODE_NO_TRAP;                                                                 \
        /* 硬件 trap ABI：r0 = marker|osCode，r2 = faultAddr。r1/r3/r4/r5 不再携带现场。 */                                                           \
        SET_REG(0, VM_HARDWARE_TRAP_MARKER | (uint64_t)fault.osCode);                                                                                 \
        SET_REG(1, 0);                                                                                                                                \
        SET_REG(2, fault.faultAddr);                                                                                                                  \
        SET_REG(3, 0);                                                                                                                                \
        SET_REG(4, 0);                                                                                                                                \
        SET_REG(5, 0);                                                                                                                                \
        pc = trap_abs;                                                                                                                                \
        PC_CHECK();                                                                                                                                   \
    } while (0)

#ifdef UTIL_COMPILER_CLANG
#define HOTPOTVM_ATOMIC_FETCH_ADD(a, b) __atomic_fetch_add((a), (b), __ATOMIC_ACQ_REL)
#define HOTPOTVM_ATOMIC_COMPARE_EXCHANGE(a, b, c) __atomic_compare_exchange_n((a), (b), (c), 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)
#define HOTPOTVM_ATOMIC_THREAD_FENCE() __atomic_thread_fence(__ATOMIC_SEQ_CST)
// Windows SEH (__try/__except) crashes clang's codegen when combined with
// computed-goto dispatch; define HOTPOTVM_DISABLE_COMPUTED_GOTO to use the
// switch-dispatch path instead (SEH-compatible, slightly slower).
#if !defined(HOTPOTVM_DISABLE_COMPUTED_GOTO)
#define HOTPOTVM_COMPUTED_GOTO
#endif
#endif  // UTIL_COMPILER_CLANG

#ifdef UTIL_COMPILER_MSVC

#ifdef UTIL_PLATFORM_WIN32
#define HOTPOTVM_ATOMIC_FETCH_ADD(a, b) InterlockedExchangeAdd64((volatile LONG64 *)(a), (LONG64)(b))
static __inline int HOTPOTVM_cas64(volatile LONG64 *a, LONG64 *expected, LONG64 desired) {
    LONG64 old = InterlockedCompareExchange64(a, desired, *expected);
    if (old == *expected) return 1;
    *expected = old;
    return 0;
}
#define HOTPOTVM_ATOMIC_COMPARE_EXCHANGE(a, b, c) HOTPOTVM_cas64((volatile LONG64 *)(a), (LONG64 *)(b), (LONG64)(c))
#define HOTPOTVM_ATOMIC_THREAD_FENCE() MemoryBarrier()
#endif  // UTIL_PLATFORM_WIN32

#endif  // UTIL_COMPILER_MSVC

#ifdef HOTPOTVM_COMPUTED_GOTO
#define DISPATCH()  \
    op = READ_U8(); \
    goto *op_labels[op];

#define VMI_LABEL(label_name) L_##label_name
#else
#define DISPATCH() break
#define VMI_LABEL(label_name) case VMI::label_name
#endif

// 实现位于CodeExecute.cpp；execCode 的对象管理层与 dispatch 主体分离
// （Windows SEH: __try 函数不能含需要对象展开的局部对象，C2712）
static int32_t dispatchLoop(HotPotVM *const vmInstance, VMModule *module, const uint64_t globalEntry, uint8_t *const vm_mem_base, uint8_t *const stack_base, uint8_t *const tls_base,
                            const uint64_t vm_mem_size, const uint64_t stack_size, const uint64_t tls_size, uint64_t *const registers, VMFaultGuard *const guard);

int32_t HotPotVM::execCode(VMModule *entryModule, uint64_t globalEntry, const VMExecThreadParam &tenv) {
    // 活跃执行计数：后台冷页回收只在没有其他 VM 线程解释执行时进行。
    class ActiveExecScope {
       public:
        explicit ActiveExecScope(HotPotVM *vm) : vm(vm) { vm->beginExecScope(); }
        ~ActiveExecScope() { vm->endExecScope(); }

       private:
        HotPotVM *vm;
    } activeExecScope(this);
    // 对象管理层（无 __try，允许 C++ 对象展开）。持有引用，避免回收。
    const UByteArray localHeapRef = memory;                  // 持有引用，避免回收
    const UByteArray localStackRef = tenv.stack;             // 持有引用，避免回收
    const UByteArray localTLSRef = tenv.threadLocalStorage;  // 持有引用，避免回收
    uint8_t *const vm_mem_base = localHeapRef.data();
    uint8_t *const stack_base = localStackRef.data();
    uint8_t *const tls_base = localTLSRef.data();
    const uint64_t vm_mem_size = localHeapRef.length;
    const uint64_t stack_size = localStackRef.length;
    const uint64_t tls_size = localTLSRef.length;
    // 获取代码段基址
    VMModule *module = entryModule;
    if (module == nullptr) {
        u_sp<VMModule> modulePtr = findModuleByAddress(globalEntry);
        if (modulePtr == nullptr) {
            throw VMModuleException("[VM] Execute failed: Cannot find module for entry address");
        }
        module = modulePtr.get();
    }
    uint64_t registers[HOTPOTVM_REGISTER_COUNT];
    std::memset(registers, 0xcd, HOTPOTVM_REGISTER_COUNT * sizeof(uint64_t));  //!?屯屯?!
    registers[1] = tenv.userDefParam;
    VMFaultGuard guard;
    // dispatch 正常退出后兜底 disarm（故障路径自行 disarm；GuardScope RAII 兜底）
    class GuardScope {
       public:
        explicit GuardScope(VMFaultGuard &g) : g(g) {}
        ~GuardScope() { g.disarm(); }

       private:
        VMFaultGuard &g;
    } guardScope(guard);
    // 入口函数return到halt（dispatchLoop 内 throw 会触发 MSVC C2712，故在此检查）
    // 按需解密页时 module->code 是占位缓冲，真实 HALT 在最后一张密文页中。
    if (module->pages.empty() && module->code[module->code.length - 1] != VMI::HALT) {
        throw VMModuleException("[VM] Module code corrupted.");
    }
    // System::out.println(String("Dispatch begin: ") + module->name);
    int32_t dispatchCode = dispatchLoop(this, module, globalEntry, vm_mem_base, stack_base, tls_base, vm_mem_size, stack_size, tls_size, registers, &guard);
    // System::out.println(String("Dispatch finished: ") + module->name);
    if (dispatchCode != 0) {
        System::out.println(String("[VM] Dispatch exit with code: ") + dispatchCode);
    }
    return dispatchCode;
}

static int32_t dispatchLoop(HotPotVM *const vmInstance, VMModule *module, const uint64_t globalEntry, uint8_t *const vm_mem_base, uint8_t *const stack_base, uint8_t *const tls_base,
                            const uint64_t vm_mem_size, const uint64_t stack_size, const uint64_t tls_size, uint64_t *const registers, VMFaultGuard *const guard) {
    // Windows: 普通变量，__except 块精确读取故障现场值。
    // Unix: volatile，恢复标签代码被编译器视为不可达，须从内存读。
    uint64_t op, pc, sp, fp;
    uint64_t control_registers[VM_CONTROL_REGISTER_COUNT] = {};
    VMTrapFrame *trap_frame = nullptr;
    if (tls_size > VM_TRAP_FRAME_TLS_OFFSET + sizeof(VMTrapFrame)) {
        trap_frame = reinterpret_cast<VMTrapFrame *>(const_cast<uint8_t *>(tls_base) + VM_TRAP_FRAME_TLS_OFFSET);
    }
    control_registers[TRAP_VECTOR_ADDRESS] = (module->trap_entry == 0xffffffffU) ? 0 : (module->code_base + module->trap_entry);
    control_registers[TRAP_STATUS] = TRAP_STATUS_TRAPS_ENABLED;
    const bool enableJIT = vmInstance->options.enableJit;
    // 方案 A：pc 是 vm_mem 内绝对偏移，入口直接取 globalEntry（无需减 code_base）
    pc = globalEntry;
    // 设置线程栈的初始帧指针（0 表示顶层）
    sp = stack_size - 1;  // 栈顶指针从栈内存顶部开始
    fp = 0;               // 顶层帧指针为 0
    bool hasExecProblem = false;

    PUSH_CALL(module->code_base + (module->code.length) - 1);
    PC_CHECK();
    uint32_t jit_backedges = 0;

#ifdef UTIL_PLATFORM_WIN32
    for (;;) {
        guard->arm(nullptr);  // 注册恢复点（作为故障信息载体）
        __try {
#endif  // UTIL_PLATFORM_WIN32
#ifdef UTIL_PLATFORM_LINUX
            for (;;) {
                guard.arm(&&L_fault_recovery);
                goto dispatch_start;
            L_fault_recovery:
                VM_FAULT_RECOVER();
            }
        dispatch_start:
#endif  // UTIL_PLATFORM_LINUX

#ifdef HOTPOTVM_COMPUTED_GOTO
            HOTPOTVM_X_MACRO_JUMP_TABLE
        DISPATCH:  // 第一个取指
            DISPATCH()
#include "CodeDispatch.inc"
#else
    while (true) {
        op = READ_U8();
        switch (op) {
#include "CodeDispatch.inc"
        }
    }
#endif

#ifdef UTIL_PLATFORM_WIN32
        } __except (vmSehFilter(GetExceptionInformation())) {
            hasExecProblem = true;
            VM_FAULT_RECOVER();
            continue;  // 重新 arm 后从 trap_entry 继续 dispatch
        }
    }
#endif
    return HOTPOTVM_DISPATCH_CODE_UNEXPECTED;
}
