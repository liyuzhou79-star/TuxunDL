# 恢复码与设置更新后回默认：根因与修法（1.7.31）

用户真机反馈（2026-12-12 21:07）：每次更新 App 后，隐私设置里的隐藏图标恢复码变回预设默认码，自定义码丢失；并要求全 App 设置逐个核存储与初始化，凡更新/重启后会被默认值覆盖或存不住的同批全修。

## 根因（代码证据）

不是初始化覆盖，也不是存储被迁移清掉，是**跨进程整表覆盖**：

- 恢复码存在 UiStore 的 SharedPreferences 文件 `ui.xml`，键 `hide_icon_recovery_code`，主进程设置页写入（SettingsActivity / MorePrivacyActivity），写法本身没问题。
- 但同一个 `ui.xml` 还被 `:background` 进程写：TrafficSampler 在两个进程都 init（MainApplication），writer 角色在 `:background`，采样时每 5 秒把 widget 速率三键（`widget_up_rate` / `widget_down_rate` / `widget_updated_at`）写进 UiStore。
- SharedPreferences（MODE_PRIVATE）每个进程一份整表内存缓存，落盘时整表序列化。`:background` 的缓存在它启动时（attachBaseContext 读语言那一刻）就加载好了；主进程之后写的任何键都不在它的缓存里，它下一次写 widget 速率就把整个文件按旧缓存重写，主进程的新值被冲掉。
- 主进程自己的缓存里值还在，所以当场看设置页是好的；进程一死——更新安装、重启、被系统杀——重新读文件，值没了。这正是「每次更新后变回预设」的样子。连接开着时最容易中招（采样器在写）；主进程随后写别的设置又会把文件按主进程缓存重写、把值带回来，所以时好时坏。
- 受害面不止恢复码：UiStore 全部 72 个键都同病——隐私开关（防截屏/DNS 防泄漏/备份加密/剪贴板清除/日志保留期）、隐藏图标、应用锁（盐/哈希/类型/指纹/重锁时长/失败冷却）、主题/语言/震动、引导完成标志、收藏/置顶、定时计划等，凡在 `:background` 加载缓存之后由主进程改的，都可能被冲掉。用户说的「某些设置更新后也会变回预设」就是这个。

## 全 App 设置存储审计清单

| 存储 | 位置 | 写者进程 | 结论 |
|---|---|---|---|
| UiStore 72 键（enable_vpn、dark_mode、theme_palette、animation_style、custom_theme_color、widget_running、widget_node_name、widget_up/down_rate、widget_updated_at、show_*_card×5、hide_app_icon、hide_from_recents、hide_icon_recovery_code、privacy_anti_screenshot、privacy_dns_anti_leak(+snapshot/manual_modified)、privacy_backup_encrypt、privacy_log_retention_days、privacy_clipboard_clear、proxy_exclude_not_selectable、proxy_line、proxy_sort、proxy_last_group、proxy_last_test_at、test_source_url、access_control_*×3、log_level_filter、favorite_proxies、pinned_profiles、running_since、dismissed_update、disclaimer_accepted、onboarding_completed、home_card_order、brick_order、app_language、traffic_alert_*×4、haptics_*×3、first_launch_day、schedule_*/night_*×10、auto_backup_enabled、last_auto_backup_at、app_lock_*×8） | `ui.xml` | 主进程，**除 widget 速率三键由 :background 采样器写** | **有病**：三键引发整表覆盖，其余 69 键全是受害者。修法见下 |
| ServiceStore 19 键（active_profile、bypass_private_network、access_control_mode/packages、dns_hijacking、system_proxy、allow_bypass、allow_ipv6、tun_stack_mode、dynamic_notification、privacy_hide_notification、privacy_fetch_via_proxy(+uuids×2)、privacy_kill_switch、kill_switch_blackhole/reason/system_lockdown、privacy_no_traffic_history） | `service.xml` | :background 直写；主进程经 rikka MultiProcessPreference 走 PreferenceProvider（:background） | 安全：单写者进程 |
| AppStore `updated_at` | `app.xml` | 主进程（Remote.verifyApp） | 安全 |
| TipsStore | `tips.xml` | 无引用（死代码） | 无风险 |
| TorLocalStore（区域/网桥） | `tor_local_store` + `tor_bridges_encrypted` | 主进程；网桥加密写 commit | 安全 |
| AgeKeyStore（订阅 Age 密钥） | `age_keys` 加密文件 | :background（ProfileManager 在 RemoteService、迁移在 Database 初始化）；主进程只读（PropertiesActivity） | 安全：单写者；主进程读可能短暂旧值，不丢 |
| UpdateCheck 缓存 | `update_check.xml` | 主进程 | 安全（缓存性质） |
| 保留期检查戳 | PrivacyCleanup 私有 prefs | 主进程 | 安全（记账非设置） |
| DialerReceiver 失败守卫 | 私有 prefs | 主进程，apply 落盘 | 基本安全；进程被立刻杀可能丢一次计数，本批改 commit 硬化 |
| override.json（覆写/DNS/IPv6） | 文件，原子写（1.7.27 #22） | 主进程写、核心读 | 安全 |
| 订阅流量快照（1.7.30） | filesDir/subscription-traffic/*.json | 主进程 | 安全（与本批无关，不动） |

初始化逻辑核查：UiStore/ServiceStore 构造不写任何默认值（委托读时才给默认），无版本迁移清存储，备份恢复不碰恢复码（1.7.28 隐私段明确排除恢复码与应用锁）。所以「回默认」纯粹是文件被旧缓存整表覆盖后键不存在、读出默认值。

## 修法

1. **widget 速率三键搬家**：`widget_up_rate` / `widget_down_rate` / `widget_updated_at` 从 UiStore 移到 ServiceStore（同名键、不同文件）。TrafficSampler 改写 serviceStore（它本来就有这个字段），TuxunWidgetProvider 改读 ServiceStore（主进程经 MultiProcessPreference 读到 :background 的新值，比以前读自己缓存还准），PrivacyCleanup.clearWidgetCache 改清 ServiceStore。UiStore 删掉三键，`ui.xml` 从此只有主进程写，整表覆盖的源头消失。旧三键残留在 ui.xml 里无害（速率本来就只看 30 秒新鲜度）。
2. **关键键同步落盘**：common Store 委托加 `commit` 选项（SharedPreferenceProvider 用 `edit(commit=true)`），恢复码与应用锁八键（enabled/type/salt/hash/relock/biometric/fail_count/cooldown）改 commit——改完立刻杀进程也不丢。引导标志本来就是同步 commit（finishOnboarding），不动。
3. **DialerReceiver 守卫**改 commit，失败计数/冷却杀进程不回退。

不做的：不把 UiStore 整体改多进程 provider（attachBaseContext 早期读语言、调用面太广，风险大于收益；单写者后没必要）；不迁移旧 ui.xml 里的 widget 速率（过期数据）；已丢的自定义码找不回来，用户更新后重新定一次即可，默认码不写死成自定义。

## 验证

- 代码层：grep 确认 UiStore 无 :background 写者（TrafficSampler 不再引用 uiStore 三键）、三键只在 ServiceStore 定义。
- CI 绿。
- 真机待验：定自定义恢复码 → 连接开着等一分钟 → 覆盖安装更新 → 恢复码还在；拨号新码能恢复、旧默认失效；顺手改一个隐私开关和主题，更新后都还在。
