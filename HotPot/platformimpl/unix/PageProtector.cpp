#ifndef _WIN32
#include "protection/IPageProtector.h"
#include <sys/mman.h>
#include <cstdlib>
#include <cstring>

using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;

namespace yzrilyzr_hotpotvm {
ECLASS(UnixPageProtector, public IPageProtector) {
   public:
    static bool disabled() {
        const char* e = getenv("HMVM_NO_PROTECT");
        return e != nullptr && strcmp(e, "1") == 0;
    }
    bool lock(const void* addr, u_index length) override {
        if (disabled() || length <= 0) return true;
        return mlock(const_cast<void*>(addr), (size_t)length) == 0;
    }
    bool unlock(const void* addr, u_index length) override {
        return length <= 0 || munlock(const_cast<void*>(addr), (size_t)length) == 0;
    }
    bool noAccess(const void* addr, u_index length) override {
        return length <= 0 || mprotect(const_cast<void*>(addr), (size_t)length, PROT_NONE) == 0;
    }
    bool readOnly(const void* addr, u_index length) override {
        return length <= 0 || mprotect(const_cast<void*>(addr), (size_t)length, PROT_READ) == 0;
    }
    bool readWrite(const void* addr, u_index length) override {
        return length <= 0 || mprotect(const_cast<void*>(addr), (size_t)length, PROT_READ | PROT_WRITE) == 0;
    }
};

u_sp<IPageProtector> createPageProtector() { return mksp<UnixPageProtector>(); }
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
