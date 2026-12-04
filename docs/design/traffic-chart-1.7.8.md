# 设计卡：流量图第二轮优化（Android 1.7.8）

范围：只动流量图相关代码（`ui/TrafficChartScreen.kt`、`util/TrafficSampler.kt`、
`util/TrafficHistory.kt`、`ui/MainScreen.kt` 里的小图部分、`ui/EasterEggDialog.kt`、
三份 `strings.xml` 的彩蛋文案）。不做大更新、不加新功能、不动其他页面、
不动付费墙门禁、不动采样与数据调度、保留全部现有功能与原有元素。

版本说明：用户 2026-12-05 02:43 六张截图亲定这八件进 1.7.8（1.7.7 之后）。
注意：审计高危批的分批计划（`docs/design/audit-fixes-plan.md`）把 1.7.8
写成了 Tor 生命周期（#16、#17、#18、#19、#24）——与用户这句冲突，
以用户说的为准，Tor 那批往后顺延，计划文件由主代理协调改号。
本卡只管流量图八件。

前置：1.7.7（审计高危第一批）正在改 `MainActivity.kt`、`MainScreen.kt` 等
文件，本地已有未提交改动。1.7.8 写代码前必须先 fast-forward 到 1.7.7 落地
后的 main 再动手，不许和 1.7.7 撞车。行号以 1.7.6 为准，动手前复核。

## 根因核实（2026-12-05 凌晨逐项读码，全部属实）

1. 后台延迟断档：延迟探针跑在 `MainActivity.main()` 的每秒 ticker 循环里
   （`BaseActivity.onCreate` 的 `launch { main() }`，Activity 作用域；
   `MainActivity.kt:865` 每 15 秒 `launchQualityProbe()`）。`delayHistory`
   只放内存（`takeLast(40)`／`takeLast(480)`），从不落盘；而流量采样在
   `TrafficSampler` 应用作用域跑、历史每 10 秒写盘。所以 Activity 被划掉
   或被系统回收后探针就停，进程重起后延迟历史是空的——流量线还在，
   延迟却缺段；选点卡片在缺段处显示「無數據」（用户图 1 的 02:07:55
   就是一例）。
2. 双指缩放不同步：`InteractiveChart` 的 `onTransform` 只改
   `viewSpanMs`／`viewEndMs`，`trafficWindowIndex`（顶部五段）完全不动；
   `LaunchedEffect(windowIndex)` 只在点段时复位视图。缩到 2 小时，
   高亮还停在原来那段。
3. 主页小图 2 小时中间空白：`HistoryChart` 的 `viewStart = dataEnd -
   windowMs`，右锚定；2 小时窗只有 40 分钟数据时，左边 80 分钟是空的，
   线从最右侧开始。2 分钟窗走原来的逐秒 `TrafficChart`，不动。
4. 纵轴上限滑条：`PeakScaleBar` 的拖动手柄只累加 `totalDyPx`（纵向），
   横向位移一行没读——左右滑当然不动；因子
   `startFactor * exp(-dy * 0.006)` 夹在 `0.02..3.0`，而填充宽度
   `fillFraction` 又夹在 `0..1`——滑过头时条子早满格了，数值还能一路
   加到 3 倍峰值；纵向手势驱动横向填充，轴本身就是反的。
5. 卡顿蓝点：卡顿定义在 `TrafficSampler.kt:585`——连续 5 个 tick
   零速率（且本会话已搬过流量）记一次，只存个数 `stallCount`，
   没有时间戳，图上没法画。进阶页的卡顿次数 261／探测次数 40 就是
   这个数。
6. 不稳定区域块：`analyzeHealth` 只产两种段——Outage（连续 2 个
   失败探针）与 Poor（连续 2 个 >300ms 的坏探针）；「不稳定」是进阶页
   `summarizeQuality` 对整段探针算出来的窗口级结论（抖动判定），
   抖动本身不产生段，所以整段判不稳定时图上可以一块颜色都没有。
7. 主页小图表达：图 4 的 1 小时窗，单个 1.02 MiB/s 尖峰把
   `animatedMax` 顶上去，其余流量全被压平成基线；图 5 的 2 分钟窗，
   逐秒突发数据画出来就是梳齿——数字是对的，是形状难读。
   元素（标题、时钟、峰值标签、全屏按钮、总量、周切换、日条）与
   调度（采样 tick、分桶）一律不动。
8. 摸头彩蛋：实际有 3 句（`egg_pat_line_1/2/3`），逻辑是
   `patCount 1–2 → 第 1 句，之后奇数 → 第 2 句、偶数 → 第 3 句`
   （`EasterEggDialog.kt:77-79`），所以用户只听到两句在轮。

