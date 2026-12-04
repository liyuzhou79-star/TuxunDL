# TuxunDL 付费墙重做设计卡 — Android 1.7.6

- 状态：设计卡，未开工（只写设计卡，不写产品代码，不发版）
- 日期：2026-12-04
- 适用版本：**Android 1.7.6**（付费墙重做＋VIP 改包名，见 §7）
- 用户反馈（2026-12-04 23:50–23:52，真机验 1.7.5 付费版，亲口提的）：
  1. 现在的付费墙“就是一个纯白面板外加上纯文字”，UI 配色没搞；
  2. “最下面都到屏幕外了”——「关闭」「试用」「跳转」三个按钮跑出屏幕，点不到。
- 前置依赖：**1.7.5 已发布**（发布页 v1.7.5，free/paid 各 2 个 ABI，共 4 个 APK＋2 个 metadata，2026-12-04 晚已在发布页确认）；但代码仍等 1.7.5 收尾棒最终汇报确认后再动手（检查点第 2 步；同一代码库一版一版串行，不许撞车）。
- 总卡依据：`docs/design/tcpay-free-paid.md`（免费每月 800GiB、买断 120 TCPay 币、试用 365 天、订单码付款、优雅降级）。
- 现状依据（本地 HEAD，1.7.5 落地后 main）：`app/src/main/java/com/tuxundl/android/ui/PaywallDialog.kt`（1.7.5 新文件，全文已读）、`app/src/main/java/com/tuxundl/android/util/PaywallOrders.kt`（门禁判定、订单客户端、降级开关）。

---

## 1. 现状问题盘点（为什么用户看到的是纯白面板＋按钮出屏）

| 现象 | 根因（代码位置，核实过，不是猜的） |
|---|---|
| 纯白面板加纯文字 | `PaywallDialog.kt` 里 `Surface(Modifier.fillMaxSize())` 用的是默认 surface 色，浅色主题下就是一块纯白；内容全是裸 `Text`＋`Spacer`，没有 Card 分组、没有图标、没有配色分区——1.7.5 照抄 `ListEditDialog` 骨架时只搬了结构，没做视觉设计 |
| 三个按钮跑到屏幕外 | 底部 Row 只加了 `.safeDrawingPadding()`。魅族 Flyme 手势导航下，Dialog 窗口的 safe-drawing 底部 inset 可能为 0 或很小，Row 直接贴在屏幕最底边，按钮下半截被手势条盖住（用户截图里按钮只露一半）。`safeDrawingPadding()` 不是“导航栏之上”的保证，要显式用导航栏 inset |
| 大字号下按钮还可能横向溢出 | 三个 `TextButton` 排在一个 `Arrangement.End` 的 Row 里，无权重、无换行；字号放到最大时三个按钮＋间距总宽超屏，末尾的「跳转」会被横向挤出可视区 |

**结论：1.7.5 的付费墙结构是对的（全屏 Dialog＋内容滚动＋底部三按钮），错的是视觉和底部栏的 inset 写法。本次重做只动表现层和底部栏，不动门禁判定、不动订单逻辑、不动试用逻辑。**

---

## 2. 重做目标（一句话）

打开付费墙第一眼就能看出来这是一个正经的 M3 页面（分区卡片＋图标＋配色），内容随便滚，底部三个按钮永远固定在屏幕内、系统导航栏之上，任何字号、任何导航方式下都点得到。

---

## 3. 布局：从上到下（全屏 Dialog，结构不变，表现重做）

整体仍是全屏 Dialog（`DialogProperties(usePlatformDefaultWidth = false)`）＋ `Surface(fillMaxSize())` ＋ `Column(fillMaxSize())`，分三段：顶栏、内容区（滚动）、底部按钮栏（固定）。

### 3.1 顶栏

- 沿用现有 `TopAppBar`（标题 `paywall_title`＋左上角关闭按钮），不变。
- 顶栏下方加一条 `Divider`（`colorScheme.outlineVariant`），把顶栏和内容区隔开——1.7.5 没有这条线，标题和正文糊在一起是“纯白面板”感的一半来源。

