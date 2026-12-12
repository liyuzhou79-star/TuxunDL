# Win 1.6.22 迷你设计卡（低危第三组：节点/规则/日志页＋控制器随机 secret）

- 基线：远端 main `60cf93008796`（2026-12-12 拉取复 grep，12 条结论全部仍成立）。
- 条目：#80、#81、#85（最小动作）、#86、#87、#89、#95、#97、#107（随机 secret）、
  #111、#112、#113。出处：`docs/design/win-low-fixes-plan.md` 1.6.22 节。
- 不动依赖、不碰 verification-metadata.xml（strict 校验在，1.6.19 起）。
- 四棒并行，文件集互不重叠；每棒推前先拉远端该文件最新版再改（安卓线并行推 main，
  但只动 app/ 与根文件，desktop/ 文件只有本组在动；CHANGELOG 归总控收尾）。

## 逐条（根因 → 修法 → 怎么验）

### A 棒：MihomoApi.kt＋ConfigFactory.kt＋CoreBridge.kt

- **#80** MihomoApi.kt:286-290：无 GLOBAL 组时取第一个 Selector 当当前节点，
  可能报个毫不相干的组。修法：无 GLOBAL 就返回 null（界面已有空态），不猜。
  验：构造无 GLOBAL 的 /proxies 样本走解析，返回 null。
- **#81** MihomoApi.kt:560 closeConnection 的 id 未 URLEncoder（同文件 298/350/391
  都编码了）。修法：同款 encode＋`+`→`%20`。验：含空格/斜杠 id 的 URL 拼装正确。
- **#107 控制器随机 secret**（本组核心，契约如下）：
  - 现状：ConfigFactory.build() 删订阅 secret（#19 有意决定，只绑回环无鉴权）；
    MihomoApi 唯一构造点 CoreBridge.kt:533，实例存 `CoreBridge.api`。
  - 契约：CoreBridge 每次 start() 用 SecureRandom 生成 32 字节 hex secret，
    只存内存（字段），绝不落盘、绝不进任何日志（app.log/core.log/异常文案都不许带）。
    ConfigFactory.build() 新增参数 `controllerSecret: String = ""`：非空时在删掉
    订阅 secret 后 `overrideTopLevel(out, "secret", controllerSecret)` 写自己的；
    为空保持现状（兼容旧调用）。MihomoApi 构造新增 `secret: String = ""`，
    每个请求带 `Authorization: Bearer <secret>`（secret 空则不带）。
  - 探针：probeVersionSync 等所有直连控制器的地方都要带当前 secret；
    收到 401 视为「端口上有东西但不是我们的核心」（如上个会话残留的孤儿核心，
    secret 已换），走既有端口占用/孤儿确认路径，绝不能当空端口继续。
  - waitReady 的 client（533 行）用本次 secret 构造。
  - 验：本地复刻 build() 输出含 secret 行且订阅 secret 被替换；请求头拼装；
    grep 全 desktop 确认 secret 变量不进 log 调用。
- **#111** MihomoApi.kt:351、392 测速目标写死 gstatic generate_204 两处，
  大陆可能不可达导致测速全失败。修法：抽常量，失败时自动换备用地址重试一次
  （如 `http://connectivitycheck.gstatic.com/generate_204` 与
  `https://www.google.com/generate_204` 之外再加一个非 Google 的，
  具体选型 A 棒定并写注释理由）；两处共用同一逻辑不许复制两份。
  验：首选失败走备用路径的分支复刻。

### B 棒：NodesPage.kt＋RulesPage.kt

- **#85（最小动作）** RulesPage 只读、无注明。修法：页顶注明「规则由订阅提供，
  本页只读查看」，完整规则管理等用户定、不做。验：文案在位。
- **#86（节点＋规则部分）** 全仓无复制入口。修法：节点行、规则行加复制
  （节点名／规则文本），剪贴板走 AWT Toolkit
  （`Toolkit.getDefaultToolkit().systemClipboard`），复制成功要有可见反馈
  （行内短暂提示或页内状态文案，跟现有反馈样式走）。订阅链接复制归 D 棒。
  验：点击路径与反馈状态机复刻；无头环境剪贴板异常要吞掉并明说失败。
- **#87（节点部分）** NodesPage.kt:62 GROUP_TYPES 无 Relay，Relay 组不显示。
  修法：加入 "Relay"。排序切换归 D 棒。验：Relay 组样本能进列表。
- **#89** NodesPage.kt:616-630 测速 best==null 静默收尾。修法：else 分支明说
  「没有测通的节点」之类诚实文案。验：全失败样本出提示。

### C 棒：LogsPage.kt

- **#95** LogsPage.kt:316 logLineColor 纯子串匹配，域名含 error 染红。
  修法：结构化解析优先——`level=error/warning`（核心格式）与行首级别词
  （app 格式）先判，子串只作最后兜底且限定词边界。验：含 error 的域名行不红、
  真 level=error 行红，样本集复刻。
- **#97** LogsPage.kt:203-214 导出在点击回调同步 readText/writeText（大日志卡 UI），
  提示只给文件名；374 默认名无时间戳。修法：读写挪 IO 线程（协程/线程跟现有
  写法走），提示给完整路径，默认名带时间戳（如 tuxundl-app-20261212-1400.log）。
  验：导出路径拼装与线程切换代码核对。
- **#112** 导出前脱敏：password=／token=／secret=／订阅 URL 的 query 参数打码，
  导出按钮旁加一句警告「日志可能含订阅信息，分享前请检查」。app.log 写入点
  已核无敏感内容，core.log 内容代码层定不了，脱敏＋警告是先行处置，文案不夸大。
  验：脱敏样本集（各键值形态、URL query）复刻全过。
- **#113** LogsPage.kt:220 清空 runCatching 吞异常、无反馈。修法：成功/失败都明说，
  失败提示可能核心占用、先断开再清。验：失败分支文案在位。

### D 棒：SubscriptionsPage.kt

- **#86（订阅部分）** 订阅卡加「复制链接」，AWT Toolkit＋可见反馈，
  与 B 棒同款反馈样式（各自实现、不跨文件抽公共——文件集隔离优先，
  重复十来行可接受，注释标明）。
- **#87（排序部分）** SubscriptionsPage.kt:327 排序只有置顶。修法：加排序切换
  （置顶优先／名称／到期时间，选型 D 棒定，状态存哪跟现有页面状态走、
  不新增持久化键除非必要并说明）。验：三种排序样本复刻。

## 收尾（总控）

- Win 版号 1.6.21→1.6.22（desktop/build.gradle.kts else 分支＋注释、
  UpdateCheck.kt WINDOWS_VERSION；Linux 1.1.2／Mac 1.0.2 不动）。
- CHANGELOG 顶部加 `## Windows 1.6.22`（不带「已发布」），1.6.21 标题补「（已发布）」；
  推前拉远端最新、只加桌面入口。
- release-notes/release-notes-win-v1.6.22.md：公开文风简体中文，下载节照 1.6.21
  格式，安卓免费版先写 1.7.20（发版时主代理核对）。
- CI 三端绿停发版前。#73 签名、#85 完整规则管理、DPAPI 等用户拍板，不动手。
