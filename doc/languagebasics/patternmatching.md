# 模式匹配

`match` 是一种语法糖，本质是按 case 顺序排列的 `if/else` 链。它既好读，又保证匹配对象只求值一次。

## 规范语义

- `match` 既可以是**语句**，也可以是**表达式**（作为值参与初始化）。
- **表达式形态必须有 `default`**；语句形态可以省略。
- case 按**源码顺序**依次判断，命中即执行对应分支；分支判断顺序与 case 书写顺序一致。
- case 条件可以是任意运行时表达式（`case A + B`、`case getSomeType()`），因此按值逐个比较，不要求编译期常量。
- 支持 guard 绑定：`case val if(cond) -> ...`，先把匹配到的值绑到 `val`，再在同一分支块里判断 `cond`。
- 结果类型规则：
  - 所有分支同一类型 → 取该类型；
  - 数值类型混合 → 取较宽的数值类型；
  - 值类型与引用类型混合 → 取 `Object`，分支赋值时自动装箱（见 [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)）。

## 源码示例

```mala
var a: int = match(obj.type){
    case "12" -> 2;
    case A + B -> 3;
    default -> 0;
};

var b: Object = match(obj.type){
    case "12" -> 2;              // 自动装箱 Integer
    case a + b -> 3;             // 自动装箱 Integer
    case "34" -> 3.0;            // 自动装箱 Double
    case "56" -> new MyClass();  // 引用类型
    case getSomeType() -> "Test";
    case val if(val instanceof Integer) -> val + 2;  // guard 绑定
    case val if(val instanceof String) -> val.length;
    default -> "Unknown: " + 123;
};
```

语句形态（可省略 `default`）：

```mala
match(obj.type){
    case "12" -> print("twelve");
    case "34" -> print("thirty-four");
}
```

## 等效代码

核心动作是：把匹配对象只求值一次，提到一个临时量 `var __match = subject;`；然后按 case 顺序生成嵌套 `if/else`；结果写进一个按结果类型声明的临时量。

第一个例子等效于：

```mala
var __match = obj.type;          // subject 只求值一次
var __mr: int;
if(__match == "12"){
    __mr = 2;
}else if(__match == A + B){
    __mr = 3;
}else{                           // default
    __mr = 0;
}
var a: int = __mr;
```

带 guard 的分支在对应的 else 块里**先绑定、再判断**：

```mala
var __match = obj.type;
var __mr: Object;
if(__match == "12"){
    __mr = cast<Integer>(2);     // 结果类型是 Object 时，分支赋值自动装箱
}else if(__match == a + b){
    __mr = cast<Integer>(3);
}else{
    var val = __match;           // guard 绑定
    if(val instanceof Integer){
        __mr = cast<Integer>(val + 2);
    }else if(val instanceof String){
        __mr = val.length;
    }else{
        __mr = new String("Unknown: 123", StringEncoding.UTF8);
    }
}
var b: Object = __mr;
```

要点：

- `var __match = subject;` 保证 subject 不会被重复求值（subject 里可能有 `getSomeType()` 这类带副作用的调用）。
- guard 中 `val` 的作用域仅限该 case 分支块；不同 case 可以复用同名 `val`。
- 结果临时量按**结果类型**声明，各分支赋值走隐式装箱或数值拓宽；这与 [重载解析](#doc:objectoriented/methodoverloading#) 与 [类型转换](#doc:languagebasics/typeconversion#) 的口径一致。
- 字符串字面量按普通 `String` 对象使用，上面写成 `new String("...", StringEncoding.UTF8)` 是为了展示其对象形态。

## 相关页面

[语法糖总览](#doc:languagebasics/syntaxsugar#) · [运算符优先级](#doc:languagebasics/operatorprecedence#) · [类型转换与装箱拆箱](#doc:languagebasics/typeconversion#)
