# TuxunDL Linux 1.1.2

本版与 Windows 1.6.12、Mac 1.0.2 为同一批改动（同一套桌面代码）。本批另外两处改动只涉及 Windows（退出时恢复你原来的代理、提权失败不再让程序消失），Linux 不受影响；Linux 本版的变化是构建时下载的核心文件加了校验。

## 修复

- **构建下载的核心文件加了校验**：每次构建从官方地址下载 mihomo 核心后，先对 SHA-256 再打包，哈希对不上就删掉坏文件、让构建直接失败；构建机上也不再复用旧的核心文件，每次都重新下载、重新校验。损坏或被掉包的文件再也不会悄悄进安装包。

## 说明

- 系统代理自动切换仍只支持 GNOME 桌面（通过 gsettings）；非 GNOME 桌面请按设置页的说明手动填写 127.0.0.1 与混合端口。TUN 仍通过 pkexec 仅将核心以 root 启动；开机自启仍走 XDG autostart。
- 本版在 CI 环境中构建；GNOME 代理开关、TUN 提权弹窗、系统托盘，尚待在真实 Linux 桌面环境中进一步验证。
- 吉祥物仍沿用占位图标。
- 本次是桌面三端同步更新：Windows 1.6.12、Linux 1.1.2、Mac 1.0.2 为同一批改动。本页同时附带 Android 1.7.13、Windows 1.6.12 和 Mac 1.0.2 的安装包。

## 下载

- Linux 版：`TuxunDL-1.1.2.deb` / `TuxunDL-1.1.2.AppImage`
- Android 标准版（现行正式版）：`tuxundl-1.7.13-free-arm64-v8a.apk`
- Android 老机型版（现行正式版）：`tuxundl-1.7.13-free-armeabi-v7a.apk`
- Windows 版：`TuxunDL-1.6.12.msi` / `TuxunDL-1.6.12.exe`
- Mac 版：`TuxunDL-1.0.2.dmg`