### 3.2 内容区（可滚动，LazyColumn，weight(1f)）

内容按三张 M3 `Card` 分组，每张卡 `colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerLow)`、圆角 16dp、卡间距 12dp、卡内 padding 16dp。**不许再出现裸 Text 堆在纯白 Surface 上的写法。**

| 卡 | 内容（从上到下） | 图标＋配色 |
|---|---|---|
| **A 说明卡** | 标题行（图标＋“免费就能用”）；三行清单，每行图标＋一行字：①“免费：每月 800GiB 流量，下月 1 日恢复” ②“买断：120 TCPay 币，一次买断，永久全功能” ③“试用：新用户 365 天免费体验全部功能” | 标题图标用 `Icons.Outlined.Info`（primary 色）；三行图标分别用对勾／锁／时钟（`Check`／`Lock`／`Schedule`，`colorScheme.primary`）；清单行之间 8dp 间距 |
| **B 下载卡** | 标题行（图标＋`paywall_download_label`“下载 TuxunChat”）；发布页地址一行（primary 色，可点跳浏览器）；下面一行小字 `paywall_download_hint`（`onSurfaceVariant`） | 标题图标用 `Icons.Outlined.Download`（primary 色）；地址行可点区域整行响应，不只文字本身 |
| **C 付款卡**（付款区，见 §4） | 标题行（图标＋`paywall_order_code_label`“订单码”）；二维码（240dp，居中）＋32 位码（一行，`bodyLarge`，可点复制）＋“复制订单码”按钮；通道未通时整块付款区显示降级态（见 §4） | 标题图标用 `Icons.Outlined.QrCode`（primary 色）；二维码放在 `surfaceContainerHighest` 的圆角底板上（白底二维码在纯白面上没有边界，底板是必须的） |

- 内容区 `LazyColumn` 加 `contentPadding = PaddingValues(bottom = 16.dp)`，保证最后一项滚到底时不贴着按钮栏。
- 试用已过期时（`trialExpired`），在说明卡底部多一行 `paywall_trial_expired`（error 色小字），沿用 1.7.5 逻辑。
- 文案 key 全部复用 1.7.5 的 `paywall_` key；新增只有三个分区标题 key（见 §6）：`paywall_section_about`、`paywall_section_download`、`paywall_section_payment`。

### 3.3 底部按钮栏（本次重做的硬要求，三个按钮必须固定在屏幕内）

- 结构：内容区之外、Column 最底部，一个独立的 `Surface`：`color = colorScheme.surfaceContainer`（带底色，与内容区纯白拉开层次）＋顶部一条 `Divider`（`outlineVariant`），内 padding 12dp。
- **inset 写法（定案，针对 1.7.5 的教训）**：按钮栏 `Modifier` 上显式加 `.navigationBarsPadding()`（导航栏高度，系统导航栏之上）＋ `.imePadding()` 不需要（本页无输入框）。**不许只用 `.safeDrawingPadding()`**——Flyme 手势导航下它不可靠。`navigationBarsPadding()` 是“系统导航栏之上”的直接保证。
- 三个按钮排在一个 Row 里，**每个按钮 `Modifier.weight(1f)`**，横向均分，按钮文字单行、超长时省略（`maxLines = 1`），大字号下三个按钮只会变窄、不会把谁挤出屏幕。按钮之间 8dp 间距。
- 按钮样式（M3 官方组件，不手画）：
  - 「关闭」：`TextButton`（次要动作，纯文字）；
  - 「试用」：`FilledTonalButton`（主推动作——通道没通时试用是唯一能走通的路，给它 tonal 底色；通道通了以后仍是主推，见 §4）；
  - 「跳转」：`OutlinedButton`（描边按钮，与试用拉开主次）。
- 按钮行为不变：关闭只关；试用领 365 天＋弹第二框（公益项目文案＋star 入口，沿用 1.7.5 的 `AlertDialog`，不动）；跳转开浏览器到发布页。
- 底部栏高度固定，不随内容滚动；内容区 `weight(1f)` 把它顶在底部——结构与 1.7.5 相同，只改 inset 和按钮样式。

---

## 4. 付款区预留（二维码＋32 位订单码，通道通了才显示）

