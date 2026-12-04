# TuxunDL 主界面免费用户条设计卡 — Android 1.7.6

- 状态：设计卡，未开工（只写设计卡，不写产品代码，不发版）
- 日期：2026-12-04
- 适用版本：**Android 1.7.6**（主界面免费用户条＋月度流量累计器）
- 用户要求（2026-12-04 23:53–23:54，真机验 1.7.5 付费版时亲口提的，原话拼起来）：
  1. “没有付款的地方”——主界面上没有一个随时能看到付款／续费入口的地方；
  2. “免费用户会在主界面最上面显示试用倒计时”；
  3. “以及还可以搬运多少流量”——还剩多少流量要随时看得到；
  4. “最好就是最上面贴上一个免费用户，右侧一个圆圈中间一个问号，点开之后弹出一个悬浮窗菜单，里面详细写了还可以使用多少流量、什么时候开通的（试用）、以及续费通道等一系列关于这些的东西”。
- 前置依赖：**1.7.5 已发布**（发布页 v1.7.5，free/paid 各 2 个 ABI，共 4 个 APK＋2 个 metadata，2026-12-04 晚已在发布页确认）；但代码仍等 1.7.5 收尾棒最终汇报确认后再动手（检查点第 2 步；同一代码库一版一版串行，不许撞车）。
- 总卡依据：`docs/design/tcpay-free-paid.md`（免费每月 800GiB、买断 120 TCPay 币、试用 365 天；“本月已用没有现成的数”、定案是单独存一份月度累计——1.7.5 没做，见 §4）。
- 现状依据（本地 HEAD，1.7.5 落地后 main，全部核实过）：
  - 主界面：`app/src/main/java/com/tuxundl/android/ui/MainScreen.kt:352` `MainScreen()`，`Scaffold`＋`TopAppBar`＋内容 `Column(verticalScroll)`，第一项是 `UpdateCard`（`:412`），其后是 `PowerCircle`、`ModeSelector`、`SchedulePanel`、`HomeCards`。
  - 流量存储：`app/src/main/java/com/tuxundl/android/util/DailyTraffic.kt`（`traffic-daily.json`，按天只留 14 天＋终身累计）；`app/src/main/java/com/tuxundl/android/util/TrafficSampler.kt`（采样在隧道自己的 `:background` 进程里跑，`onDeltas()` 是唯一写盘入口，`:522-530` 写 daily；UI 进程只读）。
  - 试用状态：`design/.../store/UiStore.kt`（`trialUntilMillis`，键 `"trial_until_millis"`，0 = 从未领过）；`app/.../util/PaywallOrders.kt`（`paywallTrialDaysLeft()` 已有，复用）。
  - **月度累计不存在**：全仓 grep `traffic-monthly / trafficMonthly / monthly` 零命中（2026-12-04 实查）。总卡实施清单第一期第 1 条“月度累计存储（`traffic-monthly.json`）”1.7.5 没做，本版必须补（见 §4），否则“还剩多少流量”算不出来。

---

## 1. 显示条件（谁看得到这条）

- **只在付费版 flavor 里显示**（`BuildConfig.PAYWALL_ENABLED == true`，即 `meta` flavor）。免费版 flavor（`free`）没有付费墙、没有试用、没有付款通道，这条不存在——免费版就是纯净免费版，不贴任何“免费用户”标签。
- 付费版里：**未买断的用户都显示**（`paidUnlocked == false`），不管试用领没领、到期没到期。已买断（`paidUnlocked == true`）的用户不显示——他已经不是免费用户了。
- 试用状态只决定条上和菜单里显示什么数字，不决定条出不出现（见 §2、§3）。

---

## 2. 条本身：主界面最上面（布局＋交互）

### 位置

- 主界面内容 `Column` 的**第一项**，在 `UpdateCard` 之上（`MainScreen.kt:412` 之前插入）。打开 App 滑到顶第一眼就是它；内容区是 `verticalScroll`，条跟着内容一起滚——用户每次打开 App 落在顶部时都能看到，符合“最上面贴上一个”。
- 不做成 `TopAppBar` 的一部分（顶栏是应用名＋吉祥物，不动），也不做成悬浮常驻条（会遮内容、抢空间）。

### 样子（M3 官方组件，不手画）

