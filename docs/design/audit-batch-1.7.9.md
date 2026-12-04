# 审计高危第三批：Tor 生命周期（1.7.9）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md` #16、#17、#18、#19、#24（高危）。
现状核对：2026-12-05 在 main（1.7.8，8b5a4ee）上逐条重读，5 条全部属实、行号以现状为准（审计表按 1.7.3 写的行号已漂移，见下）。
范围：只动这 5 条相关的代码，不加新功能，不动付费墙／引导／双变体，不动中低条目。

## 先定死的一件事：TorManager.stop() 是异步的

`TorManager.stop()`（`TorManager.kt:611-636`）只做三件事就立即返回：`sessionId++`、状态写“停止中…”、另起 `tor-stop` 线程；真正的关停（控制口 `SIGNAL SHUTDOWN` → `waitFor(3 秒)` → `destroy()`，`teardownAttempt()`，`TorManager.kt:582-609`）全在那个线程里跑，调用方等不到它。`#50`（只 `destroy()` 不等、无 `destroyForcibly()`）和 `#51`（`stop()` 异步导致切换抢跑）描述的就是这个语义，现状与审计表一致，**本批不修**。

所以本批 #17／#18／#19 的保证口径只能是：**失败分支发起了停 Tor 的动作（调了 `stop()`，可被核实），不等 Tor 进程真的死掉**。调用方不许在 `stop()` 后面假设进程已死、端口已空——那是 #51 的范围。

## UI／交互

用户能感知到的变化（release notes 口径）：

- 以前：手动选一个 Tor 模式后 bootstrap 卡住不动，页面只改一次提示、进程无限挂着等，只能自己点断开（#16）；现在：手动模式 120 秒还没连上就自动停掉这次尝试，页面明说“没连上”，不用用户自己去断。
- 以前：切 Tor 失败时（出口验证不过、隧道没切过去、等 Tor 超时、连接流程抛异常），页面显示失败，但 Tor 进程还在后台跑、SOCKS 口还开着（#17、#18、#19）；现在：这几种失败都会先把出口标记清掉、再发起停 Tor，最后才报失败——失败就是真失败，不留一个还在跑的 Tor。
- 以前：在首页模式选择器里切离 Tor 模式时，退出 Tor 的等待直接挂在首页主事件循环里，Tor 那边一卡整个首页（电源开关、流量每秒同步）跟着卡住甚至不再响应（#24）；现在：退出 Tor＋切模式整段挪到单独的协程里跑，主循环不再等它；退出失败时首页弹提示说没切成、仍在原来的模式，模式不会悄悄变掉。

交互与动画：不新增动效。失败提示复用 Tor 页已有的状态行文案（`TorActivity.kt:491-495`：FAILED 时显示 `egress.message ?: state.status`，不用新样式）；#24 的失败提示复用首页已有的 snackbar（`uiState.snackbarHostState.showSnackbar`，Long 时长），不新增提示样式。

## #16 — 手动模式 bootstrap 无限挂起：总超时 120 秒

现状（`TorManager.kt:269-386` 的 `supervise()`，审计表写的 336-392 已漂移到 336-356／377-385）：

- `STALL_TIMEOUT_MS = 45_000`（`:62`）；`while (sid == sessionId && _state.value.running)`（`:305`）每 500 毫秒看一次 bootstrap。
- 卡住超过 45 秒无进展时，智能模式拆掉这次尝试换下一个（`:336-344`）；**手动模式只在第一次卡住时记一次诊断日志、把状态改成 `stallHint()` 的大白话提示（`:345-356`，`stallDiagnosed` 标志保证只改一次），然后循环继续无限等**。退出循环的唯一出路是进程自己死掉（`processExited` → `attemptDead` → `:377-385` 写“Tor 进程已退出，连接中断”）或用户调 `stop()`。
- 无总超时、无重试、无自动停。属实。

修法：

- 新常量 `TOTAL_TIMEOUT_MS = 120_000L`（取审计建议 90–120 秒的上限）。120 秒的理由：45 秒时已出过一次卡住诊断，再给约 75 秒让慢网桥爬完（bootstrap 从个位数慢慢爬到 100% 的情况真实存在）；且 120 秒小于 `TorEgress.awaitTorConnected()` 的 240 秒上限（见 #18），管理器先停、出口层随后看到干净的已停状态，不会和一个还在跑的 Tor 抢跑。
- 计时起点是**本次尝试开始**（进循环前记 `attemptStartedAt = System.currentTimeMillis()`），不是上次有进展的时间——bootstrap 一点一点往前爬、但永远爬不到 100% 时，上次进展一直在刷新，拿它计时等于没有超时。
- 只对**手动模式**生效：智能模式每 45 秒卡住就自动换下一个，总耗时本来就有界（3 次尝试），不动它。
- 循环里 bootstrap 到 100% 的成功分支（`:313` 附近）保持优先判断：超时判断放在它后面，刚好在边界连上的那次不算超时。
- 超时后的动作：设 `timedOut = true` 后 `break`，循环底部的 `teardownAttempt()`（`:357`）照常跑——控制口 SHUTDOWN → 等 3 秒 → `destroy()` → 停 PT 传输，**不用另写一份关停**；然后手动分支里按 `timedOut` 写最终状态：
  - `running = false`，`status = "Tor 没连上：120 秒都没连通，已停下。换个模式或网桥再试试"`（硬编码文案，与现有 `stallHint()`／“Tor 进程已退出，连接中断”同一风格；Tor 页 FAILED／STARTING 时直接显示 `TorManager.state.status`，不用新样式）。
  - 再补一句日志：`"[超时] 手动模式 120 秒未连通，已停止尝试"`。
