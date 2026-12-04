# TuxunDL 新手引导优化设计卡 — Android 1.7.6

- 状态：设计卡，未开工（只写设计卡，不写产品代码，不发版）
- 日期：2026-12-04
- 适用版本：**Android 1.7.6**（引导重写小版）
- 用户拍板（2026-12-04 23:02，主聊天）：App 首次下载的引导也要有付费/试用那套说明，并把首次进入引导页面优化简洁一些。
- 前置依赖：**付费墙在 1.7.5，另一队在做，没落地前只写设计卡、不碰产品代码；1.7.6 的代码必须等 1.7.5 发布后再动手**（检查点第 2 步；同一代码库一版一版串行，不许撞车）。本卡里“了解一下”入口指向的“流量与付费”页就是 1.7.5 的付费墙。
- 总卡依据：`docs/design/tcpay-free-paid.md`（免费每月 800GiB、买断 120 TCPay 币、试用 365 天、订单码付款）。
- 盘点依据（本地 HEAD，`git fetch origin main` 后最新 main 为 `0f0381c`，引导代码在 1.7.5 里没动过，读本地的就行）：
  - `app/src/main/java/com/tuxundl/android/ui/OnboardingScreen.kt`（613 行，1.3.0 引入）
  - `app/src/main/java/com/tuxundl/android/MainActivity.kt`（引导入口，`onCreate` 约 1160–1210 行）
  - `design/src/main/java/com/tuxundl/android/design/store/UiStore.kt`（`disclaimerAccepted` 207 行、`onboardingCompleted` 218 行）
  - `common/src/main/java/com/tuxundl/android/common/store/Providers.kt`（落盘实现）
  - `app/src/main/res/values/strings.xml`（默认英文）、`values-zh/strings.xml`（简体）、`values-zh-rTW/strings.xml`（繁體）

---

## 1. 现有引导流程盘点（5 步，一步都不少）

`OnboardingScreen.kt` 里 `pageCount = 5`，顶部 5 个进度点（当前 24dp 药丸、其余 8dp 圆点，`animateDpAsState` + `tuxunSizeSpec`），底部导航栏：1–3 步有“返回”，最右是各步主按钮。

| 步 | 页面 | 让用户点什么 | 文案多长 |
|---|---|---|---|
| 0 | 选语言 | 8 个单选项（跟随系统＋7 种语言：en / 简体中文 / 繁體中文 / 日本語 / 한국어 / Русский / Tiếng Việt，与设置页同一份 `LANGUAGE_OPTIONS`）；选了立即写 `UiStore.appLanguage`，即时生效；再点 1 次“下一步” | 标题“Choose your language”（4 词）＋副标题“You can change this later in Settings.”（7 词）；中文标题 4 字＋副标题 13 字。不长 |
| 1 | 免责声明 | **必须把声明全文滚动到底**，`Agree and continue` 按钮才解锁（`derivedStateOf { !scrollState.canScrollForward }`）；没滚到底时下方有小字“Scroll to the end to continue.”；点 1 次“同意并继续” | 正文 `disclaimer_body` **英文 115 词 / 681 字符，中文 4 大段约 200 字**，是全流程最长的一页；小屏上要滚好几屏。这是引导里最拖时间的一步 |
| 2 | 添加订阅 | 粘贴订阅链接输入框＋名称（可选）输入框＋“添加订阅”按钮（异步：Adding 转圈 / Added 自动跳页 / Failed 红字提示，不清空输入框）；下面还有扫码 / 相册 / 文件三种导入（`ImportActionsRow`，1.4.0）；底部是 **TextButton“暂时跳过”**（`OnboardingScreen.kt:195-197`），**只翻页 `page = 3`，不写任何完成标志** | 副标题“Paste your subscription link now, or skip and add one later from the profiles page.”（16 词）；中文 24 字。输入框＋3 种导入＋状态文案，元素最多的一页 |
| 3 | 编辑主题 | 4 个预设主题单选（默认 / 蓝 / 樱 / 单色），选了立即全 App 换肤；下面还有一整块震动调校（开关＋4 档预设＋自定义幅度滑杆，1.4.0，与设置页同一块 `HapticsTuning`）；再点 1 次“下一步” | 标题“Make it yours”＋副标题“Pick a theme colour and tune vibration feedback. Everything applies right away.”（11 词）；中文副标题 22 字。主题是“好看”，不是“能用” |
| 4 | 完成页 | 96dp 大对勾圆＋“You are all set”＋“Welcome to TuxunDL. Tap the big button on the home screen to connect.”＋“开始使用”按钮 → `onFinish` | 标题 4 词＋正文 13 词；中文标题 4 字＋正文 20 字。**整页只有一个信息：完了，可以进了**——纯占一页 |

