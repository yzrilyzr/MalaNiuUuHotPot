# 枚举

`enum` 是**纯只读数据**，成员值必须是**编译期常量表达式**，整体放在只读数据区。枚举在作为参数/字段时，本质上就是**底层类型的别名**，只是取值被限定为"从该枚举里取"。

## 整数枚举与自动递增

成员用 `;` 分隔。第一个成员默认从 **1** 开始，后续未显式赋值的成员取"前一个 + 1"：

```mala
enum MyNumberEnum: int{
    A;        // 1
    B;        // 2
    C = 123;  // 123
    D;        // 124（前一项 +1）
}
```

## String 枚举

底层可以是引用类型 `String`；未赋值的成员得到空值：

```mala
enum MyStringEnum: String{
    A = "1";
    B = "2";
    C = "123";
    D;              // 空值
}
```

字符串存储见 [字符串](#doc:objectoriented/strings#)。

## 常量表达式

枚举成员值（以及类的 `static const`）在编译期求值，支持整数 64 位运算（`+ - * / % << >> >>> & | ^`、比较、逻辑、三元、一元 `~ ! - +`）、浮点字面量、字符串字面量拼接、常量间引用（含前向引用跨类型限定名）。**求不出值就是编译错误**，不会静默读 0：

```mala
enum Flags: int{
    BASE = 8;
    SHIFT = BASE * 2;       // 16，常量表达式
    NEXT = SHIFT + 1;       // 17，自动链也能求值
    // BAD = someFunc();     // 编译错误：enum 成员值必须是编译期常量表达式
}
```

按值判重，**重复值也是编译错误**：

```mala
enum Dup: int{
    A = 2 + 3;
    B = 5;                  // 编译错误：编译期常量值重复
}
```

自动值链里若显式值是延迟求值的表达式，其后的自动成员也延迟，值按"前一个成员 + 1"解析。

## 底层类型别名与隐式转换

枚举作为类型时就是底层类型的别名，与底层值**双向隐式转换**（优先级接近精确匹配）：

```mala
enum Color: int{
    RED = 0xff0000;
    GREEN = 0x00ff00;
}
fn test(c: Color){ print(cast<int>(c)); }

test(Color.RED);
var v: int = Color.GREEN;      // enum → 底层值，隐式
var c: Color = 0x00ff00;       // 底层值 → enum，隐式
```

注意**值类型不能装箱成 `Object`**：底层为原始类型的 enum 与 struct 一样没有对应装箱类，传给 `Object` 形参会编译错误。底层为引用类型的枚举（如 `enum Color: String`）其值本身就是引用，不受此限制。

```mala
// var o: Object = Color.RED;  // 编译错误：值类型不能当 Object 用
```

## 位掩码与 cast

需要组合出"不在枚举列表里"的值时用 `cast<Color>(...)`：合法但不推荐，适合位掩码模式。

```mala
test(cast<Color>(0x00ff00));            // 恰好是 GREEN 的值
test(cast<Color>(0xff8080));            // 值不在枚举内：合法但不推荐
test(cast<Color>(Color.RED | Color.GREEN)); // 组合结果不在枚举内：合法但不推荐
```

相关页面：[结构体](#doc:objectoriented/structs#) · [字符串](#doc:objectoriented/strings#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [方法重载](#doc:objectoriented/methodoverloading#)
