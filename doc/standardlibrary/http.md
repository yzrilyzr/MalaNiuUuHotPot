# HTTP 库

HTTP 通信基于运行时（malaruntime）提供的底层 socket native 接口，例如 `_cccccccc_socket_open(): long` 等；在这些原语之上可以用标准库容器与字符串工具封装请求与响应的处理逻辑。

native 接口的声明方式见[原生函数](#doc:languagebasics/nativefunctions#)，函数表来源与配置见[编译配置](#doc:languagebasics/compilationconfig#)。异步收发可结合[异步编程](#doc:languagebasics/async#)中的 async/await 形态组织；lang / collections / malaruntime 等标准库组成见[标准库概览](#doc:standardlibrary/system#)。

## 相关页面

- [标准库概览](#doc:standardlibrary/system#)——lang / collections / malaruntime 与翻译词典
- [原生函数](#doc:languagebasics/nativefunctions#)——native 声明与调用约定
- [异步编程](#doc:languagebasics/async#)——async/await 形态
