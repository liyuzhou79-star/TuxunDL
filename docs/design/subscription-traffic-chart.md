# 订阅流量走势图（1.7.30，用户真机点名 2026-12-12 21:02/21:03）

## 需求原话要点

- 订阅列表卡片：左侧「当前选中」指示往下移一位，腾出的上方位置放折线统计图图标；点图标看这个订阅从添加那天到今天的流量变化。
- 点图标进**新页面**（不是弹窗），UI 与统计图要新颖、好看、精美（M3E 官方组件＋精致图表）：渐变填充面积、平滑曲线、上下行双线双色、图例、峰值/总量/日均统计卡。
- 图表可**拖动平移、双指放大缩小**看任意区间，点选/长按看某天上行＋下行数值。
- 快照分别存上行和下行（subscription-userinfo 本就有 upload/download 分开值），走势页可切换总量/上行/下行或双线同图。
- 空状态也要精美，不许一行字凑数。
- **首次**进入走势页先全屏展示一页说明：「这个我们不会监听你的隐私」＋几条小说明，说人话、别太严肃，7 语言。只首次出现，之后每次进、每次更新 App 都不再出现。

## 现状核实（远端 main 69501a0a，1.7.29 收尾已推）

- 卡片是 Compose `ProfilesScreen.kt` 的 `ProfileCard`：Row 左 `RadioButton(selected = profile.active)`（48dp 触控区，垂直居中），中 Column（名＋置顶标、类型、已用/总量＋到期、进度条、上次更新、等待/到期提醒行），右三点菜单（更新中换转圈）。截图左下红圈即 RadioButton 在高卡片里居中偏下的位置感；新布局按用户说的左列上下排。
- `Profile` 模型已有 `upload`/`download`/`total`/`expire`/`updatedAt`/`uuid` 分开字段，卡片已用 = upload+download。数据层不用改模型。
- 订阅列表每次加载走 `ProfilesActivity.fetch()`（进页、更新完成回调、回到前台），`queryAll()` 拿到全部订阅最新 userinfo——这是快照记录点，不需要新增后台任务。
- 「不记流量历史」开关在 `ServiceStore.privacyNoTrafficHistory`（多进程 store，1.7.24）；`TrafficSampler` 开着时停写四历史文件并在 on-transition 清除。一键清记录流量类走 `PrivacyCleanup.clearTraffic` → `TrafficSampler.clearTrafficHistory`。
- 备份 `util/Backup.kt`：profiles 段按 source 匹配/重建（UUID 会变，1.7.28 #63 自定义规则按新 UUID 重映射是先例），privacy 段 1.7.28 已加。
- 图标库 design res 只有 `ic_baseline_*` 向量图标，无 show_chart，需新增同风格向量。

## 新手教程已看标志核查（用户点名，结论：现在没这个 bug）

- 标志存法：`UiStore`（design 模块 SharedPreferences）两个普通布尔 `onboarding_completed`＋`disclaimer_accepted`，**不绑版本号/App 版本**。
- 所有出口（走完、顶部跳过、暂时跳过）都走 `OnboardingScreen.finish()` → `UiStore.finishOnboarding()` 同步 `commit()` 两标志一起落盘，失败重试一次，成功才进主页；老用户已同意免责声明的，`MainActivity` 自动补记 onboarding 完成，只全新安装看得到。
- 历史上真有过「点了跳过又出现」：1.7.5 两次异步 `apply()`、1.7.18 commit 派到 Dispatchers.IO，点完立刻杀进程丢标志——都已修（同步 commit 在点击线程）。
- 结论：跳过后更新 App 不会再出现，本批不修 onboarding。走势页首次说明**沿用同一套**：UiStore 普通布尔＋同步 commit。

## 1. 卡片新布局（ProfilesScreen.ProfileCard）

- 左列改 `Column`（宽 48dp，与现 RadioButton 触控区同宽，卡片总宽不变）：
  - 上：折线图 `IconButton`（48dp 触控区，图标 24dp，`ic_baseline_show_chart` 新增向量，tint 用 primary，contentDescription = 新串「查看流量走势」）。点它只开走势页，**不触发选中**（IconButton 自己消费点击，卡片 onClick 不受影响）。
  - 下：原 `RadioButton(selected = profile.active, onClick = onClick)`，选中/未选中两态不变，点它或点卡片其余处仍是切换当前订阅。
- 左列顶部对齐（`Alignment.Top`），图标与订阅名首行齐平；RadioButton 紧随其下。卡片高度由左列两行（96dp＋内边距）与右列内容取大者：带流量行的卡片原本就高于 96dp，高度基本不变；无流量数据的矮卡片会变高约 24–40dp，如实接受（用户点名的布局）。
- 列表滚动、animateItem、置顶排序、菜单、更新转圈全不变。长订阅名照旧换行不截断（右列 weight 不变）。

