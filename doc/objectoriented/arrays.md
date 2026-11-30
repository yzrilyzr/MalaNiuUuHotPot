# 数组类型

`T[]` 与 `Array<T>` 在语法上**完全等价**，`T[]` 是写法上的简写。数组定长，有只读属性 `length`。

## 数组的几种形态

| 写法 | 形态 | 存储位置 / 生命周期 |
|---|---|---|
| `var a: int[32];` | 定长栈数组 | 在当前作用域分配，出作用域即失效 |
| `var a: int[] = [1,2,3];` / `var a = [1,2,3];` | 共享数组对象 | 元素由数组持有，生命周期自动管理 |
| `var a: Array<const int> = [1,2,3];` | 只读元素数组 | 不能修改元素 |
| `var a: int[] = new int[32];` | 堆数组对象 | 长度 32，生命周期自动管理 |

一句话规则：**带 `=` 的字面量给数组对象；`T[n]` 定长声明给栈数组；`Array<const T>` 的元素不可写**。

## 数组字面量

字面量分两类：

- **能确定的字面量**：元素全是编译期常量时直接生成数组对象，元素逐项就位。
- **含运行期值的字面量**：只要含对象引用或非常量构造，就先创建数组，再逐个元素赋值。

```mala
var a = [1, 2, 3];                       // int[]，数组对象
var b = [null, new MyClass(), null];     // 含对象引用 → 逐元素生成
// 等价写法（示意）：
// var a = new Array<int>(3); a[0] = 1; a[1] = 2; a[2] = 3;
```

`var a = [];` 无法推断元素时默认 `Object[]`。超大数组不宜写进源码。

## 元素类型推断

数组字面量的元素类型取"最具体公共父类型"，`null` 不参与推断：

```mala
interface IBox{}
interface IShape{}
class Box: IBox{}
class Box2: IBox, IShape{}
class Box3{}
class Box4: IBox, IShape{}

var a = [null, null, null];                        // Object[]
var b = [null, new Box()];                         // Box[]
var c = [null, new Box(), new Box2()];             // IBox[]（最具体公共父接口）
var d = [null, new Box(), new Box2(), new Box3()]; // Object[]（只剩 Object 公共）
var d1 = [null, new Box2(), new Box4()];           // Object[]：IBox/IShape 两个极大元，歧义
var d2 = [null, new Box(), new Box2(), new Box4()];// IBox[]
var e = [1, 2, new Box()];                         // Object[]（装箱）
// var f = [1, 2, Vec2()];      // 编译错误：值类型不一致（int, Vec2）
// var g = [Vec3(), Vec2()];    // 编译错误：值类型不一致
// var h = [Vec2(), null];      // 编译错误：无法装箱 struct
```

## 元素只读与容器只读

这两个位置完全不同：

- `Array<const int>`：**元素只读**。注意 `const int[]` 写法并不是它——`const int[]` 等价于 `const Array<int>`。
- `const Array<int>`：**容器槽位只读**（变量/字段本身不能重绑定），元素仍可写。

```mala
var ro: Array<const int> = [1, 2, 3];  // 元素只读，不能 ro[0] = 9
const box: Array<int> = [1, 2, 3];     // 容器不重绑定，元素可以改
// box = [4, 5];                       // 编译错误：const 槽位
```

只读元素类型只能赋给 `Array<const T>` 类型的数组。

## 栈上定长数组

```mala
{
    var a: int[32];
    print(a[0]);        // 默认全 0
    print(a.length);    // 32
}
```

限制：

- 长度必须**编译期就能得出**。
- 只能存**基本值类型 / 不含引用的平凡可拷贝 struct**；**不能存对象引用**。
- 栈数组释放时**不会调用元素析构函数**，也不会释放其中的对象引用。建议只存平凡可拷贝类型。
- **不能被闭包捕获**，只能在当前作用域访问，不可扩展生命周期。
- 作为函数参数传递时按视图传递，底层内存仍由当前作用域管理。

## 拷贝与元素所有权

- 数组拷贝用 `System.arraycopy<T>(src, srcOff, dst, dstOff, len)`：元素按各自类型的语义复制。
- 数组对象拥有自己的元素缓冲区，并负责释放其中的对象引用；栈数组 / 只读视图不拥有底层内存。
- 下标访问 `arr[i]` 返回元素借用；越界检查用 `at()`，`[]` 不检查。
- 每个元素类型各自实例化出一个具体数组类型，因此 `Box[]` **不能**赋值给 `IBox[]`（数组不支持协变）。

## 多维数组的安全访问

```mala
var len = arr?.[2]?.[3]?.length;   // 任一维缺失返回 -1，不抛异常
```

`?.` 链的规则与接收者限制见 [安全访问链](#doc:objectoriented/safeaccess#)。

相关页面：[安全访问链](#doc:objectoriented/safeaccess#) · [字符串](#doc:objectoriented/strings#) · [结构体](#doc:objectoriented/structs#) · [对象生命周期](#doc:objectoriented/objectlifetime#) · [模板泛型](#doc:languagebasics/generics#)
