# 审计高危修复设计卡：1.7.12 订阅健壮性（#9、#10、#11、#6）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md`（按 1.7.3 写的）。
核对基线：远端 main 63349c5（tag v1.7.11 在 ebccbe6 上），2026-12-05 核对。
范围：只修这 4 条，不动其他条目、不加新功能。

## 核实记录（逐条在当前 main 上重读代码）

### #9 定时订阅更新失败无重试——属实，且比表里写的更严重

- `ProfileWorker.kt:83-99`：`run()` 的 try 里依次是 `processing()` → `completed()` → `ProfileReceiver.scheduleNext()`（:93）；catch（:94-99）里只有 `failed()`（发失败通知＋`sendProfileUpdateFailed` 广播），**没有重试、没有 `scheduleNext`**。
- 更严重的一点（表里没写）：`AlarmManager.set()` 是一次性闹钟，`scheduleNext` 是唯一的重设入口、只在成功路径走。失败后**下一轮直接没了**，不是“按原来整个间隔等”——要等到 `rescheduleAll`（开机／换包／改时区，`ProfileReceiver.kt:51`）或用户手动更新才会再排。一次网络抖动就能让这条订阅永久停更，直到下次开机。
- 即使只是在 catch 里补调 `scheduleNext` 也修不对：`scheduleNext`（`ProfileReceiver.kt:79-100`）按 `config.yaml` 的 `lastModified` 算下次时间，失败那次没动过 `config.yaml`，`(interval - (now - last))` 大概率 ≤ 0，`coerceAtLeast(0)` 后等于立刻再触发。失败后的重排必须用自己的时间锚点（见定案）。
- 调度机制：`AlarmManager.RTC`（非唤醒）一次性闹钟，`ProfileReceiver.kt:100`；`interval < 15 分钟` 的订阅 `scheduleNext` 直接 return（:86-87），本来就没有定时更新。
- 失败通知现状：标题 `update_failure`，正文 `format_update_failure`（`service/src/main/res/values-zh/strings.xml:9`：`"更新 %1$s: %2$s "`），只有名字＋原因，不提下次什么时候再试。广播由 `ProfilesActivity.kt:192`／`MainActivity.kt:1000` 的 `onProfileUpdateFailed` 接，在 snackbar 里显示原因。

### #10 保存订阅被并发修改静默丢弃——属实

- `ProfileProcessor.kt:62`：`if (PendingDao().queryByUUID(snapshot.uuid) == snapshot) { …导入… }`，**没有 else 分支**，原样在。`Pending` 是 data class（`Pending.kt:11`），`==` 是全字段结构比较。
- 竞态来源已核实：`ProfileManager.patch()`（`ProfileManager.kt:118` 起）直接写 `PendingDao`，**整个 `ProfileManager.kt` 没有任何 `Mutex`／`withLock`**；而 `apply()` 在 `fetchProfile` 期间是放开 `profileLock` 的（快照在 :35-48 取、提交在 :61-95 验），保存中途一次 `patch` 就能让比较失败。`processLock` 只串行 `apply`／`update`，拦不住 `patch`。
- 用户现在能看到什么：**什么都看不到**。`apply()` 正常返回，`ProfileManager.commit()`（`ProfileManager.kt:176`）随后无条件 `scheduleUpdate(uuid, false)`；`PropertiesActivity.verifyAndCommit()`（`PropertiesActivity.kt:95-140`）把“没抛异常”当成功，`setResult(RESULT_OK)`＋`finish()` 关页。用户看到页面正常关闭、以為已保存，实际旧配置继续用，不发 `sendProfileChanged`。
- 抛错的通路已经是通的：`verifyAndCommit` 的外层 `catch (e: Exception)` 会把异常消息经 `scrubUrl` 后弹 snackbar（`PropertiesActivity.kt:129-137`）。所以 else 分支抛错就能让用户看到，不用在 service 进程里另想办法弹提示。
- 另注意（不在本批）：`update()` 里 `if (imported != null)`（`ProfileProcessor.kt:131`）同样没 else，那是“更新中途订阅被删”的另一回事，不碰。

### #11 provider 拉取失败照报成功——属实

