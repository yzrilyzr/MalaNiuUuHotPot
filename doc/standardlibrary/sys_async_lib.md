# 异步标准库：sys_async_lib

## 异步标准库：sys_async_lib

该模块提供线程池、异步任务调度和 `Future` 支持。

### 导入

```mala
import sys_async_lib;
```

### 类型

#### AsyncWorker

代表一个可执行异步任务的线程池或独立线程。

| 方法 | 说明 |
|------|------|
| `void submit(function<void()> task)` | 提交任务到工作队列 |
| `void submitAndWait(function<void()> task)` | 提交并阻塞直到任务完成 |
| `void waitAll()` | 等待当前所有任务完成 |
| `void shutdown()` | 关闭工作线程（不再接受新任务，等待已有任务完成） |
| `bool isShutdown()` | 检查是否已关闭 |

#### Future<T>

代表一个异步计算的结果。

| 方法 | 说明 |
|------|------|
| `T await()` | 阻塞等待结果返回 |
| `bool isReady()` | 检查结果是否就绪 |
| `void then(function<void(T)> callback)` | 设置结果就绪后的回调（线程安全） |
| `void cancel()` | 尝试取消任务（仅当任务尚未开始） |

### 全局函数

| 函数 | 说明 |
|------|------|
| `AsyncWorker getWorker(String name)` | 获取已注册的线程池（由编译配置或 VM 预先创建） |
| `AsyncWorker createWorker(String name, int threadCount)` | 创建新的线程池 |
| `void sleep(int milliseconds)` | 当前线程休眠（非阻塞 VM 其他线程） |

### 使用示例

```mala
import sys_async_lib;

// 获取默认工作线程（名称 "default"）
var worker = sys_async_lib.getWorker("default");

// 提交异步任务
var future = worker.submit(() -> {
    sys_async_lib.sleep(100);
    return 42;
});

print("Doing other work...");
var result = future.await();
print("Result: " + result);
```

### 与 async 关键字的集成

`async` 函数默认使用名为 `"default"` 的 `AsyncWorker`。也可以显式指定：

```mala
async("compute") int heavy() { ... }
```

这要求 VM 启动时已注册名为 `"compute"` 的工作线程。

### 编译配置

可以在 `mala.json` 中预定义线程池：

```json
{
  "asyncWorkers": [
    { "name": "default", "threads": 4 },
    { "name": "io", "threads": 2 },
    { "name": "compute", "threads": 8 }
  ]
}
```

### 注意事项

- `Future<T>` 是非可复制类型（移动语义）。当赋值给其他变量时，原 `Future` 变为无效。
- 在 `try-catch` 块中调用 `await()` 时，任务中抛出的异常会传播到 `await()` 调用点。
- 线程池的默认栈大小由 VM 决定（通常 1MB）。