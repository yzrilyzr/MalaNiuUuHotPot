# 原生函数

**原生函数（native function）**是声明在 Mala 语言里、实现由宿主 / 运行时提供的函数。它们在提升底层能力（如标准输出、数学运算、文件操作）时非常有用。

## 声明

```mala
public native fn vm_stdout_write(ptr: byte*, length: int): void;
public native fn vm_math_sin(val: double): double;
```

- 用 `native` 修饰的函数声明**没有函数体**（以 `;` 结尾）。
- 参数类型可以用语言的任何类型；返回类型写在 `:` 后面，省略则为 `void`。
- `public` 只控制项目内可见性；要让别的模块调用，还要按[模块系统](#doc:languagebasics/modules#)里的规则导出。
- 可用的 native 函数由 `mala.json` 的 `nativeFunctions` 指向的描述文件提供；表里没有的名字不能在源码里声明或调用，详见[编译配置](#doc:languagebasics/compilationconfig#)。

## 使用示例

```mala
public native fn vm_math_sin(val: double): double;

public fn halfSin(x: double): double {
    return vm_math_sin(x / 2.0);   // 直接调用 native 实现
}
```

标准库 `malaruntime` 模块就是用这种方式包装宿主能力的，见[标准库概览](#doc:standardlibrary/system#)。

:::info
原生函数的底层调用约定（参数与返回值如何传递、栈帧布局等）属于编译器与虚拟机实现细节，见 `#doc:compiler/nativeabi#`。语言层面只需按声明的参数与返回类型调用即可。
:::

## 相关页面

[模块系统](#doc:languagebasics/modules#)——native 函数所在模块如何导出
[编译配置](#doc:languagebasics/compilationconfig#)——`nativeFunctions` 表从哪来
