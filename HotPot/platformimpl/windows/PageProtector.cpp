#ifdef _WIN32
#include "protection/IPageProtector.h"
#include <windows.h>
#include <cstdlib>
#include <cstring>

using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;

namespace yzrilyzr_hotpotvm {
ECLASS(WinPageProtector, public IPageProtector) {
   public:
    static bool disabled() {
        const char* e = getenv("HMVM_NO_PROTECT");
        return e != nullptr && strcmp(e, "1") == 0;
    }
    bool lock(const void* addr, u_index length) override {
        if (disabled() || length <= 0) return true;
        return VirtualLock(const_cast<void*>(addr), (SIZE_T)length) != 0;
    }
    bool unlock(const void* addr, u_index length) override {
        return length == 0 || VirtualUnlock(const_cast<void*>(addr), (SIZE_T)length) != 0;
    }
    bool noAccess(const void* addr, u_index length) override {
        if (length <= 0) return true;
        DWORD old = 0;
        return VirtualProtect(const_cast<void*>(addr), (SIZE_T)length, PAGE_NOACCESS, &old) != 0;
    }
    bool readOnly(const void* addr, u_index length) override {
        if (length <= 0) return true;
        DWORD old = 0;
        return VirtualProtect(const_cast<void*>(addr), (SIZE_T)length, PAGE_READONLY, &old) != 0;
    }
    bool readWrite(const void* addr, u_index length) override {
        if (length <= 0) return true;
        DWORD old = 0;
        return VirtualProtect(const_cast<void*>(addr), (SIZE_T)length, PAGE_READWRITE, &old) != 0;
    }
};

u_sp<IPageProtector> createPageProtector() { return mksp<WinPageProtector>(); }
SecureBuffer::SecureBuffer(u_index length) : buffer(length), protector(createPageProtector()) {
    if (length > 0) protector->lock(buffer.data(), length);
}
SecureBuffer::~SecureBuffer() {
    if (buffer != nullptr && buffer.length > 0) {
        std::memset(buffer.data(), 0, (size_t)buffer.length);
        protector->unlock(buffer.data(), buffer.length);
    }
}
}  // namespace yzrilyzr_hotpotvm
#endif
