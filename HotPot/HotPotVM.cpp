// HotPotVM.cpp
#include "HotPotVM.h"

#include <functional>
#include <stdexcept>
#include <thread>
#include <unordered_map>
#include <vector>

#include "VMFaultGuard.h"
#include "allocator/FreeListAllocator.h"
#include "crypto/FAQCipher.h"
#include "crypto/keys/FAQSecretKey.h"
#include "array/Array.hpp"
#include "array/Arrays.h"
#include "io/BufferedInputStream.h"
#include "io/File.h"
#include "io/FileInputStream.h"
#include <random>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include "lang/System.h"
#include "util/ByteUtil.h"
#include "util/Convert.h"
#include "vmcustom/vm_instructions.h"

using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;
using namespace yzrilyzr_io;
using namespace yzrilyzr_hotpotvm;
using namespace yzrilyzr_crypto;
using namespace yzrilyzr_allocator;
using namespace yzrilyzr_util;
namespace {
// Keep allocator metadata outside the inaccessible VM null page. The delegate
// works in a sliced address space; only this wrapper translates its offsets.
class GuardedHeapAllocator final : public IAllocator {
    UByteArray usable;
    FreeListAllocator allocator;
    uint64_t prefix;

   public:
    NO_DEFAULT_COPY(GuardedHeapAllocator)
    GuardedHeapAllocator(UByteArray &memory, uint64_t prefix) : IAllocator(memory), usable(UByteArray::wrap_ref(memory.data() + prefix, memory.length - prefix)), allocator(usable), prefix(prefix) {}
    u_index allocate(u_index size) override {
        const u_index offset = allocator.allocate(size);
        return offset ? offset + prefix : 0;
    }
    void free(u_index offset) override {
        if (offset) allocator.free(offset - prefix);
    }
    void setDoubleFreeCallback(AllocatorDoubleFreeCallback v) override { allocator.setDoubleFreeCallback(v); }
    u_index sizeOf(u_index offset) override { return offset ? allocator.sizeOf(offset - prefix) : 0; }
    void visitAllBlocks(const AllocatorBlockVisitor &visitor) { allocator.visitAllBlocks(visitor); }
};
namespace {
std::atomic<uint64_t> gDemandFaultCount{0};
std::atomic<uint64_t> gDemandFaultUs{0};
std::atomic<uint64_t> gReclaimCount{0};
std::atomic<uint64_t> gReclaimUs{0};
std::atomic<uint64_t> gDebugCheckUs{0};
static int64_t nowUs() {
    return std::chrono::duration_cast<std::chrono::microseconds>(
               std::chrono::steady_clock::now().time_since_epoch()).count();
}
static bool profTiming() {
    static const bool v = getenv("HMVM_PROFILE") != nullptr && strcmp(getenv("HMVM_PROFILE"), "1") == 0;
    return v;
}
static u_index demandChunkPages() {
    static const u_index v = []() -> u_index {
        const char* e = getenv("HMVM_DEMAND_CHUNK");
        u_index n = e != nullptr ? (u_index)std::strtoull(e, nullptr, 10) : 16;
        if (n < 1) n = 1;
        if (n > 64) n = 64;
        return n;
    }();
    return v;
}
static FAQCipher& demandCipher(VMModule& module, bool encrypt) {
    static thread_local u_sp<FAQCipher> cipher;
    static thread_local const void* keyPtr = nullptr;
    static thread_local bool cachedEncrypt = false;
    if (cipher == nullptr || keyPtr != (const void*)module.dataKey.get() || cachedEncrypt != encrypt) {
        cipher = mksp<FAQCipher>();
        cipher->setTagLength(16);
        cipher->setIV(ByteArray(12));
        FAQSecretKey key(module.dataKey->data());
        cipher->init("AES/GCM/NoPadding",
                     encrypt ? FAQCipher::ENCRYPT_MODE : FAQCipher::DECRYPT_MODE, key);
        keyPtr = (const void*)module.dataKey.get();
        cachedEncrypt = encrypt;
    }
    return *cipher;
}
struct UsCounter {
    int64_t t0;
    std::atomic<uint64_t>& count;
    std::atomic<uint64_t>& total;
    UsCounter(std::atomic<uint64_t>& c, std::atomic<uint64_t>& t)
        : t0(profTiming() ? nowUs() : 0), count(c), total(t) {}
    ~UsCounter() {
        if (profTiming()) {
            total.fetch_add((uint64_t)(nowUs() - t0), std::memory_order_relaxed);
            count.fetch_add(1, std::memory_order_relaxed);
        }
    }
};
}  // namespace
static void lockPageRange(IPageProtector* protector, uint8_t* base, uint64_t offset, uint64_t length) {
    if (protector == nullptr || length == 0) return;
    uint64_t page = VMFaultGuard::pageSize();
    uint64_t start = offset & ~(page - 1);
    uint64_t end = (offset + length + page - 1) & ~(page - 1);
    protector->lock(base + start, end - start);
}
}  // namespace

static bool decryptRawPage(VMModule& module, const ModulePage& p, UByteArray& dest, u_index off) {
    FAQCipher& c = demandCipher(module, false);
    c.resetIV(p.iv);
    c.updateAAD(p.aad);
    ByteArray dec = c.doFinal(p.cipher);
    bool ok = dec.length == p.plainLen && off + dec.length <= dest.length;
    if (ok) std::memcpy(dest.data() + off, dec.data(), (size_t)dec.length);
    std::memset(dec.data(), 0, (size_t)dec.length);
    return ok;
}
static void swapOperandBytes(uint8_t* p, u_index size) {
    for (u_index i = 0, j = size > 0 ? size - 1 : 0; i < j; i++, j--) {
        uint8_t t = p[i]; p[i] = p[j]; p[j] = t;
    }
}
static void applyDemandFixes(VMModule& module, int kind, u_index startIdx, u_index endIdx,
                             u_index startOff, UByteArray& local) {
    const u_index endOff = startOff + local.length;
    for (const auto& q : module.pages) {
        if (q == nullptr || q->kind != kind || q->index < startIdx || q->index > endIdx) continue;
        for (const OperandFix& fix : q->fixes) {
            if (fix.offset >= startOff && fix.offset + fix.size <= endOff) {
                swapOperandBytes(local.data() + fix.offset - startOff, fix.size);
            }
        }
    }
}
static bool buildDemandLocal(VMModule& module, const ModulePage& page, UByteArray& local,
                             u_index startIdx, u_index endIdx, u_index startOff) {
    const uint64_t pageSize = VMFaultGuard::pageSize();
    for (const auto& q : module.pages) {
        if (q == nullptr || q->kind != page.kind || q->index < startIdx || q->index > endIdx) continue;
        u_index off = (u_index)(q->index * pageSize) - startOff;
        if (!decryptRawPage(module, *q, local, off)) return false;
    }
    applyDemandFixes(module, page.kind, startIdx, endIdx, startOff, local);
    return true;
}

