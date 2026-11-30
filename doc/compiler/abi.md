# HotPotVM ABI 约定

**版本：** 1.0
**适用范围：** `HotPotVM` 字节码虚拟机

---

## 设计原则

HotPotVM 本身**不强制**任何调用约定、数据布局、参数传递方式或异常模型。VM 只提供一组语言中立的执行原语：

- 32 个 64 位通用寄存器，其中 `registers[31]` 是`sp`，`registers[30]`是`fp`；
- 一个向下增长的栈（由 `sp`/`fp` 寻址）；
- 一块线性可寻址的 VM 托管内存（含堆）；
- 模块化的代码空间与跨模块调用机制；
- 指令级原子原语。

本文件描述的是**上层编译器与语言运行时应当遵循的 ABI 约定**，用于保证：

1. 不同编译器生成的模块之间可以互相调用；
2. 字节码与原生扩展（native extension）之间可以互操作；
3. 多线程执行共享同一份 VM 内存时的语义一致性。

> ⚠️ **注意**
> VM 指令的具体数值（`VMI::ADD_INT`、`VMI::CALL_THIS_MODULE` 等）是**随机生成**的，会因版本/构建而异。任何文档、工具、ABI 描述都必须以 **枚举名称**
> 引用指令，禁止硬编码十六进制数值。指令编码以 `VMI` 类与 `InstructionFormat::get` 为准。

## 寄存器

| 名称 | 宽度 | 说明 |
|---|---|---|
| `R0` … `R31` | 64 位 | 通用寄存器，无架构级特殊用途 |

- VM 初始化时把全部寄存器填充为 `0xCDCDCDCDCDCDCDCD`（仅作调试标记；用户代码**不得**依赖该初值）。
- 除原生调用 ABI 明确要求（见 §6）外，寄存器的用途由编译器自行分配。

---

## 栈

栈是一块独立的内存区域，通过 `stack_base` 访问，地址形式为 `stack_base + sp`。

- **增长方向**：高地址 → 低地址（`sp` 减小表示压栈）。
- `sp` 指向当前栈顶（最低已使用地址）。
- `fp` 指向当前帧的**帧基址**，通常等于该帧返回块的最低地址。
- 所有栈访问以 **8 字节** 为最小单位。
- 单次 `PUSH` / 隐式压栈都需要保证 `sp ≥ bytes`；否则触发 `VMCodeExecStackOverFlowException`。

**初始状态**（由 `execCode` 建立）：

```
sp = stack_size
fp = 0                    ; 表示顶层帧
```

**顶层返回块**（进入用户代码前由 VM 压入，24 字节）：

```
+-------------------+  sp + 16
| module pointer    |  8 字节
+-------------------+  sp + 8
| return pc         |  8 字节（模块相对偏移，指向模块末尾 HALT）
+-------------------+  sp + 0
| saved fp (=0)     |  8 字节
+-------------------+  sp
```

---

## 栈帧布局

任何 `CALL_*` 指令都会压入 24 字节的返回块。`fp` 指向该块的最低地址：

```
+-------------------+  fp + 16
| module pointer    |  调用后要切换到的 VMModule*
+-------------------+  fp + 8
| return pc         |  返回地址（模块相对偏移）
+-------------------+  fp + 0
| saved fp          |  调用者的 fp
+-------------------+  fp / sp （进入 callee 时相等）
```

`ENTER imm16` 会把 `sp` 再向下移动 `frame_size` 字节，为被调用者分配局部变量空间；之后：

```
局部变量位于 [sp, fp)
```

`LEAVE` 等价于 `sp = fp`，用于在 `RETURN` 之前收回局部空间。**约定**：`RETURN` 之前必须 `LEAVE`（或保证 `sp == fp`），否则返回块的定位会错位。

---

## 调用约定

### 模块内调用（CALL_THIS_MODULE）

- 操作数：`target`（32 位模块相对代码偏移）。
- 语义：压入 `[saved_fp, ret_pc, module]`，`fp = sp`，`pc = target`。

### 跨模块调用（CALL_OVER_MODULE）

- 操作数：`module_id`（32 位）、`func_offset`（32 位模块相对偏移）。
- 语义：与模块内调用相同，但在压栈后切换到目标模块的代码段。

### 间接调用（CALL_INDIRECT）

- 操作数：`rs`，寄存器中保存目标函数在当前模块内的相对偏移。
- 语义：只压入返回块并跳转，**不切换模块**。跨模块跳转必须使用 `CALL_OVER_MODULE`。

### 返回（RETURN）

- 从 `sp` 读取 `[saved_fp, ret_pc, module]`，恢复 `fp`、`pc`、当前模块，`sp += 24`。
- 返回前调用方需先 `LEAVE` 把 `sp` 恢复到 `fp`。

