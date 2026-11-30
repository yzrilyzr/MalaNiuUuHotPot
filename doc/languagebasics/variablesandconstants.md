# 变量与常量

Mala 用 `var` 声明可重新赋值的槽位，用 `const` 声明只能初始化一次的槽位。变量可以是局部变量、顶层全局变量或类型字段；它们的类型可以显式写出，也可以按拓宽规则推断。**显式类型的初始化器必须能赋给声明类型，否则编译错误**，不会静默截断或错误装箱。

## 基本声明与类型推断

```mala
var a: int;              // 未初始化：数值为 0，引用为 null
var b = 10;              // 推断为 int
var c: bool = true;

const PI: double = 3.14; // 常量必须能确定初始值
const MAX: int = 100;
```

没有显式类型时，编译器按**数值拓宽**推断：

```mala
var a1 = 1 + 2;                          // int
var a2 = 1 + cast<byte>(2);              // int
var a3 = cast<byte>(1) + cast<byte>(2);  // byte
var a4 = 1 + 2.0;                        // double
var b  = 1 + 2.0f;                       // float
var c  = 1 + 2L;                         // long
var d  = 1 + 2.0 + 3L;                   // double
```

## 显式类型的初始化器兼容性

写**显式类型**时，初始化器必须能赋给声明类型：

- **隐式允许**：数值拓宽、装箱 / 拆箱、类 → 它实现的接口、`enum` ↔ 底层值、数组元素等价（`int[]` ≡ `Array<int>`）、`null` → 引用类型。
- **窄化必须显式** `cast<T>(x)`；唯一例外是**值落在目标范围内的裸整型字面量**：
  `var b: byte = 12;`、`var i: int = 5L;` 合法，而 `-12`（取负不是立即数）不合法。
- **值类型**（数值 / bool / struct / 底层为原始类型的 enum）**不能用 null 初始化**。

反例（全部编译错误）：

```mala
// var s: String = 666;      // 整数不能当 String 指针
// var i: int = longVar;     // 变量窄化必须 cast<int>(longVar)
// var x: int = null;        // 值类型不能为 null
// var b: byte = 1000;       // 整型字面量越界
```

完整转换规则见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 顶层变量、可见性与顶层代码块

顶层 `public` 符号是项目级全局符号，非 `public` 符号只在本源文件可见：

```mala
var x: int;              // 本文件可见，全局可写
const y: int;            // 本文件可见，全局只读

public var xx: int;      // 项目可见，项目内只能有唯一名称
public const yy: int;    // 项目可见，项目内只能有唯一名称
```

