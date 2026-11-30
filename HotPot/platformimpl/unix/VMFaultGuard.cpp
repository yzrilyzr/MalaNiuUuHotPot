#ifdef UTIL_PLATFORM_LINUX
#include "VMFaultGuard.h"

#include <setjmp.h>
#include <signal.h>
#include <ucontext.h>
#include <sys/mman.h>
#include <unistd.h>

#include <cerrno>
#include <cstdlib>
#include <memory>
#include <mutex>
#include <system_error>
#include <vector>

namespace yzrilyzr_hotpotvm {
namespace {
struct Recovery {
    sigjmp_buf jump;
    void* recoveryRip = nullptr;  // arm() 模式：恢复标签；nullptr = run() 模式
    bool armed = false;
    VMFaultInfo info{};
    Recovery* previous = nullptr;
};
thread_local Recovery* active = nullptr;
constexpr int signals[] = {SIGSEGV, SIGFPE, SIGBUS, SIGILL};
struct sigaction previousActions[4]{};

void signalHandler(int sig, siginfo_t* info, void* uctx) {
    Recovery* recovery = active;
    if (!recovery || !recovery->armed) {
        for (unsigned i = 0; i < 4; ++i) {
            if (signals[i] != sig) continue;
            const auto& old = previousActions[i];
            if (old.sa_handler == SIG_IGN) return;
            if (old.sa_handler != SIG_DFL) {
                if (old.sa_flags & SA_SIGINFO) old.sa_sigaction(sig, info, uctx);
                else old.sa_handler(sig);
                return;
            }
            sigaction(sig, &old, nullptr);
            raise(sig);
            return;
        }
        return;
    }
    recovery->info.kind = sig == SIGFPE ? VMFaultKind::IntegerDivideByZero
        : sig == SIGILL ? VMFaultKind::IllegalInstruction : VMFaultKind::AccessViolation;
    recovery->info.osCode = static_cast<uint32_t>(sig);
    recovery->info.faultAddr = sig == SIGSEGV || sig == SIGBUS
        ? reinterpret_cast<uint64_t>(info->si_addr) : 0;
#if defined(__x86_64__)
    recovery->info.hostRip = reinterpret_cast<void*>(static_cast<ucontext_t*>(uctx)->uc_mcontext.gregs[REG_RIP]);
#elif defined(__aarch64__)
    recovery->info.hostRip = reinterpret_cast<void*>(static_cast<ucontext_t*>(uctx)->uc_mcontext.pc);
#endif
    recovery->armed = false;
    if (recovery->recoveryRip) {
        // arm() 模式：改写 RIP 到恢复标签，返回后从该处继续（寄存器保持故障现场）。
#if defined(__x86_64__)
        static_cast<ucontext_t*>(uctx)->uc_mcontext.gregs[REG_RIP] =
            reinterpret_cast<greg_t>(recovery->recoveryRip);
#elif defined(__aarch64__)
        static_cast<ucontext_t*>(uctx)->uc_mcontext.pc =
            reinterpret_cast<uintptr_t>(recovery->recoveryRip);
#endif
        return;
    }
    // run() 模式：siglongjmp 回 sigsetjmp 点（POSIX 允许从 signal handler）。
    active = nullptr;
    siglongjmp(recovery->jump, 1);
}

struct AlternateStack {
    std::vector<char> storage;
    bool installed = false;
    ~AlternateStack() {
        if (installed) {
            stack_t disabled{};
            disabled.ss_flags = SS_DISABLE;
            sigaltstack(&disabled, nullptr);
        }
    }
};
thread_local AlternateStack alternateStack;
}

uint64_t VMFaultGuard::pageSize() {
    const long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) throw std::system_error(errno, std::generic_category(), "Query VM page size");
    return static_cast<uint64_t>(page);
}
void VMFaultGuard::protectNullPage(void* address, bool protect) {
    if (mprotect(address, static_cast<size_t>(pageSize()), protect ? PROT_NONE : PROT_READ | PROT_WRITE))
        throw std::system_error(errno, std::generic_category(), "Change VM null page protection");
}

bool VMFaultGuard::runImpl(void (*callback)(void*), void* context) {
    installGlobalHandlers();
    installAltStack();
    m_info = {};
    // Heap storage remains defined after siglongjmp. The setjmp frame remains
    // alive throughout callback. Each nested invocation has its own buffer.
    auto recovery = std::make_unique<Recovery>();
    recovery->previous = active;
    if (sigsetjmp(recovery->jump, 1) != 0) {
        active = recovery->previous;
        m_info = recovery->info;
        return true;
    }
    active = recovery.get();
    recovery->armed = true;
    try {
        callback(context);
    } catch (...) {
        active = recovery->previous;
        throw;
    }
    active = recovery->previous;
    return false;
}
void VMFaultGuard::arm(void* recoveryRip) {
    installGlobalHandlers();
    installAltStack();
    m_info = {};
    // Region-style protection: the recovery label lives inside the caller's
    // function, so dispatch keeps direct access to its own locals. The
    // Recovery is heap-owned and linked into the thread-local stack; disarm()
    // pops it. On a fault the handler rewrites the interrupted RIP to
    // recoveryRip and returns, resuming inside the caller with the fault-site
    // registers intact.
    auto* recovery = new Recovery();
    recovery->recoveryRip = recoveryRip;
    recovery->previous = active;
    active = recovery;
    recovery->armed = true;
    m_recovery = recovery;
}
void VMFaultGuard::disarm() {
    Recovery* recovery = static_cast<Recovery*>(m_recovery);
    if (!recovery) return;
    active = recovery->previous;
    m_recovery = nullptr;
    delete recovery;
}
VMFaultInfo VMFaultGuard::info() const {
    if (m_recovery) return static_cast<Recovery*>(m_recovery)->info;
    return m_info;
}
VMFaultGuard::Suspension::Suspension() : previous(active) { active = nullptr; }
VMFaultGuard::Suspension::~Suspension() { active = static_cast<Recovery*>(previous); }
VMFaultInfo VMFaultGuard::info() const { return m_info; }

void VMFaultGuard::installGlobalHandlers() {
    static std::once_flag flag;
    std::call_once(flag, []() {
        struct sigaction action{};
        action.sa_sigaction = signalHandler;
        sigemptyset(&action.sa_mask);
        action.sa_flags = SA_SIGINFO | SA_ONSTACK;
        for (unsigned i = 0; i < 4; ++i) {
            if (sigaction(signals[i], &action, &previousActions[i]) != 0) {
                const int error = errno;
                while (i > 0) { --i; sigaction(signals[i], &previousActions[i], nullptr); }
                throw std::system_error(error, std::generic_category(), "Install VM fault handler");
            }
        }
    });
}
void VMFaultGuard::installAltStack() {
    stack_t current{};
    if (sigaltstack(nullptr, &current) != 0)
        throw std::system_error(errno, std::generic_category(), "Query signal stack");
    if (!(current.ss_flags & SS_DISABLE)) return; // Preserve the embedding application's stack.
    alternateStack.storage.resize(static_cast<size_t>(SIGSTKSZ) * 2);
    stack_t stack{};
    stack.ss_sp = alternateStack.storage.data();
    stack.ss_size = alternateStack.storage.size();
    if (sigaltstack(&stack, nullptr) != 0)
        throw std::system_error(errno, std::generic_category(), "Install signal stack");
    alternateStack.installed = true;
}

}  // namespace yzrilyzr_hotpotvm
#endif
