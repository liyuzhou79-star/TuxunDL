# 诊断版 1.7.15 设计卡：让闪退自己交代出来

来源：`~/workspace/tuxundl-audit-fixes-checkpoint.md` 末尾三节（1.7.13 闪退调查三轮结论＋1.7.15 诊断版范围与步骤）。本卡只写 1.7.15 的四件，不碰其他审计条目，不加新功能。

动手前对齐记录：本地 HEAD 是 6b58743（origin/main，tag 桌面三端之后），工作区干净。下面所有行号都是当前 main（6b58743）上的实测行号。

## 依据：三轮调查结论（写进卡里，不瞎猜）

用户真机 1.7.13 免费版：一打开不到一秒无声回桌面，100% 复现，覆盖升级后开始，全程无崩溃页、无系统“应用已停止”弹窗。录屏逐帧核实（7.55 秒，点两次图标）：白色启动窗口（带加载圆圈）闪现约 0.5–1 秒 → 回桌面；全程没有画出一帧 App 界面。

三轮调查都没定案，以下是已核实排除的（实现时不许再翻案重查）：

- 1.7.12→1.7.13 启动相关零改动（ecc0c70 共 6 文件 +28/−10：ProxyActivity、AccessControlActivity、Backup.kt、3 个 strings.xml，全不在启动路径上）。
- UiStore／`getComponentEnabledSetting` 彻底排除：免费包 manifest 里 alias=`com.tuxundl.android.MainActivityAlias` 与包名对得上；付费包 alias 名字对不上，但用户 2026-12-04 真机验过付费版 1.7.5／1.7.6 正常弹出付费墙，说明这处调用在他手机上不抛。
- 服务进程线（数据库首次开库）彻底排除：无声闪退＋无崩溃页，AppCrashedActivity 一次都没出现过。
- 发布包重核过：geo 资产 4 个齐全（ASN.mmdb 9,099,229 B、BundleMRS.7z 9,485,740 B、geoip.metadb 8,529,730 B、geosite.dat 4,370,823 B，合计约 31.5 MiB）；全仓无 exitProcess／System.exit／killProcess。

最吻合的可疑点（仍未证实）：`MainApplication.extractGeoFiles()`（`MainApplication.kt:50-97`）全程无 try/catch，是 `Application.onCreate` 里唯一无保护的抛错点；升级时 `lastUpdateTime` 变新，4 个旧 geo 文件先删后重拷，约 31.5 MiB 主线程拷贝——白窗口挂约 1 秒本身就是这次拷贝的时间；拷贝中任一处抛 IOException = 进程在任何 Activity 之前无声死亡，且每次启动都重试同一删除＋拷贝 = 100% 复现。

**2026-12-05 09:20 用户新回的信息（已更新进本卡，取代旧表述）：**

- 付费版 1.7.13 他还没试，不清楚闪不闪——诊断版不等这个结果，照原计划做。
- 手机存储非常充足——**磁盘满的猜想已排除**，不要再把“磁盘满”写进失败原因或文案里；文件锁、filesDir 异常、assets 读取失败等其他 I/O 原因还没排除，extractGeoFiles 仍是最吻合的可疑点。
- 诊断版照原计划做：目标不是“修好闪退”，是“让闪退自己交代出来”＋顺手硬化启动链。

诊断逻辑（实现和汇报时都要守住）：装上诊断版后重开一次——若 App 能进界面且“上次崩溃记录”里有启动守卫记录，栈顶就是根因；若还是无声闪退且记录里什么都没有，这本身也是信息，说明死点在 handler 安装之前或 handler 覆盖不到的地方（attachBaseContext 自身、native 加载、安装损坏），下一步就查那条线。

## 件 1：全局未捕获异常处理

### 核实（当前 main）

