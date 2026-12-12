# Win 1.6.20 低危第一组迷你设计卡（启动／托盘／提权／代理＋首页失败提示）

- 基线：远端 main `2020f3a4`（2026-12-12 拉取复核，行号与计划卡
  `docs/design/win-low-fixes-plan.md` 一致）。条目 9 条：
  #75、#76、#77、#78、#79、#82、#109、#115、#40 遗留。
- 文件集：Elevation.kt、Main.kt、SystemProxy.kt、PreviewMain.kt、CoreBridge.kt。
  三棒并行，文件互不重叠：
  A = Elevation.kt＋PreviewMain.kt（#75／#78 提权侧／#109 守卫置位）；
  B = Main.kt（#76／#77／#78 连接意图侧／#109 守卫检查／#40 首页提示）；
  C = SystemProxy.kt＋CoreBridge.kt（#79／#82／#115）。
- 跨棒接口先定死：
  - #78 参数名 `--connect-now`。A 棒：`relaunchElevated(connectNow: Boolean = false)`，
    为 true 时 ArgumentList 在 handoff token 后追加 ` --connect-now`。
    B 棒：两处调用点（自动连接路径 Main.kt:1205、手动连接路径 Main.kt:1340）
    都传 `connectNow = true`（两处都是明确的连接意图）；runMain 解析
    `args.contains("--connect-now")`，经 App 新参数 `connectNow: Boolean = false`
    传到 HomePage，自动连接判定改为
    `SettingsStore.autoConnect() || connectNow`（孤儿核心拦截照旧优先）。
  - #109 守卫走系统属性，不加跨文件符号：A 棒 PreviewMain 在建 scene 前
    `System.setProperty("tuxundl.preview", "true")`；B 棒 HomePage 自动连接
    LaunchedEffect 开头查 `System.getProperty("tuxundl.preview") == "true"`
    则直接返回。App 新参数一律带默认值，预览照常编译。
  - #40 新状态 `coreStaleNote` 住在 application 顶层（与 coreDiedNote 同层），
    经 App 新参数 `coreStaleNote: String? = null` 传 HomePage 显示。

## 逐条

### #75 UAC 取消误判（A，Elevation.kt:236）

- 根因：catch 只 `-match 'cancel'`，中文 Windows 的异常消息是中文，
  用户点取消被判成 exit 2，文案变成「没能以管理员身份重启」。
- 改法：catch 里先查 HRESULT：`$_.Exception.HResult -eq -2147023673`
  （0x800704C7 ERROR_CANCELLED 的有符号值）或其 InnerException 同值，
  命中 exit 1；`'cancel'` 文案匹配保留作兜底。注意 Start-Process -Verb RunAs
  取消时抛的是包装异常，Win32Exception 在 InnerException 里，两层都查。
- 验：代码审查＋CI 编译；真机中文 Windows 点 UAC 取消应看到
  「你点了取消」文案（待真机）。

### #76 退出托盘残影（B，Main.kt:1212、1348）

- 根因：两条 exitProcess(0)（提权交接退出）前没摘托盘图标，
  Windows 托盘留残影，鼠标划过才消失。
- 改法：Main.kt 加私有 `removeTrayIcons()`（SystemTray 支持时遍历
  trayIcons 逐个 remove，runCatching 包住），两处 exitProcess(0) 前调用；
  崩溃路径 exitProcess(1) 前顺手同调（同一函数，零额外风险）。
- 验：CI 编译；真机 TUN 提权重启后托盘只剩一个图标、无残影（待真机）。

### #77 finder 超时静默（B，Main.kt:894-916）

- 根因：托盘图标 50×200ms 没找到就静默退出，左键切换窗口失效且无痕。
- 改法：循环结束仍 trayIcon==null 且非 disposed 时 logApp 一行
  （写明等了约 10 秒没找到托盘图标、左键切换不可用、菜单仍可用）。
  disposed 正常退出不记。
- 验：CI 编译；日志文案审查。

### #78 提权不继承连接意图（A＋B，接口见上）

- 根因：用户点连接→TUN 需提权→新实例起来后只认 autoConnect 设置，
  没开自动连接就停在未连接，还得再点一次。
- 改法：见跨棒接口。`--connect-now` 只由自家提权重启发出；
  新实例 HomePage 首次组合即走连接流程（与自动连接同一条路，
  含 TUN 已提权直连、profile 不存在则不连）。