## 一、UI 布局与层级

全屏图（`TrafficChartDialog`）布局不动：顶栏 → 五段切换 →
图例（FlowRow）→ 图区 320dp → 起／中／止轴标签 → 纵轴上限条 →
选点卡 → 汇总卡 → 「回到当前」按钮。只加两样：

- 图例加两项（FlowRow 自动换行）：蓝色圆点＋「卡顿」、
  橙色短条＋「不稳定」，顺序排在断线项之后。
- 图区里加两层绘制（都在现有 Canvas 内，不加新组件）：卡顿蓝点
  （画在基线处）、不稳定橙色区域块（画法与差黄块同款：淡填充＋
  顶部细线）。

主页小图（`HistoryChart`，96dp）布局不动：标题行、峰值标签、
总量行、周切换、日条全部原样。只改两处画法：X 轴按数据 span
贴合（见二）、Y 轴取 P95（见四）。

进阶页（`TrafficAdvancedDialog`）不动：卡顿次数、探测次数、
「不稳定」结论的算法与文案都不改，只给图上补对应的点和块，
两边口径一致。

## 二、交互流程与反馈

1. 后台延迟不断档
   - 探针调度搬出 MainActivity，交给应用作用域（`TrafficSampler`
     的 tick 或一个小的 `DelayProbeWorker`，随隧道运行状态走，
     每 15 秒一次，与现在同频）；采样写盘：探针追加进一个小文件，
     上限 480 条（2 小时），tmp 写＋rename，与历史文件同款写法；
     UI 进程只读，打开全屏图时把落盘探针读回来拼进 `delayHistory`。
   - 探针要调 Clash 核心（`healthCheck` 走服务 Binder），编码前
     必须先核实应用作用域能不能拿到这个 Binder；核实不通过时，
     本条改做「诚实断档」：图上把无探针的时段画成灰色「无数据」
     带（与 `splitRuns` 的断线同理，不许悄悄连线），并在交付时
     老实写明后台探针没通、只做到了不断线假装。
   - 交互不变：选点、汇总、断线数照常；缺段处的选点卡片仍显示
     「無數據」，但旁边多一行小字说明这段在后台没采到（不许编
     一个延迟数填上去）。
2. 双指缩放与五段同步
   - 捏合时高亮实时跟：高亮段＝与当前 `viewSpanMs` 对数距离最近
     的一段（五段：2 分钟／10 分钟／30 分钟／1 小时／2 小时），
     只变高亮，不写 `state.trafficWindowIndex`（写了会触发
     `LaunchedEffect(windowIndex)` 复位视图，和捏合打架）。
   - 松手时，若跨度与某段在对数上差 15% 以内，跨度以 300ms
     `FastOutSlowInEasing` tween 贴到那段，并轻震一次（`Haptics.Kind.Tap`，
     现成）；差得远就留在自由跨度，高亮仍显示最近一段。
     平移（双指质心漂移）松手时，视图末端跟跨度走同一个 tween
     收尾，不许松手后跳变。
   - 点段照旧：写 `trafficWindowIndex` → 跟随复位＋跨度＝新窗口
     ＋选点清零＋轻震。Reduced 动效档：贴合不做 tween，直接到位，
     震动照常（震动不是视觉动画，现有一贯如此）。
3. 主页小图 2 小时不留白
   - X 轴贴合数据：`viewStart = max(dataEnd - windowMs,
     第一个点的 startMillis)`——数据只有 40 分钟时，画布就画
     这 40 分钟，线铺满宽度；标题仍写「最近 2 小时」（窗口没变，
     变的只是画布的 X 映射）。数据调度、采样、分桶一行不动。
   - 2 分钟窗仍走原来的逐秒 `TrafficChart`，不动。
4. 纵轴上限滑条
   - 横向驱动：手指在条上的 X 位置直接定因子（`factor =
     (x / barWidth).coerceIn(0.02f, 1f)`，像真滑条一样指哪打哪）；
     横向拖动改量也行（`dx / barWidth` 累加到起始因子）；纵向
     拖动不再读数，轴不再反。
   - 因子上限 1.0：上限永远不超过窗口峰值（上限本就是用来压尖峰
     的，顶到 3 倍峰值没有意义）；填充宽度恒等于因子，条子满格
     时数值就是峰值，不许再出现「条满了数还在加」。
   - 滑到最右（因子 ≥0.995）即回自动（清掉 cap，显示「自動」）；
     双击复位与重播按钮保留；每 5% 一震保留（`Kind.Tap`）。
   - 状态：自动（灰条＋「自動」）／手动（主色填充＋数值）／
     顶到最小 0.02／顶到最大 1.0（即自动）。