ECLASS(DemandPageContext, public yzrilyzr_lang::Object) {
   public:
    HotPotVM* vm = nullptr;
    u_sp<VMModule> module;
    u_sp<ModulePage> page;
    uint64_t registeredAddress = 0;
};
static bool decryptDemandPage(uint64_t, void* ctxPtr) {
    DemandPageContext* ctx = static_cast<DemandPageContext*>(ctxPtr);
    if (ctx == nullptr || ctx->vm == nullptr || ctx->module == nullptr || ctx->page == nullptr) return false;
    return ctx->vm->decryptDemandPageInternal(*ctx->page, *ctx->module);
}

void HotPotVM::ensureDemandConversionMap(VMModule& module) {
    // 加载阶段调用一次：解密整段、扫描操作数位置，然后丢弃明文。
    // 之后缺页只解密目标页及相邻页，不再扫整段。
    if (module.dataKey == nullptr) return;
    bool expected = false;
    if (!module.demandConversionMapBuilt.compare_exchange_strong(expected, true)) return;
    const uint64_t pageSize = VMFaultGuard::pageSize();
    for (int kind = 0; kind <= 1; kind++) {
        const u_index len = kind == 0 ? module.code.length : module.rodata.length;
        if (len <= 0) continue;
        UByteArray section(len);
        for (const auto& q : module.pages) {
            if (q == nullptr || q->kind != kind) continue;
            u_index off = (u_index)(q->index * pageSize);
            if (!decryptRawPage(module, *q, section, off)) {
                std::memset(section.data(), 0, (size_t)section.length);
                return;
            }
        }
        u_index maxIdx = 0;
        for (const auto& q : module.pages) {
            if (q != nullptr && q->kind == kind && q->index > maxIdx) maxIdx = q->index;
        }
        std::vector<ModulePage*> byIdx(maxIdx + 1, nullptr);
        for (const auto& q : module.pages) {
            if (q != nullptr && q->kind == kind && q->index <= maxIdx) byIdx[q->index] = q.get();
        }
        auto pageFor = [&](u_index off) -> ModulePage* {
            u_index idx = (u_index)(off / pageSize);
            return idx < byIdx.size() ? byIdx[idx] : nullptr;
        };
        if (kind == 0) {
            u_index pos = 0;
            while (pos < len) {
                uint8_t op = section[pos++];
                const OpFormat& fmt = InstructionFormat::get(op);
                for (uint8_t i = 0; i < fmt.count; i++) {
                    u_index opSize = fmt.sizes[i];
                    if ((fmt.swapMask & (1u << i)) && pos + opSize <= len) {
                        ModulePage* p = pageFor(pos);
                        if (p != nullptr) p->fixes.push_back({pos, opSize});
                    }
                    pos += opSize;
                }
            }
        } else {
            for (const auto& e : module.rodata_entries) {
                if (e.type != GlobalDataEntry::TYPE_INT && e.type != GlobalDataEntry::TYPE_FLOAT &&
                    e.type != GlobalDataEntry::TYPE_ADDR) continue;
                if (e.offset + 8 > len) continue;
                ModulePage* p = pageFor(e.offset);
                if (p != nullptr) p->fixes.push_back({(u_index)e.offset, 8});
            }
        }
        std::memset(section.data(), 0, (size_t)section.length);
    }
}

bool HotPotVM::decryptDemandPageInternal(ModulePage& page, VMModule& module) {
    UsCounter timing(gDemandFaultCount, gDemandFaultUs);
    // 每页独立状态：0=密文 1=解密中 2=明文 3=回收中。
    for (;;) {
        int st = page.demandState.load(std::memory_order_acquire);
        if (st == 2) return true;
        if (st == 0 && page.demandState.compare_exchange_weak(st, 1,
                std::memory_order_acq_rel, std::memory_order_acquire)) break;
        std::this_thread::yield();
    }
    if (module.dataKey == nullptr) {
        page.demandState.store(0, std::memory_order_release);
        return false;
    }
    const uint64_t pageSize = VMFaultGuard::pageSize();
    const u_index sectionLen = page.kind == 0 ? module.code.length : module.rodata.length;
    u_index lastIdx = 0;
    for (const auto& q : module.pages) {
        if (q != nullptr && q->kind == page.kind && q->index > lastIdx) lastIdx = q->index;
    }
    // 首次访问按 64KB 块批量解密：页表仍是 4KB，冷页仍按页回收，
    // 但异常次数从每页一次降到每 16 页一次，启动阶段明显更快。
    const u_index chunkPages = demandChunkPages();
    const u_index chunkStart = (page.index / chunkPages) * chunkPages;
    const u_index chunkEnd = chunkStart + chunkPages - 1 > lastIdx ? lastIdx : chunkStart + chunkPages - 1;
    const u_index winStart = chunkStart > 0 ? chunkStart - 1 : 0;
    const u_index winEnd = chunkEnd + 1 > lastIdx ? lastIdx : chunkEnd + 1;
    const u_index startOff = (u_index)(winStart * pageSize);
    u_index span = (u_index)((winEnd - winStart + 1) * pageSize);
    if (startOff + span > sectionLen) span = sectionLen > startOff ? sectionLen - startOff : 0;
    UByteArray local(span);
    std::vector<ModulePage*> toWrite;
    bool ok = false;
    try {
        if (span > 0 && buildDemandLocal(module, page, local, winStart, winEnd, startOff)) {
            for (const auto& q : module.pages) {
                if (q == nullptr || q->kind != page.kind ||
                    q->index < chunkStart || q->index > chunkEnd || q->plainLen <= 0 || q->vmOffset == 0) continue;
                if (q.get() == &page) {
                    // 目标页已在函数入口 CAS 到 1，直接纳入本批。
                    toWrite.push_back(q.get());
                    continue;
                }
                int expected = 0;
                if (q->demandState.compare_exchange_strong(expected, 1,
                        std::memory_order_acq_rel, std::memory_order_acquire)) toWrite.push_back(q.get());
            }
            const uint64_t tick = (uint64_t)std::chrono::duration_cast<std::chrono::milliseconds>(
                                      std::chrono::steady_clock::now().time_since_epoch()).count();
            for (ModulePage* q : toWrite) {
                u_index off = (u_index)(q->index * pageSize) - startOff;
                if (off + q->plainLen > span) { ok = false; break; }
                UByteArray plain(q->plainLen);
                std::memcpy(plain.data(), local.data() + off, (size_t)q->plainLen);
                if (pageProtector != nullptr) pageProtector->readWrite(memory.data() + q->vmOffset, pageSize);
                writeDemandPage(*q, plain);
                if (pageProtector != nullptr) pageProtector->readOnly(memory.data() + q->vmOffset, pageSize);
                q->decrypted = true;
                q->lastAccessTick = tick;
                q->demandState.store(2, std::memory_order_release);
            }
            ok = !toWrite.empty();
        }
    } catch (...) {
        ok = false;
    }
    for (ModulePage* q : toWrite) {
        if (q->demandState.load(std::memory_order_acquire) == 1) {
            q->demandState.store(0, std::memory_order_release);
        }
    }
    if (page.demandState.load(std::memory_order_acquire) == 1) {
        page.demandState.store(0, std::memory_order_release);
    }
    std::memset(local.data(), 0, (size_t)local.length);
    return ok;
}