## 2. 数据层（新文件 app/util/SubscriptionTrafficStore.kt）

- 存储：`filesDir/subscription-traffic/<uuid>.json`，每订阅一个文件。内容 JSON 数组，每点 `{d: epochDay（本地时区）, u: upload, dn: download, t: total}`，按 d 升序。原子写（tmp＋rename，同仓惯例）。
- 记录点：`ProfilesActivity.fetch()` 成功拿到列表后，对每个 `total > 0 || upload + download > 0` 的订阅记一个当日点（同日覆盖为最新值）。进订阅页、更新完成、回到前台都会 fetch，等于「每天至少记一次＋每次更新后记一次」，不加后台任务、不加权限。功能上线前的日子没有数据，如实空状态，不编造历史；订阅添加日早于记录起始日时，页面副标题写记录起始日，不假装从添加日记起。
- 数值口径：存的是订阅服务商报的累计已用（upload/download 分开），不是本机实测流量。服务商重置周期后数值会变小，图上如实画出回落；日增量计算遇负值按「周期重置」处理（该日增量记为当日累计值本身，统计卡注明口径）。
- 保留：400 天封顶，记录时顺手裁掉更早的点（覆盖年付订阅一个周期＋余量）。
- 删订阅清数据：`ProfilesActivity` 删除成功后删对应文件；另外 fetch 成功后清掉不在列表里的孤儿文件（别处删的也兜住；fetch 失败保留旧列表时不清）。
- 「不记流量历史」开着：**停记**（同口径）。`record()` 先查 `ServiceStore.privacyNoTrafficHistory`，开着就整目录删除已有快照并直接返回（on-transition 清除，镜像 TrafficSampler 行为，开关拨开后下一次进订阅页即清干净）；走势页此时显示「已关闭」说明状态（见 §3），不画图。
- 一键清记录：流量类（`PrivacyCleanup.clearTraffic`）一并删 `subscription-traffic/` 整目录。清记录**不清**首次说明标志（见 §4），清完再进走势页直接看空状态，不重复教育用户。
- 备份：**带**。导出时每条 profile 条目加 `traffic_history` 数组（同文件格式）；恢复时按 source 匹配/重建后写到新 UUID 文件，与本机已有快照按日合并（同日取总量大者）；恢复时若「不记流量历史」开着则不写。旧备份无此段照常恢复；新备份给旧版 App 导入时多余字段被忽略（JSONObject 读法天然兼容）。取舍：换机不丢走势；快照只是流量数字，加密备份照样保护，明文备份的既有警告已覆盖。

## 3. 走势页（新 Activity＋新 Compose 屏）

- 入口：`SubscriptionTrafficActivity`（exported=false，configChanges=uiMode，同 MorePrivacyActivity 宿主模式），Intent 带 uuid＋name；页面自己读快照文件＋（能查到时）订阅当前值，查不到用快照末点。Manifest 注册，label 新串。
- 结构（整页 LazyColumn 滚到底，长名换行）：
  1. TopAppBar：返回＋标题订阅名（长名省略号只在顶栏，正文标题卡完整换行）。
  2. 头部卡：订阅名、记录区间（起始日–今天·共 N 天）、当前已用/总量＋百分比进度条（总量为 0 时只显已用）、到期日（有才显）。
  3. 模式分段条（M3E SegmentedButton）：双线 / 总量 / 上行 / 下行，默认双线。切换有动画（曲线颜色/数据过渡）。
  4. 图表卡（核心，Canvas 手绘，M3E 配色）：
     - 累计曲线：双线模式上行 tertiary 色、下行 primary 色，各带同色渐变填充面积（上浓下透）；总量模式单线 primary＋渐变；上行/下行单线对应色。平滑曲线（Catmull-Rom 转贝塞尔），线宽 2.5dp，末点圆点＋光晕。
     - 轴：Y 轴 4 条网格线＋字节刻度（toBytesString 口径），X 轴日期刻度按可见区间自适应（日/周/月），轴字 onSurfaceVariant。
     - 手势：单指拖动平移、双指捏合缩放 X 区间（`detectTransformGestures`，缩放 1x–50x、平移钳制在数据范围内，Y 轴随可见区间自动适配），双击复位全区间；点选/长按出十字线＋选中点放大，图表下方信息条显示该日日期、上行、下行、总量、当日增量。拖动与页面纵向滚动冲突处理：图表区手势消费横向与双指，纵向单指滑动让给页面滚动（方向锁定，横向位移占优才接管平移）。
     - 入场动画：曲线自左向右展开（animateFloat 0→1 裁剪），模式切换交叉淡入。
     - 图例：双线模式图例行（色点＋上行/下行＋末值），单线模式显该线末值。
  5. 统计卡行（2×2 或横滑小卡，M3E 卡片）：区间增量（末点−首点，重置口径见 §2）、日均增量、单日峰值（日期＋增量）、记录天数。数字大字阶、标签小字。
  6. 说明小字：数据来自订阅服务商每次更新返回的已用流量、只存本机、从本版开始记录。
