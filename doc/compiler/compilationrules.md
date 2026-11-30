# 编译期规则

Mala 语言的核心原则是：**默认安全，危险显式；文档里没写的行为默认编译错误，禁止静默降级导致后续未定义行为**。本篇是"什么能写、什么必须报错"的总表。流水线怎么跑见[编译流程](#doc:compiler/pipeline#)，符号怎么命名见[符号命名规则](#doc:compiler/buildrules#)。

## fail-closed：未写明 = 编译错误

编译器在每一层都按这个口径实现（C-182 集中清理过一轮）：

- **IR**：字段偏移查不到不再兜底 `24`；静态字段字面量解析失败不再写 `0`；`flatAddr` 偏移解析失败不再 `+0`；未知一元运算符不再退化成 `MOVE`。IR **不认识标准库类名**，字符串拼接必须在 AST Lowering 降级，残留的高级节点由 `NiuUuASTToIRChecker` 拦下。
- **语义**：类型校验不再用 `import *` 通用放行；省略返回类型一律 `void`，不根据 return 表达式猜类型。
- **链接**：外部类型实现缺失不再"警告 + VTable 槽填 0"；常量求值失败不再静默写 0；接口槽只知参数个数时不再随便取第一个同名重载。
- **工程**：依赖摘要缺失不再跳过；非法 `dependencies` / `repositories` 条目报错。

一句话：**宁可编译不过，也不生成"能跑但语义不对"的产物**。

## 可见性

### 顶层声明

```mala
var a: int;            // 仅本源文件可见
public var b: int;     // 项目级可见（项目内唯一名称）
fn f() {}              // 仅本源文件可见
public fn g() {}       // 项目级可见
class A {}             // 仅本源文件可见
public class B {}      // 项目级可见
```

- `public` = 项目级；没有 `public` = 本文件全局符号。
- 本文件的全局符号可以**遮蔽**项目级 public 符号，编译器弹**警告**。
- 同一源文件中不能声明两个同名全局符号；项目内不能出现两个同名 public 全局符号。
- `public` **不是** `export`：跨模块只看导出表，见[模块系统](#doc:languagebasics/modules#)。
- 顶层可见性检查在 S1 建符号、S2 校验；mangle 名称随 public 变化（`名字@源文件`），字节码结构不变。

### 成员

| 类型 | 默认可见性 | 说明 |
|---|---|---|
| `class` 字段 / 方法 / 构造 | `private` | 可显式 `public`；跨类访问 private 是编译错误 |
| `struct` 成员 | `public` | 可显式 `private` |
| `interface` / `enum` 成员 | `public` | 不能是 private；实现接口的 `override` 方法自动 public |
| 析构函数 | `public` 且无参 | parser 拒绝 `private ~X()` 和带参析构 |

没有 `protected`、没有内部类。构造函数默认本源文件可见，要跨文件用 `public` 修饰。

## 返回路径

- 声明了非 `void` 返回类型的函数，**所有执行路径**都必须 `return` 或 `throw`；存在"走到函数末尾"的路径 = 编译错误（`找不到有效的返回路径`）。
- 判定为"必返回"的形态：`return` / `throw`；块内任一语句必返回；`if/else` 两分支都必返回；`while(true)` / `for(;;)` 且体内没有跳出本层的 `break`；`try` 的 `finally` 必返回，或 `try` 与**每个** catch 都必返回。
- 不检查的对象：`void` 函数、构造 / 析构、无体声明（`native`、接口纯虚）、接口里的**默认虚方法**（允许空壳，等实现类覆盖）。
- 不写返回类型默认是 `void`，此时不得返回任何值，只允许纯 `return;`；返回类型必须与实际 return 表达式类型相符（C-181 把这条补到了成员方法和构造/析构上）。
- 未实现的库方法不要留空壳，写 `throw new RuntimeException("XXX 尚未实现")`：既满足返回路径，又让调用点立刻暴露。

```mala
fn bad(): int { if (true) { return 1; } } // 编译错误：缺 else
fn ok(): int { if (true) { return 1; } else { return 2; } }
fn nothing() { return 1; }                // 编译错误：void 不能带值
```

`throw` 在返回路径分析里算"必返回"，见[异常处理](#doc:languagebasics/exceptionhandling#)。

## 变量初始化器类型兼容

`var x: T = expr;` 的初始化器必须能赋给 `T`，判定复用函数重载那一套口径：

- 隐式允许：数值拓宽、装箱 / 拆箱、类 → 它实现的接口、`enum` ↔ 底层值、数组元素等价（`int[]` ≡ `Array<int>`）、`null` → 引用类型。
- **窄化必须显式 `cast<T>(x)`**；唯一例外是**值落在目标范围内的整型字面量**：

```mala
var b: byte = 12;      // OK：字面量在范围内
var i: int = 5L;       // OK：字面量窄化（5 落在 int 范围）
// var b2: byte = -12;     // 编译错误：-12 不是立即数
// var i2: int = longVar;  // 编译错误：变量窄化
// var s: String = 666;    // 编译错误：类型不相干
// var x: int = null;      // 编译错误：值类型不能为 null
```

- fail-open（有意放行，因为推不准而非兼容）：`auto` 推断、`T&` 借用别名、函数指针、作用域内有模板参数、空 / 异构数组字面量、含 null 分支的三元。
- 排查存量用 `MALA_VARINIT_SCAN=1`（只打印不报错）。类型系统见[数据类型](#doc:languagebasics/datatypes#)、[变量与常量](#doc:languagebasics/variablesandconstants#)、[类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 浮点上下文的整数除法

与 Java 的对应警告同形，但 Mala 是**编译错误**：

```mala
fn calculate(): double { return 5 / 2; }     // 编译错误
fn calculate1(): double { return 5.0 / 2; }  // OK：2.5

var a: float = 5 / 2;                       // 编译错误
var aa: float = 5.0f / 2;                   // OK：2.5
var bb: int = 5 / 2;                        // OK：整数上下文不拦
var ee: double = 5 * 5 / 2;                 // 编译错误：嵌套的整数除法同样拦
var z: double = intA / intB;                // 编译错误：操作数是变量也一样
```

- 三个落点：变量 / 字段初始化器、float 返回函数的 return 表达式、赋值 / 复合赋值右值。
- 上下文会穿过算术节点传播（`5*5/2` 里的 `/` 命中），不穿过调用实参、下标、显式 `cast`、比较 / 逻辑、lambda 体。
- 拦截原因：`5/2` 先算成整数 2，再按位重解释成浮点会得到 `0.000000`。排查用 `MALA_FLOATDIV_SCAN=1`。

## const：单次赋值 + 明确赋值

### 只能初始化一次

```mala
const c = 1;
// c = 2;                  // 编译错误：不能给常量赋值
const g = new Object();
// g = new Object();       // 编译错误
```

- `const` 的赋值（含 `=`、`+=`、`++` 等）在 S2 报错；`MALA_CONST_SCAN=1` 只打印不报错。
- **唯一例外**：`const` 字段在**自己类型的构造函数体**里赋值（std 的 `String.length` 等全靠这条）。初始值列表 `C(): v(7)` 不是赋值表达式，天然不受影响。
- 编译器为顶层延迟初始化注入的赋值带内部标记，不算"源码里重新赋值"。

### 明确赋值分析

每个构造函数的**每条可达路径**都必须给每个 `const` 实例字段赋值一次：

- 算已初始化：字段级初始化器、初始值列表、`v = ..` / `this.v = ..`。循环体内不算；复合赋值 / `++` 不算。
- `this(...)` 委托：本构造函数免责，被委托的那个单独检查。
- `if/else` 两分支取交集；无 `else` 视为未赋值；`while`/`for` 体内不算传播出来。
- `return` / `throw` / `break` / `continue` / `goto` 之后的路径不再要求。
- `static const` 必须有初始化器（值走编译期折叠）。
- 没有构造函数的类型、有 const 字段却没有初始化器 → 编译错误。

```mala
class C {
    public const v: int;
    C(bool b) {
        if (b) { this.v = 1; }       // 编译错误：else 路径没赋值
    }
}
```

排查用 `MALA_CONST_INIT_SCAN=1`。常量折叠细节见[编译流程](#doc:compiler/pipeline#)。

## 借用逃逸检查

借用 = 类型名加 `&`，可加在任何类型上；不触发 ARC，生命周期仍受编译期检查。

- 引用返回 `T` 发生一次 retain；借用返回 `T&` 不计数。
- 借用返回**只能 return 有持有者的 lvalue**（`this` / 成员 / 下标），不能返回 `new` 或函数调用结果，否则编译错误：

```mala
class Data {
    var v: int;
    fn getInner(): int& { return this.v; }   // OK
    // fn bad(): Data& { return new Data(); }   // 编译错误：借用会悬垂
}
```

- 借用 → 非借用（赋值 / 传参 / `var` 初始化）表示**读取借用值并拷贝到目标槽**：值类型拷贝，对象引用 retain。这是合法且常见的，不是错误。
- 唯一硬禁方向：借用目标 `T&` ← 返回**引用**（而非借用）的调用 / 临时对象。
- `T` / `T&` / `T*` 底层是同一串位，`cast<T*>(borrow)` 只换类型不改位；但 `cast<T&>(new T())` 仍会被借用逃逸检查拒绝。见[别名引用](#doc:objectoriented/referencealias#)、[对象生命周期](#doc:objectoriented/objectlifetime#)、[不安全操作](#doc:compiler/unsafe#)。

## 同作用域重复声明与遮蔽

- **同一作用域内两次声明同名变量 = 编译错误**（`Scope.declare()` 原先静默吞掉第二个，现在 S2 报 `同一作用域内重复声明变量 ...`）。只查当前层，内层遮蔽外层是合法的。
- 顶层文件私有符号**可以遮蔽**项目级 public 符号，但要弹警告；同文件不能有同名全局，项目内不能有同名 public 全局。
- 块结束后局部符号必须快照恢复，否则块内同名局部会残留并遮蔽外层 / 全局。

```mala
fn f() {
    var x = 1;
    // var x = 2;    // 编译错误：同作用域重复声明
    { var x = 3; }   // OK：内层遮蔽外层
}
```

## 类型引用校验

- 类型名必须能解析到真实类型；引用不存在的类型 / 静态成员（如 `Integer.MAX_VALUE` 实际不存在时）报编译错误，不能到运行期读 0。
- 不再用 `import *` 做通用放行：依赖导出的类型已注册，必须命中真实符号。
- 显式 `cast<T>(x)` 的目标类型也会校验；省略返回类型的函数不会被"猜"成 int / double。
- 模板约束在实例化时校验：`fn f<T: SomeInterface>(v: T)` 的类型实参不满足约束 → 编译错误。

## 构造函数调用校验

- `new T(args)` / `T(args)` 必须匹配真实构造函数：先按 `[必填个数, 总个数]` 过滤（有默认值的形参算可选），再按类型打分；个数或类型对不上 → 编译错误并列出可用签名。
- **接口不能实例化**（根类型 `Object` 例外）；`enum` / `typealias` 不参与构造校验。
- 校验带 wildcard 放行：字面量实参、推不出类型（`null` / `auto`）、形参含所属类型的模板参数、裸模板类型名——避免对泛型误报。精确裁决在 IR 阶段做。
- 初始值列表里的名字必须是本类型真实存在的**实例字段**；写成静态字段或不存在字段都是编译错误（C-42，旧实现会兜底到偏移 24 静默覆盖别的字段）。
- 默认参数值在**调用点**补齐：只能在参数表尾部、不能引用本函数形参；少必填形参 → 无匹配重载。见[函数](#doc:languagebasics/functions#)。

```mala
class Box { Box(x: int) {} }
// new Box(1, 2);   // 编译错误：没有 Box(int,int)
```

## 运算符声明校验

- 只能重载 **lexer 已定义的运算符**（`[] () ~ ! ++ -- + - * / % << >> >>> < <= > >= == != & ^ | && ||`），不能发明新运算符。
- `operator[]` **强制为成员**（实例、非 static）；模块级 `operator[]` 编译错误。
- `operator=` 由编译器固化（先 retain 新值再 release 旧值），用户不能自己写 `operator=` 及复合赋值。
- 推荐全局重载（左侧为 null 时不用先解引用），成员重载优先、模块级兜底。
- `&&` / `||` 短路、`instanceof`、`x == null` / `x != null`、指针算术都不查重载表。见[运算符重载](#doc:languagebasics/operators#)。

## 刻意 fail-open 的边界（不要改成报错）

以下是**有意保留**的放行，不是遗留 bug（C-182）：

- 多轮成员绑定只在 `finalPass` 报错；
- 模板体内泛型引用提前返回 null（合法延迟到实例化）；
- S2 推不出调用返回类型时的兜底（早于单态化，改报错会破坏合法泛型）；
- ARC 引用默认按 `Object` 的保守过近似（避免误插 retain 造成双重释放）；
- 优化器不匹配就跳过；
- LSP 不完整文本兜底（规范明确要求）；
- `.dbg` 调试信息缺项返回 null。

> 已知遗留：异构数组字面量（如 `[1, 2, Vec2()]`）规范规定编译错误，但 parser 阶段就把它降级成 `new Array<Object>(...)`，S2 已看不到 `LITERAL_ARRAY` 节点，要正确拦截需跨阶段传递降级来源。

## 排查开关

| 开关 | 用途 |
|---|---|
| `MALA_VARINIT_SCAN=1` | 初始化器类型不兼容（只打印） |
| `MALA_FLOATDIV_SCAN=1` | 浮点上下文整数除法（只打印） |
| `MALA_CONST_SCAN=1` | const 再赋值（只打印） |
| `MALA_CONST_INIT_SCAN=1` | const 字段明确赋值（只打印） |
| `MALA_IR_AUDIT=1` / `MALA_OP_SCAN=1` / `MALA_MONO_SCAN=1` | 检查是否有该在 AST 降级却漏到 IR 的操作 |
| `arc.pass=0` / `mala.mono.disable` / `mala.class_spec.disable` | 二分定位 ARC / 单态化 / 类具体化问题 |

完整列表见[编译流程](#doc:compiler/pipeline#)。
