#include "yzrutil.h"
#ifdef U_DEBUG
#define VM_CHECK
#endif
#define VM_CHECK
// ========== 边界检查宏（根据 VM_CHECK 条件编译） ==========
#ifdef VM_CHECK

#define PRINT_TRAP_INFO std::cout << "[VMDebug] [Fault Trap] code=" << std::hex << fault.osCode << ", kind=" << (uint32_t)fault.kind << std::endl;

#define EXEC_INFO                                                                                                                                                                                     \
    do {                                                                                                                                                                                              \
        hasExecProblem = true;                                                                                                                                                                        \
        std::cout << "============ ExecInfoStart ============" << std::endl;                                                                                                                                         \
        std::cout << "ExecInfo: pc=0x" << pc;                                                                                                                                                         \
        std::cout << ", op=0x" << op;                                                                                                                                                                 \
        std::cout << ", sp=0x" << sp;                                                                                                                                                                 \
        std::cout << ", fp=0x" << fp;                                                                                                                                                                 \
        std::cout << std::dec << std::endl;                                                                                                                                                           \
        std::cout << std::endl << "Modules MemMap: " << std::endl;                                                                                                                                    \
        for (auto &mP : vmInstance->modules) {                                                                                                                                                        \
            auto &m1 = *mP.second;                                                                                                                                                                    \
            std::cout << "  " << m1.name << std::hex << " cb=[0x" << m1.code_base << " - 0x" << m1.code_base + m1.code.length << "]" << std::dec << std::endl;                                        \
        }                                                                                                                                                                                             \
        std::cout << std::endl << "Registers: " << std::endl;                                                                                                                                         \
        for (int i = 0; i < HOTPOTVM_REGISTER_COUNT; i++) {                                                                                                                                           \
            fprintf(stdout, "r%-2d: 0x%016llx  ", i, (uint64_t)registers[i]);                                                                                                                         \
            if ((i + 1) % 4 == 0 && i != 0) std::cout << std::endl;                                                                                                                                   \
        }                                                                                                                                                                                             \
        std::cout << std::endl;                                                                                                                                                                       \
        {                                                                                                                                                                                             \
            uint64_t _fp = (uint64_t)(fp);                                                                                                                                                            \
            int _depth = 0;                                                                                                                                                                           \
            fprintf(stdout, "StackFrame:\n");                                                                                                                                                         \
            for (; _depth < 1000 && _fp != 0; ++_depth) {                                                                                                                                             \
                if (_fp >= stack_size || _fp + 16 > stack_size || ((stack_size - 1 - _fp) & 7) != 0) {                                                                                                \
                    fprintf(stdout, "  [%d] invalid fp=0x%016llx (stack_size=0x%llx)\n", _depth, (unsigned long long)_fp, (unsigned long long)stack_size);                                            \
                    break;                                                                                                                                                                            \
                }                                                                                                                                                                                     \
                uint64_t _ret = *(const uint64_t *)(stack_base + _fp + 8);                                                                                                                            \
                uint64_t _next = *(const uint64_t *)(stack_base + _fp);                                                                                                                               \
                uint64_t _pc = (_depth == 0) ? (uint64_t)(pc) : _ret;                                                                                                                                 \
                const char *_modName = "?";                                                                                                                                                           \
                const char *_symName = "[unknown]";                                                                                                                                                   \
                for (auto &mP : vmInstance->modules) {                                                                                                                                                \
                    auto &m1 = *mP.second;                                                                                                                                                            \
                    if (_pc >= m1.code_base && _pc < m1.code_base + m1.code.length) {                                                                                                                 \
                        _modName = m1.name.c_str();                                                                                                                                                   \
                        bool _haveBest = false;                                                                                                                                                       \
                        uint64_t _best = 0, _nextFunc = m1.code_base + m1.code.length;                                                                                                                \
                        for (auto &e : m1.exports) {                                                                                                                                                  \
                            if (e.kind != 1) continue;                                                                                                                                                \
                            uint64_t _ea = m1.code_base + (uint64_t)e.address;                                                                                                                        \
                            if (_ea <= _pc && (!_haveBest || _ea >= _best)) {                                                                                                                         \
                                _haveBest = true;                                                                                                                                                     \
                                _best = _ea;                                                                                                                                                          \
                                _symName = e.name.c_str();                                                                                                                                            \
                            } else if (_ea > _pc && _ea < _nextFunc) {                                                                                                                                \
                                _nextFunc = _ea;                                                                                                                                                      \
                            }                                                                                                                                                                         \
                        }                                                                                                                                                                             \
                        if (!_haveBest || _pc >= _nextFunc) _symName = "[unknown]";                                                                                                                   \
                        break;                                                                                                                                                                        \
                    }                                                                                                                                                                                 \
                }                                                                                                                                                                                     \
                fprintf(stdout, "  [%d] fp=0x%016llx pc=0x%016llx ret=0x%016llx module=%s symbol=%s\n", _depth, (unsigned long long)_fp, (unsigned long long)_pc, (unsigned long long)_ret, _modName, \
                        _symName);                                                                                                                                                                    \
                if (_next == 0) break;                                                                                                                                                                \
                if (_next <= _fp || _next >= stack_size || _next + 16 > stack_size || ((stack_size - 1 - _next) & 7) != 0) {                                                                          \
                    fprintf(stdout, "  [%d] invalid parent fp=0x%016llx\n", _depth, (unsigned long long)_next);                                                                                       \
                    break;                                                                                                                                                                            \
                }                                                                                                                                                                                     \
                _fp = _next;                                                                                                                                                                          \
            }                                                                                                                                                                                         \
            if (_depth >= 1000) fprintf(stdout, "  stack frame depth reached 1000 (truncated)\n");                                                                                                    \
        }                                                                                                                                                                                             \
        {                                                                                                                                                                                             \
            const char *_labels[3] = {"sp", "fp", "pc"};                                                                                                                                              \
            const uint8_t *_bases[3] = {stack_base, stack_base, vm_mem_base};                                                                                                                         \
            uint64_t _centers[3] = {(uint64_t)(sp), (uint64_t)(fp), (uint64_t)(pc)};                                                                                                                  \
            uint64_t _limits[3] = {(uint64_t)(stack_size), (uint64_t)(stack_size), (uint64_t)(vm_mem_size)};                                                                                          \
            for (int _t = 0; _t < 3; ++_t) {                                                                                                                                                          \
                if (_bases[_t] == nullptr || _centers[_t] >= _limits[_t]) continue;                                                                                                                   \
                uint64_t _start = _centers[_t] > 32 ? _centers[_t] - 32 : 0;                                                                                                                          \
                uint64_t _end = _start + 64 < _limits[_t] ? _start + 64 : _limits[_t];                                                                                                                \
                fprintf(stdout, "Memory near %s (0x%llx):\n", _labels[_t], (unsigned long long)_centers[_t]);                                                                                         \
                for (uint64_t _a = _start; _a < _end; _a += 16) {                                                                                                                                     \
                    fprintf(stdout, "  0x%06llx:", (unsigned long long)_a);                                                                                                                           \
                    for (int _i = 0; _i < 16; ++_i) {                                                                                                                                                 \
                        if (_a + (uint64_t)_i < _end)                                                                                                                                                 \
                            fprintf(stdout, " %02x", _bases[_t][_a + (uint64_t)_i]);                                                                                                                  \
                        else                                                                                                                                                                          \
                            fprintf(stdout, "   ");                                                                                                                                                   \
                    }                                                                                                                                                                                 \
                    fprintf(stdout, " |");                                                                                                                                                            \
                    for (int _i = 0; _i < 16; ++_i) {                                                                                                                                                 \
                        uint8_t _c = (_a + (uint64_t)_i < _end) ? _bases[_t][_a + (uint64_t)_i] : (uint8_t)' ';                                                                                       \
                        fputc(_c >= 0x20 && _c < 0x7f ? (int)_c : '.', stdout);                                                                                                                       \
                    }                                                                                                                                                                                 \
                    fprintf(stdout, "|\n");                                                                                                                                                           \
                }                                                                                                                                                                                     \
            }                                                                                                                                                                                         \
        }                                                                                                                                                                                             \
        std::cout << std::endl << "============ ExecInfoEnd ============" << std::endl << std::endl;                                                                                                               \
    } while (0);

