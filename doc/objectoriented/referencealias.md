# 别名引用

在类型后面加 `&` 得到**借用**（非计数引用 / 别名）。它和对象引用 `T`、原始指针 `T*` 在底层**都是同一个 64 位指针**，只有语义不同：借用**不改变引用计数**，不可重绑定，不可为 `null`，生命周期受借用规则约束。

> 术语对照：`T` = 对象引用（计数引用）；`T&` = 借用（绑定到已有对象）；`T*` = 原始指针（无生命周期）。三者可强制互转（`cast`），但"除非你确切地知道你在干什么"。

## 可借用任意类型

- **值类型借用**（`int&`、`MyStruct&`）：是**地址别名**，不拷贝、不计数。
- **对象借用**（`MyClass&`）：指向对象，与对象引用/原始指针同形，不计数。
- 借用变量可以写成 `var` 或 `const`，**不可重新绑定到别的对象**；但透过借用对槽位赋值是另一回事：对对象借用槽写 `v = e` 会按引用赋值语义保留新值、释放旧值。

```mala
var s: int = 1;
var p: int& = s;      // 指向全局槽，全局有效
p = 30;               // 与 s = 30 语义一致
{
    var s2: int = 1;
    var p2: int& = s2; // 指向局部槽，作用域内有效
    p2 = 10;           // 与 s2 = 10 一致
}
```

## 必须绑定到有持有者的对象

借用**不能延长生命周期**：只能绑定到比它活得久的对象。规则要求：

- 有主：`this`、局部变量、参数、成员访问 / 数组元素（递归要求对象表达式有主）。
- 无主：`new T()`、普通函数调用结果、字面量、内建调用结果。

```mala
// var y: MyClass& = new MyClass();   // 编译错误：对象创建后无强引用立即回收，y 悬空
// var z: MyClass& = makeObj();       // 编译错误：调用结果无主
var owner = new MyClass();
var b: MyClass& = owner;              // OK：owner 持有对象
```

借用返回同理，只能返回**有持有者的左值**（`this` / 成员 / 下标），不能返回临时对象：

```mala
class Data{
    var i: int;
    fn getInner(): int& { return i; }   // OK：返回自身成员
    // fn bad(): Data& { return new Data(); } // 编译错误：返回即将销毁的对象
}
```

`this` 本身就是借用；需要值/引用时显式强转：

```mala
class D{
    fn getThisRef(): D  { return this; }        // 保留一份引用
    fn getThisBorrow(): D& { return this; }     // 不计数
}
struct SData{
    fn getThisCopy(): SData { return this; }    // 复制
    fn getThisBorrow(): SData& { return this; } // 借用
}
```

## 借用赋值给非借用时读取并拷贝

**将借用传给非借用，意思是"读取借用的值并拷贝到目标槽"**：值类型拷贝其值，对象类型保留引用。这也是唯一允许的"借用变持有"路径。

| 来源 ＼ 目标 | 引用 `T` | 借用 `T&` |
|---|---|---|
| 返回引用 | 可以 | 不可以（悬空，硬性禁止） |
| 返回借用 | 可以（对象保留引用 / 值拷贝） | 可以 |
| 传参：借用实参 → 引用形参 | 可以（对象保留引用 / 值拷贝） | 可以 |
| 传参：引用实参 → 借用形参 | 可以 | 可以 |

唯一硬禁方向：**借用目标 `T&` ← 返回引用的调用 / 临时**（例如 `var e: Data& = getData();`，`getData(): Data` 返回的是持有语义，不能塞进借用）。

```mala
var a = new A();
var bb: int& = a.v;             // 指向 a.v 的槽
bb = 20;                        // 等价于 a.v = 20
var cc: int& = a.getInner();    // 指向 a.v
cc = 30;
print(bb == cc);                // true：地址比较，同一槽
var dd: int = bb;               // 读取借用并拷贝值，得到 30

fn setDataPtr(v: Data, val: int){ v.i = val; }      // 引用形参：传借用会保留引用
fn setDataBorrow(v: Data&, val: int){ v.i = val; }  // 借用形参：不计数
setDataPtr(c, 8);    // c 是借用 → 按引用读取并保留传入
setDataBorrow(c, 8); // 借用 → 借用
```

值借用可以赋给无类型 `var`（按普通引用推断并保留引用），对象借用不会自动变成 `T&`；只有值类型借用才走地址别名语义。

## 引用、借用与原始指针的底层一致性

三者是同一个 64 位指针值的不同解释：对象引用指向对象、值借用是地址别名、原始指针是原始地址。所以 `cast` 在它们之间转换时只是换了个类型解释，不改变指针本身：

```mala
var s: int = 10;
var ptr: int* = &s;                  // 取地址
var br: int& = s;                    // 地址别名
var br2: int& = cast<int&>(ptr);     // raw → borrow
var ptr2: int* = cast<int*>(br);     // borrow → raw
var val: int = *ptr;                 // 解引用复制值
```

对象也是一样：`var b: MyClass* = &a;` 取的是**引用槽位**的地址（不计数），`b[0]` 解引用成引用 `MyClass`（保留引用）。对象借用不能来自无主临时：`cast<T&>(new T())` 仍按悬空拒绝。

> 注意：`&引用` 取的是**引用槽位**的地址，不是对象本身的地址；原始指针数组的元素解引用为引用。

## const 与借用

`const` 方法承诺不改对象，因此**不能返回非 const 借用**；需要只读借用写 `const int&`。`mutable` 字段不计入 const 约束。

```mala
class Data{
    const fn borrowConst(): const int&{ return i; } // OK：承诺不改，返回只读借用
    // const fn bad(): int&{ return i; }            // 编译错误：const 方法返回可写借用
    fn borrowMutable(): int&{ return i; }            // "借你用用"
}
var d: const Data = new Data();
// var x: int& = d.borrowMutable();  // 编译错误：const 对象不能调用非 const 方法
var y: const int& = d.borrowConst(); // OK
// y = 0;                            // 编译错误：const 借用不可写
```

相关页面：[对象生命周期](#doc:objectoriented/objectlifetime#) · [类与对象](#doc:objectoriented/classesandobjects#) · [结构体](#doc:objectoriented/structs#) · [安全访问链](#doc:objectoriented/safeaccess#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)
