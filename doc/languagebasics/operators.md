# 运算符重载

Mala 允许重载运算符，但**只能重载语言已定义的运算符**：

```
[] () ~ ! ++ -- + - * / % << >> >>> < <= > >= == != & ^ | && || …
```

**不能发明新运算符**。`var a = b ⊕ c;` 这类写法不存在。优先级表见 [运算符优先级](#doc:languagebasics/operatorprecedence#)。

## 语言语义

1. **推荐全局重载**，不建议在对象内重载：全局重载的接收者可以是 `null`，不必先解引用（左侧为 null 时不用先 deref）。成员重载作为补充，允许但非首选。
2. **`operator[]` 强制为成员**（实例、非 static）。
3. **`operator=` 由语言固定**，用户不能写：对象赋值自动先保新后杀旧（复制引用计数 +1、释放旧值），保证 `head = head.next` 这类自引用转移安全。复合赋值 `a += b` 等价于 `a = a + b`（优先精确 `operator+=`）。
4. **建议把运算符写成只有一条 `return <expr>;` 的形式**，表达式里尽量没有调用 / `new` / 赋值。
5. **裸指针与栈数组的 `[]` 是偏移量访问**（`data + i * elemWidth`），不走重载；类 / 容器的 `[]` 走它们自己的成员 `operator[]`。
6. `operator_new` 用于 `new` 关键字，只能 class 使用、必须是类内纯静态声明；`operator_copy` 用于赋值/传参/返回等复制场景，只能 struct 使用、且只能全局，支持跨类型复制（显式 `cast`）。原始数组的分配/释放走 `operator_new_array<T>` / `operator_delete_array<T>`，见 [语法糖总览](#doc:languagebasics/syntaxsugar#)。

## 源码示例

全局重载（推荐形态，含导出写法）：

```mala
public operator==(l: String, r: String): boolean{
    if(l == null) return r == null;
    if(r == null) return false;
    return l.equals(r);
}
public operator!=(l: String, r: String): boolean{
    return !(l == r);
}
export operator==(String, String) -> boolean;
export operator!=(String, String) -> boolean;
```

成员重载与下标：

```mala
struct Vec2{
    var x: int;
    var y: int;
    fn operator+(r: Vec2&): Vec2{
        return Vec2(x + r.x, y + r.y);
    }
}

public class SharedArray<T>{
    var arr: T*;
    fn operator[](i: int): T&{ return this.arr[i]; }  // 必须成员，返回槽地址 T&
}
```

`operator_new` / `operator_copy` 形态示意：

```mala
public class Box{
    static fn operator_new(size: int): Box*{
        return boxAllocator.allocate(size);  // 自行分配原始内存
    }
}
fn operator_copy(dst: Vec2&, src: Vec2&): void{
    dst.x = src.x;
    dst.y = src.y;
}
```

## 语法糖：展开后的普通 Mala 写法

三类运算符的展开：

| 源码 | 等效的普通 Mala 写法 | 说明 |
|---|---|---|
| `a + b` | `a.operator+(b)`（成员优先）或 `operator+(a, b)`（全局） | 复合赋值 `a += b` → 精确 `operator+=` 或 `a = operator+(a, b)` |
| `-a` / `!a` / `~a` | `a.operator-()` / `a.operator!()` / `a.operator~()`，无成员时走全局 `operator-(a)` 等 | 一元，0 参数成员 |
| `arr[i]` | `*(arr.operator[](i))` | `operator[]` 必须返回 `T&`，显式解引用后就是普通的 `*p` 访问 |

例如：

```mala
var c = a + b;      // → var c = a.operator+(b);
var d = -a;         // → var d = a.operator-();
a[i] = 7;           // → *(a.operator[](i)) = 7;
```

**不参与重载**的四类：

- `&&` / `||`：短路求值，不是函数调用（`X || fallback` 的安全拆箱语义见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)）；
- `o instanceof T`：类型测试运算符；
- `x == null` / `x != null`：引用比较；
- 指针 / 栈数组的算术与比较（`T* + int`、`T* == T*`）：偏移量访问。

引用实参匹配重载时会忽略结尾的 `&`（`String& == String` 按 `operator==(String, String)` 匹配）。

相关页面：[运算符优先级](#doc:languagebasics/operatorprecedence#) · [语法糖总览](#doc:languagebasics/syntaxsugar#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [结构体](#doc:objectoriented/structs#)