- `MainApplication.attachBaseContext`（`MainApplication.kt:19-23`）现在只调 `Global.init(this)`，没有任何 handler 安装。
- `AppCrashedActivity.kt:24` 已有崩溃页，读的是 `SystemLogcat.dumpCrash()`（`log/SystemLogcat.kt:15-35`）：`logcat -d -s Go DEBUG AndroidRuntime ClashMetaForAndroid LwIP`，过滤掉 `------` 开头的行。它的格式（纯文本、多行）可复用为记录的正文风格，但**不要**复用它的读取方式——闪退时进程已死、logcat 读不到本次崩溃，记录必须在死前由 handler 自己写文件。
- 同一个 `MainApplication` 类在 UI 进程和 `:background` 进程都会跑（`onCreate` 里按 `currentProcessName` 分支），handler 两个进程都会装上，记录里必须有进程名才能区分。

### 定案

新文件 `app/src/main/java/com/tuxundl/android/log/CrashLog.kt`（放在 `SystemLogcat.kt` 旁边），只做一件事：把一次异常写成一份记录。

**安装点：** `MainApplication.attachBaseContext` 的第一行，在 `Global.init(this)` 之前装。先取旧 handler（`Thread.getDefaultUncaughtExceptionHandler()`）存起来，再 `setDefaultUncaughtExceptionHandler`。顺序不能反：Global.init 之后才装，init 里抛的异常就抓不到。

**写什么（每份记录的固定格式，照 TuxunChat `CrashGuard.formatRecord` 的版式，见“参照来源”一节）：**

```
time: 2026-12-05T09:12:33+08:00
app: 1.7.15 (107015)
process: com.tuxundl.android
thread: main
kind: uncaught
storage-free-mb: 48231
java.io.IOException: No such file or directory
  at java.io.FileOutputStream.open(...)
  at com.tuxundl.android.MainApplication.extractGeoFiles(...)
  ... N more frames
```

- 头部 6 行：时间（本地时区 ISO 格式）、版本（versionName＋versionCode，两样都要，versionCode 才能对上具体构建）、进程名（`currentProcessName`，SDK≥28 走 `Application.getProcessName()`）、线程名（`thread.name`）、种类（`uncaught` 是真崩溃，`startup-guard` 是件 2 守卫拦下来的启动异常，两者一眼区分）、写记录时 filesDir 的剩余空间 MB（StatFs 直接读 filesDir，不用任何权限；这次是为以后再遇 I/O 嫌疑准备的——磁盘满已排除，但以后别再靠用户口头报存储）。
- 异常链：从外到内逐层 `类名: message`，层与层之间加 `Caused by: ` 前缀（照 TuxunChat 的写法）。
- 堆栈：取最外层异常的 `stackTrace`，最多 100 帧，超了补一行 `... N more frames`（TuxunChat 上限是 60 帧；这里定 100 帧，因为根因帧通常在栈顶，100 帧够用又不会让文件失控）。
- 绝不写进记录的东西：订阅链接、token、节点配置、用户文件路径之外的隐私内容——堆栈里自带的方法名和文件行号是要的，URL／密钥不要（本版堆栈里本来也不会有，写进卡里当红线）。

**写到哪（轮换规则，定死）：**

- 目录 `filesDir/crash-logs/`（私有目录，不走外部存储，不用权限，不会被别的 App 读到，也不进云备份——1.7.10 已把 `allowBackup` 改成 false，顺带兜底）。
- 每次写两份内容相同的文件：时间戳文件 `crash-<yyyyMMdd-HHmmss>-<pid>.txt`（pid 后缀防 UI 进程和 `:background` 进程同一秒各死一次撞名）＋固定名 `last-crash.txt`（同一份内容重写一遍，给件 3 的入口页一个稳定文件名去读）。
- 只留最近 3 份时间戳文件：每次写完后按文件名排序，删掉第 4 份及更旧的。`last-crash.txt` 不计入这 3 份。
- 写操作本身：同步写文件（崩溃线程上直接写，TuxunChat 就是同步 `writeText`，不要搞异步——进程马上就死，异步写不完）。

