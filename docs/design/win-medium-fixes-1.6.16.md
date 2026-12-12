# Win 1.6.16 设计卡：中危第三组 #43–#54（订阅与节点）

基底：远端 main 6a585777（1.6.15 代码与收尾完成）。分组口径见
`docs/design/win-medium-fixes-1.6.14.md`。本组 12 条，两棒并行、文件集不重叠：

- A 棒：`Subscriptions.kt` + `SubscriptionsPage.kt`（#43、#44、#45 复核、#46、#53、#54）
- B 棒：`NodesPage.kt` + `RulesPage.kt` + `MihomoApi.kt`（#47–#52）

## A 棒

- **#43 添加订阅无校验无去重**：根因是添加入口只 trim 了 url、name 未 trim，
  不校验 scheme/格式、不比对已有 URL。改法：添加前 name/url 双 trim；URL 必须
  http/https 且能解析出 host，否则界面直接提示不入库；归一化（scheme/host
  小写、去默认端口、去尾斜杠）后与已有订阅比对，重复时提示并拒绝添加。
  验：notaurl、javascript:...、ftp:// 当场被拒；同一 URL 换大小写/尾斜杠
  再加被判重复。
- **#44 失败文案泄漏订阅 URL/token**：根因是失败提示回显异常 message，
  URI 解析类异常内含完整输入 URL。改法：失败提示只显示分类原因，永不回显
  原始异常信息与 URL；fetch 构造请求前先校验 URL 格式，非法返回固定文案。
  验：带 ?token= 的坏 URL 添加/更新失败，界面文案里无 URL、无 token 片段。
- **#45 内容校验只有 contains**：1.6.13 C 棒已加手写 YAML 结构校验器
  （Subscriptions.kt:317 附近，proxies 非空列表、每项含 name/type/server）。
  本组只复核：确认校验在 fetch 成功路径上真的生效、错误页（含 proxies:
  字样的 HTML）会被拒；若已修实，记录不改码。
- **#46 删除无确认、删活跃订阅留孤儿 current.yaml**：改法：删除加确认弹窗
  （写明订阅名）；删的是当前活跃订阅时，同步清掉 current.yaml 并清活跃
  标记，界面明说当前连接已失效/需重新选订阅连接，不留状态矛盾。
  验：点删除先弹窗、取消不动；删活跃订阅后 current.yaml 不存在、界面
  显示无当前订阅。
- **#53 拉取失败无重试**：改法：网络类失败（超时/连接失败）重试 2 次，
  退避 1s/3s；HTTP 4xx 与内容校验失败不重试。验：弱网抖动一次能自愈；
  404 不重试、直接失败。
- **#54 从未拉取的订阅永不自动更新**：根因 stale 条件要求 file.exists()。
  改法：stale = !file.exists() || now - updatedAt > maxAgeMs。验：备份恢复
  后无配置文件的订阅打开订阅页会自动补拉。

## B 棒

- **#47 节点切换无防抖无失败反馈**：改法：每组一个切换 Job，点击先取消
  旧的再发新的（最后点击者胜）；selectProxy 返回 false 显示“切换失败，
  请重试”；切换期间禁用该组点击。验：快速连点两个节点，最终选中最后
  点的；核心停着点切换有失败提示。
- **#48 延迟按名永久缓存**：改法：refresh()/订阅变化时清空 delays；
  或每条记时间戳、超 10 分钟按未测处理（排序同理）。二选一以改动小、
  行为清楚为准，卡外在小结里说明选了哪种。验：换订阅后同名节点不顶
  旧延迟。
- **#49 单节点测速无 in-flight 保护**：改法：每节点测速中标志，测速中
  显示“测速中…”并禁用重复点击；结果只采纳最新一次。验：连点同一节点
  只发一个请求，慢结果不覆盖新结果。
- **#50 全部测速不可取消、与单测并发写**：改法：共享测速 Job，全部测速
  期间禁用单测与选最快（或开始时取消它们）；加“取消”按钮；自动排序
  只在全部测速完成时触发。验：全部测速中途可取消；期间单测按钮不可点。
- **#51 空状态分不清核心未响应与真没有**：MihomoApi 已有 lastError
  （1.6.15 C 棒），UI 还没读。改法：节点页/规则页 refresh 后若结果为空
  且 api.lastError != null，显示“核心无响应，请检查连接”加重试按钮；
  真空才显示原空状态。验：核心没启动打开节点页看到无响应提示而非
  “没有节点”。
- **#52 jsonPrimitive 脏数据抛异常**：改法：NodesPage/RulesPage（及
  MihomoApi 里同款）全改 contentOrNull 安全取法，解析整段 runCatching，
  失败走 #51 错误态。验：now: null 之类脏条目不整页刷新失败。

## 收尾

- Win 版号 1.6.15 → 1.6.16（desktop/build.gradle.kts else 分支＋注释、
  UpdateCheck.kt WINDOWS_VERSION；Linux 1.1.2/Mac 1.0.2 不动）。
- CHANGELOG 顶部加 ## Windows 1.6.16 入口（不带「已发布」），1.6.14、
  1.6.15 两条入口标题末尾补「（已发布）」。
- release-notes/release-notes-win-v1.6.16.md（公开文风简体中文，下载节
  照 1.6.15 格式）。
- 推 main＋CI 三端绿停，发版由主代理做。
