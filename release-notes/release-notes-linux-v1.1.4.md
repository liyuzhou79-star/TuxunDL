# TuxunDL Linux 1.1.4

这一版补上 KDE Plasma 的系统代理自动管理：上一版只有 GNOME 系桌面能自动开关系统代理，KDE 用户连接后还要自己去系统设置里填地址；现在 KDE 和 GNOME 一样，点连接就自动设置、点断开就恢复原样。本版只更新 Linux 版，Windows 1.6.23、Mac 1.0.3 和 Android 1.7.43 不变，样子和操作习惯也不变。

## 新增

### KDE Plasma 系统代理自动管理

- **连接自动设置、断开自动恢复**：在 KDE Plasma 上点连接，程序会把 KDE 的系统代理（系统设置 → 网络 → 代理那一套，存在 `kioslaverc` 里）设成手动代理指向本程序的混合端口，HTTP、HTTPS、FTP、SOCKS 四项一并设置；点断开时逐项恢复你连接前的原设置。KDE 应用和遵循 KDE 设置的程序（包括读这套设置的浏览器）不用再手动填地址。
- **你原来的设置更安全**：连接前会把你原来的代理模式和四项地址、例外列表拍快照并落盘保存，程序崩溃或被强制结束，下次启动还能恢复回来；改过混合端口后留下的旧代理残留也能认出来，在首页一键清理。你自己的例外列表（比如内网地址）不会被吞掉，连接期间照样直连，断开后原样恢复；连接期间你在系统设置里手动改了代理，断开时程序不会覆盖你的改动，会如实提示。
- **Plasma 5 和 6 都支持**：自动识别系统里的配置工具版本（kreadconfig6/kwriteconfig6 或 Plasma 5 的对应工具），写完会通知 KDE 重新读取设置，正在运行的 KDE 程序不用重启就能跟上。

## 说明

- **XFCE 等桌面仍不支持自动管理**：查证过，XFCE 没有原生代理设置（设置管理器里没有代理对话框，系统里也没有供程序跟随的代理配置），写进去没人跟随、等于假装支持，所以继续如实提示：连接后按首页警告条的指引，在浏览器等程序里手动把代理填成 127.0.0.1 加混合端口（端口在设置页看），或者改用 TUN 模式接管全部流量。
- 终端和不少命令行程序走的是代理环境变量（http_proxy 等），不受桌面系统代理开关管辖，KDE、GNOME 都一样；这类程序没走代理时，先检查环境变量指向的地址，设置页也会提醒你当前已存在的代理环境变量。
- TUN 仍通过 pkexec 仅将核心以 root 启动，程序本体以普通用户运行；开机自启仍走 XDG autostart。
- 本版在 CI 环境中构建；KDE 代理开关、GNOME 代理开关、TUN 提权弹窗、系统托盘，尚待在真实 Linux 桌面环境中进一步验证。

## 下载

- **Linux 版（仅 x86_64）**：系统需要 glibc 2.35 或更新（Ubuntu 22.04+、Debian 12+ 一类）；arm64 设备暂不支持。
  - deb（Debian/Ubuntu 及衍生版）：`com.tuxundl.linux_1.1.4-1_amd64.deb`，用 `sudo apt install ./com.tuxundl.linux_1.1.4-1_amd64.deb` 安装。
  - AppImage（免安装单文件）：`TuxunDL-1.1.4.AppImage`，先 `chmod +x` 再运行。它需要 libfuse2 才能挂载自己（Ubuntu 22.04 / Debian 12 装 `libfuse2`，Ubuntu 24.04 装 `libfuse2t64`）；没有 FUSE 时可以用 `./TuxunDL-1.1.4.AppImage --appimage-extract-and-run` 运行。
- **卸载残留**：卸载 deb（`sudo apt remove com.tuxundl.linux`）或删掉 AppImage 文件后，你的数据会按惯例保留：订阅、设置和日志在 `~/.local/share/tuxundl`（设了 `$XDG_DATA_HOME` 时在 `$XDG_DATA_HOME/tuxundl`），开机自启条目在 `~/.config/autostart/tuxundl.desktop`。想清干净就删掉这两处；如果系统代理还指向本程序的端口，到桌面网络设置里手动关掉。
- Android 标准版（现行正式版）：`tuxundl-1.7.43-free-arm64-v8a.apk`
- Android 老机型版（现行正式版）：`tuxundl-1.7.43-free-armeabi-v7a.apk`
- Windows 版：`TuxunDL-1.6.23.msi` / `TuxunDL-1.6.23.exe`
- Mac 版：`TuxunDL-1.0.3-arm64.dmg`
