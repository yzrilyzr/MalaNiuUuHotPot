// JITManager.cpp —— JIT 运行时管理器（平台无关：缓存、互斥、编译触发）。
#include "JITCompiler.h"
#include "HotPotVM.h"
#include "VMModule.h"

using namespace yzrilyzr_hotpotvm;

JITManager::JITManager(HotPotVM *vm) : vm(vm), compiler(new JITCompiler(vm)) {}
JITManager::~JITManager() { delete compiler; }

void *JITManager::getEntry(VMModule *mod, uint64_t entry_pc) {
    if (!mod) return nullptr;
    uint64_t abs = mod->code_base + entry_pc;
    std::lock_guard<std::mutex> lock(jit_mutex);
    auto it = jit_cache.find(abs);
    return it != jit_cache.end() ? it->second : nullptr;
}

void JITManager::compile(VMModule *mod, uint64_t entry_pc) {
    if (!compiler || !mod) return;
    uint64_t abs = mod->code_base + entry_pc;
    // Serialize the shared emitter while allowing synchronous recursive compilation.
    std::lock_guard<std::recursive_mutex> compile_lock(compiling_mutex);
    if (emission_disabled || compiling_set.find(abs) != compiling_set.end()) return;
    if (pending_entries.find(abs) != pending_entries.end()) return;
    bool outermost = compiling_set.empty();
    compiling_set.insert(abs);
    struct Cleanup {
        std::unordered_set<uint64_t> &s;
        uint64_t a;
        Cleanup(std::unordered_set<uint64_t> &s, uint64_t a) : s(s), a(a) {}
        ~Cleanup() { s.erase(a); }
    } cleanup(compiling_set, abs);
    {
        std::lock_guard<std::mutex> lock(jit_mutex);
        if (jit_cache.find(abs) != jit_cache.end()) return;
        if (non_jit_set.find(abs) != non_jit_set.end()) return;
    }
    void *code = nullptr;
    try {
        code = compiler->compileFunction(mod, entry_pc);
    } catch (const std::exception &error) {
        // Do not reuse an emitter with unfinished labels, or release published code.
        fprintf(stderr, "JIT emission failed: %s\n", error.what());
        if (!outermost) throw;
        emission_disabled = true;
    }
    if (code) pending_entries[abs] = code;
    else {
        std::lock_guard<std::mutex> lock(jit_mutex);
        non_jit_set.insert(abs);
    }
    if (outermost) {
        // All recursive call patches are complete before another thread can execute code.
        std::lock_guard<std::mutex> lock(jit_mutex);
        jit_cache.insert(pending_entries.begin(), pending_entries.end());
        pending_entries.clear();
    }
}

void *JITManager::getOrCompile(VMModule *mod, uint64_t entry_pc) {
    if (!mod || isNonJit(mod, entry_pc)) return nullptr;
    void *e = getEntry(mod, entry_pc);
    if (e) return e;
    compile(mod, entry_pc);
    return getEntry(mod, entry_pc);
}

bool JITManager::isNonJit(VMModule *mod, uint64_t entry_pc) {
    if (!mod) return false;
    uint64_t abs = mod->code_base + entry_pc;
    std::lock_guard<std::mutex> lock(jit_mutex);
    return non_jit_set.find(abs) != non_jit_set.end();
}

void JITManager::invalidateModule(VMModule *mod) {
    if (!mod) return;
    std::lock_guard<std::mutex> lock(jit_mutex);
    uint64_t lo = mod->code_base;
    uint64_t hi = mod->code_base + mod->code.length;
    for (auto it = jit_cache.begin(); it != jit_cache.end();) {
        if (it->first >= lo && it->first < hi) it = jit_cache.erase(it);
        else ++it;
    }
    for (auto it = non_jit_set.begin(); it != non_jit_set.end();) {
        if (*it >= lo && *it < hi) it = non_jit_set.erase(it);
        else ++it;
    }
}
