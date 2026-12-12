# 1.7.23 断网保护 Kill Switch（迷你设计卡）

总卡：`docs/design/privacy-expansion.md` 第 2 节＋冲突总表。本卡是本版落地细节，
与总卡不一致处逐条写明理由。独占一版，动服务生命周期。

## 现状核实（2026-12-12 对远端 main）

- 停止入口全部汇到一条：UI 电源键、磁贴、ProxyScheduler 定时、外部
  ACTION_STOP/TOGGLE_CLASH 都走 `stopClashService()` →
  `ACTION_CLASH_REQUEST_STOP` 广播 → `CloseModule`。这是唯一「用户请求停」信号。
- `TunService` 运行时：`tun.open()` 建 TUN 并 attach 核心，select 循环等
  close／config／network；首次配置加载失败（LoadFailed）或临界模块异常 →
  `tun.close()`＋`stopSelf()`，TUN 拆掉、流量直连——正是要堵的窗口。
- 重载失败不杀服务：旧配置继续跑（#7），流量仍走代理。
- `TunService` 没重写 `onRevoke`，`onStartCommand` 返回 super（非 STICKY）；
  `ClashService` 已是 START_STICKY。
- 通知：动态／静态两模块共用前台通知 id `nf_clash_status`；
  隐藏细节开关在 ServiceStore（跨进程）。
- allowBypass 开关在 NetworkSettingsScreen，读 ServiceStore.allowBypass；
  TunService 建 TUN 时 `if (store.allowBypass) allowBypass()`。

## 存储（与总卡一处偏差）

- 开关 `privacy_kill_switch` 放 **ServiceStore** 不是 UiStore：TunService 在
  :background 进程要读，UiStore 非跨进程。先例同 1.7.21 通知隐藏、
  1.7.22 订阅走代理，注释写明。
- 黑洞状态 ServiceStore：`kill_switch_blackhole`（布尔）＋
  `kill_switch_reason`（字符串，告警正文与首页横幅共用）。
- 系统 lockdown 记录 ServiceStore：`kill_switch_system_lockdown`（布尔，
  TunService 每次启动时 API 29+ `isLockdownEnabled` 写入，UI 只读展示）。

## 状态机（TunService 运行时重构为循环）

```
while (true) {
  if (黑洞标志已持久化 && 本轮是服务刚启动) → 直接进黑洞等待（不自动连）
  else 正常连接轮：tun.open() → select(close/config/network)
  退出原因判定：
    - CloseModule 事件（用户停）→ 清黑洞标志，正常停。永远不黑洞。
    - onRevoke（用户/系统收回 VPN）→ 清黑洞标志，正常停，绝不重建抢 VPN。
    - 首次 LoadFailed / 临界模块异常，且开关开、且 TUN 本轮成功建立过
      → 进黑洞。
    - tun.open() 本身失败（establish 被拒/startTun 失败，本轮从未连上）
      → 不黑洞（没有接口可守，且多半是别的 VPN 占着），照旧报错停。
    - 开关关 → 一切照旧。
  黑洞：Clash.stopTun/stopHttp → 用同一套路由/应用名单重新 establish
    一个 TUN，只持有 ParcelFileDescriptor 不 attach 核心（包进来没人读，
    即黑洞；DNS 同样进黑洞）→ 持久化标志+原因 → 前台通知换成告警
    （高重要性渠道、恢复连接/断开两个动作）→ 广播状态变化 → 等待：
    - 恢复连接：先广播触发配置重载（OVERRIDE_CHANGED），黑洞 TUN 继续守着；
      Loaded 到达才 tun.open() 原子替换接口并 attach、清标志、回正常轮；
      LoadFailed 则留在黑洞（更新原因、重发告警）。
    - 断开（通知动作/首页横幅/磁贴/UI 电源键，全部是用户停信号）
      → 清标志，关黑洞 fd，正常停。
}
```

- 黑洞 TUN 的 Builder 与正常 open 共用一份构造代码（地址/路由/访问控制/
  DNS/MTU/会话名），差别只有 attach 核心 vs 持有 fd；allowBypass 在
  开关开时永不调用（双保险，见下）。
- `onStartCommand` 改 START_STICKY（同 ClashService）：进程被系统杀后
  重启重连或进黑洞，不留直连窗口。用户手动停走 stopSelf，sticky 不复活。
- 开机：黑洞中 serviceRunning 保持 true → boot 标记文件在 →
  RestartReceiver 拉起 TunService → 读到黑洞标志直接重建黑洞 TUN 等用户。
  establish 若失败（权限被收回等）：保留标志、发告警通知、停服务，
  用户开 App 首页横幅仍在，可恢复/断开。
- 磁贴：黑洞中服务在跑、磁贴显示已连接，点按＝用户停＝断开黑洞，可接受。
- ClashService（关 VPN 的纯代理模式）：没有 TUN 可守，开关不生效；
  UI 副标题在 enableVpn 关时动态追加说明，不假装保护。

