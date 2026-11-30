# 语法糖总览

Mala 提供许多书写上的便捷写法（**语法糖**）。每一种糖都有对应的、用普通语言结构写出来的等效形式。理解这些等效写法，有助于准确把握它们的语义。

下表按"源码形态 → 等效 Mala 写法"列出语言规范中出现的全部语法糖。详情请点进对应页面。

:::tip
本文只从语言用法角度说明每种糖的等效写法。编译器机制下的去糖细节属于编译器文档，见 [语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)。
:::

## 全景表

| 糖 | 源码形态 | 等效 Mala 写法 | 详情 |
|---|---|---|---|
| 大数 | `123...N` / `123...M` | 用对应的大数类型对象承载，例如 `new BigInteger("123...")` / `new BigDecimal("123...")` | [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) |
| 数组字面量 | `var a = [1, 2, 3];` | `var a = new Array<int>(3); a[0] = 1; a[1] = 2; a[2] = 3;` | [数组](#doc:objectoriented/arrays#) |
| 数组类型别名 | `T[]` | 写成 `Array<T>`，即标准库里的泛型数组类型 | [数组](#doc:objectoriented/arrays#) |
| 可变参数 | `fn sum(v: int...)` / `sum(1, 2, 3)` | `fn sum(v: Array<int>)` / `sum([1, 2, 3])`；不传时是长度为 0 的数组 | [函数](#doc:languagebasics/functions#) |
| 默认参数值 | `fn f(a: int, b: int = 7)` / `f(1)` | `fn f(a: int, b: int)` / `f(1, 7)`；默认值在调用点补齐 | [函数](#doc:languagebasics/functions#) |
| 简写 new | `new(20)` / `new Box<>(20)` | 按期望类型补全为 `new Box<int>(20)`；期望类型是接口时不能简写 | [模板泛型](#doc:languagebasics/generics#) |
| 结构体字段展开 | `struct ABCD { ...A; ...BC; var d: int; }` | 把 `A` / `BC` 的 public 字段按名写进 `ABCD`，同名字段冲突报错 | [结构体](#doc:objectoriented/structs#) |
| 结构体字面量 | `T{...a, ...b, c: 1}` | `var s = new T(); s.x = a.x; ...; s.c = 1;`；`...a` 先求值再逐字段写入 | [结构体](#doc:objectoriented/structs#) |
| 模式匹配 | `match(x) { case v if(g) -> e; default -> d; }` | `var __m = x;` + 按 case 顺序的 `if/else` 链 | [模式匹配](#doc:languagebasics/patternmatching#) |
| for-each | `for (const e in arr)` | 数组用索引 `for`；集合用 `begin()/end()` 或 `iterator()/hasNext()/next()` 的循环 | [函数](#doc:languagebasics/functions#) |
| 三元 | `cond ? a : b` | `var __t: T; if (cond) __t = a; else __t = b;` | [运算符优先级](#doc:languagebasics/operatorprecedence#) |
| 闭包 / lambda | `x -> x * 2`、`[count](step) -> { ... }` | 无捕获时对应一个普通函数；有捕获时对应带捕获字段的对象，通过统一调用入口触发 | [闭包捕获](#doc:languagebasics/closurecapture#) |
| 字符串字面量 | `var s = "hello";` | `var s = new String("hello");` | [字符串](#doc:objectoriented/strings#) |
| 字符串 + / * | `"a" + x` / `"ab" * 3` | `new StringBuilder().append("a").append(x).toString()` / 标准库的字符串重复调用 | [运算符重载](#doc:languagebasics/operators#) |
| 模板字符串 | `` `当前值为：${val}` `` | `new StringBuilder().append("当前值为：").append(String.valueOf(val)).toString()` | [字符串](#doc:objectoriented/strings#) |
| 安全访问 `?.` | `obj?.a?.b` | `obj == null ? null : (obj.a == null ? null : obj.a.b)`；`[]` 维度可带越界检查 | [安全访问](#doc:objectoriented/safeaccess#) |
| 安全拆箱 | `boxed || fallback` | `boxed != null ? boxed : fallback`；只有 null 触发 fallback | [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) |
| 正则字面量 | `/expr/g` | `new Pattern("expr", "g")` | [正则表达式](#doc:languagebasics/regex#) |
| 异步 | `async fn f()` / `await f()` | `fn f()` / `AsyncTask.getGlobalPool().post(f).get()`；指定池走 `AsyncTask.getPool("Name")` | [异步编程](#doc:languagebasics/async#) |
| JSON 字面量 | `{ a: 1, b: [1, 2] }` | `var o = new JSONObject(); o.put("a", 1); ...`，内层数组用 `new JSONArray()` + `add(...)` | [JSON 字面量](#doc:languagebasics/json#) |
| 顶层语句 | 散落在源文件顶层的 `print(...)` / `var` | 顶层语句在模块初始化时按源码顺序执行，声明保持静态初值 | [模块系统](#doc:languagebasics/modules#) |
| 栈上数组 | `var a: int[32];` | 在栈上分配 32 个 int 的空间，再以 `Array<int>` 的引用形式使用 | [数组](#doc:objectoriented/arrays#) |
| 运算符重载 | `a + b`、`a[i]` | `a.operator+(b)` / `a.operator[](i)` | [运算符重载](#doc:languagebasics/operators#) |
| 显式转换 | `cast<T>(e)` | 把表达式 `e` 显式转换为类型 `T` 的值 | [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) |
| ARC | `var b = a;` / 出作用域 | 引用计数自动管理：复制即增加计数，退出作用域即减少计数，赋值先保新后杀旧 | [别名引用](#doc:objectoriented/referencealias#) |
| 类型别名 | `typealias VectorF = Vector<float>;` | 把 `VectorF` 当作 `Vector<float>` 的同义名字使用，用到时展开为底层类型 | [模板泛型](#doc:languagebasics/generics#) |

## 阅读顺序建议

- 想看"糖如何变成普通代码"：[模式匹配](#doc:languagebasics/patternmatching#) · [闭包捕获](#doc:languagebasics/closurecapture#) · [运算符重载](#doc:languagebasics/operators#)
- 想看"糖依赖哪些类型语义"：[类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [模板泛型](#doc:languagebasics/generics#) · [异步编程](#doc:languagebasics/async#)
