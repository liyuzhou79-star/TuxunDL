# TuxunDL Windows 1.6.18 设计卡（中危第五组 #63–#72）

基底：Windows 1.6.17（收尾 6d8bec0，CI 三端绿）；审计表 #63–#72。
现状已对现行代码逐条核实：#70 已被 1.6.13 的原子写覆盖，只剩边角收尾；
#67 的 ConfigFactory 白名单已被 #19 覆盖，余 getter 钳制与端口范围。
代码推上 main 且三端 CI 绿后停下，tag/release/挂包由主代理完成。

## UI / 交互 / 动效

- 开机自启开关不再假报成功：写入并回读校验通过才显示"已开启"；
  失败时开关弹回原状态，提示行明说"开机自启设置失败：系统没让写，
  可能被安全软件或策略拦了"（关闭失败同理）。不新增弹窗，沿用设置页
  现有 note 提示行。
- 导入备份成功后主题色立刻变，不用重启；成功文案不变。
- 导出备份成功提示补一句保管提醒："备份含订阅链接，请妥善保管"；
  备份区说明文案同步补一句。不是警告弹窗，不打断操作。
- 端口输入框、引导页名称/链接输入框改深色适配配色：白字、深色底、
  描边与光标用主题强调色，label 用次要文字色；不动全局 MaterialTheme
  配色，避免其他 M3 组件连带变色。无新动画，聚焦描边沿用 M3 自带过渡。
- 更新检查失败文案分两种：网络/限流照旧；"查到了发布列表但里面没有
  本版记录"单独说，不再误导用户去折腾网络。

## 逐条迷你卡

### #63 设置/订阅读写无锁丢更新
- 根因：SettingsStore.write() 是读全文件→合并→写回，无锁；UI 开关与
  启动自动备份的 setLastAutoBackupAt() 可交错，后写者覆盖前者。
  SubscriptionStore 的 save/loadResult（失败改名、sanitize 写回）同样无锁。
- 改法：两个 store 各一把私有锁。SettingsStore 的 write/restore/
  resetToDefaults 全程 synchronized（read-merge-write 一个临界区）；
  getter 单读不加锁（原子 move 保证读到完整文件）。SubscriptionStore
  的 save/loadResult/consumeLoadError 同锁，sanitizeIds 内部调 save
  靠 monitor 可重入。lastLoadError 只在锁内读写。
- 验法：代码核对所有写路径都在锁内；真机连点开关+重启不丢设置。

### #64 preferenceKeys 键名写错，恢复默认后主题色复活
- 根因：实际键 "themeColor"，preferenceKeys 列的是 "themeColorHex"，
  resetToDefaults 把主题色当用户数据保留；resetAccent 只改内存。
- 改法：preferenceKeys 里 "themeColorHex" 改 "themeColor"。
- 验法：恢复默认后重启仍是靛蓝；收藏节点/置顶订阅/引导完成不受影响。

### #65 导入备份后主题色不生效
- 根因：ThemeState.accent 只在启动 loadInitial() 读一次；导入成功分支
  刷新了九项本地 state，唯独没 accent。
- 改法：ThemeState 新增 reload()（accent = loadInitial()）；设置页导入
  成功分支调用。restore() 本身不碰 UI 状态，职责留在页面层。
- 验法：导入带不同主题色的备份，界面当场变色。

### #66 开机自启失败静默吞掉
- 根因：setAutoStart 先写设置再 applyAutoStart，后者整个 runCatching
  吞掉、无返回值无校验；UI 无条件显示已开启；启动 refresh 只重写不核对。
- 改法：applyAutoStart 返回 Boolean 并回读校验（Windows 读 Run 键值
  含 exe 路径与 --minimized；Linux/Mac 读文件存在且含 --minimized；
  关闭则确认表项/文件已不存在，reg delete 表项本就不存在算成功）。
  setAutoStart 改返回 Boolean：先 apply，成功才落盘新值，失败不落盘。
  设置页开关消费返回值，失败弹回并在 note 明说。refreshAutoStartEntry
  失败记 app.log。restore/resetToDefaults 内部 apply 失败同样记日志，
  不改变它们的既有语义。
- 验法：正常开关自启注册表/文件与界面一致；模拟写失败时界面报错且
  重启后开关状态与实际一致。

### #67 非法设置值直通核心配置
- 根因：校验只在设置页 UI；getter 原样返回手改/损坏文件的值，
  mixedPort -1、间隔为负都直通（ConfigFactory 的 logLevel/mode
  白名单 1.6.13 已有，端口范围没有）。
