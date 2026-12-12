# 隐私扩容第四组迷你设计卡：1.7.24 备份加密＋清痕迹（收官）

总卡：`docs/design/privacy-expansion.md` 第 7–10 节＋冲突总表。本卡只记本版落地细节与偏离。

## 现状核实（2026-12-12 读 main 282304c）

- 备份：`util/Backup.kt` 单 JSON，`BACKUP_FORMAT_VERSION=1`，
  `buildBackupJson()` / `restoreBackupJson()`；自动备份 `filesDir/backups/` 明文；
  界面 `ui/BackupScreen.kt` 是哑 UI（onExport/onImport 回调），接线在调用方。
- 流量文件（`util/TrafficSampler.kt`，filesDir）：live/history/daily/monthly/delay 五个。
  写入者是 :background 进程（单写者），UI 进程只读镜像。
  UiStore 是普通 SharedPreferences（MODE_PRIVATE），跨进程读会 stale——
  故「不记流量历史」开关放 ServiceStore（MultiProcessPreference，两进程同源），
  偏离总卡的 UiStore 口径，与 1.7.21 通知隐藏、1.7.23 断网保护同款理由。
  备份加密／日志保留期／剪贴板三个键只在 UI 进程用，放 UiStore。
- 日志：`cacheDir/logs/`（LogcatWriter 按 LogFile 名写，BufferedWriter 常开）；
  崩溃记录 `filesDir/crash-logs/`，已有 `CrashLog.clear()`，轮转留最近 3 份。
- 更多页现有防泄漏／防偷看两组；清痕迹组 1.7.21 因无真行未摆，本版补上，
  组序照总卡：防泄漏→防偷看→清痕迹，单页 verticalScroll 滚到底不变。

## 本版四项落地

### 1. 备份加密（更多页开关，默认关；UiStore `privacy_backup_encrypt`）

- 信封格式照总卡：`{tuxundl_backup_encrypted:true, kdf:"PBKDF2-HMAC-SHA256",
  iterations, salt, iv, data}`，AES-256-GCM，data 为原备份 JSON 密文 base64，
  扩展名仍 .json。迭代次数 210000（OWASP 对 PBKDF2-HMAC-SHA256 的现行建议量级，
  手机上约数百毫秒），写进信封，导入按信封值派生，今后可调。
- 开关开：手动导出先弹密码框（密码＋确认，<6 位或不一致不给导出，
  写明忘记密码无法恢复），再走系统文件选择器。开关关：导出与现在一致，
  但导出前弹窗提供「加密导出」勾选，勾了同样走密码框（临时加密一次，不改开关）。
- 导入：先判信封→弹密码框→解密成功才走现有 restoreBackupJson；
  密码错只报「密码不对」，解密前不动任何数据。明文旧备份照常导入。
- 自动备份永不加密，开关副标题写明。密码永不存储。Age 密钥照旧永不导出。

### 2. 一键清记录＋日志自动清理（更多页）

- 清记录入口行→确认弹窗分类勾选：日志／崩溃记录／流量统计默认勾，
  收藏连接默认不勾。不记流量历史开着时流量统计项禁用并注明已不记录。
  执行后 Snackbar 报结果；不清 traffic-live.json（当前会话状态）；
  不停代理。删日志文件后写入器须能重开（核对 LogcatWriter 调用方，
  没有重开路径就补：删的是旧文件，当前常开文件被删后写入落空——
  实现须保证清完后新日志仍能落盘，办法自定并写清）。
  清流量文件后采样器按空重建不报错（写入者在 :background，
  UI 删文件后它下次写 history 会重建；内存里的历史曲线当次会话仍在，
  副标题/结果文案不夸大，重启后为空）。
- 日志自动清理入口行→单选：关／7 天／30 天，默认 30 天
  （UiStore `privacy_log_retention_days` Int，0＝关）。
  App 启动时查一次（每天至多一次的节流靠记上次检查时间），
  删 cacheDir/logs 过期文件；崩溃记录同口径但永远保留最近 1 份。

