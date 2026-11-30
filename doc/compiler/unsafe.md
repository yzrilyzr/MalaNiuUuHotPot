# 不安全操作与原始指针

Mala 的语言核心是`语言默认安全，危险显式`。**没有**一个叫 `unsafe {}` 的语言块，也**没有**已确认的 `@unsafe` 注解——规范里说的"危险显式"指的是：`newraw` / `delete` / 原始指针算术 / 强制 `cast` / native 调用 / 内存类 `__niuuu_*` 内建这些操作本身就是显式的、可审计的，编译器在**能检查的地方 fail-closed**（报编译错误），检查不到的地方由程序员负责。不要把别处看到的 `unsafe { ... }` 或 `@unsafe` 当成 Mala 已落地的语法。

## 默认安全模型

- `class` 对象用 **ARC 引用**（`std::shared_ptr` 语义）：复制即 retain，赋值先 retain 新值再 release 旧值，退出作用域 release。
- `T&` 是**借用**（非计数别名）：不触发 ARC，但生命周期受编译期检查，不可重绑定，不能绑定到临时对象或逃出被借对象的作用域。
- 这两条规则现在都在 AST Lowering 阶段（S6.2 `ArcLowering` + S6.5 `ArcOwnership`）插入，见[别名引用](#doc:objectoriented/referencealias#)与[对象生命周期](#doc:objectoriented/objectlifetime#)。

```mala
var a = new MyClass();        // ARC 引用，sRef = 1
var b: MyClass& = a;          // 借用，不计数
var c: MyClass = b;            // 读取借用值并 retain，sRef = 2
```

什么时候才需要"危险操作"：实现自定义分配器 / 容器、与宿主 C ABI 交互、调试内存问题、需要精确控制对象头或字段布局时。日常代码优先用 `String` / `Array<T>` / 容器。

## new T 与 newraw T

两者内存布局**完全一样**（`[strong:8][weak:8][ClassMeta*:8][字段...]`），但初始化状态与管理方式天差地别：

| 维度 | `new MyClass()` | `newraw MyClass()` |
|---|---|---|
| 返回类型 | `MyClass`（ARC 引用） | `long`（对象头在内存中的位置） |
| `strong_ref` 初值 | **1**（活着） | **0**（未激活） |
| 构造调用 | 自动调用 | 自动调用 |
| 字段初始化 | 按声明初始化 | 按声明初始化 |
| 析构 | ARC 归零时自动 | 手动释放时调用 |
| 出作用域 | 自动 release | 什么都不做 |
| 纳入 ARC | 是 | **完全没有** |
| `WeakRef` / `instanceof` | 可以 | WeakRef 不行（sRef=0），instanceof 可以 |

```mala
var obj = new MyClass(42);              // 安全：ARC 接管

var addr: long = newraw MyClass(42);    // 危险：只是对象头的地址，sRef = 0
var adopted: MyClass = cast<MyClass>(addr); // 显式从地址构造引用，插入 retain → sRef = 1
// 此后生命周期由 adopted 接管；addr 只是数字，不再代表所有权
```

`newraw T[n]` 返回 `T*`，长度写在指针**前 8 字节**；它降级成标准库 `operator_new_array<T>(width*n, n)`，**数据区零填充由标准库分配器完成**（VM 堆是 0xcc 毒值，不清零会让 `delete[]` 把未赋值槽当对象 release 而破坏堆）。`new T[](n)` 这种写法是**编译错误**，长度必须写在方括号内。

## 原始指针的操作

```mala
class Box {
    Box() {}
    ~Box() {}
}

var box: Box = new Box();            // sRef = 1
var arr: Box* = newraw Box[20];      // 句柄指针数组，元素是引用
arr[0] = box;                        // retain，sRef = 2
arr[0] = null;                       // release，sRef = 1
delete[] arr;                        // 逐元素 release + 归还缓冲区

var a: Box* = &box;                  // 取引用槽位地址（不操作 ARC）
var e: Box = a[0];                   // 下标解引用为引用，retain
var f: Box* = a + 0;                 // 指针算术仍是句柄指针，不操作 ARC
```

- **`p + i` 是偏移量访问**：原始指针的下标/算术按元素宽度算地址，不做任何边界检查；`T*` 的 `arr[i]` 解引用为 `T`，若 `T` 是引用则赋值触发 retain。
- `delete p` 释放单个原始指针，`delete[] p` 释放数组（按前 8 字节的长度）；释放后变量变 null。释放协议走 `operator_delete` / `operator_delete_array<T>`，见[运算符重载](#doc:languagebasics/operators#)。
- **原始指针没有 ARC**，编译器不会替你 `release`；`newraw` 出来的对象不会因离开作用域自动销毁。
- **不能返回栈借用**：栈上数组 / 栈内存的地址只能在当前作用域使用，闭包也不能捕获栈数组；把它的借用返回出去会悬垂。

```mala
// 禁止：new 出来的临时对象没有持有者，借用会悬垂
// fn getBorrow(): Box& { return new Box(); }

// 允许：返回自身成员 / this 这类有持有者的 lvalue
class Data {
    var v: int;
    fn getInner(): int& { return this.v; }
}
```

## cast<T>：T / T& / T* 底层同一串位

对象引用、借用、原始指针在底层都是同一个 64 位指针，只有语义不同。因此 `cast<T*>(borrow)` 与 `cast<T&>(raw)` **只换类型不改位**，字节码形态一致；但这是高级特性，"除非你确切地知道你在干什么，否则不要使用"。

```mala
var s: int = 1;
var p: int& = s;                       // 值借用 = 地址别名
var raw: int* = cast<int*>(p);         // 借用 → 裸指针，不改位
*raw = 30;                             // 危险：直接写地址，无检查

var br: int& = cast<int&>(raw);        // 反向也一样
var obj = new MyClass();
var objPtr: byte* = cast<byte*>(obj);  // 对象引用 → 地址（对象头起点）
```

`cast` 现在降级成内建调用 `__niuuu_cast(TYPE_INFO(T), e)`，IR 按内建名发射，不认识 `cast` 这个语法节点。见[类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)。

## 内存与指令级内建（__niuuu_*）

这些是**编译器内建**，不是标准库函数：名字固定、由编译器直接发射 VM 指令，不属于可重写的 API。它们危险且必须显式使用：

| 内建 | 语义 |
|---|---|
| `__niuuu_memory_allocate(size)` / `__niuuu_memory_free(addr)` | 堆内存申请 / 释放 |
| `__niuuu_memory_copy(dst, src, len)` / `__niuuu_memory_move(dst, src, len)` | 内存复制 / 移动 |
| `__niuuu_memory_set(addr, value, len)` | 按字节填充（同 C `memset`，只取 value 低 8 位） |
| `__niuuu_stack_allocate(size)` | 在**当前栈帧**分配（移动 `sp`） |
| `__niuuu_atomic_add(addr, delta)` / `__niuuu_atomic_compare_and_exchange(...)` | 原子指令 |
| `__niuuu_retain(obj)` | 引用计数 +1（判空 + `atomic_add`） |
| `__niuuu_strong_ref` / `__niuuu_weak_ref` / `__niuuu_class_meta` | 编译期展开成对象头指针加法 |

自定义分配器的典型形态（标准库 `Object` 接口默认实现，示意）：

```mala
public static fn operator_new_array<T>(size: int, length: long): T* {
    var ptr: byte* = __niuuu_memory_allocate(size + 8);
    *cast<long*>(ptr) = length;                       // 长度写在指针前 8 字节
    __niuuu_memory_set(ptr + 8, 0, size);             // 数据区清零
    return cast<T*>(ptr + 8);
}

public static fn operator_delete_array<T>(arrPtr: T*): void {
    var ptr: byte* = cast<byte*>(arrPtr) - 8;
    if (__niuuu_is_obj_ref(T)) {
        var len: long = *cast<long*>(ptr);
        while (len > 0) {
            len -= 1;
            __niuuu_release(arrPtr + len);            // 逐元素 release
        }
    }
    __niuuu_memory_free(ptr);
}
```

`__niuuu_is_obj_ref` / `__niuuu_has_destructor` / `__niuuu_sizeof` 是**编译期求值**的内建（AST_EVAL），上表多数内存 / 原子操作是**发射指令**的内建（IR_EMIT）。完整清单见[原生函数与编译器内建](#doc:languagebasics/nativefunctions#)。

## 注解

规范里有两个与底层相关的注解（编译器生成注解表放 rodata）：

```mala
@NonJIT
fn validate() {
    // 标记不可被 JIT 优化的函数，由 VM 约定
}

@C_ABI
struct DataStruct {
    var id: int;
    var val: float;
}
```

- `@NonJIT`：适用于函数，告诉 VM 不要 JIT 该函数。
- `@C_ABI`：适用于 struct，让结构体按 C 的布局和对齐方式排列。

## 约束清单

1. 原始指针**不参与 ARC**，手动 `newraw` 必须手动 `delete` / `delete[]`。
2. 不能把临时对象 / 栈内存的借用返回出去，也不能让闭包捕获栈数组。
3. 原始指针算术与 `*p` / `p[i]` 访问**无边界检查**，越界由 VM 判定为故障并走 trap（见[异常处理](#doc:languagebasics/exceptionhandling#)）。
4. `T` / `T&` / `T*` 强转只改类型不改位；用错语义不会在编译期报错时，后果由程序员承担。
5. native 调用不受语言安全检查约束，参数布局按 [HotPotVM ABI](#doc:compiler/abi#) 的调用约定。

## 相关页面

- [别名引用](#doc:objectoriented/referencealias#)、[对象生命周期](#doc:objectoriented/objectlifetime#)——安全侧的引用/借用规则
- [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)——cast 的语义侧
- [运算符重载](#doc:languagebasics/operators#)——`operator_new` / `operator_delete` 协议
- [原生函数与编译器内建](#doc:languagebasics/nativefunctions#)、[HotPotVM ABI](#doc:compiler/abi#)——指令与调用约定
