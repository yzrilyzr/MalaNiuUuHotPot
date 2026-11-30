# 异常处理

Mala 的异常**是一种接口**，不是类继承体系里的特殊基类。异常对象就是普通对象，语言提供 `throw` / `try` / `catch` / `finally` 来描述抛出、捕获与清理。

## 异常接口

规范给出的根接口形态：

```mala
public interface Throwable {
    public virtual fn getMessage(): String;
}

// 可恢复异常
public interface Exception: Throwable {}

// 不可恢复错误，终止线程
public interface Error: Throwable {}
```

`Exception` 是接口，不能 `new Exception(...)`；要抛具体对象时用标准库的实现类（如 `RuntimeException`、`NullPointerException`、`ArithmeticException`）。

## 抛出

```mala
throw new RuntimeException("boom");   // 对象，推荐
throw 1234;                           // 原始值：自动装箱成 Integer
throw "Message";                      // 自动转成 String 对象
```

`throw expr` 先求值（原始值先装箱），再把得到的异常对象抛出。

`finally` 里也可以 `throw`，但**新异常会覆盖正在传播的异常**，规范允许但明确不推荐。

## 捕获

```mala
try {
    if (val == 1) {
        throw new RuntimeException("one");
    }
    if (val == 2) {
        var v: MyClass = null;
        v.x = 1;                   // 空解引用 → NullPointerException
    }
    if (val == 4) {
        var a = 0;
        var v = val / a;           // 除零 → ArithmeticException
    }
    return 3;
} catch (e: NullPointerException) {
    print("null");
} catch (e: ArithmeticException) {
    print("div by 0");
} catch (e: Exception) {
    print("all exception");
} catch (e) {
    print("all types");
} finally {
    print("finally do something");
}
```

- 写法是 `catch(e: 类型)` 或 `catch(e)`（catch-all）；匹配**从上到下**，第一个命中者进入对应 catch 块。
- `catch(Object)` 与无类型 `catch(e)` 无条件匹配。
- 对象异常按异常对象的实际类型及其实现的接口匹配。
- 硬件故障（空解引用、除零）表现为对应的标准异常：空解引用映射到 `NullPointerException`，除零映射到 `ArithmeticException`，因此也会被这些类型及其接口祖先的 catch 捕获。
- 异常对象作为普通对象交给捕获变量；捕获变量在 catch 块结束时释放其引用。

### 全不匹配

当没有 catch 命中时，异常继续向调用方外层传播；每一层的 `finally` 都会执行。若一路传播到最外层仍无捕获者，交由未捕获异常处理器处理（见下方）。

## finally

`finally` 块在以下情形都会执行：

1. try 块正常完成；
2. 某个 catch 块完成后；
3. 异常未被当前层捕获、继续向外传播时。

函数 `return` 时同样会先把外层未捕获层的 `finally` 执行完再返回。

`finally` 块里不允许 `return` / `break` / `continue` / `goto` 这类跳出控制流的语句，否则是编译错误。

### 隐式清理

规范规定：编译器会为含 class 局部变量的函数插入隐式清理，在异常传播前释放这些局部引用，效果类似栈展开时调用析构。

隐式清理只处理引用槽；`struct` / 定长栈数组在异常展开时**不会析构**。

## 未捕获异常处理器

标准库提供注册**全局未捕获异常处理器**的能力：当所有 catch 都未命中、异常传播到最外层时，调用该处理器，随后结束执行；未注册时直接结束执行。

## 相关页面

[原生函数](#doc:languagebasics/nativefunctions#) · [语法糖总览](#doc:languagebasics/syntaxsugar#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)