- **付款区位置固定在 C 卡里，不许挪到别处。** 通道状态只决定 C 卡里显示什么，不改变页面结构：
  - **通道已通**（TuxunChat 订单接口 v30 落地、`PAYWALL_ORDER_CHANNEL_READY = true` 之后）：C 卡显示二维码（扫码即付 120 币的订单）＋32 位随机码（阿拉伯数字＋小写英文字母）＋“复制订单码”按钮，复制成功出 Toast“已复制”。建单／查单逻辑沿用 1.7.5 的 `PaywallOrders.kt`，本卡不改。
  - **通道未通**（现在，v30 没建）：C 卡不编假码、不出二维码，只显示一行红字 `paywall_channel_not_ready`“支付通道还没通，先领试用”＋主推「试用」按钮（底部栏的 `FilledTonalButton` 已是主推态）。**降级态是硬规矩，1.7.6 不许改。**
  - **查单中**：C 卡显示转圈＋`paywall_checking`“正在确认支付…”，三个按钮 disabled（沿用 1.7.5 的 `checking` 态）。
- 解锁成功后的行为不变：切回 App 查单，服务端说付了才解锁（`paidUnlocked = true`），关菜单直接进流量图；回跳链接一个字都不信。

---

## 5. 动画与交互（官方 M3 动效体系，不自造）

- 沿用 1.7.5：Dialog 进出用 M3 默认淡入＋缩放；内容区滚动用 LazyColumn 自带；按钮按压用 M3 默认涟漪；解锁成功用 M3 Emphasized 曲线单次 300–400ms 淡入淡出＋对勾缩放。
- 新增的卡片入场：复用 `TuxunAnim.kt` 的 `tuxunStagger` 错峰入场（三张卡依次淡入上浮，单次，不循环）。
- “减少动画”模式下全部降级为淡入淡出或直接切换（复用现有动画风格设置，不另起一套）。
- **不许出现常驻无限动画**（流量图 1.7.4 修掉的每帧空转循环就是反面例子）。
- 滚动（硬要求）：内容区 `LazyColumn` 本来就能滚；验收时 360×640 小屏＋最大字号逐项滑到底，确认 C 卡底部的码／红字能完整看到，底部三个按钮全程固定、不跟随滚动。

---

## 6. 文案三语（新增 key 只有 3 个，三份齐全）

`app/src/main/res/values/strings.xml`（默认英文）、`values-zh/strings.xml`（简体）、`values-zh-rTW/strings.xml`（繁體）；**三份文件里的 key 必须一一对应，缺一个都不行。** 其余文案全部复用 1.7.5 的 `paywall_` key，一个字不改。

| key | 简体中文（values-zh） | English（values） | 繁體中文（values-zh-rTW） |
|---|---|---|---|
| `paywall_section_about` | 免费就能用 | Free is enough | 免費就能用 |
| `paywall_section_download` | 下载 TuxunChat | Download TuxunChat | 下載 TuxunChat |
| `paywall_section_payment` | 订单码付款 | Pay with order code | 訂單碼付款 |

注：`paywall_section_download` 与现有 `paywall_download_label`（“下载 TuxunChat”）文案相同但 key 不同——分区标题与卡内标题是两个位置，分开 key，改一处不牵连另一处。

---

## 7. VIP 版（付费版 flavor）改包名（用户已亲定要改，新包名等他一句话）

### 定案（流程）

- **新包名还没定。** 用户 2026-12-04 23:52 亲口说“给 VIP 版改个包名”，但新名字还没给。**实现时先做本卡其他部分，改包名那一步等主代理把他定的名字发过来再动手，绝不自己编一个。**
- 改的只是 **`meta` flavor（付费版）的 applicationId**，免费版 `free` flavor 的包名 `com.tuxundl.android` **不动**。

### 改法（已核实落点，只等名字）

