#pragma once
#include "yzrutil.h"
#include "array/Array.hpp"

namespace yzrilyzr_hotpotvm {
/** 平台无关页保护接口：只用于敏感内存，不碰普通堆。 */
ECLASS(IPageProtector, public yzrilyzr_lang::Object) {
   public:
    virtual bool lock(const void* addr, u_index length) = 0;
    virtual bool unlock(const void* addr, u_index length) = 0;
    virtual bool noAccess(const void* addr, u_index length) = 0;
    virtual bool readOnly(const void* addr, u_index length) = 0;
    virtual bool readWrite(const void* addr, u_index length) = 0;
};
u_sp<IPageProtector> createPageProtector();

/** 受保护敏感缓冲：分配即 lock，析构清零并 unlock。 */
ECLASS(SecureBuffer, public yzrilyzr_lang::Object) {
   public:
    explicit SecureBuffer(u_index length);
    ~SecureBuffer() override;
    yzrilyzr_array::ByteArray& data() { return buffer; }
    const yzrilyzr_array::ByteArray& data() const { return buffer; }

   private:
    yzrilyzr_array::ByteArray buffer;
    u_sp<IPageProtector> protector;
};
}  // namespace yzrilyzr_hotpotvm
