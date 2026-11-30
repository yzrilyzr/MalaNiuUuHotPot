# 编译流水线

:::warning
本篇是实现细节，描述 NiuUu 编译器**现在真实**的流水线（以源码核对快照 S.0 为准）。语言规则层面的"什么能写、什么编译错误"见[编译期规则](#doc:compiler/compilationrules#)；每种语法糖如何脱糖见[语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)，语言用法见[语法糖总览](#doc:languagebasics/syntaxsugar#)。
:::

## 入口与九个阶段

命令行入口是 `Main.java`：设置 UTF-8 → 校验 `args[0]` 目录存在 → `MalaProjectCompiler` 按**依赖拓扑序**逐个编译项目 → 每个项目写出 `<name>.vmm` 与 `<name>.dbg`。

当前 `Main.java` 有两个已知问题：它**不写 `result.vsym`**（链接器内部 `buildSymFile` 产了但 Main 不落盘）；`finally` 中无条件 `System.exit(-1)` 会覆盖成功路径的 `exit(0)`。

单项目核心在 `MalaProjectCompiler.compileWithSymLockedInner`，依次九步：

```
1. 增量检查
2. 并行解析（ASTParserTask 中跑 EarlyLowering / BuiltinLowering）
3. 源码按相对名排序
4. semantic.analyze()          —— 语义分析，见下
5. NiuUuASTToIRPrep → NiuUuASTToIRChecker → irGen.generate()
6. 合并 IR + ClassMetaInit + IRExcInit + 合成 _trap_dispatch_
7. codegen（NiuUuObjectGenerator，两遍编码）
8. link + buildSymFile + buildDebugFile
9. 写缓存
```

各阶段诊断日志落盘为 `1_*.txt` / `2_*.txt` / `3_*.txt` / `4_*.txt`，排查编译问题先看它们。

## 语义分析顺序

`NiuUuSemanticAnalyzer.analyze()` 的真实顺序如下，**顺序本身就是语义**：

| 阶段 | 做什么 |
|---|---|
| S0 | 作用域（ScopeBuilder） |
| S1 | 名字 / 符号登记 |
| S2 | 类型检查与推断 |
| S2.7-A | 可变参数（vararg）AST 降级 |
| S2.1 | 函数模板单态化 |
| S2.5 / S2.6 | foreach / 三元降级 |
| S3 | 对象布局 |
| S3.0 | 类模板方法具体化（最多 8 轮收敛） |
| S3.1 | 第二次单态化 |
| S3.2 | 运算符 lowering |
| S4 | 引用分析 |
| S5 | Scope（只记录，不改 AST） |
| S6 | `ModuleLoadLowering`：合成唯一 `_module_load_` |
| S6.1 | 运算符补跑一次（S4 / S5 / S6 会新建表达式） |
| S6.2 | `ArcLowering` |
| S6.3 | `AllocatorLowering` |
| S6.4 | `CastLowering` |
| S6.5 | `ArcOwnership` |

`__niuuu_is_obj_ref` / `__niuuu_has_destructor` 这类内建的编译期求值**不在主链**：只在 IR 发射函数体 / 模板实例体时由 `NiuUuASTIntrinsicLowering.lowerLate` 补做，因为模板本体里 `T` 还没具体化。

## 架构红线：语法糖只在 AST 展开

流水线职责固定：

```
Parser（留糖） → Semantic（绑类型） → AST Lowering（去糖） → IR（只搬砖）
```

- **AST Lowering** 是唯一允许识别标准库类名（经 `std.properties` 翻译词典）的地方：字符串 `+`、模板字符串、闭包、`async/await`、`match`、`?.`、`cast<T>`、运算符、ARC、分配器都在这里砸成低级节点。逐项形态见[语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)。
- **IR 不认识任何标准库类名**，只认识 `__niuuu_*` 内建、字面量、标量运算、内存读写、调用与跳转；这样 IR 才能独立优化，将来也能喂给 LLVM / 机器码后端。
- **fail-closed**：`NiuUuASTToIRChecker` 在 IR 入口拦住漏降级的节点（如 `CLASS_DECL` / `STRUCT_DECL` / `INTERFACE_DECL` / `ENUM_DECL` 一律不许出现），IR 生成阶段遇到本该在 Lowering 处理的高级形态直接报错，绝不静默兜底。见[编译期规则](#doc:compiler/compilationrules#)。

IR 之后：`NiuUuIROptimizer` 依次跑 DCE → 消除借用 retain → 删空分支 → 合并尾部 return → 局部提升 → 循环不变量外提。`HALT` 不在 IR 里发，由 `VMModule.toByte` 在代码段末尾追加。

## IR 到 codegen 再到链接器

- **IR**：`generate` 注册未捕获异常处理器全局 → `visitRoot` → 外部 / foreign 模板方法 → release stubs → release dispatch → 对所有 code 跑 `NiuUuIROptimizer.optimize` → 按 `MALA_IR_DUMP` 输出。
- **codegen**：`NiuUuObjectGenerator.generate` 两遍编码（CountingSink 先收标签与行号，ByteSink 再编码并重定位）；TLS 异常链 `{handler_pc, sp, fp}` 与 `_trap_dispatch_` 都在这里落地。
- **链接器**：`NiuUuLinker.link` 的 code 偏移从 8 开始（0 留给 VTable 空槽哨兵）；`assignRwOffsets` 跳过外部全局与字面量常量；未解析重定位**硬错**；`buildSymFile` 产 `.vsym`，`buildDebugFile` 产 `.dbg`。

## 产物

| 文件 | 内容 |
|---|---|
| `<name>.vmm` | 模块文件：代码段 / rodata / rwdata / zidata / ClassMeta / VTable / InterfaceSlot / 导入导出表 / 调试与入口元数据；统一**大端序**存储，加载时转平台序 |
| `<name>.asm` | 反汇编文本，排查生成代码用 |
| `<name>.vsym` | 符号表，由链接器 `buildSymFile` 生成；⚠️ 当前 `Main.java` **不把它落盘**，需要时走项目编译器的 `compileWithSym` 入口 |
| `<name>.dbg` | PDB-like 调试文件（`F` 函数表 / `L` 行号表 / `V` 局部变量表），地址均为模块内 pc 偏移；VM / 宿主异常栈尚未消费它 |

模块结构与加载顺序见[模块加载](#doc:compiler/moduleloading#)；ABI 见[HotPotVM ABI](#doc:compiler/abi#)与[原生 ABI](#doc:compiler/nativeabi#)。

## 构建与测试入口

```bash
# 1) 编译编译器本体（src/main/java）
mvn -q -o compile

# 2) 编译示例项目（在 testfile 目录，classpath 含 target/classes 等）
#    入口：test.MalaProjectCompile
#    读 testfile/malaproject/src，输出 testfile/vmm/malaproject.vmm

# 3) 批量回归
#    入口：test.AutoTest（默认 mala.incremental.disable=true，超时守卫 10 分钟）

# 4) 跑产物
#    debug 版 vmtest.exe（无参数，加载 testfile/vmm 下所有 .vmm）
#    release 版 vmtest.exe（性能验证）
```

- `test.MinTestCompile` 用于单项目 / 单目录快速编译探针；`test.HotPotVMTest` 是 Java 解释器侧的 VM 入口。
- ⚠️ Java VM 对某些断言 / ARC 场景是**假绿**（native assert 未接真实现、`ATOMIC_ADD` 不查地址有效性）；ARC 与数值正确性以 C++ VM + `assert_output.txt` 为准。
- AutoTest 按目录名以 `Neg` 结尾识别负例；成败判定看 compileErr / execErr / `leakCount>0` / `doubleFreeCount>0`。当前约 280 个用例，成功数随源码状态浮动，以最新全量报告为准。

## 排查开关

| 开关 | 作用 |
|---|---|
| `MALA_IR_AUDIT=1` | 打印 IR 侧模板实例生成与残留运算符命中（命中应为 0） |
| `MALA_OP_SCAN=1` | 打印未降级的运算符表达式与原因 |
| `MALA_MONO_SCAN=1` | 打印单态化拒绝实例化的调用点与原因 |
| `MALA_IR_DUMP=module` | 打印匹配子串的函数的最终 IR（比反汇编快得多） |
| `MALA_CONST_SCAN=1` | 扫描 const 再赋值（只打印不报错，用于排查存量） |
| `MALA_FLOATDIV_SCAN=1` | 扫描浮点上下文整数除法（只打印不报错） |
| `MALA_VARINIT_SCAN=1` | 扫描变量初始化器类型不兼容（只打印不报错） |
| `MALA_CONST_INIT_SCAN=1` | 扫描 const 字段明确赋值（只打印不报错） |
| `NIUUU_SKIP_LOG=1` | 跳过日志序列化以提速（默认关闭，不改语义） |
| `MALA_TPLSUBST_AUDIT=1` / `NIUUU_DBG_SLOT=1` | 模板替换查表 / 接口槽查找的专项诊断 |
| `arc.pass=0` | 关掉整个 S6.5 ArcOwnership（bisect 用） |
| `mala.mono.disable` | 关掉函数模板单态化（bisect 用） |
| `mala.class_spec.disable` | 关掉类模板方法具体化（bisect 用） |

另有一些按问题临时加的诊断开关（`MALA_MONO_BODY=0`、`MALA_C153_DIAG`、`arc.dbg=1` 等），只在对应缺陷排查时使用，不属于语言特性。