HotPotVM::~HotPotVM() { stopVM(); }

void HotPotVM::stopVM() {
    // 停掉后台回收线程，避免它在新号模块析构后继续访问页面元数据。
    if (reclaimThread.joinable()) {
        reclaimThreadStop.store(true, std::memory_order_release);
        reclaimThread.join();
    }
    // 先撤销缺页注册并释放持有 VMModule 强引用的上下文。
    if (demandPageFault != nullptr) {
        for (const auto& c : demandContexts) {
            DemandPageContext* ctx = static_cast<DemandPageContext*>(c.get());
            if (ctx != nullptr && ctx->registeredAddress != 0) {
                demandPageFault->unregisterRange(ctx->registeredAddress);
            }
        }
    }
    demandContexts.clear();
    // 卸载模块
    unloadModules();
    unprotectAllPage();
    if (profTiming()) {
        System::err.println(String("[PROF] demand faults=") + gDemandFaultCount.load() +
                            " us=" + gDemandFaultUs.load() +
                            " reclaims=" + gReclaimCount.load() +
                            " us=" + gReclaimUs.load() +
                            " debugChecksUs=" + gDebugCheckUs.load());
    }
}

void HotPotVM::applyHardeningOnce() {
    if (hardeningApplied) return;
    hardeningApplied = true;
    if (hardening == nullptr) hardening = createProcessProtector();
    if (demandPageFault == nullptr) demandPageFault = createDemandPageFault();
    demandPageFault->install();
    hardening->applyProcessHardening();
    if (hardening->isDebuggerPresent()) corruptVmMemory();
    const char* no = getenv("HMVM_NO_PROTECT");
    if ((no == nullptr || strcmp(no, "1") != 0) && !reclaimThread.joinable()) {
        reclaimThreadStop.store(false, std::memory_order_release);
        reclaimThread = std::thread(&HotPotVM::reclaimLoop, this);
    }
}

void HotPotVM::corruptVmMemory() {
    if (memory == nullptr || memory.length <= 0) return;
    std::random_device rd;
    std::mt19937_64 rng(rd());
    for (const auto& pair : modules) {
        VMModule* mod = pair.second.get();
        if (mod == nullptr || mod->code_base == 0 || mod->code.length <= 0) continue;
        for (int32_t i = 0; i < 32; i++) {
            uint64_t value = rng();
            uint64_t offset = value % mod->code.length;
            *(uint64_t*)(memory.data() + mod->code_base + offset) = value;
        }
    }
}

void HotPotVM::writeDemandPage(const ModulePage& page, const UByteArray& plain) {
    if (page.vmOffset == 0 || plain.length <= 0 || memory.data() == nullptr) return;
    std::memcpy(memory.data() + page.vmOffset, plain.data(), (size_t)plain.length);
}

void HotPotVM::beginExecScope() { activeExecCount.fetch_add(1, std::memory_order_acq_rel); }
void HotPotVM::endExecScope() { activeExecCount.fetch_sub(1, std::memory_order_acq_rel); }

void HotPotVM::reclaimLoop() {
    uint64_t idleMs = 5000;
    const char* coldMs = getenv("HMVM_COLD_MS");
    if (coldMs != nullptr) idleMs = (uint64_t)std::strtoull(coldMs, nullptr, 10);
    while (!reclaimThreadStop.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(64));
        if (suppressReclaim.load(std::memory_order_acquire)) continue;
        // 有 VM 线程正在解释执行时不回收，避免和正在读取的页竞争。
        if (activeExecCount.load(std::memory_order_acquire) != 0) continue;
        if (hardening != nullptr) {
            int64_t dbgT0 = profTiming() ? nowUs() : 0;
            bool dbgPresent = hardening->isDebuggerPresent();
            if (profTiming()) gDebugCheckUs.fetch_add((uint64_t)(nowUs() - dbgT0), std::memory_order_relaxed);
            if (dbgPresent) {
                reclaimDemandPages(true, 0, 0);
                corruptVmMemory();
                continue;
            }
        }
        reclaimDemandPages(false, idleMs, 4);
    }
}

