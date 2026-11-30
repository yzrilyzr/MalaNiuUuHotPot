# 重载解析：六级优先级金字塔

同名函数、方法、构造函数可以有不同签名。调用时按一张**六级金字塔**选最佳候选：上层永远优于下层，只有当前层没有候选时才进入下一层；同级并列且无法判定"谁更具体"时直接编译错误，绝不静默取第一个。函数基础见 [函数](#doc:languagebasics/functions#)，类型转换见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 六级优先级（从高到低）

| 级别 | 层 | 判据 / 例子 |
|---|---|---|
| 1 | **精确匹配** | 实参类型与形参完全相同；`null` → `null` 专属形参；语法糖归一（`byte[]` 等价于 `Array<int8>`）；`T&` 借用绑定 |
| 2 | **数值拓宽** | `byte → short → int → long → float → double`，无损升级；越近越优（`int→long` 优于 `int→float`） |
| 3 | **引用子类型** | 类 → 它实现的接口 / `Object`；`null` 向上转型给引用类型也落本级；越具体的父类型越优先 |
| 4 | **装箱 / 拆箱** | `int ↔ Integer` 等；有额外转换开销，低于前三层 |
| 5 | **泛型推导** | `fn f<T>(v: T)` 一类模板函数；**非泛型的具体函数永远碾压泛型**，具体函数全不匹配时才实例化模板 |
| 6 | **可变参数** | `fn f(v: int...)`；固定参数全失败时才把尾部实参打包成数组，垫底 |

```mala
fn myFunc(val: int){ print(1); }
fn myFunc(val: long){ print(2); }
fn myFunc(val: Integer){ print(3); }
fn myFunc(val: Long){ print(4); }
myFunc(1);                  // 1：精确匹配 int
myFunc(1L);                 // 2：精确匹配 long
myFunc(cast<Integer>(1));   // 3：精确匹配 Integer
myFunc(cast<Long>(1L));     // 4：精确匹配 Long
// myFunc(cast<Long>(1));   // 编译错误：int 到 Long 需要先装箱再拓宽，没有这条路径
```

## 同级并列导致编译错误

同优先级且无法判定"谁更具体"时必须显式 `cast` 或增加更精确的重载：

```mala
fn pick(a: Animal){}
fn pick(a: Pet){}
// pick(new Dog());          // 编译错误：Dog 同时是 Animal/Pet，同级歧义

fn nil(a: String){}
fn nil(a: Integer){}
// nil(null);                // 编译错误：String 与 Integer 互不兼容，同级歧义
```

判"更具体"的规则：每个形参都能传给对方、且至少一个更窄者胜出；两边互不兼容就报 `重载歧义`。

## 空值参数的匹配规则

```mala
fn f(){ print(0); }
fn f(null){ print(1); }              // null 专属形参
fn f(val: Object){ print(2); }
fn f(val: String){ print(3); }

f();                 // 0：精确匹配空参数表
f(null);             // 1：第 1 级精确匹配（null → null 形参）
f(new Object());     // 2：第 3 级引用子类型
f("test");           // 3：String 比 Object 更具体
var d: String = null;
f(d);                // 3：显式类型 String，不是 null 字面量，按精确匹配
```

- 没有 `fn f(null)` 时，`null` 落第 3 级：`f(String)` 胜过 `f(Object)`。
- **只有泛型重载**时 `null` 推不出 `T`，没有候选 → 编译错误，提示补 `cast` 或写 `fn f(null)`。
- 两个互不兼容的引用类型重载同时接 `null` → 歧义编译错误（见上）。

典型对照（只有一个引用参数表时）：

```mala
fn g(val: Object){ print(1); }
fn g(val: String){ print(2); }
g(cast<String>(null));  // 2：必须显式转换
// g(null);             // 编译错误：Object/String 同级歧义
g(new Object());        // 1
g("test");             // 2
g(123);                // 1：自动装箱 Integer，Object 更合适
```

## 默认参数值

形参可带默认值，且**默认值在调用点求值**（每次调用重新求值）：

```mala
fn draw(x: int, y: int = 7){ print(x + y); }
draw(1);              // 等价于 draw(1, 7)
```

规则：

- 默认值只能出现在**参数表尾部**（`fn f(a: int = 1, b: int)` 编译错误）。
- 默认值不能引用本函数形参（调用点没有形参，`fn f(a: int, b: int = a)` 编译错误）。
- 构造函数、`this(...)` 委托、静态/实例方法同样适用；省略的实参在调用点补齐。

## 可变参数

```mala
fn sumAll(mul: int, nums: int...): int {
    var total: int = 0;
    for(var n in nums){ total += n * mul; }
    return total;
}
fn sum<T>(mul: T, nums: T...): T{
    var total: T = 0;
    for(var n in nums){ total += n * mul; }
    return total;
}

sumAll(2, 1, 2, 3, 4);
sumAll(2);                  // nums 是长度 0 的数组，不是 null
```

- `...` 只能写在**参数表最后一位**，且不能带默认值。
- 函数体内 `v` 的类型是 **`Array<T>`**，与数组完全一致（`v.length`、`v[i]`、for 遍历）。
- 调用点把尾部实参打包成 `Array<元素>`；元素类型由形参决定（`f(1,2)` 传给 `long...` 得到 `Array<long>`）。
- 整数组转发：`fn g(v: int...){ f(v); }` 直接传下去，不重新打包。
- 优先级：存在固定参数重载能匹配就绝不走变长；两个变长重载并列时比元素类型（`f(int...)` 胜 `f(long...)`），互不相关则歧义。
- 不能同时定义 `fn f(int...)` 和 `fn f(int[])`（重复定义）。
- 构造函数、实例方法、静态方法、模板都支持；struct 构造 / `this(...)` 委托不支持打包，会显式报错。

等价写法：

```mala
fn sumAll(mul: int, nums: int[]): int{
    var total: int = 0;
    for(var n in nums){ total += n * mul; }
    return total;
}
sumAll(2, [1, 2, 3, 4]);
```

## 构造函数走同一套裁决

`new T(...)`、`T(...)`、`this(...)` 与函数共用同一套规则：先按兼容性与 `null` 歧义过滤，再挑最佳候选，同级判更具体者，判不出来报歧义。构造函数不能靠"按参数个数取第一个"兜底。

```mala
class Number{
    var x: int;
    Number(): x(0){}
    Number(x: int): x(x){}
    fn add(other: Number): Number{ return new Number(x + other.x); }
    fn add(other: int): Number{ return new Number(x + other); }
    fn add(other: Number, coeff: int): Number{ return new Number(x + other.x * coeff); }
    fn operator+(other: Number): Number{ return new Number(x + other.x); }
}
```

相关页面：[函数](#doc:languagebasics/functions#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [运算符重载](#doc:languagebasics/operators#) · [接口](#doc:objectoriented/interfaces#)