- 一整条 `Card`（`colors = CardDefaults.cardColors(containerColor = colorScheme.secondaryContainer)`，圆角 16dp，高度 48dp，左右 padding 16dp），不是裸文字：
  - **左边**：`Text("免费用户")`（`titleSmall`，`onSecondaryContainer` 色）；
  - **中间**（试用期内才有）：一行小字“试用还剩 X 天”（`bodySmall`，`onSecondaryContainer` 色，X = `paywallTrialDaysLeft()`）；没领过试用 → 显示“未领试用”；试用已过期 → 显示“试用已到期，可再领”。——用户说的“主界面最上面显示试用倒计时”就是这一行，不用点开菜单就能看到。
  - **右边**：一个圆圈中间一个问号——36dp 圆形，1.5dp `outline` 色描边，中间一个“?”（`titleMedium`，`onSecondaryContainer` 色），整圆可点。**按用户原话做的字面样式**：圆圈＋问号，不用通用帮助图标代替。
- 整条可点（点条的任意位置都打开菜单，不只问号能点——问号是视觉锚点，整条是热区）；按压用 M3 `Card(onClick)` 自带涟漪，不手画按压效果。

### 动画

- 条的出现用 `homeEntrance` 同款入场（主界面已有 `homeEntrance(index, entranceTick)` 错峰，条排第 0 位，`UpdateCard` 顺延一位），不另起一套。
- “减少动画”模式下只淡入淡出（复用现有动画风格设置）。

---

## 3. 点开的悬浮窗菜单（ModalBottomSheet，详细写四件事）

- 形态：M3 官方 `ModalBottomSheet`（付费墙总卡“锁住的功能入口”用的就是它，本 App 已有现成 pattern；用户说的“悬浮窗菜单”就是这个——从底部浮起的菜单页，不是全屏页）。标题“免费用户”（`titleLarge`），右上角关闭按钮；内容单列滚动；底部一条页脚小字。
- 菜单里四组内容，每组一个小标题＋若干行（每行：图标＋左 label＋右 value，不展开、不解释）：

| 组 | 行（label → value） | 数据来源 |
|---|---|---|
| **本月流量** | 本月已用 → “已用 X GiB / 800 GiB”（进度条，见下）；还剩 → “还剩 Y GiB”（Y = 800GiB − 本月已用，超了显示“已超 Z GiB”红字）；重置 → “下月 1 日恢复” | §4 月度累计器（本月已用上下行合计，GiB 1024 进制，与总卡口径一致：只计经 mihomo 核心的流量） |
| **试用** | 开通时间 → 试用开通日期（`trialUntilMillis − 365 天`，年月日）；到期时间 → 试用截止日期（`trialUntilMillis`，年月日）；还剩 → “还剩 N 天”（N = `paywallTrialDaysLeft()`）；没领过试用 → 显示“还没领试用”＋一个 `FilledTonalButton`“领 365 天试用”，点它直接领（与付费墙「试用」同一行代码：`trialUntilMillis = 现在 + 365 天`，领完菜单内数字当场刷新＋出第二框公益文案）；已过期 → 显示“试用已到期”＋同一个领试用按钮（到期可续领） | `UiStore.trialUntilMillis`＋`PaywallOrders.kt` 现成函数 |
| **续费／付款通道** | 买断价 → “120 TCPay 币，一次买断，永久全功能”；两个按钮：① `FilledTonalButton`“去付款”（打开 1.7.5 的付费墙全屏菜单 `PaywallDialog`，二维码＋订单码都在那里）；② `OutlinedButton`“去 TuxunChat”（浏览器打开 `https://github.com/liyuzhou79-star/TuxunChat/releases`）；通道未通时两个按钮下面多一行红字 `paywall_channel_not_ready`“支付通道还没通，先领试用”（与付费墙降级态同一句话） | 付费墙现成入口，不新写付款逻辑 |
| **页脚小字** | “自愿付费，不强制；TCPay 是站内虚拟币，不能充值、不能提现、不能换现金「娱乐」” | 总卡文案口径，一个字不改 |

- 进度条三态（与总卡“首页本月免费流量卡”同一套）：正常（primary）、≥80%（warning 色＋“快用完了”）、超额（error 色＋“本月免费额度已用完，下月 1 日恢复”）。进度条变化用 `animateFloatAsState`（数据变才动，不常驻循环）。
- 菜单里不放的东西：不放免费档／付费档功能清单（那是“流量与付费”页的）；不显示余额（TuxunDL 无账号，查不到余额）；不谈老用户过渡期（那是升级用户的说明页，不是这个菜单的）。

