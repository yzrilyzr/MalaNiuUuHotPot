# 字符串

Mala 的字符串表现得像**不可变对象**：拼接、截取、`+=` 都会产生新的 `String`，不会在原地改动共享内容。需要大量拼接时用 `StringBuilder`。`String` 是对象，基础对象规则见 [类与对象](#doc:objectoriented/classesandobjects#)。

## 字符串字面量

字符串字面量在语言里就是一个不可变的 `String` 对象；写成字面量与用同样内容构造 `String` 是等价的：

```mala
var a = "123";
// 等价写法（示意）：
// var a = new String("123");
```

字面量文本按 UTF-8 保存。空字符串 `""` 的长度为 0。

## 字符串的长度与表示

- 字符串的 `length` 是**码点长度**，不是字节数。
- 打印约定：向标准输出写 **UTF-8** 字节，由标准库提供。

## 拼接、重复与模板字符串

`+` 和 `*` 是**标准库提供的运算符重载**：

- `+` → 字符串拼接；
- `*` → 字符串重复，例如 `"ab" * 3`。

```mala
var a: String = "Hello";
var b: String = a + " World";  // 新 String
a += "!";                      // 等价于 a = a + "!"，a 指向新对象
var c: String = "ab" * 3;      // "ababab"
```

模板字符串是语法糖：展开为依次调用 `StringBuilder` 的 `append` 再 `toString()`，非字面量片段经 `String.valueOf(expr)` 转字符串：

```mala
fn getTitle(val: int){
    return `当前值为：${val}`;
}
// 等价写法（示意）：
// return new StringBuilder().append("当前值为：").append(String.valueOf(val)).toString();
```

## 内容相等比较

`String` 的 `==` 由标准库重载为**内容比较**，不是地址比较：两边都为 null 为真，一边为 null 为假，否则按内容比较。

```mala
var x: String = "abc";
var y: String = "a" + "bc";   // 新对象
print(x == y);                // true：比较内容
```

## 空值与字符串

字符串与基本类型相加时，基本类型自动转字符串；与对象/数组相加时调用其 `toString()`（未定义则编译错误）。对象或数组为 `null` 时相加得到文本 `"null"`，不抛异常：

```mala
print(null);              // "null"
var a: String = null;
print(a);                 // "null"
var ab: Object = null;
print(ab);                // "null"
var s: String = null;
var safe = s || "";       // 安全 fallback：只有 null 触发，见安全访问链
```

`get()` 返回 `null` 的对象用 `||` 做安全 fallback 时，**只有 null 才触发**，`Integer(0)` / `false` / 空串都不会。细节见 [安全访问链](#doc:objectoriented/safeaccess#) 和 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

相关页面：[类与对象](#doc:objectoriented/classesandobjects#) · [数组](#doc:objectoriented/arrays#) · [安全访问链](#doc:objectoriented/safeaccess#) · [运算符重载](#doc:languagebasics/operators#) · [语法糖总览](#doc:languagebasics/syntaxsugar#)
