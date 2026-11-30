#pragma once
#include <shared_mutex>
#include <unordered_map>
#include <vector>

#include "hpvm.h"

namespace yzrilyzr_hotpotvm {

enum ResourceType : uint8_t {
    RES_FS = 1,
    RES_FILE = 2,
    RES_DIR = 3,
    RES_SOCKET = 4,
    RES_TIMER = 5,
    RES_THREAD = 6,
    RES_OBJECT = 7,
};

struct ResourceEntry {
    ResourceType type;
    void* ptr;
    uint32_t generation;
    uint32_t owner_fs_id;  // 0 = 顶层资源（fs 本身）
};

EBCLASS(VMHostResource) {
    std::unordered_map<uint32_t, ResourceEntry> table;
    std::unordered_map<void*, uint64_t> hostToGuest;
    uint32_t next_index = 1;
    mutable std::shared_mutex mtx;

   public:
    // ============================================================
    // 注册：宿主 void* → guest handle（幂等）
    // owner_fs_id 默认为 0，调用方需要 fs 生命周期管理时显式传入
    // ptr 为空返回 0（上层当成"注册失败"处理）
    // ============================================================
    uint64_t registerResource(ResourceType type, void* ptr, uint32_t owner_fs_id = 0) {
        if (!ptr) return 0;

        std::lock_guard lock(mtx);

        // 幂等：同一个宿主指针重复注册返回同一个 handle
        auto hit = hostToGuest.find(ptr);
        if (hit != hostToGuest.end()) return hit->second;

        uint32_t index = next_index++;
        uint32_t gen = table.count(index) ? table[index].generation + 1 : 1;
        table[index] = {type, ptr, gen, owner_fs_id};

        uint64_t handle = ((uint64_t)type << 56) | ((uint64_t)gen << 32) | index;
        hostToGuest[ptr] = handle;
        return handle;
    }

    // ============================================================
    // 通过 guest handle 查宿主指针（带类型校验）
    // 失败返回 nullptr
    // ============================================================
    void* findResourceByGuest(uint64_t handle, ResourceType expected_type) const {
        uint8_t type = (handle >> 56) & 0xFF;
        uint32_t gen = (handle >> 32) & 0x00FFFFFF;
        uint32_t index = (uint32_t)handle;

        if (type != expected_type) return nullptr;

        std::shared_lock lock(mtx);
        auto it = table.find(index);
        if (it == table.end() || it->second.generation != gen) return nullptr;
        return it->second.ptr;
    }

    // ============================================================
    // 通过宿主指针查 guest handle
    // 未注册返回 0（_cccccccc_get_fs 依赖此语义判断 fs 是否已注册）
    // ============================================================
    uint64_t findResourceByHost(void* ptr) const {
        if (!ptr) return 0;

        std::shared_lock lock(mtx);
        auto it = hostToGuest.find(ptr);
        return it == hostToGuest.end() ? 0 : it->second;
    }

    // ============================================================
    // 按 (type, ptr) 注销（不是 handle！）
    // 返回真实指针（= 传入的 ptr 本身，供调用方安全 delete）
    // 未注册 / 类型不匹配返回 nullptr
    // ============================================================
    void* unregisterResource(ResourceType type, void* ptr) {
        if (!ptr) return nullptr;

        std::lock_guard lock(mtx);
        auto hit = hostToGuest.find(ptr);
        if (hit == hostToGuest.end()) return nullptr;

        uint64_t handle = hit->second;
        uint8_t t = (handle >> 56) & 0xFF;
        uint32_t gen = (handle >> 32) & 0x00FFFFFF;
        uint32_t idx = (uint32_t)handle;

        if (t != type) return nullptr;  // 类型不匹配：拒绝跨类型删除

        auto it = table.find(idx);
        if (it == table.end() || it->second.generation != gen) return nullptr;

        void* real = it->second.ptr;
        table.erase(it);
        hostToGuest.erase(ptr);
        return real;
    }

    // ============================================================
    // fs 卸载时批量清理（返回被清理的指针列表，调用方负责 delete）
    // ============================================================
    std::vector<void*> cleanupByOwner(uint32_t owner_fs_id) {
        std::lock_guard lock(mtx);
        std::vector<void*> removed;
        for (auto it = table.begin(); it != table.end();) {
            if (it->second.owner_fs_id == owner_fs_id) {
                removed.push_back(it->second.ptr);
                hostToGuest.erase(it->second.ptr);
                it = table.erase(it);
            } else {
                ++it;
            }
        }
        return removed;
    }
};

}  // namespace yzrilyzr_hotpotvm