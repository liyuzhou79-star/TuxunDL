# Win 高危修复 1.6.13 设计卡

来源：`~/workspace/your_files/TuxunDL-Win-1.6.12-代码检查表.md` 高 20 条（编号 1–20）。
本卡只写这 20 条，不碰中／低／待核实。只写设计，修码分 6 棒并行，文件集互不重叠。
基底：win-v1.6.12 之后 desktop/ 零改动；行号以审计表为准，实现棒动手前先对着远端
（gh_api.py GET）复核行号，漂移了以实测为准、卡里不改。

## 版本号走法（先定死，再谈修法）

桌面三端各自独立走版号（`desktop/build.gradle.kts` 开头注释就是这么定的）。
本批修的是三端共用的 desktop/ 代码，但用户只点了 Win 版高危批，所以**只升
Windows：1.6.12 → 1.6.13，tag `win-v1.6.13`（发版棒建，本批不动 tag）**；
Linux 1.1.2、Mac 1.0.2 不动（它们的 CI 照样会编这批共享代码，绿了是附赠验证）。

版本号要改的地方（只改 Windows 那一处，别碰另外两端）：

1. `desktop/build.gradle.kts`：注释里的 `Windows 1.6.12` → `1.6.13`；
   `editionVersion` 的 else 分支 `"1.6.12"` → `"1.6.13"`（Linux／Mac 分支不动）。
2. `desktop/.../UpdateCheck.kt:52`：`WINDOWS_VERSION = "1.6.12"` → `"1.6.13"`
  （LINUX／MAC 常量不动）。
3. `CHANGELOG.md` 顶部新入口：`## Windows 1.6.13 — …`（只写本批 20 条的高危修法，
   大白话、按对用户有什么用分组，不写汇报口吻）。
4. 发布说明草稿：`release-notes/release-notes-win-v1.6.13.md`（沿用
   `release-notes-win-v1.6.12.md` 的命名，不放仓库根目录；正文只写本批内容，
   发版时由发版棒再核对）。
5. Android 版号不动：本批没有 Android 代码改动。

CI 验证路子：`build-windows.yaml`（另有 build-linux／build-mac）都在
`push: paths: desktop/**` 上，代码推上 main 即自动跑，不用临时 tag 验。
三端 CI 都绿才算数——共享代码一处改错，三端一起红。

## 分棒与文件集（互不重叠，各推各的文件；push 失败因基底过期时重同步再试，最多 3 次）

| 棒 | 文件 | 条目 |
|---|---|---|
| A | `Main.kt`、`UpdateCheck.kt`、`desktop/build.gradle.kts`、CHANGELOG、release-notes | #1、#2、#3、#12、#4（UI 侧）、版号 |
| B | `CoreBridge.kt` | #4（核心侧）、#5、#13（写侧轮转） |
| C | `Subscriptions.kt`、`SubscriptionsPage.kt` | #6、#7、#8、#9（订阅侧）、#10、#11 |
| D | `SystemProxy.kt` | #17、#18、#20 |
| E | `Settings.kt`、`SettingsPage.kt`、`LogsPage.kt` | #14、#15、#13（读侧 tail） |
| F | `Backup.kt`、`ConfigFactory.kt`、`MihomoApi.kt` | #9（导入／配置侧）、#16、#19 |

## 跨棒契约（接口先定死，违背就编译失败，别各写各的）

- **#4 看门狗**：B 在 `CoreBridge` 加 `fun isAlive(): Boolean`（`process?.isAlive`
  为真，且 `version()` 探活成功才算活；process 为 null 时 false）。
  A 在 `Main.kt` 的 2 秒轮询里用它：连续 3 次失败（API 全空或 `!isAlive()`）
  即 `running=false`、首页／托盘显示“核心已退出”、调一次
  `SystemProxy.disable()` 清代理、状态文案写明原因；恢复连接后计数清零。
