# Win 1.6.21 低危第二组迷你设计卡（订阅／备份／存储 10 条）

- 基线：远端 main `a510b2b7c24d`（2026-12-12 13:50 拉取核实，行号以此为准）。
- 条目：#83 #84 #88 #90 #98 #99 #100 #104 #105 #106（最小动作）。
  #105／#106 的 DPAPI 加密存储是大改，等用户定，本组只做警告与说明文案。
- 不动依赖、不碰 verification-metadata.xml（1.6.19 起 strict 校验）。
- 三棒并行，文件集互不重叠：
  A = Subscriptions.kt；B = SubscriptionsPage.kt＋Onboarding.kt；
  C = Backup.kt＋SettingsPage.kt。收尾（版号／CHANGELOG／release-notes）总控做。

## 跨棒接口（先定死）

- #90 活跃判定口径全在 A 棒内部：`isActive(sub)`／`active()` 签名不变，
  B 棒与 Main.kt 调用处零改动。
- #88／#105 警告文案由 A 棒提供纯函数
  `internal fun subscriptionUrlWarning(raw: String): String?`
  （Subscriptions.kt 顶层，紧挨 normalizedSubscriptionUrl）：
  http 明文、私网／回环／链路本地字面 IP、localhost 时返回一句中文警告，
  否则 null。B 棒在订阅页添加表单与引导第 3 步的链接输入框下显示，
  不拦截提交（警告可放行，局域网自建订阅不误伤）。
- #88 硬拒只在 A 棒拉取校验里：回环 host＋9090 端口（本机控制器默认端口）
  直接拒绝拉取并明说。控制器端口被占用时会换端口、getter 未公开，
  非 9090 的回环靠警告兜底，卡里记明此边界。

## 逐条

### A 棒 Subscriptions.kt

- #83 拉取写盘非原子：fetchOnce 里 `profileFile(sub).writeText(body)`（:418）
  改 tmp＋Files.move 原子替换（照 saveLocked 的 ATOMIC_MOVE＋退回普通 move
  写法抽一个文件内小 helper）。自动＋手动并发拉同一订阅不再撕裂文件。
- #84 parseUserInfo 无钳制（:694）：used／total coerceAtLeast(0)，
  expire 钳到 0..4102444800（2100-01-01）；total 钳后 ≤0 视为无可用信息
  返回 null（与现行「无 total 返回 null」口径一致）。
- #88 私网拦截：validatedSubscriptionUri（:317）加回环＋9090 硬拒；
  新增 subscriptionUrlWarning（见跨棒接口）。host 分类只看字面量
  （localhost、127/8、::1、10/8、172.16/12、192.168/16、169.254/16、
  fe80::/10、fc00::/7、0.0.0.0），不做 DNS 解析——域名解析到私网的
  情况拦不住，记明边界。
- #90 当前订阅 id 持久化：数据目录加 `current-subscription-id.txt`。
  activate 成功写 id；delete 删的是当前则清文件（现行清 current.yaml
  逻辑保留）；replaceAll 后 id 不在新列表则清文件。
  isActive／active 先认 id（id 在列表里即准，不再全文比对）；
  无 id 文件时退回现行内容比对，比中则顺手把 id 写下来（老用户迁移）。
  autoUpdateStale 的 wasActive 改走 isActive(sub)，删掉内联全文比对。
  效果：手动更新当前订阅后 current.yaml 还是旧拷贝时，当前标记不再
  因为内容对不上而消失；两条订阅内容相同时不再认错人。

### B 棒 SubscriptionsPage.kt＋Onboarding.kt

- #83 整页 busy 锁：单个 `busy`（:133）拆成 `busyIds: Set<String>`
  （逐卡）＋添加表单自己的 addingBusy。单卡更新／启用／删除只锁该卡，
  「更新全部」把全部 id 放进 busyIds。置顶不锁（纯本地排序）。
- #84 显示钳制：到期时间显示（:520-526）expireAt 只在
  1..4102444800 内才格式化，`expireAt * 1000` 不再溢出成负日期。
- #105／#88 警告显示：添加表单链接框下、引导第 3 步链接框下，
  subscriptionUrlWarning(url) 非空时以警告色小字显示，不拦截。
- #98 引导拒绝残留：引导期间新建的订阅 id 记在内存里；
  回到免责步点「不同意，退出」时，先把这批订阅删掉
  （SubscriptionStore.delete 逐条＋save，当前订阅的 current.yaml
  由 delete 一并清）再 onExit。正常路径（没加过订阅就拒绝）零改动。

### C 棒 Backup.kt＋SettingsPage.kt

- #99 导入校验补 url／name：import 校验段（:72-88）每条订阅
  url、name 任一为空白即整单拒绝，文案照现有 id 非法的口径，
  在碰现有数据之前。
- #100 导入大小上限：readText 前先查文件大小，超过 10 MB 整单拒绝
  并明说（与订阅拉取上限同数）；restoreSnapshot 读内部快照同样设防。
- #104 检查更新防并发：SettingsPage 检查更新行加 updateChecking 状态，
  检查中点击无效、文案显「检查中…」，结束（成功／失败）必复位。
- #106 profiles 明文说明：设置页数据备份区说明补一句——订阅配置文件
  明文存在数据文件夹的 profiles 里、含节点凭证，数据文件夹别整包
  发给别人。只改文案；DPAPI 等用户定。

## 验证

- CI 三端＋Preview 全绿（strict 校验下不动依赖应无感）。
- 各棒逻辑能复刻的本地复刻（host 分类、钳制、id 判定）。
- 真机待验：并发更新同一订阅文件不坏；更新当前订阅后当前标记不丢；
  添加 http／192.168 链接出现警告但能加；127.0.0.1:9090 链接拉取被拒；
  引导加订阅后退回拒绝、订阅被清；导入空 url 备份被整单拒绝；
  导入超大文件被拒；连点检查更新只跑一次。
