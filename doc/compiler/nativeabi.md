# HotPotVM 宿主 ABI 约定

**版本：** 1.0
**适用范围：** HotPotVM 与宿主程序（桌面运行时、嵌入式运行时、沙箱容器、测试框架）之间的接口
**配套文档：** 《HotPotVM ABI 约定》（虚拟机级约定）

---

## 设计原则

HotPotVM **本身不实现任何系统调用**。它只提供：

- 执行字节码的引擎；
- 一张原生函数注册表（`HotPotVM::native_funcs`）；
- 在链接期通过 `RELOC_CALL_NATIVE` 把字节码里的原生函数 ID 解析为宿主函数指针。

因此：

1. **宿主决定 VM 能做什么。** 文件 IO、Socket、线程、时间、进程创建等能力全部由宿主通过原生函数暴露。
2. **宿主可以按需裁剪。** 不同宿主可以提供不同子集；未注册的函数在模块链接期就会失败。
3. **宿主在原生函数内部拥有一切控制权**——沙箱检查、参数重定向、日志、限流、权限判定。
4. **编译器必须显式引用原生函数 ID。** 不得假设某个函数一定存在。

本文件描述宿主与 VM/编译器之间的契约，不描述 VM 与字节码之间的契约（见配套文档）。

---

## 原生函数签名

宿主通过 `HotPotVM::registerNativeFunction(uint64_t id, NativeFunc func)` 注册函数，签名固定为：

```cpp
typedef void (*NativeFunc)(HotPotVM* vm,
                           VMModule* modu,
                           uint64_t* args,
                           uint8_t   arg_count,
                           uint64_t* ret);
```

| 参数 | 说明 |
|---|---|
| `vm` | 当前 VM 实例；用于访问 `getMemoryData()`、`heapAllocate/Free`、`allocateStackMemory` 等 |
| `modu` | 发起调用的模块；可读取 `module_base`、`name`、`exports` 等 |
| `args` | 指向寄存器 `R1` 的指针；`args[i] == REG(1 + i)`，共 `arg_count` 个 64 位参数 |
| `arg_count` | 参数个数（0 ≤ n ≤ 255） |
| `ret` | 指向返回值寄存器 `rd` 的指针；宿主写入 `*ret` 即返回值 |

**VM 保证：**

- `args` 与 `ret` 在调用期间持续有效；
- 寄存器 `R1..R(arg_count)` 不会被 VM 修改；
- 返回后 `R0` 不变，`R(n+1)..R31` 由被调函数自行负责。

**宿主保证：**

- 不修改 `args` 之外的寄存器（建议通过 `*ret` 返回所有结果）；
- 不抛出 C++ 异常跨越 VM 边界（应捕获后通过返回值或 `THROW` 表达错误）；
- 需要分配 VM 内存时使用 `vm->heapAllocate`，以保持堆统计与 GC 语义一致。

---

## 原生函数 ID

原生函数 ID 是 **64 位无符号整数**，在宿主与编译器之间必须一致。

- ID 是**构建期常量**，与 `VMI::*` 指令码一样**不保证数值稳定**；
- ID 通常由函数名经哈希派生（见 `vm_native_functions.h`）；
- **文档、工具、代码生成器必须用符号名（如 `vm_print_int`）引用原生函数，禁止硬编码数值**；
- 只要宿主与编译器共享同一份“原生函数清单”，ID 取什么值由双方协商。

---

## 注册时机与生命周期

```cpp
vmInstance = mksp<HotPotVM>();
vmInstance->setOptions(options);
VMNativeFunctionRegister::registerNativeFunction(*vmInstance);  // 注册
vmInstance->startVM();                                          // 加载模块并触发重定位
```

| 阶段 | 行为 |
|---|---|
| `setOptions` 之后、`startVM` 之前 | 必须完成所有原生函数注册 |
| `startVM` 期间 | `RELOC_CALL_NATIVE` 会查表；查不到即抛 `Exception("Native function not found: ...")` |
| 运行期 | 不再允许增删注册表（多线程读，无需加锁） |

**热加载**：`vm_load_module` 这类原生函数可在运行期调用 `loadModule` + `relocateModule`，此时新模块的重定位仍使用同一注册表。

---

## 标准原生函数清单

下表是**参考实现**中提供的函数。宿主**可以全部提供、部分提供或不提供**；编译器在生成引用前必须与目标宿主确认。

| 符号名 | 类别 | 语义 |
|---|---|---|
| `vm_set_timer` | 时间 | 重置内部计时器 |
| `vm_print_timer` | 时间 | 打印自上次重置以来的耗时 |
| `vm_thread_sleep` | 线程 | 休眠 `args[0]` 毫秒 |
| `vm_create_thread` | 线程 | 创建 VM 线程，`args[0]` 为入口 PC；栈大小默认 512 KiB |
| `vm_create_thread_and_stack_size` | 线程 | 同上，`args[1]` 指定栈大小（字节） |
| `vm_print_int` | IO | 打印 `args[0]` 的 64 位整型值 |
| `vm_print_float` | IO | 打印 `args[0]` 的 `double` 值 |
| `vm_print_string` | IO | 打印 `args[0]` 指向的 VM 字符串 |
| `vm_print_bool` | IO | 打印 `args[0] != 0` 的布尔值 |
| `vm_print_ptr` | IO | 打印 `args[0]` 的十六进制指针 |
| `vm_sin` | 数学 | `*ret = sin(*(double*)&args[0])` |
| `vm_load_module` | 模块 | 从 `args[0]` 指向的路径加载并初始化模块 |