void HotPotVM::reclaimDemandPages(bool all, uint64_t maxIdleMs, u_index maxPages) {
    UsCounter timing(gReclaimCount, gReclaimUs);
    if (memory.data() == nullptr) return;
    const uint64_t pageSize = VMFaultGuard::pageSize();
    const uint64_t now = (uint64_t)std::chrono::duration_cast<std::chrono::milliseconds>(
                             std::chrono::steady_clock::now().time_since_epoch()).count();
    const bool dbg = getenv("HMVM_PAGEDEBUG") != nullptr;
    // 每页独立状态机：只 CAS 目标页，不持全局锁，不会让所有线程一起等。
    static thread_local std::random_device rd;
    u_index reclaimed = 0;

    for (const auto& pair : modules) {
        VMModule* mod = pair.second.get();
        if (mod == nullptr || mod->dataKey == nullptr) continue;
        for (const auto& sp : mod->pages) {
            ModulePage* p = sp.get();
            if (p == nullptr || p->plainLen <= 0 || p->vmOffset == 0) continue;
            if (!all && now - p->lastAccessTick < maxIdleMs) continue;
            if (!all && maxPages > 0 && reclaimed >= maxPages) return;
            int expected = 2;  // 只回收当前是明文的页
            if (!p->demandState.compare_exchange_strong(expected, 3,
                    std::memory_order_acq_rel, std::memory_order_acquire)) continue;

            const u_index sectionLen = p->kind == 0 ? mod->code.length : mod->rodata.length;
            const u_index startIdx = p->index > 0 ? p->index - 1 : 0;
            const u_index endIdx = p->index + 1;
            const u_index startOff = (u_index)(startIdx * pageSize);
            u_index span = (u_index)((endIdx - startIdx + 1) * pageSize);
            if (startOff + span > sectionLen) span = sectionLen > startOff ? sectionLen - startOff : 0;
            UByteArray local(span);
            bool ok = false;
            try {
                if (span > 0 && buildDemandLocal(*mod, *p, local, startIdx, endIdx, startOff)) {
                    // 覆盖已解密页的运行时补丁（native 序），再转回大端。
                    for (const auto& q : mod->pages) {
                        if (q == nullptr || q->kind != p->kind || q->index < startIdx || q->index > endIdx) continue;
                        if (q->demandState.load(std::memory_order_acquire) != 2 || q->vmOffset == 0) continue;
                        u_index off = (u_index)(q->index * pageSize) - startOff;
                        if (off + q->plainLen > span) { ok = false; break; }
                        std::memcpy(local.data() + off, memory.data() + q->vmOffset, (size_t)q->plainLen);
                    }
                    if (!ok) { std::memset(local.data(), 0, (size_t)local.length); }
                    else {
                        applyDemandFixes(*mod, p->kind, startIdx, endIdx, startOff, local);
                        u_index targetOff = (u_index)(p->index * pageSize) - startOff;
                        if (targetOff + p->plainLen <= span) {
                            ByteArray be(p->plainLen);
                            std::memcpy(be.data(), local.data() + targetOff, (size_t)p->plainLen);
                            ByteArray iv(12);
                            for (u_index i = 0; i < iv.length; i++) iv[i] = (int8_t)rd();
                            FAQCipher& c = demandCipher(*mod, true);
                            c.resetIV(iv);
                            c.updateAAD(p->aad);
                            ByteArray enc = c.doFinal(be);
                            p->cipher = enc;
                            p->iv = iv;
                            // 先解锁写权限再清零，避免 VEH 重入。
                            if (pageProtector != nullptr) {
                                pageProtector->readWrite(memory.data() + p->vmOffset, pageSize);
                            }
                            std::memset(memory.data() + p->vmOffset, 0, (size_t)pageSize);
                            if (pageProtector != nullptr) {
                                pageProtector->noAccess(memory.data() + p->vmOffset, pageSize);
                            }
                            p->decrypted = false;
                            p->lastAccessTick = 0;
                            reclaimed++;
                            ok = true;
                            if (dbg) {
                                System::err.println(String("[PAGE] reclaim kind=") + p->kind +
                                                    " idx=" + p->index);
                            }
                            std::memset(be.data(), 0, (size_t)be.length);
                        }
                    }
                    std::memset(local.data(), 0, (size_t)local.length);
                }
            } catch (...) {
                ok = false;
            }
            // 成功：页已重新加密并 NOACCESS → 0；失败：明文仍有效 → 回到 2。
            p->demandState.store(ok ? 0 : 2, std::memory_order_release);
            if (!all && maxPages > 0 && reclaimed >= maxPages) return;
        }
    }
}

void HotPotVM::setOptions(VMOptions &opt) {
    // 对齐内存大小到页大小（通常 4KB）
    options = opt;
    if (options.memoryPool != nullptr) {
        options.maxMemory = options.memoryPool.length;
    }
    options.minMemory = (options.minMemory + 4095) & ~4095;
    options.maxMemory = (options.maxMemory + 4095) & ~4095;
}

void HotPotVM::unloadModules() {
    if (modules.empty() && modules_by_id.empty() && module_name_to_id.empty()) {
        return;
    }
    struct SuppressReclaim {
        std::atomic<bool>& flag;
        explicit SuppressReclaim(std::atomic<bool>& f) : flag(f) { flag.store(true); }
        ~SuppressReclaim() { flag.store(false); }
    } suppress(suppressReclaim);
    uint64_t defSize = getDefaultStackMemorySize();
    auto stack = allocateRAIIHeapMemory(defSize);
    auto tls = allocateRAIIHeapMemory(defSize);
    VMExecThreadParam tenv{0, stack, tls};
    for (auto m : modules) {
        runModuleUnload(*m.second, tenv);
    }
    // unload 代码执行完毕后才回收热页，避免把正在执行的 unload 页清零。
    reclaimDemandPages(true, 0, 0);
    // modules.clear() 之前恢复可读写，否则泄漏检测等宿主代码读到 NOACCESS 页会崩。
    unprotectAllPage();
    // 清理所有模块
    modules.clear();
    modules_by_id.clear();
    module_name_to_id.clear();
}
void HotPotVM::startVM() {
    struct SuppressReclaimScope {
        std::atomic<bool>& flag;
        explicit SuppressReclaimScope(std::atomic<bool>& f) : flag(f) { flag.store(true); }
        ~SuppressReclaimScope() { flag.store(false); }
    } suppress(suppressReclaim);
    // 初始化 VM 内部状态
    // 初始化内存池
    if (options.memoryPool == nullptr) {
        int64_t memSize = options.maxMemory + VMFaultGuard::pageSize() - 1;
        uint8_t *memSrc = new uint8_t[memSize];
        setMemorySource(UByteArray::wrap(memSrc, memSize));
    } else {
        setMemorySource(options.memoryPool);
    }
    // JIT：组合封装在 JITManager，按选项启用
    if (options.enableJit) {
        jit = std::make_unique<JITManager>(this);
    }
    // ===== 2. 设硬件 fault 恢复点 =====
    // VMFaultGuard::installGlobalHandlers();

    if (!options.modulePath.empty()) {
        for (auto &str : options.modulePath) {
            loadModuleFile(File(str));
        }
        // 先重定位（resolveImports 填充 imp.resolved_module_id），再按 import 依赖
        // 拓扑排序（std 先，主项目后），保证 _module_load_ 初始化时依赖模块已就绪
        for (auto &mod : modules) {
            if (!relocateModule(*mod.second)) return;
            // 重定位写开了需求解密页，写完后收回只读；未解密页保持 NOACCESS。
            protectModuleRodata(*mod.second, true);
        }
        std::vector<VMModule *> initOrder;
        std::unordered_map<VMModule *, bool> done;
        std::function<void(VMModule &)> visit = [&](VMModule &mod) {
            if (done[&mod]) return;
            done[&mod] = true;
            for (auto &imp : mod.imports) {
                if (imp.resolved_module_id != 0) {
                    auto dep = getModuleById(imp.resolved_module_id);
                    if (dep != nullptr && dep.get() != &mod) visit(*dep);
                }
            }
            initOrder.push_back(&mod);
        };
        for (auto &mod : modules) {
            visit(*mod.second);
        }
        // 执行
        uint64_t defSize = getDefaultStackMemorySize();
        auto stack = allocateRAIIHeapMemory(defSize);
        auto tls = allocateRAIIHeapMemory(defSize);
        VMExecThreadParam tenv{0, stack, tls};
        // 初始化会写入 rodata 里的延迟初始化全局槽（const 但初值非常量），
        // 所以每个模块在**自己**初始化完成后立刻保护，后续模块的初始化就不能再
        // 修改前面模块的 code/rodata（initOrder 是依赖拓扑序，依赖先初始化）。
        for (auto *mod : initOrder) {
            runModuleLoad(*mod, tenv);
        }
    }
}
void HotPotVM::protectSection(uint64_t offset, uint64_t length, bool protect) {
    uint64_t pageSize = VMFaultGuard::pageSize();
    uint8_t *memBase = memory.data();
    for (uint64_t i = 0; i < length; i += pageSize) {
        VMFaultGuard::protectROPage(memBase + offset + i, protect);
    }
}
void HotPotVM::protectModuleRodata(VMModule &module, bool protect) {
    if (!module.pages.empty() && pageProtector != nullptr) {
        uint8_t* base = memory.data();
        for (const auto& p : module.pages) {
            if (p == nullptr || p->vmOffset == 0) continue;
            if (!protect) {
                pageProtector->readWrite(base + p->vmOffset, VMFaultGuard::pageSize());
            } else if (!p->decrypted) {
                pageProtector->noAccess(base + p->vmOffset, VMFaultGuard::pageSize());
            } else {
                pageProtector->readOnly(base + p->vmOffset, VMFaultGuard::pageSize());
            }
        }
        module.rodataPageProtected = protect;
        return;
    }
    // 保护 code 和 rodata
    if (module.code_base != 0) {
        protectSection(module.code_base, module.code.length, protect);
    }
    if (module.rodata_base != 0) {
        protectSection(module.rodata_base, module.rodata.length, protect);
    }
    module.rodataPageProtected = protect;
}