5. 卡顿蓝点上图
   - 采样器记时间戳：`zeroStreak` 到 5 的那一刻记一次
     `stallAtMillis`，只存最近 512 个，与 `disconnectTimes`
     同款 `takeLast` 写法，随快照／历史文件落盘，UI 进程只读。
   - 图上画蓝点：`Color(0xFF1E88E5)`（与下载紫线拉开，对比度比
     现有图例色高），白圈 4dp＋蓝芯 3dp（与十字线选点同款画法），
     落在卡顿那一秒的 X 位置、基线处。
   - 密度自适应：按像素列合并——同一 3px 列里多个卡顿只画一个点，
     缩得越远点越少；点半径恒定 3dp，不随缩放变大变小；选点卡片
     在该点前后 10 秒内有卡顿时，多一行「卡顿」小标签。
   - 图例加蓝点＋「卡顿」一项。
6. 不稳定区域块
   - 新增 `HealthKind.Unstable`：在 `analyzeHealth` 里加一趟
     滑动窗口——每连续 4 个探针（60 秒）算一次
     `summarizeQuality`，结论是 Unstable 的窗口记一段
     `[首探针.atMillis, 末探针.atMillis + 15 秒]`；已进 Outage／
     Poor 段的探针不参与（与现有 Poor 趟排除 Outage 同理）；
     相邻段合并。
   - 画法与差黄块同款：橙色 `0xFFEF6C00`（进阶页「不稳定」的
     同一个色）淡填充 alpha 0.13＋顶部 2dp 细线 alpha 0.6；
     图例加橙条＋「不稳定」。
   - `connectionStateAt` 加 `ConnectionState.Unstable`，优先级
     Outage ＞ Poor ＞ Unstable；选点卡片在该段内显示橙色
     「不稳定」文字。口径说明：分片结论与进阶页整段结论用同一
     套阈值（`summarizeQuality` 的 failRate／jitter 界），只差
     在范围（60 秒片 vs 整段），定义上不会互相打架。
7. 主页小图表达（元素与调度不动）
   - Y 轴取 P95：`HistoryChart` 的 `targetMax` 改为可见点速率的
     95 分位数 × 1.1（点数 ＜20 时仍用绝对峰值）；孤峰顶到上沿，
     线不断，峰值数字仍以标题行的「峰值 ↓↑」标签为准，不丢信息。
   - 2 分钟窗的梳齿是逐秒真实数据，不做平滑（平滑会压掉真峰值，
     与峰值标签对不上），保持原样；只修长窗口的空白（第 3 条）
     与尖峰压扁（本条）。
   - 元素清单一个不动：标题、时钟图标、峰值标签、全屏按钮、
     总量行、周切换（本週／上週／最近 7 天）、日条。
8. 摸头彩蛋 14 句循环
   - 文案扩到 14 句（`egg_pat_line_1..14`，三份语言齐全），
     循环改成顺序取：`line = lines[(patCount - 1) % 14]`，
     第 1 拍第 1 句，第 14 拍第 14 句，第 15 拍回到第 1 句；
     拍前文案为空、挤压动画、淡入淡出、对话框布局全不动。
     现有 1–3 句原文保留作前三句。

## 三、动画（官方 Material 3 动效体系）

沿用 `TuxunAnim.kt` 的 `animStyle()`（Spring／Soft／Reduced 三档），
不自创动效参数：

- 缩放贴合：跨度 tween 300ms `FastOutSlowInEasing`（Reduced 档直接
  到位）；平移收尾共用同一个 tween；高亮切换跟跨度走，不另加动画。
- 纵轴上限条：手指跟手直出（手动上限本来就不用动画，跟手无延迟）；
  滑到最右回自动时，填充以 200ms tween 收回（Reduced 档直接清）。
- 卡顿蓝点、不稳定块、后台断档带：数据层绘制，无动画；随视图
  滚动／缩放自然进出，不闪现。
- 彩蛋：挤压与淡入淡出照旧。
- 保留的既有动画一行不动：入场 sweep、Y 轴 `animateFloatAsState`、
  选点 `AnimatedContent`、「回到当前」`AnimatedVisibility`、
  页面 `tuxunPageEnter()`、小图窗口切换 sweep。

## 四、文案：摸头 14 句（三语逐字）

第 1–3 句沿用现有文案；第 4–14 句新写。每句吉祥物口吻，轻松俏皮，
各不相同。

