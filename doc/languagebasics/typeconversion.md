# 类型转换与装箱拆箱

Mala 默认安全、显式：能隐式做的只有无损转换，窄化与重解释必须写 `cast<T>(...)`。`cast<T>(e)` 是一个显式的类型转换运算符，你可以把它理解成"我明确知道这里要在类型 `T` 的视角下使用 `e`"。

## 静态转换 cast<T>

除非你确切地知道自己在干什么，否则不要用 `cast`。它覆盖四类场景：

```mala
var a: int = cast<int>(10L);        // 窄化（显式）
var b: byte = cast<byte>(10);       // 窄化（显式）
var c: Animal = new Dog();
cast<Dog>(c).bark();                // 接口向下转型

var p: int& = s;
var raw: int* = cast<int*>(p);      // T / T& / T* 只换类型视图
var borrow: int& = cast<int&>(raw);
```

- **数值窄化**必须显式：`long → int`、`int → byte`、浮点 → 整数。
- **int ↔ 包装类**：`cast<Integer>(1)` 装箱生成一个包装对象，`cast<int>(integerVar)` 拆箱读取内部值。
- **接口向下转型**：`cast<Dog>(animal).bark()`。注意 `instanceof` 只判断、不窄化，判断后调用子类型成员仍要 `cast`（见下文）。
- **`T` / `T&` / `T*` 同比特**：三者是同一地址的不同视图，`cast` 只改变类型视图，不改变值本身。但不能从 `new T()` 这类无主临时量强转成借用（借用会悬空，编译错误）。

## 隐式转换清单

写**显式类型**的变量声明时，初始化器必须能赋给声明类型。以下隐式允许：

| 场景 | 例子 |
|---|---|
| 数值拓宽 | $\text{byte} \to \text{short} \to \text{int} \to \text{long} \to \text{float} \to \text{double}$（无损，按距离择近） |
| 装箱 / 拆箱 | `int → Integer`、`Integer → int` 等 |
| 类 → 它实现的接口 | `new Dog()` → `Animal` |
| `enum` ↔ 底层值 | `enum Flag: int` 的 `Flag.F2` 与 `666` 互转 |
| 数组元素等价 | `int[]` ≡ `Array<int>` |
| `null` → 引用类型 | `var d: String = null;` |
| 闭包 → 函数指针 | 仅无捕获 lambda / 普通全局 / 静态函数 |

窄化必须显式 `cast`。**唯一例外**：值落在目标范围内的**裸整型字面量**：

```mala
var b: byte = 12;      // OK：字面量且落在 byte 范围内
var i: int = 5L;       // OK：字面量且落在 int 范围内
var n = -12;
var b2: byte = n;      // 编译错误：变量窄化，且 -12 不是立即数
// var b3: byte = -12; // 编译错误：-12 是一元取负，不算裸字面量
// var x: int = null;  // 编译错误：值类型不能用 null 初始化
// var s: String = 666;// 编译错误：不能把 int 赋给 String
```

类型推断按拓宽进行：`var a = 1 + 2.0;` 是 `double`，`var b = 1 + cast<byte>(2);` 是 `int`。

## 装箱 / 拆箱映射表

| 原始类型 | 包装类 |
|---|---|
| `byte` | `Byte` |
| `short` | `Short` |
| `char` | `Character` |
| `int` | `Integer` |
| `long` | `Long` |
| `float` | `Float` |
| `double` | `Double` |

（`boolean` / `Boolean` 同理参与逻辑上下文。）

装箱会在堆上分配包装对象；拆箱读取其内部值。重载解析时**精确匹配 > 数值拓宽 > 引用子类型 > 装箱/拆箱 > 泛型 > 可变参数**，所以包装类参与重载时要显式 `cast` 才能选中：

```mala
fn myFunc(val: int){print(1);}
fn myFunc(val: long){print(2);}
fn myFunc(val: Integer){print(3);}
fn myFunc(val: Long){print(4);}

myFunc(1);                  // 1，最佳匹配
myFunc(1L);                 // 2，最佳匹配
myFunc(cast<Integer>(1));   // 3，最佳匹配
myFunc(cast<Long>(1L));     // 4，最佳匹配
// myFunc(cast<Long>(1));   // 编译错误：无法把 int 转成 Long（不能先拓宽再装箱）
```