- 状态：
  - 空（0 点或刚记 1 点）：精美空状态——渐变圆底＋大折线图标、虚线占位曲线剪影、「从今天开始记录」标题＋说明（每天打开订阅页/更新订阅时记一个点，过几天就有走势了），下方照常显当前已用卡。1 点时画单点＋提示明天就有第二点了。
  - 不记历史开着：盾牌图标状态＋「不记流量历史已打开」＋说明＋按钮跳更多隐私页。此时不读不画快照。
  - 加载中：短暂转圈（读文件在 IO 线程）。
- 无障碍：图表 Canvas 带 contentDescription 摘要（区间、总量变化）；分段条、按钮均为官方组件自带语义。

## 4. 首次说明页（只出现一次）

- 触发：进走势页时 `UiStore.subscriptionTrafficIntroSeen == false` 先全屏展示说明页（同 Activity 内整页替换，带入场动画），点「知道了」后进图表；返回键＝关闭页面且**不置位**（没看完下次再看）——或者置位？定：返回键不置位，只有明确点「知道了」才置位，避免误触返回被当看过。
- 标志：`UiStore` 新增普通布尔 `subscription_traffic_intro_seen`（默认 false），**不绑版本号**，更新 App 不再出现；置位走同步 `commit()`（沿用 onboarding 的 `finishOnboarding` 套路，新增 `markSubscriptionTrafficIntroSeen()` 同步提交、失败重试一次；两次都失败也放行进图表，下次进会再出现一次，不把用户困在说明页）。
- 一键清记录、清流量历史都**不清**这个标志；备份不带这个标志（换机首次进再看一次，合理）。系统清除应用数据后会再出现，属正常。
- 文案（说人话、不严肃，7 语言）：标题大意「放心，这个不监听你」；小说明四条：记的只是订阅已用流量这个数字（服务商本来就告诉 App 的那个）；不看你访问了什么网站、用了什么应用；数据只存在你手机本地，不上传、没服务器；不想记可以在更多隐私里打开「不记流量历史」，一键清记录也能随时删。配大图标＋渐变底，排版精美不凑数。

## 5. 字符串与文件清单

- 新字符串约 30 条 × 7 语言（app strings：values/values-zh/values-zh-rTW/values-ja-rJP/values-ko-rKR/values-ru/values-vi），格式化参数逐语言核对。含：图标描述、页标题、模式四档、图例、统计卡四项、选中日信息、空状态、已关闭状态、首次说明全套、说明小字。
- 新文件：`app/util/SubscriptionTrafficStore.kt`、`app/SubscriptionTrafficActivity.kt`、`app/ui/SubscriptionTrafficScreen.kt`、`design/res/drawable/ic_baseline_show_chart.xml`。
- 改文件：`ProfilesScreen.kt`（卡片左列）、`ProfilesActivity.kt`（记录点＋删订阅清文件＋开走势页回调）、`PrivacyCleanup.kt`（流量类清目录）、`Backup.kt`（导出/恢复快照）、`UiStore.kt`（首次标志＋同步置位）、`AndroidManifest.xml`（注册 Activity）、app strings ×7。
- 并行注意：1.7.29 中危第三批已收尾推 main（69501a0a），本批基于它改；卡片文件动手前再拉远端核对。

## 6. 收尾

- 版号 1.7.30/107030（根 build.gradle.kts）；CHANGELOG 顶部加 ## 1.7.30 入口不带「已发布」，1.7.29 入口发没发以收尾时远端为准（已发布才补标记，没发不动）。
- release-notes/release-notes-v1.7.30.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2，写明走势从本版开始记录、首次说明只出现一次。
- 推 main＋CI 绿停，发版主代理。真机待验：卡片左列两按钮不串扰、首次说明只出现一次（杀进程/更新后不再出现）、空状态、记一天后出线、拖动/捏合/点选、不记历史开时停记＋页面说明、一键清记录清掉走势、删订阅清文件、备份恢复带走势。