**进主界面的路（现有）：只有 1 条。** 走完 5 步点“开始使用” → `MainActivity.onFinish`：`uiStore.onboardingCompleted = true`、`uiStore.disclaimerAccepted = true`，再改 `uiState`；语言变了就 `recreate()`，否则直接进主界面。

**入口分流（`MainActivity.kt` `onCreate`）：**

- 老用户兜底：`disclaimerAccepted == true && onboardingCompleted == false` → 直接补写 `onboardingCompleted = true`，不走引导。
- 路由 `when`：`disclaimerAccepted` → 主界面；`!onboardingCompleted` → 引导页；其余 → 老版单页 `DisclaimerScreen`（同意写标志，不同意 `finish()` 退出）。老版单页分支本次不动。
- 各步选择都是“选了立即写盘”：语言、主题、震动——只有最后两个布尔标志是走到头才写。

**盘点结论：5 步里真正为“1 分钟用上代理”必需的只有 2 步（语言、声明）；订阅步可跳过但藏在一个小字按钮里；主题步和完成页纯属装饰和凑数；声明全文 115 词是最大时间黑洞。**

---

## 2. 简化方案：5 步 → 4 步，最少点 4 次进主界面

### 砍掉 / 合并

| 原步 | 新版处理 | 理由 |
|---|---|---|
| 0 选语言 | **保留**，新 Step 1 | 必须第一步：后面所有文案的语言都靠它；默认“跟随系统”，不选也能点下一步 |
| 1 免责声明 | **保留**，新 Step 2，文案压缩 | 法律门，不能砍、不能跳过；但正文从 4 段压到 2 段，四个要点一个不少（不提供服务、节点自备自担、遵守当地法律、后果自担），目标中文 ≤120 字、英文 ≤70 词；压完后小屏上一屏基本放下，**“滚动到底才解锁”门槛保留**（“已读”要有动作证明），但正常手机不用滚或只滚半屏 |
| 2 添加订阅 | **保留**，新 Step 3，瘦身 | 加代理是引导的核心目的，保留；但三种导入入口（扫码 / 相册 / 文件）从引导页撤掉——只留粘贴链接＋名称＋添加按钮，导入方式回订阅页再用（主界面里本来就有）；失败文案不变（不清空输入框）；**“暂时跳过”从小字 TextButton 升级为与主按钮并排的次按钮**，一眼能看到 |
| 3 编辑主题 | **砍掉，移回设置页** | 主题是“好看”，不是“能用”；首次用默认主题完全不影响连代理；想换的去设置页换，入口本来就有。砍掉一整步 |
| 4 完成页 | **砍掉，并进付费说明页** | “一切就绪”四个字不值得单独一页；“开始使用”按钮直接放到新 Step 4（付费说明页）底部 |
| — | **新增付费说明页**，新 Step 4（规格见 §3） | 用户亲定：首次下载的引导也要有付费/试用说明 |

**新版 4 步：** 1 选语言 → 2 免责声明 → 3 添加订阅（可跳过）→ 4 付费说明（“了解一下”入口＋“开始使用”）。

### 文案改短标准（新版全页通用）