**写完交给谁：** 写完立刻调旧 handler（`previous?.uncaughtException(thread, error)`），系统行为（崩溃框、进程死亡）原样不变，绝不吞掉崩溃。如果旧 handler 是 null（正常情况下不会，系统自带一个），fallback：`Process.killProcess(Process.myPid())` ＋ `System.exit(10)`，保证进程还是死掉，不留半死状态。

**handler 自身的兜底（不能让记录逻辑本身再杀进程）：**

- 整个写记录包在 `runCatching` 里，任何异常都吞掉，直接走旧 handler。
- 防重入：`AtomicBoolean` 标志位，写记录期间又来一次未捕获异常（比如写文件时又抛），直接跳过写记录、走旧 handler，不递归。
- handler 里只做一件事：写小文本文件。不读 SharedPreferences（可能正处在损坏状态）、不联网、不碰 UI、不调任何可能抛的业务代码。

**覆盖边界（卡里老实写明）：** 只抓 JVM 未捕获异常。native 崩溃、ANR 被系统杀、安装损坏导致装不上，这三样抓不到——如果诊断版还是无声闪退且记录为空，排查方向就转向这三样，不许再往 handler 里加东西。

## 件 2：启动链加守卫＋记日志

### 核实（当前 main）

- `extractGeoFiles()`（`MainApplication.kt:50-97`）：4 个文件逐个“旧了就删、没有就拷”，`getPackageInfo`／`FileOutputStream`／`assets.open().copyTo()` 任一处抛都直接杀进程，全程无 try/catch。`onCreate`（`:26-48`）里它是第一个干活的，在 `Log.d` 之前。
- `TrafficSampler.init()`（`util/TrafficSampler.kt:271-308`）：外层无 try/catch。`started = true` 在 `:273`，`UiStore(application)` 构造在 `:275`——构造里立即求值 `hide_app_icon` 默认值，调 `PackageManager.getComponentEnabledSetting`；一旦抛，`started` 已是 true 且 `dailyStore`（`lateinit var`，`:160`）没初始化。
- `MainActivity.main()`（`MainActivity.kt:134`）：`dailyTraffic = TrafficSampler.dailyStore`，无守卫。`dailyTraffic` 是 `lateinit var`（`:86`），`refreshDailyState()`（`:686-695`）直接 `synchronized(dailyTraffic)`。如果 init 失败过，这一行抛 `UninitializedPropertyAccessException`，而 `BaseActivity.kt:129-131` 是裸 `launch { main() }`，直接闪退。`snapshot` 本身是安全的：`var snapshot: TrafficSnapshot = TrafficSnapshot()`（`:156`），有默认值，init 失败就一直是全零快照。
- 先例：`TrafficSampler` 里已有 `isMonthlyStoreReady()`（`:178`），注释写明“UI 代码必须问这里，不要直接碰 `::monthlyStore.isInitialized`，因为 private setter 让 backing field 从外面不可见”。`isDailyStoreReady()` 照同一先例加。

### 定案

**守卫 1——`extractGeoFiles()`：** 整个函数体包一层 try/catch，catch `Throwable`（只限这一个调用点，诊断版范围内的刻意决定，不许扩散到别的函数；理由：这一版的目标就是进得了界面、交得出日志，漏网一个 Error 就前功尽弃）。catch 里做两件事：

1. 调 `CrashLog.writeGuard(step = "extractGeoFiles", error)` 写守卫记录——格式与件 1 同一份，只是 `kind: startup-guard`，头部多一行 `step: extractGeoFiles`，再多一行 `file: <当时正在拷的那个文件名>`（函数里用一个局部变量先记下当前文件名再拷，抛的时候才知道卡在哪一个文件上；磁盘满已排除，文件名是现在最有用的信息）。
2. 把异常存进一个小 holder（新文件里一个 `@Volatile var geoCopyFailure: Throwable?`，或放 `CrashLog` 的伴生对象里，实现时二选一，位置写进代码注释），供 MainActivity 起界面提示用。