---

## 4. 月度累计器（新文件 `traffic-monthly.json`，本版必须补）

### 为什么必须新做

- “还剩多少流量” = 800GiB − 本月已用。本月已用没有现成的数：`traffic-daily.json` 按天只留 14 天，月初 1 号到 14 号之前的数据会被清掉，跨 14 天的月份算不全；终身累计（lifetime）不清零，不能反推本月。
- 总卡定案就是单独存一份月度累计，1.7.5 没做，本版做。

### 文件格式（照抄 `DailyTraffic.kt` 的写法，不另起一套）

- 位置：应用私有目录，与 `traffic-daily.json` 同级：`filesDir/traffic-monthly.json`。
- 内容：`{"month": "2026-12", "up": 123, "down": 456, "prevMonth": {"month": "2026-11", "up": 1, "down": 2}}`。只存本月＋上月（上月留作对账，不留更久）。
- 写盘：照抄 `DailyTrafficStore.save()` 的原子写法（tmp 文件＋rename，读端永远看不到写一半的文件）。

### 谁写、什么时候写（定案）

- **写的人只有一个：`TrafficSampler`**（隧道自己的 `:background` 进程）。`onDeltas()` 里 `dailyStore.add()` 的同一处，顺手调月度 store 的 `add(up, down)`——同一批 delta、同一口径（经 mihomo 核心的流量，上下行合计）、同一把锁（`synchronized(monthlyStore)`，与 daily 同款写法）。
- **写盘节流与 daily 一致**：采样循环每 60 秒写一次＋隧道停止时写一次（`TrafficSampler` 现有节流点，不另起定时器）。
- **UI 进程只读不写**（与 daily 同款分工）：主界面读月度文件算“还剩多少”，不参与写盘；双进程同时写一个文件会打架，UI 进程绝不写。
- **月份翻转**：每次 `add` 前先比对当前年月（设备本地时区，`yyyy-MM`）：变了 → 把本月数挪进 `prevMonth`，本月清零再记。月初 1 日 00:00 之后第一次采样即翻转（总卡“每月 1 日清零”口径）。
- **首次种子（迁移）**：1.7.6 首次运行时月度文件不存在 → 从 `traffic-daily.json` 里把属于本月的天数加起来当初始值，再接着累。**老实话：daily 只留 14 天，本月 1 号到 14 天前的数据找不回来，种子是下限不是全量**——菜单里不撒谎，种子缺失的天数不补估；下个月起月度文件自己就是全量了。

### 读端（主界面怎么拿数）

- `TrafficSampler` 对外加一个读函数（与 `dailyStore` 的读路径同款：`synchronized` 读＋`load()` 刷新），主界面 `MainScreen` 打开时读一次、每次 `entranceTick`（切回 App）刷新一次。数字只在 App 打开时更新（与总卡提醒机制同一口径：App 被杀时不评估）。
- 格式化：GiB（1024 进制），一位小数（例：“已用 12.3 GiB / 800 GiB，还剩 787.7 GiB”）；超额时“已超 X GiB”。

---

## 5. 文案三语（新增 key，`freebar_` 前缀，三份齐全）

`app/src/main/res/values/strings.xml`（默认英文）、`values-zh/strings.xml`（简体）、`values-zh-rTW/strings.xml`（繁體）；**三份文件里的 key 必须一一对应，缺一个都不行。** `paywall_channel_not_ready` 等已有 key 直接复用，不重复建。