`null` 的规则：有 `fn f(null)` 重载时精确命中它；没有时按引用子类型层级选，但两个互不兼容的引用重载并列（`f(String)` / `f(Integer)` 调 `f(null)`）是**歧义编译错误**，必须显式 `cast<String>(null)` 或声明更精确的重载。详见 [方法重载](#doc:objectoriented/methodoverloading#)。

## 安全拆箱：X || fallback

`||` 作 fallback 时**只判 null**：

```mala
var a: Integer = 1;
var b: int = a || -1;   // 1
a = null;
b = a || -1;            // -1
a = cast<Integer>(0);
b = a || -1;            // 0 —— 包装对象非 null，内部值是 0 也不触发 fallback
```

规则要点：

- 该规则等价于普通 Mala 写法（且 `X` 只求值一次）：

```mala
var __nz = X;
var b = (__nz == null) ? fallback : __nz;
```

- `Boolean` 的 `||` 仍是逻辑或（LHS 静态类型是 `bool` 时不按 fallback 处理）。
- `String || "default"`：只有 **LHS** 为 null 时才取 fallback；空串不触发。
- `== null` / `!= null` 永远是**引用比较**，不拆箱。否则 `Integer(0)` 会被当成 null。
- 赋值目标按声明类型适配：`var unboxed: int = boxed;` 与 `u = boxed;` 都隐式拆箱。

## instanceof 不会窄化类型

```mala
interface Animal{ virtual fn run(){} }
class Dog: Animal{ fn bark(){} }

fn test(a: Animal){
    if(a instanceof Dog){
        a.run();
        // a.bark();              // 编译错误：a 的静态类型仍是 Animal
        cast<Dog>(a).bark();      // 必须显式向下转型
    }
}
```

`instanceof` 是运行期类型测试；右侧必须是类 / 接口 / `Object`，写 struct / enum / 数值会编译错误。命中后变量的静态类型不变，调用子类型成员仍需显式 `cast`。

## 大数字面量 N / M

`N` 表示 `BigInteger`，`M` 表示 `BigDecimal`；编译器检查字面量是否超过指定范围，否则编译错误。它们是语法糖，等价于用数字文本构造对应对象：

```mala
var a = 123456789123456789123456789N;          // BigInteger
var b = 0x123456789123456789123456789N;        // 十六进制 BigInteger
var c = 123456789123456789123456789M;          // BigDecimal
var d = 123456789123456789123456789.0M;        // 带小数的 BigDecimal
```

```mala
// 等效写法
var a = new BigInteger("123456789123456789123456789");
var c = new BigDecimal("123456789123456789123456789");
```

## 浮点上下文的整数除法

与 Java 的对应警告同形，但 Mala 是**编译错误**：

```mala
fn calculate(): double{ return 5 / 2; }       // 编译错误
fn calculate1(): double{ return 5.0 / 2; }    // OK，2.5

var a: float = 5 / 2;        // 编译错误
var aa: float = 5.0f / 2;    // OK，2.5
var bb: int = 5 / 2;         // OK，整数上下文，结果 2
var cc: double = 5;          // OK：整数隐式数值转换 → 5.000000
var dd: double = 5 * 5;      // OK：不含除法
var ee: double = 5 * 5 / 2;  // 编译错误：嵌套的整数除法同样拦
var z: double = a1 / b1;     // 编译错误：操作数是 int 变量也一样
```

原因：`5 / 2` 先按整数除法得到 2，再转浮点会丢失精度；只要除法结果处在浮点上下文中，就必须让至少一个操作数是浮点字面量。

相关页面：[语法糖总览](#doc:languagebasics/syntaxsugar#) · [运算符重载](#doc:languagebasics/operators#) · [模板泛型](#doc:languagebasics/generics#) · [安全访问](#doc:objectoriented/safeaccess#)