然后继续跑 `onCreate` 后面的流程，不杀进程。

**守卫 2——`TrafficSampler.init()`，两边都要：**

1. 函数内：把 `started = true` 移到 store 构造块（`UiStore`／`dailyStore`／`monthlyStore`，`:275-279`）**之后**再置位。成功路径行为不变；构造抛了，`started` 仍是 false，下次进程启动能重试，不会永久锁死在“已启动但没初始化好”的状态。`scope.launch { loop() }`／`readerLoop()` 不抛同步异常，不用包。
2. 调用点：`MainApplication.onCreate` 里的两处 `TrafficSampler.init(this)`（UI 分支和 `:background` 分支）各包 try/catch，catch 里调 `CrashLog.writeGuard(step = "TrafficSampler.init", error)`（记录里进程名天然区分两个进程），然后继续跑，不杀进程。

**守卫 3——`MainActivity.main()` 的 `dailyStore` 读取：** 新增 `TrafficSampler.isDailyStoreReady()`（照 `isMonthlyStoreReady()` 的先例）；`main():134` 改成只有 ready 时才赋值，`refreshDailyState():686` 入口加 ready 判断，不 ready 直接 return。`dailyTraffic` 保持 `lateinit` 不变（不 ready 就一直不初始化，任何读它的地方都必须先过 ready 判断——实现时全仓 grep `dailyTraffic` 核对，`MainActivity.kt:86` 的声明处、`422` 附近的调用处都要过一遍）。

**卡里老实写明：这是硬化，不是定案修复。** 这两个守卫拦下来的是“启动时抛出来的异常”，不是 1.7.13 闪退本身。1.7.13 的根因至今没有代码定罪；守卫的价值是：下次再闪，记录里有名字、有文件、有栈顶；拦得住的异常不再杀进程。

**失败后界面怎么说（不能静默假装正常）：**

- geo 文件拷失败：App 能进界面后，MainActivity 在 `setContent` 之后弹一次长时 Snackbar（走现有的 `uiState.snackbarHostState`，与启动期其他提示同一通道），文案见“新串”一节（大意：地理文件没拷好，代理可能起不来，详情见设置 → 上次崩溃记录）。首页电源按钮保持 OFF（服务根本没起来，这是现有状态，不新造一个“假连接中”状态）。如果代理随后真的起不来，走现有的首次加载失败路径（#7 的机器：LoadException → 服务停下、首页保持未连接＋现有失败提示），不另写新文案——守卫记录就是新增的信息。
- 采样器初始化失败：不弹 Snackbar（它的后果只是显示层面的，不值得在启动时再打扰一次）。流量图那块的表现：`snapshot` 是全零默认值，`syncTraffic()`（`MainActivity.kt:867` 起）照常同步——速率 0、采样点空、今日上下行 0、周视图无数据，走现有的空状态显示，绝不编一个假数字；免费用户条的本月剩余流量读不到月 store 时显示“未知”，不显示 0（0 会让人以为流量用完了）。首页其他功能（连接、测速、配置）不受影响。

## 件 3：设置页“上次崩溃记录”入口＋查看页（新页面，先卡后码）

### 核实（当前 main）

