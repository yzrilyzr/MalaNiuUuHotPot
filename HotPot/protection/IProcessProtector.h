#pragma once
#include "yzrutil.h"

namespace yzrilyzr_hotpotvm {
/** 平台无关进程加固接口。默认实现设置 DACL / 禁止 core dump / 检测调试器。 */
ECLASS(IProcessProtector, public yzrilyzr_lang::Object) {
   public:
    virtual bool applyProcessHardening() = 0;
    virtual bool isDebuggerPresent() = 0;
};
u_sp<IProcessProtector> createProcessProtector();
}  // namespace yzrilyzr_hotpotvm