void HotPotVM::unprotectAllPage() {
    for (auto &mPair : modules) {
        protectModuleRodata(*mPair.second, false);
    }
    if (nullPageProtected) {
        VMFaultGuard::protectNullPage(memory.data(), false);
        nullPageProtected = false;
    }
}
void HotPotVM::setMemorySource(yzrilyzr_array::UByteArray src) {
    System::out.println(String("[VM] New memory source: ") + src.length);
    const uint64_t page = VMFaultGuard::pageSize();
    const uint64_t raw = (uint64_t)src.data();
    const uint64_t aligned = (raw + page - 1) & ~(page - 1);
    const uint64_t slop = aligned - raw;
    const uint64_t length = src.length > slop ? (src.length - slop) & ~(page - 1) : 0;
    if (length <= page + 128) throw std::invalid_argument("Memory pool too small for null guard page");
    unprotectAllPage();
    std::lock_guard<std::mutex> guard(heapMutex);
    heapAllocator.reset();
    memory = nullptr;
    memoryBacking = src;
    memory = UByteArray::wrap_ref((uint8_t *)aligned, length);
    // memset(memory.data(), 0xcc, memory.length);
    heapAllocator = mksp<GuardedHeapAllocator>(memory, page);
    if (doubleFreeCallback != nullptr) {
        heapAllocator->setDoubleFreeCallback(doubleFreeCallback);
    }
    VMFaultGuard::protectNullPage(memory.data(), true);
    nullPageProtected = true;
    for (auto &mPair : modules) {
        protectModuleRodata(*mPair.second, true);
    }
}

static double hpProfNowMs(){ return std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count(); }
static bool hpProfEnabled(){ const char* e=getenv("HMVM_PROFILE"); return e!=nullptr&&strcmp(e,"1")==0; }

void HotPotVM::loadModuleFile(File f) {
    try {
        if (f.isFile() && f.getName().endsWith(".vmm") && f.length() > 0) {
            System::out.println(String("[VM] Loading module file: ") + f.getAbsolutePath());
            FileInputStream fis(f);
            BufferedInputStream bis(fis);
            double t0=hpProfEnabled()?hpProfNowMs():0;
            auto mod=VMModule::readModule(bis);
            double t1=hpProfEnabled()?hpProfNowMs():0;
            loadModule(mod);
            if (hpProfEnabled()) System::err.println(String("[PROF] loadModule read=") + (t1 - t0) + "ms install=" + (hpProfNowMs() - t1) + "ms name=" + mod->name);
        } else if (f.isDirectory()) {
            auto files = f.listFiles();
            std::sort(files.begin(), files.end(), [](const File &lhs, const File &rhs) { return lhs.getName().compareTo(rhs.getName()) < 0; });
            for (auto &ff : files) {
                loadModuleFile(ff);
            }
        }
    } catch (Exception &e) {
        System::err.println(String("[VMBase] Cannot load module file: ") + f.getAbsolutePath() + " : " + e.what());
    }
}

void HotPotVM::registerNativeFunction(uint64_t vmAddress, NativeFunc func) {
    // 存储原生函数映射
    // 可以使用一个成员变量 std::unordered_map<uint64_t, void*> native_funcs;
    // vmAddress 是字节码中 NATCALL 指令使用的函数 ID
    native_funcs[vmAddress] = func;
}

u_sp<VMModule> HotPotVM::getModule(const yzrilyzr_lang::String &moduleName) {
    auto it = modules.find(moduleName);
    if (it != modules.end()) {
        return it->second;
    }
    return nullptr;
}
// VM.cpp
u_sp<VMModule> HotPotVM::findModuleByAddress(uint64_t addr) const {
    for (const auto &it : modules) {
        auto mod = it.second;
        // 代码段范围：[code_base, code_base + code_size)
        if (addr >= mod->code_base && addr < mod->code_base + mod->code.length) {
            return mod;
        }
    }
    return nullptr;
}
std::optional<ModuleExport> HotPotVM::findModuleExport(const yzrilyzr_lang::String &moduleName, const yzrilyzr_lang::String &functionName) {
    u_sp<VMModule> module = getModule(moduleName);
    if (!module) {
        // 模块未找到
        System::out.println(String("[VM] Module ") + moduleName + " not found");
        return std::nullopt;
    }
    // 获取导出函数地址
    auto eAddr = module->getExportAddress(functionName);
    if (!eAddr.has_value()) {
        return std::nullopt;
    }
    return ModuleExport{module.get(), eAddr.value()};
}

