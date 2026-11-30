# 编译配置

项目根目录的 `mala.json` 提供编译配置：模块名称、版本、指令集与 native 函数表、标准库映射、优化选项、依赖列表等。它决定模块名、符号可见性以及项目可以使用哪些能力。模块之间按依赖关系组织，禁止循环依赖，详见[模块系统](#doc:languagebasics/modules#)。

## 完整配置示例

```json
{
  "name": "MyApp",
  "version": "1.0.0",
  "description": "app",
  "instruction": "xxx.jo",
  "nativeFunctions": "xxx.jo",
  "independentSymbolFile": true,
  "obfuscator": true,
  "stdTranslate": "xxx.properties",
  "optimizeLevel": 0,
  "dependencies": [
    {
      "name": "std",
      "type": "file",
      "version": "1.0.0",
      "autoImport": true,
      "path": "xxx"
    },
    {
      "name": "somelib",
      "type": "file",
      "version": "1.0.0",
      "autoImport": true,
      "path": "xxx"
    }
  ],
  "repositories": [],
  "compilerOptions": {
    "genericStrategy": "{erase-refs | monomorphize}"
  }
}
```

## 字段说明

| 字段 | 含义 |
|---|---|
| `name` | 项目 / 模块名，决定模块名与产物文件名 |
| `version` | 项目版本，参与依赖版本匹配 |
| `description` | 项目描述 |
| `instruction` | 指令集描述文件；全部项目统一使用当前主项目的，禁止混用 |
| `nativeFunctions` | native 函数表；同样全部项目统一使用当前主项目的，禁止混用 |
| `independentSymbolFile` | 是否产出独立符号文件 |
| `obfuscator` | 可选的名称混淆 / 花指令开关；不改变程序行为 |
| `stdTranslate` | 标准库名称映射文件（如 `xxx.properties`），指明标准库类型对应的名称 |
| `optimizeLevel` | 优化级别 |
| `dependencies` | 依赖列表，每项含 `name` / `type` / `version` / `autoImport` / `path` |
| `repositories` | 仓库配置 |
| `compilerOptions.genericStrategy` | 泛型策略：`erase-refs`（泛型擦除）或 `monomorphize`（完全单态化，默认语义） |

`obfuscator` 属于**可选功能**，不在语言语义内：开启后只对产物做名称混淆 / 插入花指令，不改变程序行为。

非法 / 格式错误的 `dependencies`、`repositories` 条目会**编译报错**，不会被静默跳过。

## 依赖与 autoImport

每个依赖项的字段：

- `name`：依赖项目名（也是模块名）。
- `type`：依赖类型（`"file"` 表示本地源码项目）。
- `version`：版本约束。
- `path`：源码项目路径。
- `autoImport`：为 `true` 时，该依赖的导出符号**等同于已经 `import` 过**。

`autoImport` 直接影响可见性：

- 当前项目内可见的符号：本项目的 `public` 符号、当前文件显式 `import` 的依赖导出符号，以及 `autoImport: true` 依赖（如 `std`）的导出符号。
- 显式导入写法：`import { MyClass, GlobalVar as LocalName } from SomeModule;` 或 `import * from AnotherModule;`。
- `autoImport: false` 且当前文件没有显式 `import` 的依赖，其符号不可见。
- 跨项目符号只看它在依赖项目里是否 `export`，不看是否 `public`；`public` 只控制**项目内**可见性。

```mala
import { Box } from somelib;
import * from std;

var b: Box = new Box();
```

见 [模块与导入导出](#doc:languagebasics/modules#)。

## 依赖关系

- 必须先确定依赖关系，再根据 import / export 关系判断可见性；**禁止项目间循环依赖**。
- 被依赖的库**必须提供源码**；首次需要完整编译整个依赖，后续依赖不变可不重复编译。
- 模板默认是源码集成的：`export` 的模板作为源码进入使用方项目，用到时才会产生对应代码。

## 相关页面

[模块系统](#doc:languagebasics/modules#) · [原生函数](#doc:languagebasics/nativefunctions#) · [语法糖总览](#doc:languagebasics/syntaxsugar#)