- 标题 ≤6 字中文 / ≤4 词英文；副标题 ≤20 字中文 / ≤12 词英文；按钮 ≤4 字中文 / ≤3 词英文。
- 每页只讲一件事：标题一句、副标题一句、操作区、多余的解释全部删掉（“之后也可以在设置里随时更改”这种话只留一次，不必每页都写）。
- 订阅步副标题从 16 词 / 24 字压到一句话：“有订阅链接就贴上，没有就跳过。”

### 最少点几次进主界面

- 最快路径（默认语言＋跳过订阅）：语言页点“下一步”（1）→ 声明页滚到底点“同意并继续”（2）→ 订阅页点“暂时跳过”（3）→ 付费页点“开始使用”（4）。**共 4 次点击。**
- 目标：**首次下载 1 分钟内能用上代理**——4 次点击、每页一句话、声明一屏放下，正常速度 30 秒左右走完；验收时真机计时，超过 1 分钟算不达标，回炉再砍。
- 顶栏再加一个全局“跳过”文字入口（语言页、订阅页、付费页可点，声明页没有——声明是法律门，不可跳过；见 §4）：从语言页连点跳过也能 2 次进主界面，但默认主路径仍是上面的 4 点。

---

## 3. 付费说明页规格（新 Step 4，只做说明＋入口，不搬整页付费墙）

### 这页上放什么

从上到下，单列滚动：

1. **标题＋一句话**：标题“免费就能用”（`onboarding_paid_title`）；副标题“每月 800GiB 免费流量，正常用足够了。”（`onboarding_paid_subtitle`）
2. **三行清单**（每行一个图标＋一行字，不展开、不解释）：
   - “免费：每月 800GiB 流量，下月 1 日恢复”（`onboarding_paid_free`）
   - “买断：120 TCPay 币，一次买断，永久全功能”（`onboarding_paid_buyout`）
   - “试用：新用户 365 天免费体验全部功能”（`onboarding_paid_trial`）
3. **“了解一下”次按钮**（`onboarding_paid_learn_more`）：点进去看完整付费墙——也就是 1.7.5 的“流量与付费”页（分档清单、兑换码输入框、购买流程全在那里）。**从付费墙返回后仍停在本页**，回来继续点“开始使用”；付费墙 1.7.5 未落地前本卡不写代码，入口目标页以 1.7.5 落地为准。
4. **主按钮“开始使用”**（`onboarding_start`，复用现有 key）：进主界面，走 §4 的同步写标志。
5. **页脚小字一行**：“自愿付费，不强制；TCPay 是站内虚拟币，不能充值、不能提现、不能换现金「娱乐」”（`onboarding_paid_footnote`）。口径与总卡一致：说“支持一下，开全部功能”，不说“购买高级版 / 解锁 Pro / 付费用户”。

### 这页上不放什么（一个都不许放）

- **二维码、32 位订单码、兑换码输入框、兑换按钮**——那是 1.7.5 付费墙里的东西，引导页只放一句话说明＋“了解一下”入口。注：总卡定案的码是 `TC-DL-` ＋ 20 位兑换码；任务原文说的“32 位订单码”是 1.7.5 付费墙里的叫法，两边叫法不同不影响本卡——**引导页一律不放任何码**。
- 不放免费档 / 付费档功能清单（14 项 vs 13 项那张表是付费墙的）。
- 不显示余额、不谈退款 / 过期细则、不谈老用户过渡期（那是升级用户的说明页，不是首次下载引导的）。
- 不写“不付就不能用”类文案；不做全屏拦截；不自动跳转付费墙。

---

## 4. 跳过行为定案：每条到主界面的路都必须把完成标志写死

### 现状 bug

- 订阅步的“暂时跳过”（`OnboardingScreen.kt:195-197`）**只翻页 `page = 3`，不写任何标志**；用户跳过订阅后、走到“开始使用”之前划掉进程，下次启动重进引导。
- 更一般地说：现有代码里只有 `onFinish` 一条路写标志，**任何没走到 `onFinish` 的退出都不写标志**。

