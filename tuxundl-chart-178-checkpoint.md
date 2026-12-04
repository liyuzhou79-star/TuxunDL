# 检查点：TuxunDL 流量图第二轮优化（八件）→ Android 1.7.8

用户要求（2026-12-05 02:43，六张截图）：流量图八件进 1.7.8（1.7.7 之后）。
范围：只动流量图相关代码，不做大更新、不加新功能、不动其他页面、不动付费墙门禁、
不动采样与数据调度、保留全部现有功能与原有元素。

八件：
1. 后台延迟断档——App 在系统后台时流量图看不到某些时段的延迟
2. 双指缩放与五时段同步＋震动＋切换／平移动画
3. 主页小图 2 小时中间空白（流量从最右侧开始统计、中间光秃秃）
4. 纵轴上限滑条——滑过头数值一直加、左右滑不动、上下拉左右调（轴反了）
5. 卡顿蓝点同步上图（密度自适应＋图例，对比度稍高）
6. 不稳定时段区域块（进阶页判「不稳定」，图上没有对应块）
7. 主页小图表达优化（图 4 尖峰压扁、图 5 梳齿；流量数字大概率是对的；元素与调度不动）
8. 摸头彩蛋文案扩到 14 个以上循环

## 步骤（每步结束都要更新本文件 + commit push 到远端才算完成）

- [x] 1. 先写设计卡再写代码：docs/design/traffic-chart-1.7.8.md —— 八件逐项根因已读码核实、布局／交互／动画、14 句彩蛋文案三语逐字、回归清单
- [ ] 2. 实现：1.7.7 已落地（tag v1.7.7），已 fast-forward 到 origin/main 928a9c1，工作区干净；按设计卡逐项做，分四棒串行（每棒做完更新本检查点并 push）：A=第 1 条后台探针（已完成，见「第 2 步 A 棒记录」）、B=第 5+6 条（卡顿时间戳＋不稳定块，已完成，见「第 2 步 B 棒记录」）、C=第 2+4 条（缩放同步＋滑条）、D=第 3+7+8 条（小图＋彩蛋）
- [ ] 3. 自查：重读改动区域、括号平衡、对照设计卡逐项核对
- [ ] 4. 发版：versionName 1.7.8（versionCode 按 107008 规律核对 build.gradle.kts）、release-notes/release-notes-v1.7.8.md（绝不放仓库根目录）、CHANGELOG 入口；先 bump 提交，再把 v1.7.8 tag 打在 bump 提交上
- [ ] 5. dispatch build-release（workflow_dispatch 输入名是 release-tag），用 python3 调 gh_api.py 轮询（HTTP 状态行在 stderr，stdout 是纯 JSON，直接解析；runs 列表不带 head_sha 过滤，本地按头筛选），确认 Release 页 + APK 齐全再汇报

## 当前状态

- 进行中：第 2 步（C 棒：缩放同步＋滑条）
- 已完成：第 1 步、A 棒（第 1 条后台探针，完整方案，已推远端）、B 棒（第 5+6 条，卡顿时间戳＋不稳定块，已推远端）
- 卡点：无

## 版本号（已定）

- 设计卡 §六写的「1.7.8／107007」是笔误：1.7.7 就是 107007（build.gradle.kts:88-89），所以 1.7.8 = 1.7.8／107008，以此为准，设计卡不用返工。

## 版本号冲突（待主代理协调，写代码前必须定）

- 审计高危批的分批计划（docs/design/audit-fixes-plan.md）把 1.7.8 写成了 Tor 生命周期（#16、#17、#18、#19、#24）；用户 02:43 亲定流量图八件进 1.7.8。以用户说的为准，Tor 那批往后顺延（计划文件改号）。
- 1.7.8 的版本号（107008）按用户口径占位；若协调结果改号，本检查点与设计卡同步改。

## 第 1 步记录（2026-12-05 凌晨）