// 检查栈溢出（bytes 是需要额外占用的字节数）
#define STACK_OVERFLOW_CHECK(bytes)                               \
    do {                                                          \
        if (sp < (uint64_t)(bytes)) {                             \
            std::cout << "[VMDebug] Stack overflow" << std::endl; \
            EXEC_INFO                                             \
        }                                                         \
    } while (0)

// 检查栈下溢（确保有数据可弹出）
#define STACK_UNDERFLOW_CHECK()                                    \
    do {                                                           \
        if (sp >= stack_size) {                                    \
            std::cout << "[VMDebug] Stack underflow" << std::endl; \
            EXEC_INFO                                              \
        }                                                          \
    } while (0)

#define HOST_MEMORY_CHECK(ptr, shouldInHost)                                                                              \
    do {                                                                                                                  \
        uint64_t memBaseLong = (uint64_t)vm_mem_base;                                                                     \
        uint64_t ptrLong = (uint64_t)ptr;                                                                                 \
        if (shouldInHost && ((ptrLong > memBaseLong && ptrLong < memBaseLong + vm_mem_size) || (ptrLong < stack_size))) { \
            std::cout << "[VMDebug] Invalid memory access in host" << std::endl;                                          \
        } else if (!shouldInHost && (ptrLong < memBaseLong || ptrLong > memBaseLong + vm_mem_size)) {                     \
            std::cout << "[VMDebug] Invalid memory access in vm" << std::endl;                                            \
        }                                                                                                                 \
        EXEC_INFO                                                                                                         \
    } while (0)

