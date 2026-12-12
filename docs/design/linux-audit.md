# Linux 版审计（1.1.2 → 1.1.3）

基线：main ddd1afcc，Linux 1.1.2。对照 Win 365 审计表（118 条）与安卓 360 审计：
Win 已修的共用问题 Linux 基本受益（看门狗、shutdown hook、订阅校验、配置清洗、
依赖 strict 校验、核心哈希钉死等抽查核实）；未受益的是 Windows 专属实现三处
（单实例 #1、改端口残留识别 #17、代理失败回滚 #30）与托盘重建 #2。

三棒并行审计合并去重后清单：高 9 / 中 18 / 低 15（另有待真机核实项记账）。
本批修高＋中，低危顺手修，修不完记账。铁律：只修毛病不改已定型样子；
共用代码改动不许破 Win/Mac（平台分支隔离，CI 三平台全绿才算完）。

## 高
1. Linux 无单实例：双开互相拆台（settings 串写、抢端口、代理快照污染）。
   修：数据目录文件锁（FileChannel.tryLock）＋写 bring-to-front.request 唤醒已运行实例。
2. 系统代理没接管也报「已连接」；非 GNOME 桌面 gsettings 在就假报支持。
   修：判 XDG_CURRENT_DESKTOP，GNOME 系才走 gsettings；enable 失败/不支持时
   首页可见横幅＋手动填 127.0.0.1:端口指引，绝不假报。
3. pkexec 输密码只有 15 秒（含等 API），超时竞态可留 root TUN 孤儿。
   修：等授权与等 API 分开计时；超时清理后延迟复探控制器。
4. TUN 孤儿 root 核心 App 内杀不掉（ss 看不到 root pid）。
   修：找不到 PID/杀失败走 pkexec pkill 同款 pattern；先 SIGTERM 再 SIGKILL。
5. 改混合端口后 GNOME 残留代理认不出清不掉（Win #17 未移植）。
   修：pointsAtAppPort 增查 gnomeEnabledPort 与 config.yaml 上次端口。
6. 无托盘桌面（原版 GNOME/Wayland）关窗/自启后窗口失联。
   修：探测 SystemTray 支持，不支持时 closeToTray 失效（关窗退出）、
   --minimized 降级显示窗口，设置页开关置灰说明。
7. --minimized 自启时「启动时自动连接」永不触发（挂在窗口组合里）。
   修：自动连接触发上移 application 顶层，与窗口可见性无关。
8. 未捕获异常 handler 只弹窗不收尾，文案说「即将退出」却不退。
   修：弹窗后统一收尾停核心（含代理恢复）→ exitProcess(1)，防重入。
9. appimagetool 从浮动 continuous 标签下载、零校验直接执行出货。
   修：钉固定版本＋SHA-256 校验＋curl -f。

## 中
- 敏感文件世界可读（订阅 token/节点密码/controller secret 644）：
  数据目录/profiles/backups 0700，敏感文件 tmp 先 0600 再 rename，存量收紧。
- pkexec 执行用户可写目录核心/config（TOCTOU）：exec 前复验哈希写进
  pkexec 同一命令、config 0600；安装位置 root 化记账（打包结构大改）。
- 订阅 tun 危险键 root 下保留：强制 auto-route/dns-hijack/device，
  钳制 provider path/external-ui 等文件监听类键。
- GNOME 快照不全（ftp/use-same-proxy/http.enabled/认证、https/socks
  他人改动覆盖、字段读失败假成功）：补字段、全比对、读失败放弃 enable。
- 环境变量代理不处理：检测已有 *_proxy 明示、启动核心清环境变量。
- 断开二次 pkexec 弹窗、kill waitFor 无超时、注销挂住：
  killPkexecCore 加超时，shutdownHook 路径不弹窗只免密清理记日志。
- sudo 以 root 跑整个 App 无警告：euid=0 明确警告并拒绝系统代理模式。
- XDG 半套：DATA_HOME 相对路径忽略、自启走 XDG_CONFIG_HOME。
- 自启 .desktop Exec 转义、每次启动覆盖桌面端禁用、开关状态与实际不符：
  按规范转义、尊重 Hidden=true、状态以条目实际为准、补 Icon/Terminal。
- deb 无 Depends/maintainer/appRelease、包内无许可证、默认图标：
  补元数据＋licenseFile＋iconFile（品牌图）。
- AppImage 文件名版号硬编码 workflow：CI 从 gradle 读版号生成。
- ubuntu-latest 浮动抬 glibc 基线：钉 ubuntu-22.04，发布说明写最低系统/FUSE2。
- arm64 构建静默产坏包、未知 OS 静默当 Windows：架构/OS 断言 fail。
- Linux 托盘丢失无重建：看门狗 Linux 也周期确认图标。
- 打开链接走 AWT Desktop 失败静默：Platform.openUrl Linux 走 xdg-open＋回报。
- 更新检查发布窗口挤出 Linux 版：分页/按标签查，文案分开无本版与无新版。
- GNOME 代理快照只在内存、崩溃后原设置恢复不了：快照落盘数据目录。
- 无系统通知：Linux notify-send 发核心退出/连接失败，静默降级。
- 数据目录指针非原子写：临时文件＋原子移动。

## 低（顺手修）
helper 进程先 readText 后超时（假超时）、ss 子串误杀、孤儿判定误报、
gnomeAvailable 永久缓存、残留横幅清理假报成功、xdg-open 不看退出码、
helper 裸 PATH 名、logCrash 兜底目录写死 windows 名、引导页不可滚动、
窗口无最小尺寸、README/settings 停留 Windows 口径、workflow 无
timeout/concurrency、fetchCore 下载无超时、.desktop 字段补齐。

## 记账（待真机/大改）
KDE/XFCE 原生代理实现（本批先如实不支持＋手动指引）、TUN 核心 root
安装位置、Wayland 缩放/字体实测、deb 真包 Depends 实测清单（ldd）、
glibc 基线实测、WM_CLASS 实测、mihomo SIGKILL 路由残留、注销后
root 核心存活、订阅 provider path root 可写面。

## 版号
editionVersion 按构建机 OS 三分支（desktop/build.gradle.kts），Linux
1.1.2→1.1.3 只改 linuxBuild 分支＋workflow AppImage 文件名（本批改
为 CI 读版号后只剩一处）；Win 1.6.23/Mac 1.0.2 零影响。CHANGELOG
只加 Linux 1.1.3 入口，release-notes 公开文风简体中文。
