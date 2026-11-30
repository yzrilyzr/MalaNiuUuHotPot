#ifndef _WIN32
#include "protection/IDemandPageFault.h"

namespace yzrilyzr_hotpotvm {
ECLASS(UnixDemandPageFault, public IDemandPageFault) {
   public:
    bool install() override { return true; }
    bool registerRange(uint64_t, u_index, void*, DemandPageCallback) override { return false; }
    bool unregisterRange(uint64_t) override { return false; }
};
u_sp<IDemandPageFault> createDemandPageFault() { return mksp<UnixDemandPageFault>(); }
}  // namespace yzrilyzr_hotpotvm
#endif