### 字符串表示

`vm_print_string`、`vm_load_module` 等函数约定 VM 字符串布局为：

```
[uint16 小端长度][UTF-8 字节...]
```

地址为 `vm->getMemoryData() + args[i]` 的偏移。宿主应通过 `getNativeString` 这类辅助函数解析。

### 线程约定

`vm_create_thread` 在宿主侧启动一个新的 OS 线程，在其中：

1. 从 VM 内存池分配独立栈（默认 512 KiB，或由 `args[1]` 指定）；
2. 分配独立 TLS；
3. 调用 `vm->execCode(nullptr, entry, tenv)`。

**约定：**

- 线程栈由 VM 内存池分配，**不经过宿主 OS 栈**；
- 线程 ID 由宿主填写到 `tenv.threadID`；
- `vm_threads` 的生命周期由宿主管理（在 `main` 末尾 `join`）；
- 宿主可以完全替换这套线程模型（例如改用线程池），只要保持 `VMExecThreadParam` 的语义。

### 模块加载约定

`vm_load_module` 展示了一种标准热加载路径：

```
读文件 → VMModule::readModule → loadModule → relocateModule → runInitializers
```

宿主可以在任意一步插入沙箱检查（路径白名单、签名验证、内存配额、导入符号白名单等）。

---

## 系统调用类别

原生函数按用途可分为若干类别。宿主应针对类别分别设置策略：

| 类别 | 涉及的原生函数（示例） | 宿主可施加的沙箱 |
|---|---|---|
| 时间 | `vm_set_timer`、`vm_print_timer` | 时间精度限制、单调时钟选择 |
| 线程 | `vm_thread_sleep`、`vm_create_thread*` | 线程数上限、栈大小上限、CPU 亲和性 |
| 终端 IO | `vm_print_*` | 输出重定向、速率限制、编码转换 |
| 数学 | `vm_sin` 等 | 通常无需沙箱 |
| 模块加载 | `vm_load_module` | 路径白名单、签名验证、配额 |
| 文件 IO | （宿主自行扩展） | 路径白名单、只读/读写、配额 |
| Socket | （宿主自行扩展） | 目标地址白名单、超时、限流 |
| 进程/环境 | （宿主自行扩展） | 通常直接禁用 |

**原则**：VM 只提供 `CALL_NATIVE` 一个通道，宿主按类别决定暴露哪些函数、各自如何实现。

---

## 沙箱与重定向

宿主在原生函数内部**拥有完全控制权**。常见模式：

### 拒绝

不注册该原生函数 ID，则引用它的模块在 `relocateModule` 阶段直接失败：

```
Failed to resolve import '...'
Native function not found: 0x...
```

### 桩替换

注册一个空实现或返回错误码的实现：

```cpp
void vm_print_string_denied(HotPotVM*, VMModule*, uint64_t*, uint8_t, uint64_t* ret) {
    *ret = 0;   // 或返回错误码
}
```

### 参数改写

在原生函数内部重新解释 `args`：

```cpp
void vm_load_module_sandboxed(HotPotVM* vm, VMModule*, uint64_t* args, uint8_t, uint64_t* ret) {
    String requested = getNativeString(vm, args);
    String resolved  = sandboxResolve(requested);  // 白名单 + 重定向
    if (resolved.isEmpty()) { *ret = -1; return; }
    // ... 用 resolved 继续
}
```

### 调用链包装

宿主可以在原生函数内部再次调用其他原生函数，组合出更复杂的语义（限流、审计、缓存等）。

### 日志与审计

因为所有系统调用都经过原生函数，宿主天然拥有完整的审计点。

---

## 缺失原生函数的处理

由于宿主**不保证**提供全部原生函数，编译器与运行期必须能优雅处理：

| 场景 | 行为 |
|---|---|
| 加载期：模块引用了未注册的 ID | `RELOC_CALL_NATIVE` 抛 `Exception`；`loadModuleFile` 捕获后打印错误，模块不加载 |
| 运行期：动态 `CALL_NATIVE` | ID 在重定位阶段已替换为指针，不会再查表；缺失已在加载期暴露 |
| 可选依赖 | 编译器应把“可选原生函数”放进单独的导入符号里，宿主按需提供；缺失时编译器生成的存根返回错误码 |

**编译器约定：**

- 若某原生函数对模块而言是必需的，应让它出现在导入表中，使加载失败显式化；
- 若某原生函数是可选的，编译器应生成“能力查询”代码路径（例如先调用约定好的 `vm_capability_query` 原生函数），再决定是否调用。

