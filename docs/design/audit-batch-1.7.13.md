# 审计高危修复 1.7.13 设计卡：UI 崩溃修复（#22、#23、#25、#26）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md`（按 1.7.3 写的）。
本卡只写 1.7.13 的 4 条，不碰其他条目。

动手前对齐记录：本地 HEAD 曾是 eb6d1d3，工作区残留 1.7.12 的改动
（内容与远端 main 一致），`git reset --hard origin/main` 对齐到 deafc5f
（tag v1.7.12）后才动手，工作区干净。下面所有行号都是当前 main
（deafc5f）上的实测行号。

## #22 选节点越界（ProxyActivity.kt:348）

审计表原文：选节点时直接用 `names[it.index]`，没判越界；同一文件 Reload
分支有 `index in names.indices` 保护，这里没有。

核实（当前 main）：属实，行号没变。

- `ProxyActivity.kt:346-351`（`Request.Select` 分支）：
  ```kotlin
  is ProxyDesign.Request.Select -> {
      withClash {
          patchSelector(names[it.index], it.name)
      }
      uiState.groups.getOrNull(it.index)?.now = it.name
      ...
  }
  ```
  `names[it.index]` 没有任何保护；下一行对 `uiState.groups` 用的却是
  `getOrNull`——同一分支里两种写法，`names` 这边漏了。
- `it.index` 从哪来：`ProxyScreen.kt:285` 是
  `val realIndex = state.groups.indexOf(group)`，`:306` 发
  `Request.Select(realIndex, name)`。点选时的下标取自当时界面上的分组
  列表。
- 点选和处理之间列表会不会变：会。`names` 是 `main()` 里的局部
  `var`（`ProxyActivity.kt:48`），`reloadNames()`（`:75-84`）会整
  个换掉它并重建 `uiState.groups`；触发点包括配置加载完成
  （`Event.ProfileLoaded`，`:109-118`，新旧名单不同就重载）、切排序
  后的 `ReloadAll`、以及 `ReLaunch`。点选请求是先进 `Channel` 再由
  `select` 循环取出来处理的，排队期间一次重载就能让 `it.index` 指向
  新名单之外（或串到另一个组）。

定案修法：取不到就忽略这次点选。

```kotlin
is ProxyDesign.Request.Select -> {
    val groupName = names.getOrNull(it.index) ?: return@onReceive
    withClash {
        patchSelector(groupName, it.name)
    }
    uiState.groups.getOrNull(it.index)?.now = it.name
    ...
}
```

注意：必须是 `return@onReceive`，不能写裸 `return`。这个分支在
`select { uiRequests.onReceive { ... } }` 里面，`onReceive` 的 lambda
不是 inline 的，裸 `return` 编译不过（想从 `main()` 非局部返回）。
带标签的写法在同仓已有先例：`LogcatActivity.kt:177`、
`RulesActivity.kt:65` 都是 `?: return@onReceive`。语义是跳过这次点
选，`select` 循环继续跑，不影响后面的请求。

## #23 launch 内外判用两张表（ProxyActivity.kt:238、375）

审计表原文：Reload 和整组测速里，越界检查在 `launch` 外面做，真正用
`names[index]` 却在异步 `launch` 里面；执行到那行时 `names` 可能已被
重载换成新列表，轻则串组、重则越界崩溃。

核实（当前 main）：属实，两处都在，行号没变；第二处比表里写的更严重。

第一处——Reload 分支（`ProxyActivity.kt:229-290`）：

```kotlin
is ProxyDesign.Request.Reload -> {
    val index = it.index
    if (index in names.indices) {          // :234，检查在 launch 外
        launch {
            val group = reloadLock.withPermit {
                withClash {
                    queryProxyGroup(names[index], ...)   // :238，真正用在 launch 里
                }
            }
            ...
            if (names[index] in pendingPickFastest) {    // :289，同在 launch 里
                pendingPickFastest.remove(names[index])  // :290，同在 launch 里
            }
        }
    }
}
```

