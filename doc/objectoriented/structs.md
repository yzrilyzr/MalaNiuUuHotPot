# 结构体

`struct` 是**值语义**的纯数据打包类型：赋值即复制、不能为 `null`、没有继承、不能实现接口。
它和数值类型一样可以放在栈上，也可以作为对象的字段或数组的元素。
需要"共享身份"时请用 [类与对象](#doc:objectoriented/classesandobjects#)。

## 基本规则

- **值语义**：`var b = a` 得到一份独立副本，改 `b` 不影响 `a`。
- **存储**：局部结构体保存在栈上，全局结构体作为全局数据使用。
- **不能为 `null`**：值类型没有空值。借用 `T&` 是地址别名（见 [别名引用](#doc:objectoriented/referencealias#)）。
- **构造与析构**：可以写构造函数（含初始值列表 `f: f`）和析构函数 `~S(){}`；只有显式声明析构时，销毁才会调用它。
- **成员可见性**：struct 成员**默认 `public`**，也可以显式 `private`。实例字段/实例方法（隐式 `this`）、静态字段/静态方法都支持。
- **const 方法 / mutable 字段**：`const fn` 承诺不修改对象，标了 `mutable` 的字段不计入 const 约束（懒加载缓存的典型用法）。
- **默认初始化**：不写构造函数时，数值字段为 0、引用字段为 `null`；字段声明处的默认值会生效，构造函数可以读取或覆盖它。
- **const 字段**：字段声明处带 `const` 时，每个构造函数都必须在所有可达路径上初始化它，否则编译错误。
- **没有移动语义、没有继承、不能实现接口**。

```mala
struct Vector3{
    var x: float;
    var y: float;
    var z: float;
    Vector3(x: float, y: float, z: float): x(x), y(y), z(z){}
    const fn length(): float{
        return sqrt(x * x + y * y + z * z);
    }
    fn operator+(other: Vector3): Vector3{
        return Vector3(x + other.x, y + other.y, z + other.z);
    }
}

// 结构体字面量：T{...} 是一个表达式
var a: Vector3 = Vector3{x: 1.0f, y: 2.0f, z: 3.0f};
var b: Vector3 = Vector3(4.0f, 5.0f, 6.0f);   // 构造函数
// Vector3 a{1,2,3} 不是合法语法
```

`const` 方法与 `mutable` 字段：

```mala
struct Accumulator{
    var base: int;
    mutable var hits: int;          // mutable：不受 const 约束
    const fn get(): int{
        hits += 1;                  // OK：mutable 字段允许在 const 方法里改
        return base;
    }
    // const fn bad(): int{ base += 1; return base; }  // 编译错误：const 方法改了普通字段
}
```

## 内存布局规则

POD（Plain Old Data）结构体按 **C 兼容布局**，规则只有四条：

1. **按声明顺序排列**：字段在内存里严格按源码顺序排，不会为省空间重排。
2. **字段对齐**：每个字段的起始地址必须是它自身大小（或平台规定）的整数倍。
3. **填充字节**：为满足对齐，字段之间会插入不可见的 padding。
4. **整体大小对齐**：结构体总大小必须是"最大对齐成员"的整数倍（通常 8 字节）。

Mala 里 `char` 占 **2 字节**，`byte` 1，`short`/`char` 2，`int`/`float` 4，`long`/引用/指针 8。规范给出的对齐示例：

```mala
struct A{
    var a: char; // 2 bytes, padding: 2
    var b: int;  // 4 bytes
    var c: char; // 2 bytes, padding: 2
}// total 12 bytes, alignment 4

struct B{
    var a: char; // 2 bytes
    var c: char; // 2 bytes
    var b: int;  // 4 bytes
}// total 8 bytes, alignment 4

struct C{} // total 1 byte

struct D{
    var a: byte; // 1 byte, padding: 3
    var b: int;  // 4 byte
    var c: long; // 8 byte
}// total 16 bytes, alignment 8

struct E{
    var a: byte;   // 1 byte, padding: 1
    var b: short;  // 2 byte, padding 4
    var c: long;   // 8 byte
}// total 16 bytes, alignment 8
```

`@C_ABI` 注解可显式要求这种 C 兼容布局（也是默认行为）。

## 平凡可拷贝与常量结构体

| 概念 | 含义 |
|---|---|
| **平凡可拷贝**（trivially copyable） | 无虚方法、无非平凡的拷贝/析构，且所有成员都平凡 |
| **标准布局**（standard layout） | 字段与对齐满足上面四条规则（struct 本就没有继承） |
| **POD** | = 平凡可拷贝 + 标准布局；只针对基本数据类型与 struct。POD 一定是平凡可拷贝，反之不一定 |
| **constexpr** | 内建数值、初始化器全是常量表达式的 struct；可作为编译期常量使用 |

## 默认成员初始化

字段声明处的初始化器会在对象创建时应用，构造函数可覆盖：

```mala
struct Point{
    var x: int = 1;
    var y: int = 2;
}
var p: Point;          // x=1, y=2
fn make(): Point{
    return Point{x: 10};   // 未写的字段用默认值：y=2
}
```

## 拷贝、比较与析构

- `var a = b` 默认是**浅拷贝**：
  - 只含基本值字段的 struct 按字段整体复制；
  - 含对象引用字段的 struct 按字段逐个复制，引用字段会被保留，副本与原件共享同一对象；
  - 用户也可以用全局 `operator_copy`（只能作用于 struct，可跨类型并配合显式 `cast`）自定义拷贝行为。
- `==` **默认按逐字节内容比较**，重载全局 `operator==` 后可以自定义语义。
- **没有移动语义**：按值返回会复制，编译器可以在返回时优化掉这次复制。
- 销毁顺序：若声明了析构，先调析构，再逐字段处理；含引用字段的字段会释放其引用。
- 被闭包捕获时是**值拷贝**（捕获瞬间拷贝）。

## 字段展开

`...A;` 是语法糖：把另一个 struct 的 public 字段逐个插入当前 struct。只展开**默认 public** 的字段；目标类型没有同名字段、或同名重复都编译错误。

```mala
struct A{ var a: int; }
struct BC{ var b: int; var c: int; }
struct ABCD{
    ...A;
    ...BC;
    var d: int;
}
// 等价于字段顺序：a, b, c, d
```

## 结构体字面量

`T{...}` 是结构体字面量表达式，等价于先声明 `var s: T;`，再按条目顺序给字段赋值：

```mala
var v: Vector3 = Vector3{x: 1.0f, y: 2.0f, z: 3.0f};

// 等价写法（示意）：
// var s: Vector3;
// s.x = 1.0f;
// s.y = 2.0f;
// s.z = 3.0f;
// var v: Vector3 = s;
```

`...src` 条目会先求值得到源结构体，再按其 **public 字段**逐个写入目标同名字段；未写的字段走结构体字段的默认值。展开源与目标都必须是 struct，类型必须明确。

## 参数借用、返回与模板

- 传 struct 会复制一份；用借用形参可以避免复制并允许写回调用方：

```mala
fn scale(v: Vector3&, k: float){ v.x *= k; v.y *= k; v.z *= k; }
```

- 函数返回 struct 按值复制，编译器可以在返回时优化这次复制；也可以声明借用返回 `S&`，此时 `this` 本身就是借用，需要值副本就 `cast<S>(this)`：

```mala
struct SData{
    var n: int;
    fn getThisCopy(): SData { return this; }     // 复制返回
    fn getThisBorrow(): SData& { return this; }  // 借用返回，不复制
}
```

- struct 支持模板泛型，每个不同的实参组合得到不同的具体类型；`typealias` 可以给具体类型起别名：

```mala
struct Vector<T>{
    var x: T;
    var y: T;
    Vector(x: T, y: T): x(x), y(y){}
    public fn add(other: Vector<T>): Vector<T>{
        return Vector<T>(x + other.x, y + other.y);
    }
}
typealias VectorF = Vector<float>;
```

相关页面：[类与对象](#doc:objectoriented/classesandobjects#) · [别名引用](#doc:objectoriented/referencealias#) · [数组](#doc:objectoriented/arrays#) · [模板泛型](#doc:languagebasics/generics#) · [运算符重载](#doc:languagebasics/operators#)