- 位置：仓库根 `build.gradle.kts`，`productFlavors` 里的 `create("meta")` 块。`meta` 现在没有自己的 `applicationId`，继承 `defaultConfig` 的 `com.tuxundl.android`。
- 写法照抄同文件里 `tv` flavor 的现成 pattern：`if (isApp) { applicationId = "<新包名>" }`（`tv` 是 `com.tuxundl.android.tv`，见 `build.gradle.kts:187-193`）。只加这一行，不动 `defaultConfig`、不动其他 flavor。
- `namespace` 不动（`com.tuxundl.android`，代码包名与应用包名是两回事，改 applicationId 不用动任何 import）。
- 应用名、图标、签名（正式钥匙）、versionName/versionCode（1.7.6/107006）全部不变。

### 影响清单（必须写进发布说明，老实告诉用户）

1. **不能覆盖升级。** 包名一换，付费版 1.7.5 的老用户装 1.7.6 付费版时系统会当成另一个 App：要先卸载旧的再装新的（数据会丢——订阅、设置、流量统计都在应用私有目录，卸载即清；发布说明里写清“先备份导出订阅再卸载”，备份导出是免费功能）。
2. **免费版不受影响。** 免费版包名还是 `com.tuxundl.android`，1.7.5 免费版 → 1.7.6 免费版正常覆盖升级。
3. **两个变体装机后共存。** 改名后付费版和免费版是两个不同的包，同一台手机上能同时装（各算各的数据、各算各的流量额度）。
4. **`UpdateCheck.pickAsset` 不用改。** 选档逻辑看的是 `BuildConfig.PAYWALL_ENABLED`（付费版 true → 跟 `-paid-`，免费版 false → 跟 `-free-`），不是包名；新包名只要不以 `.legacy` 结尾，`packageName.endsWith(".legacy")` 那条分支就不会误触发。实现时核对一次即可。
5. **打包与文件名不变。** workflow 一次 run 仍出 `assembleMetaRelease`＋`assembleFreeRelease`；附件名仍是 `tuxundl-1.7.6-paid/free-<abi>.apk`，免费在先。改包名不改文件名规则。
6. **桌面三端、TV 版不动。** 只改 Android 手机付费版 flavor。

### 验收（改包名后必验）

- 付费版 APK 解包核对 `applicationId` = 新包名（`aapt2 dump badging` 看 `package: name=`），versionName 1.7.6 / versionCode 107006，签名与正式钥匙一致；
- 免费版 APK 包名仍是 `com.tuxundl.android`；
- 旧付费版 1.7.5 手机上装新付费版会提示“与现有应用签名冲突／无法安装”（预期行为，不是 bug），卸载旧版后可装；
- App 内更新：新包名付费版的更新检查仍能跟到 `-paid-` 档（`pickAsset` 核对）。

---

## 实施清单（给 1.7.6 的实现队，不写代码，只列步骤）

1. 等 1.7.5 收尾棒最终汇报确认落地（检查点第 2 步），再 fast-forward 本地到最新 main。
2. 按 §3 重写 `PaywallDialog.kt`：三张 Card 分组＋顶栏 Divider＋底部 Surface 按钮栏（`navigationBarsPadding()`＋三按钮 `weight(1f)`＋试用 `FilledTonalButton`）；门禁判定、订单逻辑、试用逻辑一行不动。
3. 文案按 §6：新增 3 个 key，三份文件齐全，逐个核对 key 一一对应。
4. 等主代理发来新包名后，再按 §7 改 `meta` flavor 的 `applicationId`（一行）；改完立即按 §7 验收清单核包。
5. 自查＋发版按检查点第 4、5、6 步走（重读改动区域、括号平衡、对照本卡逐项核对；versionName 1.7.6、release-notes 放 `release-notes/` 文件夹、dispatch build-release 输入名是 `release-tag`）。

## 不做

- 不动门禁判定（只拦 `MainScreen.kt` 全屏图入口；内嵌小图与进阶统计页不动）。
- 不动订单码客户端与降级开关（`PAYWALL_ORDER_CHANNEL_READY = false` 保持，v30 落地才翻）。
- 不动试用逻辑（365 天、到期可续、第二框文案一个字不改）。
- 不改免费版包名、不改 `defaultConfig` 的 applicationId、不动桌面三端与 TV 版。
- 不做登录／账号／云端同步；不做“反破解”。
