# 语法糖脱糖细节

:::info
本篇是[语法糖总览](#doc:languagebasics/syntaxsugar#)的编译器侧 companion：只讲"糖在编译器里怎么变成 AST / IR 砖块"。语言用法与等效写法请回教程页；流水线阶段编号见[编译流水线](#doc:compiler/pipeline#)。
:::

## 脱糖总表

下表按"糖 / 脱糖后 AST / IR 形态 / 所在阶段 / 注意事项"列出全部语法糖。所有"等效写法"都是**编译器内部产物**，不是源码里可手写的形态。

| 糖 | 脱糖后 AST / IR 形态 | 阶段 | 注意事项 |
|---|---|---|---|
| 大数 | `N` → BigInteger（`byte_arr_t`：varint 长度 + 数据）；`M` → BigDecimal（`string_t`） | AST EarlyLowering | 编译期检查字面量是否超范围，否则编译错误；运行期解析；编译期数组字面量要求大端序元素 |
| 数组字面量 | 常量型 → rodata 数组 + `new Array<T>(n)` + `__niuuu_memory_copy(a.data(), rodata, sizeof(T)*n)`；`Array<const int>` → `Array.wrap_ref(...)`；运行期 → `new Array<T>(n)` + `arr[i]=expr` | AST EarlyLowering / AST Lowering | 含对象引用必然走运行期；空 / 异构按 LUB 推断，空字面量默认 `Object[]`；元素宽度按实际类型算，与索引步长一致；超大数组走段文件插入 |
| 数组类型别名 `T[]` | 去糖成 `Array<T>`（标准库模板类） | AST Lowering / S2 类型归一 | IR 无 `Array` 特判；`int[] ≡ Array<int32>` 属重载精确匹配级；单态化后 `Box[]` 不能赋给 `IBox[]` |
| 可变参数 | 形参 `int...` → `Array<int>`；调用 `f(1,2,3)` → `f([1,2,3])`（`ArrayLiteral.elemTypeOverride` 固定元素类型） | S2 校验 + S2.7 `NiuUuSemanticVarArgLowering` | 只能最后一位、不能带默认值；不传实参 → 长度 0 数组；整数组转发不重新打包；固定参数重载永远优先（第 6 级垫底）；mangle 打 `[varg]`；struct 构造 / `this(...)` 打包 fail-closed |
| 默认参数值 | `f(1)` → `f(1, 7)`（把 `defVal` AST 追加进调用点实参表） | S2 `validateDefaultParameters` + IR `fillDefaultArgs` | 调用点求值；默认值只能在参数表尾部、不能引用形参；所有调用入口都要接（自由函数 / 方法 / `new` / `T()` / struct 构造 / `this(...)`），少一处即静默垃圾值；跨模块追加的是声明模块的 AST 节点 |
| 简写 `new` | `new(20)` / `new Box<>(20)` → 按期望类型补全成 `new Box<int>(20)` | AST（期望类型传播） | 左侧是接口时 `new(20)` 编译错误；多种参数类型均匹配 → 歧义编译错误 |
| 结构体字段展开 | `struct ABCD { ...A; ...BC; ... }` → 把源 struct 的 public 字段按名复制进目标声明 | S1 `resolveStructExpansions` | 只展开默认 public 字段；同名字段冲突编译错误；常量折叠 pass 排在展开之后 |
| 结构体字面量 | `T{...a, ...b, c:1}` → `var __st: T;` + 逐字段赋值；`...src` 先求值到临时 struct 再按源 public 字段逐个写 | S2.6 | 目标没有该字段 / 同名字段重复 = 编译错误；未写字段用局部 struct 默认初始化；源与目标都必须是 struct |
| 模式匹配 `match` | `var __match = subject;` + 按 case 顺序的嵌套 `if/else`；带 guard 的 case 先在分支块里 `var val = __match;` 再判 guard | S2.6 `hoistMatch` | 表达式形态必须有 `default`，语句形态可省略；结果类型同型取同型、数值取较宽、混合值 / 引用取 `Object`（分支自动装箱）；动态表达式不生成跳表 |
| for-each | 数组 → 索引 `for`；有 `begin()/end()` → 迭代器 `for`；`Iterable` → `iterator()/hasNext()/next()` | S2.5 `NiuUuSemanticForeachLowering`（S2 后、S3 前） | 只产出既有 AST 节点，S3 / S4 / S5 / IR 零改动；循环变量有独立作用域；循环变量默认拷贝 / retain |
| 三元 | `cond ? a : b` → `var __teN: T; if (cond) __teN = b; else __teN = c;`；嵌套先递归 hoist 到前置语句 | S2.6 `NiuUuSemanticTernaryLowering` | 合成 `Identifier` 要手挂 `resolvedType`；`TRY_STMT` 三个块必须就地降级（否则离开 catch/finally 作用域）；字段初始化器 / 构造初始化列表 / 枚举成员里出现三元直接报错 |
| 闭包 / lambda | 无捕获 → 普通函数 / 函数指针；有捕获 → 匿名结构体 + 创建函数（值捕获即拷贝、对象引用 retain） | AST EarlyLowering `lowerClosure` | 合成声明必须 `root.nodes.addAll`；不能给合成节点设 `new Modifier("public")`（序列化失败导致整文件丢弃）；临时名用 `__clotmp<唯一后缀>`；闭包结构体文件私有 |
| 字符串字面量 | `"hello"` → rodata 中的 `string_t` 绝对偏移 + `new String(_str, StringEncoding.UTF8)` | AST Lowering（字面量物化） | IR 见到裸字符串字面量是硬错误；`String` 只存码点，`length` 是码点长度（空引用为 -1）；`string_t` 大端存储，`0xffff` 表示 null |
| 字符串 `+` / `*` | → `operator+` / `operator*` 全局运算符重载（标准库 `StringBuilder` 实现） | S3.2 `NiuUuASTOperatorLowering` | 不是编译器拼接特判；IR 对二元运算只按"左操作数类型有 `operator<op>` → 方法调用"生成；`*` 走 `StringBuilder.repeat` |
| 模板字符串 | `` `a${x}b` `` → `new StringBuilder().append("a").append(String.valueOf(x)).append("b").toString()` | AST Lowering | 非字面量片段经 `String.valueOf(expr)` 转字符串；本质仍是 StringBuilder 链 |
| 安全访问 `?.` | `obj?.a` → null 判断三元（如 `obj == null ? null : (obj.a == null ? null : obj.a.b)`）；`[]` 维度可带越界检查，只读不写 | S2 校验接收者 + AST Lowering | 接收者只能是 class 对象或原始指针；struct / enum / 值类型 / `T&` 报错；`boxed == null` 是引用比较不拆箱 |
| 安全拆箱 fallback（\|\|） | `boxed \|\| -1` → `var __nz: LeftType = X; (__nz == null) ? fallback : __nz`（`?.` 链则直接把 null 分支换成 fallback） | S2.6 `hoistFallback` | 只判 null：0 / false / 空串都不触发；`Boolean` 的 `\|\|` 仍是逻辑或；X 只求值一次；赋值目标按声明类型适配（可隐式拆箱） |
| 正则字面量 | `/expr/g` → `new Pattern("expr", "g")` | AST Lowering | 字面量实参必须先物化成 `new String(rodata, UTF8)`，否则 IR 硬错误 |
| 异步 | `async fn f()` → `fn f()`；`await f()` → `AsyncTask.getGlobalPool().post(f).get()`；`async("Pool")` → `AsyncTask.getPool("Pool").post(f).get()` | AST Lowering | 依赖标准库 `AsyncTask` 任务池 / Future；编译器只生成普通调用，不认识 async 语法节点 |
| JSON 字面量 | `{a:1, b:[1,2]}` → `new JSONObject()` + `put(...)`；内层数组 `new JSONArray()` + `add(...)` | AST Lowering | 最外层仅对象字面量；键与实参字面量都要先物化；深度依赖标准库，IR 不能认识 JSON 类型 |
| 顶层语句 | 本项目所有源文件的顶层语句 / 裸块 → 唯一合成 `public fn _module_load_(){...}` 并导出；可折叠常量留静态初值，折不出的初始化器摘进函数体 | S6 `NiuUuModuleLoadLowering` | 规范给的展开形是 lowering 产物、不是可写源码；IR 零特判（`visitRoot` 遇可执行语句直接硬错误）；多文件按 `sourceName` 升序合并并用 `CodeBlock.sourceName` 切 `currentSource`；取地址不折叠；返回 `void`；导出由链接器补裸名 `_module_load_` |
| 栈上数组 | `var a: int[32];` → `var _a: int* = cast<int*>(__niuuu_stack_allocate(sizeof(int)*32)); var a: Array<int> = Array.wrap_ref<int>(_a, 32);` | AST Lowering + codegen 帧槽 | 大小必须编译期可知；只存平凡可拷贝类型，不调析构、不能被闭包捕获；`IRAlloc` 的 dest 必须是帧槽名（`%l_`），用 `newTemp()`（`%t`）会变成堆分配并泄漏 |
| `newraw` / `delete` | `newraw T[n]` → `operator_new_array<T>(width*n, n)`；`delete[] p` → `operator_delete_array<T>(p)`；`newraw MyClass()` → 对象头位置的 `long` | S6.3 `AllocatorLowering` | 数组长度写在指针前 8 字节；零填充由标准库分配器用 `__niuuu_memory_set` 完成（VM 堆是 0xCC 毒值）；分配器沿 `TypeSymbol.interfaces` 广度优先查表，IR 只看到普通 `FUNC_CALL`；对象头三槽 + 字段清零 + 构造调用全由 AST 生成 |
| 运算符重载 | `a + b` → `a.operator+(b)`（成员优先）或 `operator+(a, b)`（全局）；`a += b` → `a = operator+(a, b)`；`arr[i]` → `*(arr.operator[](i))` | S3.2 `NiuUuASTOperatorLowering` + S6.1 补跑 | `operator[]` 强制成员且返回 `T&`，显式解引用后 IR 只见 `*p`；`&&`/`\|\|`、`instanceof`、`x == null`、指针算术跳过；IR 侧 31 处解析代码已删（C-135），漏降级由 `NiuUuASTToIRChecker` + IR fail-closed 两道防线拦住 |
| 显式转换 `cast<T>` | `cast<T>(e)` → `__niuuu_cast(TYPE_INFO(T), e)`（类型算子携带 `ptrDepth`） | S6.4 `NiuUuASTCastLowering` | 必须排在 S6.2 ARC / S6.3 分配器之后（它们自己也会生成 cast）；IR 5 个分派点按内建名识别；模板函数声明本体 `FUNC_DECL` 也要从 root 摘掉；不能把 `cast<T>(x).f` 的字段偏移按目标类型算 |
| ARC | 复制即 retain（借用右值进 `__arc_rhs_N`，store 后才 retain）；退出作用域即 release（块尾 LIFO / return / throw / break / continue / 赋值杀旧 `__arc_old_N`） | S6.2 `ArcLowering` + S6.5 `ArcOwnership` | retain = `[obj+0]` 原子 +1；release = `__rel$obj`（判空 → 计数 -1 → 归零按**实际类型**经 VTable 隐藏槽派发析构 → 释放字段 → free）；`releasePair` 置 null 保证异常路径幂等；对象头内建展开成普通指针加法；禁止 `__niuuu_release` 等高级内建留在 IR，当前仍有机械清理 / 异常展开在 IR 侧 |
| 类型别名 | `typealias VectorF = Vector<float>;` → 类型解析时展开为底层类型（`TypeTraits.resolve`） | S1 / S2 / S3（类型解析与单态化） | 两侧都是类型语法；显式实例化会触发单态化；符号可 `export` 给其他模块；函数别名同文件可见；注意常量折叠与类型判定都要做别名展开 |

## 架构红线

:::warning
流水线职责固定：**Parser（留糖）→ Semantic（绑类型）→ AST Lowering（去糖，重点战场）→ IR（只搬砖）**。所有"类特判"语义降级只能发生在 AST Lowering：字符串 `+`、模板字符串、闭包、`async/await`、`?.`、`match`、`...` 展开、运算符、cast、ARC、分配器都在这里砸成低级节点。这个阶段结束后，AST 里不应再有"模板字符串 / 闭包 / 安全访问链 / 类型声明节点"这类高级概念。
:::

- **IR 不认识任何标准库类名**，只认识 `__niuuu_*` 内建名、字面量、标量运算、内存读写、调用与跳转。IR 才能被独立优化，也才能将来喂给 LLVM / 机器码后端；标准库重写一次编译器不该跟着改。
- **确实必须在 IR 里出现类型信息时**走映射表 / 常量（`CodeUtil.isPrimitiveType`、装箱拆箱表、`stackArrayLens`），不准在逻辑里写死 `if (className == "String")`。
- **字面量必须在 Lowering 物化**：JSON 键、正则实参、构造实参都踩过——IR 的 `materializeStringLiteralArgs` 见到裸字面量是硬错误，不倒逼就在 IR 里加 String 特判。
- **两道防线**：`NiuUuASTToIRChecker` 在 IR 入口做 AST 前置检查（发现类型上有 `operator<op>` 却没改写成调用就报错）；IR 生成器遇到引用类型参与内建运算 / 非 `T*` 下标等形态直接 fail-closed。改 IR 前先问：这段判断是不是在按标准库类名分支？能不能在 Lowering 生成等价调用？

## 编译器内建分类

编译器内建以 `__niuuu_` 开头，固定且不属于标准库，按符号表 `IntrinsicTag` 分两波处理：

| 类别 | 内建 | 处理方式 |
|---|---|---|
| AST_EVAL（就地替换） | `sizeof` / `is_trivially_copyable` / `is_trivial` / `is_obj_ref` / `has_destructor` / `is_plain_old_data` / `has_native` / `current_source_name` | 编译期求值、常量折叠与死分支消除；对象头指针内建（`strong_ref` / `weak_ref` / `class_meta`）展开为普通指针加法 `cast<int64*>(obj) + 0/1`、`cast<byte*>(obj) + 16` |
| IR_EMIT（普通 `FUNC_CALL` → VM 原生指令） | `memory_copy` / `memory_move` / `memory_allocate` / `memory_free` / `memory_set` / `atomic_add` / `atomic_compare_and_exchange` / `stack_allocate` / `fma` / `sqrt` / `retain` | 发射指令级调用，不产生高级 AST 节点；`memory_set` → `IRMemSet` → `VM_MEMORY_SET`，`retain` → 判空 + `atomic_add(val+0, 1)` |

:::warning
`__niuuu_release` / `__niuuu_ref_count` / `__niuuu_weak_release` / `__niuuu_object_clone` 这类"复合动作"内建不属于规范清单：它们等于把 ARC / 对象布局 / 析构逻辑硬塞给 IR，目标产物是由规范内建组成的原子操作树。`ASTType` 里禁止新增 `LOW_LEVEL_OP` / `RETAIN` / `RELEASE` 等黑盒节点。另外 `__niuuu_is_obj_ref` / `__niuuu_has_destructor` 的编译期求值不在语义主链，而在 IR 发射模板实例体时由 `lowerLate` 补做（模板本体里 `T` 未具体化）。
:::

内建清单与用法见[原生函数与编译器内建](#doc:languagebasics/nativefunctions#)，Unsafe 侧的使用见[不安全操作与原始指针](#doc:compiler/unsafe#)。
