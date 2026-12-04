# TuxunDL Mac 1.0.2

本版与 Windows 1.6.12、Linux 1.1.2 为同一批改动（同一套桌面代码）。本批另外两处改动只涉及 Windows（退出时恢复你原来的代理、提权失败不再让程序消失），Mac 不受影响；Mac 本版的变化是构建时下载的核心文件加了校验。

## 修复

- **构建下载的核心文件加了校验**：每次构建从官方地址下载 mihomo 核心后，先对 SHA-256 再打包，哈希对不上就删掉坏文件、让构建直接失败；构建机上也不再复用旧的核心文件，每次都重新下载、重新校验。损坏或被掉包的文件再也不会悄悄进安装包。

## 说明

- **尚未签名、未公证**：首次打开请在「应用程序」里右键点 TuxunDL →「打开」放行一次，之后双击即可直接使用。
- **目前仅提供 Apple Silicon 版本**，Intel Mac 暂时无法安装。
- **TUN 模式暂不支持**，请先使用系统代理模式连接。
- 本版在 CI 环境中构建；系统代理、菜单栏图标、开机自启，尚待在真实 Mac 上进一步验证。
- 吉祥物仍沿用占位图标。
- 本次是桌面三端同步更新：Windows 1.6.12、Linux 1.1.2、Mac 1.0.2 为同一批改动。本页同时附带 Android 1.7.13、Windows 1.6.12 和 Linux 1.1.2 的安装包。

## 下载

- Mac 版：`TuxunDL-1.0.2.dmg`（macOS，Apple Silicon；打开后把 TuxunDL 拖进「应用程序」）
- Android 标准版（现行正式版）：`tuxundl-1.7.13-free-arm64-v8a.apk`
- Android 老机型版（现行正式版）：`tuxundl-1.7.13-free-armeabi-v7a.apk`
- Windows 版：`TuxunDL-1.6.12.msi` / `TuxunDL-1.6.12.exe`
- Linux 版：`TuxunDL-1.1.2.deb` / `TuxunDL-1.1.2.AppImage`
