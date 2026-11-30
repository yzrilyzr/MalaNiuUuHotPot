# 标准库概览

Mala 标准库（MalaStd）是**普通 Mala 源码项目**，不是一个内建的黑盒。标准库自身也遵守普通项目的可见性 / 依赖 / 导出规则（见[模块系统](#doc:languagebasics/modules#)与[语法糖总览](#doc:languagebasics/syntaxsugar#)）。语法糖所用的标准库名字由项目配置中的翻译词典决定，详见[编译配置](#doc:languagebasics/compilationconfig#)。

## stdTranslate：语法糖到标准库的翻译词典

`MalaStd/std.properties` 定义项目名称使用的语法糖目标，例如数组类名 `class.array.name=SharedArray` 等；项目 `mala.json` 的 `stdTranslate` 指向它。

- 编译器与 LSP 通过 `CodeUtil.stdStr/stdObj`、`dict.req(...)`、`CLS_ARRAY()` 等接口取名字，**不硬编码标准库类名**（快照 S.7）。
- 因此语法糖的**形态**是编译器规定的，但标准库的**具体名字**由词典决定——换一套标准库实现不需要改编译器。
- `autoImport: true` 的依赖（标准库通常如此）**等同于已预导入**：不用写 `import` 就能用其导出符号；显式 `import { X } from std` 也可以。详见[编译配置](#doc:languagebasics/compilationconfig#)与[模块系统](#doc:languagebasics/modules#)。

## lang：语言基础库

| 类型 | 角色 |
|---|---|
| `class String` | 表面不可变、写时复制（COW）；完全源码实现，内部数据是 `Array<int>`；长度属性 `public const length: int;` |
| `class Array<T>` | 表面是引用类型，大小不可变、元素可变；内部是 `T*` 原始指针；长度属性 `public const length: int;` |
| `class System` | 系统级入口，例如数组拷贝 `System.arraycopy<T>` |
| `class WeakRef<T>` | 弱引用：强引用归零后 `get()` 返回 null |
| `class Arrays` | 数组工具（填充、复制等） |

`T[]` 只是 `Array<T>` 的语法别名，`Array<T>` 是标准库模板类，**编译器不对它做特判**；`SharedArray<T>` 的实现要点（内部裸指针、`wrap` / `wrap_ref`、`operator[]` 不越界检查、`at()` 才检查）见快照 S.7。细节见[数组](#doc:objectoriented/arrays#)、[字符串](#doc:objectoriented/strings#)、[弱引用](#doc:objectoriented/weakreference#)。

## collections：容器库

接口：

- `interface Collection<T>`
- `interface List<T>`
- `interface Deque<T>`
- `interface Map<K, V>`

实现与辅助类：

- `class ArrayList<T>` / `class LinkedList<T>`
- `class HashMap<K, V>` / `class LinkedHashMap<K, V>`
- `class HashSet<T>`
- `class JSONObject` / `class JSONArray`

`JSONObject` 内部本质是 `LinkedHashMap<String, Object>`，`JSONArray` 内部是 `ArrayList<Object>`；JSON 对象字面量会降级成它们的构造与 `put` / `add` 调用，见[JSON 字面量](#doc:languagebasics/json#)。容器接口走虚分派；接口槽签名带形参类型，别把同名的不同重载合并。

## malaruntime（cccccccc / 烫烫）：native 运行时层

这是 CRT 风格的 **native 接口层**，名字统一以 `_cccccccc_` 开头，实现由宿主提供，声明形式就是[原生函数](#doc:languagebasics/nativefunctions#)：

```mala
native fn _cccccccc_spawn_thread(stackSize: int): int;
native fn _cccccccc_file_open(path: byte*, len: int): long;
native fn _cccccccc_socket_open(): long;
native fn _cccccccc_stdout_write(arr: byte*, len: int);
native fn _cccccccc_stderr_write(arr: byte*, len: int);
native fn _cccccccc_stdin_read(arr: byte*, len: int): int;
native fn _cccccccc_memcpy(dst: byte*, src: byte*, len: int);
native fn _cccccccc_math_sin(val: double): double;
```

覆盖线程、文件、socket、stdout/stderr/stdin、内存复制与数学函数等。调用约定见 [HotPotVM ABI](#doc:compiler/abi#)；native 函数表来源见[编译配置](#doc:languagebasics/compilationconfig#)。

## 使用建议

- 打印、字符串拼接、正则、JSON、`async/await`、可变参数等都是语法糖，按[语法糖总览](#doc:languagebasics/syntaxsugar#)理解它们降级后的调用目标，直接查对应标准库源码看签名。
- 自定义标准库时，只要按翻译词典里约定的名字与形态提供实现即可，不需要改动语言或教程里的写法。
- ARC 与异常等语义由编译器统一插入，不靠标准库按类名分支实现。