`launch` 只是把任务排进协程，真正执行到 `:238` 时 `select` 循环早已
继续跑，中间一次 `reloadNames()`（见 #22 的触发点）就能把 `names`
换成更短的新列表——`:234` 的检查是针对旧列表的，`:238` 用的是新列
表，检查与使用之间没有同一性。轻则 `names[index]` 串到另一个组
（查错组、选错最快节点），重则 `IndexOutOfBoundsException`。

第二处——整组测速（UrlTest 分支，`ProxyActivity.kt:360-375`）：

```kotlin
is ProxyDesign.Request.UrlTest -> {
    val index = it.index
    uiState.groups.getOrNull(index)?.let { group ->   // :365，只保了 groups
        group.urlTesting = true
        ...
    }
    launch {
        withClash {
            healthCheck(
                names[index],                          // :375，launch 里裸用
                ...
            )
        }
        ...
    }
}
```

这里连 `index in names.indices` 都没有，唯一的守卫是 `:365` 对
`uiState.groups` 的 `getOrNull`——保的是另一张表（虽然平时和
`names` 一起在 `reloadNames()` 里重建、长度一致，但 `launch` 执行
时 `names` 仍可能已被换掉）。表里说“越界检查在 launch 外面做”，
对这一处要纠正：没有针对 `names` 的检查，只有针对 `groups` 的。

定案修法：两处都在 `launch` 之前先把组名存到局部变量，`launch` 里
只用这个局部变量。

Reload 分支：

```kotlin
if (index in names.indices) {
    val groupName = names[index]   // 检查通过后立刻快照，仍在 launch 外
    launch {
        val group = reloadLock.withPermit {
            withClash {
                queryProxyGroup(groupName, uiStore.proxySort)
            }
        }
        ...
        if (groupName in pendingPickFastest) {
            pendingPickFastest.remove(groupName)
        }
    }
}
```

UrlTest 分支：

```kotlin
is ProxyDesign.Request.UrlTest -> {
    val index = it.index
    val groupName = names.getOrNull(index) ?: return@onReceive
    uiState.groups.getOrNull(index)?.let { group ->
        group.urlTesting = true
        pendingTestGroups += group.name
        ...
    }
    launch {
        withClash {
            healthCheck(
                groupName,
                TestSource.effectiveUrl(uiStore.testSourceUrl),
            )
        }
        ...
    }
}
```

`groupName` 的快照必须放在打“测速中”标记之前：下标已失效时整次
请求直接跳过，不留一个永远不清的 `urlTesting`。`launch` 里的
`uiState.groups.getOrNull(index)`（Reload 分支 `:242`）本身已是
`getOrNull`，不用动。

本文件里已有同款安全写法可对照：`TestNode` 分支用 `it.node`、
`PickFastest` 分支用 `groupState.name`，进 `launch` 的都是点选时
就定下来的值，不是从 `names` 现取。

## #25 剪贴板非文字空指针（AccessControlActivity.kt:136）

审计表原文：剪贴板里不是文字（比如复制了一张图）时点“从剪贴板导
入”，`getItemAt(0).text` 是 null，直接 `.split` 会空指针闪退。

核实（当前 main）：属实，行号没变。

```kotlin
AccessControlActivity.kt:132-140
AccessControlDesign.Request.Import -> {
    val clipboard = getSystemService<ClipboardManager>()
    val data = clipboard?.primaryClip

    if (data != null && data.itemCount > 0) {
        val packages = data.getItemAt(0).text.split("\n").toSet()  // :136
        ...
    }
    uiState.selectionTick++
}
```

- `getItemAt(0)` 本身不会越界：`:135` 已判 `data != null &&
  data.itemCount > 0`，第 0 项一定存在。越界不是问题，不用再加判。
- 真正的问题是 `getItemAt(0).text`：`ClipData.Item.text` 在剪贴板
  里不是文字时（复制了一张图、一个文件等）就是 null，`:136` 对 null
  直接 `.split("\n")`，Kotlin 里这是空指针闪退。
- 空文字（`""`）不在本条范围内：`"".split("\n")` 得到 `[""]`，
  与包名取交集为空，等于清空选择——是现有行为，不改。
