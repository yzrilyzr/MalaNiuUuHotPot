# 模板泛型

Mala 的模板按具体类型工作：**每个用到模板的具体类型都按该类型独立实例化，类型参数在编译期确定，不存在运行期模板查表**。模板本身只是源码级的复用；没被用到的模板体不做成员检查。

## 语言语义

### 声明形态

```mala
fn test<T>(a: T, b: T): T{ return a * b; }

class Box<T>{
    var value: T;
    Box(v: T): value(v) {}
}

struct Vector<T>{
    var x: T;
    var y: T;
    Vector(x: T, y: T): x(x), y(y){}
}

interface MyInterface<T>{
    virtual fn get(): T;
}
```

- 模板的语义要到实例化时才成立：模板只是源码，用到哪种类型就按那种类型检查与使用。
- 不能在类型内部声明与外部同名的模板参数：例如 `class MyClass<T>{ fn test2<T>(T a){} }` 非法。
- **虚函数不能是模板**：`virtual fn doSomething<U>(...)` 被明确禁止（动态多态与编译期实例化冲突）。

### 约束

模板参数可以写预期类型，编译期检查；组内 `&` 是"同时满足"，组间 `|` 是"可选满足（较危险）"：

```mala
fn test<T: SomeInterface>(val: T){}
fn test2<T: SomeInterface & AnotherInterface, U: I2>(val: T, val2: U){} // 同时实现
fn test3<T: SomeInterface | AnotherInterface, U: I2>(val: T, val2: U){} // 可选实现
```

约束同时是模板体内成员解析的依据：**有约束时按约束解析成员**；无约束时成员访问延迟到实例化时按具体类型绑定（鸭子类型，见下文）。

## 模板实参推导

能从实参推出模板实参时**不必写 `<T>`**，写显式 `<T>` 是等价写法，两者没有优劣之分：

```mala
fn copyInto<T>(src: T[], dst: T[]){ /* ... */ }
copyInto(a, b);          // T 由 a/b 的元素类型推出
copyInto<int>(a, b);     // 显式写法，等价

System.arraycopy(a, 1, b, 0, 3);              // 成员模板同样省略
System.arraycopy<int32>(a, 1, b, 0, 3);       // 等价
```

规则：

- 形参是 `T`、`T[]`、`Array<T>`、`Vector<T>` 等含 `T` 的形式，都能按对应实参反推。
- 同一个 `T` 在多处出现时必须推出一致的类型（`f(1, 2L)` 不成立，需显式写）。
- 调用点写了 `<...>` 就**不再推导**，以写的为准。

### 推导本质是模式匹配（结构对齐）

> 拿【实参类型 A】去匹配【形参的模式 P】，把占位符 `T` 解出来。不是把整个 A 塞给 T，而是按类型的语法结构一层层对齐。

从最外层同步剥掉一样的类型修饰，剩下的赋给 `T`：

| 模板模式 | 传入实参类型 | 对齐剥离 | `T` 推导结果 | 实例化后形参 |
|---|---|---|---|---|
| `T*` | `int*` | 剥掉外层 `*` | `int` | `int*` |
| `T*` | `int**` | 剥掉外层 `*` | `int*` | `int**` |
| `const T*` | `const int*` | 剥掉 `const`、`*` | `int` | `const int*` |
| `T***` | `int***` | 剥掉 3 个 `*` | `int` | `int***` |

`const` 修饰要落在指针本身：`fn test<T>(ptr: const T*)` 配 `test(&a)`（`a: int`）得到形参 `const int*`，而不是 `(const int)*`。

### 推不出时必须报错，不能猜

典型场景：实参是 `null` 字面量，或实参来自返回类型未知的调用。此时直接编译错误：

```
无法从实参推导模板实参 copyInto<T>（实参类型不足以确定它）
   —— 请在调用点显式写 copyInto<T>(...)，或给实参加上明确的类型标注
```

静默替用户选 `int` / `Object` 是禁止的：错选的代价是运行期垃圾值。

