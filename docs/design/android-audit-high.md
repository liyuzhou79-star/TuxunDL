# Android 1.7.26 设计卡：360 审计高危 15 条

基线 1.7.25（529381f2）。审计表：~/workspace/your_files/TuxunDL-Android-1.7.25-代码检查表.md 高危节。
总原则：隐私十项、国内直连、断网保护的既有行为边界不许修坏；每条修法只动审计指出的面；新字符串 7 语言齐（统一由安全棒加，服务/Tor 棒不碰 strings 文件，避免并行推送互相覆盖）。

## A 棒：服务核心 + Go（#1–#8）

文件面：service/**、core Go 的 config/app（tor.go 除外，归 B 棒）。

- **#1 注入缩进**：CnDirect 与 CustomRules 注入前探测 rules 首条目缩进（同 CustomDns 学缩进的做法），按探测值生成注入块，探测不到用 2 空格。本地模拟 0/2/4 三种缩进验证 YAML 合法且规则不丢。已写坏的 imported/config.yaml：注入逻辑每次加载重写注入块，缩进修好后旧坏块被新块替换即自愈（验证标记块替换路径确实覆盖旧块）。
- **#2 旧 runtime 清理**：ClashRuntime.block() 返回前 join 全部模块 job（带超时，如 5s，超时记日志放行），join 完成才 Clash.reset() 并释放 globalLock。这样旧模块 finally 不可能落到新一轮。requestStop/清 DNS 若能低成本带轮次标识则加，作为第二道；join 是主修法。
- **#3 加载超时迟到 Apply**：Go 侧 load 加代次号：每次 Load 递增代次，reset 与 Kotlin 超时使当前代次失效，ApplyConfig 前校验代次仍是最新，迟到结果丢弃。Kotlin 超时路径要能通知 Go 失效（按现有 JNI 模式加一个轻量入口，或复用 reset 语义——先看现有面再定，卡里记录选择）。load/fetch/reset 之间加互斥，避免并发 Apply。
- **#4 黑洞裸奔窗口**：enterBlackhole 先 buildTunBuilder().establish() 建黑洞（同 VpnService 新接口原子替换旧接口），成功后再停核心 TUN；establish 失败走现有告警路径。outcome 完成时机与旧 runtime 清理的并发一并理顺（进黑洞不与 tun.close()/reset 抢）。断网保护其余语义不变：手动停永不进黑洞、onRevoke 不抢、恢复原子换接口。
- **#5 Go map 并发**：installedAppsUid 改 sync.RWMutex 保护或 atomic.Value 整体替换，二选一写明。
- **#6 订阅非原子替换**：apply/update 拷贝到同目录临时名，成功后 rename 原子替换 imported/<uuid>，失败保留旧目录；ConfigurationModule 读 importedDir 与 ProfileProcessor 共用同一把 profile 锁（锁对象放共享处），加载不再读到半拷贝文件。
- **#7 拉取大小上限**：fetch.go 边下边累计，config 上限 32MB、provider 上限 64MB，超限断开并删临时文件、返回明确错误；Content-Length 预检能加则加。
- **#8 DNS 防泄漏假生效**：防泄漏开时，DNS 服务器目的地不得命中国内直连。首选修法：CnDirect 注入时接受「DNS 例外清单」（自定义 DNS 的 IP/主机 + 预设 DoH 主机），在国内直连块之前注入例外规则把这些目的地送代理（目标组先核实 mihomo GLOBAL 在规则模式下的语义与本 App 的默认值，确认不会把 DNS 送去 DIRECT 才用）；若核实发现 GLOBAL 语义不可靠，退而求其次：防泄漏开关在自定义明文 DNS 激活时副标题明示「明文 DNS 将直连」（字符串报总控在收尾加），并在汇报里写明为何没做例外规则。不许只改文案了事而不核实。

## B 棒：Tor（#9–#13）

文件面：app/src/tor/**、core Go tor.go。不碰 strings 文件；需要新文案时复用现有字符串或报总控。

- **#9 假报已切 Tor**：confirmTorMode 确认条件改为三者齐：标记已 armed、GLOBAL 组只含 TUXUN-TOR、Tor 进程存活。查 GLOBAL 组走现有 Clash 查询面；查不到按未确认处理（超时走现有失败路径），不许退回只看 mode。
- **#10 切换途中 Tor 死**：onUnexpectedExit 在 STARTING/VERIFYING/ARMING/ACTIVE 全处理（走现有失败/回滚路径）；置 ACTIVE 前复查 TorManager.running && bootstrap>=100，不满足不置 ACTIVE。
- **#11 Tor DNS**：patchTorEgress armed 时同时改写 DNS：启用 DNS、nameserver 换成 DoH（https）、去掉 system:// 与明文默认、respect-rules=true 使 DNS 拨号走 GLOBAL（=TUXUN-TOR）；fake-ip 保留。disarm 后恢复原样（走现有标记/重载机制，不新增持久化）。torrc 是否加 DNSPort 由 B 棒核实后决定，Go 侧改写是主修法。抓包回归真机做，代码侧保证改写面完整并写明覆盖哪几类查询。
- **#12 控制口认证**：torrc 改 CookieAuthentication 1，控制口连接读 cookie 文件做 AUTHENTICATE；SOCKS/HTTP/控制口改随机空闲端口（端口如何传到 Go patchTorEgress 先核实现有接线；若 SOCKS 端口接线改动面过大，至少控制口 cookie+随机、SOCKS/HTTP 随机尽力，未做到的在汇报里直说卡在哪）。
- **#13 三跳 IP 外发**：守卫/中间跳不再查定位（UI 无定位时显示什么先核实，不许留空白崩溃）；出口只查一家且只用 https（去掉明文 ip-api）。不新增开关。

## C 棒：安全面 + 全部新字符串（#14、#15）

文件面：app AndroidManifest、ExternalControl 相关、AppLock 相关、全部 strings.xml（7 语言）。

- **#14 对外控制入口**：START/STOP/TOGGLE 挂 signature 级自定义权限（先核实小部件/快捷方式发送方是同签名 PendingIntent，不受影响）；install-config 独立入口（拆 activity 或同 activity 按 action 分流，二选一写明），打开先弹窗显示完整订阅地址与名称，用户确认后才建；两条入口都先查应用锁，锁着拒绝执行。弹窗 UI 用 M3E 官方组件，状态：地址/名称展示、确认/取消、锁着时直接拒绝无弹窗。
- **#15 应用锁强度**：哈希改 PBKDF2（复用备份信封实现与迭代数口径），旧 SHA-256 哈希在成功解锁时迁移重哈希；失败次数持久化，递增冷却（5 次后 30 秒起翻倍，上限写明），冷却中解锁页显示剩余秒数、输入禁用（M3E 组件，字符串 7 语言）。秘密最短 4 位不改（不破坏存量用户），靠慢哈希+冷却补强度。

## 收尾（总控）

版号 1.7.26/107026；CHANGELOG 顶部加 ## 1.7.26（不带「已发布」），1.7.24/1.7.25 入口补「（已发布）」；release-notes-v1.7.26.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。推 main + CI 绿停，发版主代理做。

## D 棒：补扫新增高危（#174、#175，2026-12-12 并入本批，共 17 条）

文件面：core JNI bridge + 流量采样/解码处、app/build.gradle.kts。不碰 strings/service/Tor/AppLock。

- **#174 流量解码倒退虚增**：首选新增接口直接回两个原始 int64 累计值（Go→JNI→Kotlin），采样器与 MainScreen 解码处改用原始值，打包格式退役（旧接口若还有其他调用方，逐个核实迁移或保留但不再用于累计记账）。counterDelta 同时加合理性上限、小幅倒退按量化误差处理作第二道。本地用 Python 复算跨档点前后解码单调性验证。
- **#175 Geo 数据无校验直下**：downloadGeoFiles 钉死 meta-rules-dat 具体 release tag（不再用 latest），仓库内记四文件 SHA-256，构建时下载后校验、不符构建失败；任务声明 outputs 避免每次 assemble 重拉；clean 只删下载的 geo 文件、不再整删 src/main/assets。哈希必须来自真实下载的文件计算，不许编；拿不到真实哈希就停下汇报，不许先写占位哈希让 CI 红着。
