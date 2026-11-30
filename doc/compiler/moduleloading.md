# 模块加载

模块（`.vmm`）是项目编译产物。`_module_load_` 是编译器合成的**模块初始化入口**：加载模块后执行本项目的全部顶层语句。本篇描述它怎么生成、怎么排序，以及模块本身怎么被加载 / 卸载。设计背景见[模块系统](#doc:languagebasics/modules#)，编译流水线见[编译流程](#doc:compiler/pipeline#)。

## _module_load_ 是什么

- 一个项目里**只有一个** `_module_load_`：编译器把**全部源文件的顶层语句和顶层裸块**收集进同一个函数。
- 返回类型是 **`void`**（不是 `int`），**没有 `return 0`**，源码里也写不出这个返回值。默认栈大小由宿主控制，**不是语言行为**。
- 它是 **AST 语法糖**的产物：规范里的展开形是 lowering 之后的等效代码，不是能手写的源码。IR 不认识特殊入口，它就是一个普通函数。
- 每个文件的语句各包一层带 `sourceName` 的 `CodeBlock`，使 `__niuuu_current_source_name()`、文件私有可见性、全局变量 mangle 仍按文件区分。
- 顶层裸块作用域隔离：块里的 `var a` 不会跑到外面。

### 源码与展开形

源码：

```mala
print("Hello World!");
var a = 1 + 1;              // 源码内可见全局变量
var b = "test";
var c = new Object();
var d: Object = null;
public var e = new Object(); // 项目级全局变量
const f = 1;
const g = new Object();
const h = a + f + 6;
const i = f + 6;
test().get();
{
    var a = 0;
    var b = "test";
    print("test");
}
```

**等效展开形**（仅供理解，不要手写）：

```mala
var g_src_a: int = 2;        // 常量折叠，立即初始化
var g_src_b: String;
var g_src_c: Object;
var g_src_d: Object = null;
var e: Object;
const g_src_f: int = 1;
const g_src_g: Object;
const g_src_h: int;          // 含变量，延迟初始化
const g_src_i: int = 7;      // 常量折叠

public fn _module_load_() {  // 返回 void
    print(new String(_str_hello, StringEncoding.UTF8));
    g_src_b = new String(_str_pool_test, StringEncoding.UTF8);
    g_src_c = new Object();
    e = new Object();
    g_src_g = new Object();
    g_src_h = a + f + 6;
    test().get();
    {
        var a = 0;
        var b = new String(_str_pool_test, StringEncoding.UTF8);
        print(new String(_str_pool_test, StringEncoding.UTF8));
    }
}
export _module_load_;        // 裸名导出（链接器补）
```

> 项目级符号自动解决项目内声明顺序的循环依赖，不存在"先声明后实现"的要求。

## 源码排序

收集进 `_module_load_` 的顺序 = **所有项目源码的相对路径名按字符串升序排序**后，再按各文件内部源码顺序排列。

相对名取自项目根下的路径（去掉 `.mala`）：

| 源文件 | 源码名 |
|---|---|
| `src/a.mala` | `a` |
| `src/b.mala` | `b` |
| `src/test/a.mala` | `test/a` |
| `src/test/package/a.mala` | `test/package/a` |

例：

```mala
// a.mala
print("1");

// b.mala
print("2");

// test/a.mala
print("3");
```

输出顺序是 `1 2 3`。⚠️ 旧文档写的"按路径长度降序再字典序"是**错的**，以升序规则为准。

## 顶层变量：静态初值 vs 延迟赋值

`splitTopLevelVars` 只把**折不出来的**初始化器摘进 `_module_load_` 函数体；能立即算出的留在静态初值里。判定规则：

| 源码 | Lowering 后 | 原因 |
|---|---|---|
| `var a = 1 + 1;` | `var g_v_f_a: int32 = 2;` | 纯常量表达式，折叠 |
| `const f = 1;` | `const g_v_f_f: int32 = 1;` | 字面量 |
| `const i = f + 6;` | `const g_v_f_i: int32 = 7;` | `f` 是常量，可折 |
| `const c = -1;` | `const g_v_f_c: int32 = -1;` | 一元负号可折 |
| `var d: Object = null;` | `var g_v_f_d: Object = null;` | null 是字面量 |
| `var b = "test";` | 声明 + `b = new String(...)` | 字符串字面量在更早的 lowering 已变成对象构造 |
| `var c = new Object();` | 声明 + `c = new Object();` | 运行期构造 |
| `const h = a + f + 6;` | 声明 + `h = a + f + 6;` | 含变量 `a`，折不出来 |
| `const g = new Object();` | 声明 + `g = new Object();` | 运行期构造（唯一初始化路径） |
| `const e: int* = &d + 5;` / `const g2 = &f;` | 声明 + 运行期取址赋值 | 地址到运行期才知道，不折叠 |
| `var s: MyStruct = ...;`（字段默认值全是常量） | 声明 + `s.a = 0; s.b = 5;` | 结构体 rw 槽零填充，必须补默认值 |
| `public var e = ...` | mangle 为 `g_v__e`（无文件名前缀） | public 全局的 mangle 约定 |

折叠规则：

- 参与折叠的只有**整数结果**（含 bool 的 1/0）。浮点、字符串拼接、数组字面量、取地址都不折。
- 多轮迭代到不动点，支持前向引用；引用的常量必须已有值（本文件全局 const、public 全局 const、类型静态常量）。
- 折不出来（引用变量、`new`、函数调用、除 0、`&x`）就整条延迟到 `_module_load_`。
- **`const` 一律进 rodata**：加载期内 rodata 尚未开启写保护，延迟初始化直接写入；加载完成后才开启只读保护。
- 注入的初始化赋值带"这是初始化"标记，不会被"const 只能初始化一次"检查误判；源码里 `const g = ...; g = ...;` 依然报错。见[编译期规则](#doc:compiler/compilationrules#)。

## 模块加载步骤

模块文件统一**大端序**存储（避免字节序不一致），虚拟机按自身需要转成平台序。加载一个模块依次：

1. **计算模块所需内存大小**（代码段 / rodata / rwdata / zidata 等）；
2. 从 VM 托管内存**分配**对应区域；
3. **复制**各段，并把大端序数据**转换成平台字节序**；
4. **初始化 zidata 段（清零）**；
5. 记录模块内存基址 / 注册到模块表；
6. **解析导入符号**；
7. **应用重定位**（代码引用、rodata 常量、跨模块调用等）；
8. 将模块加入模块映射，使其可被其他模块解析；
9. 按依赖图顺序执行该模块的 `_module_load_`。

```mermaid
sequenceDiagram
    participant Host as 宿主 / 加载器
    participant VM as HotPotVM
    participant Mod as .vmm 模块
    Host->>VM: 请求加载模块（按依赖图拓扑序）
    VM->>VM: 计算各段所需内存大小
    VM->>VM: 分配托管内存（代码 / rodata / rwdata / zidata）
    VM->>Mod: 读取大端序段数据
    Mod-->>VM: rodata / rwdata / code 字节
    VM->>VM: 大端转平台序 + zidata 清零
    VM->>VM: 解析导入符号 + 应用重定位
    VM->>VM: 注册模块到模块映射
    VM->>Mod: 调用 _module_load_（void）
    Mod-->>Host: 模块就绪，可解析导出的符号
```

要点：

- 加载顺序 = **依赖图拓扑序**：被依赖的模块先加载并完成初始化，再加载依赖方。禁止循环依赖。
- `_module_load_` 在导出表里是**裸名**（不带签名，`KIND_FUNCTION`），宿主 / 依赖方按名字查；链接器单独把它插进导出表，因为它是合成函数、没有 `FunctionSymbol`。
- 模块加密已实现；压缩暂未实现（需要时按实际内容选简单算法）。
- ⚠️ VM 没有跨模块 rw 重定位：静态字段的可变跨模块读写通过定义模块生成的访问器函数完成，**不要试图靠导出表共享 rw 槽**。

## 卸载（编译器合成，内部机制）

编译器会合成一个与 `_module_load_` 配对的卸载入口（实现里对应 `unloadEntryPoint` / `buildUnloadFunction`）：

- 收集引用型全局变量到 `unloadTargets`，闭包 / 函数指针目标到 `unloadFreeTargets`；
- 对每个引用目标生成 `target = null`，并打上内部标记让 ARC 阶段强制产生"杀旧"序列（读旧值 → 置 null → release），**不是**在源码里调用某个 `__niuuu_release(g)`；
- 对 free 目标生成对应的释放调用；
- 静态可初始化的字面量常量被跳过（它们放 rodata、链接器不分配 rw 槽，加进卸载表会链接失败）。

:::warning
**边界**：这是编译器合成的内部函数，不是源码里可手写的 API，也没有向宿主暴露的通用"VM 桥接接口"。⚠️ 卸载入口当前已写进模块格式，但 Java VM 侧**没有调用点**，无法从本仓证明它被消费。不要据此发明宿主 API。
:::

## 相关页面

- [模块系统](#doc:languagebasics/modules#)——依赖图、源码依赖、导入导出
- [编译流程](#doc:compiler/pipeline#)——`_module_load_` 在哪一阶段合成
- [编译期规则](#doc:compiler/compilationrules#)——顶层可见性与常量检查
- [符号命名规则](#doc:compiler/buildrules#)——`_module_load_` 的裸名导出与其他 mangle
