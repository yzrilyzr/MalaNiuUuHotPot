# JSON 字面量

JSON 对象字面量是一种语法糖：运行时构造标准库容器，而不是一种新的数据结构。

## 规范语义

- **最外层仅支持 JSON 对象字面量**。想写数组请写成对象的成员，或直接用普通数组字面量 `[...]`。
- 键可以是标识符（`a`）或字符串（`"a-1"`）；两者都当作字符串键。
- `JSONObject` 保持插入顺序。
- 内层数组是 `JSONArray`。
- 内层建议放能被 JSON 化的对象；值统一按 `Object` 存放，因此数字、布尔值会装箱（见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)）。

## 源码示例

```mala
var js: JSONObject = {
    a: true,
    "a-1": 1234.0,
    b: {
        c: [1, 2, 3]
    }
};
```

## 等效代码

等效形式是对标准库容器的普通构造与方法调用：

```mala
var __obj0 = new JSONObject();
__obj0.put("a", cast<Object>(true));                 // Boolean
__obj0.put("a-1", cast<Object>(1234.0));             // Double

var __obj1 = new JSONObject();
var __arr0 = new JSONArray();
__arr0.add(cast<Object>(1));                         // Integer
__arr0.add(cast<Object>(2));
__arr0.add(cast<Object>(3));
__obj1.put("c", __arr0);                             // JSONArray 也是 Object

__obj0.put("b", __obj1);
var js: JSONObject = __obj0;
```

要点：

- 嵌套对象/数组要先求值到临时变量，再挂到父对象上——这样才能保证求值顺序与源码一致。
- `put` / `add` 的实参静态类型是 `Object`，所以原始值走装箱路径；`true` / `1234.0` 的包装类型见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#) 的映射表。
- 这里没有额外的语言机制，全部是普通的 `new`、`put` 与 `add` 调用。

## 相关页面

[语法糖总览](#doc:languagebasics/syntaxsugar#) · [数组](#doc:objectoriented/arrays#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)