- 与 #18 的配合：超时后 `running=false、bootstrap=-1`，`awaitTorConnected()` 下一次 300 毫秒轮询就返回 false，不用等满 240 秒。

## #17 — confirmTorMode() 失败不只清标记：补 stop()

现状（`TorEgress.kt:162-172` 的 `connect()` 第 5 步，审计表写的 162-171）：

- `confirmTorMode()`（`:197-209`）：30 次 × 300 毫秒轮询 `withClash { queryTunnelState().mode }`，只有 `Global` 才算真切过去，约 9 秒后返回 false。现状与审计表一致。
- 失败分支现在只做两件事：`disarm()`（`:163`）、写 FAILED“隧道没能切到洋葱出口，已恢复原来的出口”（`:164-170`）。**没调 `TorManager.stop()`**，Tor 还在跑、SOCKS 口还开着。属实。
- 对照：同函数里出口验证失败分支（`:128-140`）已调 `stop()`、隧道没起来分支（`:148-158`）已是 `disarm() + stop()`——本条是把第 5 步对齐到同一个形状。

修法（顺序定死，缺一不可）：

1. `if (sid == connectSession)` 守卫内，先 `disarm()`（已有，位置要挪：现在它在守卫外面，见下），再 `TorManager.stop()`，最后才写 FAILED（文案不变）。
2. `disarm()` 挪进 `sid` 守卫里：现在的写法里，`disarm()` 在守卫外面。一个已过期的连接会话（用户中途点了断开又重连，新会话已 arm）走到这里时，守卫外的 `disarm()` 会清掉新会话的标记。`stop()` 也一样，只许在守卫内调。过期会话什么都不做、直接 `return@launch`，清理归新会话管。
3. `disarm()` 若抛异常（`withClash` 的 binder 路径，见 #24 根因），`stop()` 和 FAILED 写不到——这条路归 #19 的兜底 catch 接（catch 里同样先 disarm 再 stop，最后写 FAILED），不在本分支里再包一层 try/catch。

## #18 — awaitTorConnected() 返回 false 后统一 stop()

现状（`TorEgress.kt:116-125`，审计表写的 116-124）：

- `awaitTorConnected()`（`:184-195`）：截止 `now + 240_000`，每 300 毫秒轮询；Tor 自己停掉（`!running && bootstrap < 0`）或 240 秒到时仍不到 100% 都返回 false。现状与审计表一致。
- 失败分支现在只写 FAILED，文案取 `TorManager.state.value.status`（`:118-124`）。**没调 `TorManager.stop()`**。属实。

修法（顺序定死，先取值、再停、最后报失败）：

1. 先 `val reason = TorManager.state.value.status`——必须在 `stop()` 之前取。`stop()` 一调状态就变成“停止中…”再变“已停止”，之后再读就只剩这两个字，真正的失败原因（#16 的超时文案、“Tor 进程已退出，连接中断”、卡住提示）全丢了。
2. 再 `TorManager.stop()`。Tor 已经自己死了时 `stop()` 直接返回（`!running && process == null` 时提前 return，`:612`），无害。
3. 最后在 `if (sid == connectSession)` 守卫内写 `State(Phase.FAILED, reason)`（文案来源不变，还是 TorManager 的状态行）。
4. 与 #16 配合后的常见路径：手动模式 120 秒超时 → TorManager 自己停掉并写超时文案 → 这里 300 毫秒内看到 `running=false` 返回 false → `reason` 就是那句超时文案 → `stop()` 空转返回 → 页面显示超时文案。240 秒的上限只在 Tor 既不停、bootstrap 也不动、且 #16 没拦住的极端情况下才走到。

## #19 — 连接流程兜底 catch：先 disarm 再 stop，最后写失败

现状（`TorEgress.kt:175-180`，审计表写的 175-179）：