int32_t HotPotVM::execCodeByModuleExport(const ModuleExport& entry, const VMExecThreadParam& tenv) {
    // 设置全局入口点到模块代码基址+模块相对入口点
    return execCode(entry.module, entry.codeGlobal(), tenv);
}

void HotPotVM::growMemory(uint64_t needed) {
    if (options.memoryPool != nullptr) {
        System::err.println("[VM] Cannot grow memory due to custom memory pool");
        return;
    }
    // 扩展内存池
    uint64_t current = memory.size();
    uint64_t new_size = current + needed;

    // 检查是否超过最大内存限制
    // 可以在这里抛出异常或返回错误
    if (new_size > options.maxMemory) {
        // 内存不足
        System::err.println("[VM] Out of memory");
        return;
    }
    setMemorySource(UByteArray(new_size + VMFaultGuard::pageSize() - 1));
}
uint64_t HotPotVM::getDefaultStackMemorySize() const { return Math::min(options.maxMemory / 2, 1024ULL * 1024); }

// ==================== 分配内存 ====================
uint64_t HotPotVM::allocateHeapMemory(uint64_t size) {
    if (!heapAllocator) return 0;
    std::lock_guard<std::mutex> guard(heapMutex);
    return heapAllocator->allocate(size);
}
uint64_t HotPotVM::reallocateHeapMemory(u_index old_offset, u_index new_size) {
    if (!heapAllocator) return 0;
    std::lock_guard<std::mutex> guard(heapMutex);
    return heapAllocator->reallocate(old_offset, new_size);
}
void HotPotVM::freeHeapMemory(uint64_t offset) {
    if (!heapAllocator || offset == 0) return;
    std::lock_guard<std::mutex> guard(heapMutex);
    heapAllocator->free(offset);
}

void HotPotVM::setDoubleFreeCallback(const AllocatorDoubleFreeCallback v) { doubleFreeCallback = v; }
void HotPotVM::dumpLeaks(const AllocatorBlockVisitor v) {
    std::lock_guard<std::mutex> guard(heapMutex);
    if (v != nullptr) {
        heapAllocator->visitAllBlocks(v);
    } else {
        uint64_t live = 0, bytes = 0, idx = 0;
        heapAllocator->visitAllBlocks([&](uint64_t off, uint64_t sz) -> bool {
            live++;
            bytes += sz;
            if (idx < 20) {  // 只打前 20 个，避免刷屏
                std::cout << "    #" << idx << " offset=" << off << " size=" << sz << std::endl;
            }
            idx++;
            return true;  // 继续遍历
        });

        std::cout << "  Live allocations: " << live << std::endl;
        std::cout << "  Live bytes: " << bytes << std::endl;
    }
}

void HotPotVM::loadModule(u_sp<VMModule> module) {
    if (!module) return;
    applyHardeningOnce();
    // 加载阶段一次性生成操作数位置表，避免运行期缺页时扫整段。
    ensureDemandConversionMap(*module);
    if (hardening != nullptr && hardening->isDebuggerPresent()) corruptVmMemory();
    if (pageProtector == nullptr) pageProtector = createPageProtector();
    uint32_t module_id = next_module_id++;
    module->runtime_id = module_id;

    // ========== 分配内存并复制各段 ==========

    // 计算总需要分配的大小（对齐到 16 字节）
    uint64_t pageSize = VMFaultGuard::pageSize();
    uint64_t pageSizeMinus1 = pageSize - 1;
    uint64_t total_size = 0;
    uint64_t code_offset = total_size;
    total_size += module->code.length;
    total_size = (total_size + pageSizeMinus1) & ~pageSizeMinus1;  // 对齐页面

    uint64_t rodata_offset = total_size;
    total_size += module->rodata.length;
    total_size = (total_size + pageSizeMinus1) & ~pageSizeMinus1;  // 对齐页面

    uint64_t rw_offset = total_size;
    total_size += module->rwdata.length;
    total_size = (total_size + 15) & ~15;  // 16字节对齐

    uint64_t zi_offset = total_size;
    total_size += module->zidata_size;

    // 从 VM 堆分配内存。FreeListAllocator 只保证 16 字节对齐，但 code/rodata
    // 要按页保护（VirtualProtect 要求地址页对齐），所以多申请一页余量后把
    // module_base 向上取整到页边界。memory.data() 本身页对齐，因此偏移页对齐
    // 等价于绝对地址页对齐。原始分配偏移记在 module_alloc_base，卸载时用它 free。
    uint64_t alloc_size = total_size + pageSizeMinus1;
    uint64_t alloc_base = allocateHeapMemory(alloc_size);
    if (alloc_base == 0) {
        System::err.println("Failed to allocate memory for module: " + module->name);
        return;
    }
    uint64_t module_base = (alloc_base + pageSizeMinus1) & ~pageSizeMinus1;
    module->module_alloc_base = alloc_base;

    uint8_t *vm_mem_base = memory.data();

    // 复制代码段
    if (module->code.length > 0) {
        memcpy(vm_mem_base + module_base + code_offset, module->code.data(), module->code.length);
        module->code_base = module_base + code_offset;
    } else {
        module->code_base = 0;
    }

    // 复制 rodata 段
    if (module->rodata.length > 0) {
        memcpy(vm_mem_base + module_base + rodata_offset, module->rodata.data(), module->rodata.length);
        module->rodata_base = module_base + rodata_offset;
    } else {
        module->rodata_base = 0;
    }

    // 复制 rw 段（已初始化数据）
    if (module->rwdata.length > 0) {
        memcpy(vm_mem_base + module_base + rw_offset, module->rwdata.data(), module->rwdata.length);
        module->rwdata_base = module_base + rw_offset;
    } else {
        module->rwdata_base = 0;
    }

    // zi 段（零初始化，不需要复制）
    if (module->zidata_size > 0) {
        memset(vm_mem_base + module_base + zi_offset, 0, module->zidata_size);
        module->zidata_base = module_base + zi_offset;
    } else {
        module->zidata_base = 0;
    }

    // 按需解密页：仅注册 NOACCESS 范围，第一次访问时由 VEH 解密单页。
    for (const auto& page : module->pages) {
        if (page == nullptr || page->plainLen <= 0) continue;
        uint64_t sectionBase = page->kind == 0 ? module_base + code_offset : module_base + rodata_offset;
        page->vmOffset = sectionBase + page->index * VMFaultGuard::pageSize();
        u_sp<DemandPageContext> ctx = mksp<DemandPageContext>();
        ctx->vm = this;
        ctx->module = module;
        ctx->page = page;
        demandContexts.push_back(ctx);
        if (demandPageFault != nullptr) {
            ctx->registeredAddress = (uint64_t)(vm_mem_base + page->vmOffset);
            demandPageFault->registerRange(ctx->registeredAddress,
                                           VMFaultGuard::pageSize(), ctx.get(), decryptDemandPage);
        }
        if (pageProtector != nullptr) {
            pageProtector->noAccess(vm_mem_base + page->vmOffset, VMFaultGuard::pageSize());
        }
        if (getenv("HMVM_PAGEDEBUG") != nullptr) {
            System::err.println(String("[PAGE] reg kind=") + page->kind + " idx=" + page->index +
                                " off=" + page->vmOffset + " abs=" + (uint64_t)(vm_mem_base + page->vmOffset) +
                                " len=" + page->plainLen);
        }
    }
    lockPageRange(pageProtector.get(), vm_mem_base, module_base + code_offset, module->code.length);
    lockPageRange(pageProtector.get(), vm_mem_base, module_base + rodata_offset, module->rodata.length);
    // 记录模块的内存基址
    module->module_base = module_base;
    module->module_in_mem_size = (module_base - alloc_base) + total_size;

    // 添加到模块映射
    if (modules.find(module->name) != modules.end()) {
        System::out.println("[VM] Module " + module->name + " reloaded");
    }
    modules_by_id[module_id] = module;
    module_name_to_id[module->name] = module_id;
    modules[module->name] = module;
    module->buildExportMap();
    module->is_loaded = true;
    // System::out.println(String("Loaded module: ") + module->name);
}
bool HotPotVM::relocateModule(VMModule &module) {
    // 解析导入符号
    if (!resolveImports(module)) {
        System::err.println("Failed to resolve imports for module: " + module.name);
        return false;
    }
    // 应用重定位
    applyRelocations(module);
    return true;
}
u_sp<VMModule> HotPotVM::getModuleById(uint32_t id) {
    auto it = modules_by_id.find(id);
    return (it != modules_by_id.end()) ? it->second : nullptr;
}

