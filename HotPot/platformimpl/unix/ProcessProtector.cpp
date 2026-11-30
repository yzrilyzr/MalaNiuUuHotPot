#ifndef _WIN32
#include "protection/IProcessProtector.h"
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <cstdio>
#include <cstring>

namespace yzrilyzr_hotpotvm {
ECLASS(UnixProcessProtector, public IProcessProtector) {
   public:
    bool applyProcessHardening() override {
        const char* no = getenv("HMVM_NO_PROTECT");
        if (no != nullptr && strcmp(no, "1") == 0) return true;
        bool ok = true;
#ifdef PR_SET_DUMPABLE
        ok = prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) == 0 && ok;
#endif
#ifdef PTRACE_TRACEME
        // 自己 TRACE 自己后，外部 ptrace attach 会失败。
        ok = ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) == 0 && ok;
#endif
        return ok;
    }

    bool isDebuggerPresent() override {
        FILE* f = fopen("/proc/self/status", "r");
        if (f == nullptr) return false;
        char line[256];
        bool result = false;
        while (fgets(line, sizeof(line), f) != nullptr) {
            if (strncmp(line, "TracerPid:", 10) == 0) {
                int pid = 0;
                if (sscanf(line + 10, "%d", &pid) == 1 && pid != 0) result = true;
                break;
            }
        }
        fclose(f);
        return result;
    }
};

u_sp<IProcessProtector> createProcessProtector() { return mksp<UnixProcessProtector>(); }
}  // namespace yzrilyzr_hotpotvm
#endif


