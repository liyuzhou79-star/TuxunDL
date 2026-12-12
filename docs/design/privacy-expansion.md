# 隐私栏扩容设计卡（安卓）

- 日期：2026-12-12
- 状态：设计卡（未动生产代码；实现等 1.7.20 隐藏图标锁死修复发完，从 1.7.21 起分版做）
- 用户定案（2026-12-12 12:44）：10 项全部做——DNS 防泄漏、断网保护（Kill Switch）、
  订阅更新走代理、防截屏录屏、通知隐藏细节、应用锁超时、备份加密、
  一键清记录＋日志自动清理、剪贴板自动清除、不记流量历史。
  权重高的直接放设置页隐私栏（应用锁、指纹解锁、DNS 防泄漏、断网保护、隐藏图标），
  权重低的进「更多隐私」页；更多页里是全部东西（现有＋新增，同一份状态、开关不冲突）。
  要求：页面好看、不违和、M3E 官方组件、交互无 bug、设置之间无冲突、7 语言字符串齐。

## 现状核实（2026-12-12 读远端 main 代码）

设置页隐私组（`ui/SettingsScreen.kt`）现有 7 项：
隐藏图标、从最近任务隐藏、允许局域网、IPv6、流量嗅探、应用锁、指纹解锁
（指纹仅在应用锁开＋设备有强生物识别时出现）。其中允许局域网／IPv6／流量嗅探
与覆写设置同源（同一份 override store，隐私栏只是快捷开关，`privacyOverrideLoaded`
未加载完时禁用）。

相关系统现状，逐项冲突分析都以此为准：

- **应用锁超时已经有了**：`UiStore.appLockRelockMinutes`（默认 1 分钟，0＝立即），
  选择界面在 `ui/AppLockSetup.kt`（单选行），`AppLockManager` 按它重新上锁。
  本次不用新做功能，只需在更多页露出入口、写同一个键。
- **FLAG_SECURE 已与应用锁绑定**：应用锁配置好时，`AppLockManager` 给每个 Activity
  加 FLAG_SECURE（最近任务空白卡＋禁截屏），`refreshSecureFlags()` 在设置里
  开关应用锁时刷新所有存活 Activity。防截屏独立开关必须和这条合并判定，不能各管各的。
- **DNS 有两层**：①覆写设置页有完整 DNS 区（strategy／enhanced-mode／nameserver／
  fallback／fakeip-filter 等，写 override store）；②自定义 DNS（`service/util/CustomDns.kt`，
  `filesDir/custom-dns.json`，注入时把 nameserver／fallback 拼进配置 `dns:` 段，
  原条目注释保留、关掉精确恢复；flow 式 `dns: {...}` 段跳过注入并写状态边车文件，
  设置页据此显示「未生效」）。另有 `ServiceStore.dnsHijacking`（TUN DNS 劫持开关）。
- **通知内容**：`DynamicNotificationModule` 标题带当前订阅名、正文每秒刷实时速率、
  子文本带累计流量；`StaticNotificationModule` 是静态版。`ServiceStore.dynamicNotification`
  控制动态／静态。
- **订阅拉取直连**：`ProfileProcessor` → `Clash.fetchAndValid` → 核心 Go 侧
  `native/config/fetch.go` 的 `openUrl` 用 mihomo `clashHttp.HttpRequest` 直连拨号
  （核心 socket 经 `markSocket = vpn::protect` 绕过 TUN）。连着代理时拉订阅也走直连，
  订阅服务器域名对运营商可见。自动更新走 `ProfileWorker`。
- **备份**：单 JSON 文件（`util/Backup.kt`，`BACKUP_FORMAT_VERSION = 1`），
  含订阅链接、自定义规则、自定义 DNS、收藏、偏好、service 设置；
  Age 密钥永不导出。另有自动备份（`filesDir/backups/`，应用私有目录，明文）。
  导出／导入界面在 `ui/BackupScreen.kt`（系统文件选择器＋结果弹窗）。
- **流量记录文件**（`util/TrafficSampler.kt`，filesDir）：`traffic-live.json`（实时）、
  `traffic-history.json`（历史曲线）、`traffic-daily.json`（按日）、
  `traffic-monthly.json`（按月）、`traffic-delay.json`（延迟记录）。