uint32_t HotPotVM::getModuleIdByName(const String &name) {
    auto it = module_name_to_id.find(name);
    return (it != module_name_to_id.end()) ? it->second : 0;
}
// 解析导入符号（在 loadModule 之前调用）
bool HotPotVM::resolveImports(VMModule &mod) {
    bool all_resolved = true;

    for (auto &imp : mod.imports) {
        if (imp.resolved) continue;

        // 查找模块
        u_sp<VMModule> target_mod = nullptr;
        uint32_t target_mod_id = 0;

        if (!imp.module_name.isEmpty()) {
            target_mod_id = getModuleIdByName(imp.module_name);
            if (target_mod_id != 0) {
                target_mod = getModuleById(target_mod_id);
            }
        } else {
            // 全局搜索
            for (auto &pair : modules_by_id) {
                if (pair.second->getExportAddress(imp.name) != 0) {
                    target_mod = pair.second;
                    target_mod_id = pair.first;
                    break;
                }
            }
        }

        if (target_mod) {
            auto addr = target_mod->getExportAddress(imp.name);
            if (addr.has_value()) {
                imp.resolved_addr = addr.value();
                imp.resolved_module_id = target_mod_id;
                imp.resolved = true;
                // System::out.println(String("Module '") + mod.name + "' imported '" + imp.name + "' from '" + imp.module_name + "'");
                continue;
            }
        }
        System::out.println(String("[VM] Failed to resolve import '") + imp.name + "' from '" + imp.module_name + "'");
        all_resolved = false;
    }

    return all_resolved;
}
// 应用重定位（使用解析后的符号地址）
void HotPotVM::applyRelocations(VMModule &mod) {
    if (getenv("HMVM_PAGEDEBUG") != nullptr) {
        System::err.println(String("[RELOC] begin ") + mod.name + " count=" + mod.relocations.size());
    }
    for (auto &reloc : mod.relocations) {
        if (getenv("HMVM_PAGEDEBUG") != nullptr && reloc.offset >= 2320 && reloc.offset <= 2350) {
            System::err.println(String("[RELOC] near off=") + reloc.offset + " size=" + (int)reloc.size +
                                " type=" + (int)reloc.type + " idx=" + reloc.importEntryIndex);
        }
        uint64_t patch_addr = mod.code_base + reloc.offset;
        uint8_t *vm_mem = getMemoryData();

        // symbol_id 为导入表索引 + 1（0 表示本地符号）
        if (reloc.importEntryIndex == 0) {
            // 本地符号，转换为内存绝对地址
            switch (reloc.type) {
                case RELOC_CODE_REF: {
                    if (reloc.size == 8) {
                        // 函数指针值（&c:——闭包 __fn 等）：转绝对偏移（贴近真机 .reloc）
                        auto ptr = (uint64_t *)(vm_mem + patch_addr);
                        *ptr += mod.code_base;
                    } else if (reloc.size == 4) {
                        // 相对偏移，不动
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
                case RELOC_LABEL: {
                    if (reloc.size == 8) {
                        // handlerLabel（LOAD_IMM 的 imm，异常链 handler_pc）：
                        // 加载期 +code_base 绝对化（handler 是绝对 pc，CONTEXT_RESTORE 直接 pc=REG(1)）
                        auto ptr = (uint64_t *)(vm_mem + patch_addr);
                        *ptr += mod.code_base;
                    } else if (reloc.size == 4) {
                        // rel32 跳转：链接器已填相对偏移，不动
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
                case RELOC_RODATA_REF: {
                    if (reloc.size == 8) {
                        // 转换为绝对地址
                        auto ptr = (uint64_t *)(vm_mem + patch_addr);
                        *ptr += mod.rodata_base;
                    } else if (reloc.size == 4) {
                        // 相对偏移，不动
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
                case RELOC_RWDATA_REF: {
                    if (reloc.size == 8) {
                        // 转换为绝对地址
                        auto ptr = (uint64_t *)(vm_mem + patch_addr);
                        *ptr += mod.rwdata_base;
                    } else if (reloc.size == 4) {
                        // 相对偏移，不动
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
                case RELOC_ABS64: {
                    // 贴近真机 .reloc：VTable 槽。offset 相对 rodata 段，
                    // 槽值（模块内 code 偏移）加上本模块 code_base 变成纯绝对偏移，
                    // CALL_INDIRECT 直接跳（pc 全局化，无模块概念）。
                    if (reloc.size == 8) {
                        auto ptr = (uint64_t *)(vm_mem + mod.rodata_base + reloc.offset);
                        *ptr += mod.code_base;
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
                case RELOC_CALL_NATIVE: {
                    if (reloc.size == 8) {
                        auto ptr = (uint64_t *)(vm_mem + patch_addr);
                        // 先提取原始字节码id
                        uint64_t native_func_id = *ptr;
                        if (getenv("HMVM_PAGEDEBUG") != nullptr) {
                            System::err.println(String("[RELOC] native mod=") + mod.name + " off=" + reloc.offset +
                                                " id=" + toHexString(native_func_id));
                        }
                        // 查找原生函数地址
                        auto it = native_funcs.find(native_func_id);
                        if (it == native_funcs.end()) {
                            throw Exception(String("Native function not found: ") + toHexString(native_func_id));
                        }
                        // 补丁到地址
                        *ptr = (uint64_t)it->second;
                    } else {
                        throw Exception("Unexpected relocation size");
                    }
                    break;
                }
            }
            continue;
        }

        uint32_t import_idx = reloc.importEntryIndex - 1;
        if (import_idx >= mod.imports.size()) continue;

        const ImportEntry &imp = mod.imports[import_idx];
        if (!imp.resolved) continue;

        switch (reloc.type) {
            case RELOC_CALL_MODULE: {
                u_sp<VMModule> target_mod = getModuleById(imp.resolved_module_id);
                if (!target_mod) {
                    throw Exception("Module not found");
                }
                // 贴近真机 7 改动：CALL_ABSOLUTE_64 = op + u64(绝对 pc)，无模块切换。
                // 调用地址 = 目标模块 code_base + 导出函数偏移（纯绝对偏移）
                *(uint64_t *)(vm_mem + patch_addr) = target_mod->code_base + imp.resolved_addr;
                break;
            }
            case RELOC_IMPORT_CONSTANT: {
                u_sp<VMModule> target_mod = getModuleById(imp.resolved_module_id);
                if (!target_mod) {
                    throw Exception("Module not found");
                }
                // 转换到本模块相对偏移（超过本模块rodata区域）
                uint64_t const_abs = target_mod->rodata_base + imp.resolved_addr;
                if (reloc.size == 8) {
                    *(uint64_t *)(vm_mem + patch_addr) = const_abs;
                } else {
                    throw Exception("Unexpected relocation size");
                }
                break;
            }
            default:
                break;
        }
    }
}

void HotPotVM::runModuleLoad(VMModule &mod, const VMExecThreadParam &tenv) {
    // 执行模块的静态初始化函数
    if (mod.entry_point >= 0 && mod.entry_point < mod.code.length) {
        System::out.println(String("[VM] Running module load: ") + mod.name);
        // 方案 A（pc 全局化）：entry_point 是模块内偏移，execCode(VMModule&, offset)
        // 内部会加 code_base（对齐 Java VMInterp.run(entry) = codeBase + entry）。
        // 勿在此再加 code_base，否则 execCode 双重加，入口越界（曾致 Invalid pc）。
        execCodeByModuleExport(ModuleExport{&mod, mod.entry_point}, tenv);
    } else {
        // System::out.println(String("Module don't have load, skip: ") + mod.name);
    }
    protectModuleRodata(mod, true);
}

void HotPotVM::runModuleUnload(VMModule &mod, const VMExecThreadParam &tenv) {
    protectModuleRodata(mod, false);
    if (mod.unload_entry_point >= 0 && mod.unload_entry_point < mod.code.length) {
        System::out.println(String("[VM] Running module unload: ") + mod.name);
        execCodeByModuleExport(ModuleExport{&mod, mod.unload_entry_point}, tenv);
    } else {
        // System::out.println(String("Module don't have unload, skip: ") + mod.name);
    }
    if (mod.module_alloc_base != 0) {
        freeHeapMemory(mod.module_alloc_base);
    }
    mod.module_alloc_base = 0;
    mod.module_in_mem_size = 0;
    mod.module_base = 0;
    mod.rodata_base = 0;
    mod.rwdata_base = 0;
    mod.zidata_base = 0;
    mod.code_base = 0;
    mod.runtime_id = 0;
    mod.is_loaded = false;
}
VMRAIIHeapMemory HotPotVM::allocateRAIIHeapMemory(uint64_t size) {
    uint64_t offset = allocateHeapMemory(size);
    return VMRAIIHeapMemory(this, memory.data(), offset, size);
}
VMRAIIHeapMemory::VMRAIIHeapMemory(HotPotVM *vm, uint8_t *arr, uint64_t offset, u_index length) : yzrilyzr_array::UByteArray(arr + offset, length, false), vm(vm), offset(offset) {}
VMRAIIHeapMemory::~VMRAIIHeapMemory() {
    if (offset != 0xffffffffffffffffULL) {
        vm->freeHeapMemory(offset);
        offset = 0xffffffffffffffffULL;
    }
}
VMRAIIHeapMemory ::VMRAIIHeapMemory(VMRAIIHeapMemory &&other) noexcept : UByteArray(std::move(other)), vm(other.vm), offset(other.offset) {
    other.offset = 0xffffffffffffffffULL;
    other.vm = nullptr;
}

VMRAIIHeapMemory &VMRAIIHeapMemory ::operator=(VMRAIIHeapMemory &&other) noexcept {
    if (this != &other) {
        if (offset != 0xffffffffffffffffULL && vm) {
            vm->freeHeapMemory(offset);
        }
        UByteArray::operator=(std::move(other));
        vm = other.vm;
        offset = other.offset;
        other.offset = 0xffffffffffffffffULL;
        other.vm = nullptr;
    }
    return *this;
}
void *HotPotVM::getOrCompileJit(VMModule *mod, uint64_t entry) {
    // JIT 运行时状态全部组合封装在 jit（JITManager）中，这里只做委托。
    if (!jit) return nullptr;
    return jit->getOrCompile(mod, entry);
}
void *HotPotVM::getOrCompileJitByAddress(uint64_t entry) {
    // 方案 A（pc 全局化）：按绝对偏移反查模块（模块是加载时概念，仅 JIT 触发时查一次）。
    if (!jit) return nullptr;
    u_sp<VMModule> m = findModuleByAddress(entry);
    if (!m) return nullptr;
    return jit->getOrCompile(m.get(), entry - m->code_base);
}
bool HotPotVM::isNonJitJit(VMModule *mod, uint64_t entry) {
    if (!jit) return false;
    return jit->isNonJit(mod, entry);
}
