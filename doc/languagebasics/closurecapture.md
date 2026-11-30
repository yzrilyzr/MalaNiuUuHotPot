# 闭包与 lambda 捕获

lambda 是语法糖：无捕获时就是一个普通函数入口（可隐式转函数指针），有捕获时等价于一个**匿名结构体**（类似 C++），与 struct 行为一致。

## 语言语义

语法形态：

```mala
var a = x -> x * 2;                    // 单表达式 lambda
var b = x -> { return x * 2; };        // 语句块 lambda
var c: FPtr = (x: int) -> {            // 显式形参类型
    return x * 2;
};
var d = [count](step: int) -> {        // 带捕获列表
    count += step;
    return count;
};
```

要点：

- 语言里只有 **lambda 类型**（函数类型），没有独立的"函数指针类型"关键字。函数指针本质就是一个函数入口地址，拷贝开销就是一个指针。
- **只有无捕获 lambda / 普通全局函数 / 静态函数**才能与函数指针互换。有捕获的 lambda 不能转函数指针——它需要一个对象承载捕获内容。
- 捕获用 `[...]` 列表（C++ 风格）。捕获时：
  - **值语义**（数值、struct）：**立即拷贝值**。闭包内修改的是自己的副本，不影响原变量；
  - **引用语义**（对象引用）：**共享引用，计数 +1**。闭包销毁时按 struct 规则释放字段。
- 闭包的生命周期就是那个匿名结构体的生命周期：声明了析构先调析构，释放引用字段，再逐字段销毁。
- 模板闭包：lambda 类型别名可以带模板参数（`typealias FuncWithTpl<T> = () -> T;`），捕获变量的类型随实例化确定。详见 [模板泛型](#doc:languagebasics/generics#)。

## 源码示例

```mala
typealias counterFunc = (int) -> int;

fn makeCounter(): counterFunc{
    var count: int = 0;
    return [count](step: int = 1) -> {   // 注意：这里不写返回类型，见文末说明
        count += step;
        return count;
    };
}

const counter = makeCounter();
print(counter(2)); // 2
print(counter(3)); // 5
print(counter());  // 6：lambda 默认参数
```

对象捕获（共享引用）：

```mala
class MyObj{
    fn method(){ print("method"); }
}
var sharedObj = new MyObj();
var closure1 = [sharedObj]() -> {
    sharedObj.method();    // 共享同一个对象
};
closure1();
```

## 语法糖：用普通 Mala 写的等效形态

`makeCounter` 等价于"定义一个结构体 + 把捕获值写进字段 + 返回该结构体"：

```mala
struct CounterClosure{
    var count: int;                            // 捕获字段（值捕获）
    CounterClosure(c: int): count(c){}
    fn invoke(step: int = 1): int{
        this.count += step;                    // 修改的是闭包自己的副本
        return this.count;
    }
}

fn makeCounter(): CounterClosure{
    var count: int = 0;
    return CounterClosure(count);              // 捕获时立即拷贝
}

var counter = makeCounter();
print(counter.invoke(2));                      // 2
```

对象捕获同理，字段类型是对象引用，赋值时共享引用（计数 +1）：

```mala
struct ObjClosure{
    var sharedObj: MyObj;                      // 引用字段
    ObjClosure(o: MyObj): sharedObj(o){}
    fn invoke(): void{ this.sharedObj.method(); }
}
var sharedObj = new MyObj();
var closure1 = ObjClosure(sharedObj);          // 共享引用，计数 +1
closure1.invoke();
```

无捕获 lambda 则不需要结构体：

```mala
var f = x -> x * 2;
// 等效于直接引用一个普通函数入口，可隐式转函数指针
var fp: (int) -> int = f;
```

要点：

- 捕获时立即拷贝 / 共享引用，而不是延迟到调用时读外部变量——这保证闭包离开原作用域后仍可用。
- 闭包结构体就是普通 struct：值语义、可放在栈或全局、按字段顺序布局；生命周期结束按 struct 规则销毁，引用字段自动释放。
- `counter(2)` 这类调用就是调用闭包里保存的函数入口，并把闭包自身作为接收者传入。

## 语法限制

:::warning
**关键语法限制**：lambda **不能写返回类型**。

```mala
var x = [a]() -> int { return a + 2; };   // 不支持
var x = [a]() -> { return a + 2; };       // 正确写法
```

请省略箭头前的返回类型，让编译器从 `return` 表达式与上下文推断。
:::

相关页面：[语法糖总览](#doc:languagebasics/syntaxsugar#) · [模板泛型](#doc:languagebasics/generics#) · [函数](#doc:languagebasics/functions#) · [结构体](#doc:objectoriented/structs#)
