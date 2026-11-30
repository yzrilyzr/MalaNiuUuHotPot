#ifdef _WIN32
#define SECURITY_WIN32
#include "protection/IDemandPageFault.h"
#include <windows.h>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <vector>

namespace yzrilyzr_hotpotvm {
namespace {
struct PageRange {
    uint64_t start;
    uint64_t end;
    void* context;
    DemandPageCallback callback;
};
std::mutex g_rangesMutex;
std::vector<PageRange> g_ranges;
volatile LONG g_installed = 0;

LONG CALLBACK demandPageVeh(EXCEPTION_POINTERS* ep) {
    if (ep == nullptr || ep->ExceptionRecord == nullptr ||
        ep->ExceptionRecord->ExceptionCode != EXCEPTION_ACCESS_VIOLATION ||
        ep->ExceptionRecord->NumberParameters < 2) {
        return EXCEPTION_CONTINUE_SEARCH;
    }
    uint64_t addr = static_cast<uint64_t>(ep->ExceptionRecord->ExceptionInformation[1]);
    DemandPageCallback callback = nullptr;
    void* context = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_rangesMutex);
        for (const PageRange& r : g_ranges) {
            if (addr >= r.start && addr < r.end) {
                callback = r.callback;
                context = r.context;
                break;
            }
        }
    }
    if (callback == nullptr) return EXCEPTION_CONTINUE_SEARCH;
    SYSTEM_INFO si{};
    GetSystemInfo(&si);
    uint64_t page = addr & ~(static_cast<uint64_t>(si.dwPageSize) - 1);
    DWORD oldProtect = 0;
    // 回调要把明文写回该页，先临时放开写权限；回调结束后恢复只读。
    if (!VirtualProtect(reinterpret_cast<void*>(page), si.dwPageSize, PAGE_READWRITE, &oldProtect)) {
        return EXCEPTION_CONTINUE_SEARCH;
    }
    bool handled = false;
    try {
        handled = callback(addr, context);
    } catch (...) {
        handled = false;
    }
    // 写 fault（链接重定位）解密后需要可写；读/执行 fault 直接恢复只读。
    // startVM 在重定位结束后会统一再保护一次，把写开的页收回只读。
    bool writeFault = ep->ExceptionRecord->ExceptionInformation[0] == 1;
    DWORD finalProtect = handled ? (writeFault ? PAGE_READWRITE : PAGE_READONLY) : PAGE_NOACCESS;
    VirtualProtect(reinterpret_cast<void*>(page), si.dwPageSize, finalProtect, &oldProtect);
    return handled ? EXCEPTION_CONTINUE_EXECUTION : EXCEPTION_CONTINUE_SEARCH;
}
}  // namespace

ECLASS(WinDemandPageFault, public IDemandPageFault) {
   public:
    bool install() override {
        if (InterlockedCompareExchange(&g_installed, 1, 0) != 0) return true;
        return AddVectoredExceptionHandler(1, demandPageVeh) != nullptr;
    }
    bool registerRange(uint64_t address, u_index length, void* context,
                       DemandPageCallback callback) override {
        if (length <= 0 || callback == nullptr) return false;
        install();
        DWORD oldProtect = 0;
        if (!VirtualProtect(reinterpret_cast<void*>(address), static_cast<SIZE_T>(length),
                            PAGE_NOACCESS, &oldProtect)) {
            if (getenv("HMVM_PAGEDEBUG") != nullptr) {
                std::fprintf(stderr, "[VEH] register fail addr=%llu err=%lu\n",
                             (unsigned long long)address, (unsigned long)GetLastError());
            }
            return false;
        }
        std::lock_guard<std::mutex> lock(g_rangesMutex);
        g_ranges.push_back({address, address + static_cast<uint64_t>(length), context, callback});
        if (getenv("HMVM_PAGEDEBUG") != nullptr) {
            std::fprintf(stderr, "[VEH] register addr=%llu count=%zu\n",
                         (unsigned long long)address, g_ranges.size());
        }
        return true;
    }
    bool unregisterRange(uint64_t address) override {
        std::lock_guard<std::mutex> lock(g_rangesMutex);
        for (auto it = g_ranges.begin(); it != g_ranges.end(); ++it) {
            if (it->start == address) {
                g_ranges.erase(it);
                return true;
            }
        }
        return false;
    }
};

u_sp<IDemandPageFault> createDemandPageFault() { return mksp<WinDemandPageFault>(); }
}  // namespace yzrilyzr_hotpotvm
#endif
