# 异步编程

`async` / `await` 是一种语法糖：函数本体就是普通函数，"异步"由标准库的任务池完成。

## 规范语义

- `async fn f(...)`：把 `f` 声明成一个可提交给**全局任务池**的函数；函数体本身与普通函数完全相同。
- `async("PoolName") fn f(...)`：同上，但指定任务池名。
- `await f(...)`：把 `f` 提交到对应池，并**在当前线程等待**结果，语义上等价于"提交任务 → 取得并等待结果"。
- `AsyncTask` 是任务池管理器，内部是线程池实现：线程池可提交 `Runnable` 或 `Callable`，返回 `Future<V>`；`Future.get()` 阻塞等待任务完成并拿到结果。标准库背景见 [sys_async_lib](#doc:standardlibrary/sys_async_lib#)。

## 源码示例

```mala
async fn myFunc(): int{
    return 0;
}

async("PoolName") fn myFunc2(): int{
    return 0;
}

var a = await myFunc();
var b = await myFunc2();
```

## 等效代码

```mala
fn myFunc(): int{
    return 0;
}

fn myFunc2(): int{
    return 0;
}

var a = AsyncTask.getGlobalPool().post(myFunc).get();
var b = AsyncTask.getPool("PoolName").post(myFunc2).get();
```

要点：

- `async` 修饰符只是告诉语言该函数可被提交到任务池；等效形式里它就是普通 `fn`。
- `await` 不再存在：调用点被改写成"取池 → `post(函数引用)` → `get()`"的普通调用链。
- 函数引用 `myFunc` 作为可调用对象传入（无捕获函数/无捕获 lambda 可隐式转函数指针，见 [闭包捕获](#doc:languagebasics/closurecapture#)）。
- 字符串池名 `"PoolName"` 按普通 `String` 值使用。

## 相关页面

[语法糖总览](#doc:languagebasics/syntaxsugar#) · [闭包捕获](#doc:languagebasics/closurecapture#) · [sys_async_lib](#doc:standardlibrary/sys_async_lib#)
