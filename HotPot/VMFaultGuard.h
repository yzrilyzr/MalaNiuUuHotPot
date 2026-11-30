#pragma once

#include "yzrutil.h"

#include <cstdint>
#include <type_traits>

#ifdef UTIL_PLATFORM_WIN32
struct _EXCEPTION_POINTERS;  // 全局作用域：GetExceptionInformation() 返回类型按此解析
#endif

namespace yzrilyzr_hotpotvm {

// Hardware trap ABI: r0 marker|OS code, r1 instruction-start module PC,
// r2 native fault address, r3 SP, r4 FP, r5 VMModule*. r6..r27 survive.
constexpr uint64_t VM_HARDWARE_TRAP_MARKER = 1ULL << 63;

enum class VMFaultKind : uint32_t {
    None = 0,
    AccessViolation,
    IntegerDivideByZero,
    StackOverflow,
    IllegalInstruction,
};

struct VMFaultInfo {
    VMFaultKind kind = VMFaultKind::None;
    uint32_t osCode = 0;
    uint64_t faultAddr = 0;
    void* hostRip = nullptr;
};

#ifdef _WIN32
// SEH filter for region-style protection (execCode's __except expression).
// Returns EXCEPTION_EXECUTE_HANDLER when a hardware fault was caught inside
// an armed region, EXCEPTION_CONTINUE_SEARCH otherwise.
int vmSehFilter(_EXCEPTION_POINTERS* ep);
#endif

EBCLASS(VMFaultGuard) {
   public:
    // Runs the entire protected invocation before its recovery frame returns.
    // false: callback returned normally; true: a hardware fault was caught.
    // Ordinary C++ exceptions propagate unchanged. Guards may be nested.
    template<class F>
    bool run(F&& callback) {
        using Callback = typename std::remove_reference<F>::type;
        return runImpl([](void* context) { (*static_cast<Callback*>(context))(); }, &callback);
    }
    // Region-style protection: registers a recovery label inside the caller's
    // function body. On a hardware fault the OS fault handler rewrites the
    // interrupted context's instruction pointer to recoveryRip and resumes,
    // so protected code keeps direct access to its own locals (run()+lambda
    // would move dispatch into a non-inlined closure and destroy
    // computed-goto optimization). Pair with disarm() (RAII).
    void arm(void* recoveryRip);
    void disarm();
    // Host/native code and JIT without unwind metadata must not be recovered
    // through this guard. A nested VM invocation installs its own protection.
    class U_EXPORT_API Suspension {
       public:
        Suspension();
        ~Suspension();
        NO_DEFAULT_COPY(Suspension)
       private:
        void* previous;
        void* recovery;
    };
    template<class F>
    static auto unprotected(F&& callback) -> decltype(callback()) {
        Suspension pause;
        return callback();
    }
    VMFaultInfo info() const;
    static uint64_t pageSize();
    static void protectNullPage(void* address, bool protect);
    static void protectROPage(void* address, bool protect);
    static void installGlobalHandlers();
    static void installAltStack();

   private:
    bool runImpl(void (*callback)(void*), void* context);
    VMFaultInfo m_info{};
    void* m_recovery = nullptr;  // 当前 region 恢复点（arm/disarm 用）
};

}  // namespace yzrilyzr_hotpotvm