| # | 简体中文 | English | 繁體中文 |
|---|---|---|---|
| 1 | 嘿嘿，有点痒。 | Hehe, that tickles. | 嘿嘿，有點癢。 |
| 2 | 好啦，再摸要收费了。 | Okay, pats are charged from now on. | 好啦，再摸要收費了。 |
| 3 | 充满电了，随时待命。 | Fully charged. Ready when you are. | 充滿電了，隨時待命。 |
| 4 | 摸得我都快睡着了，呼…… | You're petting me to sleep… zzz. | 摸得我都快睡著了，呼…… |
| 5 | 今天搬了这么多流量，也让我歇会儿。 | I've carried so much traffic today — let me rest a bit. | 今天搬了這麼多流量，也讓我歇會兒。 |
| 6 | 别摸了别摸了，头都要秃了。 | Stop, stop — I'll go bald at this rate. | 別摸了別摸了，頭都要禿了。 |
| 7 | 再摸一下，我就给你变个小彩蛋。 | One more pat and I'll show you a little surprise. | 再摸一下，我就給你變個小彩蛋。 |
| 8 | 信号满格，心情也满格。 | Full bars, full mood. | 訊號滿格，心情也滿格。 |
| 9 | 摸头杀生效，延迟减 10ms（骗你的）。 | Head-pat buff: −10 ms latency. (Not really.) | 摸頭殺生效，延遲減 10ms（騙你的）。 |
| 10 | 你今天都摸我好多次了，我全记着呢。 | You've patted me so many times today — I'm keeping count. | 你今天都摸我好多次了，我全記著呢。 |
| 11 | 电充满了，今晚继续搬流量。 | Charged up. Back to carrying traffic tonight. | 電充滿了，今晚繼續搬流量。 |
| 12 | 摸我可以，顺手去给 TuxunChat 点个 star 哦。 | Pats welcome — and maybe give TuxunChat a star too. | 摸我可以，順手去給 TuxunChat 點個 star 哦。 |
| 13 | 头顶的天线收到你的喜欢了。 | My little antenna just received your affection. | 頭頂的天線收到你的喜歡了。 |
| 14 | 好了，十四句都摸完了，咱们从头再来一遍。 | That's all fourteen — let's start over from the top. | 好了，十四句都摸完了，咱們從頭再來一遍。 |

## 五、回归清单（真机验）

1. 后台断档：开代理后把 App 切后台半小时再回来，全屏图里那段
   时间有延迟线（不断档）；划掉 App 重进，过去 2 小时的延迟
   历史还在（不止流量线在）。
2. 缩放同步：双指张开缩到 2 小时，顶部「2 小时」亮起、贴合时震
   一下；合拢缩到 10 分钟，「10 分钟」亮起；点段照旧复位。
3. 小图不留白：主界面时间线切 2 小时，线铺满宽度、中间不再
   大片空白；2 分钟窗还是原来的逐秒图。
4. 滑条：左右横滑能调、上下滑不动；滑到头数值不再加（最大就是
   窗口峰值）；滑到最右回「自動」；双击复位还在。
5. 蓝点：进阶页卡顿次数多的一次连接，全屏图里对应时刻有蓝点；
   缩到 2 小时点变稀但不糊成一片；图例里有「卡顿」；点中卡顿
   那一秒，选点卡片多一行「卡顿」。
6. 不稳定块：进阶页判「不稳定」的那段，图上有橙色块；选点到块
   里显示橙色「不稳定」；图例里有「不稳定」。
7. 小图表达：1 小时窗一个尖峰不再把其余流量压成一条线；峰值
   标签数字与原来一致；周切换、日条、总量都不变。
8. 彩蛋：连点 15 下「摸摸头」，14 句按表顺序出现，第 15 下回
   到第 1 句；三语切换后文案跟着变。

## 六、实施清单

- 版本 1.7.8／107007（1.7.7 之后），tag 打在 bump 提交上；
  release-notes 写 `release-notes/release-notes-v1.7.8.md`（绝不放
  仓库根目录），写清八件；双变体同发布页，付费版门禁在、免费版
  门禁无、两版 Tor 都在。
- 改动文件：`TrafficChartScreen.kt`（缩放同步、滑条、蓝点、不稳定
  块、选点卡片）、`TrafficSampler.kt`（探针落盘、卡顿时间戳）、
  `TrafficHistory.kt`（`HealthKind.Unstable`、滑动窗口分片、
  `connectionStateAt`）、`MainScreen.kt`（只动小图 X 贴合与 Y 取 P95，
  其余元素不动）、`EasterEggDialog.kt`（循环逻辑）、三份
  `strings.xml`（`egg_pat_line_4..14`，三语齐全）。
- 不动：采样 tick、分桶、周／日统计、付费墙、引导、月度累计器、
  探针 15 秒频率、卡顿 5-tick 定义、不稳定整段结论的阈值。
- 风险点：第 1 条的后台探针要核 Binder 可行性（见二、1）；第 6 条
  的分片阈值与整段结论同源，交付时写明只差范围不差定义。
