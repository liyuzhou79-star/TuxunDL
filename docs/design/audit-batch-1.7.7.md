# 审计高危第一批：服务生命周期正确性（1.7.7）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md` #1、#2、#3、#4、#5、#7、#8（高危）。
现状核对：2026-12-05 在 main（1.7.6，6dc4a0c）上逐条重读，7 条原样属实，行号见检查点。
范围：只动这 7 条相关的代码，不加新功能，不动付费墙／引导／双变体。

## UI／交互

用户能感知到的变化（release notes 口径）：

- 以前：切 VPN／非 VPN 模式或系统重启后，偶尔出现“服务明明在跑，首页却显示已停、开机也不自启”（#1、#2）；现在：第二个实例再也不会掐掉第一个。
- 以前：TUN 建失败时 App 照常显示运行中，实际没流量走代理（#3）；现在：建 TUN 失败立刻停服务并在首页弹出失败原因，不再假装成功。
- 以前：停止服务时偶尔卡住、关不掉（#4）；现在：点停止立即响应，后台清理最多等 3 秒，超时只记日志、不卡界面。
- 以前：通知／应用列表缓存等小模块出一次错，整个服务跟着断网（#5）；现在：小模块只死自己，服务继续跑；只有配置／TUN 这两个关键模块出问题才停服务。
- 以前：改一次配置写坏了就整机断网（#7）；现在：首次加载失败才停服并报原因；已经跑起来的配置改坏了，旧配置继续跑、首页弹提示说这次改动没生效。
- 以前：点启动立刻显示“已连接”，实际配置还没加载、TUN 还没建立（#8）；现在：首页电源键在启动过程中显示“正在连接”（转圈），配置加载成功＋TUN 建立后才变“已连接”；被系统杀掉后重启恢复时也一样，先“正在连接”再“已连接”，失败则报原因。

交互与动画：不新增动效。复用首页电源键已有的 Connecting 阶段（转圈＋“Connecting”文案＋4 秒未就绪抖一下回落）；服务侧发来的“正在启动”状态只把电源键推进这个已有阶段，不改阶段本身的动效与文案。重载配置失败的提示复用停止原因已有的 toast（`design?.showExceptionToast`），不新增提示样式。

## #1／#2 — 双实例互杀：唯一归属标志

现状：`TunService.onCreate` 见 `StatusProvider.serviceRunning=true` 就 `stopSelf()`，但该实例 `onDestroy` 仍无条件 `requestStop`＋清标志＋发“已停止”；`ClashService.onDestroy` 还删开机自启标记文件。

修法（审计建议第一种，不用 AtomicBoolean）：实例级标志 `ownsService`。

- `TunService`、`ClashService` 各加 `private var ownsService = false`。
- `onCreate`：已运行 → `stopSelf()`，标志保持 false；抢到运行权 → `serviceRunning = true`、`ownsService = true`，再建通知、起 runtime。
- `onDestroy`：`if (!ownsService)` 直接 `super.onDestroy()` 返回，跳过 `requestStop`、清标志、发停止广播、删自启标记、`cancel` 调用；只有抢到运行权的实例才做清理。
- 依据：Service 生命周期回调都在主线程串行执行，check-and-set 不存在竞态，不需要原子操作；`serviceRunning` 的跨线程可见性是 #32（中危）范围，本批不动。

## #3 — TUN 启动失败静默假装成功：JNI 返回值打通＋fd 归属

现状链：Go `startTun` 出错返回 1（`core/src/main/golang/native/tun.go:67-90`）→ C `nativeStartTun` 是 void 直接丢弃（`core/src/main/cpp/main.c:113-128`）→ `Clash.startTun` 是 Unit（`core/.../Clash.kt:67-76`）→ `Bridge.nativeStartTun` 是 void（`Bridge.kt:22`）→ `TunModule.attach` 不检查结果。

修法：

- C：`JNIEXPORT void JNICALL Java_..._nativeStartTun` 改 `JNIEXPORT jint JNICALL`，`return startTun(...)`（对照 `nativePatchSelector` 已有的 `(jboolean) patchSelector(...)` 写法）。
- `Bridge.nativeStartTun`：返回值 Unit → Int。
- `Clash.startTun`：返回值 Unit → Boolean（`Bridge.nativeStartTun(...) == 0`）。
- `TunModule.attach`：返回 false 时抛 `IllegalStateException("Start TUN failed")`，走 `TunService` runtime 已有的 try/catch → `reason` → finally `tun.close()`＋`stopSelf()` → `onDestroy` 发带原因的停止广播，首页弹原因。
- 调用方核查：全仓只有 `TunModule.attach` 调 `Clash.startTun`，只有 `TunModule` 调 `Clash.startTun`；无其他调用方要改。

