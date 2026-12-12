# Win 低危＋待核实预备卡（1.6.20–1.6.23 分组）

- 核实基线：远端 main `bbe4bbb76d8d`（2026-12-12 13:08 拉取；推卡时 main 已前进到
  `0586f7f8939a`，是 1.6.19／安卓线并行提交。各组开工前对着当时 main 复 grep 一遍行号，
  结论以代码事实为准、不以行号为准。）
- 范围：审计低 34（#75–#108）＋待核实 10（#109–#118）＋1.6.15 遗留 #40 界面层。
  #73 代码签名等用户拍板，不在本卡。
- 结论汇总：低 34 里仍成立 31、部分成立 3（#98／#106／#107）、已被前批整条修掉 0。
  待核实 10 里代码层定罪 5（#109 条件成立、#111、#114、#115、#118）、
  代码侧成立待真机 2（#112、#113）、倾向不成立 3（#110、#116、#117）。
- 分四组滚：1.6.20（9 条）→ 1.6.21（10 条）→ 1.6.22（12 条）→ 1.6.23（12 条），
  #110／#117 只记录不排版。每组文件集互不重叠、组内可并行分棒（见分组表）；
  组与组之间按「100」不许停，CI 绿立刻发版、立刻派下一组。

## 逐条结论（证据为基线版文件:行）

### 低危