- **TuxunDL 没有独立的“关于”页。** 关于只是一个首页小弹窗：`MainScreen.kt:450-475` 的 `AlertDialog`（图标＋版本号＋一个“确定”按钮），`MainActivity.kt:320` 的 `OpenAbout` 只是填 `uiState.aboutVersion`。所以 TuxunChat 的放法（记录卡放在关于页，见“参照来源”）**不能照搬**——没有关于页可放。
- 设置页结构（`ui/SettingsScreen.kt`）：整页一个 `Scaffold` ＋ `SubTopBar`，内容是单个 `verticalScroll` 的 `Column`（`.tuxunPageEnter()` ＋ `verticalScroll(rememberScrollState())` ＋ 16dp 横向／12dp 纵向 padding，卡片间距 12dp）。分组顺序：连接与网络 → 外观与语言 → 隐私保护 → 订阅提醒 → 数据与系统（`settings_group_data`，`R.string.settings_group_data`，app 模块 strings）。数据组里现有：备份恢复、应用、Meta 功能，然后是 TV 门控的检查更新（`if (!BuildConfig.IS_TV)` 块里），再往下是 Windows 版分组。
- 入口组件现成：`SettingsEntryCard(icon, title, summary?, trailing?, onClick)`，检查更新那张卡就是它（带 `summary = state.updateCheckSummary` 和转圈 `trailing`）。
- 请求通道现成：`SettingsDesign.Request` 枚举（`design/.../SettingsDesign.kt`）＋ `SettingsActivity` 的 `uiRequests` 分支（`startActivity(XxxActivity::class.intent)` 逐条接）。
- 图标：design 模块里**没有** bug_report 图标（全仓 grep 无 `ic_baseline_bug_report`）；现成的 `DesignR.drawable.ic_baseline_info`（`MainScreen.kt:1739、1783、2643` 在用）复用为入口图标，不为诊断版新画图标。
- 新串放 app 模块（`R.string.*`，SettingsScreen 里 `settings_group_*`／`check_update` 都是 app 模块的串）：`app/src/main/res/values/strings.xml`、`values-zh/strings.xml`、`values-zh-rTW/strings.xml` 三处齐加，前缀 `crash_`。其余语言（ja／ko／ru／vi 等）不加，走英文 fallback——与 1.7.13 的 `clipboard_no_text`（design 模块三处）同一口径。

### 定案：入口位置

- **放设置页 → 数据与系统组**，具体在 `SettingsScreen.kt` 数据组内、“Meta 功能”卡之后、“检查更新”卡之前（也就是 TV 门控块的外面，TV 版也能看见——TV 版同样需要诊断入口）。
- 入口是一张 `SettingsEntryCard`：图标 `ic_baseline_info`，标题 `crash_record_title`，副标题（summary）有记录时显示记录时间（`DateFormat.SHORT` 格式，与“检查更新”卡的 `update_last_checked` 同一取法），无记录时显示 `crash_record_empty_short`（“暂无记录”）。入口永远可点，不置灰——点开无记录时看空状态，比置灰更能让人确认“功能在，只是没抓到过”。
- 入口状态来源：`SettingsUiState` 新增 `crashRecordSummary: String?`（null = 无记录）；`SettingsActivity.onCreate` 里读一次（`CrashLog.peekSummary()`，只读 `last-crash.txt` 的 `time:` 行，不读全文）；`onResume` 里再读一次——用户在查看页点了“清除”再回来，入口副标题必须跟着变回“暂无记录”，不能留 stale 的旧时间。
- 跳转：`SettingsDesign.Request` 新增 `OpenCrashRecord`，`SettingsActivity` 分支里 `startActivity(CrashRecordActivity::class.intent)`。

### 定案：查看页（新页面，`CrashRecordActivity` ＋ `CrashRecordScreen`）

**布局／层级（照 SettingsScreen 的既有骨架，不另起一套）：**

- `Scaffold` ＋ `SubTopBar`（标题 `crash_record_title`，返回键 `finish()`）。内容一个 `verticalScroll` 的 `Column`（`.tuxunPageEnter()` ＋ 16dp 横向／12dp 纵向 padding，间距 12dp），整页可滑到底，长文本换行不截断。
- 有记录时，从上到下三块：
  1. 信息卡（`Card`）：四行标签行——时间／版本／进程／线程（取记录头部的 `time:`／`app:`／`process:`／`thread:` 行解析展示；`kind: startup-guard` 的记录多一行“类型：启动时拦下的异常（不是闪退本身）”，用 `bodyMedium` ＋ `onSurfaceVariant` 颜色写清楚，免得用户把守卫记录当成真崩溃）。
  2. 原文卡（`Card`，`surfaceVariant` 底色）：整份记录原文，`bodySmall` 等宽字体（`FontFamily.Monospace`），可随页面滚动全文看完，不设 260dp 高度帽——TuxunChat 的原文区 capped 在 260dp 内滚动，本页整页就是滚动容器，原文不需要第二层滚动。
  3. 按钮区：一行两个等宽按钮——“复制”（`OutlinedButton`，主操作）＋“分享”（`FilledTonalButton`）；下面一行居中的“清除记录”（`TextButton`）。