- 设计卡已写：`docs/design/traffic-chart-1.7.8.md`，含八件逐项根因（文件:行号均已读码核实）、布局／交互／动画、14 句彩蛋文案三语逐字表、回归清单、实施清单。
- 根因要点：
  - 断档：探针在 MainActivity ticker 循环（Activity 作用域，`launchQualityProbe()` 每 15 秒），`delayHistory` 只放内存不落盘；流量采样在应用作用域且历史每 10 秒写盘。
  - 缩放不同步：`onTransform` 只改跨度，`trafficWindowIndex` 不动；`LaunchedEffect(windowIndex)` 只在点段时复位。
  - 小图空白：`HistoryChart` 的 `viewStart = dataEnd - windowMs` 右锚定，数据不足 2 小时时左边全空。
  - 滑条：只读 `totalDyPx`（纵向），横向没读；因子夹 `0.02..3.0`，填充夹 `0..1`，条满格后数值还能加到 3 倍峰值。
  - 蓝点：卡顿只存个数（`stallCount`，5 个零速率 tick 记一次），无时间戳。
  - 不稳定块：`analyzeHealth` 只有 Outage／Poor 两种段；「不稳定」是整段 `summarizeQuality` 的抖动结论，不产生段。
  - 小图表达：1 小时窗尖峰顶满 `animatedMax` 压扁其余；2 分钟窗梳齿是逐秒真实数据，不动。
  - 彩蛋：实际 3 句，`patCount 1–2 → 第 1 句，之后奇偶轮换 2／3 句`（`EasterEggDialog.kt:77-79`）。
- 风险点：第 1 条后台探针要先核应用作用域能不能拿到 Clash 核心 Binder；核不过就改做「诚实断档」（灰色无数据带），交付时老实写明。
- 已推远端：设计卡提交 a1e4314（`docs: traffic chart round 2 design card for 1.7.8 (8 items)`），远端 sha256 与本地逐字节一致（2b06a3f6…）。

## 第 2 步 A 棒记录（2026-12-05 凌晨，第 1 条后台探针，完整方案）

- 核实结论：**Binder 拿得到，做完整方案，没走「诚实断档」。** 依据（读码核实）：
  - `TrafficSampler` 已在 `:background` 进程应用作用域跑，持有自己的 `RemoteService` 绑定，`clashManager: IClashManager` 每秒调 `queryTrafficTotal()`；
  - `IClashManager`（kaidl Binder 接口）上正好有探针要的两个调用：`healthCheck(group, url)`（suspend）＋`queryProxyGroupNames`／`queryProxyGroup`，与 MainActivity 旧探针走的同一接口；
  - 探针输入在 sampler 侧齐全：`uiStore`（已有，含 `proxySort`／`testSourceUrl`）、`TestSource.effectiveUrl`（同 `util` 包）、当前节点延迟按 `fetchCurrentNode` 同款扫第一个 Selector 组。
  - 缺段仍诚实显示：`connectionStateAt` 在最近探针超过 20 秒（`PROBE_WINDOW_MS`）时已返回 NoData，选点卡片照旧显示「無數據」，没编延迟数、没悄悄连线。
- 改法（4 个文件，只动第 1 条）：
  - `util/TrafficSampler.kt`：`step()` 里采样分支每 15 个 tick（15 秒，与旧频同）起一个探针协程，`probeRunning` 守卫防重叠（在单循环协程里先置位，慢 `healthCheck` 绝不拖 1 秒采样 tick）；`runDelayProbe()` 做 `healthCheck`＋重查当前组拿 `now` 节点延迟（65535／无节点记 -1，核心中途停也记 -1，与旧探针同口径）；追加进 `traffic-delay.json`，上限 480 条（2 小时），`writeAtomic` tmp 写＋rename，与历史文件同款；会话起止时随流量历史一起清空（`resetSession()`），`:background` 进程重启中途续接时从文件恢复（`restoreSessionIfAny()`）；新增公开只读 `readDelayHistory()` 供 UI 进程读。
  - `MainActivity.kt`：删 `launchQualityProbe()`、`qualityTickCount`／`qualityProbing`、syncTraffic 里的每 15 秒调用及已无用的 `DelaySample` import；`fetchCurrentNode()` 留着（手动测组／测全部还在用）；`resetSessionStats()` 仍清 UI 侧内存镜像。
  - `ui/TrafficChartScreen.kt`：全屏图打开时 `LaunchedEffect(Unit)` 读落盘探针拼进 `state.delayHistory`（另补 `delaySamples = takeLast(40)`）。
  - `ui/TrafficAdvanced.kt`：进阶页打开时同样读回（只用 `delaySamples` 做质量 verdict，不补的话探针搬走后它会永久「無數據」，属第 1 条搬家带来的回归面）；另把头注释里的「MainActivity's periodic delay probes」改成 sampler's。
