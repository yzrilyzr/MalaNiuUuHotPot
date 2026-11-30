# 正则表达式字面量

正则字面量 `/expr/flags` 是一种语法糖，脱糖后是标准库 `Pattern` 对象的构造。

## 规范语义

- 字面量形式：`/表达式/标志位`，例如 `/expr/g`。
- 斜杠之间是**模式字符串**，第二个斜杠之后是标志字符串（如 `g`）。
- 脱糖目标是 `new Pattern(expr, flags)`，即构造函数调用；不是 `Pattern.compile(...)` 静态方法。
- 两个实参都是字符串，按普通字符串对象使用，见 [字符串](#doc:objectoriented/strings#)。

## 源码示例

```mala
var a = /expr/g;
```

## 等效代码

```mala
var a = new Pattern("expr", "g");
```

要点：

- `new String(...)` 与 `new Pattern(...)` 都是标准库里的普通对象；字符串实参按普通 `String` 值传递。
- 若正则模式来自变量（不是字面量），就直接把该 `String` 引用传给 `Pattern` 构造。

## 相关页面

[语法糖总览](#doc:languagebasics/syntaxsugar#) · [字符串](#doc:objectoriented/strings#) · [JSON 字面量](#doc:languagebasics/json#)
