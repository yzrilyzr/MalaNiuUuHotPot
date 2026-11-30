# 安全访问链

`?.` 是语法糖：链式访问遇到 `null` 时安全返回 `null`（或调用点指定的备选值），而不是触发空指针异常。

## 语法糖的等价写法

```mala
var v = obj?.prop1?.prop2;
// 等价写法（示意）：
// var temp1 = (obj == null) ? null : obj.prop1;
// var v = (temp1 == null) ? null : temp1.prop2;
// 每个表达式只求值一次，且只有成员访问 / 下标访问位置才允许 ?.
```

## 接收者限制

`?.` **只能出现在成员访问 / 下标访问位置**（即 `x?.f`、`x?.[i]`），且接收者必须是**可以为 null 的类型**：

- 允许：**class 对象引用**（包括 `String`、`Array<T>` 等对象）和**原始指针**。
- 编译错误：**struct / enum / 值类型 / `T&` 借用**（借用本身不可为 null，见 [别名引用](#doc:objectoriented/referencealias#)）。

```mala
var s: String = null;
var n = s?.length;        // OK：String 是对象引用，返回 null（或接 fallback）

struct P{ var x: int; }
var p: P;
// var bad = p?.x;        // 编译错误：struct 不能为 null
```

> 对象是默认 `null` 的，所以对象链不写 fallback 就默认得到 `null`；值类型结果必须显式给 fallback。

## 值类型结果必须给出备选值

当链的结果是值类型时，必须用 `||` 提供一个同类型（或可适配）的默认值：

```mala
var value: Integer = obj?.prop1?.prop2?.prop3;        // 对象：任何一环为 null → null
var v2: int = obj?.prop1?.prop2?.prop3 || 0;          // 值类型：必须给 fallback 0
var v3: boolean = obj?.prop1?.prop2?.prop3 || false;
```

`||` fallback 的精确语义：

- **只有 `null` 才触发 fallback**。LHS 非 null 时一律取 LHS：`Integer(0)`、`false`、空字符串都不会触发。
- LHS 静态类型就是 `bool` 时，`||` 仍是普通的**逻辑或**，不当 fallback 处理。
- `boxed == null` / `boxed != null` 始终是**引用比较，不拆箱**（否则 `Integer(0)` 会被误判成 null）。

```mala
var a: Integer = 1;
var b: int = a || -1;     // 1（非 null 取 LHS，哪怕值是 0 也一样）
a = null;
b = a || -1;              // -1
```

等价的判空写法：`?.` 链的 null 分支直接换成备选值；普通可空表达式则先求值一次到临时变量，再按 "临时变量为 null 取备选值，否则取临时变量" 处理。更多装箱拆箱细节见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 多维数组与安全访问

对维度可能缺失的多维数组，用 `?.[i]` 链安全取某维度的长度；任一维不存在时返回 `-1` 而不是异常：

```mala
var len = arr?.[2]?.[3]?.length;   // 缺维 → -1
```

`?.[i]` 同样只接受对象/指针接收者；下标访问返回的是元素（引用保留、值拷贝）。数组基础见 [数组](#doc:objectoriented/arrays#)。

## 链只读取，不能作为赋值目标

`?.` 链是**只读**的：它等价于带 null 分支的表达式，不是左值，不能出现在 `=` 左边，也不能对其做 `++` / 复合赋值。要修改属性请先判空再正常访问。

```mala
// obj?.name = "x";        // 编译错误：安全访问链不是左值
if(obj != null){
    obj.name = "x";        // OK
}
```

相关页面：[类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [数组](#doc:objectoriented/arrays#) · [别名引用](#doc:objectoriented/referencealias#) · [弱引用](#doc:objectoriented/weakreference#)
