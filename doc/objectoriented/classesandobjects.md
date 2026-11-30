# 类与对象

`class` 是**引用语义**类型：`new` 出来的对象由系统自动管理生命周期，变量里保存的是对象的引用。类**不能继承类**，但可以**实现多个接口**；需要复用数据时推荐组合而不是继承。值语义请看 [结构体](#doc:objectoriented/structs#)，生命周期细节请看 [对象生命周期](#doc:objectoriented/objectlifetime#)。

## 引用语义与 ARC

```mala
class MyObj{}
var a: MyObj = new MyObj();   // 全局变量
var b: MyObj = null;          // 引用可以为 null
fn test(){
    var c: MyObj = new MyObj();
    var d: MyObj = new MyObj();
    b = d;                    // 保留新引用，对象继续存活
    // c 出作用域后自动释放
}
fn test2(){
    b = null;                 // 若 b 是最后一个引用，对象立即销毁并回收
}
```

- `var x = y` 对引用会**保留同一个对象**（共享对象本体，不复制对象）。
- 变量退出作用域会**释放**引用；赋值按"先保留新值，再释放旧值"处理（`head = head.next` 才安全）。
- 被闭包捕获的 class 变量是**共享引用**：闭包会保留同一个对象。
- 函数返回引用 `T` 会保留一份引用；返回借用 `T&` 不改变计数（见 [别名引用](#doc:objectoriented/referencealias#)）。
- 变量声明为具体类型时，方法调用在编译期就能确定具体方法；声明为接口时按运行期实际类型确定。

## 成员可见性

可见性修饰决定成员是项目级可见还是仅本源文件可见：

| 声明 | 默认可见性 | 说明 |
|---|---|---|
| `class` 字段 / 方法 / 构造 | **private** | 显式写 `public` 才跨类/跨文件可见；跨类访问 private 是编译错误 |
| `struct` 成员 | public | 可显式 `private` |
| `interface` / `enum` 成员 | public | 只能是 public，可省略修饰符 |
| **析构函数** | 永远 public、无参 | 不能写 `private ~C()`，析构也不能带参数 |
| **构造函数** | 默认**本源文件可见** | 需要其他文件可见请写 `public` |

> private 的准确含义是"仅**声明它的源文件**可访问"：同文件的其他类/顶层函数也能访问。实现接口的 `override` 方法自动成为 public。

```mala
class Counter{
    var count: int;                  // private
    public fn add(v: int){ count += v; }
    public Counter(v: int): count(v){}
    ~Counter(){ print("~Counter"); } // 恒 public、无参
}
```

## 构造与析构

构造函数支持初始值列表；`const` 实例字段必须有初始化路径，且**每个构造函数的每条可达路径**都要初始化它。

```mala
class Animal{
    var name: String;
    const id: int;
    Animal(name: String, id: int): name(name), id(id){
        // 初始值列表
    }
    ~Animal(){
        print("~Animal");
    }
}
{
    var animal: Animal = new Animal("", 1);  // 构造
    // 离开作用域自动调用析构
}
```

合法初始化来源：字段级初始化器、构造函数初始值列表 `: v(expr)`、`v = ...` / `this.v = ...`；`this(...)` 构造委托让被委托的构造函数负责检查。循环体内的赋值不算（可能 0 次执行）；`if` 无 `else` 时 false 路径按未赋值算；`return`/`throw` 之后不再要求。没有构造函数的类型只有字段级初始化器可用，`static const` 必须有初始化器。初始值列表里写了不存在的字段名会直接编译错误。

## 根类型 Object

所有对象隐式拥有 `Object` 的方法：`getClass`、`toString`、`hashCode`、`equals`、`clone`。

```mala
class Object {
    virtual fn getClass(): Class{ /* 返回对象的类型信息 */ }
    virtual fn toString(): String{
        return `Object@${ hashCode() }`;    // 默认 ClassName@hashCode
    }
    virtual fn hashCode(): int{ /* 按对象身份生成 */ }
    virtual fn equals(other: Object): boolean{
        return this == other;               // 默认身份比较
    }
    virtual fn clone(): Object{ /* 返回对象副本 */ }
}
```

:::info
这些方法的具体行为以标准库为准。自定义相等语义时应 `override equals` / `hashCode`，而不是依赖 `==`。
:::

## 相等比较与字符串表示

- `==` 对对象**默认是身份比较**（两个引用是否指向同一对象），可以全局重载 `operator==` 改成内容比较（如 `String` 就重载了，见 [字符串](#doc:objectoriented/strings#)）。
- `toString()` 默认返回 `ClassName@hashCode` 形式；`print(obj)` 会走它。

```mala
class MyClass{
    override fn toString(): String{
        return "MyClass instance";
    }
}
print(new MyClass()); // 调用 toString()
```

## 构造表达式的简写

当期望类型已经完整、且构造点是 `new` 表达式时，可以省略类型名（见 [模板泛型](#doc:languagebasics/generics#)）：

```mala
interface IBox<T>{}
class Box<T>: IBox<T>{ Box(v: T){} }
class Holder<T>{ var box: IBox<T>; Holder(v: IBox<T>): box(v){} }

var a: Box<int> = new Box<>(20);   // 简写模板实参，推断为 int
var b: Box<int> = new(20);         // 简写类型，从左侧推断为 Box<int>
var e: Holder<int> = new(new Box<>(50));
// var d: IBox<int> = new(20);     // 编译错误：不能实例化接口 IBox
// var f: Holder<int> = new(new(50)); // 编译错误：内层 new 无法从 IBox 推断出具体类
callBoxInt(new(30));               // 从形参 Box<int> 推断
```

相关页面：[结构体](#doc:objectoriented/structs#) · [接口](#doc:objectoriented/interfaces#) · [对象生命周期](#doc:objectoriented/objectlifetime#) · [别名引用](#doc:objectoriented/referencealias#) · [弱引用](#doc:objectoriented/weakreference#) · [模板泛型](#doc:languagebasics/generics#)