- 本源文件的全局符号可以遮蔽项目级 `public` 符号（给出警告）；同一文件不能声明两个同名全局符号。
- 可见性修饰符**不用于控制模块导出**；一个符号能否被其他项目使用，只看源项目是否 `export`。见 [模块与导入导出](#doc:languagebasics/modules#)。
- 顶层代码块在模块加载时执行一次，作用域隔离，各块之间互不影响：

```mala
{
  var a = 1;
  print(a);
}
```

## 常量的初始化与折叠

顶层常量一经初始化就不再改变。能在编译期算出值的常量直接就是那个常量值；不能在编译期算出（例如 `new Object()`、函数调用、字符串对象构造、取地址）的常量，在模块加载时完成初始化，此后不再变化。

**常量折叠**遵循以下规则：

- 只对**整数结果**折叠（`bool` 按 1 / 0 参与）；浮点结果不折。
- 操作数都是常量，且运算为算术 / 比较 / 逻辑 / 三元；引用其它常量时该常量必须已有值（允许多轮迭代，解决前向引用）。
- **取地址不折叠**：`&d + 5`、`&f` 的地址要到运行期才知道。

可立即得到值的例子：

```mala
const a = 1;
const b = a + 1;   // a 是常量，可以折叠
const c = -1;      // 一元负号也是常量表达式
const d = null;
struct St{
  var a: int = 0;
}
const e: St;       // 字段默认值都是常量，能在编译期算出
```

必须等到加载时初始化的例子：

```mala
const a: Object = new Object();
const b: String = "test";        // 字符串会构造 String 对象
fn test(): int{ return 1 + 2; }
const c: int = test();           // 有函数调用
const d = 1;
const e: int* = &d + 5;          // 取地址不折叠
var f = 6;
const g = &f;                    // 变量地址不折叠
```

顶层语句也是语法糖——能在编译期算出的部分直接就是常量值，其余在加载时执行。源码与等效的普通 Mala 写法：

```mala
// 源码
print("Hello World!");
var a = 1 + 1;
const f = 1;
const i = f + 6;
```

```mala
// 等效写法
print("Hello World!");
var a = 2;
const f = 1;
const i = 7;
```

多源文件项目中顶层语句按源码名升序依次执行。静态常量 / `enum` 成员同样要求编译期能算出值，折不出来一律编译错误。

## const 的单赋值规则

`const` 保证值一旦初始化就不能再改变。

- 局部 / 顶层 `const` 必须初始化，之后不能再赋值：`=`、复合赋值、`++` / `--` 命中常量标识符直接**编译错误**。
- **唯一例外**：`const` **字段**在自己的类型的构造函数体里赋值——这是它唯一的初始化路径（否则标准库的 `String.length`、`Array.arr` 无法合法初始化）。析构函数、普通方法、别的类型的构造函数里赋值都报错。
- `const` 字段还要做**明确赋值分析**：每个构造函数的每条可达路径都必须给每个 `const` 实例字段赋一次值。

```mala
class Data{
  public const length: int;
  Data(len: int){ length = len; }   // 合法：自己的构造函数
  // fn bad(){ length = 1; }        // 编译错误：不是本类型的构造函数
}
```

## const / mutable 的完整语义

| 场景 | 语义 |
|---|---|
| 顶层 `const` | 全局不可变常量 |
| `const` 实例字段 | 必须有初始化路径，做"明确赋值分析" |
| `const` 静态成员 | 全局不可变常量 |
| `const` 成员方法 | 调用期间承诺不修改本对象状态；需要修改的字段用 `mutable` 修饰（如懒加载缓存） |
| 局部 `const` | 必须初始化且后续不能被赋值 |
| `const` 修饰类型 | 该类型拥有的内存只读，只能调用 `const` 方法；若该方法返回借用，借用的内容也不可写 |

```mala
class Data{
  var v: int;
  const fn get(): int{ return v; }
  fn set(x: int){ this.v = x; }

  const fn borrowConst(): const int&{ return v; } // 不改状态，返回的借用只读
  // const fn bad(): int&{ return v; }             // 编译错误：const 方法不能返回可写借用
  fn borrowMutable(): int&{ return v; }            // "借你用用"
}

const data1 = new Data();
data1.set(5);          // 合法：data1 槽不可重绑，但对象成员可变

const data2: const Data = new Data();
// data2.set(5);       // 编译错误：data2 指向的对象只读

var data3: const Data = new Data();
data3 = new Data();    // 合法：槽位可重绑
// data3.set(5);       // 编译错误：对象只读

var borrow: const int& = data3.borrowConst();
// borrow = 0;         // 编译错误：const int& 不可写
```

### 修饰符表

下表"符号修饰"指声明槽位的 `var` / `const`，"类型修饰"指紧跟类型的 `const`。借用 `T&` 没有"重绑定"语义（C++ 引用不能改绑），但**透过借用写穿**（`v = e`）按引用赋值处理：先保新后杀旧。

| 写作（含 `=` 的必须初始化） | 符号修饰 | 类型修饰 | 指向内容 | 槽位可重绑定 | 意义 |
|---|---|---|---|---|---|
| `var a: T*` | var | 无 | 读写 | 可以 | 可重绑可读写指针槽位 |
| `const a: T* = ` | const | 无 | 读写 | 不可 | 不可重绑可读写指针槽位 |
| `var a: const T*` | var | const | 只读 | 可以 | 可重绑只读指针槽位 |
| `const a: const T* = ` | const | const | 只读 | 不可 | 不可重绑只读指针槽位 |
| `var a: T& =` | var | 无 | 读写 | 没有该语义 | 不可重绑读写借用 |
| `const a: T& = ` | const | 无 | 读写 | 没有该语义 | 不可重绑读写借用（不推荐） |
| `var a: const T& =` | var | const | 只读 | 没有该语义 | 不可重绑只读借用（不推荐） |
| `const a: const T& = ` | const | const | 只读 | 没有该语义 | 不可重绑只读借用 |
| `var a: int =` | var | 无 | - | 可以 | 读写值槽位 |
| `const a: int = ` | const | 无 | - | 不可 | 只读值槽位 |
| `var a: const int =` | var | const | - | - | 编译错误（立即数不含读写属性） |
| `const a: const int = ` | const | const | - | - | 编译错误（立即数不含读写属性） |
| `var a: Struct =` | var | 无 | 读写 | 可以 | 读写结构体的可重绑值槽位 |
| `const a: Struct = ` | const | 无 | 读写 | 不可 | 读写结构体的不可重绑值槽位 |
| `var a: const Struct =` | var | const | 只读 | 可以 | 只读结构体的可重绑值槽位 |
| `const a: const Struct = ` | const | const | 只读 | 不可 | 只读结构体的不可重绑值槽位 |
| `var a: Object =` | var | 无 | 读写 | 可以 | 读写对象的可重绑引用槽位 |
| `const a: Object = ` | const | 无 | 读写 | 不可 | 读写对象的不可重绑引用槽位 |
| `var a: const Object =` | var | const | 只读 | 可以 | 只读对象的可重绑引用槽位 |
| `const a: const Object = ` | const | const | 只读 | 不可 | 只读对象的不可重绑引用槽位 |

**一句话总结**：`const` 修饰紧跟其后的对象，`var` / `const` 是声明且修饰**槽位或借用**。

只读内容绑定到可写目标是编译错误：

```mala
const cVal = 0;
// var cBor: int& = cVal;    // 编译错误：只读借用绑定到读写借用
// var cPtr: int* = &cVal;   // 编译错误：只读指针绑定到读写指针
var cBor: const int& = cVal;
var cPtr: const int* = &cVal;
```

注意 `Array<const int>` 表示元素只读的视图，而 `const int[]` 是 `const Array<int>`（数组槽只读），两者不同。`const` 的读写属性要写在类型修饰位置。

## 结构体字段默认值

`struct` 不声明构造函数时，实例字段与全局变量默认初始化行为一样：数值为 0，引用为 null；字段有默认赋值的先按默认值初始化，构造函数可以读取或覆盖。顶层结构体全局变量的字段按各自的默认值初始化。

```mala
struct Vec2{
  var x: int = 1;
  var y: int = 5;
}
var v: Vec2;   // v.x = 1, v.y = 5
```

详见 [结构体](#doc:objectoriented/structs#) 与 [存储位置](#doc:languagebasics/storagelocations#)。