- 入口文案：`design/.../AccessControlScreen.kt:203` 的按钮是
  `DesignR.string.import_from_clipboard`（“从剪切板导入”）。

定案修法：判空，text 为 null 时提示“剪贴板里没有文字”（二选一里
选“提示”，不选“直接忽略”）。

```kotlin
AccessControlDesign.Request.Import -> {
    val clipboard = getSystemService<ClipboardManager>()
    val data = clipboard?.primaryClip

    if (data != null && data.itemCount > 0) {
        val text = data.getItemAt(0).text
        if (text == null) {
            launch {
                uiState.snackbarHostState.showSnackbar(
                    getString(DesignR.string.clipboard_no_text),
                )
            }
        } else {
            val packages = text.split("\n").toSet()
            val all = uiState.apps.map(AppInfo::packageName).intersect(packages)

            selected.clear()
            selected.addAll(all)
        }
    }

    uiState.selectionTick++
}
```

选“提示”不选“直接忽略”的理由：用户是主动点了导入才走到这里，
什么都不发生、连个说法都没有，看起来像按钮坏了。提示的通路是现
成的，不用新接线：

- `AccessControlUiState`（`AccessControlScreen.kt:56-68`）本来就有
  `val snackbarHostState = SnackbarHostState()`，`Scaffold` 的
  `snackbarHost` 已经接上（`:109`），Activity 手里的 `uiState` 就
  是这个对象。
- `showSnackbar` 是挂起函数，直接调会挂住事件循环，所以包一层
  `launch { ... }`——和 `ProxyActivity.kt` 里两处
  `showSnackbar` 的写法一致（`PatchMode` 分支、Reload 分支的
  “已选最快节点”提示都是 `launch` 包着调的）。

新串 `clipboard_no_text`（design 模块，`DesignR`）：

- `design/src/main/res/values/strings.xml`：
  `<string name="clipboard_no_text">No text in clipboard</string>`
- `design/src/main/res/values-zh/strings.xml`：
  `<string name="clipboard_no_text">剪贴板里没有文字</string>`
- `design/src/main/res/values-zh-rTW/strings.xml`：同上繁体
  （`剪貼簿裡沒有文字`）。
- 其余语言（ja/ko/ru/vi 等）先不补，走默认英文回退，和以往新串的
  做法一致。

## #26 备份恢复路径穿越（util/Backup.kt:241）

审计表原文：恢复备份时规则文件名直接取自备份 JSON 的 key，恶意备份
用 `../../` 可把文件写到 custom-rules 目录外面。

核实（当前 main）：属实，行号没变；恢复时 key 没有任何过滤，写文
件的路径就是 `rulesDir.resolve("$uuid.json")`，全仓无 canonicalPath
校验。

```kotlin
Backup.kt:230-244
// Rules: raw file contents back into filesDir/custom-rules/.
val rulesJson = root.optJSONObject("custom_rules")
if (rulesJson != null) {
    val rulesDir = context.customRulesDir()
    rulesDir.mkdirs()

    for (uuid in rulesJson.keys()) {
        val text = rulesJson.optString(uuid, "")
        if (text.isEmpty()) continue

        runCatching {
            rulesDir.resolve("$uuid.json").writeText(text)  // :241
            rulesRestored++
        }
    }
}
```

- `rulesDir` 是 `filesDir/custom-rules`
  （`service/.../service/util/CustomRules.kt:62`
  `fun Context.customRulesDir()`）。
- key 直接拼进文件名：`uuid = "../../evil"` 时路径变成
  `custom-rules/../../evil.json`，`writeText` 跟着 `..` 走，文件
  落在应用私有目录之外（`filesDir` 外、甚至应用目录外，取决于
  `..` 的个数）；带 `/` 的 key 还能在目录里建子目录。`runCatching`
  只吞写失败的异常，穿越成功时不报错、不计数、不留痕迹。