- **日志**：`cacheDir/logs/`（LogcatWriter）＋ `filesDir/crash-logs/`（崩溃记录，留最近 3 份）。
  收藏连接快照在 `util/SavedConnections.kt`（用户主动收藏的数据）。
- **剪贴板复制点**：MetaFeatureSettingsScreen、LogcatScreen、AccessControlActivity
  等多处各自 `setPrimaryClip`，没有统一出口。
- **断开路径**：用户手动停走 `CloseModule`（`ACTION_CLASH_REQUEST_STOP`）；
  TunService 销毁时清状态发停止广播。`ServiceStore.allowBypass` 开时其他 App 可绕过 VPN。
  访问控制三模式（AcceptAll／AcceptSelected／DenySelected）在 TunService 建 TUN 时生效。

## 总体布局

### 设置页隐私栏（直显，权重高）

顺序：隐藏图标 → 应用锁 → 指纹解锁（条件出现，同现状）→ DNS 防泄漏 → 断网保护 →
IPv6 → 「更多隐私」入口行（EntryCard，右箭头，副标题一句话说明里面有什么）。
（用户 2026-12-12 12:49 亲定：常用／权重高／范围广的直显，次要的进更多；
并明确「IPv6 在外面」——IPv6 留在隐私栏直显，不进更多页。）

现有低权重三项（从最近任务隐藏、允许局域网、流量嗅探）
从设置页移走，只在更多页出现。移走不改存储键、不改行为，只是换个位置；
老用户找它们进更多页即可，入口行副标题要把这点说清，避免以为功能没了。
用户另准：可以开二级、三级甚至四级菜单，只要好看、交互好、不杂乱——
更多页内若某组太长，允许再拆子页（如清痕迹组单独一页），但每层都要
有明确标题与返回路径，不许迷宫。

### 「更多隐私」页（全部东西）

新 Activity＋Screen，照 `DnsSettingsScreen` 的路子：Scaffold＋SubTopBar（标题「更多隐私」，
返回箭头）＋单个 `verticalScroll` Column（整页一滚到底，长副标题换行不截断，
底部留安全边距）。分组用现有 `SettingsSectionTitle`（titleSmall＋primary 色），
行用现有 `SettingsSwitchCard`／`SettingsEntryCard`（TuxunCard＋左图标 primary 色＋
标题 titleMedium＋副标题 bodySmall onSurfaceVariant＋右 TuxunSwitch／箭头），
与设置页完全同一套组件，不新画样式。这两个组件目前是 SettingsScreen.kt 的 private 函数，
实现时抽到共享文件（如 `ui/SettingsCards.kt`），两页共用一份。

分组与行序（组内按使用频率排）：

1. **防泄漏**
   - DNS 防泄漏（开关）
   - 断网保护（开关）
   - 订阅更新走代理（开关）
   - 允许局域网（开关，与覆写同源，同现状）
   - IPv6（开关，与覆写同源，同现状）
   - 流量嗅探（开关，与覆写同源，同现状）
2. **防偷看**
   - 应用锁（入口行，右侧显示当前类型／未设置，同现状）
   - 指纹解锁（开关，条件出现，同现状）
   - 应用锁超时（入口行，右侧显示当前值；应用锁未开时禁用并说明）
   - 防截屏录屏（开关）
   - 通知隐藏细节（开关）
   - 隐藏图标（开关）
   - 从最近任务隐藏（开关）
3. **清痕迹**
   - 备份加密（开关＋说明，见逐项）
   - 一键清记录（入口行，点开确认弹窗）
   - 日志自动清理（入口行，右侧显示当前保留期，点开单选弹窗）
   - 剪贴板自动清除（开关）
   - 不记流量历史（开关）

图标：优先复用 design 模块已有 `ic_baseline_*`（dns／vpn_lock／key／fingerprint／
hide／stack／search／delete／schedule／content_copy／clear_all 等）；
缺的按同风格补矢量图：断网保护（shield 或 block）、订阅更新走代理（sync 或
cloud_download 复用）、防截屏（screenshot 类）、通知隐藏（notifications_off 类）、
不记流量历史（history 类）、备份加密（lock 类，可复用 key）、更多隐私入口（shield 类）。
新图标一律 Material Symbols 官方路径、24dp、与现有 ic_baseline 同命名。

