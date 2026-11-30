#pragma once
#include <vector>

#include "array/Array.hpp"
#include "lang/String.h"
#include "allocator/IAllocator.h"

namespace yzrilyzr_hotpotvm {
struct VMOptions {
    uint64_t minMemory;  // 最小内存分配
    uint64_t maxMemory;  // 最大内存分配
    std::vector<yzrilyzr_lang::String> modulePath;
    yzrilyzr_array::UByteArray memoryPool;
    bool enableJit = false;  // 是否启用函数级 JIT（默认关闭）
};
}  // namespace yzrilyzr_hotpotvm