### 新版定案

到主界面的路一共 3 条，**全部走同一个 `finishOnboarding()`，不许各写各的**：

| 路 | 触发 | 写什么 |
|---|---|---|
| ① 走完 | 付费说明页点“开始使用” | `onboarding_completed = true` ＋ `disclaimer_accepted = true`，同步 commit（见 §5），成功后再进主界面 |
| ② 跳过 | 语言页 / 订阅页 / 付费页顶栏“跳过”文字入口，或订阅页“暂时跳过”次按钮 | 与 ① **完全一样**：两个标志同步 commit，成功后再进主界面。跳过订阅 ≠ 跳过声明：声明页是必经门，没有“跳过声明”这条路，所以跳过的人一定已经在声明页点了“同意并继续”，`disclaimer_accepted = true` 是事实，不是假写 |
| ③ 订阅成功后自动走完 | 订阅步添加成功 → 自动进下一页 → 最终仍点“开始使用” | 与 ① 相同，最终在“开始使用”处统一写标志；中途不写 |

- **声明页没有跳过入口**：没点“同意并继续”就进不了主界面；用户在声明页退出 App（返回键 / 划掉进程），下次启动重进引导，这是对的，不是 bug。
- `MainActivity.onCreate` 开头的老用户补写（`disclaimerAccepted && !onboardingCompleted` → 补 `onboardingCompleted = true`）**保留不动**，那是升级用户的兜底，不是新路。
- 老版单页 `DisclaimerScreen` 分支（`else` 分支）本次不动。

---

## 5. 之前那个引导 bug 的修法（写进卡里，1.7.6 重写时顺带修掉）

### 根因（已核实，不是猜的）

- `UiStore.disclaimerAccepted` / `onboardingCompleted` 是 `store.boolean(...)` 委托（`UiStore.kt:207-221`），底层 `SharedPreferenceProvider.setBoolean` 走 `androidx.core.content.edit { putBoolean(...) }`（`Providers.kt`），**`androidx.core.content.edit` 默认是 `apply()`——异步写盘**。
- `MainActivity.onFinish` 里两次赋值就是**两次独立的 `apply()`**；用户点“开始使用”后立刻划掉进程（魅族手势划掉），或语言变了触发的 `recreate()` 抢在落盘前读盘，两个标志就丢了。**数据都在（订阅、主题、语言都落盘了），只丢两个布尔标志**，所以下次启动又进引导。
- 汇报口径（检查点原话）：用户一开始说只查不用开工；这次他让优化引导页，修法顺带做到这次重写里，**交付汇报时跟他明说一声**。

### 修法（定案）

1. 新增 `UiStore.finishOnboarding()`（或等价的一处集中函数）：**一次 `edit(commit = true) { putBoolean("onboarding_completed", true); putBoolean("disclaimer_accepted", true) }`，两个标志同一事务同步 `commit()` 落盘**，`commit()` 返回 `true` 才算写好。
2. 调用顺序：点“开始使用”/“跳过” → 按钮转 loading → `Dispatchers.IO` 上调 `finishOnboarding()`（`commit()` 是磁盘 IO，不放主线程）→ 回主线程：`commit()` 返回 `true` 才改 `uiState` / `recreate()` 进主界面；返回 `false` 则**重试一次**，仍失败就**留在引导页**，出 Snackbar“没保存上，再点一次”，**绝不带着没落盘的标志进主界面**。
3. 旧的两次 `uiStore.xxx = true` 赋值（`MainActivity.onFinish` 里）全部删掉，改调 `finishOnboarding()`；老用户补写那处（`onCreate` 开头）是升级兜底，仍走单次赋值即可（那处不抢时间，不划进程就不会丢，改不改都行，改了更稳——实现时顺手改成同步写也行，不强制）。
4. 验收（回归之前那个 bug，真机必验）：点“开始使用”后**立刻**划掉进程重进 → 直接主界面；点“跳过”后立刻划掉重进 → 直接主界面；飞行模式下同样操作 → 直接主界面（标志是本地写盘，与网络无关）。