### 原生调用（CALL_NATIVE）

操作数格式：`{rd, NATIVE_ID, IMMEDIATE8}`。

- `rd`：存放返回值的寄存器；
- `NATIVE_ID`：8 字节原生函数指针（由 `RELOC_CALL_NATIVE` 重定位填入）；
- `IMMEDIATE8`：参数个数 `arg_count`。

VM 内部会以如下形式调用：

```cpp
void NativeFunc(HotPotVM* vm, VMModule* modu,
                uint64_t* args, uint8_t arg_count,
                uint64_t* ret);
```

**寄存器约定（VM 强制）**：

- 参数 `i`（0 ≤ i < arg_count）从 `R(1 + i)` 读取，即参数固定占用 `R1..R(arg_count)`；
- 返回值写入寄存器 `rd`。

因此，凡是打算调用原生函数的编译器，都必须把参数放在 `R1` 起始的连续寄存器里。

---

## 参数与返回值（VM 级）

VM 对 VM 到 VM 的调用不强制参数传递方式，但为保证与原生调用和跨模块调用的一致互操作性，**推荐约定**：

| 项目 | 约定 |
|---|---|
| 参数寄存器 | `R1..Rn`（与原生调用一致），超过 n 个时溢出到栈 |
| 返回值寄存器 | `R0`（也可由调用者从 `rd` 指定） |
| `R0` | 保留给返回值或临时使用，不得作为参数 |
| 调用者保存 | `R1..Rn` |
| 被调用者保存 | `R0`、`R(n+1)..R31` |
| 栈参数布局 | 由 `ENTER`/`LEAVE` 维护，按 8 字节对齐 |

> 具体参数寄存器上限、是否使用影子空间等由各编译器自行决定；上层约定一旦确定，应在模块的导出/导入表里保持一致。

---

## 数据表示

- **字节序**：小端（VM 加载模块时会通过 `convertToNativeByteOrder` 把大端编码转为本机序）。
- **整数**：二进制补码，占满寄存器 64 位。
- **浮点**：IEEE 754。
    - `float32`：写入寄存器低 32 位（高 32 位由具体指令决定，一般清零或保持未定义）；
    - `float64`：完整 64 位。
- **窄整型转换**：`CONVERT_I64_TO_I8/I16/I32` 执行符号截断；`CONVERT_I8/I16/I32_TO_I64` 执行符号扩展。
- **指针**：相对于 `vm_mem_base` 的 64 位偏移，`0` 视为空指针。
- **字符串/常量**：存放在模块 `rodata` 段，通过 `LOAD_CONST_TO_MEM_64 rd, offset` 读取，`offset` 是相对 `rodata_base` 的偏移；`rodata_base == 0`
  时返回 `0`。

---

## 内存模型

线性地址空间 `[0, vm_mem_size)`，由 `memory` 提供。布局（每个模块加载时由 `loadModule` 从堆中划分）：

```
低地址 ─────────────────────────────────► 高地址
┌─────────┬─────────┬─────────┬─────────┬──── 堆 ────┬─ 栈 ─┐
│  code   │ rodata  │   rw    │   zi    │            │      │
└─────────┴─────────┴─────────┴─────────┴────────────┴──────┘
```

- 每个段 16 字节对齐；
- `code`、`rodata`、`rw`、`zi` 的基址分别记录在 `VMModule::code_base`、`rodata_base`、`rw_base`、`zi_base`；
- 栈内存通过 `allocateStackMemory` 从 `memory` 尾部向前分配（16 字节对齐），多线程必须各自持有独立栈；
- 堆通过 `VM_MEM_ALLOCATE` 从 `heapAllocate` 获得，返回的是 `vm_mem_base` 的相对偏移；
- `MEMORY_CHECK(addr, size)` 在调试模式下检查 `addr + size ≤ vm_mem_size` 且 `addr ≥ 0`；
- 访问宽度为 1/2/4/8 字节，**推荐**按自然对齐访问；未对齐访问在部分平台会抛异常。

---

## 模块系统与链接

### 模块结构

一个 `.vmm` 模块包含：

| 段 | 说明 |
|---|---|
| `code` | 字节码 |
| `rodata` | 只读常量（含 `RodataEntry` 映射表，标明 int/float/string） |
| `rw` | 已初始化可写数据 |
| `zi` | 零初始化数据 |
| `exports` | `ExportEntry{ name, address, kind }` |
| `imports` | `ImportEntry{ name, module_name }` |
| `relocations` | `RelocationEntry{ offset, size, type, symbol_id }` |

### 重定位类型