| # | 结论 | 证据／说明 |
|---|---|---|
| 75 | 仍成立 | Elevation.kt:236 仍 `-match 'cancel'`，无 HRESULT 0x800704C7 判断，中文 Windows 误判文案照旧 |
| 76 | 仍成立 | Main.kt:1212、1348 两条 exitProcess(0) 前无 SystemTray.remove，托盘残影照旧 |
| 77 | 仍成立 | Main.kt:895-910 finder 仍 50×200ms，超时静默退出、无日志 |
| 78 | 仍成立 | 全仓无 --connect-now；--minimized 已有（1.6.14 #24），提权不继承连接意图照旧 |
| 79 | 仍成立 | SystemProxy.kt:413-418 queryValue 空值段返回 null，ProxyOverride 空串恢复成删除 |
| 80 | 仍成立 | MihomoApi.kt:289-290 无 GLOBAL 时取第一个 Selector |
| 81 | 仍成立 | MihomoApi.kt:560-561 closeConnection id 未 URLEncoder（同文件其他三处都编码了） |
| 82 | 仍成立 | SystemProxy.kt queryValue/reg 的 waitFor() 无超时（411、425 等多处）；413 行匹配 startsWith(name) 前缀误匹配理论可能照旧 |
| 83 | 仍成立 | SubscriptionsPage.kt:133 单个 busy 布尔锁整页、无 busyIds；Subscriptions.kt:418 fetch 仍 profileFile.writeText 非原子，自动＋手动并发可撕裂 |
| 84 | 仍成立 | Subscriptions.kt:694-705 parseUserInfo 无 coerce；SubscriptionsPage.kt:526 expireAt*1000 无钳制，溢出／负值照旧 |
| 85 | 仍成立（功能缺口） | RulesPage 只读、无「规则由订阅提供」注明。完整规则管理是产品决定，本卡只排最小动作：页内注明＋复制入口（并入 #86）；要做本地覆写层等用户一句话 |
| 86 | 仍成立 | 全仓 grep clipboard／复制 零命中，无任何复制入口 |
| 87 | 仍成立 | NodesPage.kt:62 GROUP_TYPES 无 Relay；SubscriptionsPage.kt:327 排序只有置顶 |
| 88 | 仍成立 | Subscriptions.kt:82-86 URL 校验只有 scheme/host（1.6.16 #43），无 loopback／私网拦截 |
| 89 | 仍成立 | NodesPage.kt:616-630 best==null 无 else 提示，静默收尾 |
| 90 | 仍成立 | Subscriptions.kt:722、769、793 活跃判定全文 readText 比对，无当前订阅 id 持久化 |
| 91 | 仍成立 | TrafficHistory.kt:111-127 add() 每次全量写盘、无节流、无 Dispatchers.IO；Main.kt:728 采样循环内调用（有流量时每约 2 秒一次）。原子写已由 1.6.17 #55 修好，频率／线程没修 |
| 92 | 仍成立 | TrafficHistory.kt:75-80 load() associateBy 照单全收，负数／超大／未来桶无过滤，重复 hour 静默丢一个 |
| 93 | 仍成立 | Main.kt:1558-1602 折线图无峰值标注；1613 起柱状图只有总和与时间标签，无单桶最大值／Y 轴刻度 |
| 94 | 仍成立 | Main.kt:1584-1598 samples 是 List<Pair<Long,Long>> 无时间戳，X 轴按序号等分，空缺被压缩 |
| 95 | 仍成立 | LogsPage.kt:317-325 logLineColor 纯子串匹配，level= 不做结构化解析，域名含 error 照样染红 |
| 96 | 仍成立 | ConnectionsPage.kt:95-109 filtered／shown 每重组全量过滤排序，217-218 两次 sumOf，无 remember |
| 97 | 仍成立 | LogsPage.kt:206-214 导出点击回调内同步 readText/writeText，提示只给文件名；373 默认名 tuxundl-app.log 无时间戳 |
| 98 | 部分成立 | Onboarding.kt 步骤序：1 免责声明→2 订阅。正常路径拒绝时还没加订阅，不成立；但加完订阅点「上一步」回免责页再拒绝，已落盘订阅残留。修法：拒绝时清本次引导新建订阅（或回退到免责页时提示） |
| 99 | 仍成立 | Backup.kt:72-88 import 校验了 id／logLevel／coreMode（1.6.13 #9），但 url/name 为空不拦 |
| 100 | 仍成立 | Backup.kt:73 from.readText() 无大小上限 |
| 101 | 仍成立 | Settings.kt:289-297 favoriteNodes 按名存，无失效清理 |
| 102 | 仍成立 | desktop/build.gradle.kts:25-28 editionVersion 与 UpdateCheck.kt:52-54 三常量人工同步，desktop/src 只有 main、无测试兜底（当前一致 1.6.18） |
| 103 | 仍成立 | UpdateCheck.kt:145 只跳 draft，prerelease 不过滤；Atom 路径同 |
| 104 | 仍成立 | SettingsPage.kt:703-732 检查更新 clickable 无禁用态，可并发多次 |
| 105 | 仍成立 | 无 http 明文警告、无 DPAPI。最小动作：添加／编辑订阅时非 https 明确警告；DPAPI 加密存储是大改，等用户定 |
| 106 | 部分成立 | profiles/<id>.yaml 明文照旧；但备份不含配置文件（SettingsPage.kt:371 已明说），且 1.6.18 #68 已加「备份含订阅链接请妥善保管」。剩余：profiles 明文本身，DPAPI 同 #105 等用户定 |
| 107 | 部分成立 | 核心复验已由 1.6.14 #32 顺带修掉：CoreBridge.ensureBundled 每次启动哈希比对＋自修复。控制器无鉴权是 1.6.15 #19 的有意决定（删订阅 secret、只绑回环）；剩余可做：启动生成随机 secret＋MihomoApi 带 Authorization，排 1.6.22 |
| 108 | 仍成立 | 桌面零 i18n、README 无「仅中文」注明。最小动作：README 注明＋fmtBytes 等 %.1f 固定 Locale.ROOT 防小数逗号；全量 i18n 是大工程，等用户定 |

### 待核实