- 边界：孤儿核心未清理（autoConnectAllowed=false）时照旧不连；
  onboarding 未完成时 HomePage 不组合、不连（提权重启发生在连接动作后，
  正常路径 onboarding 已完成）。
- 验：CI 编译；真机 TUN 未提权点连接→UAC 点是→新实例自动连上（待真机）。

### #79 ProxyOverride 空串恢复成删除（C，SystemProxy.kt:404-418）

- 根因：queryValue 对「值存在但为空串」的行（parts 只有名＋类型两段）
  返回 null，与「值不存在」混同；快照记 null，恢复时 regDelete，
  用户原本的空串值被删。
- 改法：行匹配到且 parts.size==2 时返回 `""`（存在但为空）；
  parts.size>=3 照旧拼值；行不存在／reg 失败仍 null。
  restoreValue 收到 `""` 走 reg add /d "" 写回空串（合法）。
  regDelete 的 `queryValue(name) == null` 判定随之正确：
  空串值存在→真删；不存在→直接 true。
- 验：逻辑复刻脚本（空串行／有值行／无行三例）；真机手改
  ProxyOverride 为空串后连接断开，值仍在且为空（待真机）。

### #82 reg 等待无超时＋前缀误匹配（C，SystemProxy.kt 多处）

- 根因：queryValue／reg 及文件内其余 process.waitFor()（669、876、885、
  908、1147、1172、1192 行）无超时，reg.exe／gsettings／networksetup
  卡住则调用线程永久挂；queryValue 行匹配 startsWith(name) 理论上
  能误配同前缀的值名。
- 改法：加私有 `Process.waitOrKill(seconds: Long = 5): Boolean`
  （waitFor(timeout) 超时 destroyForcibly 并返回 false），
  SystemProxy.kt 内全部 waitFor() 换成它，失败语义与现行一致
  （null／false）。queryValue 行匹配改首 token 全等：
  trim 后首段 == name。
  注意 queryValue 先 readText 再 waitFor 的现行顺序：超时杀进程后
  readText 已返回（管道关闭），顺序不变、只换等待方式；
  若 readText 本身挂住（子进程不关管道）本条不覆盖，记为已知边界。
- 验：grep 确认文件内无裸 waitFor()；逻辑复刻首 token 匹配。

### #109 预览真连接守卫（A＋B，接口见上）

- 根因：PreviewMain 渲染完整 App()，含 HomePage 自动连接
  LaunchedEffect；在本机有真实设置＋自动连接开时跑预览会真连核心、
  TUN 弹 UAC。
- 改法：见跨棒接口（系统属性 tuxundl.preview）。
- 验：CI preview workflow 仍绿、PNG 照常产出。

### #115 changeDataDir 包含关系（C，CoreBridge.kt:112-140）

- 根因：目标在源目录内（或源在目标内）时 copyRecursively 往自身里拷，
  递归嵌套到路径过长才失败，留一堆嵌套垃圾。
- 改法：canonical 后、mkdirs 前双向包含检查：to 在 from 之下或
  from 在 to 之下（路径段比较，`startsWith(父路径 + File.separator)`，
  相等已在上一行 return true）→ 记 CoreBridge.log 一行并 return false，
  不动任何文件。调用方对 false 已有失败提示（只读核对，不改 UI）。
- 验：逻辑复刻（子目录／父目录／兄弟目录／相等四例）；
  真机设置页选数据目录的子文件夹应被拒且无嵌套垃圾（待真机）。

### #40 遗留：首页失败 1–2 轮无提示（B，Main.kt:650-733 采样循环）

- 根因：采样失败 1–2 轮时速率／节点名冻结、无提示，第 3 轮才弹
  coreDiedNote，用户分不清卡住还是核心没了。
- 改法：application 顶层加 `coreStaleNote` 状态；采样循环 failures
  为 1–2 时置「核心暂时没响应，正在重试…」，成功轮清 null，
  第 3 轮走现有 coreDiedNote 并清 stale。HomePage 状态文案优先级：
  busy ＞ statusNote ＞ stopFailedNote ＞ coreDiedNote ＞ coreStaleNote
  ＞ 已连接／未连接；stale 时颜色 WarnAmber。
- 验：CI 编译；真机连接后杀核心，首页先出「暂时没响应」再出
  「核心已退出」（待真机）。

## 不做／边界

- 不动桌面依赖版本，`desktop/gradle/verification-metadata.xml` 不碰。
- #82 readText 挂住的极端情形不覆盖（见上）。
- 超级大更改无。本组无新字符串资源（桌面硬编码中文照现状）。