- `connect()` 最外层 `catch (e: Exception)` 现在只写 FAILED“切换失败：`${e.message}`”。**不清标记、不停 Tor**：异常发生在 `arm()` 之后时，出口标记还留着、Tor 也还跑着。属实。

修法（顺序定死，审计建议原文，逐字执行）：

```kotlin
} catch (e: CancellationException) {
    throw e // 真正的取消不许被当成切换失败（与 1.7.7 #7 同款守卫；TorEgress.scope 平时不取消，这是保底）
} catch (e: Exception) {
    if (sid == connectSession) {
        try { disarm() } catch (_: Exception) { /* 清标记失败不许跳过停 Tor */ }
        try { TorManager.stop() } catch (_: Exception) { /* 停 Tor 失败不许跳过报失败 */ }
        _state.value = State(Phase.FAILED, "切换失败：${e.message}")
    }
}
```

- `disarm()` 和 `stop()` 各包各的 try/catch：`disarm()` 抛了（服务死了、`withClash` 出错），`stop()` 仍要跑；`stop()` 抛了，FAILED 仍要写。失败状态是最后一行，不许被前面的清理失败盖掉。
- 同样只许在 `sid == connectSession` 守卫内做：过期会话的 catch 不许去清新会话的标记、停新会话的 Tor。
- 已接受的边界（写明、不扩大范围）：catch 里的 `disarm()` 不加超时，与现有各分支一致。服务已死时 `withClash` 会等重绑（见 #24 根因），FAILED 会晚到；这是 `withClash` 无超时这个同款根因，留给以后统一修，不在本批给 `disarm()` 另加超时——`connect()` 跑在 `TorEgress.scope`（IO＋SupervisorJob）上，不卡界面，只影响 Tor 页的状态行晚到。

## #24 — exitTorMode() 挂起主循环：整段挪进单独协程＋try/catch

现状（`MainActivity.kt:202-230` 的 `SetMode` 分支，审计表写的 :260）：

- `main()`（`:126`）跑在主线程：`BaseActivity` 是 `CoroutineScope by MainScope()`（`BaseActivity.kt:38-39`），`onCreate` 里 `launch { main() }`（`:128-130`）；`while (isActive) { select { events…; uiRequests.onReceive { … } } }`（`:153-194`）就是首页主事件循环——电源开关、流量每秒同步、事件处理全走它。
- 切模式离开 Tor 时，`TorEntryProvider.create().exitTorMode(this@MainActivity)`（`:207-210`）**直接挂在这个循环里等，外面没有 try/catch**。属实。
- 根因已查清，卡点不在 `stop()`：`TorEgress.exitTorMode()`（`TorEgress.kt:225-231`）先 `disarm()`（等写完）、再 `TorManager.stop()`——`stop()` 是异步立即返回的（见文首），真正能挂住循环的是 `disarm()` → `withClash`（`util/Remote.kt:12-30`）：`Remote.service.remote.get()`（`remote/Resource.kt:15-29`）是 `suspendCancellableCoroutine`，服务没绑上就无限等；`DeadObjectException` 时 `while (true)` 无限重试，**全程无超时**。服务一死或重绑一卡，主循环就停在这一行，首页不再响应。
- 同一个分支里紧跟的模式 patch（`:220-227`，`withClash { queryOverride…patchOverride }`）是同一个无超时形状：只挪 `exitTorMode`、留下 patch，循环照样能被挂住。所以**整段一起挪**，不是只挪一行。

修法（整段进协程，顺序不变）：

- `SetMode` 分支里只做一件事：起一个子协程（`launch { … }`，MainScope 的 launch，主循环立刻回到 `select` 继续收事件）。以下四步全在这个协程里、按原顺序跑：
  1. `if (uiState.torActive)` 时调 `exitTorMode()`；成功才 `uiState.torActive = false`。失败（抛异常）→ 弹失败提示（见下），直接结束本次切换，**不 patch、不改 `uiState.mode`**。
  2. 模式 patch：`withClash { queryOverride…; o.mode = it.mode; patchOverride… }`（原样搬运）。失败 → 弹失败提示，**不改 `uiState.mode`**。
  3. `uiState.mode = it.mode`（只在 patch 成功后）。
  4. `mode_switch_tips` 的 snackbar（现有 `:213-219` 的那个 `launch { showSnackbar }`）挪进协程、放在 patch 成功后——它本来就是“切模式成功才提示本会话有效”的意思，失败时不该弹。
