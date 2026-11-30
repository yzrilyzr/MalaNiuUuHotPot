#ifdef _WIN32
#define SECURITY_WIN32
#include "protection/IProcessProtector.h"
#include <windows.h>
#include <sddl.h>
#include <accctrl.h>
#include <securitybaseapi.h>
#include <aclapi.h>

namespace yzrilyzr_hotpotvm {
ECLASS(WinProcessProtector, public IProcessProtector) {
   public:
    bool applyProcessHardening() override {
        const char* no = getenv("HMVM_NO_PROTECT");
        if (no != nullptr && strcmp(no, "1") == 0) return true;
        // S-1-1-0 (Everyone)，手工构造避免 SDK 宏在不同 Windows Kit 版本下缺失。
        BYTE sidBuf[SECURITY_MAX_SID_SIZE];
        SID* everyone = reinterpret_cast<SID*>(sidBuf);
        everyone->Revision = SID_REVISION;
        everyone->SubAuthorityCount = 1;
        everyone->IdentifierAuthority.Value[0] = 0;
        everyone->IdentifierAuthority.Value[1] = 0;
        everyone->IdentifierAuthority.Value[2] = 0;
        everyone->IdentifierAuthority.Value[3] = 0;
        everyone->IdentifierAuthority.Value[4] = 0;
        everyone->IdentifierAuthority.Value[5] = 1;
        everyone->SubAuthority[0] = 0;

        BYTE buf[256];
        ACL* acl = reinterpret_cast<ACL*>(buf);
        if (!InitializeAcl(acl, sizeof(buf), ACL_REVISION)) return false;
        ACCESS_MASK deny = PROCESS_VM_READ | PROCESS_QUERY_INFORMATION |
                           PROCESS_QUERY_LIMITED_INFORMATION | PROCESS_DUP_HANDLE;
        if (!AddAccessDeniedAce(acl, ACL_REVISION, deny, everyone)) return false;
        // 必须给所有者一条 allow ACE，否则 ACL 里只有 deny，连进程自己后续的
        // terminate/WRITE_DAC 也会被拒绝（异常进程将无法回收）。
        HANDLE token = nullptr;
        if (OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) {
            BYTE tubuf[SECURITY_MAX_SID_SIZE + sizeof(TOKEN_USER)];
            DWORD tuLen = 0;
            if (GetTokenInformation(token, TokenUser, tubuf, sizeof(tubuf), &tuLen) && tuLen > 0) {
                SID* userSid = static_cast<SID*>(reinterpret_cast<TOKEN_USER*>(tubuf)->User.Sid);
                AddAccessAllowedAce(acl, ACL_REVISION, PROCESS_ALL_ACCESS, userSid);
            }
            CloseHandle(token);
        }
        const int SE_KERNEL_OBJECT_VALUE = 6;  // SE_OBJECT_TYPE，避免 SDK 宏缺失
        return SetSecurityInfo(GetCurrentProcess(), (SE_OBJECT_TYPE)SE_KERNEL_OBJECT_VALUE,
                               DACL_SECURITY_INFORMATION, nullptr, nullptr, acl, nullptr) == ERROR_SUCCESS;
    }

    bool isDebuggerPresent() override {
        if (IsDebuggerPresent()) return true;
        BOOL remote = FALSE;
        if (CheckRemoteDebuggerPresent(GetCurrentProcess(), &remote) && remote) return true;
        using NtQueryInformationProcessFn = LONG(WINAPI*)(HANDLE, ULONG, PVOID, ULONG, PULONG);
        // ntdll 常驻进程，函数地址只需解析一次；每次 LoadLibrary/FreeLibrary
        // 会进加载器锁，多线程下会造成所有线程一起卡顿。
        static NtQueryInformationProcessFn fn = []() -> NtQueryInformationProcessFn {
            HMODULE ntdll = LoadLibraryA("ntdll.dll");
            if (ntdll == nullptr) return nullptr;
            return reinterpret_cast<NtQueryInformationProcessFn>(
                GetProcAddress(ntdll, "NtQueryInformationProcess"));
        }();
        if (fn == nullptr) return false;
        const ULONG ProcessDebugPort = 7;
        ULONG_PTR port = 0;
        LONG status = fn(GetCurrentProcess(), ProcessDebugPort, &port, sizeof(port), nullptr);
        return status == 0 && port != 0;
    }
};

u_sp<IProcessProtector> createProcessProtector() { return mksp<WinProcessProtector>(); }
}  // namespace yzrilyzr_hotpotvm
#endif


