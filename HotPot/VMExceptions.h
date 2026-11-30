#include "VMFaultGuard.h"
#include "lang/Exception.h"
#include "lang/StringBuilder.h"
#include "util/Convert.h"

namespace yzrilyzr_hotpotvm {

class U_EXPORT_API VMCodeExecOutOfBoundsException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};
class U_EXPORT_API VMCodeExecStackOverFlowException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};
class U_EXPORT_API VMCodeExecStackUnderFlowException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};
class U_EXPORT_API VMCodeExecDivideByZeroException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};
class U_EXPORT_API VMMemoryException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};
class U_EXPORT_API VMModuleException : public yzrilyzr_lang::Exception {
   public:
    using Exception::Exception;
};

class U_EXPORT_API VMHardwareFaultException : public yzrilyzr_lang::Exception {
   public:
    explicit VMHardwareFaultException(const VMFaultInfo& info) : yzrilyzr_lang::Exception(buildMessage(info)), m_info(info) {}

    const VMFaultInfo& faultInfo() const { return m_info; }

   private:
    VMFaultInfo m_info;

    static yzrilyzr_lang::String buildMessage(const VMFaultInfo& fi) {
        yzrilyzr_lang::StringBuilder sb;
        sb += "VM hardware fault: ";
        switch (fi.kind) {
            case VMFaultKind::AccessViolation:
                sb += "access violation";
                break;
            case VMFaultKind::IntegerDivideByZero:
                sb += "divide by zero";
                break;
            case VMFaultKind::StackOverflow:
                sb += "stack overflow";
                break;
            case VMFaultKind::IllegalInstruction:
                sb += "illegal instruction";
                break;
            default:
                sb += "unknown";
                break;
        }
        sb += ", osCode=0x";
        sb += yzrilyzr_util::toHexString(fi.osCode);
        sb += ", faultAddr=0x";
        sb += yzrilyzr_util::toHexString(fi.faultAddr);
        return sb.toString();
    }
};
}  // namespace yzrilyzr_hotpotvm