- 改法：getter 钳制——mixedPort 不在 1024..65535 回 7890；
  logLevel 不在白名单回 "info"；coreMode 不在白名单回 "rule"；
  autoUpdateIntervalHours ≤0 回 24、>720 钳 720。ConfigFactory.build()
  再守一道：mixedPort 不在 1..65535 回 7890。setter 不改（写入侧 UI
  已校验，钳制在读取侧一处收口，备份导入的脏值也一并挡住）。
- 验法：手改 settings.json 写非法值，连接用默认值、订阅不恒过期。

### #68 备份明文含订阅 token，注释断言不成立
- 根因：文件头注释称"holds no secrets"，但订阅 URL 普遍带 token，
  明文 JSON 落盘，拿到备份即可拉用户订阅。
- 改法：注释改实话（备份含订阅链接与其中的 token，按敏感文件保管）；
  导出成功提示与备份区说明各补一句保管提醒。口令加密导出是长期项
  （安卓隐私批在做），本组不做、不夸大。
- 验法：注释与界面文案与实际内容一致。

### #69 更新检查窗口太小误报网络不通
- 根因：API per_page=30、Atom 约 20 条，跨全部版本；Android 发版
  频繁时窗口里可能一条本版 tag 都没有，两路 best==null 都塌成
  Failed("网络不通或接口限流")，网络正常也报网络问题。
- 改法：API 改 per_page=100；两路返回三态（有结果/解析成功但无本版
  发布/网络或解析失败）。任一路解析成功但无本版 → Failed 文案改为
  "没找到本版的发布记录，可能还没发布新版"；两路都网络失败才报
  "网络不通或接口限流"。
- 验法：代码核对三态分支；真机断网与正常各查一次文案对得上。

### #70 导出覆盖写失败毁旧备份（已修实，边角收尾）
- 现状：export 已走 writeAtomically（tmp+rename，1.6.13），写 tmp
  失败目标完好。残留边角：Windows renameTo 失败时先 delete 目标再
  rename，delete 后 rename 再失败旧文件仍丢。
- 改法：writeAtomically 改 Files.move（ATOMIC_MOVE，退回普通 move，
  均带 REPLACE_EXISTING），与 Settings/SubscriptionStore 同款，
  消掉 delete 窗口。
- 验法：覆盖已有备份导出成功；写失败旧备份还在。

### #71 M3 输入框浅色默认配色对比度极低
- 根因：全 App 深色背景，MaterialTheme 无 colorScheme（默认浅色），
  3 处 OutlinedTextField（设置页端口、引导页名称/链接）文字近黑
  落在深色底上几乎不可读。
- 改法：3 处显式 OutlinedTextFieldDefaults.colors（白字、深色容器、
  描边/光标用强调色、label 次要色），不动全局主题。
- 验法：CI 编译（CMP 1.7.3 material3 API 形状）；真机三处输入框
  文字与 label 清晰可读。

### #72 自动备份只增不减
- 根因：maybeAutoBackup 每周写一份从不清理；导入前快照同病，
  backups/ 无限增长。
- 改法：写新自动备份成功后清理，只留最近 4 份 auto；导入前快照
  写成功后同样只留最近 4 份 pre-import（刚写的那份在保留集内，
  回滚不受影响）。只删本 App 命名模式的文件，用户放进去的其他
  文件不动。清理失败记日志、不影响主流程。
- 验法：造 6 份旧备份触发一次，目录剩最近 4 份；导入失败回滚照常。

## 本组文件分工

- A 棒：Settings.kt、Theme.kt、Subscriptions.kt
  （#63 两 store 锁、#64、#65 的 reload、#66 核心侧、#67 getter 钳制）。
  接口约定：SettingsStore.setAutoStart(value): Boolean；
  ThemeState.reload()。
- B 棒：Backup.kt、UpdateCheck.kt、ConfigFactory.kt
  （#68 注释、#69、#70 收尾、#72、#67 工厂守门）。
- C 棒：SettingsPage.kt、Onboarding.kt
  （#65 UI 接 reload、#66 UI 消费返回值、#68 提示文案、#71 配色）。
  按 A 棒接口约定写，三棒并行中间态 CI 红不管，收尾绿为准。
- 总控：版号 1.6.18、CHANGELOG（推前拉远端最新，只加桌面入口、
  翻 1.6.17「已发布」）、release-notes、检查点与 CI 收口。
- 不发版：不建 tag、不建 release、不挂包。只动 desktop/ 与桌面文件，
  安卓线并行推 main 互不干扰。
