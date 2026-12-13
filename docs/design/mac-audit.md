# Mac 版审计（1.0.2 → 1.0.3）

基线：main 3729b550，Mac 1.0.2（arm64、未签名未公证、TUN 不支持、无真机实测）。
对照 Win 365 审计表（118 条）与 Linux 审计（docs/design/linux-audit.md）：
共用修复 Mac 已受益的（自动连接上移、崩溃收尾、数据目录指针原子写、更新检查
分页、helper 超时、enable 回滚主体、例外列表不动）；未受益的集中在单实例、
代理失败横幅、改端口残留、快照落盘、敏感文件权限、自启状态真相这一批
Linux 刚修过的问题，外加 Mac 专属的网络服务选择、孤儿验身份、Dock 重开、
Cmd+Q 收尾、Gatekeeper 指引过期。

三棒并行审计合并去重后清单：高 8 / 中 20 / 低 14（另有待真机核实项记账）。
本批修高＋中，低危顺手修，修不完记账。铁律：只修毛病不改已定型样子；
共用代码改动不许破 Win/Linux（平台分支隔离，CI 三平台全绿才算完）；
签名/公证要花钱买证书，不做，只把放行指引写对。

## 高
1. Mac 无单实例：LaunchAgent 直启二进制、open -n、拷一份都能拉起第二进程，
   第二进程会把第一进程的核心当孤儿杀掉，还串写设置、污染代理快照。
   修：Linux 文件锁单实例扩到 Mac，第二启动写 bring-to-front.request 后退出。
2. 系统代理没接管也报「已连接」：enable 失败 Mac 只写日志（Linux 横幅、
   Win 回滚都没移植），非管理员账号/无可用服务时流量直连却报已连接，
   Mac 又不支持 TUN 无兜底。修：与 Linux 共用 lastStartWarning 横幅＋手动指引。
3. 代理只写进名为 Wi-Fi 的服务：有线/坞站/USB 热点上网时流量直连假连接，
   连接中切网络旧服务留死代理。修：按服务顺序选第一个有 IP 的服务。
4. 改混合端口后残留认不出（Win#17/Linux 高#5 未移植）：pointsAtAppPort
   只查当前端口只查 web，崩溃→改端口→重启后横幅不出现、清理不触发，
   旧残留还会被快照成用户原设置。修：增查 macEnabledPort 与上次端口，
   web/secure/socks 任一命中即算残留。
5. 代理快照只在内存：崩溃/强杀/断电后原代理与被关的 PAC 恢复不了
   （Linux 已落盘）。修：照 GNOME 落盘数据目录（0600），启动/enable/disable 恢复。
6. 崩溃残留快照伪造只处理 web：secure/socks 被当用户原设置，断开时
   「恢复」成开启指向死端口，PAC 保持关闭。修：四项逐项残留判定再伪造。
7. 孤儿清理不验进程身份：Mac 裸 lsof 拿第一个 PID 直接杀，9090 被别的
   程序占时会把别人的进程杀掉。修：ps 验 command 含 mihomo＋数据目录，
   不符拒绝杀并如实提示。
8. Gatekeeper 放行指引过期：macOS 15 起右键打开失效，现行发布说明与
   README 的指引会让用户卡死。修：改成双击被拦→隐私与安全性→仍要打开，
   附 xattr 备选，右键法标注仅 macOS 14 及更早；三处文案同步。

## 中
- 网络服务探测失败永久缓存（含失败）：失败加 TTL、enable 前校验缓存仍有效，
  字段补 @Volatile。
- autoconfig 读不到仍照常 enable（PAC 可能继续决定流量）：读不到放弃 enable，
  与三代理口径一致。
- 认证代理/FTP 代理/自动代理发现未快照：补快照＋关闭＋恢复，认证只存开关。
- disable 他人改动保护全有全无、autoconfig 只比开关不比 URL：
  逐项恢复仍是我们的项，URL 一并比对，读失败不丢快照。
- 敏感文件世界可读（Linux 修了 Mac 没受益）：权限门控 isLinux 改 !isWindows，
  数据目录/profiles/backups 0700、敏感文件 0600、存量收紧。
- 自启开关不以系统为准：系统设置里禁用/删 plist 后开关谎报、refresh 覆盖。
  修：照 Linux 读 plist 实际状态为真相，尊重用户禁用。
- LaunchAgent plist 不转义、不验目标、指向 DMG/translocation 临时路径：
  XML 转义＋回读解析校验＋目标可执行检查，临时路径明确提示先拖进应用程序。
- 关窗藏菜单栏后点 Dock 图标回不来（无 reopen 处理）：接 AppReopened
  置 windowVisible；Mac 也探测 SystemTray，不支持同 Linux 降级。
- Cmd+Q/注销只靠 shutdown hook、忙时整段跳过收尾：装 QuitHandler 走
  stop 成功才退路径，hook 只兜底并设总时限、优先恢复代理。
- sudo 以 root 运行无警告：id -u 判 euid=0，同 Linux 警告并拒绝系统代理模式。
- 环境变量代理不处理、藏菜单栏时无系统通知：清 *_proxy 扩 Mac＋设置页提示，
  通知走 osascript display notification（转义）静默降级。
- Mac 构建无架构断言：Intel/Rosetta 环境静默产 x86 包塞 arm64 核心。
  修：macBuild 断言 aarch64/arm64。
- macos-latest 浮动抬最低系统：钉显式 runner 标签并注释理由。
- minimumSystemVersion 未设、文档不写最低 macOS：显式设置并写明。
- 无品牌图标（Dock/Finder 默认图标）：生成 .icns 入库并设 iconFile。
- DMG 内无许可证（GPLv3 核心随包）：LICENSE 作为资源打进 .app（不弹 SLA）。
- workflow 无 timeout/concurrency、app image 上传不设防：照 Linux 补齐。
- 构建后零产物校验：加校验步（lipo 架构断言、codesign 状态、hdiutil verify、
  打印 Info.plist 关键键），不符 fail。
- desktop README 无 Mac 节且 TUN 说法误导：补安装/卸载/Gatekeeper/数据目录节。

## 低（顺手修）
空 server 恢复不完整、networksetup 写顺序、解析器残缺输出造默认值、
TUN 芯片不置灰＋文案版本号过期（1.0.0 字样三处）、helper 裸 PATH 名
（/usr/sbin/networksetup、/usr/sbin/lsof、/usr/bin/open）、pickDirectory
非原生框＋取消无反馈、菜单栏图标左键单击双动作、lsof 无超时、
「系统匣」文案残留、DMG 文件名不带架构、app image 保留期、
appCategory/copyright 未设。fetchCore 重复下载记账。

## 记账（待真机/大改）
签名与公证（要证书花钱，等用户拍板）、TUN 支持（root 提权未真机验证）、
Intel Mac 支持、多网络服务同时设代理（本批先选主服务）、认证代理
networksetup 语义、空 server 清除写法、networksetup 报错退出码、
本地化服务表头、隔离中 ad-hoc 签名 App 拉起未签名核心的表现、
菜单栏图标丢失重建实测、NSHighResolutionCapable 产物核实（并入校验步打印）。

## 版号
editionVersion 按构建机 OS 三分支（desktop/build.gradle.kts），Mac
1.0.2→1.0.3 只改 macBuild 分支；Win 1.6.23/Linux 1.1.3 零影响。
CHANGELOG 只加 Mac 1.0.3 入口，release-notes 公开文风简体中文，
下载节写清四平台最新版（安卓 1.7.43/Win 1.6.23/Linux 1.1.3/Mac 1.0.3）。
