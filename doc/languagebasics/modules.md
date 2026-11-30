# 模块系统

一个 Mala **项目**编译产出一个**模块**：模块名来自项目根目录 `mala.json` 的 `name`，与源文件名无关。一个项目的全部 `.mala` 源码最终合并进这一个模块，模块之间靠 `import` / `export` 交换符号。一个模块的作用类似动态库，可被其他项目导入使用。

## 导入

模块之间靠 `import` / `export` 交换符号。两条核心语法：

```mala
import { X, Y as Z } from M;   // 具名导入，可重命名
import * from M;               // 导入 M 的全部导出符号
```

```mala
import { Vec2, makeVec as newVec } from mathlib;

public fn demo(): int {
    var v: Vec2 = newVec(1, 2);   // Vec2 来自 mathlib
    return v.x;
}
```

- **只能从其他模块导入**。不能 `import` 本项目内的符号——同一项目的不同源文件之间靠文件私有 / `public` 可见性互访。
- 导入的符号必须在源模块里被**显式导出**；只看 `export`，不看 `public`。
- 依赖库**必须提供源码**；首次编译需要连依赖一并完整编译，依赖不变后续可复用。项目之间按依赖关系组织，**禁止循环依赖**。
- `autoImport: true` 的依赖（典型是标准库）**等同于已预导入**，无需写 `import` 即可使用其导出符号。当前文件显式 `import` 的依赖也可直接使用；未导入、`autoImport: false` 的依赖符号不可见。

## 导出

```mala
export { MyClass, test };      // 一次导出多个
export test;                   // 单个导出
```

可导出的声明包括：

- 全局函数 / 全局常量 / 全局变量
- `struct`、`class`、`interface`、`enum`、`typealias`
- 运算符重载

导出的**类型会把它的全部成员一起导出**。若导出的是模板且当前项目从未用到，则 `export` 只表达"跨项目可见性"，本项目里不会生成对应代码。

```mala
// mathlib/src/vec.mala
public struct Vec2 {
    var x: int;
    var y: int;
    Vec2(x: int, y: int): x(x), y(y) {}
}

public fn makeVec(x: int, y: int): Vec2 {
    return Vec2(x, y);
}

export { Vec2, makeVec };   // Vec2 的字段 / 构造 / 方法一并导出
```

运算符导出要写带签名的形式，才能精确指定重载：

```mala
public operator==(l: String, r: String): boolean {
    if (l == null) return r == null;
    if (r == null) return false;
    return l.equals(r);
}

export operator==(String, String) -> boolean;
```

### public 与 export 的区别

| 修饰符 | 作用范围 | 说明 |
|---|---|---|
| `public` | **一个项目内部**跨源文件可见 | 只影响项目内可见性，不控制跨模块导出 |
| `export` | **跨模块**可被其他项目导入 | 让该符号出现在模块的导出符号中 |

- `public` 不能用来控制导出；没有显式 `export` 的符号不会被其他项目导入。
- 跨项目只看源模块是否 `export`，与该符号在源模块里是否 `public` 无关。
- `export` 不会放宽项目内的可见性规则（文件私有、同名遮蔽告警、项目内唯一名称等照常生效）。

## 名称冲突

两个模块导出同名符号时，直接用裸名会产生歧义，必须消歧：

```mala
import * from lib_a;
import * from lib_b;

// lib_a.print("a");  // 编译错误：不知道是哪一个 print

lib_a.print("a");      // 用 模块名.符号名 限定
lib_b.print("a");
```

也可以在导入时起本地别名（`<原名> as <别名>`）：

```mala
import { print as m1Print } from lib_a;
import { print as m2Print } from lib_b;

m1Print("a");
m2Print("a");
```

## 相关页面

[编译配置](#doc:languagebasics/compilationconfig#) · [原生函数](#doc:languagebasics/nativefunctions#) · [语法糖总览](#doc:languagebasics/syntaxsugar#)