动画与反馈（官方 M3E 动效，不自创）：
- 页面进出：沿用现有子页 Activity 转场（与覆写设置／自定义 DNS 页一致），不单独做。
- 开关：TuxunSwitch 官方 M3 开关动画；点整行也能切换（行点击转发开关），
  触感反馈沿用现有设置行口径。
- 条件行出现／消失（指纹解锁、应用锁超时禁用态）：AnimatedVisibility 纵向展开／
  收起（官方 expandVertically＋fade），不跳版。
- 弹窗：M3 AlertDialog（与现有设置弹窗一致）；密码输入框带显示／隐藏切换；
  确认类弹窗主按钮文案写清后果，不用含糊的「确定」。
- 操作结果：Snackbar 一句话（如「已清除日志与流量记录」），失败明说原因。
- 列表首帧：沿用设置页的入场方式，不加额外编排动画，避免和设置页违和。

状态同源原则（防冲突的总纲）：每个开关只有一个存储键、一处判定函数。
设置页直显行与更多页行读写的都是同一个键；从更多页返回设置页时，
设置页在 onResume 重读状态（沿用现有隐私组加载方式），两处永远一致。
不允许为「更多页」复制一份状态。

## 逐项设计

### 1. DNS 防泄漏（直显＋更多页，默认关）

- 干什么：开启后 DNS 查询强制走代理＋加密 DNS：覆写 store 的 DNS 区写入预设——
  `dns.enable = true`、`enhanced-mode = fake-ip`、`respect-rules = true`
  （DNS 按分流规则走代理）、nameserver／fallback 换成 DoH 服务器列表
  （如 https://dns.alidns.com/dns-query、https://doh.pub/dns-query，
  实现时定稿并写进发布说明）、`proxy-server-nameserver` 保留直连解析节点域名
  （否则节点域名解析也进代理会死循环）；同时打开 `ServiceStore.dnsHijacking`，
  TUN 里的 DNS 请求全部劫持进核心，不漏到系统 DNS。下次连接生效（副标题写明，
  与允许局域网等同口径）。
- 存储：新键 `privacy_dns_anti_leak`（UiStore 布尔）＋开启前 override DNS 区快照
  （JSON 存 UiStore 或 filesDir 文件，实现时二选一并写清；快照只存被预设改动的字段）。
- 冲突与解法：
  - vs 覆写设置 DNS 区：同源不打架——预设就是往 override store 写值，覆写页打开
    看到的就是预设后的值；用户在覆写页手动改了 DNS 区任一被预设字段，
    防泄漏开关自动判定为「已被手动改动」并关掉（快照作废），副标题提示，
    不出现开关显示开、实际值已被改掉的假状态。关防泄漏时按快照恢复开启前的值。
  - vs 自定义 DNS：自定义 DNS 开时，nameserver／fallback 以它为准，预设不写这两项，
    只写 enable／enhanced-mode／respect-rules＋开劫持；副标题追加
    「服务器列表由自定义 DNS 接管」。自定义 DNS 后开／后关都不影响防泄漏开关状态。
  - vs flow 式 `dns: {...}` 订阅：注入跳过时沿用现有状态边车机制，
    开关行下显示「当前订阅未生效」警告态（图标＋文案），不假装生效。
  - vs IPv6 开关：fake-ip 的 IPv6 行为跟随现有 IPv6 开关，预设不单独改 v6 字段。
- 交互：拨开立即写预设＋Snackbar「下次连接生效」；拨关恢复快照＋同提示。
  override 未加载完时禁用（同现有三项口径）。

### 2. 断网保护 Kill Switch（直显＋更多页，默认关）

- 干什么：核心意外死亡（崩溃、被系统杀、配置加载失败）时不放流量直连：
  TunService 保持 TUN 接口不拆、停止转发（黑洞），弹高优先级通知
  「代理已中断，断网保护中」带「恢复连接」「断开」两个动作；
  App 内首页横幅同款提示。用户手动断开永远正常断开，不触发黑洞。