#define MEMORY_CHECK(offset, size)                                                                                                     \
    do {                                                                                                                               \
        uint64_t _o = (uint64_t)(offset);                                                                                              \
        uint64_t _s = (uint64_t)(size);                                                                                                \
        if (_o < 4096 || _o + _s < _o || _o + _s > vm_mem_size) {                                                                      \
            std::cout << "[VMDebug] Invalid memory access: offset=0x" << std::hex << _o << ", size=0x" << _s << std::dec << std::endl; \
            EXEC_INFO                                                                                                                  \
        }                                                                                                                              \
    } while (0)

// 检查栈内存访问边界（addr 是访问起始地址，size 是访问大小）
#define STACK_MEMORY_CHECK(addr, size)                                                    \
    do {                                                                                  \
        uint64_t _a = (uint64_t)(addr);                                                   \
        uint64_t _s = (uint64_t)(size);                                                   \
        if (_a > stack_size || _s > stack_size || _a + _s < _a || _a + _s > stack_size) { \
            std::cout << "[VMDebug] Invalid stack address" << std::endl;                  \
            EXEC_INFO                                                                     \
        }                                                                                 \
    } while (0)

// 检查 PC 越界（方案 A：pc 是 vm_mem 内绝对偏移，可落在任何模块 code 区间——
// 用 findModuleByAddress 反查，不依赖"当前模块"概念；仅 Debug 用）
// vmInstance->findModuleByAddress(pc) == nullptr
#define PC_CHECK()                                            \
    do {                                                      \
        if (false) {                                          \
            std::cout << "[VMDebug] Invalid pc" << std::endl; \
            EXEC_INFO                                         \
        }                                                     \
    } while (0)

#define UNKNOWN_INST_CHECK() std::cout << "[VMDebug] Unknown instruction: " << op << " @pc=" << (pc - 1) << std::endl;

#else

// 发布模式：所有检查为空操作
#define HOST_MEMORY_CHECK(ptrLong, shouldInHost)
#define STACK_OVERFLOW_CHECK(bytes)
#define STACK_UNDERFLOW_CHECK()
#define MEMORY_CHECK(addr, size)
#define STACK_MEMORY_CHECK(addr, size)
#define PC_CHECK()
#define ACCESS_VIOLATION_CHECK(val)
#define UNKNOWN_INST_CHECK()
#define EXEC_INFO
#define PRINT_TRAP_INFO
#endif
