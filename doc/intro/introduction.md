# Mala 语言导论

**Mala（麻辣）** 是一门语义像 Java / TypeScript、行为可预测的系统级语言。它强类型、接口、异常、泛型齐备，同时提供值语义、确定性析构与按具体类型实例化的模板。语言默认安全、危险显式；**文档里没有写的行为一律编译错误**，绝不允许静默降级成后续未定义行为。

:::info 提示
本文档是基于**MalaStd 标准库**的专有名词编写的，如果您有其他标准库，请按照实际标准库的命名来学习
:::

## 设计哲学

- **组合优于继承**：Mala 禁止类继承类，类只能实现多个接口；复用优先用组合（struct / class 字段）。接口可以有纯虚方法与默认虚方法，实现接口方法必须写 `override fn`。
- **确定性内存**：对象引用是共享引用——复制引用会计数 +1，出作用域自动释放，赋值先保新后杀旧；没有 GC 暂停。弱引用由标准库的 `WeakRef<T>` 提供。
- **多范式**：值语义 `struct` + 引用语义 `class`；接口与静态去虚化；模板泛型按具体类型独立工作；闭包 / lambda；以及规范中的 async / await、JSON、正则等语法糖。
- **默认安全，危险显式**：对象引用、借用 `T&` 的生命周期受语言规则约束；原始指针 `T*`、`newraw` / `delete[]`、`cast<T>` 属于显式危险操作，需要你自己保证正确性。
- **源码集成**：依赖以源码形式提供，禁止二进制分发。

> 关于性能：Mala 追求"可预测的低开销"是**设计目标**，本教程不承诺任何具体的启动/执行时间数字。

## 语言与运行时模型

### 值与引用

- **值语义**：数值、`bool`、`struct` 直接存放在使用处，赋值即复制；`struct` 不能为 `null`，生命周期随所在槽位。
- **引用语义**：`class` 对象通过共享引用访问。复制引用计数 +1；出作用域自动释放；赋值先保新后杀旧；计数归零时调用析构函数。程序员观察到的就是这套自动生命周期，不需要手工配对申请/释放。
- **借用 `T&`**：地址别名，不参与计数、不可重绑定、不可延长生命周期；只能绑定到生命周期更长的对象，不能绑定到临时对象。
- **原生指针 `T*`**：裸地址，无生命周期管理，需要显式 `delete` / `delete[]`；属于 Unsafe 操作。

借用、引用、指针在底层都是地址，但普通语义不允许随意转换；`cast<T>` 只改变类型视图，不改变值。参见 [数据类型](#doc:languagebasics/datatypes#) 与 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

### 模块与依赖

- 每个项目的源码构成一个模块；顶层语句在模块加载时执行一次，各源文件按源码名升序依次执行。
- 顶层 `public` 符号在项目内全局可见，非 `public` 符号只在本源文件可见；本文件符号可以遮蔽项目级 `public` 符号。
- 跨项目使用需要**显式导出与导入**：`export { ... };` 导出符号，`import { ... } from SomeModule;` 或 `import * from SomeModule;` 导入。一个符号能否被其他项目使用，只看源项目是否导出了它。
- 依赖以源码形式提供，不能只给二进制产物。

见 [模块与导入导出](#doc:languagebasics/modules#) 与 [变量与常量](#doc:languagebasics/variablesandconstants#)。

## 第一印象：一段完整可编译的 Mala 程序

```mala
interface Greeter{
  virtual fn greet(): String;
}

class MalaGreeter: Greeter{
  private var name: String;
  MalaGreeter(n: String): name(n){}
  override fn greet(): String{
    return "你好，" + name;
  }
  ~MalaGreeter(){
    print("再见");
  }
}

const PI: double = 3.14;
var greetCount: int = 0;

fn circleArea(radius: double): double{
  return PI * radius * radius;
}

{
  var g: Greeter = new MalaGreeter("麻辣");
  print(g.greet());
  print(circleArea(2.0));
  greetCount = greetCount + 1;
}
```

这段代码里已经出现了本教程的主角：顶层 `const` / `var`、接口与 `override fn`、构造函数初始值列表、析构函数 `~MalaGreeter(){}`、类型推断、对象引用与自动生命周期。把它拆开理解，请从 [数据类型](#doc:languagebasics/datatypes#) 开始。

## 文档地图

### 入门
- [导论](#doc:intro/introduction#)（本文）

### 语言基础
- [数据类型](#doc:languagebasics/datatypes#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [变量与常量](#doc:languagebasics/variablesandconstants#)
- [函数](#doc:languagebasics/functions#) · [闭包与捕获](#doc:languagebasics/closurecapture#) · [存储位置](#doc:languagebasics/storagelocations#)
- [模块与导入导出](#doc:languagebasics/modules#) · [原生函数](#doc:languagebasics/nativefunctions#) · [编译配置](#doc:languagebasics/compilationconfig#)
- [语法糖总览](#doc:languagebasics/syntaxsugar#) · [运算符优先级](#doc:languagebasics/operatorprecedence#) · [模板泛型](#doc:languagebasics/generics#) · [运算符重载](#doc:languagebasics/operators#)
- [异步编程](#doc:languagebasics/async#) · [正则表达式](#doc:languagebasics/regex#) · [JSON 字面量](#doc:languagebasics/json#) · [模式匹配](#doc:languagebasics/patternmatching#) · [异常处理](#doc:languagebasics/exceptionhandling#)

### 面向对象
- [类与对象](#doc:objectoriented/classesandobjects#) · [结构体](#doc:objectoriented/structs#) · [接口](#doc:objectoriented/interfaces#)
- [数组](#doc:objectoriented/arrays#) · [字符串](#doc:objectoriented/strings#) · [别名引用](#doc:objectoriented/referencealias#)
- [方法重载](#doc:objectoriented/methodoverloading#) · [安全访问链](#doc:objectoriented/safeaccess#) · [弱引用](#doc:objectoriented/weakreference#)
- [枚举](#doc:objectoriented/enums#) · [对象生命周期](#doc:objectoriented/objectlifetime#)

### 编译器细节（实现参考）
> 以下页面只讲实现机制，不属于语言教程正文。

- [总览](#doc:compiler/overview#) · [编译流水线](#doc:compiler/pipeline#) · [语法糖脱糖细节](#doc:compiler/syntaxsugar-lowering#)
- [ABI](#doc:compiler/abi#) · [编译规则](#doc:compiler/buildrules#) · [编译期检查](#doc:compiler/compilationrules#)
- [模块加载](#doc:compiler/moduleloading#) · [原生 ABI](#doc:compiler/nativeabi#) · [混淆与花指令](#doc:compiler/obfuscation#) · [Unsafe](#doc:compiler/unsafe#) · [热重载](#doc:compiler/hotreload#)

### 标准库
- [System](#doc:standardlibrary/system#) · [异步库](#doc:standardlibrary/sys_async_lib#) · [HTTP](#doc:standardlibrary/http#)
