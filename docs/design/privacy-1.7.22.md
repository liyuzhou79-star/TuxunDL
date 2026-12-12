# 隐私扩容 1.7.22 迷你设计卡（DNS 防泄漏＋订阅更新走代理）

- 日期：2026-12-12
- 上位卡：docs/design/privacy-expansion.md 第 1、3 节＋冲突总表，本卡只定本版细节。
- 范围：DNS 防泄漏（设置页隐私栏直显＋更多隐私页防泄漏组）、订阅更新走代理
  （更多隐私页防泄漏组）。断网保护行本版不放（1.7.23），不留死开关。
  直显顺序：隐藏图标 → 恢复码 → 应用锁 → 指纹解锁（条件）→ DNS 防泄漏 →
  IPv6 → 更多隐私入口。更多页防泄漏组顺序：DNS 防泄漏 → 订阅更新走代理 →
  允许局域网 → IPv6 → 流量嗅探。

## UI / 交互 / 动画

- 两行都用 1.7.21 抽出的 SettingsSwitchCard（TuxunCard＋左图标＋标题＋
  副标题＋右 TuxunSwitch），整行可点切换，触感沿用现有设置行口径。
  图标复用 design 模块已有 ic_baseline（dns 类／sync 或 cloud_download 类），
  缺图按 Material Symbols 官方路径补 24dp 矢量、同命名。
- 条件副标题（自定义 DNS 接管／当前订阅未生效／已被手动改动）用
  AnimatedVisibility 纵向展开＋淡入（官方 expandVertically＋fade），不跳版。
- 拨动结果 Snackbar 一句话（下次连接生效／已恢复原 DNS 设置）；
  未连接手动更新弹窗用 M3 AlertDialog，主按钮文案写清后果。
- 两页单滚到底（现有 verticalScroll 不动），长副标题换行不截断。
- 状态同源：每开关一个存储键，设置页与更多页读写同键，返回 onResume 重读。

## 1. DNS 防泄漏（默认关）

- 存储：UiStore 新键 privacy_dns_anti_leak（布尔）；开启前 override DNS 区
  被预设改动字段的快照存 UiStore（JSON 字符串键 privacy_dns_anti_leak_snapshot）。
- 开启：往 override store DNS 区写预设——dns.enable=true、
  enhanced-mode=fake-ip、respect-rules=true、nameserver/fallback 换 DoH 列表
  （https://dns.alidns.com/dns-query、https://doh.pub/dns-query，
  fallback 另加 https://dns.google/dns-query），proxy-server-nameserver
  保留直连解析节点域名（防死循环）；同时打开 ServiceStore.dnsHijacking。
  自定义 DNS 开时不写 nameserver/fallback（服务器列表归它），副标题追加
  「服务器列表由自定义 DNS 接管」。
- 关闭：按快照恢复开启前字段并清快照；dnsHijacking 恢复开启前值
  （快照一并记）。
- 手动改动判定：覆写页保存 DNS 区时，若防泄漏开着且被预设字段与预设值
  不一致 → 自动关开关、快照作废、副标题提示已被手动改动，
  不出现开关显示开、实际值已改的假状态。
- flow 式 dns:{...} 订阅：沿用 CustomDns 状态边车机制，行内显示
  「当前订阅未生效」警告态，不假装生效。
- IPv6：预设不改 v6 字段，fake-ip 的 IPv6 跟随现有 IPv6 开关。
- override 未加载完时行禁用（同允许局域网等三项口径）；下次连接生效，
  副标题写明。

## 2. 订阅更新走代理（默认关）

- 存储：新键 privacy_fetch_via_proxy，两进程同源（ServiceStore /
  MultiProcessPreference 路径，同通知隐藏口径），:background 可读。
- 拉取：核心 fetch 增加可选代理参数，Go 侧 openUrl 支持经
  http://127.0.0.1:<mixedPort> 拨号；mixedPort 从 override store 读当前值，
  不写死 7890。覆盖手动更新、自动更新、首次添加、备份恢复重建。
- 未连接手动更新/首次添加：M3 AlertDialog 二选一——「先连接代理」
  （跳首页连接、更新取消）／「仍直连更新一次」（只这一次、不改开关、
  不提供记住选择）。绝不静默直连。
- 自动更新（ProfileWorker）：未连接时推迟，记待更新标记，连接成功后补拉；
  不直连、不报错打扰；订阅页该订阅显示「等连接后更新」小字。
- 备份恢复：开关开且未连接时整个恢复先提示一次，选直连则本次恢复全程
  直连，不逐个弹窗。
- 目标 host 是私网 IP：自动直连并在结果注明（局域网地址不暴露给运营商）。

## 字符串

- 总卡清单中本版对应串（privacy_dns_anti_leak*、privacy_fetch_*、
  privacy_next_connection 等）7 语言齐（zh/zh-TW/en/ja/ko/ru/vi），
  副标题只写功能是干啥的。

## 收尾

- 版号 1.7.22/107022；CHANGELOG 顶部 ## 1.7.22 入口（不带「已发布」）、
  1.7.21 入口补「（已发布）」；release-notes-v1.7.22.md 公开文风简体中文，
  下载节桌面 Win 先写 1.6.20（发版时主代理核对）。
- 推 main＋CI 绿停发版前；tag/release/挂包主代理做。