- “先 disarm 再 patch”的顺序约束（`:205-208` 的注释：disarm 写完才能 patch，否则 patch 可能从旧快照里把 Tor 标记复活）**在协程内原样保留**，只是等待的主体从主循环换成了这个子协程。`TorEntry` 接口文档（`tor/TorEntry.kt:26-31`）说的“挂起直到 disarm 写完”仍然成立，不用改文档；`stop()` 仍是发起即返回（#51 的范围）。
- 防重入：`MainActivity` 加 `private var modeSwitchInFlight = false`。`SetMode` 进来时已在切换中 → 忽略本次点按（进行中的那次切换落地后界面自然更新，不另弹提示）；否则置 true，协程 `finally` 里清掉。两个切换重叠时后一个的 patch 可能读到前一个没落盘的快照——这是本标志要堵的洞。
- 失败提示（新字符串，放 `design/src/main/res/values/strings.xml` 和 `values-zh/strings.xml`，其它语言按现有惯例回落英文；时长 Long，复用 `uiState.snackbarHostState.showSnackbar`）：
  - 退出 Tor 失败：`tor_exit_failed`，中文“退出 Tor 失败：%1$s，仍在原来的模式”／英文 "Failed to leave Tor mode: %1$s — still on the previous mode"。`%1$s` 填异常信息（`e.message ?: e.javaClass.simpleName`）。
  - 切模式失败（patch 那步）：`mode_switch_failed`，中文“切换模式失败：%1$s，仍在原来的模式”／英文 "Failed to switch mode: %1$s — still on the previous mode"。
  - 两步分开 try/catch，各弹各的提示，不共用一个笼统文案——用户要能分清是“Tor 没退掉”还是“模式没写进去”。

## 不动的中条（已核实还在，本批不修）

- #50（`TorManager.kt:582-609` 的 `teardownAttempt()`：控制口 SHUTDOWN → 等 3 秒 → `destroy()`，无 `destroyForcibly()`、无二次等待；进程不理关停信号时残留进程与 19050/19051 端口没人管）：还在，不修。
- #51（`TorEgress.kt:225-231` 的 `exitTorMode()`：`disarm()` 是等写完的，`TorManager.stop()` 只是另起线程立即返回；后面的模式切换可能在 Tor 进程还没死时就执行）：还在，不修。本批 #17／#18／#19 只保证失败分支发起了停 Tor 的动作。
- #52（`TorEgress.kt:211-219` 的 `disconnect()`：调完异步的 `stop()` 就置 OFF，Tor 实际还在关停中，`TorActivity.kt:524` 的断开按钮按下去状态先变 OFF）：还在，不修。
- #54（`TorManager.start()` `:232-233` 已在跑就静默返回；`TorEgress.connect()` `:100-108` 已在跑就跳过启动直接等 240 秒）：还在，不修。附带说明：#16 落地后这条会被动缓解——卡死的手动尝试会在 120 秒时自己停掉，`connect()` 的 240 秒等待会提前看到 `running=false` 而返回，不再对着一个卡死的尝试干等满 240 秒；但“连接前先判断是否卡死、卡死先停再重起”本身仍是 #54 的范围，本批不做。

## 顺带核实、但本批不动的两处

- `connect()` 里出口验证失败分支（`TorEgress.kt:128-140`）已调 `stop()`、隧道没起来分支（`:148-158`）已是 `disarm() + stop()`——这两处在 1.7.3 之后就是对的，本批不用碰；#17／#18／#19 是把剩下三处对齐到同一个形状。
- 这两个分支的 `stop()`／`disarm()` 同样写在 `sid` 守卫外面（与 #17 改前同款问题），本批只改 #17／#18／#19 三处，不顺手扩到它们——留给以后统一收。

## 实现后自查清单

- [ ] `TorManager.kt`：`TOTAL_TIMEOUT_MS = 120_000L`；手动模式超时走 `timedOut` 分支，`teardownAttempt()` 只在循环底部跑一次，不重复关停；智能模式逻辑一行不改；`stallHint()` 文案不动。
- [ ] `TorEgress.kt`：#17／#18／#19 三处失败分支都有 `stop()`，且 `disarm()`／`stop()`／FAILED 写都在 `sid == connectSession` 守卫内；#18 的 `reason` 在 `stop()` 之前取；#19 的 catch 里 `disarm()`／`stop()` 各自 try/catch、`CancellationException` 先重抛、FAILED 写在最后；全仓搜 `TorManager.stop()`，失败分支外的新增调用必须为 0（只改这三处）。
- [ ] `MainActivity.kt`：`SetMode` 分支主循环里不再直接等 `exitTorMode` 或 `withClash`；四步顺序（exit → torActive=false → patch → uiState.mode）在子协程内不变；`modeSwitchInFlight` 在 finally 里清掉；失败时 `uiState.mode` 和 `uiState.torActive` 都保持原值。
- [ ] 新字符串只加 `tor_exit_failed`、`mode_switch_failed` 两个 key（values/＋values-zh/），其它语言文件不动（回落英文）。
- [ ] 重读所有改动区、括号平衡、接线核对（对照本文逐条）；本地 Gradle daemon 起不来，构建验证靠 CI。