| 名称 | 含义 |
|---|---|
| `RELOC_CODE_REF` | 代码引用（本地函数地址 + `code_base`） |
| `RELOC_RODATA_REF` | rodata 引用（+ `rodata_base`） |
| `RELOC_RW_REF` | rw 引用（+ `rw_base`） |
| `RELOC_CALL_MODULE` | 跨模块调用，把 `CALL_OVER_MODULE` 的两个 32 位操作数补成 `(module_id, func_offset)` |
| `RELOC_IMPORT_CONSTANT` | 把导入常量的绝对地址写入 8 字节槽 |
| `RELOC_CALL_NATIVE` | 把 `NATIVE_ID` 替换为宿主函数指针 |

### 符号解析顺序

`startVM` 依次执行：

1. `loadModuleFile` 读取 `.vmm`；
2. `loadModule` 分配内存并复制段；
3. `relocateModule` → `resolveImports` → `applyRelocations`；
4. 对每个模块调用 `runInitializers`，执行 `entry_point`。

### 入口点

- `VMModule::entry_point` 为模块相对代码偏移；
- VM 会以 `globalEntry = code_base + entry_point` 调用 `execCode`；
- 顶层返回地址指向模块末尾的 `HALT` 指令。

---

## 异常处理约定

异常采用 **TLS 异常链 + 编译器生成分发代码**模型（详见上文「异常 ABI 约定」）。VM 只提供三条原语：

| 指令 | 语义 |
|---|---|
| `THROW rd, rs` | rd=rs，pc=模块 trap 入口（`module->trap_entry`） |
| `RETHROW` | pc=模块 trap 入口（传播 / finally 里抛新异常覆盖 r0） |
| `CONTEXT_RESTORE` | pc=r1、sp=r2、fp=r3、module=(VMModule*)r4（恢复执行上下文） |

**编译器约定**：

- 每个模块一个 `trap_entry`，指向编译器生成的 `_trap_dispatch_` 段（链空 → `HALT` 结束执行；非空 → `CONTEXT_RESTORE` 恢复现场跳 catch 分发）；
- 每个 `try` 入口用 `IRExcPush` 在 TLS 异常链压入 `{handler_pc, sp, fp}` 快照（`tls[0]++`），完成/捕获/传播时 `IRExcPop` 弹链；
- `catch` 分发（对象 type_id / 接口表匹配、硬件 marker 匹配、变量绑定、传播）全部由编译器在 handler_pc 处生成的字节码完成，VM 不再参与；
- 硬件故障（null 解引用 / 除零）由 VM 的 SEH 捕获后以 `r0=(1<<63)|osCode` 进入同一 trap 分发，静态映射到 NullPointerException / ArithmeticException。

---

## 原子操作与内存屏障

| 指令 | 语义 |
|---|---|
| `ATOMIC_ADD rd, [addr], rs` | 原子加：把 `REG(rs)` 加到 `[addr]`，旧值写入 `rd` |
| `ATOMIC_CAS rd, rs_addr, rs_expect, rs_new` | 原子比较交换，成功/失败均把旧值写回 `rd` 对应的寄存器 |
| `MEMORY_FENCE` | 顺序一致性屏障 |

`addr` 为 `vm_mem_base` 相对偏移，须 8 字节对齐；跨线程同步应使用 `ATOMIC_*` 或 `MEMORY_FENCE`。

---

## 一致性清单

若要让自己的编译器/语言与 HotPotVM 生态的其他部分互操作，至少需要满足：

1. **指令引用**：所有文档/工具引用 `VMI::*` 枚举名，不引用具体数值。
2. **寄存器约定**：调用原生函数时，参数放在 `R1..Rn`；返回值放在 `rd`。
3. **栈帧**：使用 `ENTER`/`LEAVE` 维护 `sp`/`fp`，遵循 §3 的 24 字节返回块。
4. **数据表示**：小端、IEEE 754、二进制补码。
5. **对齐**：堆分配以 16 字节对齐（与 `heapAllocate` 一致）；内存访问按自然对齐。
6. **模块接口**：导出/导入符号使用 `ExportEntry` / `ImportEntry`，通过字符串名 + 版本协商。
7. **异常**：TLS 异常链 + 模块 trap 入口（`THROW` / `RETHROW` / `CONTEXT_RESTORE`），分发由编译器生成的字节码完成（见 §9 与「异常 ABI 约定」）。
8. **并发**：线程间共享内存使用 `ATOMIC_*` 与 `MEMORY_FENCE`，栈必须每线程独立。

---

## 附：指令名称 → 用途速查

