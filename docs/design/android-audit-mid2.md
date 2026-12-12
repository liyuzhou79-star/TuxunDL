# 安卓审计中危第二批（1.7.28）设计卡

基线：main 1fcb0435（1.7.27 中危第一批 29 条已修）。本批 27 条：Tor #52–#60、隐私/备份 #61–#65/#67–#72、核心余 #37–#39/#42/#47–#50。修完中危余 51（UI #73–#96、国际化 #97–#100、补扫 #176–#197）。#66 已在第一批修，本批不含。

分棒（文件不重叠并行）：
- A Tor：`app/src/tor/**`（含 TorLocalStore，#59/#71 网桥加密归 A）
- B 隐私/备份：DialerReceiver、Broadcasts、Backup/BackupActivity、ProfileWorker/KillSwitchNotification、Widget/Tile、PrivacyCleanup、AgeKeyStore/ProfileManager/PropertiesActivity、MorePrivacyScreen 摘要
- C 核心余：service 通知/看门狗/应用列表模块、CustomDns、Go connectivity、TrafficSampler、MainActivity 测速、Remote.kt
- 新字符串：各棒报 key+中文原文，总控收尾统一加 7 语言（Tor 新文案走字符串资源，不再写死中文）。

## A Tor #52–#60

- #52 状态诚实：Duck 栏与「已连接」文案只在 phase==ACTIVE 放行；bootstrap 100% 未 ACTIVE 时文案写「已连通，正在验证出口/切换出口」，egress FAILED 写失败。exitResult 显示到页面状态行下方；IsTor=false 时降级文案「出口未确认经 Tor」且不写 exitIp。UI：状态行文字随 phase 切换（现有布局内加一行小字，不新增页面），Duck 栏禁用态保持现有锁卡样式。
- #53 stop 兜底：destroy 后 waitFor 2 秒，仍活 destroyForcibly+waitFor，日志写结果（真杀掉/强杀/仍残留）。
- #54 stop 可等待：TorManager.stop 改挂起（或提供 suspend stopAndWait），exitTorMode/disconnect 等进程确认退出后才置 OFF；期间按钮禁用防重复点（现有 phase 驱动）。
- #55 传输代理校验：controller.start 后立即校验 port 1..65535，失败中止本次尝试并报「传输代理没起来」（字符串资源），不写 torrc 不起 tor。
- #56 重连参数生效：connect 前若 Tor 在跑且 mode/桥与新参数不同、或正在关停，先等停完再按新参数启动；同参数才复用。UI 提示「正在按新设置重启 Tor」。
- #57 过期会话守卫：await 失败/verify 失败/ensureTunnel 失败三分支的 disarm+stop 全部进 sid==connectSession 守卫。
- #58 心跳+复核：心跳线程带 sessionId，退出只删自己会话心跳文件；ACTIVE 期间周期（如 10 秒）复核标记存在+Tor 存活，不符置 INTERRUPTED 并页面提示（状态行错误色文案，复用现有样式）。
- #59 网桥加密：TorLocalStore 改 EncryptedSharedPreferences（复用 AgeKeyStore 同款 master key 做法，API<23 回落明文并注明边界），旧明文迁移后删除；torrc 停 Tor 后删除。清痕迹覆盖 tor 目录归 B 棒 #68 调用（A 提供可清路径说明即可，B 实现删除）。
- #60 Duck 浏览器：onRelease stopLoading+destroy 后再清 ProxyController 覆盖；关闭时清 Cookie/缓存/DOM 存储；离开 Tor 页（Activity onDestroy）清覆盖。顺序：先停页面再清代理，杜绝直连窗口。

影响面：Tor 全流程状态机；#54 改 stop 签名须查全部调用点。真机重点：断开立刻重连、换桥重连、Duck 关闭后其他 WebView。

## B 隐私/备份 #61–#65、#67–#72