---

## 6. 动画与交互（官方 M3 动效体系，不自造）

- **复用现有 `TuxunAnim.kt`，不另起一套**：页间切换沿用 `AnimatedContent` ＋ `slideInHorizontally / slideOutHorizontally`（`tuxunSnapSpec`）＋ `fadeIn / fadeOut`（`tuxunFadeSpec`），前进从右进、后退从左进；进度点沿用 `animateDpAsState`（`tuxunSizeSpec`）8dp ↔ 24dp 药丸；每步元素沿用 `tuxunStagger` 错峰入场。
- **按钮按压**：直接用官方 M3 `Button` / `TextButton` 自带涟漪＋按压态，不手画按压效果；主按钮按压 0.97 缩放**不做**（那是 TuxunChat 待定的事，本 App 没这口径，不引进来）。
- **动画风格三档**（`design/model/AnimationStyle.kt`：Spring / Soft / Reduced，复用设置里的动画风格设置）：Spring 完整弹簧、Soft 减弱加快、**Reduced 下页间切换只淡入淡出、不滑动**，进度点直接切换不伸缩。
- **加载 / 成功 / 失败**（订阅步沿用现有三态，不改语义只改文案长度）：添加中按钮 disabled ＋ `CircularProgressIndicator` 18dp；成功对勾缩放出现（M3 Emphasized 曲线，单次 300–400ms）后自动进下一页；失败红字提示，按钮恢复可点，**不清空输入框**。
- **“了解一下”进付费墙**：用 M3 官方导航转场（进从右、回从左，与页间切换同一套曲线）；从付费墙返回引导页不重置页码，仍停在 Step 4。
- **不许出现常驻无限动画**（流量图 1.7.4 修掉的每帧空转循环就是反面例子）。
- **滚动（硬要求，每页必验）**：每页内容区都是 `verticalScroll`（现有语言 / 订阅 / 主题步已有，声明步是卡片内滚，新付费说明页整页 `verticalScroll`）；**底部导航栏固定在底部、不随内容滚**；小屏横屏（高度 < 480dp）时标题字号不变、内容照常滚，**底部按钮绝不被顶出可视区**。验收：360×640 小屏竖屏＋横屏逐页滑到底，确认每页底部按钮都点得到。

---

## 7. 文案三语（新增 key，三份齐全，别漏翻译 key）

新增 key 全部以 `onboarding_paid_` 开头（付费说明页）＋压缩后的声明正文改现有 `disclaimer_body` 三份。`values/strings.xml` 是默认英文，`values-zh/` 是简体中文，`values-zh-rTW/` 是繁體中文；**三份文件里的 key 必须一一对应，缺一个都不行**。

