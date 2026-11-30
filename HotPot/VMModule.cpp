// VMModule.cpp
#include "VMModule.h"

#include "HotPotVM.h"
#include "array/Arrays.h"
#include "io/ByteConvert.h"
#include "lang/System.h"
#include "vmcustom/vm_instructions.h"

using namespace yzrilyzr_io;
using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;
using namespace yzrilyzr_hotpotvm;
void VMModule::buildExportMap() {
    export_map.clear();
    for (const auto &entry : exports) {
        // System::out.println(String("Module '") + name + "' Exports '" + entry.name + "', kind "+ entry.kind+", address "+entry.address);
        export_map[entry.name] = entry.address;
    }
}

std::optional<uint32_t> VMModule::getExportAddress(const String &name) const {
    auto it = export_map.find(name);
    if (it != export_map.end()) {
        return it->second;
    }
    return std::nullopt;
}
String VMModule::readStringFromPool(const ByteArray &pool, uint32_t offset) {
    if (offset + 3 > pool.length) return nullptr;
    uint16_t len = ByteConvert::getUnsignedShort(pool, offset, true);
    if (offset + 3 + len > pool.length) return nullptr;
    ByteArray arr(len);
    int32_t key = pool[offset + 2] & 0xFF;
    int32_t prev = key;
    for (int32_t i = 0; i < len; i++) {
        int32_t c = pool[offset + 3 + i] & 0xFF;
        int32_t k = (key * 31 + i * 0x3B + 0x7F + prev) & 0xFF;
        arr[i] = (uint8_t)(c ^ k);
        prev = c;
    }
    return String(arr, UTF8);
}

void VMModule::unload() {
    is_loaded = false;
    // 注意：模块内存由 VM 管理，这里只清理元数据
    exports.clear();
    imports.clear();
    relocations.clear();
    export_map.clear();
}

void VMModule::convertToNativeByteOrder() {
    // 模块按大端存储，检查平台字节序
    uint32_t x = 0x01020304;
    uint8_t bytes[4];
    std::memcpy(bytes, &x, 4);
    if (bytes[0] == 0x01) {
        return;
    }
    // 1. 转换代码段中的立即数
    if (code.length > 0 && code != nullptr) {
        convertBytecodeImmediate(code);
    }
    // 2. 转换 rodata 段中的常量数据
    if (rodata.length > 0 && rodata != nullptr) {
        convertRodataToNative(rodata);
    }
    // 3. 转换 rwdata 段中的常量数据
    if (rwdata.length > 0 && rwdata != nullptr) {
        convertRwdataToNative(rwdata);
    }
}
void VMModule::convertBytecodeImmediate(UByteArray &code) {
    uint32_t pos = 0;

    while (pos < code.length) {
        uint8_t op = code[pos];
        pos++;

        // 常量格式表：直接取操作数数量/宽度/字节序转换位，零堆分配。
        const OpFormat& fmt = InstructionFormat::get(op);
        for (uint8_t i = 0; i < fmt.count; i++) {
            uint8_t opSize = fmt.sizes[i];
            if ((fmt.swapMask & (1u << i)) && pos + opSize <= code.length) {
                if (opSize == 2) {
                    uint16_t val = ((uint16_t)code[pos] << 8) | code[pos + 1];
                    code[pos] = val & 0xFF;
                    code[pos + 1] = (val >> 8) & 0xFF;
                } else if (opSize == 4) {
                    uint32_t val = ((uint32_t)code[pos] << 24) | ((uint32_t)code[pos + 1] << 16) |
                                   ((uint32_t)code[pos + 2] << 8) | (uint32_t)code[pos + 3];
                    std::memcpy(code.data() + pos, &val, 4);
                } else if (opSize == 8) {
                    uint64_t val = ((uint64_t)code[pos] << 56) | ((uint64_t)code[pos + 1] << 48) |
                                   ((uint64_t)code[pos + 2] << 40) | ((uint64_t)code[pos + 3] << 32) |
                                   ((uint64_t)code[pos + 4] << 24) | ((uint64_t)code[pos + 5] << 16) |
                                   ((uint64_t)code[pos + 6] << 8) | (uint64_t)code[pos + 7];
                    std::memcpy(code.data() + pos, &val, 8);
                }
            }
            pos += opSize;
        }
    }
}

void VMModule::convertRodataToNative(UByteArray &code) {
    auto castCode = Arrays::cast<int8_t>(code);
    // 使用映射表转换每个数字常量
    for (const auto &entry : rodata_entries) {
        switch (entry.type) {
            case GlobalDataEntry::TYPE_INT:    // TYPE_INT
            case GlobalDataEntry::TYPE_FLOAT:  // TYPE_FLOAT
                // 8 字节大端转小端
                if (entry.offset + 8 <= code.length) {
                    uint64_t be_val = ByteConvert::getUnsignedLong(castCode, entry.offset, true);
                    std::memcpy(code.data() + entry.offset, &be_val, 8);
                }
                break;

            case GlobalDataEntry::TYPE_ADDR:
                if (entry.offset + 8 <= code.length) {
                    uint64_t be_val = ByteConvert::getUnsignedLong(castCode, entry.offset, true);
                    std::memcpy(code.data() + entry.offset, &be_val, 8);
                }
                break;
            default:
                // 未知类型，跳过
                break;
        }
    }
}

void VMModule::convertRwdataToNative(UByteArray &code) {
    auto castCode = Arrays::cast<int8_t>(code);
    // 使用映射表转换每个数字常量
    for (const auto &entry : rwdata_entries) {
        switch (entry.type) {
            case GlobalDataEntry::TYPE_INT:    // TYPE_INT
            case GlobalDataEntry::TYPE_FLOAT:  // TYPE_FLOAT
                // 8 字节大端转小端
                if (entry.offset + 8 <= code.length) {
                    uint64_t be_val = ByteConvert::getUnsignedLong(castCode, entry.offset, true);
                    std::memcpy(code.data() + entry.offset, &be_val, 8);
                }
                break;

            case GlobalDataEntry::TYPE_ADDR:
                if (entry.offset + 8 <= code.length) {
                    uint64_t be_val = ByteConvert::getUnsignedLong(castCode, entry.offset, true);
                    std::memcpy(code.data() + entry.offset, &be_val, 8);
                }
                break;
            default:
                // 未知类型，跳过
                break;
        }
    }
}
// 在 VMModule::readModule 中初始化 runtime_id = 0