- 合法 key 长什么样：导出侧（`Backup.kt:83-90`）用的是磁盘文件
  名去后缀——`file.nameWithoutExtension`，而磁盘上的文件都是
  `<uuid>.json`（`customRulesFile(uuid: UUID)`，
  `CustomRules.kt:64-65`），所以合法 key 只会是 UUID（十六进制
  ＋连字符）。
- 恢复结果只数 `rulesRestored`，显示在
  `BackupActivity.kt:107`（`R.string.backup_result_rules`）；
  `BackupRestoreResult`（`Backup.kt:53-62`）没有 rulesFailed 字段。

定案修法：过滤 key，只允许字母数字下划线连字符（白名单，二选一
里选这个，不用 canonicalPath 校验）。

```kotlin
for (uuid in rulesJson.keys()) {
    if (!uuid.matches(Regex("^[A-Za-z0-9_-]+$"))) continue
    val text = rulesJson.optString(uuid, "")
    if (text.isEmpty()) continue

    runCatching {
        rulesDir.resolve("$uuid.json").writeText(text)
        rulesRestored++
    }
}
```

- 校验放在 `optString` 之前：非法的 key 连读内容都不必读。
- 非法 key 直接 `continue`，不计入 `rulesRestored`，不新增失败
  计数——`BackupRestoreResult` 没有 rulesFailed 字段，不为这条改
  结果结构；被跳过的本来就是非法备份内容，不值得打扰用户。
- 选白名单不用 canonicalPath 的理由：合法 key 的空间本身就是已知
  的（UUID 是 `[0-9a-f-]` 的子集），白名单在字符串层面就把 `..`、
  `/`、`\\` 全挡在外面，不用落盘再校验；canonicalPath 方案还要额
  外处理 `startsWith` 比较和符号链接，同样能防穿越，但对这条来
  说是更绕的路。白名单的允许集故意比 UUID 宽一档
  （`A-Za-z0-9_-`，含大写和下划线），免得以后合法文件名多个字符
  就误杀。

边界（不修）：`CustomRules.kt:64-65` 的 `customRulesFile(uuid:
UUID)` 也拼 `"$uuid.json"`，但参数是类型化的 `UUID`（调用方传的
是程序自己生成的 UUID 对象，不是备份 JSON 里的字符串），构不成
穿越，不在本条范围内。

## 改动清单（只动这些）

| 文件 | 改动 |
|---|---|
| `app/.../ProxyActivity.kt` | #22 Select 分支 `getOrNull ?: return@onReceive`；#23 Reload、UrlTest 两分支进 `launch` 前快照组名 |
| `app/.../AccessControlActivity.kt` | #25 Import 分支判 `text == null`，提示 snackbar |
| `design/src/main/res/values/strings.xml`、`values-zh/strings.xml`、`values-zh-rTW/strings.xml` | #25 新串 `clipboard_no_text` |
| `app/.../util/Backup.kt` | #26 恢复循环加 key 白名单 |

不碰：`MainActivity.kt`（#24 已在 1.7.9 修完）、`CustomRules.kt`
的 `customRulesFile`（类型化 UUID，无穿越面）、桌面端
`desktop/.../Backup.kt`（审计表 #26 只指 Android 端）、
`BackupRestoreResult` 结构、`ProxyScreen.kt`（下标来源不变）。

## 实现后自查

- 四处改动区重读一遍，括号平衡；`return@onReceive` 只出现在
  `onReceive` 的 lambda 里（`#22`、`#23` UrlTest 各一处）。
- `names[` 在 `ProxyActivity.kt` 里剩下的出现处逐个过：只剩
  `Reload` 检查后的快照（launch 外）、`TestNode`／`PickFastest`
  的 `indexOf`（读下标不取值）、`ReloadAll` 的 `names.indices`
  ——`launch` 里不再有 `names[`。
- 新串三处齐全，XML 能解析；`DesignR.string.clipboard_no_text`
  在 Activity 里能取到（`ProxyActivity` 用
  `getString(DesignR.string.mode_switch_tips)` 是同款写法）。
- 本地 Gradle daemon 起不来，编译靠 CI（发版时验证）。