| 名称 | 用途 |
|---|---|
| `MOVE_BETWEEN_REG` | 寄存器复制 |
| `LOAD_IMM_64_TO_REG` | 加载 64 位立即数 |
| `LOAD_MEM_TO_REG_{8,16,32,64}` / `STORE_REG_TO_MEM_{8,16,32,64}` | 内存读写 |
| `LOAD_CONST_TO_MEM_64` | 读 rodata 常量 |
| `ADD/SUBTRACT/MULTIPLY/DIVIDE/MODULO_INT(_IMM)` | 整数算术 |
| `ADD/SUBTRACT/MULTIPLY/DIVIDE_FLOAT_{32,64}` | 浮点算术 |
| `BITWISE_AND/OR/XOR(_IMM)`、`SHIFT_*` | 位运算 |
| `COMPARE_*` | 比较（写入 0/1） |
| `JUMP`、`JUMP_IF_*` | 条件/无条件跳转 |
| `CALL_THIS_MODULE`、`CALL_OVER_MODULE`、`CALL_INDIRECT`、`CALL_NATIVE` | 调用 |
| `RETURN`、`ENTER`、`LEAVE` | 帧管理 |
| `PUSH`、`POP`、`ADD_TO_STACK_POINTER`、`SUBTRACT_FROM_STACK_POINTER` | 显式栈操作 |
| `LOAD_FROM_STACK_POINTER`、`STORE_TO_STACK_POINTER` | 栈相对寻址 |
| `LOAD_FROM_FRAME_POINTER`、`STORE_TO_FRAME_POINTER` | 帧相对寻址 |
| `VM_MEM_ALLOCATE`、`VM_MEM_FREE`、`VM_MEMORY_COPY` | 堆操作 |
| `THROW`、`RETHROW`、`CONTEXT_RESTORE` | 异常 |
| `ATOMIC_ADD`、`ATOMIC_CAS`、`MEMORY_FENCE` | 并发 |
| `HALT`、`NO_OPERATION` | 终止/空操作 |

---

## 异常 ABI 约定（Mala 编译器 / HotPotVM 配合）

异常采用 **TLS 异常链 + 编译器生成分发代码**模型。VM 只提供三条异常原语
（`THROW` / `RETHROW` / `CONTEXT_RESTORE`）与硬件故障捕获（SEH），
匹配 / 展开 / finally 由编译器生成的字节码完成。

### TLS 异常链布局（编译器约定）

```
tls[0]                = top（链帧数）
tls[8 + i*24 + 0]     = 第 i 帧 handler_pc（catch 分发入口，模块内绝对地址）
tls[8 + i*24 + 8]     = 第 i 帧 sp 快照（try 入口时的栈指针）
tls[8 + i*24 + 16]    = 第 i 帧 fp 快照
```

- 每帧 24 字节；链在 `_module_load_` 开头初始化 `tls[0]=0`（`IRExcInit`）。
- 编译器负责压链（try 入口）与弹链（try/catch 完成、传播路径）。

### 模块 trap 入口（trap_entry）

- 每个模块一个，指向编译器生成的 `_trap_dispatch_` 段。
- `THROW` / `RETHROW` / 硬件故障恢复后统一跳到这里。

### CONTEXT_RESTORE 约定

`CONTEXT_RESTORE`（无操作数）：

| 寄存器 | 内容 |
|---|---|
| `r1` | 目标 pc（catch 分发入口 handler_pc） |
| `r2` | 恢复后的 sp |
| `r3` | 恢复后的 fp |
| `r4` | 要切换到的 `VMModule*`；0 表示保留当前模块 |

### 硬件故障 ABI（VM_FAULT_RECOVER）

VM 用 `__try/__except` 包住解释循环（SEH 编译期表，热路径零开销），只接管 armed
区域内的硬件故障（访问违例 / 除零 / 栈溢出 / 非法指令）。捕获后寄存器约定：

| 寄存器 | 内容 |
|---|---|
| `r0` | `VM_HARDWARE_TRAP_MARKER | osCode`（`1<<63` 高位标记，与对象指针区分） |
| `r2` | faultAddr（如 null+偏移） |
| `r5` | module |
| `r1` / `r3` / `r4` | 0（不依赖 /EHsc 的 __except 局部） |

之后与 `THROW` 走同一条 trap 分发链路。硬件故障到语言异常的映射
（AV→NullPointerException、除零→ArithmeticException）由编译器静态判定（`matchesHardware`）。

## 推荐的编译器 ABI

## 字符串常量布局约定

前4个字节是字符串字节长度，后面是UTF8编码的字符串字节

## newraw布局约定

`newraw`需要调用 VM 的托管内存分配器

### 单个对象

### 平凡可析构数组

### 非平凡析构函数数组

**结语**：HotPotVM 只承诺提供原语和机制，不承诺语言语义。上述 ABI 是一份**建议约定**，任何编译器都可以采用、扩展或替换它；只要所有互操作方遵循同一份约定，HotPotVM
就能在语言之间扮演一个干净的、可复用的执行后端。