- **#5 孤儿核心**：B 在 `CoreBridge` 里做两件事——① 注册
  `Runtime.addShutdownHook { stop() }`（JVM 正常／异常退出兜底；被任务管理器
  杀仍无解，卡里写明）；② 提供 `fun isOrphanCoreRunning(): Boolean`
  （混合端口／控制器端口被占，且 `/version` 能通，且该进程不是本 App 的子进程）
  与 `fun stopOrphanCore(): Boolean`（按控制器端口找 PID 再杀，尽力而为，
  杀不掉返回 false 不撒谎）。A 在启动流程里调这两个函数：探到孤儿先弹确认
  （“检测到上次残留的核心进程，端口还被占着”［停止旧核心并继续］／［取消］），
  用户点了才杀，杀失败就把原因写进状态文案、不强行往下走。
- **#9 id 净化**：全仓统一一个口径——合法 id 只允许 `[A-Za-z0-9_-]+`。
  C 在 `Subscriptions.kt` 的 `profileFile()`／`load()`／`replaceAll()` 入口校验，
  非法 id 拒绝加载或重分配新 id；F 在 `Backup.kt` 的 `import()` 入口同样校验，
  非法直接整单拒绝；F 在 `ConfigFactory.kt` 把 `logLevel`／`coreMode` 限白名单
  （白名单值以代码里实际出现的为准，读码定，不在白名单回默认值）。
- **#13 日志轮转**：B 管写侧——`app.log` 超 5 MB 时重命名为 `app.log.1` 再新建
  （只留一份旧文件）；`core.log` 启动时若超 5 MB 先截断／轮转再追加。
  E 管读侧——`LogsPage.kt` 不再 `readLines()` 全量读，改 `RandomAccessFile`
  从尾部倒读，够 300 行即停。两边阈值都写 5 MB／300 行，别各定各的。

## 逐条迷你卡（改什么、根因、怎么验）

### A 棒 — Main.kt

- **#1 单实例**：根因 main() 无任何锁，第二个进程可并行启动、抢端口抢代理、
  各写同一份 settings.json。修法：启动时先抢命名 Mutex
  （`Global\TuxunDL-SingleInstance`，JNA／JNI 二选一，取实现时最稳的那种；
  抢不到就把已运行实例窗口唤到前台——唤醒走窗口消息／已运行实例监听，
  唤不醒也至少要做到“本进程直接退出”，不许两个实例并存）。验：双开第二次
  进程直接退出、第一个实例窗口弹到前台、只剩一个托盘图标。
- **#2 托盘丢失**：根因 Explorer 重启会清掉所有托盘图标，代码无重建监听，
  窗口隐藏后就再也回不来。修法：监听 Explorer 重启（TaskbarCreated 消息，
  或定时确认托盘图标仍在），丢了就重建托盘图标；#1 的重复启动唤醒是第二道
  兜底。验：任务管理器重启 Explorer 后托盘图标回来、点图标能开窗口。
- **#3 无全局异常处理**：根因 main() 全程无 try/catch，jpackage GUI 进程无
  控制台，启动失败静默消失，核心与代理留在原地。修法：main() 入口包
  try/catch＋`Thread.setDefaultUncaughtExceptionHandler`，异常写进 app.log
  并弹可见提示；`painterResource("tray-icon.png")` 失败时用程序生成的备用
  图标兜底，不许在加载图标那一步就死。验：人为制造启动异常（临时改坏配置
  再启动），应有日志＋弹窗，程序不静默消失。
- **#12 切页停采样**：根因唯一的 `TrafficHistory.add()` 活在首页 composable
  里，离开首页即 dispose，24h／7 天图系统性低估。修法：采样循环上移到
  `Main.kt` 顶层 composable（与托盘轮询同级，不随 selectedNav 卸载），
  首页只读 `TrafficHistory` 展示。验：连着代理切到设置页停 3 分钟再回首页，
  这 3 分钟的流量在图里有、不是空窗。
- **#4（UI 侧）**：见跨棒契约。另：轮询里 `api.totals()?.let{...}` 静默跳过
  的写法改掉——失败要计数，不要无声吞掉。

### B 棒 — CoreBridge.kt

