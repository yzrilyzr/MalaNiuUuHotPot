#pragma once
#include <cstdint>

namespace yzrilyzr_hotpotvm {

// Language-independent trap/control-register model.
// The VM only saves/restores execution state; cleanup/ARC/unwind policy is
// implemented by the language runtime on top of these primitives.
enum VMControlRegister : uint16_t {
    TRAP_CAUSE = 0,
    TRAP_VALUE = 1,
    TRAP_PROGRAM_COUNTER = 2,
    TRAP_VECTOR_ADDRESS = 3,
    TRAP_STATUS = 4,
    LANGUAGE_SCRATCH = 5,
    TRAP_FRAME_ADDRESS = 6,
    TRAP_DEPTH = 7,
    FATAL_TRAP_VECTOR_ADDRESS = 8,
    VM_CONTROL_REGISTER_COUNT = 16
};

enum VMTrapStatusBit : uint64_t {
    TRAP_STATUS_TRAPS_ENABLED = 1ULL << 0,
    TRAP_STATUS_PREVIOUS_TRAPS_ENABLED = 1ULL << 1,
    TRAP_STATUS_IN_TRAP_HANDLER = 1ULL << 3,
    TRAP_STATUS_IN_UNWIND = 1ULL << 4,
    TRAP_STATUS_FATAL = 1ULL << 5
};

enum VMTrapCause : uint32_t {
    TRAP_CAUSE_NONE = 0,
    TRAP_CAUSE_MEMORY_ACCESS_VIOLATION = 1,
    TRAP_CAUSE_INTEGER_DIVIDE_BY_ZERO = 2,
    TRAP_CAUSE_ILLEGAL_INSTRUCTION = 3,
    TRAP_CAUSE_STACK_OVERFLOW = 4,
    TRAP_CAUSE_SOFTWARE_EXCEPTION = 16,
    TRAP_CAUSE_SOFTWARE_RERAISE = 17,
    TRAP_CAUSE_FATAL_NESTED_TRAP = 18
};

struct VMTrapFrame {
    uint64_t program_counter;
    uint64_t stack_pointer;
    uint64_t frame_pointer;
    uint64_t status;
    uint64_t cause;
    uint64_t value;
    uint64_t registers[28];
};

// Reserved per-thread TLS area for the hardware trap frame.
constexpr uint64_t VM_TRAP_FRAME_TLS_OFFSET = 2048;

}  // namespace yzrilyzr_hotpotvm