- 无记录时（空状态）：居中一列——`ic_baseline_info` 图标 64dp（`onSurfaceVariant`）、标题“暂无崩溃记录”（`titleMedium`）、正文两行（`bodyMedium`，`onSurfaceVariant`）：“没有抓到过崩溃或启动异常。出现闪退后先重开一次，再来这里查看。”再一行小字：“记录只保存在本机，不会自动上传。”空状态没有按钮（没东西可复制）。

**各状态：**

- 有记录／无记录：按上节的两套布局切换，用 `AnimatedVisibility` ＋ `fadeIn`／`fadeOut`（150ms，见动画一节）。
- 读文件失败（`last-crash.txt` 损坏读不出来）：按无记录处理，但正文换成 `crash_record_read_failed`（“记录文件损坏，读不出来”）；损坏文件不删除，留给以后版本恢复。
- 清除后：立即切到空状态（本地 state 置空，不用等返回再刷新），同时 Snackbar 提示“已清除”。
- 复制后：按钮下方或 Snackbar 提示“已复制，可直接粘贴发回来”（见反馈一节）。

**交互流程与反馈：**

- 复制：点“复制”→ `LocalClipboardManager` 把**整份记录原文**写进剪贴板 → Snackbar（页内 `SnackbarHostState`，与 SettingsScreen 的 `updateMessage` 弹窗同一反馈层级）“已复制，可直接粘贴发回来”。复制是主路径——用户本来就在聊天里，把文字粘贴发回来最直接。
- 分享：点“分享”→ `Intent.ACTION_SEND`（`type = "text/plain"`，`EXTRA_TEXT` = 整份记录原文，`EXTRA_SUBJECT = "TuxunDL 上次崩溃记录"`）走 `Intent.createChooser`，不走 FileProvider 附件（记录是短文本，纯文本够用，省一套 provider 配置）。系统分享面板弹出本身就是反馈，不另弹 Snackbar。
- 清除：点“清除记录”→ 先弹确认 `AlertDialog`（标题“清除崩溃记录？”，正文“清除后就找不回来了，发给我们之前别点。”，确认“清除”／取消）→ 确认后删 `crash-logs/` 下全部文件（`CrashLog.clear()`）→ 页面切空状态 ＋ Snackbar“已清除”。确认框必须有——记录删了就没法诊断了，误删代价大。
- 返回：返回键／手势返回直接 `finish()`，不保存任何状态；记录读一次，不删除（TuxunChat 的记录“查看不删除”同一口径）。

**动画（官方 M3 动效体系，不自造）：**

- 进页：`.tuxunPageEnter()`（`ui/TuxunAnim.kt:187` 现成 modifier：alpha 淡入 ＋ 上移滑入，时长跟随用户的动画风格设置——Spring 380ms／Soft 240ms／Reduced 140ms，Reduced 下只有淡入无位移）。与设置页进页同一动效。
- 有记录／空状态切换：`AnimatedVisibility` ＋ `fadeIn`／`fadeOut`（150ms，`androidx.compose.animation` 官方 API），只淡入淡出，不加缩放——状态切换不是页面切换，不用位移。
- 按钮：标准 M3 按压水波纹（`OutlinedButton`／`FilledTonalButton`／`TextButton` 自带），不加自定义 0.97 缩放，不加额外动画。
- 对话框：确认清除用标准 M3 `AlertDialog`（与设置页 Windows 版弹窗同一组件），不自定义出现动画。

### 新串清单（app 模块三处，`crash_` 前缀）