- 不动：采样频率、卡顿定义、其余逻辑、付费墙、版本号、其余七条。
- 自查：四文件括号全平衡、旧探针引用零残留、`TestSource`／`withClash` import 仍在别处用着；本地 Gradle daemon 起不来是已知问题，编译验证靠 CI（本次不做，等通知）。

## 第 2 步 B 棒记录（2026-12-05 凌晨，第 5+6 条卡顿蓝点＋不稳定块）

- 第 5 条（卡顿时间戳＋蓝点），改 3 处：
  - `util/TrafficSampler.kt`：`zeroStreak` 到 5 的那一刻记一次 `stallTimes`（wall-clock 毫秒），只存最近 512 个（`takeLast(MAX_STALL_TIMES)`，与 `disconnectTimes` 同款）；`resetSession()` 随会话清空；随快照落盘——live 文件（每 tick 新鲜）与 history 文件（供 `:background` 进程重启恢复）各写一份 `stalls` 数组；`restoreSessionIfAny()` 从 history 文件恢复；新增公开只读 `readStallTimes()`（读 live 文件，UI 进程只读，与 `readDelayHistory()` 同款）。卡顿 5-tick 定义、采样 tick 一行不动。
  - `ui/TrafficChartScreen.kt`：全屏图打开时 `LaunchedEffect(Unit)` 里随探针一起读回 `stallTimes`（只读文件，不走 `MainUiState`／`MainActivity`，不碰其余文件）；`InteractiveChart` 里画蓝点——`Color(0xFF1E88E5)`，白圈 4dp＋蓝芯 3dp（与十字线选点同款画法），落在卡顿那一秒的 X 位置、基线处（圆心在底边上 4dp，白圈底缘贴合基线）；密度自适应：按像素列合并，同一 3px 列里多个卡顿只画一个（已排序后跳过与上一个已画点 <3px 的），半径恒定 3dp 不随缩放变；`SelectionInfo` 在选点前后 10 秒内有卡顿时多一行蓝点＋「卡顿」小标签；图例在断线项之后加蓝点＋「卡顿」。
  - 三份 `strings.xml`：新增 `traffic_legend_stall`（Stall／卡顿／卡頓），图例与选点卡片共用。
- 第 6 条（不稳定区域块），改 2 处：
  - `util/TrafficHistory.kt`：新增 `HealthKind.Unstable`；`analyzeHealth` 加第三趟滑动窗口——每连续 4 个探针（60 秒）算一次 `summarizeQuality`（与进阶页整段结论同一套 failRate／jitter 阈值，只差范围），结论是 Unstable 的窗口记一段 `[首探针.atMillis, 末探针.atMillis + 15 秒]`；已进 Outage／Poor 段的探针不参与（Poor 趟新增 `inPoor` 标记，与现有 Poor 趟排除 Outage 同理）；相邻（重叠／相接）段合并；`connectionStateAt` 加 `ConnectionState.Unstable`，优先级 Outage＞Poor＞Unstable（按种类分三轮查，不按段顺序取首个，以防不稳定窗起在差段结束的那个探针上）；选点卡片在该段内显示橙色「不稳定」文字（状态色与文案都走 `UnstableOrange`／`traffic_legend_unstable`）。
  - `ui/TrafficChartScreen.kt`：不稳定块画法与差黄块同款——橙色 `0xFFEF6C00` 淡填充 alpha 0.13＋顶部 2dp 细线 alpha 0.6；图例在卡顿项之后加橙条＋「不稳定」；三份 `strings.xml` 新增 `traffic_legend_unstable`（Unstable／不稳定／不穩定）。没用现成的 `quality_unstable`（简体是「波动」，与设计卡的「不稳定」字样不符）。
- 不动：采样 tick、分桶、周／日统计、付费墙门禁、卡顿 5-tick 定义、不稳定整段结论阈值、其余六条、版本号、桌面版。
- 自查：三文件括号全平衡（0/0/0），完整 diff 已重读；`HealthKind` 只有本页在用（无穷举 `when` 会漏分支），`connectionStateAt` 只有选点卡片在调；卡顿点打开全屏图时读回（与探针同款时机），图开着时新卡顿不实时补点，重开才有——与第 1 条探针读回口径一致；本地 Gradle daemon 起不来是已知问题，编译验证靠 CI（本次不做，等通知）。
