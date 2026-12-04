# 设计卡：流量分析线段统计图优化（Android 1.7.4）

范围：只动流量图相关代码（`ui/TrafficChartScreen.kt`、
`util/TrafficSampler.kt`）。不做大更新、不加新功能、不动其他页面、
保留全部现有功能。

## 一、UI 布局与层级

全屏 Dialog（`DialogProperties(usePlatformDefaultWidth = false)`），
`Surface` + `MaterialTheme.colorScheme.background`，内容分两段：

- 顶部栏（ pinned，不滚动）：标题（`headlineSmall`）+ 关闭
  `IconButton`，左右 16dp 边距；整页 `safeDrawingPadding()`，
  底部不滑进手势条。
- 正文（可垂直滚动，`verticalScroll`）：纵向 12dp 间距，依次是——

  1. 时段切换 `TuxunSegmentedRow`（2 分钟 / 10 分钟 / 30 分钟 /
     1 小时 / 2 小时），满宽；
  2. 图例（见下）；
  3. 图表区 320dp（`InteractiveChart`）+ 下方起 / 中 / 止三段
     时间轴标签；
  4. 峰值压制条 `PeakScaleBar`（仅当窗口峰值 > 0）；
  5. 选点信息卡（`TuxunCard`，`AnimatedContent` 交叉淡入淡出）；
  6. 窗口汇总卡（平均延迟 / 总流量 / 断开次数，三列等宽）；
  7. 「回到现在」按钮（仅非跟随模式时出现）。

颜色：线条与填充走主题色——下载线 `colorScheme.primary`、
上传线 `colorScheme.tertiary`、基线 `outlineVariant`、十字线
`onSurface` 40% 透明；文字 `onSurfaceVariant`。健康覆盖层保留
语义色（差黄 `0xFFFACC15`、断开红 `0xFFEF5350`、良好绿
`0xFF43A047`），因为它们与延迟分档（OK / 差 / 断开）的含义绑定，
换主题色会丢掉含义。图表区不手画任何 M3 组件，线条、填充、
色块本来就是 Canvas 绘制内容，不属于“仿 M3 组件”。

### 各状态

- 正常：有 ≥ 2 个点，图表 + 轴标签 + 压制条 + 信息卡 + 汇总卡全显；
  跟随模式下右缘追最新数据。
- 空数据（0 个点）：320dp 空态，静态吉祥物（`Mascot(animated = false)`）
  + 提示文字，居中；下方信息卡显示操作提示、汇总卡照常（数值为空态文案）。
- 采集中（只有 1 个点）：同尺寸空态，换“采集中”文案。
- 滑动中（单指横向 scrub）：十字线钉在手指对应时刻，信息卡实时跟，
  每换一个点轻震一次（节流 70ms）；手指顶到缩放视图的边缘区
  （56dp）时视图自动滑动，速度按压入深度 smoothstep 缓动。
- 缩放中（双指捏合 / 平移）：视图跨度夹在 10 秒（`MIN_VIEW_SPAN_MS`）
  到整窗口之间，以捏合中心为锚点；一出跟随模式就停在手动视图，
  「回到现在」按钮出现。
- 小屏 / 大字体：图例自动换行（见二），其余文字默认换行不截断；
  汇总卡三列等宽、数值可换行；页面整体可滚到底。

## 二、交互流程与反馈

- 时段切换：点分段选项 → `trafficWindowIndex` 改变 → 跟随模式复位、
  视图跨度 = 新窗口、选点与峰值上限清零；点按轻震。切换后入场
  sweep 在首页小图（`HistoryChart`）重播一次，大图不重播。
- 滑动（单指）：方向门先判横竖——横向超 touchSlop 才变 scrub
  并 consume，纵向直接让给页面滚动；轻点（没过 slop）松手时选
  中点下时刻；手指抬起即停边缘滑动。
- 缩放（双指）：捏合改跨度、质心漂移改平移，跨度与视口末端都经
  `clampEnd` 夹在数据范围内，不会滑出数据、不会丢点。
- 双击：回到跟随模式 + 跨度复位 + 清选点 + 轻震。
- 峰值压制条：竖向拖动改 Y 轴上限（指数步进，底部附近精细），
  双击或点重播图标回自动；拖动时按 5% 步进轻震。只改显示，
  不改记录数据。
- 图例：只读说明，不可点。本次由单行 `Row` 改成 `FlowRow`
  （`androidx.compose.foundation.layout.FlowRow`）。注意：BOM
  2025.01.00 / Compose 1.7.x 里的 FlowRow 仍是
  `@ExperimentalLayoutApi`，须在 `TrafficChartDialog` 上
  `@OptIn`；且 1.7.x 的重载没有 `itemVerticalAlignment` 参数，
  逐项用 `FlowRowScope.align(Alignment.CenterVertically)` 居中
  （教训：1.7.4 首版照着新版官方文档写了稳定 API +
  itemVerticalAlignment，CI 编译失败，修复轮已改成上面这种
  1.7.x 写法；以后查 API 必须对着构建文件里定的版本，不许
  拿最新版文档当依据）：横向间距 14dp 不变，行间距 6dp，
  垂直居中对齐；
  8 个元素（下载圆点 + ↓、上传圆点 + ↑、差色条 + “差”、断开色条
  + “断开”）宽度不够时自动折到下一行，小屏与字体放大都不再
  挤出屏幕。顺序与颜色与原来一致。