---

## 线程模型

HotPotVM 的线程安全边界：

| 资源 | 是否线程安全 |
|---|---|
| `memory`（VM 线性内存） | 否；跨线程访问需 `ATOMIC_*` 或 `MEMORY_FENCE` |
| `stack`（线程栈） | 每线程独立；不可共享 |
| `tls`（线程本地存储） | 每线程独立；不可共享 |
| `modules` / `modules_by_id` | 加载期写入，运行期只读 |
| `native_funcs` | 加载期写入，运行期只读 |
| `heap_free_list` | 由 `heapLock` 保护 |

**约定：**

- 一个 `VMExecThreadParam` 只能由一个线程使用；
- 线程创建必须通过宿主原生函数（VM 不内建线程原语）；
- 宿主对线程的调度、优先级、亲和性完全自主；
- 宿主可以在原生函数内部阻塞，但必须清楚这会阻塞整个 VM 线程。

---

## 编译期契约

编译器在生成字节码时需与宿主达成以下契约：

| 契约 | 内容 |
|---|---|
| 原生函数清单 | 编译器必须知道目标宿主提供哪些原生函数、ID 是多少 |
| 字符串布局 | `[uint16 LE 长度][UTF-8]`，或双方协商的其它表示 |
| 调用约定 | 参数放在 `R1..Rn`，返回值放在 `rd`（见《VM ABI 约定》§4.5） |
| 模块加载路径 | 由宿主决定 `.vmm` 文件的位置与命名规则 |
| 能力协商 | 可选；建议引入一个约定 ID 的“能力查询”原生函数 |
| 错误表示 | 建议 `*ret = 0` 表示成功、非 0 表示错误码，或通过 `THROW` 抛异常 |

**编译器禁止：**

- 硬编码原生函数 ID 的数值（必须从清单生成）；
- 假设某个原生函数一定存在；
- 假设 `arg_count` 的物理上限（VM 允许 0..255）。

---

## 安全边界

宿主是**唯一**的安全边界。VM 不尝试做任何权限判定。

| 边界 | 责任方 |
|---|---|
| 内存访问越界 | VM（`MEMORY_CHECK`，仅调试模式） |
| 栈溢出/下溢 | VM（`STACK_*_CHECK`，仅调试模式） |
| 指令合法性 | VM（`PC_CHECK`，仅调试模式） |
| 模块完整性 | 宿主（签名、哈希） |
| 文件/网络/进程访问 | 宿主（原生函数内部） |
| 资源配额 | 宿主（原生函数内部 + `VMOptions::maxMemory`） |
| 异常/崩溃隔离 | 宿主（进程/线程边界） |

**发布模式**下，VM 的所有 `*_CHECK` 宏为空操作，性能最优，但任何非法字节码都可能直接导致宿主进程崩溃。因此：

- **不可信模块必须在调试模式或带沙箱的宿主中运行**；
- 可信模块（由宿主自身编译器生成、签名验证通过）才适合在发布模式加载。

---

## 一致性清单

宿主实现方在声明“兼容 HotPotVM 宿主 ABI”前，需确认：

1. 提供全部所需原生函数（或明确声明缺失范围）；
2. 原生函数签名严格匹配 `NativeFunc`；
3. 参数从 `R1` 读取、返回值写入 `*ret`；
4. 字符串布局与编译器一致；
5. 线程栈由 VM 内存池分配，线程 ID 填写到 `tenv.threadID`；
6. 原生函数内部不跨越 VM 边界抛 C++ 异常；
7. 在 `startVM` 之前完成全部注册；
8. 对不可信模块启用沙箱或在调试模式下运行。

---

## 附：宿主侧最小可用实现骨架

```cpp
int main() {
    VMOptions options = {};
    options.minMemory = 10ull * 1048576;
    options.maxMemory = 20ull * 1048576;
    options.modulePath.push_back("./vmm");

    vmInstance = mksp<HotPotVM>();
    vmInstance->setOptions(options);

    // 1) 按需注册原生函数（可只注册子集）
    vmInstance->registerNativeFunction(NATIVE_ID_vm_print_int,  &vm_print_int);
    vmInstance->registerNativeFunction(NATIVE_ID_vm_print_string, &vm_print_string);
    // ... 其余按能力清单选择性注册

    // 2) 启动 VM：加载、重定位、执行入口
    vmInstance->startVM();

    // 3) 回收由原生函数创建的线程
    std::lock_guard<std::mutex> lock(vm_thread_mtx);
    for (auto& t : vm_threads) if (t.joinable()) t.join();
    return 0;
}
```

> 其中 `NATIVE_ID_*` 由编译器与宿主共享的函数清单生成，**不得**硬编码字面量。

---

**结语**：HotPotVM 把“能做什么”完全交给宿主。这份宿主 ABI 约定描述的是宿主与 VM
之间的最小共识：一个函数签名、一张注册表、一套字符串布局、一条线程模型。其余的一切——沙箱、权限、配额、审计——都由宿主在原生函数内部自由决定。