| 串名 | 英文（values/） | 简体中文（values-zh/） | 繁體中文（values-zh-rTW/） |
|---|---|---|---|
| `crash_record_title` | Last crash record | 上次崩溃记录 | 上次當機記錄 |
| `crash_record_empty_short` | No record | 暂无记录 | 暫無記錄 |
| `crash_record_empty_title` | No crash record yet | 暂无崩溃记录 | 暫無當機記錄 |
| `crash_record_empty_body` | No crash or startup error has been recorded yet. If the app crashes, reopen it once, then come back here. | 没有抓到过崩溃或启动异常。出现闪退后先重开一次，再来这里查看。 | 沒有抓到過當機或啟動異常。出現閃退後先重開一次，再來這裡查看。 |
| `crash_record_private_note` | Records stay on this device and are never uploaded automatically. | 记录只保存在本机，不会自动上传。 | 記錄只保存在本機，不會自動上傳。 |
| `crash_record_guard_note` | Startup issue caught before the crash (not a crash itself). | 启动时拦下的异常（不是闪退本身）。 | 啟動時攔下的異常（不是閃退本身）。 |
| `crash_record_copy` | Copy | 复制 | 複製 |
| `crash_record_copied` | Copied — paste it back in chat. | 已复制，可直接粘贴发回来。 | 已複製，可直接貼上傳回來。 |
| `crash_record_share` | Share | 分享 | 分享 |
| `crash_record_clear` | Clear record | 清除记录 | 清除記錄 |
| `crash_record_clear_title` | Clear the crash record? | 清除崩溃记录？ | 清除當機記錄？ |
| `crash_record_clear_body` | Once cleared it cannot be recovered. Do not clear it before sending it to us. | 清除后就找不回来了，发给我们之前别点。 | 清除後就找不回來了，傳給我們之前別點。 |
| `crash_record_cleared` | Cleared. | 已清除。 | 已清除。 |
| `crash_record_read_failed` | The record file is damaged and cannot be read. | 记录文件损坏，读不出来。 | 記錄檔案損壞，讀不出來。 |
| `crash_geo_failed` | The map data failed to copy, so the proxy may not start. See Settings → Last crash record for details. | 地理文件没拷好，代理可能起不来。详情见设置 → 上次崩溃记录。 | 地理檔案沒拷好，代理可能起不來。詳情見設定 → 上次當機記錄。 |

## 件 4：发布说明大白话（给 release-notes-v1.7.15.md 的底稿，发版那步照此写）

> 这是一版诊断版，不是修好闪退的版本——闪退的根因还没找到，这版是让闪退自己交代出来。
>
> 装完之后做两步就行：
> 1. 点开 App 一次（哪怕还是闪退，也算一次）。
> 2. 打开设置 → 数据与系统 → 上次崩溃记录，点“复制”，把文字发回来。
>
> 发回来的文字最上面几行就是根因，我们照着修下一版。如果 App 能打开了但记录里是空的，也说一声——空本身也是线索。
>
> 另外：这一版给启动过程加了保护，地理文件拷失败、流量统计起不来都不会再直接闪退，App 能先进界面、把记录交出来。

口径红线：不许写“已修复闪退”“闪退已解决”之类的话；不许写“专治你报的毛病”这种给一个人看的汇报口吻（面向公众的文字规矩，见 MEMORY）。版本号 1.7.15／versionCode 107015（检查点已定），双变体同发布页、逐包核过再汇报——那是发版那步的事，本卡只定文案。

## 参照来源：TuxunChat 的做法 vs 本卡新定的

**照 TuxunChat 已有做法（`~/workspace/tuxunchat-project/repo`，实读代码）：**