## 模板参数上的成员访问（鸭子类型）

模板是源码级复用，所以 `T` 上的成员访问**不在声明处解析**，而在每次实例化时按实参具体类型绑定：

```mala
fn makeSound<T>(duck: T){
    duck.quack();   // 声明处只记"延迟绑定"
}
class Duck{ fn quack(): void{ print("嘎嘎嘎"); } }
class RobotDuck{ fn quack(): void{ print("机械，嘎嘎"); } }

makeSound(new Duck());       // 用到 Duck：调用 Duck.quack
makeSound(new RobotDuck());  // 用到 RobotDuck：调用 RobotDuck.quack
```

- 每个具体类型得到一份独立的实现，各自绑到自己类型的成员；**不存在运行期查表**。
- 字段、方法、方法实参、返回值都适用（`x.v`、`x.get()`、`x.plus(5)`）。
- **实例化类型必须真的有该成员**，否则编译错误：`无法解析成员访问 'meow'：模板实例化后具体类型 'Duck' 没有该成员`。
- 没被实例化到的模板体不做成员检查（与 C++ 一致）。
- 鸭子类型是无约束时的自然结果，**不是约束的替代品**：要表达"必须实现某接口"请写约束。

## 模板特化

- **具体函数永远碾压模板**：`fn test(a:int)` 与 `fn test<T>(a:T)` 并存时，`test(5)` 走具体函数，不使用模板。
- 显式模板实参**强制**使用模板，即使同名具体函数存在：

```mala
var res = test<int>(5);
var f: (int) -> int = &test<int>;   // 取模板实例地址
```

- 模板体内不断产生新的类型实例会导致编译错误（防止无限递归）；同一类型的实例只对应一份实现，因此 `rec<T>` 自递归能正常编译。

## 简写 new 与期望类型传播

当目标已经有完整类型、构造点是 `new` 时，可以不写类型，由**期望类型传播**补全：

```mala
interface IBox<T>{}
class Box<T>: IBox<T>{}
class Box2<T>: IBox<T>{}
class Holder<T>{
    var box: IBox<T>;
    Holder(v: IBox<T>): box(v) {}
}

var a: Box<int> = new Box<>(20);        // 简写模板类型 → Box<int>
var b: Box<int> = new(20);              // 简写类型，仅限左侧是 class
var c: IBox<int> = new Box<>(20);       // 接口 + 具体类，可以
// var d: IBox<int> = new(20);          // 编译错误：不能实例化接口
var e: Holder<int> = new(new Box<>(50)); // 内外都简写
// var f: Holder<int> = new(new(50));   // 编译错误：内层 new 目标是接口 IBox
// var g: Holder2<int> = new(new(50));  // 编译错误：内层多种类型均匹配（Box/Box2）

callBoxInt(new Box<>(30));   // 从形参推断 Box<int>
callBoxTpl(new(30));         // 从 Box 实参推断 T=int
```

简写 `new` 由期望类型补全，补全后与写出完整类型名的普通 `new` 完全等价。

## 类型别名

`typealias` 两侧都是类型语法；左侧可以带模板参数与约束；符号名可以 `export`：

```mala
public typealias Runnable = () -> void;
public typealias Callable<T> = () -> T;
public typealias CallableWithBox<T: IBox> = () -> T;  // 左侧约束
typealias CallableWithResult = Callable<Result>;      // 嵌套别名 → () -> Result

typealias Vector2F = Vector<float>;   // 按具体类型使用模板
typealias Handle = long;

export Callable;
export Runnable;
export Vector2F;
```

带具体实参的别名实例在展开时校验左侧约束（例如 `CallableWithBox<long>` 因 `long` 不满足 `IBox` 而报错）。函数别名 `typealias myAliasFunc = myFunc;` 也走同一套类型语法。

相关页面：[语法糖总览](#doc:languagebasics/syntaxsugar#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [闭包捕获](#doc:languagebasics/closurecapture#) · [函数别名](#doc:languagebasics/functions#)
