# 函数

函数用 `fn` 声明，可以重载、作为指针传递，也可以带默认参数和可变参数。Mala 的函数语义像 Java / TypeScript；对象返回值按引用计数管理，模板按具体类型独立工作。对"找不到有效路径 / 匹配不上 / 歧义"一律**编译错误**，不会替你猜类型或返回栈上垃圾值。

## fn 的声明语法

```mala
fn f(x: int): int{
  return x + 1;
}

fn noReturn(x: int){}   // 不写返回类型，默认是 void
```

- 函数可以作为指针传递（见第七节）。
- 同名函数可以有不同签名（参数个数、参数类型）形成重载。
- 签名冲突可用 `null` 专属形参解决（见第三节）。
- 顶层函数只有显式 `export` 才会导出到其他模块；`public` 只控制项目内可见性。见 [模块与导入导出](#doc:languagebasics/modules#)。

## 重载解析优先级

重载按下面的"金字塔"从高到低打分，**上层最差也胜过下层最好**；同一层并列且无法判定更具体者 → **编译错误**：

| 级别 | 判据 |
|---|---|
| 1. 精确匹配 | 实参类型与形参完全相同（含 `null` 字面量 → `null` 专属形参；`byte[]` ≡ `Array<int8>` 等语法糖归一同属本级） |
| 2. 数值拓宽 | `byte → short → int → long → float → double`，无损升级；越近越优（int→long 胜过 int→double） |
| 3. 引用子类型 | 实参是具体类型、形参是它的父接口或 `Object`；越具体的父类型越优先；`null` 字面量也落在本级（没有 `fn f(null)` 时向上转型） |
| 4. 装箱 / 拆箱 | `int → Integer`、`Integer → int` 等；比上面三层都低（有堆分配 / 读取开销）；拆箱优先于"先拓宽再装箱" |
| 5. 泛型推导 | `fn f<T>(v: T)` 一类模板函数；**非泛型的具体函数永远碾压泛型**；模板实参推不出来（如只给 `null`）→ 编译错误 |
| 6. 可变参数 | 固定参数全失败时才把多余实参打包成数组，垫底 |

六级优先级可以看成一条"逐层判断"的判定链，只有上一层全部落空才进入下一层：

```mermaid
flowchart TD
    A[实参] --> B{第1级 精确匹配？}
    B -->|命中| Z[选中]
    B -->|落空| C{第2级 数值拓宽？}
    C -->|命中| Z
    C -->|落空| D{第3级 引用子类型？}
    D -->|命中| Z
    D -->|落空| E{第4级 装箱/拆箱？}
    E -->|命中| Z
    E -->|落空| F{第5级 泛型推导？}
    F -->|命中| Z
    F -->|落空| G{第6级 可变参数？}
    G -->|命中| Z
    G -->|落空| H[编译错误：无匹配重载]
```

```mala
fn myFunc(val: int){ print(1); }
fn myFunc(val: long){ print(2); }
fn myFunc(val: Integer){ print(3); }
fn myFunc(val: Long){ print(4); }

myFunc(1);                 // 1，精确匹配
myFunc(1L);                // 2，精确匹配
myFunc(cast<Integer>(1));  // 3
myFunc(cast<Long>(1L));    // 4
// myFunc(cast<Long>(1));  // 编译错误：无法把 int 转成 Long
```

同级并列示例：`fn f(String)` 与 `fn f(Integer)` 调 `f(null)`；`Dog` 同时实现 `Animal`、`Pet` 时 `fn f(Animal)` 与 `fn f(Pet)` 调 `f(new Dog())`。两者都必须显式 `cast` 或声明更精确的重载。

## null 重载的两种情形

### 情形 1：有 fn f(null)

```mala
fn myFunc(){ print(1); }
fn myFunc(null){ print(2); }
fn myFunc(val: Object){ print(3); }
fn myFunc(val: String){ print(4); }

myFunc();             // 1
myFunc(null);         // 2
myFunc(new Object()); // 3
myFunc("test");       // 4
myFunc(new MyClass());// 3
myFunc(123);          // 3，自动装箱 Integer

var a: Object = null;
myFunc(a);            // 3，显式类型，不是 null 字面量
var c: String = "123";
myFunc(c);            // 4，显式类型
var d: String = null;
myFunc(d);            // 4，显式类型
```

### 情形 2：没有 fn f(null)

```mala
fn myFunc(val: Object){ print(1); }
fn myFunc(val: String){ print(2); }

myFunc(cast<String>(null)); // 2，必须显式转换
myFunc(cast<Object>(null)); // 1，必须显式转换
// myFunc(null);            // 编译错误：无法找到具体函数
myFunc(new Object());       // 1
myFunc("test");             // 2
myFunc(123);                // 1，自动装箱 Integer
```

## 默认参数值

默认值只能出现在**参数表尾部**，且**不能引用本函数的形参**（默认表达式在**调用点**求值，调用点没有形参）。它适用于普通函数、构造函数、实例方法、静态方法和 `this(...)` 委托。

```mala
fn f(a: int, b: int = 7){ print(a + b); }
f(1);    // 等价于 f(1, 7)
f(1, 2); // 显式覆盖默认值

// fn bad1(a: int = 1, b: int){}    // 编译错误：默认值不在尾部
// fn bad2(a: int, b: int = a){}    // 编译错误：默认值引用形参
```

源码与等效的普通 Mala 写法：

```mala
// 源码
fn f(a: int, b: int = 7){ print(a + b); }
f(1);
```

```mala
// 等效写法（默认表达式在调用点追加为实参）
fn f(a: int, b: int){ print(a + b); }
f(1, 7);
```

默认值可以是任意自包含表达式（字面量、`new`、静态字段等），在调用方求值；缺少必填实参时不补，按"无匹配重载"报错。

## 可变参数（...）

`...` 只能写在**参数表最后一位**，且**不能带默认值**。函数体内该形参的类型是 **`Array<T>`**（标准库容器），`v.length`、`v[i]`、`for` 遍历与普通数组完全一致。

```mala
fn sumAll(mul: int, nums: int...): int{
  var total: int = 0;
  for(var n in nums){ total += n * mul; }
  return total;
}

sumAll(2, 1, 2, 3, 4); // 打包成 Array<int>
sumAll(2, 1);
sumAll(2);             // 长度 0 的数组，不是 null，不需要判空
```

- **整数组转发**：`fn g(v: int...){ f(v); }` 直接把 `v` 传下去，不会重新打包。
- **优先级垫底**：只要固定参数重载能匹配就绝不走可变参数；两个可变参数重载并列时按元素类型比更具体者（`f(int...)` 胜 `f(long...)`），元素类型互不相关 → 编译错误。
- **不能**同时定义 `fn f(int...)` 和 `fn f(int[])`，会重复定义。
- 构造函数、实例方法、静态方法、模板泛型同样适用。

源码与等效的普通 Mala 写法（只展示可变参数部分）：

```mala
// 源码
fn sumAll(mul: int, nums: int...): int{
  var total: int = 0;
  for(var n in nums){ total += n * mul; }
  return total;
}
sumAll(2, 1, 2, 3, 4);
sumAll(2);
```

```mala
// 等效写法
fn sumAll(mul: int, nums: int[]): int{
  var total: int = 0;
  for(var n in nums){ total += n * mul; }
  return total;
}
sumAll(2, [1, 2, 3, 4]);
sumAll(2, []);
```

## 返回路径

- 声明了**非 void** 返回类型时，所有执行路径都必须 `return` 或 `throw`；存在"走到函数末尾"的路径 = **编译错误**（`找不到有效的返回路径`）。
- `void` 函数不得返回任何值，只允许纯 `return;` 控制流；`return 1;` 即使出现在成员方法或构造函数里也报错。
- 返回类型必须与实际 `return` 表达式类型相符，不符则编译错误。
- 判定为"必返回"的形态：`return` / `throw`；语句块内任一语句必返回；`if/else` 两分支都必返回；`try` 的 `finally` 必返回，或 `try` 与**每个** `catch` 都必返回；`while(true)` / `for(;;)` 且体内没有跳出本层的 `break`。
- 不检查的对象：void 函数、构造函数 / 析构函数、无体的声明（`native`、接口里的 `virtual fn f();`）、**接口里的默认虚方法**（`virtual fn f(): E{}` 允许空壳，等实现类覆盖）。

典型错误：

```mala
fn a(): int{}                          // 编译错误：没有返回路径
fn b(): int{ if(x > 0){ return 1; } }  // 编译错误：缺 else
fn c(){ return 1; }                    // 编译错误：void 函数不能返回值
```

方法体没有可返回结果时不要留空壳，写成显式抛异常，既满足返回路径，又让调用点立刻暴露：

```mala
fn unsupported(): int{
  throw new RuntimeException("不支持的操作");
}
```

## 函数指针与 lambda

语言里只有 lambda 类型，没有专门的"函数指针类型"；`typealias` 可声明函数类型：

```mala
typealias FPtr = (int) -> int;

var a = x -> x * 2;                      // 无捕获 lambda，可隐式转函数指针
var c: FPtr = (x: int) -> { return x * 2; };

fn twice(x: int): int{ return x * 2; }
var f: FPtr = &twice;                    // 普通全局函数可当函数指针
```

- 语言里只有 **lambda 类型**（如 `FPtr`），没有单独的"函数指针类型"；函数指针只是函数入口地址。
- **只有无捕获 lambda / 全局函数 / 静态函数**才能隐式转成裸函数指针；不能存普通成员函数（非 static）。
- 有捕获的 lambda 是闭包，可以赋给 lambda 类型的变量，但**不能转成裸函数指针**。

```mala
fn makeCounter(): FPtr{
  var counter: int = 2;
  return [counter](add: int) -> {
    return counter + add;
  }; // 有捕获的 lambda：可赋给 FPtr，但不能转成裸函数指针
}
var d: FPtr = makeCounter();  // 捕获内容的生命周期跟着 d 走
```

捕获语义见 [闭包与捕获](#doc:languagebasics/closurecapture#)。

## 函数别名 typealias

函数别名是编译期符号特性，只在定义它的源文件可见（同文件可用）：

```mala
fn myFunc(x: int){ print(x); }
typealias myAliasFunc = myFunc;
myFunc(1);
myAliasFunc(1);
```

用 `public` 可以把别名暴露给其他源文件，用 `export` 可导出到其他模块：

```mala
fn internalFunc(x: int){}                    // 仅本文件可见
public typealias externalFunc = internalFunc; // 其他源文件可见
export externalFunc;                         // 其他模块可见
```

`typealias` 两侧都走类型语法，左侧可带模板约束（如 `public typealias CallableWithBox<T: IBox> = () -> T;`），别名可嵌套、可 `export`。见 [模板泛型](#doc:languagebasics/generics#)。