- #61 拨号码：onReceive 先验 action==SECRET_CODE 否则丢弃；失败计数+限速（连续失败递增冷却，持久化）；设置页摘要不再明文显示当前码（改「已设置自定义恢复码/默认恢复码」）。UI：摘要文案变化，无新控件。
- #62 广播接收器：register 传 Permissions.RECEIVE_SELF_BROADCASTS；UUID runCatching；registered 置位/复位补齐。
- #63 规则恢复映射：恢复时旧 key→新 UUID 映射（source 匹配已有、create 返回匹配新建），规则写新 UUID 名；导出排除 *.status.json 只收 <uuid>.json。
- #64 warning 字段：明文 JSON 真加 warning（中英双语一句）；自动备份内容同样带 warning。
- #65 自动备份保留：写新份时只保留最近 2 份删更早（Backup.kt 内实现，MainActivity 调用点不动）。
- #67 隐藏通知细节全覆盖：开关开时 ProfileWorker 通知隐订阅名+VISIBILITY_SECRET；KillSwitch 通知降 PRIVATE（告警仍高重要性，锁屏不显原因细节）；小部件/磁贴改显示应用名。开关关保持现状。
- #68 清记录扩围：新增「自动备份」类别（默认不勾、注明含订阅链接）+ WebView 数据（Cookie/缓存/存储）+ 小部件缓存（UiStore 节点名/速率）+ tor 数据目录（桥存储除外？桥是用户配置不清，torrc/缓存清）。UI：对话框多一行勾选，沿用现有样式，默认不勾。
- #69 Age 密钥防误删：AgeKeyStore 区分「读不到（异常）」与「确认为空」；读失败时属性页禁用密钥字段+提示，patch 不碰密钥条目（null 且条目存在且来源不明时保留）。
- #70 导入预览：恢复前弹预览对话框（订阅名+host 列表、将覆盖项清单：DNS/规则/服务设置/收藏），确认才执行；active 切换单独勾选（默认勾）。UI：M3E AlertDialog，列表可滚动、长 host 截断省略，取消零副作用。加密备份输密码后同样走预览。
- #71 凭证明文面：网桥加密归 A（#59）；订阅 source 挪加密存储——评估 Room 列加密迁移风险，若做：source 列存密文+EncryptedSharedPreferences 持密钥（API23+），迁移一次性、失败回落明文并记录；config.yaml 无法加密，在更多隐私页加一行如实边界说明（字符串资源）。做不到 source 加密须在汇报明说残余，不许假装修了。
- #72 备份带隐私设置：导出加 privacy 段（防截屏/隐藏通知/订阅走代理/DNS 防泄漏/断网保护/备份加密/剪贴板清除/日志保留期/不记流量/隐藏图标开关；恢复码与应用锁除外），恢复时应用并在结果页注明；旧备份无此段照常恢复。注意 DNS 防泄漏/断网保护恢复后须走各自 enable 路径而非只写开关位，避免开关与实际脱钩。

影响面：备份格式向后兼容（新字段可选）；#70 改导入流程；#67 通知文案。真机重点：换机式恢复（删订阅后恢复看规则生效）、导入预览取消无副作用、隐藏通知开时更新通知/小部件。

## C 核心余 #37–#39、#42、#47–#50

- #37 动态通知：ticker 降 3 秒、数值不变跳过 notify、update 包 try/catch 记日志不杀模块。
- #38 Tor 看门狗：仅 Tor 武装（标记存在）时轮询，解除后停；间隔 5 秒保持但未武装零唤醒；disarm 前确认心跳确实过期。
- #39 应用列表：装/卸广播后 1 秒内刷新（防抖合并连发），reload try/catch 失败延迟重试一次。
- #42 流式 dns 段：支持 `dns: {...}` 流式改写（解析 flow map、替换 nameserver/fallback、写回保持流式或转块式均可，须保其他键不丢）；做不到完整保真则至少 nameserver/fallback 两键可改且其余键原样保留。本地模拟 0/2/4 缩进+流式各一例。
- #47 测速并发：Go connectivity 自定义 URL 整组并发限 15（信号量），HealthCheckAll 限流并等待完成，总超时兜底。
- #48 质量探测：只测当前节点（healthCheckProxy），失败重试一次；Proxy.delay 带时间戳，界面过期（如 >60 秒）标旧（延迟文字变灰或加「旧」标记，沿用现有延迟颜色体系）。
- #49 测全部：每组独立超时（如 15 秒），超时记失败继续下一组，不串行卡死。
- #50 Remote 重试：DeadObject 限 3 次+短退避（300/600ms），超限抛错给界面现有错误路径。

影响面：#42 动注入逻辑须防回归（块式路径不变）；#48 改 Proxy 模型字段注意序列化兼容。真机重点：流式 dns 订阅自定义 DNS 生效、测全部大订阅不卡、通知刷新不冻结。

## 收尾（总控）

版号 1.7.28/107028；CHANGELOG 拉远端最新，顶部加 ## 1.7.28（不带「已发布」）、1.7.27 补「（已发布）」；release-notes-v1.7.28.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2；新字符串 7 语言齐。推 main+CI 绿停，发版主代理。