- 存储：新键 `privacy_kill_switch`（UiStore 布尔）；黑洞状态持久化
  （ServiceStore 记 `kill_switch_blackhole` 布尔＋原因），进程重启后
  若黑洞未解除，先重建黑洞 TUN 再等用户处理，不出现重启后裸奔的窗口。
- 冲突与解法：
  - vs 手动断开：`CloseModule` 的用户请求停是唯一「正常停」信号，
    只有非用户请求的服务销毁才进黑洞；磁贴、通知按钮、定时任务的停
    都算用户请求（实现时逐个核对停止入口并列表）。
  - vs allowBypass（允许其他 App 绕过 VPN）：两者语义冲突——断网保护开时
    强制 allowBypass 关，网络设置里该开关禁用并注明「断网保护开启时不可用」；
    关断网保护不自动恢复 allowBypass（保持关，用户自己再开，避免悄悄放行）。
  - vs 访问控制三模式：黑洞沿用当前 TUN 的路由与应用名单，不改名单；
    AcceptSelected 下未选中的应用本来就直连，副标题诚实写明
    「只保护走代理的应用」。
  - vs 系统「始终开启 VPN＋无 VPN 时阻断连接」：那是系统级、更强
    （重启也有效）。开关行下给一行入口「去系统设置开启更强的保护」
    跳 `Settings.ACTION_VPN_SETTINGS`；检测到系统 lockdown 已开时
    （API 29+ `VpnService.isLockdownEnabled`）副标题显示已由系统保护。
    本开关的黑洞是 App 级兜底，副标题诚实写明「重启手机后失效，
    系统级保护请在系统设置里开」。
  - vs 核心重启／切换订阅：正常重载不触发黑洞；重载失败才触发。
- 交互：拨开时先弹确认弹窗写清后果（「代理中断时将切断网络，
  直到你恢复连接或手动断开」）再真正开启；黑洞中打开 App，
  首页横幅＋设置行都显示保护中状态，恢复连接走正常连接流程，
  成功后清黑洞状态。

### 3. 订阅更新走代理（更多页，默认关）

- 干什么：拉订阅（手动更新、自动更新、恢复备份时重建订阅）时，
  请求经当前代理出去，运营商看不到订阅服务器域名。
- 实现口径：核心 fetch 增加可选代理参数（Go 侧 `fetch.go` 的 openUrl
  支持经 `http://127.0.0.1:<mixedPort>` 拨号）；mixedPort 从 override store
  读当前值，不写死 7890。核心未运行时无代理可用，按下面冲突解法处理，
  绝不静默直连。
- 存储：新键 `privacy_fetch_via_proxy`（UiStore 布尔）；:background 进程要读，
  走与自定义 DNS 相同的文件／ServiceStore 路径（实现时定，原则是两进程同源）。
- 冲突与解法：
  - vs 未连接时手动更新：弹弹窗二选一——「先连接代理」（跳首页连接，
    更新取消）／「仍直连更新一次」（只这一次，不改开关）。不提供
    「记住选择」，避免一次直连变永久直连。
  - vs 自动更新（ProfileWorker）：未连接时推迟，记待更新标记，
    下次连接成功后补拉；不直连、不报错打扰。订阅页对该订阅显示
    「等连接后更新」小字状态。
  - vs 首次添加订阅（还没连过）：同未连接弹窗；用户选直连一次即可完成添加。
  - vs 备份恢复重建订阅：恢复流程里逐个拉取，开关开且未连接时
    整个恢复先提示一次（同弹窗），选直连则本次恢复全程直连，
    不逐个弹窗。
  - vs 订阅本身是局域网地址：走代理反而拉不到——目标 host 是私网 IP 时
    自动直连并在结果里注明（局域网地址不暴露给运营商，无泄漏问题）。

### 4. 防截屏录屏（更多页，默认关）

- 干什么：开启后所有 Activity 加 FLAG_SECURE：不能截图录屏，
  最近任务缩略图空白。
