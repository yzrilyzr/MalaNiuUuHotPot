#pragma once
#include <atomic>
#include <optional>
#include <vector>

#include "array/Array.hpp"
#include "hpvm.h"
#include "io/InputStream.h"
#include "lang/String.h"
#include "protection/IPageProtector.h"

namespace yzrilyzr_hotpotvm {
// 重定位类型常量
static constexpr uint8_t RELOC_NONE = 0;
static constexpr uint8_t RELOC_RODATA_REF = 1;       // rodata 引用
static constexpr uint8_t RELOC_RWDATA_REF = 2;       // rwdata 引用
static constexpr uint8_t RELOC_CODE_REF = 3;         // 代码引用（函数调用）
static constexpr uint8_t RELOC_LABEL = 0xFF;         // 本地标签（handler/trap_entry 的 LOAD_IMM imm，size=8，加载期 += code_base；文件里存 0xFF）
static constexpr uint8_t RELOC_CALL_MODULE = 5;      // 跨模块函数调用
static constexpr uint8_t RELOC_IMPORT_CONSTANT = 6;  // 导入的常量
static constexpr uint8_t RELOC_CALL_NATIVE = 7;      // 调用native
static constexpr uint8_t RELOC_ABS64 = 9;            // VTable 槽（rodata 段内偏移，8 字节）：
// 加载期 patch_addr = rodata_base + offset，*ptr += 本模块 code_base。
// pc 全局化后 CALL_INDIRECT 直接跳绝对偏移，跨模块分派不需要切模块。
// 重定位表（针对动态链接模式）
struct RelocationEntry {
    uint32_t offset;            // 需要修补的指令位置（相对于 code 段）
    uint32_t importEntryIndex;  // 引用的是导入表中的哪个符号（index+1）
    uint8_t type;               // 重定位类型（如绝对地址、相对偏移）
    uint8_t size;               // 重定位修改的字节数
};
// 符号表（导出给其他模块使用的符号）
struct ExportEntry {
    yzrilyzr_lang::String name;  // 符号名
    uint32_t address;            // 符号在模块内的地址（code 或 rw 中的偏移）
    uint8_t kind;                // 类型：函数、全局变量、类虚表等
};
// 导入表（本模块需要从其他模块获得的符号）
struct ImportEntry {
    yzrilyzr_lang::String name;         // 符号名（如 "Math.sin"）
    yzrilyzr_lang::String module_name;  // 来源模块名（可选）
    uint32_t resolved_addr;             // 加载后填充的实际地址（模块内偏移）
    uint32_t resolved_module_id;        // 目标模块的运行时 ID
    bool resolved;                      // 是否已解析
};
/** 页内需要字节序转换的操作数位置（相对整段偏移）。 */
struct OperandFix {
    u_index offset = 0;
    u_index size = 0;
};

/** 按需解密的页记录；code/rodata 每页一份。 */
ECLASS(ModulePage, public yzrilyzr_lang::Object) {
   public:
    int kind = 0;  // 0=code, 1=rodata
    u_index index = 0;
    u_index plainLen = 0;
    u_index vmOffset = 0;
    yzrilyzr_array::ByteArray cipher;  // ciphertext || GCM tag
    yzrilyzr_array::ByteArray iv;  // 12 bytes
    yzrilyzr_array::ByteArray aad;  // 加载时算好，解密路径零分配
    bool decrypted = false;
    // 最近一次解密的 steady clock 毫秒；冷页回收按此做 LRU。
    uint64_t lastAccessTick = 0;
    // 该页起始处需要字节序转换的操作数（加载时扫描一次，避免每次缺页重扫整段）。
    std::vector<OperandFix> fixes;
    // 0=密文 1=解密中 2=明文 3=回收中。每页独立状态，不再用全局锁阻塞所有线程。
    std::atomic<int> demandState{0};
};

struct GlobalDataEntry {
    static constexpr uint8_t TYPE_INT = 0;
    static constexpr uint8_t TYPE_FLOAT = 1;
    static constexpr uint8_t TYPE_STRING = 2;
    static constexpr uint8_t TYPE_ADDR = 4;