### 3. 剪贴板自动清除（更多页开关，默认开；UiStore `privacy_clipboard_clear`）

- 新 helper `util/Clipboard.kt`：`copySensitive(context, text)` 收敛全部复制点
  （订阅/节点链接、分享文本、日志、崩溃记录等，逐处核对替换；
  纯非敏感复制如版本号可不走，但拿不准就走）。
- 60 秒后到期：剪贴板当前内容仍等于本次复制才清空；中途复制了别的就不动。
  后台读剪贴板受限（Android 10+）：到期时读不到就直接清空（总卡口径，副标题写明）。
  API 33+ 给 ClipData 打 EXTRA_IS_SENSITIVE。复制时 Snackbar 提示 60 秒后清除
  （调用方已有提示的改文案，没有的补；helper 返回是否已排清除供文案选择）。
- 开关关：helper 退化普通复制，不打标记、不排任务。

### 4. 不记流量历史（更多页开关，默认关；ServiceStore `privacy_no_traffic_history`）

- 拨开先弹确认「开启后将删除已记录的流量历史」→删 history/daily/monthly/delay
  四文件＋采样器停写四文件（live 照常写，实时曲线不受影响）。
  采样器每 tick 读 ServiceStore 标志（同源），拨动下个 tick 生效，不用重启。
  内存中的历史/日/月数据同步清零，流量图当次会话即空。
- 拨关：从零开始记录，不恢复旧数据。
- 流量图历史窗口空状态复用 1.7.19 虚线框＋说明「已开启不记流量历史」
  ＋去关闭入口（跳更多隐私页）；实时窗口照常。
- monthly 读者核对：免费用户栏 1.7.18 已移除，核对现存读者，
  无读者则停写后该处自然为空，有读者显示未记录，不留假数字。
- 流量提醒基于实时累计核对一遍，若依赖历史文件改实时口径并补记本卡。

## 分工（三棒文件零重叠，字符串与键归 C 先行定义）

- A 备份加密：`util/Backup.kt` 信封加解密＋`ui/BackupScreen.kt` 密码弹窗＋
  导出/导入接线文件（调用方，A 核对后只动接线必需处）。
- B 数据层：`util/TrafficSampler.kt` 停写/清零、`util/Clipboard.kt` 新建＋
  全部复制点收敛、清记录/保留期清理 helper（新建 util 文件）＋
  `MainApplication.kt` 启动清理调用。避开 MorePrivacyScreen/TrafficChartScreen。
- C UI＋字符串＋键：`ui/MorePrivacyScreen.kt` 清痕迹组五行＋三弹窗、
  `ui/TrafficChartScreen.kt` 空状态说明、UiStore 三键＋ServiceStore 一键、
  app 字符串 7 语言（总卡清单第 7–10 节对应串＋本卡新增必需串）。

## 收尾

版号 1.7.24/107024；CHANGELOG 顶部 ## 1.7.24 入口（不带「已发布」）＋
1.7.23 标题补「（已发布）」；release-notes-v1.7.24.md 公开文风简体中文，
下载节桌面 Win 1.6.23＋Linux 1.1.2＋Mac 1.0.2＋安卓免费版一对。
CI 绿停发版前，发版由主代理做。

## 真机待验（随版细化）

- 加密导出→导入输错密码报错不动数据、输对完整恢复；明文旧备份照常导入；
  开关关时勾「加密导出」同样加密；自动备份仍明文。
- 一键清后日志/崩溃/流量图为空，代理不断、新日志能落盘；收藏默认不勾不清。
- 日志保留期改 7 天后旧日志被清、崩溃记录至少留 1 份。
- 复制订阅链接 60 秒后剪贴板清空；中途复制别的文本不被清；开关关不清除。
- 不记历史开→确认删旧数据、重启无历史曲线、实时照常；关后从零记录。
- 更多页清痕迹组齐全、整页滚到底、长副标题不截断。