## 与总卡两处偏差（理由）

1. **重载失败不进黑洞**：总卡写「重载失败才触发」，但现有 #7 行为是旧配置
   继续跑、流量仍走代理、只 toast。此时切断网络是把能用的网弄断，
   且没有泄漏。只对「服务要死了」的死亡进黑洞。
2. **开关存 ServiceStore**：见上，跨进程先例。

## 冲突解法落实

- vs 手动断开：只有非用户请求的死亡进黑洞（上表逐个入口已核）。
- vs allowBypass：拨开断网保护即强制 `allowBypass=false`；
  NetworkSettingsScreen 该行在开关开时禁用＋副标题注明；
  关断网保护不自动恢复。Builder 再加一层 `&& !privacyKillSwitch`。
- vs 访问控制：黑洞沿用同一名单；AcceptSelected 时开关副标题动态追加
  「只保护走代理的应用」。
- vs 系统 lockdown：更多页开关行下入口行「去系统设置开启更强的保护」
  跳 `Settings.ACTION_VPN_SETTINGS`；记录到系统已开时副标题显示
  「已由系统保护」。确认弹窗正文诚实写 App 级、重启失效。
- vs 通知隐藏：黑洞告警不受影响（不带订阅名/流量，本来不泄漏）；
  动态/静态模块 render 前查黑洞标志，黑洞中不覆盖告警通知。
- vs 核心重启/切换订阅：正常重载不触发；重载失败旧配置继续（见偏差 1）。

## UI

- 设置页隐私栏：DNS 防泄漏行之后、IPv6 之前加断网保护行（照总卡顺序）。
- 更多页防泄漏组：DNS 行之后加断网保护行＋系统设置入口行。
- 两页共用 `KillSwitchSwitchRow`（同 DnsAntiLeakSwitchRow 路子）：
  拨开先弹 M3 AlertDialog 确认（后果写清）才真正开启并强制关 allowBypass；
  拨关立即关。黑洞中行副标题显示「断网保护中」。
  状态 onResume 重读（PrivacyResumeEffect），两页同源不打架。
- 首页横幅：MainScreen 顶部，黑洞标志为真时 AnimatedVisibility 展开
  错误色卡：标题「断网保护中」＋正文＋「恢复连接」「断开」两按钮。
  状态来源：onResume 读 ServiceStore＋监听状态变化广播。
- 图标：复用 `ic_baseline_shield`（更多隐私入口已用）或 block 类；
  实现时核 design 已有图标，能复用不新画。
- 动画：开关官方动画、条件行 expandVertically+fade、弹窗 M3 AlertDialog，
  与 1.7.21/22 一致；整页 verticalScroll 不动。

## 字符串

- app（7 语言）：总卡清单 8 条（privacy_kill_switch、_summary、
  _confirm_title、_confirm_body、_active、_active_body、_recover、
  _system、_system_on 共 9 条）＋清单外 4 条：
  `privacy_kill_switch_disconnect` 断开、
  `privacy_kill_switch_allow_bypass_note` 断网保护开启时不可用、
  `privacy_kill_switch_selected_note` 只保护走代理的应用、
  `privacy_kill_switch_vpn_note` 需开启 VPN 模式才生效。
- service（8 目录含 zh-HK，同 privacy_notification_connected 口径）：
  `privacy_kill_switch_active`、`privacy_kill_switch_active_body`、
  `privacy_kill_switch_recover`、`privacy_kill_switch_disconnect`、
  告警渠道名 `privacy_kill_switch_channel`。

## 分工（文件集不重叠）

- A 服务核心：ServiceStore、Intents、TunService 状态机、黑洞通知＋
  动作接收器（service manifest）、动态/静态通知模块守卫、service ids。
- B 设置 UI：SettingsScreen、MorePrivacyScreen、NetworkSettingsScreen、
  app 字符串 7 语言。
- C 首页横幅＋service 字符串 8 目录。
- 收尾：版号 1.7.23/107023、CHANGELOG（翻 1.7.22 已发布）、
  release-notes（Win 先写 1.6.22）。

## 真机待验

1. 开断网保护→确认弹窗→allowBypass 被强制关、网络页该行禁用注明；
   关断网保护 allowBypass 不自动恢复。
2. 连着把配置弄坏/首次加载失败→断网＋高优先级告警通知（带恢复/断开），
   浏览器打不开任何站；点恢复连接→通；再触发一次点断开→正常直连。
3. 手动断开（电源键/磁贴）→正常直连，绝不黑洞。
4. 黑洞中打开 App→首页横幅在，恢复/断开都管用；设置行显示保护中。
5. 黑洞中杀进程/重启手机→回来仍断网保护中（或横幅提示），不裸奔。
6. 通知隐藏开着时黑洞告警照常完整显示。
7. 系统 VPN 设置入口能跳；系统 lockdown 开时副标题显示已由系统保护。
8. AcceptSelected 模式副标题有「只保护走代理的应用」；纯代理模式有说明。