| key | 简体中文（values-zh） | English（values） | 繁體中文（values-zh-rTW） |
|---|---|---|---|
| `freebar_free_user` | 免费用户 | Free user | 免費使用者 |
| `freebar_trial_days_left` | 试用还剩 %1$d 天 | %1$d days of trial left | 試用還剩 %1$d 天 |
| `freebar_trial_not_claimed` | 未领试用 | Trial not claimed | 未領試用 |
| `freebar_trial_expired` | 试用已到期，可再领 | Trial expired — claim again | 試用已到期，可再領 |
| `freebar_monthly_title` | 本月流量 | This month's traffic | 本月流量 |
| `freebar_monthly_used` | 已用 %1$s / 800 GiB | Used %1$s of 800 GiB | 已用 %1$s / 800 GiB |
| `freebar_monthly_left` | 还剩 %1$s | %1$s left | 還剩 %1$s |
| `freebar_monthly_over` | 已超 %1$s | %1$s over | 已超 %1$s |
| `freebar_monthly_reset` | 下月 1 日恢复 | Resets on the 1st of next month | 下月 1 日恢復 |
| `freebar_trial_title` | 试用 | Trial | 試用 |
| `freebar_trial_started` | 开通时间：%1$s | Started: %1$s | 開通時間：%1$s |
| `freebar_trial_ends` | 到期时间：%1$s | Ends: %1$s | 到期時間：%1$s |
| `freebar_trial_claim` | 领 365 天试用 | Claim 365-day trial | 領 365 天試用 |
| `freebar_renew_title` | 续费／付款 | Renew / pay | 續費／付款 |
| `freebar_buyout` | 120 TCPay 币，一次买断，永久全功能 | 120 TCPay coins, once, all features forever | 120 TCPay 幣，一次買斷，永久全功能 |
| `freebar_go_pay` | 去付款 | Pay now | 去付款 |
| `freebar_go_tuxunchat` | 去 TuxunChat | Open TuxunChat | 去 TuxunChat |
| `freebar_footnote` | 自愿付费，不强制；TCPay 是站内虚拟币，不能充值、不能提现、不能换现金「娱乐」 | Voluntary, never forced. TCPay coins are in-app virtual coins — no top-up, no withdrawal, no cash value. For fun. | 自願付費，不強制；TCPay 是站內虛擬幣，不能充值、不能提現、不能換現金「娛樂」 |

---

## 6. 滚动与验收（硬要求）

- 条本身在主界面内容流里，随内容一起滚；菜单是 `ModalBottomSheet`，内容单列滚动，底部页脚小字固定在菜单底部、不随内容滚。
- 验收（真机必验）：
  1. 付费版未买断：打开 App，条在最上面（`UpdateCard` 之上），左边“免费用户”、右边圆圈问号；
  2. 试用期内条上显示“试用还剩 X 天”，点条／点问号弹出菜单，四组内容齐全，数字与实际一致（本月已用与流量图／daily 数据对得上）；
  3. 没领试用时菜单里有“领 365 天试用”按钮，点了当场领上、数字刷新、第二框公益文案弹出；
  4. 已买断：条消失；免费版：条不存在；
  5. 360×640 小屏＋最大字号：条不溢出、问号圆圈不变形、菜单每行都能滑到；
  6. 月初翻转：改系统日期到下月 1 日后打开 App，本月数清零、上月数进 `prevMonth`（只验逻辑，不要求真等到下月）。

---

## 实施清单（给 1.7.6 的实现队，不写代码，只列步骤）

1. 等 1.7.5 收尾棒最终汇报确认落地（检查点第 2 步），再 fast-forward 本地到最新 main。
2. 先做 §4 月度累计器：新文件 `MonthlyTraffic.kt`（照抄 `DailyTraffic.kt` 的 JSONObject＋原子写盘写法）＋ `TrafficSampler.onDeltas()` 同处喂数＋月份翻转＋首次种子（daily 求和）；UI 进程只读。
3. 再做 §2 的条：`MainScreen.kt` 内容 Column 第一项（`UpdateCard` 之上），显示条件 `PAYWALL_ENABLED && !paidUnlocked`，圆圈问号按 §2 字面样式，整条可点。
4. 再做 §3 的菜单：`ModalBottomSheet`＋四组内容＋“去付款”开 `PaywallDialog`＋“领试用”复用付费墙同一行代码。
5. 文案按 §5：新增 18 个 key，三份文件齐全，逐个核对 key 一一对应。
6. 自查＋发版按检查点第 4、5、6 步走（重读改动区域、括号平衡、对照本卡逐项核对；§6 验收逐项真机验；versionName 1.7.6、release-notes 放 `release-notes/` 文件夹、dispatch build-release 输入名是 `release-tag`）。

## 不做

- 不在免费版 flavor 里显示这条（免费版是纯净免费版，不贴标签、不推付款）。
- 已买断用户不显示这条（他已经不是免费用户了）。
- 不在菜单里放功能清单、不显示余额、不谈老用户过渡期。
- 月度累计不做云端同步（无账号，做不了）；清数据、卸载重装、换手机，额度从零重算（总卡已定，接受）。
- 不做登录／账号；不做“反破解”。