- 存储：新键 `privacy_anti_screenshot`（UiStore 布尔）。
- 冲突与解法：
  - vs 应用锁的 FLAG_SECURE：合并为唯一判定
    `secureFlag = 应用锁已配置 || 防截屏开关`，`AppLockManager.refreshSecureFlags()`
    与 Activity 创建处都改用这个判定。应用锁开着时拨关防截屏，
    FLAG_SECURE 保持，副标题显示「应用锁开启时始终防截屏」；
    应用锁关、防截屏开时同样生效。两个开关任何组合都不出现
    「显示关了却还防」或「显示开了却不防」。
  - vs 从最近任务隐藏：独立共存；防截屏只空白缩略图，不移除任务卡。
  - 拨动即时生效（refreshSecureFlags 刷所有存活 Activity），不用重启 App。

### 5. 通知隐藏细节（更多页，默认关）

- 干什么：连接通知只显示「已连接」，不带订阅名、实时速率、累计流量；
  锁屏上不显示内容（`VISIBILITY_SECRET`）。
- 存储：新键 `privacy_hide_notification`（UiStore 布尔，:background 要读，
  同订阅走代理的同源路径）；拨动后若服务在跑，立即重发通知刷新文案。
- 冲突与解法：
  - vs 动态通知开关（ServiceStore.dynamicNotification）：隐藏细节对
    动态／静态两个模块都生效；隐藏开时动态模块停止每秒流量刷新
    （省电且无内容可刷），只保留状态变化时更新。两个开关互不改对方的值。
  - vs 断网保护通知：黑洞通知是告警，必须看得见——不受隐藏细节影响，
    标题正文照常显示（它不带订阅名与流量，本来就不泄漏细节）。
  - vs 流量提醒通知：提醒只说超阈值，不带节点信息，保持原样。

### 6. 应用锁超时（更多页，已有功能只露入口）

- 现状：`appLockRelockMinutes`＋AppLockSetup 单选界面都已存在（默认 1 分钟）。
- 本次只做：更多页加「应用锁超时」入口行，右侧显示当前值
  （立即／N 分钟），点开单选弹窗（选项与 AppLockSetup 完全一致：
  立即、1、5、15、30 分钟——实现时以 AppLockSetup 现有选项为准抄齐），
  写同一个键。应用锁未开时整行禁用，副标题「先开启应用锁」。
- 冲突：无第二份状态；AppLockSetup 里改、更多页里改，同一键、同一判定。

### 7. 备份加密（更多页开关，默认关）

- 干什么：开关开时，手动导出备份必须设密码，文件内容加密；
  导入时自动识别加密文件并要求输密码。开关关时导出与现在完全一致
  （明文 JSON），但导出弹窗仍提供「加密导出」勾选（临时加密一次）。
- 格式：不改 `BACKUP_FORMAT_VERSION` 语义，外层包信封：
  `{tuxundl_backup_encrypted: true, kdf: "PBKDF2-HMAC-SHA256", iterations, salt, iv, data}`
  （AES-256-GCM，密钥由密码 PBKDF2 派生，迭代次数实现时定并写进信封；
  data 为原备份 JSON 的密文 base64）。文件扩展名仍 .json，
  系统文件选择器过滤不变。旧明文备份照常导入；加密备份在旧版本 App
  导入会报格式不对——发布说明写明。
- 存储：新键 `privacy_backup_encrypt`（UiStore 布尔）。密码本身永不存储。
- 冲突与解法：
  - vs 自动备份：自动备份在应用私有目录，永不加密（存密码等于没加密），
    副标题诚实写明「自动备份保存在应用私有目录，不加密」。
  - vs 恢复流程：导入先判信封→输密码→解密→走现有 restoreBackupJson；
    密码错只报错「密码不对」，不产生任何部分恢复（解密成功前不动数据）。
  - vs Age 密钥永不导出：规则不变，加密也不带。
  - 导出弹窗：密码＋确认密码两框，不一致或太短（<6 位）不给导出；
    弹窗写明「忘记密码将无法恢复此备份」。

### 8. 一键清记录＋日志自动清理（更多页）