fd 归属（已查清，定死为 **Go 侧关**）：

- Java 侧 `establish()?.detachFd()` 把 fd 所有权交给了传进 Go 的那个 int；Go 是唯一能关它的一方。
- `tun.Start`（`core/src/main/golang/native/tun/tun.go`）里网关／DNS 解析失败发生在 `sing_tun.New` 之前，fd 还没被任何人接管：在这些返回点之前加 `syscall.Close(fd)`，恰好关一次。
- `sing_tun.New` 出错时不需我们补关：它自带 defer（`if err != nil { l.Close(); l = nil }`，`server.go:332-336`），tunIf 建出来了就会经 `Listener.Close()` → `NativeTun.Close()` → `tunFile.Close()` 关掉 fd；没建出来时 fd 根本没被接管。已对着仓库内 `core/src/foss/golang/clash/listener/sing_tun/server.go` 和 sing-tun v0.4.29（go.sum 锁定的版本）原文核过。
- 残留缺口（已接受、写明）：`sing_tun.New` 内部在 tunIf 建立之前出错的唯一现实路径是 `getPackageManager()` 的 JNI 失败（`server_android.go:49-56`；另外两条前置路径在我们的配置下走不到：`AutoRoute`／`AutoDetectInterface`／`AutoRedirect` 在 `tun.Start` 里全是 false）。那条路径下 fd 会漏一个（每次失败启动漏一个 fd），因为从外部关它有 double-close 风险（无法区分 fd 是不是已被 New 的 defer 关掉）。不修这条缺口，不值得为它冒 double-close 的险。
- `native/tun.go` 的 `startTun` 失败分支保持原样调 `remote.close()`（只释放 JNI 回调全局引用、清 TUN 上下文；此时 `remote.closer` 是 nil，不碰 fd），不与上面重复。

## #4 — onDestroy 主线程 runBlocking 死等、无超时＋重复调用

现状：`service/.../service/util/Coroutine.kt:7-12` 的 `cancelAndJoinBlocking()` 用 `runBlocking + job.join()`；`ClashService.onDestroy` 自己调一次、`super.onDestroy()`（`BaseService.kt:12`）又调一次；`TunService` 同样各一次。

修法：

- `Coroutine.kt`：删掉 `cancelAndJoinBlocking()`，改成 `cancelServiceJobs(timeoutMs: Long = 3000)`：只发 `job.cancel()`，不在主线程 join；另起一个与服务 job 无关的独立 scope 跑看门狗——`withTimeout(timeoutMs) { job.join() }`，按时收完记一句 debug 日志，超时记一句 warning 日志（“X 毫秒内没停完，继续销毁”）。看门狗不能是服务 job 的子协程（否则 join 自己死锁），也不能阻塞 onDestroy 返回。
- 超时值：3000 毫秒。清理（`Clash.reset()`、`stopTun` 等）仍在 `ClashRuntime` 的 finally 里以 `NonCancellable` 跑；看门狗只观测、不强杀——协程本就杀不掉，超时后放行是唯一诚实的做法。
- 去重：`ClashService.onDestroy` 删掉自己的那次调用，只留 `BaseService.onDestroy` 里的一次（`super.onDestroy()` 在末尾调）；`TunService`（不继承 BaseService）留自己的唯一一次。改完全仓搜 `cancelAndJoinBlocking` 必须 0 命中。

## #5 — 没有 SupervisorJob：模块父协程＋分模块 catch

现状：`ClashRuntime.kt:35-40` 的 `install()` 用普通 `launch`，任一模块抛未捕获异常取消父协程、连带杀整个 runtime；`Module.kt:57-75` 的 `execute()` 没 catch。

修法（两层，缺一不可）：

