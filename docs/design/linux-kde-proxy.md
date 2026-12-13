# Linux KDE 原生系统代理（1.1.3 → 1.1.4）

基线：main f4539e76，Linux 1.1.3。1.1.3 审计记账：KDE/XFCE 原生代理
未做，非 GNOME 桌面如实不支持＋首页横幅手动指引。本批补 KDE；
XFCE 查证后继续记账（见下）。铁律：只补缺口不改已定型样子；共用代码
平台分支隔离，不许破 Win/Mac/GNOME 路径，CI 三平台全绿才算完。

## 查证结论（动手前核过，不凭记忆）

- KDE 代理设置存 `~/.config/kioslaverc` 的 `[Proxy Settings]` 组，
  KDE 应用与 KIO 跟随它，Chromium/libproxy 也读它。键：`ProxyType`
  （0 无代理、1 手动、2 PAC、3 自动发现、4 环境变量）、`httpProxy` /
  `httpsProxy` / `ftpProxy`（值形如 `http://127.0.0.1:端口`）、
  `socksProxy`（`socks://127.0.0.1:端口`）、`NoProxyFor`
  （逗号分隔例外列表）。读写工具 `kreadconfig6`/`kwriteconfig6`
  （Plasma 6）、`kreadconfig5`/`kwriteconfig5`（Plasma 5），
  `--file kioslaverc --group "Proxy Settings" --key <键>`；
  删除键用 `kwriteconfig --delete`。写后发 D-Bus 信号让 KIO 重读：
  `org.kde.KIO.Scheduler.reparseSlaveConfiguration` 与
  `org.kde.kded{5,6}.reloadConfiguration`（尽力而为，失败不算失败）。
- XFCE 没有原生代理设置：设置管理器无代理对话框，xfconf 里没有
  官方代理键（任务里提的 `/Net/ProxyMode` 查无实据，无任何 XFCE
  组件读它）。写进去没人跟随，等于假报支持。所以 XFCE 继续如实
  不支持＋横幅手动指引，记账保留；GLib 应用读 GNOME schema 那条路
  1.1.3 已明确不走（保守口径不变，本批不翻案）。

## 桌面判定与分流

- `$XDG_CURRENT_DESKTOP` 冒号分词（小写比对）：GNOME 系判定原样
  不动；新增 KDE 判定——词元含 `kde` 或 `plasma`（Plasma 设
  `KDE`，个别发行版带 `plasma`），`$XDG_SESSION_DESKTOP` 同口径
  兜底。GNOME 系优先（两边都命中时维持 1.1.3 行为）。
- `isSupported()`（Linux）：GNOME 可用或 KDE 可用。
- `enable()`（Linux）：按桌面分流 enableGnome / enableKde；
  都不是返回 false，走既有横幅手动指引，不假报。
- `disable()`（Linux）：哪个后端有状态（本进程启用过、恢复待重试、
  落盘快照、残留指向本程序端口）就清哪个，两个都有就都清；
  都没有则按当前桌面走一遍无操作成功。跨桌面切换后清理旧桌面
  残留：后端可用性判定带桌面门，旧快照会保留并如实报失败，
  记账（与 GNOME 现行口径一致，不在本批放宽）。
- `pointsAtAppPort()`（Linux）：GNOME 与 KDE 两边都查，任一命中
  即残留；候选端口口径与 GNOME 相同（传入端口、本进程启用端口、
  无快照时 config.yaml 上次端口），改端口残留认得出。

## KDE 后端（与 GNOME 同口径）

- 可用性探针：KDE 桌面且 kreadconfig6/5 之一能跑通读 ProxyType；
  成功缓存整个进程，失败缓存 30 秒（同 GNOME）。工具版本选定后
  读写删都用同一代（6 优先），不混用。
- 快照：ProxyType、httpProxy、httpsProxy、ftpProxy、socksProxy、
  NoProxyFor 六键原值。键不存在时 kreadconfig 回空串，快照记空串，
  恢复时删键（回到不存在），不写空值冒充。读失败（工具跑不通）
  中止 enable，什么都不写（macOS 规则）。当前已是本程序残留
  （手动＋http 指向 127.0.0.1:本次端口）时快照记「代理原本关着」
  （六键全空），不把残留误认成用户设置。PAC 脚本地址等不写的键
  不快照不恢复，原样保留。
- 落盘：`kde-proxy-snapshot.json`（数据目录，0600，原子移动），
  含启用端口与写入的 NoProxyFor 值；崩溃后下次启动恢复。
  先落盘再写设置。
- 写入：http/https/ftp 写 `http://127.0.0.1:端口`，socks 写
  `socks://127.0.0.1:端口`，NoProxyFor 写「用户原例外 ∪
  localhost,127.0.0.1,::1」（不吞用户内网例外，与 GNOME 不碰
  ignore-hosts 同理），ProxyType=1 最后写，不让任何程序看到
  半成品手动配置。写后发重读信号。任一写失败：恢复快照，
  恢复干净丢快照、恢复失败留快照待 disable 重试（#35 口径）。
- 断开：只动本程序开的（本进程启用、待重试、或残留指向本程序
  端口）；恢复前核对六键仍是本程序写的值（ProxyType=1、四协议
  解析后回环＋启用端口、NoProxyFor 等于写入值），被人改过就
  原样留着、丢快照、报失败（#18 口径）。无快照的旧残留只把
  ProxyType 写 0，地址值留着（同 GNOME 无快照口径）。
- 文案同步：CoreBridge 横幅与日志、SettingsPage 系统代理维护
  说明与重置提示，改成「GNOME 系与 KDE 自动管理，XFCE 等其他
  桌面手动填写」；desktop/README 运行时助手补 kreadconfig/
  kwriteconfig。样子与交互不变，只改文字口径。

## 版号与收尾

editionVersion linuxBuild 分支 1.1.3→1.1.4（Win 1.6.23/Mac 1.0.3
零影响）。CHANGELOG 只加 Linux 1.1.4 入口（不翻已发布，发版后
由发版方翻），release-notes/release-notes-linux-v1.1.4.md 公开
文风简体中文，下载节安卓 1.7.43/Win 1.6.23/Linux 1.1.4/Mac 1.0.3。
停在发版前，CI 三平台绿。

## 记账

XFCE 原生代理（无官方键，等上游或用户拍板走 GLib schema）、
跨桌面切换清理旧残留、Plasma 登录时导出的代理环境变量不随
连接变化（已运行的终端程序仍看环境变量，设置页已有提醒）、
KDE 认证代理（本程序核心无凭据，不写 AuthMode 类键）、
TUN 核心 root 安装位置与 1.1.3 其余记账不变。无真 KDE 机，
全部待真机验。
