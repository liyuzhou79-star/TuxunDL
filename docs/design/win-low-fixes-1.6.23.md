# Win 1.6.23 低危最后一组迷你设计卡（流量图／更新／构建收尾 12 条）

- 起点：远端 main `50856e4cb7ff`（1.6.22 收尾 92d99530 后＋安卓线并行提交；
  1.6.22 正在发版）。计划卡 `docs/design/win-low-fixes-plan.md` 1.6.23 组，
  12 条开工前复 grep 全部仍成立，行号以当前 main 为准。
- 条目：#91、#92、#93、#94、#96、#101、#102、#103、#108（最小动作）、
  #114、#116、#118。审计 118 条的最后一组；做完只剩等用户拍板项
  （#73 签名、DPAPI、完整规则管理、全量 i18n、停核清 config.yaml）。
- 不动桌面依赖版本、不碰 `verification-metadata.xml`（strict 校验照旧）。

## 跨棒接口（先定死再并行）

- #91：A 棒在 TrafficHistory 新增公开 `flush()`（@Synchronized，强制落盘）；
  B 棒在 Main.kt 三处 exitProcess 前（提权交接两处＋崩溃一处）调用它。
- #102：D 棒在 desktop/build.gradle.kts 生成
  `com.tuxundl.windows.BuildInfo`（`const val EDITION_VERSION: String`，
  值＝本机构建的 editionVersion，三端各自生成各自的）；C 棒把 UpdateCheck
  的 WINDOWS/LINUX/MAC 三常量删掉，currentVersion 直接读
  `BuildInfo.EDITION_VERSION`。生成源进 sourceSets、compileKotlin 依赖生成
  任务；无新依赖，strict 校验不受影响。C 棒推码前若 D 棒未推，本地
  编译验证可先手写同名文件占位、推送时不带（CI 以 D 棒生成为准）；
  实际推送顺序由总控协调，CI 红了先分清是不是接口未落地。

## 逐条改法

### A 棒 TrafficHistory.kt（#91／#92／#114）

- #91 节流落盘：add() 只更新内存桶；距上次落盘 ≥15 秒、或跨小时桶时才
  writeTextAtomic。新增 flush() 强制落盘（退出路径调用，见接口）。
  诚实边界：进程被杀／崩溃最多丢最近 15 秒的流量统计，写进注释；
  todayTotals/last24Hours/last7Days 读内存桶，不受节流影响。
- #92 load() 校验：过滤 down/up 为负、单桶超大（>10 TB 视为损坏）、
  hour 在未来（>当前小时＋1 小时容差）、hour 非整点对齐到桶边界的条目；
  重复 hour 取 down+up 较大者。丢弃条数 log 一行，不静默。
- #114 本地整点切桶：currentHour() 改按系统时区本地整点
  （LocalDateTime 截断到小时再转 epoch 秒）。UTC+8 与旧口径一致；
  半小时时区标签从此对齐本地整点。旧 UTC 桶不迁移：last24Hours 按新
  桶界查、旧桶查不到显示 0（最多影响升级后 24 小时视图），
  last7Days/todayTotals 按桶 hour 的本地日期归组、旧桶照常计入；
  注释写清。cutoff 与 last24Hours 的 3600 步进在夏令时切换日会有
  一小时重叠／空缺，可接受、注释注明。

### B 棒 Main.kt＋ConnectionsPage.kt（#93／#94／#96／#108 fmtBytes＋#91 flush 调用）

- #94 samples 带时间戳：liveSamples 改 `List<RateSample>`
  （Main.kt 内 data class：atMillis/down/up），采样点记
  System.currentTimeMillis()；TrafficChart 的 X 轴按时间跨度比例定位
  （首末时间戳为两端），采样间隔抖动／暂停不再被压缩成等距。
  takeLast(60) 不变。
- #93 峰值标注：TrafficChart 标题行右侧或图下加一行小字
  「峰值 ↓x/s · ↑y/s」（窗口内最大值）；TrafficDayCard 柱状图下加
  「单小时最高 x」（周视图为「单日最高 x」）＋最大值桶的时间标签。
  只用 Text 行，不在 Canvas 里画字。
- #96 ConnectionsPage：filtered/shown/两次 sumOf 包 remember，
  key 为 connections＋query＋sortMode，重组不全量重算。
- #108 fmtBytes：Main.kt 与 ConnectionsPage.kt 两处 `%.1f/%.2f`
  全部 `String.format(Locale.ROOT, …)`，防小数逗号地区显示错位。
- #91 接口：三处 exitProcess 前调用 TrafficHistory.flush()。

### C 棒 Settings.kt＋NodesPage.kt＋UpdateCheck.kt（#101／#103＋#102 接口侧）

- #101 favoriteNodes 失效清理：硬约束——换订阅不能把另一条订阅的收藏
  清掉。方案由 C 棒在约束内定（如上限封顶＋超限时先清不在当前节点
  列表里的名字），改法与理由写进小结；存储格式若变必须兼容旧数据。
- #103 prerelease 过滤：API 路径 draft 之外再跳 prerelease；
  Atom 兜底路径无 prerelease 标记，注释写明该边界（Atom 只在 API
  失败时用，条目为公开 release）。
- #102 接口侧：删三常量、currentVersion 读 BuildInfo.EDITION_VERSION，
  注释说明版本唯一来源是 build.gradle.kts 的 editionVersion。

### D 棒 build.gradle.kts＋workflows＋README＋Onboarding.kt（#102／#108／#116／#118）

- #102 生成 BuildInfo：Gradle 任务写 generated 源目录
  （package com.tuxundl.windows，const val EDITION_VERSION），
  kotlin sourceSets 加入、compileKotlin dependsOn。editionVersion
  注释同步说明 UpdateCheck 不再人工同步。
- #118 tag 一致性校验：新增 `.github/workflows/check-desktop-tag.yaml`，
  tag push `win-v*`／`linux-v*`／`mac-v*` 触发，解析
  desktop/build.gradle.kts 三个 editionVersion 分支值与 tag 比对，
  不一致直接红。不触发构建、不动现有四条桌面 workflow。
- #108 README 注明：desktop/README.md 补「界面目前仅简体中文」
  （英文 README 用英文写明 Chinese-only UI for now）。
- #116 Onboarding 保险丝：disclaimerRead 要求
  maxValue != Int.MAX_VALUE 才判读完（首帧未布局不误判）。

## 收尾（总控）

- Win 版号 1.6.22→1.6.23：build.gradle.kts else 分支＋注释、
  UpdateCheck 已无版本常量（#102 后只核 BuildInfo 生成值随
  editionVersion 走）；Linux 1.1.2／Mac 1.0.2 不动。
- CHANGELOG 顶部加 `## Windows 1.6.23`（不带「已发布」），
  1.6.22 标题补「（已发布）」；推前拉远端最新、只加桌面入口。
- release-notes/release-notes-win-v1.6.23.md 公开文风简体中文，
  下载节照 1.6.22 格式，安卓免费版先写 1.7.20、发版时核对。
- CI 三端绿停发版前，发版留主代理。真机待验清单随汇报给。