- **#4（核心侧）**：根因 running=true 只设一次、永不复核，全仓无
  `process.isAlive` 检查。修法：加 `isAlive()`（见契约）。验：任务管理器
  杀掉 mihomo.exe 后 6 秒内首页变“核心已退出”、代理被清理。
- **#5（核心侧）**：见跨棒契约。`stop()` 本身不动调用点，只加兜底。
  验：正常退出／崩溃退出后端口释放、下次启动不走“忙端口”分支；任务管理器
  杀 App 后重进，孤儿核心能被探到并经确认杀掉。
- **#13（写侧）**：见跨棒契约。验：造一个超 5 MB 的 app.log 再启动，
  旧文件变成 app.log.1、新日志从空开始写。

### C 棒 — 订阅

- **#6 订阅文件非原子**：根因 load() 把一切解析错误静默成空列表，随后
  save() 就把空列表写回覆盖损坏文件。修法：load() 失败时返回失败而非空列表
  并提示用户；save() 先写临时文件再原子重命名；损坏的旧文件改名备份保留
  （如 `subscriptions.json.corrupt`），不许静默丢。验：手改坏
  subscriptions.json 再启动，订阅还在（或明确提示＋旧文件留着），
  不会一次启动就全丢。
- **#7 id 只有 32 位**：根因 `UUID.randomUUID().toString().take(8)`，撞 id
  会互相覆写配置、删一个删掉另一个。修法：用完整 UUID 做 id；load() 时
  检测重复 id 并重分配。验：新建 200 个订阅无重复 id；手造两个同 id 的
  订阅进文件，加载后自动重分配、不互相覆写。
- **#8 拉取无校验无上限**：根因 fetch() 不校验 scheme、BodyHandlers.ofString()
  无界读入、内容只认 `contains("proxies:")`。修法：拉取前校验 scheme 仅
  http/https 且 host 非空；限长读取（10 MB 上限，超限即失败）；拉取后用
  YAML 解析校验顶层含非空 proxies 列表（每项至少含 name／type／server
  关键字段），否则按“内容不像订阅配置”失败。验：ftp: 链接直接拒绝；
  含 proxies: 字样的错误页被拒绝；超大订阅不 OOM。
- **#9（订阅侧）**：见跨棒契约。修法另含：`replaceAll()`（备份恢复入口）
  同样校验。验：手写一个 id 含 `../` 的 subscriptions.json，加载时被拒绝
  或重分配，磁盘上不出现越界文件。
- **#10 “设为当前”会崩**：根因 activate() 假设 profiles/<id>.yaml 一定存在，
  备份恢复后的订阅重拉前根本没文件，copyTo 抛 FileNotFoundException 且调用点
  在 UI 回调里无 runCatching。修法：activate() 先检查文件存在，不存在则
  返回 Result／提示“请先更新该订阅”；调用点包 runCatching 并给用户提示。
  验：备份恢复后不更新直接点“设为当前”，弹提示、不崩溃。
- **#11 自动更新无异常保护**：根因 autoUpdateStale 内两次 readText() 裸调，
  抛异常直接跳出 map，save() 不执行。修法：该处包 runCatching，读失败按
  “非活跃”处理并继续下一条（与手动“更新全部”的口径一致）。验：删掉某订阅
  的 profile 文件后自动更新照常跑完其余订阅，不整体静默失败。

### D 棒 — SystemProxy.kt（#28 三处漏分支）

- **#17 改端口后残留认不出**：根因 disable() 与 pointsAtAppPort() 都用当前
  SettingsStore.mixedPort()，启用端口没随快照存下来。修法：快照结构体加
  `enabledPort: Int`；disable()／pointsAtAppPort() 的“残留”判定用该端口；
  无快照时放宽为同时查旧端口（至少查快照端口与当前端口两个）。验：7890 连
  接→崩溃→改 8080→重进，残留横幅出现、清理能清掉 7890 的残留。