| # | 核实结论 | 证据／处置 |
|---|---|---|
| 109 | 条件成立 | PreviewMain.kt 渲染完整 App()，含 HomePage 自动连接 LaunchedEffect（Main.kt:1181）。CI 全新环境 autoConnect 默认关（Settings.kt:156-157），安全；但在有真实设置＋自动连接开的机器上跑预览会真连接、TUN 模式弹 UAC。修法：PreviewMain 置守卫标志，App 自动连接先查它。排 1.6.20 |
| 110 | 代码层不成立 | NodesPage.kt:713 行 clickable 内嵌 729 星标、751 测速 clickable，Compose 内层 clickable 消费指针事件、行不双触发。只记录，真机点按抽查一次即可，不排版 |
| 111 | 代码事实成立 | MihomoApi.kt:351、392 测速目标写死 gstatic generate_204 两处。大陆可达性要真机验；修法先行：测速地址可配或失败兜底换地址。排 1.6.22 |
| 112 | 代码侧已核、core.log 定不了 | app.log 全部写入点（CoreBridge.kt log 调用十余处＋Main.kt:709）只含路径／端口／版本／通用错误，无订阅 URL／token／密码。mihomo 往 core.log 写什么代码层定不了，需真机样本；先行处置：导出前脱敏（password=／token=／订阅 URL query）＋导出按钮旁警告。排 1.6.22 |
| 113 | 代码侧成立 | LogsPage.kt:220-224 清空 runCatching 吞异常、无成功／失败反馈，照旧。Windows 上核心占用时能否截断要真机点一次验；修法：失败明说（核心运行中提示先断开）。排 1.6.22 |
| 114 | 成立 | TrafficHistory.kt:37 currentHour 按 epoch 整除 3600，UTC 整点切桶；半小时时区标签错位照旧（用户 UTC+8 不受影响）。修法：按本地整点切桶，注意旧桶与新桶边界混排一周、标签口径写清。排 1.6.23 |
| 115 | 成立 | CoreBridge.kt:112-140 changeDataDir 无包含关系拦截：目标在源目录内时 mkdirs 后 listFiles 含新子目录，copyRecursively 往自身里拷，递归嵌套到路径过长才 check 失败返回 false、留一堆嵌套垃圾。修法：canonical 路径双向包含检查（目标在源内／源在目标内都拒绝并明说）。排 1.6.20 |
| 116 | 倾向不成立 | Onboarding.kt:84-85 disclaimerRead 依赖 maxValue；Compose ScrollState.maxValue 初值 Int.MAX_VALUE、布局后才落真实值，首帧不会误判可点。保险丝便宜：要求 maxValue != Int.MAX_VALUE 才判读完。排 1.6.23 顺手 |
| 117 | 风险低 | Backup.kt:251-254 AWT FileDialog SAVE 在 Windows 走原生保存框、自带覆盖确认。只记录，真机抽查一次，不排版 |
| 118 | 成立 | build-windows.yaml 只构建＋上传 artifact，无 win 发版 workflow、无 tag 与 editionVersion 一致性校验，发版全人工。修法：补发版 workflow 或至少 CI 校验步（tag 触发时核 editionVersion）。排 1.6.23，与 #102 一起做 |

### #40 遗留（1.6.15 未接完）

底层已完：MihomoApi get() 连接类失败重试＋lastError/lastErrorKind 记录（MihomoApi.kt:38-140）；
节点页（NodesPage.kt:184）、规则页（RulesPage.kt:105）、连接页（ConnectionsPage.kt:114-125）
界面层已接失败／空区分。**剩余只有首页**：Main.kt:650-733 采样循环失败 1–2 轮时速率／节点名
冻结、无任何「核心没答话」提示，到第 3 轮才弹 coreDiedNote。修法：失败轮次在首页状态区
显式提示（如「核心暂时没响应，正在重试」），成功即清。totals() 与连接页各拉一份
/connections 快照的重复保留（量小，不单独排）。**归 1.6.20**（与 Main.kt 同组同棒）。

## 分组表

### 1.6.20 启动／托盘／提权／代理小修＋首页失败提示（9 条）