- `config/fetch.go:238`：`_, _ = fetch(url, ps)`，错误直接丢弃，原样在。
- 循环覆盖两种 provider（`provider.go:14-29` 的 `forEachProviders`：`ProxyProvider` 前缀 `proxies`、`RuleProvider` 前缀 `rules`）；只有本地文件不存在时才拉（`:204` 附近的 `os.Stat` 判断），规则 provider 先试 `path-in-bundle` 兜底。
- 无任何错误计数：`FetchAndValid` 末尾 `:257` 无条件 `return nil`，随后照常发 `Verifying` 状态、照常 `Parse`、`complete(error=nil)` → 界面报更新成功。`FetchStatus` 的动作只有 `FetchConfiguration`／`FetchProviders`／`SubscriptionInfo`／`Verifying` 四种，没有失败动作；`FetchProviders` 进度只上报 provider 名。
- 未核实、不写进修法依据：mihomo 的 `Parse` 在 provider 文件缺失时会不会自己报错——没在代码里看到定论，修法不依赖它（在 fetch 循环处就地失败，见定案）。

### #6 日志订阅每次泄漏一个 Go 协程＋JNI 全局引用——属实

- Go 侧 `log.go:61-66`：只有 `C.logcat_received(...) != 0` 才 `release_object`＋`break`，否则一直 `for msg := range sub`。
- C 侧 `main.c:500-516`（`call_logcat_interface_received_impl`）：只有 Java 的 `received()` 抛 JNI 异常（`jni_catch_exception`）才返回 1，否则返回 0。
- Java 侧 `Clash.kt:228-234`：`received()` 就是一句 `trySend(...)`，返回值丢弃；`trySend` 通道满／已取消时只返回失败结果，**永远不抛异常**。
- 三方合起来：`logcat_received` 恒返回 0 → Go 协程永不退出，`nativeSubscribeLogcat` 里 `new_global` 出来的回调引用（`main.c:405`）永不释放。每次 `setLogObserver(非空)` 都是一个新的订阅。
- 取消路径也核实了：`ClashManager.setLogObserver(null)`（`ClashManager.kt:123-130`）只取消 Kotlin 通道＋`forceGc`；消费协程在 `c.receive()` 上拿到 `CancellationException` 后 finally 里再 `cancel()` 一次，Go 侧全程不知道。触发点是 `LogcatService.kt:104`（进入日志页订阅）／`:119`（离开时 `setLogObserver(null)`）——开关一次日志页漏一个。
- 附带：`trySend` 失败现在连计数都没有，满通道丢日志是无声的（表里第二句也属实）。

## 定案

### #9：失败后指数退避补试 2 次，仍失败则按整间隔重排下一轮

- 只对**定时触发**的更新重试；手动点的更新（`ProfileManager.update` → `scheduleUpdate(startImmediately=true)`）保持现状：失败一次就报，不补试。区分办法：闹钟用的 `PendingIntent`（`ProfileReceiver.pendingIntentOf`）里加 `scheduled=true` extra，手动 `schedule()` 的不加；`ProfileWorker.run()` 读这个 extra。
- 补试次数与间隔（定死）：首次失败后 **5 分钟**补试第 1 次，再失败 **30 分钟**后补试第 2 次；仍失败就不再补试。共 3 次尝试。5／30 就是表里建议的数，不另发明。
- 重试的排法：新增 `ProfileReceiver.scheduleRetry(context, imported, attempt)`，一次性 `AlarmManager.RTC` 闹钟，intent 里带 `retryAttempt`（1 或 2）＋`scheduled=true`。**不走 `scheduleNext`**——重试间隔 5／30 分钟低于 `scheduleNext` 的 15 分钟下限，且锚点是“失败那一刻＋延迟”不是 `config.yaml` 的 mtime。重试状态放闹钟 intent 的 extra 里，不放内存、不动 Room——进程死了闹钟还在，重试不丢。
- 重试闹钟复用同一个 `PendingIntent` 身份（`pendingIntentOf`，requestCode 0）：成功路径的 `scheduleNext`／手动 `schedule()` 开头都会 `cancel(intent)`，顺带取消未到期的重试；改间隔后 `commit` → `scheduleNext` 同理。一次只可能有一个待执行的重试，不会叠加。
- 最终失败也要重排下一轮（修“失败后下一轮直接没了”）：新增 `scheduleNextFromNow(context, imported)`，下次时间 = `now + interval`（锚点是现在，不是 `config.yaml` mtime；`interval < 15 分钟` 的仍不排，与现状一致）。成功路径保持原样，继续用 `scheduleNext`。
- 通知文案（新串进 `values/`、`values-zh/`、`values-zh-rTW/` 三处，与 1.7.11 同口径）：
  - 补试通知：标题仍用 `update_failure`；正文新串 `format_update_failure_retry` = `"更新 %1$s 失败：%2$s，将于 %3$s 再试一次（第 %4$d 次补试，共 2 次）"`。
  - 最终失败通知：正文新串 `format_update_failure_final` = `"更新 %1$s 失败：%2$s，已补试 2 次，下次定时更新 %3$s"`。
  - `%3$s` 是时间，格式 `HH:mm`；若不在今天，前面加“明天”或“M月d日”（实现时定格式函数，两处共用）。
  - 广播 `sendProfileUpdateFailed` 的 reason 保持原样（只含错误本身），snackbar 不变；重试信息只写通知里。
