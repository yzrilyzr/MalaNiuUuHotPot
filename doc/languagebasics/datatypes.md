# 数据类型

Mala 是强类型语言，但支持类型推断。理解类型系统要先分清四个概念：**值**、**对象引用**、**借用**和**原始指针**。它们的语义与检查规则完全不同——**只有语义不同，转换必须显式**（`cast<T>`），这是"默认安全、危险显式"的第一道关口。参见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 四种"持有形态"

| 形态 | 写法 | 语义 | 生命周期 | 可为 `null` |
|---|---|---|---|---|
| **值** | `int`、`double`、`bool`、`struct` | 大小明确，直接存放在槽位里 | 随槽位生存 | ❌（值类型不能是 null） |
| **对象引用** | `MyClass` | 指向对象的共享引用 | 复制计数 +1、出作用域自动释放 | ✅ |
| **借用** | `MyClass&`、`int&` | 非计数引用 / 地址别名 | 受生命周期规则约束，不计数、不可重绑定 | ❌（借用本身不可为空） |
| **原始指针** | `int*`、`MyClass*` | 裸地址，无生命周期管理 | 手工 `delete` / `delete[]` | ✅ |

> 借用、引用、指针在底层都是地址；普通语义不允许随意转换，Unsafe 语义也不推荐强转——除非你确切地知道自己在干什么。对象不以裸指针类型暴露原始地址；需要底层地址时用 `long` 值（见 `newraw`）。

### 对象引用与自动生命周期

```mala
class Box{
  Box(){ print("ctor"); }
  ~Box(){ print("dtor"); }
}

var a: Box = new Box();   // 自有引用，计数 +1
var b: Box& = a;          // 非计数借用，不改变计数
var c: Box = b;           // 复制引用，计数变 2
// a、c 出作用域后各释放一次（b 不计数），计数归零时析构
```

- `new T()` 得到一个"活着"的对象引用；复制引用计数 +1；赋值先保新后杀旧；出作用域自动释放。
- `newraw T()` 得到一个未纳入自动管理的原始地址（`long` 值），要用 `cast<T>(addr)` 才纳入引用管理，属 Unsafe 操作。
- 借用只能绑定到生命周期更长的对象，不能绑定到 `new` / 调用产生的临时对象：

```mala
// fn bad(): Box& { return new Box(); }  // 编译错误：借用会悬空
fn good(box: Box&): Box&{ return box; }   // 借用参数来自调用方，合法
```