- 一键清记录：入口行点开确认弹窗，分类勾选（默认全选前四项）：
  日志（cacheDir/logs）、崩溃记录（filesDir/crash-logs）、
  流量统计（history／daily／monthly／delay 四文件）、延迟记录（并入流量统计项）。
  收藏连接快照单独一项、默认不勾（那是用户主动收藏的数据）。
  确认后执行，Snackbar 报清了几类；清完流量图、日志页、崩溃记录页
  下次打开是空状态（现有空状态文案复用）。
- 日志自动清理：入口行＋单选弹窗：关／保留 7 天／保留 30 天，默认 30 天
  （日志在 cacheDir，本就是缓存；崩溃记录同口径，但永远保留最近 1 份）。
  App 启动时＋每天至多查一次，删过期文件。存储新键
  `privacy_log_retention_days`（UiStore Int，0＝关）。
- 冲突与解法：
  - vs 正在写的日志：删文件后写入器重开（实现时核对 LogcatWriter 的重开路径，
    没有就补）；核心日志同理。清记录不停止代理、不影响连接。
  - vs 流量采样器在跑：清流量文件后采样器按空重建，不报错；
    实时文件 traffic-live.json 不清（那是当前会话状态，不是历史）。
  - vs 不记流量历史开着：流量统计项显示「已不记录」，勾选禁用。

### 9. 剪贴板自动清除（更多页，默认开，60 秒）

- 干什么：App 内复制的敏感内容（订阅链接、节点链接、分享文本等），
  60 秒后自动清空剪贴板。复制时 Snackbar 提示「已复制，60 秒后自动清除」。
- 实现口径：收敛所有复制点到统一 helper（如 `util/Clipboard.kt` 的
  `copySensitive(context, text)`），helper 记下本次内容与时间，
  延时任务到期时仅当剪贴板当前内容仍等于本次复制内容才清空
  （用户中途复制了别的东西就不动）。Android 10+ 后台读剪贴板受限：
  App 在前台时可比对；到期时 App 在后台则直接清空并记日志
  （宁可清掉也不留敏感内容，副标题写明这一行为）。
  Android 13+ 系统自带剪贴板预览与敏感标记：复制时给 ClipData 打
  `EXTRA_IS_SENSITIVE`（API 33+），预览里打码。
- 存储：新键 `privacy_clipboard_clear`（UiStore 布尔，默认 true）。
  时长固定 60 秒不做选项（少一个设置、少一处冲突）。
- 冲突：日志复制、崩溃记录复制同样走 helper（它们也可能含订阅链接，
  1.7.10 已做日志脱敏，双保险）。开关关时 helper 退化为普通复制，
  不打敏感标记、不排清除任务。

### 10. 不记流量历史（更多页，默认关）

- 干什么：开启后采样器不再写 history／daily／monthly／delay 四个文件，
  流量图只显示当前会话实时曲线，关掉 App 即无痕。
- 存储：新键 `privacy_no_traffic_history`（UiStore 布尔，采样器在
  :background／主进程都要读，同源路径）。
- 冲突与解法：
  - vs 已有历史文件：拨开时弹确认「开启后将删除已记录的流量历史」，
    确认后删四文件并停写；拨关后从零开始记录，不恢复旧数据。
  - vs 流量图：历史窗口（24 小时／7 天等）显示空状态＋说明
    「已开启不记流量历史」＋「去关闭」快捷入口；实时窗口照常。
    无数据虚线框样式（1.7.19）复用，不新画。
  - vs 月度统计：月度文件停写；实现时核对 monthly 的现存读者
    （免费用户栏已于 1.7.18 移除），若无读者则连带清理死代码，
    有读者则该处显示「未记录」。
  - vs 流量提醒：提醒基于实时累计，不依赖历史文件（实现时核对，
    若依赖则改为实时口径并在卡上补记）。
  - vs 通知累计流量：那是本次连接的累计，不是历史，不受影响
    （要藏看通知隐藏细节）。

## 冲突总表（实现时逐条对照）