- 已知边界（本批不改）：`RTC` 非唤醒，Doze 下重试闹钟会被推迟——与定时更新现有语义一致（低危 #104 另排）。

### #10：else 分支抛错，文案定死

- `ProfileProcessor.kt:62` 的 `if` 加 `else`，抛 `IllegalStateException("保存被并发修改打断，请重试")`。只抛这一句，不弹 toast、不发广播、不动 `importedDir`／`pendingDir`（旧配置原样留着，跟今天静默跳过时的数据状态一致，只是终于说了出来）。
- 选“抛错”不选“在 service 里弹提示”的理由：`apply()` 跑在 service 进程、没有界面；`PropertiesActivity.verifyAndCommit` 外层 catch → `scrubUrl` → snackbar 的通路已经是现成的，抛错直接复用它；异常里不含订阅链接，`scrubUrl` 只是过一遍，不会改写文案。
- 实现核对点（写进代码注释旁，不展开）：`commit()` 走 Binder 到 `PropertiesActivity` 的 catch，须核实异常消息能否原样到达；若 Binder 丢消息，改由 `commit` 的回调／返回值带原因，不许再静默成功。`Backup.kt:223` 的恢复路径也调 `commit`，抛错后恢复流程须同样给用户一句失败提示，实现时读那段上下文再定接法。
- 仍失败一次就够了，不重试、不自动重拉：用户刚改过内容，重拉可能又撞上新的修改；让他看到提示、自己再点一次保存。

### #11：provider 拉取失败计入错误，失败的 provider 列进通知，本次更新判失败

- 在 `FetchAndValid` 的 `forEachProviders` 循环里收失败：`fetch(url, ps)` 返回 err 时，把 provider 的 **名字**记下来（另记种类：节点／规则），继续拉下一个，不立即返回；循环结束后只要失败数 ≥ 1，`FetchAndValid` 就返回错误，不再走 `Verifying`／`Parse`。错误文本只含 provider 名和种类，例如 `"provider 拉取失败：xxx（规则）、yyy（节点）"`——**绝不含 URL**（token 安全，#12 的口径）。
- “关键 provider”的定义（定死，不分两级）：循环里真正动手拉的每一个 provider 都是关键的——只有远程 URL 在且本地文件缺失时才会进到 `fetch`，缺了它配置里引用的节点／规则就是空的。所以**任何一个失败，本次更新就判失败**，不设“非关键可放过”档。本地文件已存在（没拉）、无 URL 的本地 provider 不受影响。
- 失败的上报走现有通路，不用新 `FetchStatus` 动作：`FetchAndValid` 返回的 error 经 `complete(error)` → `ProfileProcessor.fetchProfile` 抛错 → `ProfileWorker.run` 的 catch → `failed()` 通知正文就是这句 provider 名单；手动保存路径（`PropertiesActivity`）同样在 snackbar 里看到名单。`#12` 的 `scrubUrl` 在两处 catch 都已接好，名单里没有 URL，不会被改写。
- 已有兜底不用动：`writeFile` 里 `io.Copy` 出错会删掉写一半的文件（`fetch.go` 的 `writeFile`），失败的 provider 不会留下半截文件；规则 provider 的 `path-in-bundle` 兜底仍先试，兜底成功不算失败。
- 进度显示不动：`FetchProviders` 仍逐个上报名字；失败的那个在进度里照常出现一次，失败名单以最终错误文本为准。

### #6：取消订阅时显式通知 Go 侧结束——选新增 `nativeUnsubscribeLogcat`

- 二选一，定死选 **(a) 新增 `nativeUnsubscribeLogcat`**，不用 (b) 让 `received()` 在通道已关闭时抛异常。理由三条：
  1. **(b) 的清理要等下一条日志**：Go 协程只在收到下一条日志、调 `received()` 拿到异常时才退出；核心安静时协程＋全局引用一直挂着，泄漏只是“晚一点”，没根除。(a) 调用即退出，不依赖日志流量。
  2. **(b) 把瞬时状态和终止状态混在一起**：`trySend` 满通道（缓冲 32，瞬时背压，必须活下去）和通道已关闭（终止）都返回失败结果，(b) 得靠 `isClosed` 分辨，还要赌重订阅的竞态；(a) 不碰这条线。
  3. **(b) 是把异常当控制流**：今天 `received()` 里 `Json.decode` 一坏就已经会抛到 JNI、被 `jni_catch_exception` 当成“关闭”把订阅杀掉——(b) 是把这个现成的脆弱点扶正，(a) 不扩大它。