| key | 简体中文（values-zh） | English（values） | 繁體中文（values-zh-rTW） |
|---|---|---|---|
| `onboarding_paid_title` | 免费就能用 | Free is enough to start | 免費就能用 |
| `onboarding_paid_subtitle` | 每月 800GiB 免费流量，正常用足够了。 | 800GiB free every month — plenty for everyday use. | 每月 800GiB 免費流量，正常用足夠了。 |
| `onboarding_paid_free` | 免费：每月 800GiB 流量，下月 1 日恢复 | Free: 800GiB every month, resets on the 1st | 免費：每月 800GiB 流量，下月 1 日恢復 |
| `onboarding_paid_buyout` | 买断：120 TCPay 币，一次买断，永久全功能 | Buyout: 120 TCPay coins, once, all features forever | 買斷：120 TCPay 幣，一次買斷，永久全功能 |
| `onboarding_paid_trial` | 试用：新用户 365 天免费体验全部功能 | Trial: new users get all features free for 365 days | 試用：新用戶 365 天免費體驗全部功能 |
| `onboarding_paid_learn_more` | 了解一下 | Learn more | 了解一下 |
| `onboarding_paid_footnote` | 自愿付费，不强制；TCPay 是站内虚拟币，不能充值、不能提现、不能换现金「娱乐」 | Voluntary, never forced. TCPay coins are in-app virtual coins — no top-up, no withdrawal, no cash value. For fun. | 自願付費，不強制；TCPay 是站內虛擬幣，不能充值、不能提現、不能換現金「娛樂」 |
| `onboarding_skip_top`（顶栏跳过） | 跳过 | Skip | 跳過 |
| `disclaimer_body`（压缩版，改现有 key 三份同改） | TuxunDL 是开源免费工具，仅供学习与技术交流。本软件不提供任何代理或网络服务，也不卖节点或订阅；节点与订阅均由你自己提供，来源与用法由你自己负责。请遵守所在地法律法规，不得用于违法用途；使用后果由你自己承担，开发者不负责。点「同意并继续」即代表你已阅读、理解并接受以上内容。 | TuxunDL is a free, open-source tool for learning and technical exchange only. This app provides no proxy service and sells no nodes or subscriptions — your nodes and subscriptions are your own, and you are responsible for where they come from and how you use them. Follow the laws where you live and never use this app for anything unlawful. You bear all consequences of using it; the developers accept no responsibility. By tapping “Agree & Continue” you confirm you have read, understood and accepted the above. | TuxunDL 是開源免費工具，僅供學習與技術交流。本軟體不提供任何代理或網絡服務，也不賣節點或訂閱；節點與訂閱均由你自己提供，來源與用法由你自己負責。請遵守所在地法律法規，不得用於違法用途；使用後果由你自己承擔，開發者不負責。點「同意並繼續」即代表你已閱讀、理解並接受以上內容。 |

另：订阅步副标题 `onboarding_sub_subtitle` 三份同改，压到一句话——简体“有订阅链接就贴上，没有就跳过。”／英文“Paste your subscription link, or skip — you can add one later.”／繁體“有訂閱連結就貼上，沒有就跳過。”；订阅步三种导入入口撤掉后，`onboarding_import_or` key 引导页不再使用（key 保留在 strings 里不删，订阅页可能还在用，实现时核对引用再定删不删）。

---

## 实施清单（给 1.7.6 的实现队，不写代码，只列步骤）

1. 等 1.7.5 发布（检查点第 2 步：先查 GitHub Release 页确认 v1.7.5 已发布，再 fast-forward 本地到最新 main）。
2. 按 §2 砍主题步、砍完成页、订阅步撤三种导入、副标题压短、声明正文压缩；新增 Step 4 付费说明页（§3）。
3. 三条到主界面的路统一走 `finishOnboarding()`（§4＋§5）：一次 `edit(commit = true)` 同步写两个标志，成功才进主界面，失败重试一次、仍失败留引导页给提示。
4. 动画按 §6：复用 `TuxunAnim.kt`＋`AnimationStyle` 三档，Reduced 只淡入淡出；滚动按 §6 末段逐页验（360×640 竖屏＋横屏，按钮点得到）。
5. 文案按 §7：新增 key 三份文件齐全，逐个核对 key 一一对应。
6. 自查＋发版按检查点第 4、5、6 步走（重读改动区域、括号平衡、对照本卡逐项核对；跳过后划掉重进回归 bug；versionName 1.7.6、release-notes 放 `release-notes/` 文件夹、dispatch build-release 输入名是 `release-tag`）。

## 不做

- 不搬整页付费墙进引导（引导页只有说明＋“了解一下”入口）。
- 不动老版单页 `DisclaimerScreen` 分支、不动老用户补写兜底的路由语义（只允许把补写改成同步写）。
- 不做登录 / 账号 / 云端同步；不做“反破解”；不改订阅添加的后端逻辑。
- 不碰 1.7.5 付费墙的代码（另一队在做）。