- **#18 恢复前不比对**：根因 restoreSavedProxy() 不校验当前注册表值是否仍是
  本程序写的，就原样写回快照，会抹掉连接期间他人／用户的新改动。修法：
  disable() 恢复前先比对当前 ProxyServer／ProxyEnable 是否仍等于本程序写入值；
  若已被他人改动，只关“自己的”部分或直接不动并记日志／提示用户。验：连着
  TuxunDL 时手动改注册表代理再断开，手动改的值还在、不被悄悄抹掉。
- **#20 无快照分支删 ProxyOverride**：根因快照只放内存，崩溃即丢；无快照清理
  时无法区分残留 server 与用户原有 bypass 列表，一并删除。修法：无快照分支
  只删 ProxyServer（其值已确认为指向本程序死端口），不动 ProxyOverride。
  （快照落盘的方案与 1.7.14“不落盘”口径冲突，本批不做。）验：用户原有
  ProxyOverride="<local>;*.corp.com"，崩溃清理后该值还在。

### E 棒 — 设置与日志读侧

- **#14 设置页不可滚动**：根因根 Column 没有 verticalScroll，窗口默认约
  800×600 而内容约 850 行，底部“检查更新”“恢复默认设置”够不着。修法：根
  Column 加 `.verticalScroll(rememberScrollState())`（只这一处，别顺手重排
  设置页）。验：窗口缩到最小高度，滚到底能点到“检查更新”和“恢复默认设置”。
- **#15 settings.json 非原子**：根因 write() 直接 file.writeText(...)，损坏
  后静默归零、引导重弹。修法：写临时文件后原子移动覆盖；read() 解析失败时
  保留损坏文件副本并打日志，不静默当空。验：写盘中途杀进程，设置不归零；
  手改坏 settings.json，旧文件以副本形式留着、日志里有记录。
- **#13（读侧）**：见跨棒契约。验：core.log 造到 50 MB 再打开日志页，
  不卡死、后 300 行正常显示。

### F 棒 — 备份与配置

- **#9（导入／配置侧）**：见跨棒契约。修法另含：`BackupManager.import()` 除
  format==1 外，还要校验 id 字符集与 logLevel／coreMode 白名单；`ConfigFactory`
  逐行拼值处，非法值直接回默认值，不许把注入的顶层键写进配置。验：备份文件里
  藏 `log-level: info\ndns: ...` 注入，导入后配置里没有多出来的 dns 键。
- **#16 导入无回滚**：根因 import() 先 replaceAll() 删旧订阅、后 restore()，
  两步之间抛异常即丢一半数据。修法：导入前先自动导出一份当前状态快照到
  backups/；恢复改为“先写临时文件、校验通过后再替换”，失败则原样不动。
  验：故意造一个中途失败的备份文件导入，现有订阅与设置原样不动、快照文件在。
- **#19 配置不洗 secret、不强制 tun**：根因 build() 只覆盖 5 个顶层键，不处理
  订阅自带的 external-controller-secret／secret，也不强制已存在的 tun: 块；
  MihomoApi 全程不发 Authorization 头，订阅带 secret 时全部 API 回 401 被误诊
  为启动失败。修法（二选一，取实现时更稳的那种，卡里写死选了哪种）：① build()
  强制删除订阅的 secret（或覆盖掉）；② 把订阅的 secret 传给 MihomoApi 发
  `Authorization: Bearer`。TUN 开时强制 tun.enable=true／stack=system，关时
  强制删除或 enable=false。验：订阅自带 secret 时 API 照常通、不报超时；
  TUN 开关与订阅自带的 tun: 块打架时，以开关为准。

## 不做的事（写死在这里，别顺手扩）

- 中／低／待核实 54＋34＋10 条不在本批；#34／#35（#28 另两处漏分支）是中危，
  不在本批。
- 超级大更改（改名、换包名、删数据、换后端、动已发布版本、花钱）一律先记下来
  别动手，等总控问用户。本批 20 条里目前没看到这一类，真撞上了按这条办。
- 不建 tag、不 dispatch、不发 release——发版那步留给主代理。
- 备份快照、损坏文件副本、日志轮转的旧文件，都只留一份，不许无限攒。