- 具体方案：
  - Go 侧（`log.go`）：`subscribeLogcat` 登记一张 `map[remote]chan struct{}`（mutex 保护）；goroutine 里 `select`：`done` 关了就返回（`defer log.UnSubscribe` 照常跑，`release_object(remote)` 在返回前调一次，跟现有 `!= 0` 分支同一个释放点，只释放一次）；收到日志照常走 `logcat_received`，`!= 0` 时也从 map 里摘掉自己再退出。
  - JNI 侧（`main.c`）：新增 `nativeUnsubscribeLogcat`，按传进来的回调对象找 map 里的 done 通道并关闭；找不到（已退出／重复取消）就什么都不做。`Bridge.kt` 加 `external fun nativeUnsubscribeLogcat(callback: LogcatInterface)`。
  - Kotlin 侧（`Clash.kt`）：`subscribeLogcat()` 返回通道的同时把这次创建的 `LogcatInterface` 实例留下来（例如返回一个小的 `LogSubscription(handle, channel)`，或把 handle 存在 `Clash` 的字段里——以前者为准，字段会藏第二个订阅）；新增 `Clash.unsubscribeLogcat(handle)`。`received()` 本身不动，仍是 `trySend`。
  - 调用点（`ClashManager.setLogObserver`）：取消时**先 `unsubscribeLogcat(handle)` 再 `cancel()` 通道**——Go 先退出，就不会再有 `received()` 打进已取消的通道；订阅新 observer 时同样先退订旧的、再取消旧通道、再建新订阅。`synchronized(this)` 现成的块不用动。
  - 幂等：重复退订是 no-op；Go 侧已因 `!= 0` 退出的，map 里已摘掉，退订同样 no-op。
- 顺带把表里第二句做了：`received()` 里 `trySend` 失败时计数——满通道丢一条记一次，每订阅第一次丢和每满 100 次丢记一条 `Log.w`（只记数，不抛错、不杀订阅）；退订后按上述顺序不应再有已关闭通道的发送，万一出现也只计数、不抛错。

## 新串清单（`values/`、`values-zh/`、`values-zh-rTW/` 三处）

| 串名 | 英文（values/） | 中文（values-zh/） |
|---|---|---|
| `format_update_failure_retry` | `Update %1$s failed: %2$s. Will retry at %3$s (retry %4$d of 2).` | `更新 %1$s 失败：%2$s，将于 %3$s 再试一次（第 %4$d 次补试，共 2 次）` |
| `format_update_failure_final` | `Update %1$s failed: %2$s. Retried 2 times. Next scheduled update %3$s.` | `更新 %1$s 失败：%2$s，已补试 2 次，下次定时更新 %3$s` |

`#10` 的 `"保存被并发修改打断，请重试"` 是异常消息，不进 strings.xml（`verifyAndCommit` 的 snackbar 直接显示它；若将来要进多语言再抽串）。`#11` 的错误文本在 Go 侧拼，provider 名原样拼，不进 strings.xml。

## 动的文件（实现时按此清单，不多不少）

- #9：`service/.../ProfileWorker.kt`（`run()` 读 extra、失败分支重试／最终重排）、`service/.../ProfileReceiver.kt`（`scheduleRetry`、`scheduleNextFromNow`、`pendingIntentOf` 加 extra）、`service/src/main/res/values*/strings.xml`（两串 × 三处）。
- #10：`service/.../ProfileProcessor.kt`（`apply()` 的 else 抛错）——只此一处；`update()` 的 `if (imported != null)` 不动。
- #11：`core/src/main/golang/native/config/fetch.go`（循环里收失败、循环后判失败）。
- #6：`core/src/main/golang/native/log.go`、`core/src/main/cpp/main.c`、`core/.../bridge/Bridge.kt`、`core/.../core/Clash.kt`、`service/.../ClashManager.kt`。

## 不在本批（实现时不许顺手修）

- 低危 #104（`RTC` 非唤醒、按 `config.yaml` mtime 算下次）、中危 #48（无 `subscription-userinfo` 时静默沿用旧流量）——#9 只做失败重试＋最终重排，不改闹钟唤醒语义、不改流量显示。
- `update()` 的 `if (imported != null)` 无 else——不是 #10，不动。
- #6 只修日志订阅的泄漏；`ClashManager` 里 `torEgressWatchdog` 的常驻轮询（中危 #35）不动。
