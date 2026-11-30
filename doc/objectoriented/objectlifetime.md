# 对象生命周期

Mala 默认安全：对象生命周期由系统按引用计数自动管理（ARC + RAII），危险操作必须显式。理解生命周期先分清三种"指向"（详见 [别名引用](#doc:objectoriented/referencealias#)）：

| 写法 | 语义 | 计数 | 可否为 null | 生命周期 |
|---|---|---|---|---|
| `T` | 对象引用 | 复制 +1、赋值"先保留新值再释放旧值"、出作用域 -1 | 可以 | 自动管理 |
| `T&` | 借用 / 别名 | **不计数** | 不可以 | 必须绑定到有持有者的对象，不能延长其生命 |
| `T*` | 原始指针 | **不计数** | 可以 | 完全手动，无生命周期 |

一个对象从创建到回收的状态流转如下：

```mermaid
stateDiagram-v2
    [*] --> 新对象: new / 构造 / 数组字面量
    新对象 --> 存活: 复制到另一个变量
    存活 --> 存活: 赋值先保留新值再释放旧值
    存活 --> 待析构: 出作用域 / 置为 null
    待析构 --> 已释放: 调用析构并清理字段
    新对象 --> 已释放: 临时值在语句末尾销毁
    已释放 --> [*]
```

## ARC 的两条规则

1. **复制即保留**：借用右值赋给新槽时对该槽 +1；新建对象本身已经计数为 1，不再重复保留。
2. **退出即释放**：块尾按后进先出顺序释放本层的引用局部；赋值、传参、返回、`break`/`continue`/`throw` 都按对应的清理路径处理。

```mala
class Box{
    Box(){ print("ctor"); }
    ~Box(){ print("dtor"); }
}
fn demo(){
    var a: Box = new Box();   // 计数 1
    {
        var b: Box = a;       // 保留 → 计数 2
        b = null;             // 先保留新值(null)再释放旧值 → 计数 1
    }                         // b 出作用域（已置 null，重复释放无效果）
}
                              // a 出作用域 → 计数 0 → ~Box → 回收
```

赋值 `head = head.next` 之所以安全，正是因为**先保留新值再释放旧值**：若顺序反了，旧值的释放可能把新值一起回收掉。释放后变量会置为 `null`，保证异常路径上重复释放变成空操作。

## 隐式清理：返回、break、throw

含引用局部变量的函数会在以下路径上自动清理：

- 正常返回：先求值返回表达式，再按后进先出顺序释放所有活动层，最后返回（值返回也会清掉表达式里的临时持有）。
- `break` / `continue`：释放被跳出的层。
- `throw` 与异常传播：清理当前函数作用域的引用局部后再传播。
- `try/finally` 的 finally 块**不能**写 `return` / `break` / `continue` / `goto`（编译错误），可以写 `throw` 但不推荐（会覆盖正在传播的异常）。

## 两种创建对象的方式

| 维度 | `new MyClass()` | `newraw MyClass()` |
|---|---|---|
| 返回类型 | `MyClass`（受自动管理的引用） | `long`（原始地址，无所有权） |
| 强引用计数 | **1**（活着） | **0**（未激活） |
| 弱引用计数 | 0 | 0 |
| 用户字段 | 按成员初始化 | 按成员初始化 |
| 构造函数 | 自动调用 | 自动调用 |
| 析构函数 | 引用归零时自动调用 | 仅手动释放时调用 |
| 生命周期 | 全程自动保留 / 释放 | **完全没有** |
| 出作用域 | 自动释放 | 什么都不做 |
| 释放方式 | 引用归零自动回收 | 手动 `delete` |
| 绑定 `WeakRef` | 可以 | 不可以 |
| `instanceof` | 可以 | 可以 |

两者创建的是同一种对象，区别只在是否纳入自动管理。`newraw` 得到的是纯地址数字，要纳入自动管理需显式转换：

```mala
var addr: long = newraw MyClass(42);       // 未激活
var obj: MyClass = cast<MyClass>(addr);    // 显式转换为引用后纳入自动管理
// 此后生命周期由 obj 接管；addr 只是数字，不再代表所有权
```

也可以反向交出所有权（标准库 `Objects.release(&obj)`）：调用后 `obj = null`，返回值是对象地址，之后由程序员手动管理——除非你确切知道在干什么，否则不要再用 `obj`。

`newraw T[n]` 分配一段原始数组（元素零初始化），用 `delete[] arr` 释放，释放后指针置为 `null`。`new T[n]` 得到受自动管理的数组对象，生命周期无需手动干预（见 [数组](#doc:objectoriented/arrays#)）。

## 手动释放与自定义分配器

`delete` / `delete[]` 是**显式危险操作**，用于 `newraw` 出来的原始内存。分配/释放协议可以被用户覆盖：

```mala
public interface Object<T>{                     // 任意 class 可声明同名静态方法覆盖
    static fn operator_new(size: int): T*{              // 只负责取得原始内存
        // 由类的实现提供
    }
    static fn operator_delete(ptr: T*): void{           // 归还对象内存
        // 由类的实现提供
    }
}
public fn operator_new_array<T>(size: int, length: long): T*{  // newraw T[n]
    throw new RuntimeException("请为 T 提供数组分配器");
}
public fn operator_delete_array<T>(arrPtr: T*): void{          // delete[] arr
    throw new RuntimeException("请为 T 提供数组释放器");
}
```

- 释放统一走对应类型的 `operator_delete`；`delete[]` 必须有 `operator_delete_array`，否则不能用 `newraw` / `delete[]` 操作该数组。
- `new T(args)` 的字段初始化和构造调用由语言保证；`operator_new` 只负责提供内存。
- `delete[]` 若元素类型是对象引用，会逐个释放；若有析构则逐个调用；最后归还数组内存。

## 弱引用

`WeakRef<T>` 不增加强引用计数，用于缓存和打破循环引用。强引用归零后 `get()` 返回 `null`；`alive()` 判断存活。多线程场景下要注意对象可能在判断后被其他线程释放，详见 [弱引用](#doc:objectoriented/weakreference#)。

## 容器如何拥有元素

- 数组对象拥有自己的元素缓冲区；栈数组和只读视图不拥有底层内存，也不会释放借来的内存。
- 元素槽里的对象引用由容器负责释放，避免对象随数组消失而泄漏。
- 拷贝数组用 `System.arraycopy<T>`，元素按各自类型的语义复制。
- 栈定长数组在出作用域时**不会**对元素调用析构，只能存平凡可拷贝类型，详见 [数组](#doc:objectoriented/arrays#)。

相关页面：[别名引用](#doc:objectoriented/referencealias#) · [弱引用](#doc:objectoriented/weakreference#) · [类与对象](#doc:objectoriented/classesandobjects#) · [数组](#doc:objectoriented/arrays#)
