#pragma once
#include "yzrutil.h"

namespace yzrilyzr_hotpotvm {
using DemandPageCallback = bool(*)(uint64_t faultAddr, void* context);

/** 平台无关的按需解密页错误处理器。注册页范围后，首次访问触发解密回调。 */
ECLASS(IDemandPageFault, public yzrilyzr_lang::Object) {
   public:
    virtual bool install() = 0;
    virtual bool registerRange(uint64_t address, u_index length,
                               void* context, DemandPageCallback callback) = 0;
    virtual bool unregisterRange(uint64_t address) = 0;
};
u_sp<IDemandPageFault> createDemandPageFault();
}  // namespace yzrilyzr_hotpotvm
