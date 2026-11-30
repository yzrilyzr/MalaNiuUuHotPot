# 弱引用

`WeakRef<T>` 是对受自动管理对象的**弱引用**：它不增加强引用计数，因此不会阻止对象被回收。典型用途是缓存、观察者，以及避免 A→B→A 的循环引用。

## 创建与提升

```mala
var sharedObj: MyObj = new MyObj();
var weak: WeakRef<MyObj> = sharedObj;   // 绑定：强引用计数不变
```

对象仍存活时可以把弱引用**提升为强引用**；强引用归零（对象已销毁）后返回 `null`：

```mala
var strong: MyObj = weak.get();
if(strong == null){
    print("对象已销毁");
}else{
    strong.method();
}
```

判断对象是否还活着而不提升为强引用，用 `alive()`：

```mala
if(weak.alive()){
    print("对象仍存活");
}
```

`WeakRef<T>` 提供的接口是 **`get(): T`** 与 **`alive(): boolean`**（分别返回强引用或 `null`、返回存活布尔值）。

## 生命周期规则

- 弱引用不参与强引用计数；对象被最后一个强引用释放后就会析构。
- 只要还有弱引用存在，`get()` 就安全地返回 `null`，而不是拿到一个失效的地址。
- 弱引用**不能绑定** `newraw` 出来的对象（见 [对象生命周期](#doc:objectoriented/objectlifetime#)）。

:::warning
多线程场景下，`alive()` 为真或 `get()` 刚返回后，对象仍可能在本线程使用之前被其他线程释放。需要稳定持有时请先把弱引用提升为强引用。
:::

相关页面：[对象生命周期](#doc:objectoriented/objectlifetime#) · [类与对象](#doc:objectoriented/classesandobjects#) · [别名引用](#doc:objectoriented/referencealias#)