## 三、动画（官方 Material 3 动效体系）

全站动画风格由 `TuxunAnim.kt` 的 `animStyle()`（Spring / Soft /
Reduced 三档）统一管，本页沿用，不自创动效参数：

保留的动画（全部是事件驱动，没有常驻动画）：

- 入场 sweep：`Animatable` 一次性 900ms（Reduced 档 150ms），
  `FastOutSlowInEasing`，线条自左向右展开；只在进页时跑一次。
- Y 轴上限 `animateFloatAsState`：300ms tween（Reduced 档 120ms），
  只在可见峰值变化时动；手动压制时直接取上限值，不经过它，
  拖动跟手无延迟。
- 选点信息卡 `AnimatedContent`：按 `tuxunFadeSpec` 交叉淡入淡出，
  只在选点变化时动。
- 「回到现在」按钮 `AnimatedVisibility`：只在跟随状态变化时动。
- 页面入场 `tuxunPageEnter()`：进页一次。

删掉的动画：

- 边缘滑动帧循环（`InteractiveChart` 内 `LaunchedEffect(Unit)` 的
  `while (true) + withFrameMillis`，审计 #74）：原来手指离开、
  速度已是 0 也每帧醒一次。改为“按需启动”——平时协程挂在
  `snapshotFlow { edgePanVelocity.value }.first { it != 0f }` 上等，
  不占帧；速度非 0 时才进帧循环，速度一归 0（手指抬起、双指
  接管、滑到数据尽头）循环退出并重新挂起等。滑动的位移、速度
  缓动、选点重钉逻辑原样不动，手感不变。

本页没有其他常驻动画（空态吉祥物已是静态；电源圆盘等动画
不在本文件，不动）。改完后本页静止时零帧回调，动只发生在
数据变化与手势期间。

## 四、审计条目修法

- #74（`TrafficChartScreen.kt:901` 边缘滑动死循环）：见三、
  “删掉的动画”。只在 `edgePanVelocity != 0f` 时跑帧循环，
  归 0 即挂起。验证：打开大图静置，不应再有每帧回调；
  顶住边缘滑动时视图仍连续滑动、松手即停。
- #123（`TrafficChartScreen.kt:251` 图例 Row 溢出）：见二、
  “图例”。`Row` → `FlowRow`，横向 14dp、行间 6dp，
  8 元素顺序颜色不变。验证：小宽屏与系统字体放到最大时，
  “断开”一项仍可见（折到第二行）。
- #140（`TrafficSampler.kt:449–464` 补点循环无上限）：冻结
  补点按秒逐点跑，过夜冻结 ≈ 28800 次 `history.record`，
  卡住采样线程。加 cap：`MAX_FILL_SECONDS = 7200`
  （= 2 小时，恰好是图表能显示的最长窗口，超过它的逐秒点
  在图上永远看不见）。超了的部分不再逐秒补，改为一段汇总点
  ——一次 `history.record(startMillis = 冻结起点,
  durationMillis = 超出秒数 × 1000, upBytes/delta, downBytes/delta)`，
  字节总数与平均速率与原来逐秒摊分完全一致；日报、小时、
  终身总量仍由 `onDeltas` 用原始 delta 累加，不受影响；
  `samples`（首页 120 点）只取尾部 120 点，行为不变。
  汇总点落在图表窗口起点之前（冻结超过 2 小时时），不影响
  可见曲线；窗口内的最近 2 小时仍是逐秒平台。
  同时把 `ArrayList(seconds.toInt())` 改成按 cap 后的点数分配，
  极端时长不再有 Int 溢出风险。

## 五、调教（只做有实据的小优化，不动采样语义）

- 补点循环封顶（见四、#140），采样间隔、GAP 上限（3 秒）、
  分层（10 分钟细点 / 10 秒桶 / 2 小时）与数据口径一律不动。
- 其余不碰：`visible` 过滤、`totalsInWindow`、`windowPeak`
  每次都只扫约 ≤1300 个点，开销可忽略；Canvas 每帧的
  `smoothPathOf` 只在重组时跑，改动收益小、回归风险大，不动。

## 六、回归清单（自查对照）

- 时段切换 5 档都切得动，切换后跟随复位、选点清空；
- 滑动选点、十字线、信息卡、轻震都在；边缘滑动顶住能走、松手停；
- 双指缩放 10 秒～整窗口、双击复位；
- 图例 8 项全可见，小屏/大字体换行；
- 峰值压制条拖动、双击、重播回自动；
- 汇总卡三数与断开计数与改前一致；
- 空数据 / 采集中空态正常；
- 打开大图静置不再每帧空转（#74）；
- 冻结超 2 小时后恢复，采样线程不卡、日报总量不少（#140）。