| 冲突对 | 解法一句话 |
|---|---|
| DNS 防泄漏 × 覆写 DNS 区 | 预设写同一 store＋快照恢复；手动改动自动关开关 |
| DNS 防泄漏 × 自定义 DNS | 服务器列表归自定义 DNS，预设只管 enable／模式／劫持 |
| DNS 防泄漏 × flow 式 dns 订阅 | 沿用未生效边车，行内警告不假装生效 |
| 断网保护 × 手动断开 | 只有非用户请求的死亡进黑洞 |
| 断网保护 × allowBypass | 开保护强制关 bypass 且禁用其开关 |
| 断网保护 × 系统 lockdown | 检测显示＋深链系统设置，本开关诚实标 App 级 |
| 订阅走代理 × 未连接 | 手动弹窗二选一，自动推迟补拉，绝不静默直连 |
| 防截屏 × 应用锁 FLAG_SECURE | 唯一判定函数 OR 合并 |
| 通知隐藏 × 动态通知 | 两模块都生效，隐藏时停每秒刷新 |
| 通知隐藏 × 黑洞告警 | 告警不受隐藏影响 |
| 备份加密 × 自动备份 | 自动备份不加密且写明；密码永不存储 |
| 备份加密 × 旧备份导入 | 信封自动识别，明文照常导入 |
| 清记录 × 采样器／日志写入 | 删后重建／重开，不停代理 |
| 不记历史 × 流量图／月度／提醒 | 空状态说明；月度读者核对；提醒走实时 |
| 设置页 × 更多页同开关 | 同一存储键，返回时重读，永不一致不可能 |

## 实现分组（版号从 1.7.21 起）

- **1.7.21 页面骨架＋防偷看**：更多隐私页（Activity＋Screen＋组件抽共享）、
  设置页隐私栏重排（直显五项＋更多入口，低权重四项移入更多页）、
  防截屏录屏、通知隐藏细节、应用锁超时入口。纯 UI＋判定合并，风险最低，先行。
- **1.7.22 防泄漏网络层**：DNS 防泄漏（预设＋快照＋未生效态）、
  订阅更新走代理（核心 fetch 代理参数＋未连接弹窗／自动推迟）。
  动核心 Go 代码与配置注入，单独一版好验。
- **1.7.23 断网保护**：黑洞状态机＋通知／横幅＋allowBypass 联动＋
  系统 lockdown 检测深链。动服务生命周期，风险最高，独占一版。
- **1.7.24 清痕迹数据层**：备份加密（信封＋导出／导入弹窗）、
  一键清记录、日志自动清理、剪贴板自动清除（复制点收敛）、不记流量历史。

每版：先补迷你设计卡确认本版细节→实现→CI 绿→发版（安卓发布页照常带四平台包）→
真机验收清单随版给出。任一版真机报问题，下一版先修反馈再接队列。

## 字符串清单（新增，7 语言全齐：zh／zh-TW／en／ja／ko／ru／vi）

命名沿用现有 `privacy_*` 前缀；副标题只写「这个功能是干啥的」，不写汇报话。
实现时逐版落地对应串，不提前堆无用串。初稿（zh）：