    uint8_t type;
    uint32_t offset;  // 在 rodata 中的偏移
    uint32_t length;  // 字符串的字符长度
};

EBCLASS(VMModule) {
   public:
    yzrilyzr_lang::String name;
    uint32_t version;
    uint32_t flags;
    uint32_t entry_point;
    uint32_t unload_entry_point;
    uint32_t trap_entry;
    yzrilyzr_array::UByteArray code;
    yzrilyzr_array::UByteArray rodata;
    yzrilyzr_array::UByteArray rwdata;
    /** 每页独立加密的元数据；普通整包流兼容模式下为空。 */
    std::vector<u_sp<ModulePage>> pages;
    /** 页解密所需的 AAD 与 dataKey（受保护缓冲）。 */
    yzrilyzr_array::ByteArray cryptoHeaderAad;
    u_sp<SecureBuffer> dataKey;
    std::atomic<bool> demandConversionMapBuilt{false};
    uint64_t zidata_size;
    uint32_t export_count;
    uint32_t import_count;
    uint32_t reloc_count;

    std::vector<ImportEntry> imports;
    std::vector<ExportEntry> exports;
    std::vector<RelocationEntry> relocations;
    std::vector<GlobalDataEntry> rodata_entries;  // 映射表
    std::vector<GlobalDataEntry> rwdata_entries;  // rwdata 映射表

    // 辅助运行时数据
    bool is_loaded;  // 是否已加载并链接
    bool rodataPageProtected;

    // 运行时内存地址（加载后由 VM 分配）
    uint64_t module_alloc_base = 0;  // 原始堆分配偏移（module_base 页对齐前，用于 free）
    uint64_t module_base;         // 模块整体分配的内存基址（页对齐）
    uint64_t module_in_mem_size;  // 模块整体分配的内存大小
    uint64_t code_base;           // 代码段在 VM 内存中的偏移
    uint64_t rodata_base;         // rodata 段在 VM 内存中的偏移
    uint64_t rwdata_base;             // rw 段在 VM 内存中的偏移
    uint64_t zidata_base;             // zi 段在 VM 内存中的偏移

    uint32_t runtime_id;  // VM 运行时分配的 ID（0 = 未分配）

    // 符号查找缓存
    std::unordered_map<yzrilyzr_lang::String, uint32_t> export_map;

   public:
    // 1. 读取模块到对象（不执行链接），位于VMModuleUnserialize.cpp
    // codeBytes/rodataBytes 非空时来自每页独立解密；为空时走旧的整包流布局
    static u_sp<VMModule> readModule(yzrilyzr_io::InputStream & data,
                                     const yzrilyzr_array::ByteArray* codeBytes=nullptr,
                                     const yzrilyzr_array::ByteArray* rodataBytes=nullptr);

    // 2. 链接模块：解析导入符号，应用重定位
    // bool link(ModuleRegistry * registry);

    // 3. 获取导出符号的地址（链接后使用）
    std::optional<uint32_t> getExportAddress(const yzrilyzr_lang::String& name) const;

    // 5. 卸载模块（释放资源，但若用了内存池可能只是标记）
    void unload();

    // 6. 获取模块内的某个段指针（用于调试）
    // const uint8_t * getSection(SectionType type) const;

    // 辅助方法（内部使用）
    bool parseSections(yzrilyzr_io::InputStream & data);
    bool parseSymbolTables(yzrilyzr_io::InputStream & data);
    void buildExportMap();

    void convertToNativeByteOrder();
    void convertBytecodeImmediate(yzrilyzr_array::UByteArray & code);
    void convertRodataToNative(yzrilyzr_array::UByteArray & code);
    void convertRwdataToNative(yzrilyzr_array::UByteArray & code);

    static yzrilyzr_lang::String readStringFromPool(const yzrilyzr_array::ByteArray& pool, uint32_t offset);
};
}  // namespace yzrilyzr_hotpotvm