条目：#75、#76、#77、#78、#79、#82、#109、#115、#40 遗留。
文件：Elevation.kt、Main.kt、SystemProxy.kt、PreviewMain.kt、CoreBridge.kt。
并行 3 棒：A = Elevation.kt＋PreviewMain.kt（#75／#78 提权侧／#109 守卫）；
B = Main.kt（#76／#77／#78 连接意图侧／#40 首页提示）；
C = SystemProxy.kt＋CoreBridge.kt（#79／#82／#115）。
注意：#78 跨 A／B，先定参数名（--connect-now）再并行；#109 守卫标志定义在哪边先定。

### 1.6.21 订阅／备份／存储（10 条）

条目：#83、#84、#88、#90、#98、#99、#100、#104、#105、#106（最小动作）。
文件：Subscriptions.kt、SubscriptionsPage.kt、Backup.kt、Onboarding.kt、SettingsPage.kt。
并行 3 棒：A = Subscriptions.kt（#83 原子写／#84 解析钳制／#88 私网拦截／#90 当前 id 持久化）；
B = SubscriptionsPage.kt＋Onboarding.kt（#83 busyIds／#84 显示钳制／#98／#105 http 警告）；
C = Backup.kt＋SettingsPage.kt（#99／#100／#104／#106 提示文案）。
注意：#90 改活跃判定口径，A／B 接口先定；#88 拦截口径（直接拒 vs 警告放行）卡里定死再动手，
别误伤局域网自建订阅的用户——建议警告可放行、loopback 指向本机控制器端口直接拒。

### 1.6.22 节点／规则／日志页＋控制器鉴权（12 条）

条目：#80、#81、#85（最小动作）、#86、#87、#89、#95、#97、#107（随机 secret）、
#111、#112、#113。
文件：MihomoApi.kt、ConfigFactory.kt、CoreBridge.kt（启动注入 secret）、NodesPage.kt、
RulesPage.kt、SubscriptionsPage.kt、LogsPage.kt。
并行 4 棒：A = MihomoApi.kt＋ConfigFactory.kt＋CoreBridge.kt（#80／#81／#107／#111）；
B = NodesPage.kt＋RulesPage.kt（#85 注明／#86 节点＋规则复制／#87 Relay／#89）；
C = LogsPage.kt（#95／#97／#112／#113）；
D = SubscriptionsPage.kt（#86 订阅复制链接／#87 排序切换）。
注意：#107 动配置下发与 API 鉴权，secret 生成／传递／日志不落明文先写迷你卡；
#86 剪贴板走 AWT Toolkit，复制成功要有可见反馈。

### 1.6.23 流量图／更新／构建收尾（12 条）

条目：#91、#92、#93、#94、#96、#101、#102、#103、#108（最小动作）、#114、#116、#118。
文件：TrafficHistory.kt、Main.kt、ConnectionsPage.kt、Settings.kt、NodesPage.kt、
UpdateCheck.kt、desktop/build.gradle.kts、.github/workflows/、desktop/README.md、Onboarding.kt。
并行 4 棒：A = TrafficHistory.kt（#91 节流＋IO／#92 校验／#114 本地整点）；
B = Main.kt＋ConnectionsPage.kt（#93／#94／#96／#108 fmtBytes Locale.ROOT）；
C = Settings.kt＋NodesPage.kt＋UpdateCheck.kt（#101／#103）；
D = build.gradle.kts＋workflows＋README＋Onboarding.kt（#102／#108 注明／#116／#118）。
注意：#91 节流要保证退出时落盘（与现有 shutdown 路径对接）；#94 samples 改带时间戳
动采样结构，与 #93 同棒一起改；#102 优先构建期生成版本常量（Gradle 写 generated 源），
不行再退 CI 校验步；#118 与 #102 同棒、同一套校验。

## 不排版／等用户定的

- #110、#117：核实结论倾向无事，只记录，真机抽查（节点行点星标不误触行选；
  导出备份覆盖已有文件时原生框是否确认）。
- #85 完整规则管理（本地覆写层）、#105／#106 DPAPI 加密存储、#108 全量 i18n：
  都是大工程或产品决定，本卡只排最小动作；要不要做等用户一句话，不阻塞四组滚动。
- #73 代码签名：照旧等用户拍板。