- `ClashRuntime` 里给模块另起一个子 scope：`CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job) + CoroutineExceptionHandler { _, e -> ... })`，`install()` 的 `launch` 改挂在这个 scope 上。`SupervisorJob(父 job)`：取消仍随 runtime 走，但子失败不向上传播。
- `Module.execute()`：`run()` 外包 try/catch：`CancellationException` 原样重抛（正常取消必须走通）；其他 `Exception` 按模块分级——`protected open val critical: Boolean = false`，默认非关键：记 error 日志、模块就此结束（finally 里照常反注册 receiver）；关键模块（只认两个：`ConfigurationModule`、`TunModule`，`critical = true`）重抛，包成 `CriticalModuleException(moduleName, cause)`。
- 关键模块重抛后的收尾：`CoroutineExceptionHandler` 里认到 `CriticalModuleException` 就 `runtimeJob.cancel(cause)`——runtime 块走已有 finally（`Clash.reset()`）＋服务侧 finally（`stopSelf()`），停服务并带原因；认不到的（非关键模块漏网的未捕获异常）只记日志，不停服务。
- 注意：`ConfigurationModule.run()` 的加载失败本来就走 `LoadException` 事件通道（见 #7），不经过这里；这里只接它完全意料之外的抛错。`TunModule.run()` 只是等 close 通道，抛错概率极低，关键定级是保底。

## #7 — 配置加载没超时、失败就整机停服：首次／重载分开

现状：`ConfigurationModule.kt:72` 的 `Clash.load(profileDir).await()` 无超时；任何异常 → `enqueueEvent(LoadException)` → 主循环 break → `stopSelf()`（`ClashService.kt:83-86`）。

修法：

- 超时：`withTimeoutOrNull(30_000) { Clash.load(profileDir).await() }`，超时按加载失败处理（抛 `IllegalStateException("Profile load timed out after 30 seconds")`，不用 `TimeoutCancellationException`，避免与真正的取消混淆）。30 秒取审计建议的上限（15–30 秒），订阅大、机器慢时不误杀。
- `catch (e: CancellationException) { throw e }` 放第一位：真正的取消（停服务）不许被当成加载失败。
- 首次／重载分开（以模块里的 `loaded: UUID?` 为界，null＝从没成功过）：
  - 首次加载失败 → 保持现状：`enqueueEvent(LoadException)` → 主循环 break → 停服，原因进停止广播，首页弹原因。
  - 重载失败（`loaded != null`）→ 不入队、不停服、不改 `loaded`：记 error 日志，发新广播 `ACTION_PROFILE_LOAD_FAILED`（带 `EXTRA_FAIL_REASON`）提示用户，循环继续、旧配置继续跑。
- `loaded = current` 的赋值点从加载前移到加载成功后（`sendProfileLoaded` 之前）：重载失败后 `loaded` 仍是旧配置，下次再有变更广播会重试；否则失败的新配置会被当成“已加载”而跳过重试。
- 新广播接线（全链路都要有，不能只发没人收）：`Intents.ACTION_PROFILE_LOAD_FAILED`（common）→ 服务侧 `sendProfileLoadFailed(reason)`（`service/.../util/Broadcast.kt`）→ App 侧 `Broadcasts.kt` 注册该 action、`Observer` 加 `onProfileLoadFailed(reason: String?)` → `BaseActivity` 实现为 `design?.showExceptionToast(ClashException(reason))`（复用停止原因已有的 toast，不新增样式；`BaseActivity` 是 `Observer` 的唯一实现方，`MainActivity` 继承即可）。

## #8 — “显示已连接、实际没代理”：已启动广播改到就绪之后

现状：`ClashService.kt:83-86`、`TunService.kt:97-100` 的 `onStartCommand` 一进来就 `sendClashStarted()`，那时配置还没加载、TUN 还没 `establish()`；`ClashService` 还是 `START_STICKY`，被系统杀后带空 intent 重启也会立刻再发一次“已启动”。

修法：

- 两处 `onStartCommand` 里的 `sendClashStarted()` 删掉，改发新广播 `ACTION_CLASH_STARTING`（`sendClashStarting()`，`Intents`＋`service/.../util/Broadcast.kt` 新增）。`START_STICKY` 重启恢复时 `onStartCommand` 照样被调（intent 为空也调），先发“正在启动”，与正常启动同一条路。
- “已启动”改到真正就绪后发：`ConfigurationModule` 的事件类型从 `LoadException` 一个类改成密封接口 `ConfigEvent`（`Loaded`／`LoadFailed(message)`），两个服务的 runtime 循环里：第一次收到 `Loaded` 才 `sendClashStarted()`（各服务一个 `startedBroadcastSent` 标志，防重复）。顺序保证：
  - `TunService`：runtime 循环在 `tun.open()` 返回后才进入，循环里收到的第一个 `Loaded` 意味着 TUN 已建立＋配置已加载。
  - `ClashService`：无 TUN，第一个 `Loaded` 即配置已加载。
  - `ConfigurationModule` 与 `tun.open()` 是并发跑的，但事件走 UNLIMITED 通道排队，循环按序处理，不会抢跑。
