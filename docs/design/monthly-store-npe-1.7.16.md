# 设计卡：1.7.16 月度流量空指针真修（1.7.13 闪退根因）

## 根因（已定，2026-12-05 10:29 用户发回的 1.7.15 诊断记录）

堆栈：`MonthlyTrafficStore.<init>` → `currentMonthKey` → `DateFormat.format on null`，
起于 `TrafficSampler.init` ← `MainApplication.onCreate:477`，进程 `:background`，
存储剩余 83524 MB（磁盘满排除）。

真正原因一句话：Kotlin 属性初始化器按声明顺序执行——`MonthlyTrafficStore`
的 `private var month: String = currentMonthKey()` 在第 38 行先跑，调到的
`monthFormat` 在第 44 行才声明、此时还是 null，于是每次构造都空指针。

- bug 从 1.7.6（commit 611e625，月度累计随免费用户条引入）起就在，从未改过。
- 为什么“1.7.6 付费版正常、1.7.13 免费版每次都闪”是误解：他 2026-12-04 23:50
  真机验的是 1.7.5 付费版，1.7.6 是 2026-12-05 00:56 才发布、那时他已经睡了；
  1.7.6 起每个版本都带这个确定性空指针，他第一次打开 1.7.6 之后的版本就是
  1.7.13 免费版，所以第一次就闪。付费版同样会闪，没有版本差异。
- UI 进程和 `:background` 进程都跑同一段 `MainApplication.onCreate` →
  `TrafficSampler.init`，UI 进程在第一帧之前就死，所以是无声闪退、不到一秒、
  每次都闪。
- 1.7.15 的启动守卫接住了它所以能打开，但月度那块是降级状态；更糟的是守卫
  的副作用：`init` 在 `MonthlyTrafficStore` 构造处抛了之后，`started` 没置位、
  采样循环根本没启动，采样器静默退化——用户 10:32 截图证实流量图全是空的
  （暂无记录／平均延迟无数据／总流量 0 Bytes／断线 0 次）。

## 同款隐患已扫（不用再查）

- `DailyTrafficStore` 安全：没有属性初始化器调 `todayKey()`，`dateFormat`
  在任何使用之前已初始化。
- 其他 SimpleDateFormat 用法（CrashLog、BackupScreen、ProxyScreen、
  FreeUserBar、TrafficAdvanced、TrafficChartScreen）都是函数内就地创建或
  remember，无初始化顺序问题。

## 修法（只改 MonthlyTraffic.kt 一处）

- `currentMonthKey()` 就地创建 `SimpleDateFormat("yyyy-MM", Locale.US)`：
  每次调用新建，兼顾 SimpleDateFormat 非线程安全；先例是
  `log/CrashLog.kt`（注释写明 Fresh instances per call）。
- `seedFromDaily()` 里的 `dateFormat` 也改就地创建
  （`SimpleDateFormat("yyyy-MM-dd", Locale.US)`）。
- 删掉不再用的 `monthFormat`／`dateFormat` 字段，从根上消掉初始化顺序隐患。
- 不要只加 try/catch 糊过去：构造抛错的根是字段还没出生，catch 住只是把
  确定性闪退换成确定性坏数据。
- 改完重读改动区、括号平衡、全仓确认无其他引用。

## 采样器真跑起来的验证（代码上确认）

`TrafficSampler.init` 里 `MonthlyTrafficStore(...)` 构造没有 runCatching 包着，
构造一抛，`started` 置位、writer/reader 循环启动、首月 seed 全都没跑——这就是
1.7.15 流量图全空的原因。修好后：

- 构造不再抛 → `started = true` → `:background` 进程 `scope.launch { loop() }`
  每秒 tick，`onTotal` → `onDeltas` 里 daily／monthly／delay 三处 store 都喂到：
  daily `add`＋`addHourly`＋`addConnected`、monthly `add`、delay 每 15 tick 一次
  `runDelayProbe`。
- 流量一走图上立刻有线：实时，每秒采样；“2 分钟”只是最短的时间窗口、
  不是等两分钟才显示。`publish` 每 tick 写 live 文件，UI 进程 readerLoop
  每秒镜像，首页小图与全屏图读同一份。
- 1.7.15 的启动守卫与崩溃记录保留不动：这版修的是根因，守卫是兜底，
  诊断功能（CrashLog／CrashRecordActivity／上次崩溃记录入口）继续留在包里。

## 回归（用户真机验收）

- 打开不再闪
- 月度流量数字正常
- 免费用户条“本月已用”正常
- 崩溃记录里不再出现 startup-guard
- 流量图实时显示：连上代理、流量一走，图上立刻有线（每秒采样；“2 分钟”
  只是最短的时间窗口，不是等两分钟才显示）；平均延迟、总流量、断线次数
  不再全是“暂无记录／无数据／0”

## 不做

- 订阅页底部菜单加分隔（用户 10:32 另提）：排进 1.7.17，这版不动。
- 1.7.15 守卫逻辑不动；DailyTrafficStore 不动。