详见 [别名引用](#doc:objectoriented/referencealias#)。

### 原始指针 T*

在类型名后加 `*`；读取/写入用 `*p`。类上的 `T*` 是指向对象数组的句柄，其 `arr[i]` 解引用为对象引用 `T`（赋值会计数）：

```mala
var val: int = 10;
var p: int* = &val;
print(*p);   // 10
*p = 20;
print(*p);   // 20

class Box{}
var box: Box = new Box();
var arr: Box* = newraw Box[20]; // 对象引用数组
arr[0] = box;                    // 计数 +1
arr[0] = null;                   // 释放旧值
delete[] arr;
```

`delete` / `delete[]` 后指针变成 `null`。示例中的 `arr` 与 `p` 都是局部变量，写法必须是 `var p: int* = ...`，不能写成 C 风格的 `int* p = ...`。

## 基本类型与大小

| 类型 | 大小 | 说明 |
|---|---|---|
| `bool`（别名 `boolean`） | 1 字节 | 逻辑值；在常量表达式中按 1 / 0 参与整数运算 |
| `byte` | 1 字节 | 有符号整数（8 位） |
| `short` | 2 字节 | 有符号整数（16 位） |
| `char` | 2 字节 | UTF-16 code unit |
| `int` | 4 字节 | 有符号整数（32 位） |
| `long` | 8 字节 | 有符号整数（64 位） |
| `float` | 4 字节 | IEEE 754 单精度 |
| `double` | 8 字节 | IEEE 754 双精度 |

`String` 与 `Array<T>` **不是**基本类型，它们是标准库中的对象（`String` 表现为不可变、`Array<T>` 表现为引用类型）。

## 数字字面量

后缀决定字面量类型：

```mala
var a = 123;                              // int
var b = 123.0;                            // double
var c = 123.0f;                           // float
var d = 123L;                             // long
var e = 123456789123456789123456789N;     // BigInteger
var f = 0x123456789123456789123456789N;   // BigInteger（十六进制）
var g = 123456789123456789123456789M;     // BigDecimal
var h = 123456789123456789123456789.0M;   // BigDecimal
```

- `N` 表示 `BigInteger`，`M` 表示 `BigDecimal`。编译器检查数字字面量是否超出指定范围，超出即**编译错误**。
- 大数是语法糖：数字文本在程序加载时解析成对应对象。源码与等效的普通 Mala 写法：

```mala
// 源码
var big = 123456789123456789123456789N;
```

```mala
// 等效写法
var big = new BigInteger("123456789123456789123456789");
```

## 包装类、装箱与拆箱

八种基本类型各有对应包装类：

| 基本类型 | 包装类 |
|---|---|
| `byte` | `Byte` |
| `short` | `Short` |
| `char` | `Character` |
| `int` | `Integer` |
| `long` | `Long` |
| `float` | `Float` |
| `double` | `Double` |
| `boolean` | `Boolean` |

装箱会创建一个包装对象，拆箱读取其内部值；重载时它们的优先级低于精确匹配、数值拓宽和引用子类型。安全拆箱 `X || fallback` **只判 null**：

```mala
var boxed: Integer = 1;
var unboxed: int = boxed || -1;  // 1
boxed = null;
unboxed = boxed || -1;           // -1
```

`Integer(0)` 非空，所以 `boxed || -1` 得到 0 而不是 -1；`boxed == null` 始终是引用比较，不拆箱。完整规则见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## null 类型与 fn f(null) 重载

`null` 可以作为一种特殊形参类型，专门接住 `null` 字面量：

```mala
fn myFunc(){ print(1); }
fn myFunc(null){ print(2); }
fn myFunc(val: Object){ print(3); }
fn myFunc(val: String){ print(4); }

myFunc();             // 1
myFunc(null);         // 2（null 专属形参最精确）
myFunc(new Object()); // 3
myFunc("test");       // 4
```

若没有 `fn f(null)` 重载，同时存在两个互不兼容的引用类型重载，`f(null)` 就是**歧义 → 编译错误**；调用方必须 `cast<String>(null)` 或声明更精确的重载：

```mala
fn g(val: Object){ print(1); }
fn g(val: String){ print(2); }

g(cast<String>(null)); // 2
g(cast<Object>(null)); // 1
// g(null);            // 编译错误：无法确定具体函数
```

`null` 只能赋给引用类型 / 指针类型，**值类型（数值、bool、struct、底层为原始类型的 enum）不能是 null**：

```mala
var a: Object = null;   // 合法
var p: int* = null;     // 合法：显式声明空指针
// var i: int = null;   // 编译错误
```

重载解析的完整优先级见 [函数](#doc:languagebasics/functions#)。

## 数组、struct、class、enum、interface、typealias

### 数组 T[]

语法上 `T[]` 与 `Array<T>` 完全等价，`Array<T>` 是标准库容器类型：

```mala
var a = [1, 2, 3];              // 推断为 int[]（即 Array<int>）
var b: Array<double> = [1.0, 2.0];
var c: int[] = a;               // 两者等价
```

数组字面量是语法糖，等价于创建数组后逐个元素赋值：

```mala
// 源码
var a = [1, 2, 3];
```

```mala
// 等效写法
var a = new Array<int>(3);
a[0] = 1;
a[1] = 2;
a[2] = 3;
```

含对象引用的字面量在运行期逐元素赋值；元素类型按拓宽推断。见 [数组](#doc:objectoriented/arrays#)。

### struct / class / enum / interface / typealias

```mala
struct Vec2{
  var x: int;
  var y: int;
  Vec2(x: int, y: int): x(x), y(y){}
}

interface Shape{
  virtual fn area(): double;
}

class Circle: Shape{
  var radius: double;
  Circle(r: double): radius(r){}
  override fn area(): double{ return 3.14159 * radius * radius; }
  ~Circle(){ print("circle released"); }
}

enum Color: int{
  RED = 0xff0000;
  GREEN = 0x00ff00;
}

typealias VectorF = Vector<float>;
```

- `struct` 是值语义，可放栈上，不能为 null；赋值默认浅拷贝（按字段复制），也可以自定义拷贝。
- `class` 是引用语义，默认自动生命周期管理；成员默认 private，显式 `override fn` 实现接口方法，析构写作 `~Circle(){}`。所有对象隐式继承根接口 `Object`，拥有 `equals` / `hashCode` / `clone` / `toString` / `getClass`。
- `enum` 是纯只读数据，只能赋编译期常量表达式；枚举名是元素类型的别名，可 `cast<Color>(...)` 做位掩码。
- `typealias` 两侧都是类型语法，左侧可带模板约束；别名可 `export` 给其他模块。

详见 [结构体](#doc:objectoriented/structs#)、[类与对象](#doc:objectoriented/classesandobjects#)、[接口](#doc:objectoriented/interfaces#)、[模板泛型](#doc:languagebasics/generics#)。

## 函数类型与 lambda

语言里只有 **lambda 类型**，没有单独的"函数指针类型"；`(int) -> int` 这样的类型写作 `typealias`：

```mala
typealias FPtr = (int) -> int;

var a = x -> x * 2;                       // 无捕获 lambda，可隐式转函数指针
var c: FPtr = (x: int) -> { return x * 2; };
fn makeCounter(): FPtr{
  var counter: int = 2;
  return [counter](add: int) -> { return counter + add; }; // 有捕获 → 闭包，不能转函数指针
}
```

只有**无捕获 lambda / 普通全局函数 / 静态函数**才能与函数指针互换；普通成员函数（非 static）不能存进函数指针。详见 [函数](#doc:languagebasics/functions#) 与 [闭包与捕获](#doc:languagebasics/closurecapture#)。

## 数值拓宽与显式转换

整数拓宽顺序为 $\text{byte} \to \text{short} \to \text{int} \to \text{long} \to \text{float} \to \text{double}$；赋值/传参时隐式允许数值拓宽、装箱/拆箱、类→接口、`enum`↔底层值、`int[]`≡`Array<int>`、`null`→引用类型。窄化必须显式 `cast<T>`（唯一例外是落在目标范围内的裸整型字面量）。

```mala
var a: int = cast<int>(10L);
var b: byte = cast<byte>(10);
var c: Animal = new Dog();
cast<Dog>(c).bark();
```

类型层面的全部规则集中在 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)；变量初始化器的兼容性检查见 [变量与常量](#doc:languagebasics/variablesandconstants#)。