- `util/CrashGuard.kt`：`install()` 里先取旧 handler、写完交还旧 handler、绝不吞崩溃；`formatRecord()` 的版式（`time:`／`app:`／`thread:` 头行＋异常链＋栈顶帧数上限＋`... N more frames`）；记录查看不删除、清除按钮另设；后台协程的异常走单独的 capped 文件、不进“上次崩溃”——TuxunChat 用 `backgroundHandler` 区分，本卡件 2 的守卫记录用 `kind: startup-guard` 区分，同一思路。
- `ui/me/MeScreens.kt` 的 `CrashRecordCard()`：有记录／无记录两种状态、复制整份原文、清除按钮；`MainActivity.kt:683` 的冷启动提示“只提示一次”机制（`shouldShowNotice`＋指纹）**不照搬**——诊断版不要多一个弹窗打扰用户，用户自己进设置页看。
- TuxunChat 关于页的记录卡放在“更新检查卡之后、更新日志之前”——位置思路（诊断入口跟版本／更新放在一块）照搬，但 TuxunDL 没有关于页，落点改成设置页数据组（见件 3 核实）。

**本卡新定的（TuxunChat 没有，针对这次闪退现定的）：**

- 3 份轮换（时间戳文件＋`last-crash.txt` 固定名，留最近 3 份；TuxunChat 是单文件覆盖）。
- 记录头部的 `process:`／`versionCode`／`storage-free-mb:` 三行——进程名是为双进程准备的，剩余空间是为 I/O 嫌疑准备的（这次磁盘满已排除，但以后别再靠口头问）。
- handler 自身的防重入 `AtomicBoolean`＋null 旧 handler 的 kill fallback。
- 件 2 的两处启动守卫（`extractGeoFiles` 记当前文件名、`TrafficSampler.init` 的 `started` 后置位＋`isDailyStoreReady()`）和两套失败界面口径（geo 失败弹 Snackbar、采样器失败静默退化成空状态）。
- 查看页是独立新页面（不是卡片里折叠原文）：TuxunChat 原文区 capped 在 260dp 内滚动，本页整页滚动、原文全文展开；分享走 `ACTION_SEND` 纯文本（TuxunChat 只有复制，没有分享）。
- 不做大白话解释器：TuxunChat 有 `CrashExplain` 把堆栈翻成大白话，本版不移植——诊断版的用户就是开发者本人，栈顶原文就是诊断本身；解释器以后再说。

## 实现清单（给下一棒，照卡逐项核对）

1. `log/CrashLog.kt`（新文件）：`install()`／`writeRecord()`／`writeGuard()`／`peek()`／`peekSummary()`／`clear()`／轮换删除；`MainApplication.attachBaseContext` 第一行调 `install()`。
2. `MainApplication.extractGeoFiles()` 包 try/catch（catch `Throwable`，仅此一处），记当前文件名，失败写守卫记录＋存 holder，继续跑。
3. `TrafficSampler.init()`：`started = true` 移到 store 构造块之后；新增 `isDailyStoreReady()`；`MainApplication.onCreate` 两处 `init` 调用包 try/catch 写守卫记录。
4. `MainActivity.main():134` 与 `refreshDailyState():686` 加 ready 判断；geo 失败时 `setContent` 后弹 `crash_geo_failed` Snackbar。
5. `SettingsDesign.Request` 加 `OpenCrashRecord`；`SettingsUiState.crashRecordSummary` ＋ `SettingsActivity` 的 `onCreate`／`onResume` 读取；`SettingsScreen.kt` 数据组、“Meta 功能”之后、“检查更新”之前加入口卡。
6. `CrashRecordActivity` ＋ `CrashRecordScreen`（新页面）：三块布局／空状态／复制＋分享＋清除确认框／`fadeIn`／`fadeOut` 状态切换／`.tuxunPageEnter()` 进页。
7. 新串 15 条进 app 模块 `values/`／`values-zh/`／`values-zh-rTW/` 三处，前缀 `crash_`。
8. 自查：重读改动区、括号平衡、接线核对（入口→Request→Activity→页面→CrashLog 全链路）；`git diff --check` 干净；本地 Gradle daemon 起不来，编译靠 CI（历代惯例）。
