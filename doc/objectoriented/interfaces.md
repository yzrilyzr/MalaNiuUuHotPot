# 接口：契约、默认方法与多实现

`interface` 只声明**方法**，**不能声明字段**。类不能继承类，但可以实现**多个接口**；接口也可以继承多个接口。接口成员**默认 public**（可省略修饰符），实现接口的 `override` 方法自动成为 public。需要共享数据时用组合而不是继承。

## 三种方法形态

```mala
interface I1{
    virtual fn pureVirtualFunc();       // 纯虚：无方法体，实现类必须 override
    virtual fn defaultVirtualFunc(){}   // 默认虚：有方法体，可选 override
    fn finalFunc(){}                    // 非虚 = final：实现类不可覆写
}
```

| 形态 | 写法 | 实现类 |
|---|---|---|
| 纯虚方法 | `virtual fn f();` | **必须** `override` 实现 |
| 默认虚方法 | `virtual fn f(){}` | 可选 `override`；不写就用默认实现 |
| final 方法 | `fn f(){}`（无 `virtual`） | 不可覆写；写了 `override` 或同名隐式覆盖都是编译错误 |

实现虚方法时 **`override` 关键字是强制的**（接口标注了 `virtual` 就必须加）：

```mala
class C1: I1{
    override fn pureVirtualFunc(){}              // 必须实现
    // fn pureVirtualFunc(){}                    // 编译错误：缺 override
    // override fn finalFunc(){}                 // 编译错误：final 不可覆写
    // fn finalFunc(){}                          // 编译错误：不可隐式覆盖
}
class C2: I1{
    override fn pureVirtualFunc(){}
    override fn defaultVirtualFunc(){
        I1.this.defaultVirtualFunc();           // 可选：调用接口的默认实现
    }
}
```

组合示例（用字段对象代替"继承字段"）：

```mala
interface Animal{
    virtual fn speak(): void;                  // 纯虚
    fn run(): void{ print("Animal run"); }     // final，不能覆写
    virtual fn walk(): void{ print("Animal walk"); }
}
class AnimalData{
    var name: String;
    AnimalData(name: String): name(name){}
}
class Dog: Animal{
    private var data: AnimalData;
    Dog(name: String){ this.data = new AnimalData(name); }
    override fn speak(){ print(data.name + " barks."); }
    fn wagTail(){ print("Wagging tail"); }
}
var dog: Dog = new Dog("Buddy");
dog.run();      // Animal run（final 方法）
dog.speak();    // Buddy barks.
dog.wagTail();
```

## 多父接口冲突与显式覆写

多个父接口里有**同签名**方法时，实现类/子接口**必须显式 `override`**，不能静默合并。实现类里可以用 `I1.this.method()` 指定调用哪个父接口的默认实现；但**纯虚方法没有默认体，不能这样调用**。

```mala
interface I1{ virtual fn test(){ print("1"); } }
interface I2{ virtual fn test(){ print("2"); } }
interface II{ virtual fn test(); }               // 纯虚，无默认体

interface I3: I1, I2, II{
    override virtual fn test(){
        I1.this.test();     // OK：调用默认实现
        I2.this.test();
        // II.this.test();  // 编译错误：纯虚方法没有可调用的默认体
    }
}
class C1: I1, I2{
    override fn test(){
        I2.this.test();     // 只调用 I2 的默认实现
    }
}
class C2: I3{
    // I3 已经 override 过，可不写
}
```

注意：**相同签名的抽象方法**在多个父接口里出现时合并视为一个方法，实现类实现一次即可；只有**带默认体**的同签名方法才要求显式消歧。

## 泛型接口

接口可以带模板参数，实现时用具体实参（如 `I<int>`）；泛型接口的方法本身**不能是模板**（见下节）。

```mala
interface MyInterface<T>{
    virtual fn get(): T;
}
class SomeClass: MyInterface<int>{
    override fn get(): int { return 2; }
}
class AnotherClass3<T>: MyInterface<T>{          // 模板参数可以透传
    var value: T;
    override fn get(): T { return value; }
}
```

## 虚函数不能是模板

虚函数在运行期确定调用哪个实现，模板在编译期按实参确定具体类型，两者不能同时使用，所以**虚函数不能使用模板参数**：

```mala
interface MyIf<T>{
    // virtual fn doSomething<U>(a: T, b: U);      // 编译错误
    // virtual fn doSomething<U>(a: T, b: U) {}    // 编译错误
}
```

## 接口的其他规则

- **不能实例化接口**：`new I1()` 编译错误；`Object` 是唯一的根类型例外。
- `instanceof` 只判断、不窄化类型：`if(a instanceof Dog)` 命中分支里调用 `Dog` 特有方法仍需 `cast<Dog>(a)`。
- 接口方法默认 public，`override` 后也自动是 public，可以省略修饰。
- 类实现接口必须完整实现所有纯虚方法，不允许"抽象类"这种中间状态。

相关页面：[类与对象](#doc:objectoriented/classesandobjects#) · [方法重载](#doc:objectoriented/methodoverloading#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) · [模板泛型](#doc:languagebasics/generics#)
