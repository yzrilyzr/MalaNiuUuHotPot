# 符号命名规则

编译器生成的符号名遵循统一规则，链接器、导出表、`.vsym` 都用这套名字。**符号 mangle 规则必须统一**，否则跨模块导入 / 导出会解析失败。本篇只讲"名字长什么样"；什么能编译见[编译期规则](#doc:compiler/compilationrules#)，导出/导入的语义见[模块系统](#doc:languagebasics/modules#)。

## 函数与方法

基本形态（规范摘要写作前一段，实际产物通常还带 `->返回类型` 后缀）：

```
moduleName_className_funcName_argCount_argType1_argType2_...->returnType
moduleName_funcName_argCount_argType1_argType2_...->returnType
```

- 第一段是**模块名**（来自 `mala.json` 的 `name`），不是源文件名。
- 类 / 结构体方法在模块名之后多一段**类型名**；全局函数没有这一段。
- `argCount` 是形参个数，后面依次是各形参的**规范化类型名**；末尾 `->` 后是规范化返回类型（`void` 也写出来）。
- 类型名必须先过 `CodeUtil.normalizeTypeName` 归一化再参与 mangle。`sizeOfTypeForWidth` 只认归一化名字：传 `"int"` 会静默返回 8，拿原始名字算宽度会跨步写坏内存。

例子（示意，名字细节以当前产物为准）：

```mala
// 模块 mathlib，文件 vec.mala
public fn makeVec(x: int, y: int): Vec2 { ... }

public class Vec2 {
    public fn length(): int { ... }
}
```

对应形态大致为 `mathlib_makeVec_2_int32_int32->Vec2` 与 `mathlib_Vec2_length_0->int32`（类方法的类名段随可见性变化，见第三节）。

## 类型元数据标签

编译器为类型生成放在 rodata 的元数据，标签按 `TypeMeta` 规则生成：

| 元数据 | 布局 / 标签要点 |
|---|---|
| `ClassMeta` / `TypeMeta` | 按 `TypeMeta` 规则命名；内容：+0 `type_id`、+8 `class_name`、+16 `instance_size`、+24 `field_count`、+32 `fields`、+40 `vtable`、+48 `interfaces`、+56 `module` |
| `VTable` | +0 `slot_count`，+8 起是各接口方法槽；末尾还有一个**不计数入 slot_count** 的释放桩（ARC 按实际类型派发析构用） |
| `InterfaceSlot` | 16 字节/槽：`interface_id` 在 +0，`vtable_offset` 在 +8，`interface_id == 0` 终止遍历 |
| 接口槽签名 | `name/count:t1;t2`（类型归一化后用 `;` 分隔）。⚠️ 只写 `name/count` 会把 `write(int)` 与 `write(byte[])` 合并成同一个槽，导致错误分派（C-162） |

`type_id` 用类型**运行时名**（见下）做 FNV-1a 63 位散列，跨源文件稳定；碰撞只告警。VTable 槽在加载期由重定位绝对化，跨模块虚调用直接跳绝对 pc。

## public 与文件私有的 mangle 差异

顶层符号的可见性**会改变 mangle 名称**，但不改变字节码结构：

| 情况 | 全局 mangle | 类型运行时名 |
|---|---|---|
| `public` 顶层 | `g_v__<名字>`（无文件名前缀） | 源码名 |
| 文件私有顶层 | `g_v_<源文件>_<名字>` | `<名字>@<源文件>` |

```mala
var a: int;            // g_v_main_a（main 文件私有）
public var b: int;     // g_v__b（项目级）
```

`TypeSymbol.sourceName`（null = public）与 `runtimeName()` 决定类型名；mangle、元数据名、`type_id`（FNV-1a(runtimeName)）全部走 `runtimeName()`。但传给代码生成的 `ownerType` 必须保留**源码名**，否则类型推断会失败。

> 跨文件引用文件私有符号是**编译错误**（S2 校验）；`public` 只解决项目内可见性，跨模块仍只看 `export`。见[编译期规则](#doc:compiler/compilationrules#)。

## 运算符导出

运算符可以全局重载，导出时必须带**签名限定**，才能精确指定重载：

```mala
public operator==(l: String, r: String): boolean {
    if (l == null) return r == null;
    if (r == null) return false;
    return l.equals(r);
}
public operator!=(l: String, r: String): boolean {
    return !(l == r);
}

export operator==(String, String) -> boolean;
export operator!=(String, String) -> boolean;
```

只收名字的签名式 export 会破坏 round-trip，所以签名是导出表的一部分。约束：`operator[]` **强制为成员**、`operator=` 由编译器固化（用户不许写）。见[运算符重载](#doc:languagebasics/operators#)。

## 模板实例与 _module_load_

- 模板单态化实例的 mangle 带具体类型。普通推导实例保持 `substituteMangle(tpl.name, subst)`；**显式模板实参**（`test<int>(5)` / `&test<int>`）在实例 base 名已被具体函数或另一组实参占用时，才追加 `[tpl:<args>]` 后缀来消歧：

```
f_main_test_1_int32_->int32          // 具体函数 / 普通实例
f_main_test_1_int32_->int32[tpl:int32]  // 显式实例化，避免冲突
```

- 被编译器合成的 `_module_load_`（模块初始化）在导出表里是**裸名** `_module_load_`，不带参数签名，类型为 `KIND_FUNCTION`；宿主 / 依赖方按名字查。见[模块加载](#doc:compiler/moduleloading#)。
- 跨模块模板实例按 COMDAT 去重：谁用谁生成，同名实例只留一份；符号上的 `ownerModule` 决定代码在哪发射，别在使用方重复生成定义模块已有的实例。