- 重复 `startService` 的防护：`onStartCommand` 里 `startedBroadcastSent` 已为 true 时不再发 `STARTING`（已在跑的服务收到重复启动调用时不许把首页打回“正在连接”）；被拒的第二个实例（#1／#2 的 `ownsService=false`）`onStartCommand` 直接返回，什么广播都不发。
- “正在启动”在首页的落点（全链路）：`Broadcasts.kt` 注册 `ACTION_CLASH_STARTING`，`clashRunning` 保持 false，`Observer` 加 `onStarting()` → `BaseActivity` 转 `Event.ClashStarting`（`BaseActivity.Event` 枚举新增）→ `MainActivity` 事件循环里 `uiState.clashStarting = true`，`ClashStart`／`ClashStop` 时清 false → `MainUiState` 加 `clashStarting` 字段 → 首页 `PowerCircle` 里 `LaunchedEffect(state.clashStarting)`：为 true 且未在跑、阶段是 Stopped 时推进已有的 `PowerPhase.Connecting`（复用“Connecting”文案与转圈动效，不新增文案与动效；4 秒未就绪抖一下回落的逻辑不动——`clashStarting` 仍为 true 时允许它再次进入 Connecting，直到就绪或失败）。失败时走已有停止广播带原因，首页弹原因，`clashStarting` 清 false。
- `TileService` 的 `ACTION_CLASH_STARTED` 处理里删掉 `currentProfile = ""` 那行：新顺序下 `PROFILE_LOADED`（带名）先于 `STARTED` 到达，再清空会把刚刷新的配置名抹回应用名。`TileService` 不监听 `STARTING`（磁贴只有开／关两态，启动中保持关态就是实话）。
- 副作用说明：`runningSince`（MainActivity 的 `ClashStart` 处理里取当前时间）从此记的是“配置加载完成、真正能代理”的时间，比以前更准；`runningSince` 不再从服务进程启动时算起。

## 逐条核对清单（实现后对照打勾）

- [ ] #1：被拒的 TunService 实例 onDestroy 不调 `requestStop`、不改标志、不发广播。
- [ ] #2：被拒的 ClashService 实例 onDestroy 不清标志、不发广播、不删自启标记。
- [ ] #3：`nativeStartTun` 返回 int，全链路 `C.int → jint → Int → Boolean` 有人收；`attach` 失败抛错进已有 catch→reason→stopSelf；fd 在网关／DNS 解析失败分支关一次，`sing_tun.New` 失败分支不重复关。
- [ ] #4：全仓 `cancelAndJoinBlocking` 0 命中；onDestroy 主线程无 `runBlocking`／无 `join()`；看门狗 3 秒超时只记日志；`ClashService` 只剩 `BaseService` 里一次调用。
- [ ] #5：模块 scope 带 `SupervisorJob`＋`CoroutineExceptionHandler`；`Module.execute()` 有分级 catch 且 `CancellationException` 重抛；非关键模块抛错服务不死、关键模块抛错服务停。
- [ ] #7：加载 30 秒超时；首次失败停服报原因；重载失败旧配置继续跑＋首页 toast 提示；`loaded` 只在成功后更新。
- [ ] #8：`onStartCommand` 不再发 `STARTED`；`STARTED` 只在两服务循环里第一次 `Loaded` 后发；`STARTING` 在启动与 `START_STICKY` 重启时都发；首页电源键在启动中显示 Connecting、就绪后变 Connected；`TileService` 配置名不被抹掉。

## 不做的事

- #32（`serviceRunning` 的 `@Volatile`／自启标记文件挪 IO 线程）、#38（覆盖变更轻量路径／防抖）等中危条目不动，等各自的批次。
- 不改 `START_STICKY` 本身（只修它重启时谎报已启动的问题）。
- 不动 `Clash.load` 的 Go 侧回调、不动订阅加载逻辑。
