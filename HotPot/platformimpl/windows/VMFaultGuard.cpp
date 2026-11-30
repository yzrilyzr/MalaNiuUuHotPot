#ifdef UTIL_PLATFORM_WIN32
#include <windows.h>  // 必须在 VMFaultGuard.h 前：GetExceptionInformation 需完整 _EXCEPTION_POINTERS
#include "VMFaultGuard.h"

#include <malloc.h>
#include <setjmp.h>
#include <stdexcept>

namespace yzrilyzr_hotpotvm {
namespace {
thread_local void* active = nullptr;
void fillFaultInfo(EXCEPTION_POINTERS* ep, VMFaultInfo* info) {
    const DWORD code = ep->ExceptionRecord->ExceptionCode;
    switch (code) {
        case EXCEPTION_ACCESS_VIOLATION: info->kind = VMFaultKind::AccessViolation; break;
        case EXCEPTION_INT_DIVIDE_BY_ZERO: info->kind = VMFaultKind::IntegerDivideByZero; break;
        case EXCEPTION_STACK_OVERFLOW: info->kind = VMFaultKind::StackOverflow; break;
        case EXCEPTION_ILLEGAL_INSTRUCTION: info->kind = VMFaultKind::IllegalInstruction; break;
        default: return;
    }
    info->osCode = code;
    info->faultAddr = code == EXCEPTION_ACCESS_VIOLATION && ep->ExceptionRecord->NumberParameters >= 2
        ? static_cast<uint64_t>(ep->ExceptionRecord->ExceptionInformation[1]) : 0;
#if defined(_M_X64) || defined(__x86_64__)
    info->hostRip = reinterpret_cast<void*>(ep->ContextRecord->Rip);
#elif defined(_M_ARM64) || defined(__aarch64__)
    info->hostRip = reinterpret_cast<void*>(ep->ContextRecord->Pc);
#elif defined(_M_IX86) || defined(__i386__)
    info->hostRip = reinterpret_cast<void*>(ep->ContextRecord->Eip);
#else
    info->hostRip = nullptr;
#endif
}
// SEH keeps the recovery frame alive until callback returns. Do not convert
// C++ exceptions (0xe06d7363) or unrelated OS exceptions into VM faults.
int faultFilter(EXCEPTION_POINTERS* ep, VMFaultInfo* info) {
    if (active != info) return EXCEPTION_CONTINUE_SEARCH;
    fillFaultInfo(ep, info);
    if (info->kind == VMFaultKind::None) return EXCEPTION_CONTINUE_SEARCH;  // C++ 异常等
    return EXCEPTION_EXECUTE_HANDLER;
}
// Keep this function free of C++ objects requiring unwinding (MSVC C2712).
__declspec(noinline) bool runSeh(void (*callback)(void*), void* context, VMFaultInfo* info) {
    __try {
        callback(context);
        return false;
    } __except (faultFilter(GetExceptionInformation(), info)) {
        return true;
    }
}
// Region-style arm()/disarm() for the interpreter dispatch loop. The
// recovery point records the fault metadata only; SEH inside the caller's
// function (__try/__except with this module's vmSehFilter) turns a hardware
// fault into the caller's recovery code, which keeps direct access to its own
// locals (run()+lambda would move dispatch into a non-inlined closure and
// destroy computed-goto optimization).
struct RecoveryPoint {
    VMFaultInfo info;
    bool armed = false;
    RecoveryPoint* previous = nullptr;
};
thread_local RecoveryPoint* recoveryStack = nullptr;
}  // namespace

// SEH filter for the interpreter's region protection: only a hardware fault
// inside an armed region becomes a VM trap; anything else keeps searching.
int vmSehFilter(EXCEPTION_POINTERS* ep) {
    RecoveryPoint* rp = recoveryStack;
    if (!rp || !rp->armed) return EXCEPTION_CONTINUE_SEARCH;
    fillFaultInfo(ep, &rp->info);
    if (rp->info.kind == VMFaultKind::None) return EXCEPTION_CONTINUE_SEARCH;
    rp->armed = false;
    return EXCEPTION_EXECUTE_HANDLER;
}

uint64_t VMFaultGuard::pageSize() {
    SYSTEM_INFO info{};
    GetSystemInfo(&info);
    return info.dwPageSize;
}
void VMFaultGuard::protectNullPage(void* address, bool protect) {
    DWORD previous;
    if (!VirtualProtect(address, static_cast<SIZE_T>(pageSize()), protect ? PAGE_NOACCESS : PAGE_READWRITE, &previous))
        throw std::runtime_error("Cannot change VM null page protection");
}

void VMFaultGuard::protectROPage(void* address, bool protect) {
    DWORD previous;
    if (!VirtualProtect(address, static_cast<SIZE_T>(pageSize()), protect ? PAGE_READONLY : PAGE_READWRITE, &previous))
        throw std::runtime_error("Cannot change VM read only page protection");
}

void VMFaultGuard::arm(void* recoveryRip) {
    m_info = {};
    auto* rp = new RecoveryPoint();
    rp->previous = recoveryStack;
    recoveryStack = rp;
    m_recovery = rp;
    rp->armed = true;
}
void VMFaultGuard::disarm() {
    RecoveryPoint* rp = static_cast<RecoveryPoint*>(m_recovery);
    if (!rp) return;
    recoveryStack = rp->previous;
    m_recovery = nullptr;
    delete rp;
}
bool VMFaultGuard::runImpl(void (*callback)(void*), void* context) {
    m_info = {};
    void* previous = active;
    active = &m_info;
    bool faulted;
    try {
        faulted = runSeh(callback, context, &m_info);
    } catch (...) {
        active = previous;
        throw;
    }
    active = previous;
    if (faulted && m_info.kind == VMFaultKind::StackOverflow && !_resetstkoflw()) {
        throw std::runtime_error("Cannot restore host stack guard after VM stack overflow");
    }
    return faulted;
}
VMFaultGuard::Suspension::Suspension() : previous(active), recovery(recoveryStack) {
    active = nullptr;
    recoveryStack = nullptr;
}
VMFaultGuard::Suspension::~Suspension() {
    active = previous;
    recoveryStack = static_cast<RecoveryPoint*>(recovery);
}
VMFaultInfo VMFaultGuard::info() const {
    if (m_recovery) return static_cast<RecoveryPoint*>(m_recovery)->info;
    return m_info;
}
// SEH is scoped to runSeh; no process-global VEH or TLS recovery buffer needed.
void VMFaultGuard::installGlobalHandlers() {}
void VMFaultGuard::installAltStack() {}

}  // namespace yzrilyzr_hotpotvm
#endif
