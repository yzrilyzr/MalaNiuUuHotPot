# 编译器细节

本分区面向编译器与虚拟机实现者，记录 NiuUu 编译器**现在真实**的流水线、降级规则、模块格式与 ABI。语言学习者请读语言教程（[语言基础](#doc:languagebasics/datatypes#)、[语法糖总览](#doc:languagebasics/syntaxsugar#)）；这里只讲"编译器和 VM 怎么把它变成字节码"。

:::info
分工：语言教程讲语法与语义（什么能写、等效写法）；本分区讲实现机制（怎么脱糖、怎么发射、怎么链接、怎么排查）。教程页在需要了解机制时会指向这里。
:::

## 页面索引

- [编译流水线](#doc:compiler/pipeline#)——入口与九个阶段、语义分析顺序、IR 到链接器、产物、构建与排查开关
- [语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)——每种糖在 AST 与 IR 里变成什么
- [符号命名规则](#doc:compiler/buildrules#)——mangle 规则、可见性与导出表
- [编译期规则](#doc:compiler/compilationrules#)——什么必须编译错误、fail-closed 口径
- [不安全操作与原始指针](#doc:compiler/unsafe#)——newraw、delete、指针与编译器内建
- [模块加载](#doc:compiler/moduleloading#)——VMM 格式、`_module_load_`、加载与卸载顺序
- [热重载](#doc:compiler/hotreload#)——规范与实现真正覆盖的部分
- [虚拟机保护与混淆](#doc:compiler/obfuscation#)——可选编译器功能
- [编译配置规则](#doc:compiler/compilationrules#)——`mala.json` 配置约束
- [HotPotVM ABI](#doc:compiler/abi#) 与 [原生 ABI](#doc:compiler/nativeabi#)——指令集、寄存器与调用约定

## 流水线职责

流水线职责固定，见[编译流水线](#doc:compiler/pipeline#)：

```
Parser（留糖） → Semantic（绑类型） → AST Lowering（去糖） → IR（只搬砖）
```

Parser 只建语法节点、不展开高级写法；Semantic 绑符号与类型；**AST Lowering 是去糖的主战场**，也是唯一允许识别标准库类名（经 `std.properties` 翻译词典）的地方；IR 只发射标量运算、内存读写、调用与跳转。每种糖的具体降级形态见[语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)。

## 为什么 IR 不能认识标准库类名

IR 必须保持"纯洁"才能被独立优化（死代码消除、循环不变量外提、内联），也才能将来喂给 LLVM 或机器码后端：

- 若 IR 里混进 `StringBuilder` / `String` 这类业务类名，优化器就不得不理解业务语义，极易引入隐蔽 bug。
- 若 VM 或编译器核心硬编码 `if (className == "String")`，标准库重写一次编译器就得跟着改。
- 确实必须在 IR 里出现类型信息时走**映射表 / 常量**（如 `CodeUtil.isPrimitiveType`、装箱拆箱表、`stackArrayLens`），不准在逻辑里写死类名。

所有去糖与标准库展开必须在 AST Lowering 阶段彻底完成；`NiuUuASTToIRChecker` 与 IR 生成器的 fail-closed 检查防止漏降级静默兜底。

## 编译器内建函数

编译器内建以 `__niuuu_` 开头，**固定且不属于标准库**，仅限编译期能得出的信息与指令级调用。完整分类与清单见[原生函数与编译器内建](#doc:languagebasics/nativefunctions#)和[不安全操作与原始指针](#doc:compiler/unsafe#)，机制见[语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)：

- **编译期常量与元数据（AST_EVAL，就地替换）**：`__niuuu_sizeof` / `__niuuu_is_trivially_copyable` / `__niuuu_is_plain_old_data` / `__niuuu_is_obj_ref` / `__niuuu_has_destructor` / `__niuuu_has_native` / `__niuuu_current_source_name`。用于常量折叠与死分支消除。
- **VM 指令级调用（IR_EMIT，普通调用 → 原生指令）**：`__niuuu_memory_copy` / `memory_move` / `memory_allocate` / `memory_free` / `memory_set`、原子加与比较交换、`__niuuu_stack_allocate`、`__niuuu_fma` / `sqrt`、`__niuuu_retain`。
- **对象头与高级动作**：规范里 `strong_ref` / `weak_ref` / `class_meta` 展开成普通指针加法（对象头 `+0/+8/+16`）；而 `__niuuu_release` / `ref_count` / `weak_release` / `object_clone` 这类"复合动作"属于要继续拆碎的非规范内建，目标产物是由规范内建组成的树。

## 模块文件与加载

一个项目的编译产物就是一个 `.vmm`（Virtual Machine Module，类似 dll/so），详见[模块加载](#doc:compiler/moduleloading#)：

- **统一大端序存储**：编译器必须输出大端序，虚拟机按需转换到平台序；转换不是编译器的职责。
- **段**：含代码段、rodata、rwdata、zidata（零初始化数据）段，以及 ClassMeta / VTable / InterfaceSlot、导入导出表与入口元数据。
- **加密已实现；压缩暂未实现**（需要时按实际内容选择简单算法）。
- **按依赖图加载**，禁止项目间循环依赖；本项目所有源文件的顶层语句合成唯一的 `_module_load_` 函数并导出，模块加载时执行一次。

## 符号命名与可见性

编译器生成的符号名为 `模块名_类名_函数名_参数个数_参数类型序列`（参数类型为规范化类型名），类型元数据标签按 `TypeMeta` 规则生成。规则细节见[符号命名规则](#doc:compiler/buildrules#)。要点：

- `public` 只解决项目内可见性，**不等于 `export`**；跨模块只看导出表，必须显式导出。
- 非 public 按源文件隔离（`名字@源文件`），会影响 mangle 名称但不改字节码结构。
- 顶层函数只有显式 `export` 才导出；`_module_load_` 在导出表里是裸名 `KIND_FUNCTION`。

## LoOsOo Lint 检查器

漏勺 LoOsOo 与编译器职责分离：编译器检查"预期不符"的行为（直接编译错误），Lint 只报告**不影响预期结果**的警告，例如循环引用、未使用符号、死代码、循环内字符串拼接、极可能为空的访问、大型 struct 拷贝、重复代码、命名规范、TODO、拼写错误、可用 `Arrays.fill` / 增强 for 等。它使用语义分析后的完整语义 AST，对照分析原始 AST，不替编译器做类型判定，也不修改语义。

## ABI

指令集与寄存器语义以 [HotPotVM ABI](#doc:compiler/abi#) 与 `VMI.java`、`InstructionFormatMap.java` 为准；native 调用的寄存器与栈布局见[原生 ABI](#doc:compiler/nativeabi#)。要点：寄存器共 28 个（`registers[0..27]`），`op` / `pc` / `sp` / `fp` 独立；VM 内存读写按大端，字段 LOAD/STORE 必须按字段类型宽度。