- `privacy_more` 更多隐私
- `privacy_more_summary` 全部隐私设置都在这里
- `privacy_group_leak` 防泄漏
- `privacy_group_peek` 防偷看
- `privacy_group_trace` 清痕迹
- `privacy_dns_anti_leak` DNS 防泄漏
- `privacy_dns_anti_leak_summary` DNS 查询强制走代理并加密，防止运营商看到你访问的域名。下次连接生效。
- `privacy_dns_anti_leak_custom_dns` 服务器列表由自定义 DNS 接管
- `privacy_dns_anti_leak_not_effective` 当前订阅未生效
- `privacy_dns_anti_leak_manual` 已被覆写设置手动改动，防泄漏已关闭
- `privacy_kill_switch` 断网保护
- `privacy_kill_switch_summary` 代理意外中断时切断网络，不让流量直连。手动断开不受影响。
- `privacy_kill_switch_confirm_title` 开启断网保护？
- `privacy_kill_switch_confirm_body` 代理意外中断时将切断网络，直到你恢复连接或手动断开。重启手机后此保护失效，系统级保护请在系统 VPN 设置里开启。
- `privacy_kill_switch_active` 断网保护中
- `privacy_kill_switch_active_body` 代理已中断，网络已被切断，防止流量直连。
- `privacy_kill_switch_recover` 恢复连接
- `privacy_kill_switch_system` 去系统设置开启更强的保护
- `privacy_kill_switch_system_on` 已由系统保护
- `privacy_fetch_via_proxy` 订阅更新走代理
- `privacy_fetch_via_proxy_summary` 拉取订阅时经当前代理，运营商看不到订阅服务器。
- `privacy_fetch_offline_title` 还没连接代理
- `privacy_fetch_offline_body` 订阅更新走代理已开启，但代理未连接。
- `privacy_fetch_connect_first` 先连接代理
- `privacy_fetch_direct_once` 仍直连更新一次
- `privacy_fetch_waiting` 等连接后更新
- `privacy_anti_screenshot` 防截屏录屏
- `privacy_anti_screenshot_summary` 开启后本应用内不能截图录屏，最近任务缩略图为空白。
- `privacy_anti_screenshot_by_lock` 应用锁开启时始终防截屏
- `privacy_hide_notification` 通知隐藏细节
- `privacy_hide_notification_summary` 连接通知只显示已连接，不显示订阅名与流量。
- `privacy_notification_connected` 已连接
- `app_lock_relock`（已有）应用锁超时入口复用；`privacy_relock_need_lock` 先开启应用锁
- `privacy_backup_encrypt` 备份加密
- `privacy_backup_encrypt_summary` 导出备份时用密码加密。自动备份保存在应用私有目录，不加密。
- `privacy_backup_password` 备份密码
- `privacy_backup_password_confirm` 再次输入密码
- `privacy_backup_password_warn` 忘记密码将无法恢复此备份。
- `privacy_backup_password_wrong` 密码不对
- `privacy_backup_encrypt_once` 加密导出
- `privacy_clear_records` 一键清记录
- `privacy_clear_records_summary` 清除日志、崩溃记录与流量统计。
- `privacy_clear_logs` 日志
- `privacy_clear_crash` 崩溃记录
- `privacy_clear_traffic` 流量统计
- `privacy_clear_saved` 收藏连接
- `privacy_clear_done` 已清除所选记录
- `privacy_log_retention` 日志自动清理
- `privacy_log_retention_off` 关闭
- `privacy_log_retention_days` 保留 %1$d 天
- `privacy_clipboard_clear` 剪贴板自动清除
- `privacy_clipboard_clear_summary` 本应用复制的内容 60 秒后自动从剪贴板清除。
- `privacy_clipboard_copied` 已复制，60 秒后自动清除
- `privacy_no_traffic_history` 不记流量历史
- `privacy_no_traffic_history_summary` 不保存流量统计，流量图只显示当前会话。
- `privacy_no_traffic_history_confirm` 开启后将删除已记录的流量历史，确定吗？
- `privacy_no_traffic_history_empty` 已开启不记流量历史
- `privacy_next_connection` 下次连接生效（多处复用）

## 真机验收要点（随版细化）

- 设置页隐私栏只剩直显五项＋更多入口；更多页全部东西齐全，
  两处拨同一开关状态一致；更多页整页可滚到底、长副标题不截断。
- 防截屏：开→截图被拦、最近任务空白；应用锁开时关防截屏仍被拦；
  两者都关→截图恢复。
- 通知隐藏：连接后通知只剩「已连接」，锁屏不显示内容；关后恢复原样。
- DNS 防泄漏：开→连接后 DNS 走 DoH（日志／覆写页核对）；覆写页手动改
  DNS→开关自动关；自定义 DNS 开时服务器列表不被预设覆盖。
- 订阅走代理：连着更新订阅成功且经代理；未连接手动更新弹二选一；
  自动更新未连接时推迟、连上后补拉。
- 断网保护：连着杀核心→断网＋通知告警，恢复连接后通；
  手动断开→正常直连不黑洞；allowBypass 被强制关且禁用。
- 备份加密：加密导出→导入输错密码报错不动数据、输对完整恢复；
  明文旧备份照常导入；自动备份仍明文在私有目录。
- 清痕迹：一键清后日志／崩溃／流量图为空；剪贴板 60 秒后清空、
  中途复制别的不被清；不记历史开后重启无历史曲线、实时照常。
