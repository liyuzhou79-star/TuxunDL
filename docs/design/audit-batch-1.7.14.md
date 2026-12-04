# 审计高危修复 1.7.14 设计卡：桌面三条（#28、#29、#30）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md`（按 1.7.3 写的）。
本卡只写 1.7.14 的 3 条，不碰其他条目。只写设计，不写代码、不发版。

动手前对齐记录：本地 HEAD 曾是 facd2c0，工作区残留 CHANGELOG.md 的改动
（内容与远端 main 的 c18e7be 一致，是 1.7.13 收尾那步的 CHANGELOG 翻
「已发布」），`git reset --hard origin/main` 对齐到 c18e7be（tag v1.7.13）
后才动手，工作区干净。下面所有行号都是当前 main（c18e7be）上的实测行号。

## 版本号走法（先定死，再谈修法）

**本批在分批计划里的代号是 1.7.14，但桌面三端没有 1.7.x 版本线，不跟
Android 版号一起 bump。**桌面三端各自独立走版号（写在
`desktop/build.gradle.kts` 开头注释里就是这么定的）：Windows 1.6.11、
Linux 1.1.1、Mac 1.0.1，各自只认自己的 tag（`win-v*`／`linux-v*`／
`mac-v*`，见 `UpdateCheck.kt:14-21`）。

本批三条改的都是三端共用的 desktop 代码（`SystemProxy.kt`、
`Elevation.kt`、`desktop/build.gradle.kts` 的 `fetchCore`），三端都要
重新出包才能带上修复。所以三端各升一个补丁号：

- Windows **1.6.11 → 1.6.12**，tag `win-v1.6.12`
- Linux **1.1.1 → 1.1.2**，tag `linux-v1.1.2`
- Mac **1.0.1 → 1.0.2**，tag `mac-v1.0.2`

核实过的发版形态（GitHub API 实查）：`win-v1.6.11`、`linux-v1.1.1`、
`mac-v1.0.1` 三个发布页各带同样的 7 个附件——最新版三端安装包
（`TuxunDL-1.6.11.exe`／`.msi`、`TuxunDL-1.1.1.AppImage`／`.deb`、
`TuxunDL-1.0.1.dmg`）＋ Android 的 2 个 APK（页面上还是 1.6.0 的包，
这是那三页的既有状态，不在本批动）。新版三页照此办理：各升各的 tag，
每页仍带齐 7 个附件（新版三端安装包＋当时的 Android 最新包）。

版本号要改的地方（Linux 1.1.1 的 CHANGELOG 里写明的「三处齐改」就是
这份清单，三个端都要过一遍）：

1. `desktop/build.gradle.kts` 的 `editionVersion` 三个分支
   （Windows `1.6.11`、Linux `1.1.1`、Mac `1.0.1`，`:20-25`）。
2. `UpdateCheck.kt` 的三个常量（`WINDOWS_VERSION = "1.6.11"`、
   `LINUX_VERSION = "1.1.1"`、`MAC_VERSION = "1.0.1"`，`:48-50`）。
3. `build-linux.yaml` 的 AppImage 文件名
   （`TuxunDL-1.1.1.AppImage`，`:90` 附近，注释写明「跟
   `desktop/build.gradle.kts` 一起 bump」）。
4. CHANGELOG 三个入口：`## Windows 1.6.12`、`## Linux 1.1.2`、
   `## Mac 1.0.2`。
5. 发布说明三份：`release-notes/release-notes-win-v1.6.12.md`、
   `release-notes-linux-v1.1.2.md`、`release-notes-mac-v1.0.2.md`
   （沿用现有的 `release-notes-win-v1.6.11.md` 等命名，绝不放仓库根目录）。

Android 版号不动：`app/build.gradle.kts` 的 1.7.13 不用升，这批没有
Android 代码改动。

## #28 Windows 关代理会顺手关掉用户的代理（SystemProxy.kt:82-91、CoreBridge.kt:366）

审计表原文：Windows 下退出／断开时无条件把系统代理开关写成关，不管
是不是本程序开的——用户自己配的代理会被顺手关掉。而且开代理时覆盖了
用户原有的 ProxyServer，关掉后还残留指向死端口的值，用户以后手动再开
代理会直连死端口。修法：像 Linux/Mac 那样只关“自己的”
（pointsAtAppPort 已有现成判断）；开代理前保存用户原有
ProxyServer/ProxyOverride，退出时原样恢复。

### 核实（当前 main，c18e7be）

属实，行号基本没变（审计表写 `:82-91`，现为 `:82-91`，一字没动）：

- `enable(port)` Windows 分支（`SystemProxy.kt:65-79`）：直接写
  `ProxyServer = 127.0.0.1:$port`、再写 `ProxyEnable = 1`，**写之前
  没有读、没有保存用户原来的值**。全仓 grep：`ProxyServer` 只在这
  一个文件里出现（`:68` 写、`:107` 读）；`ProxyOverride` 在整个
  `desktop/src` 里一次都没出现过。
- `disable()` Windows 分支（`SystemProxy.kt:82-91`）：无条件写
  `ProxyEnable = 0`，不管当前代理是谁开的；写完也不动残留的
  `ProxyServer`——用户以后手动再把开关打开，浏览器就去连已经没人
  听的 `127.0.0.1:<端口>`。
- `pointsAtAppPort(port)`（`SystemProxy.kt:102-141`）现成可用：
  Windows 分支（`:103-111`）查 `ProxyEnable` 是不是 1，再看
  `ProxyServer` 是不是 `127.0.0.1:$port`（另认 `http://`／`https://`
  前缀两种写法）；Linux 分支（`:112-126`）认 GNOME manual 模式＋
  http host/port；Mac 分支（`:127-136`）认 web 代理开着且指向本程序
  端口。
- Linux／Mac 的 `disable` 已经是“只关自己的”写法，可以直接照抄模式：
  `disableGnome()`（`:194-206`）和 `disableMac()`（`:271-285`）都是
  `val ours = <本进程开过> || pointsAtAppPort(SettingsStore.mixedPort())`，
  不是自己的就直接 `return true`，什么都不碰。Windows 没有对应的
  `windowsEnabledByUs` 标志——Linux 有 `linuxEnabledByUs`（`:34`），
  Mac 有 `macEnabledByUs`（`:38`），Windows 没有。
- 调用点（全仓 grep `SystemProxy.disable/enable`）：
  - `CoreBridge.kt:340`：`if (!tunMode && !SystemProxy.enable(mixedPort))`
    写日志（只在系统代理模式开代理；TUN 模式不碰代理）。
  - `CoreBridge.kt:366-367`：`stop()` 的第一句就是 `SystemProxy.disable()`，
    上面注释写着「Stop the core and always restore the user's proxy
    state」——**这句注释现在是假的**，Windows 下它只关开关，不恢复任
    何东西。修完这句注释才算真话。退出／断开都走 `stop()`（托盘菜单、
    关窗口、电源按钮断开都在 `Main.kt` 里调 `stop()`，共 5 处），所以
    修 `disable()` 一个点就盖住了全部退出路径。
  - `Main.kt:465`：残留代理横幅，`staleProxy = !connected &&
    pointsAtAppPort(...)`，只在代理指向本程序端口时才出现；`:527`
    「清理」按钮调 `SystemProxy.disable()`——这个调用点修完行为不变，
    因为横幅出现时代理一定是“自己的”。
  - `SettingsPage.kt:645`：「重置系统代理」按钮调 `SystemProxy.disable()`，
    成功时文案写「系统代理已重置（开关已关闭）」——**修完 `disable()`
    后这句文案会说谎**（见下「设置页按钮」），必须跟着改。

### 定案修法

只做两件事：**只关自己的＋开前保存、关时原样恢复**。都在
`SystemProxy.kt` 的 Windows 分支里，Linux／Mac 不动。

**1. 保存快照（只在 Windows `enable()` 里做）。**

新增进程内快照（`@Volatile`，与现有的 `linuxEnabledByUs` 同款写法，
不用加锁）——存三个注册表值被覆盖之前读到的原值，外加一个“已拍快照”
标志：

```kotlin
@Volatile
private var windowsEnabledByUs = false

/** Snapshot of the user's own proxy values, taken by Windows enable(). */
@Volatile
private var savedProxyEnable: String? = null
@Volatile
private var savedProxyServer: String? = null
@Volatile
private var savedProxyOverride: String? = null
@Volatile
private var proxySnapshotTaken = false
```

每项用 `String?`：`queryValue()` 读不到（值根本不存在）时就是 `null`，
恢复时 `null` 的含义是“原来没有这个值，恢复时删掉它”，不是“写空串”。

`enable()` 的 Windows 分支改成：写之前先拍快照（只有还没拍过时才拍，
一次连接里重复 `enable()` 不许用本程序自己的值覆盖快照），再写
`ProxyServer`／`ProxyEnable`：

- 拍快照前先判 `pointsAtAppPort(port)`：如果代理**已经**指向本程序的
  端口（上次崩溃留下的残留，本次重连时还没清理），快照不能把残留值当
  成用户的原值——此时按“用户原来没开代理”拍：`savedProxyEnable = "0"`、
  `savedProxyServer = null`、`savedProxyOverride = null`。用户的真原值
  在上次崩溃那一刻就已经丢了，这是旧伤，不是本次能找回来的；卡里写明，
  不许假装能恢复。
- 否则正常拍：三个值各调一次现成的 `queryValue()` 读出来。
- 写 `ProxyServer` 或 `ProxyEnable` 任一失败（`reg()` 返回 false），
  立刻按快照原样恢复一次（尽力而为），再返回 `false`。不许留半截状态
  （server 写进去了、开关没打开）就走人。
- 两处都写成功才置 `windowsEnabledByUs = true`，返回 `true`。

`ProxyEnable` 快照存的是 `queryValue()` 读到的原始串（DWORD 读出来
是 `"0x1"`／`"0x0"` 这种）；恢复时写归一化的 `"1"`／`"0"`（原始串是
`"0x1"` 或 `"1"` 就写 `"1"`，否则写 `"0"`）。

**2. 只关自己的＋原样恢复（Windows `disable()` 重写）。**

```kotlin
fun disable(): Boolean {
    if (isWindows) {
        // Only switch off what is ours: enabled by this process, or
        // a proxy still pointing at this app's port (the leftover of
        // a crashed run). A proxy the user configured for something
        // else is never touched.
        val ours = windowsEnabledByUs ||
            pointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) return true
        val ok = restoreSavedProxy()
        if (ok) {
            windowsEnabledByUs = false
            proxySnapshotTaken = false
        }
        return ok
    }
    // Linux / macOS 不变
}
```

`restoreSavedProxy()`（新增私有函数）：

- 有快照（`proxySnapshotTaken`）时：三个值逐个恢复——快照非 `null`
  就 `reg add … /d <原值>` 写回去；快照是 `null` 就 `reg delete KEY /v
  <名> /f` 删掉（原来没有的值，恢复后也不该留下来）。三个都成功才
  返回 `true`；任一失败返回 `false`，不许谎报成功。写 `ProxyEnable`
  时按上面说的归一化。
- **没有快照时**（进程重启后点的「清理」、或崩溃残留）：没有用户原值
  可恢复，就写 `ProxyEnable = 0`，再把 `ProxyServer` 和
  `ProxyOverride` 两个值删掉（`reg delete`，值不存在时删失败不算错，
  忽略）。这一步就是为了去掉 #28 点名的第二种伤害——「关掉后还残留
  指向死端口的值」。删不掉也不报错到界面，返回 `ProxyEnable` 写成功
  与否即可。
- 删值需要一个 `regDelete(name)` 小帮手：`reg("delete", KEY, "/v",
  name, "/f")`（复用现成的 `reg()`，只传不同参数）。

`disable()` 返回值的口径与 Linux／Mac 现有一致：`true`＝“代理现在是
关的、或者本来就不是我们的，不用再动”；`false`＝“是我们的，但关／恢
复没成功”。`CoreBridge.stop()` 现在忽略返回值，保持不动。

**3. 设置页「重置系统代理」按钮（`SettingsPage.kt:645`）必须跟着改文案。**

修完后 `disable()` 在“代理不是本程序的”时也会返回 `true`，原来那句
「系统代理已重置（开关已关闭）」就成假话了。按钮逻辑改成：调
`disable()` 之前先读一次
`wasOurs = SystemProxy.pointsAtAppPort(SettingsStore.mixedPort())`，
文案三档：

- 不是本程序的（`!wasOurs`）：「当前系统代理不是本程序开的，没有改动」
- 是本程序的且 `disable()` 成功：原有文案不变（「系统代理已重置（开关
  已关闭）」——此时快照已恢复，本程序的 server 值也已清掉）
- 是本程序的但 `disable()` 失败：原有「重置没有成功，系统代理可能还开着」

已知小缺口，写明不追：在「清理」按钮按下的瞬间用户刚改过混合端口，
`pointsAtAppPort(新端口)` 会是 false，文案会走到“不是本程序的”那档，
但 `disable()` 自己仍靠 `windowsEnabledByUs` 认得出来、照样恢复——
文案差一句，行为是对的。为这一个按钮加公开 API 不值得。

**4. 边界（不修的，写死在这里）：**

- #162（低）：Windows `enable()` 不写 `ProxyOverride`（本地直连例外
  `<local>`）——本批只做**保存／恢复** `ProxyOverride`，`enable()` 时
  仍然不写它；写 bypass 是 #162 的事，不在本批顺手做。
- Linux／Mac 的保存／恢复不做：它们的 `disable` 本来就只关自己的，
  但 `enable` 覆盖掉的用户 GNOME／networksetup 旧值同样没保存——那是
  与 #28 同类的另一份工作，不在本批；本批只修审计表明确点的 Windows。
- 快照只放内存，不落盘：进程被杀后快照就没了，残留代理仍走现成的
  `Main.kt:465` 横幅＋「清理」按钮（按上面第 2 条“没有快照”的删值路
  径清掉）。不新加持久化文件——多一个文件就多一套迁移语义，本批不值。
- `pointsAtAppPort` 认不出的冲突不修：如果用户的另一个工具恰好也把
  代理指到 `127.0.0.1:<同一端口>`，它会被当成“自己的”关掉——这是
  `pointsAtAppPort` 本来就有的判断口径，Linux／Mac 的残留清理同样这
  么认，本批不另起炉灶。

## #29 提权失败照样退出进程（Elevation.kt:82-95）

审计表原文：点 TUN 连接要提权时，不管 UAC 是被用户拒绝还是启动失败，
都会照样 `exitProcess(0)`，程序直接消失；且启动路径取自
`ProcessHandle.command()`，开发运行下拿到的是 `java.exe` 而不是安装后
的启动器。修法：先确认 Start-Process 真正拉起了新进程，失败就留在原
进程并提示原因；启动器路径改用安装时写入的固定路径。

### 核实（当前 main，c18e7be）

属实，行号没变（审计表写 `:82-95`，现为 `:82-95`）：

```kotlin
/** Restart this app elevated (UAC prompt) and exit this instance. */
fun relaunchElevated() {
    val command = ProcessHandle.current().info().command().orElse(null)
        ?: return
    val escaped = command.replace("'", "''")
    runCatching {
        ProcessBuilder(
            "powershell", "-NoProfile", "-Command",
            "Start-Process -FilePath '$escaped' -Verb RunAs",
        ).start()
    }
    CoreBridge.stop()
    exitProcess(0)
}
```

三处都对得上：

- `runCatching { … .start() }` 的结果整个丢掉：`ProcessBuilder.start()`
  只证明 `powershell.exe` 启动了，**不证明 `Start-Process` 拉起了新
  进程**——UAC 点了“否”、路径不对、提权被组策略拦，PowerShell 进程
  自己照样正常退出，`start()` 不抛错。
- 不管上面成没成，接下来 `CoreBridge.stop()`＋`exitProcess(0)` 无条件
  执行。用户点 TUN、UAC 点了“否”，程序直接消失，连一句原因都没有。
- `command` 取自 `ProcessHandle.current().info().command()`：开发运行
  （`./gradlew run`、IDE 里跑）下这就是 `java.exe`，提权拉起来的会是
  一个裸 JVM 进程，不是安装后的启动器。全仓 grep：`jpackage.app-path`
  和 `java.home` 在 `desktop/src` 和三个桌面 workflow 里一次都没出现
  过——没有任何“安装时写入的固定路径”可用。
- 调用点两处，都在 `Main.kt`，都是先写状态文案再调它：
  - `:481-482` 自动连接（`LaunchedEffect(Unit)` 里）：`statusNote = "TUN
    需要管理员权限，正在以管理员身份重启…"`，然后
    `Elevation.relaunchElevated()`，`return@LaunchedEffect`。
  - `:562-564` 电源按钮（`scope.launch` 里）：同样先写
    `statusNote`，`busy = false`，再调 `relaunchElevated()`，
    `return@launch`。
  - 两处都在协程里（`LaunchedEffect`／`scope.launch`），所以改成
    `suspend` 函数调用方不用改结构——同文件里的 `isElevated()` 本来
    就是 `suspend`＋`withContext(Dispatchers.IO)`，有先例。

### 定案修法

**1. 返回值：失败要能回到调用方，退出只在确认拉起后。**

`relaunchElevated()` 改成 `suspend` 函数，不再自己 `exitProcess`，
返回一个密封结果；退出这一步交给调用方：

```kotlin
sealed interface RelaunchResult {
    data object Launched : RelaunchResult
    data class Failed(val reason: String) : RelaunchResult
}

suspend fun relaunchElevated(): RelaunchResult
```

两处调用点改成同一句式：

```kotlin
when (val result = Elevation.relaunchElevated()) {
    is Elevation.RelaunchResult.Launched -> {
        CoreBridge.stop()
        exitProcess(0)
    }
    is Elevation.RelaunchResult.Failed -> statusNote = result.reason
}
```

`Main.kt` 要加 `import kotlin.system.exitProcess`。`Launched` 分支里
`CoreBridge.stop()` 仍在 `exitProcess(0)` 之前（顺序照旧，只是从
`Elevation` 里挪到调用方——原来那句 `stop()` 是在“确认拉起之前”跑的，
现在只在确认拉起之后跑；失败时不断核心、不断代理，程序原样留在原地）。

**2. 确认 Start-Process 真拉起了新进程：等 PowerShell 退出，看退出码。**

PowerShell 命令改成带 `-PassThru`＋`try/catch`＋明确退出码：

```powershell
try { $p = Start-Process -FilePath '<launcher>' -Verb RunAs -PassThru; if ($null -eq $p) { exit 2 }; exit 0 } catch { if ($_.Exception.Message -match 'cancel') { exit 1 }; exit 2 }
```

- 退出码 `0`：新进程拉起来了 → `Launched`。
- 退出码 `1`：用户在 UAC 上点了“否”（`Start-Process` 抛「The
  operation was canceled by the user」）→ `Failed`，原因：
  「你点了取消，TUN 需要管理员权限才能开。想用 TUN 的话再点一次连接，
  UAC 弹出来时点“是”。」
- 退出码 `2`：其他启动失败（路径不对、`$p` 为空等）→ `Failed`，原因：
  「没能以管理员身份重启。请右键点 TuxunDL，选“以管理员身份运行”，
  再开 TUN。」
- `ProcessBuilder.start()` 本身抛错（比如找不到 `powershell.exe`）
  → `Failed`，原因：「提权重启失败（<异常信息>），程序还留在原地，
  TUN 没开。」

`waitFor()` 放在 `withContext(Dispatchers.IO)` 里等（`relaunchElevated`
改成 `suspend` 就是为这个——等 UAC 是用户 paced 的，绝不能占着主线程
等）。**不等超时**：UAC 框可以一直挂着，用户回来点掉之前旧进程就显示
「正在以管理员身份重启…」，这是实话；设个超时再判失败反而会把“用户
还没点”说成“启动失败”。`Start-Process -Verb RunAs` 在用户点了“是”
后立刻返回（不等新进程退出），所以 `waitFor()` 正常只等到用户做决定
为止。

注意：`'cancel'` 那个子串匹配是启发式的——如果将来 Windows 的报错文案
变了、匹配不上，退化成退出码 `2` 的通用文案，仍然是实话，只是少一句
“你点了取消”。不许为了区分这两种情况去读本地化报错全文。

**3. 启动器路径：按顺序找，找不到就诚实失败。**

新增 `Elevation.launcherPath(): File?`（私有，`relaunchElevated()` 内部用）：

1. `System.getProperty("jpackage.app-path")`：jpackage 启动器在启动时
   写好的系统属性，值就是启动器 exe 的绝对路径。依据已核实：JDK 自带
   的 jpackage 测试 `BasicTest.testJpackageProps` 断言启动后的进程里
   `jpackage.app-path=` 有值；另有 hands.build、XDM 等多个独立实现同
   样读这个属性。非空、且 `File` 存在且是文件 → 用它。
2. 兜底：`System.getProperty("java.home")` 的父目录下找 `TuxunDL.exe`
   （MSI／Exe 安装布局：`<安装目录>\TuxunDL.exe`，runtime 在
   `<安装目录>\runtime`；包名 `TuxunDL` 见
   `desktop/build.gradle.kts` 的 `packageName`）。存在 → 用它。
   **实现那步要先拿 CI 打出来的 Windows app image 核对一次这个布局
   再定死这条**（产物在 build-windows workflow 的 `TuxunDL Windows app
   image` 里），不许凭印象写死。
3. 再兜底：`ProcessHandle.current().info().command()`，但**只有文件名
   是 `TuxunDL.exe`（忽略大小写）时才用**；`java.exe`／`java` 一律不要。
4. 都没有 → `Failed("找不到安装后的启动器。开发运行（java.exe 直接跑）
   下没有安装启动器，TUN 提权重启不可用。")`，程序留在原地。

`relaunchElevated()` 开头先调 `launcherPath()`，拿不到就直接返回
`Failed`，连 PowerShell 都不起。

**4. 边界（不修的）：**

- #163（低）：`Settings.kt:298-330` 自启动写注册表用的也是
  `ProcessHandle.command()`，开发运行下同样是 `java.exe`——不在本批，
  `Settings.kt` 一行不动。但 `launcherPath()` 要放在以后 #163 能复用的
  位置（放 `Elevation.kt` 里，修 #163 时再挪／复用）。
- Linux 的 pkexec 路径不动：`Elevation` 里 Linux 本来就不提权整个 App，
  只用 pkexec 起核心，不走这条。

## #30 构建下载核心无 SHA256 校验（desktop/build.gradle.kts:99-171）

审计表原文：构建时从 GitHub/wintun.net 下载 mihomo 核心和 wintun.dll，
全程无 SHA256／签名校验；onlyIf 只看文件在不在，损坏或被掉包的旧文件
会一直沿用进安装包。修法：把官方 SHA256 写死在构建脚本里，下载后校验
再打包，校验失败让构建直接失败。

### 核实（当前 main，c18e7be）

属实。`desktop/build.gradle.kts` 的 `fetchCore` 任务（`:99-193`，
审计表写 `:99-171`，文件长了，任务实际到 `:193`）：

- 下三个东西（`mihomoVersion = "v1.19.16"`，`:96`）：
  - Mac：`mihomo-darwin-arm64-v1.19.16.gz`（`:121`）
  - Linux：`mihomo-linux-amd64-compatible-v1.19.16.gz`（`:142`）
  - Windows：`mihomo-windows-amd64-compatible-v1.19.16.zip`（`:160`）
    ＋ `wintun-0.14.1.zip`（`https://www.wintun.net/builds/wintun-0.14.1.zip`，
    `:177`）
- 全程 `URI(…).toURL().openStream()` 直接下载，没有任何哈希、签名校验。
  全仓 grep：`sha256`／`SHA256`／`MessageDigest` 在 `desktop/` 里一次
  都没出现过。
- 事后检查只有“文件在不在／是不是空的”：Mac／Linux 是
  `check(binFile.exists() && binFile.length() > 0)`（`:130`／`:151`），
  Windows 是 `check(exeFile.exists())`（`:173`）和
  `check(dllFile.exists())`（`:188`）——损坏的旧文件只要非空就能过。
- `onlyIf` 只看存在性（`:105` Linux／Mac 是 `!binFile.exists()`，
  `:108` Windows 是 `!exeFile.exists() || !dllFile.exists()`）：构建机
  上留一个损坏或被掉包的旧文件，任务直接跳过，坏文件原样打进安装包。
  本地也证实：这台机器上 `desktop/src/main/resources/core/` 目录根本
  不存在（下载物从不入库，见 `.gitignore` 注释），所以本地是“每次都下”，
  但 CI 构建机／开发机只要目录里有旧文件就会走 `onlyIf` 的跳过路径。
- 下载是先下到 `temporaryDir` 再解压的（`:112-115` gz、`:156-158` zip），
  这个“临时文件再落盘”的结构留着，正好在中间插校验。

### 官方 SHA256 核实结果（2026-12-05 当天查的）

- **wintun-0.14.1.zip：已拿到官方值，写死进脚本：**

  ```
  07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51
  ```

  来源：wintun.net 首页（2026-12-04 22:37 UTC 抓到的页面），下载节写明
  `SHA2-256: 07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51`。
  交叉印证：前 16 位 `07c256185d6ee365` 与 Amnezia 构建脚本里 pin 的同一
  文件哈希前缀一致。

- **三个 mihomo 压缩包：官方没有公布校验值，卡里不写假值。**
  GitHub API 查过 `MetaCubeX/mihomo` 的 `v1.19.16` 发布：资产清单里只有
  各平台压缩包＋一个 `version.txt`，**没有 `checksums.txt`**；发布正文
  也只有改动列表，没有哈希。所以这三个哈希没有“官方公布”的版本可抄，
  实现那步按下面的取法现算（不是凭记忆写）：
  1. 从构建脚本里那三个官方 URL（同 `:121`／`:142`／`:160` 的地址，
     `https://github.com/MetaCubeX/mihomo/releases/download/v1.19.16/…`）
     各下载一份，`sha256sum` 算哈希。
  2. 文件大小先对上 GitHub API 里的资产大小（第二道锚）：
     - `mihomo-windows-amd64-compatible-v1.19.16.zip`：**12,041,920 B**
     - `mihomo-linux-amd64-compatible-v1.19.16.gz`：**12,425,870 B**
     - `mihomo-darwin-arm64-v1.19.16.gz`：**10,893,114 B**
     （注意 Mac 用的是不带 go 版本后缀的 `darwin-arm64-v1.19.16.gz`，
     不是 `go120`／`go122`／`go124` 那几个变体。）
  3. 再独立下载第二份，哈希必须与第一份逐字节一致才算数。
  4. 算出的三个值写进脚本当常量；提交说明里贴出哈希＋大小＋“两次下载
     一致”的记录；复核那步（实现自查）第三次下载再比对一次。

### 定案修法

**1. 常量：四个哈希写死在 `fetchCore` 上面。**

```kotlin
val mihomoWindowsSha256 = "<实现那步按上面取法算出的值>"
val mihomoLinuxSha256 = "<实现那步按上面取法算出的值>"
val mihomoDarwinSha256 = "<实现那步按上面取法算出的值>"
val wintunSha256 =
    "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"
```

`mihomoVersion` 保持 `v1.19.16` 不变——本批只加校验，不升核心版本。

**2. 校验帮手：哈希不对就删文件、让构建直接失败。**

```kotlin
fun sha256Hex(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Mismatched download: delete it and fail the build loudly. */
fun requireSha256(file: File, expectedSha256: String, label: String) {
    val actual = sha256Hex(file)
    if (!actual.equals(expectedSha256, ignoreCase = true)) {
        file.delete()
        throw GradleException(
            "$label SHA-256 mismatch (expected $expectedSha256, got $actual). " +
                "The bad file was deleted; re-run the build to re-download.",
        )
    }
}
```

校验点一律是**下载下来的压缩包本身**（gz／zip），解压前验；解压后的
`mihomo.exe`／`mihomo`／`wintun.dll` 沿用现有的“存在且非空”检查，不
另加哈希（包验过了，解压损坏只会是磁盘问题，现有的非空检查够拦）。

**3. `onlyIf` 的存在性短路删掉，改成每次重下重验。**

`:105`／`:108` 两处 `onlyIf` 删掉。`doLast` 里每个文件改成最直白的
版本：**每次构建都重新下载、重新校验，不再复用 `src/main/resources/core/`
里任何旧文件**。理由：

- 核心文件总共才十几 MB，CI 每次下载的成本可以忽略；复用省下的几秒
  不值得留一个“旧文件可能被掉包”的口子。
- 「已存在就验哈希再跳过」听着省事，但验哪个文件是个坑：zip 解完就
  扔了，留下的 `mihomo.exe` 没有官方哈希可验（官方只发压缩包的哈希，
  不发解出来 exe 的）；`wintun.dll` 也一样。想复用就得把 zip 也留着
  当凭证，又多一套留存规则。
- 所以 `doLast` 开头先把目标文件删干净（`exeFile`／`dllFile`／`binFile`
  存在就删），再走现有的下载流程，下载到 `temporaryDir` 的临时文件上
  先调 `requireSha256()`，过了再解压，解完沿用现有的非空检查。
- `outputs.file(s)` 声明保留；`onlyIf` 删掉。Gradle 规则是没有声明
  inputs 的任务每次都会执行——**实现那步必须在本地实测一次**：往
  `core/` 里放一个损坏的旧 `mihomo.exe`，跑 `processResources`，确认
  任务真的执行、旧文件被删掉重下；不许凭印象认定「删了 onlyIf 就一定
  每次跑」。

下载失败（断网、404）本来就会抛错让构建失败，保持不动；`openStream()`
在 404 时抛 `FileNotFoundException`，构建照样失败，不用另加 HTTP 状态
检查。

**4. 边界（不修的）：**

- #164（低）：`build-linux.yaml:87-90` 从 continuous 下 AppImage 打包
  工具，不校验、不用 `--fail`——那是另一个文件的另一个下载，不在本批。
- #159（低）：`CoreBridge.extractBundled()` 解压核心不校验——那是运行
  时解包，不是构建时下载，不在本批。本批只管构建机上下进安装包的那
  四个压缩包。
- wintun 的 Authenticode 签名不验：SHA-256 验的是“下载到的文件就是
  wintun.net 发的那个文件”，签名验的是“微软信任它”；本批只做前者，
  签名校验不在审计表这条里。

## 本批改动文件清单（实现那步对照）

| 文件 | 改什么 |
|---|---|
| `desktop/src/main/kotlin/com/tuxundl/windows/SystemProxy.kt` | #28：`windowsEnabledByUs`＋三值快照、`enable()` 先拍快照再写、`disable()` 只关自己的＋原样恢复（无快照时关开关＋删 server 值）、`regDelete` 帮手 |
| `desktop/src/main/kotlin/com/tuxundl/windows/SettingsPage.kt` | #28：`:645`「重置系统代理」按钮文案三档 |
| `desktop/src/main/kotlin/com/tuxundl/windows/Elevation.kt` | #29：`RelaunchResult`、`relaunchElevated()` 改 `suspend`＋等退出码、`launcherPath()` 三级找启动器 |
| `desktop/src/main/kotlin/com/tuxundl/windows/Main.kt` | #29：`:482`／`:564` 两处调用点改 `when` 分支＋`exitProcess` import |
| `desktop/build.gradle.kts` | #30：四个 SHA-256 常量、`sha256Hex`／`requireSha256`、删两处 `onlyIf`、每次重下重验；版本号三处分支（见上） |
| `desktop/src/main/kotlin/com/tuxundl/windows/UpdateCheck.kt` | 版本号三个常量（见上） |
| `.github/workflows/build-linux.yaml` | 版本号 AppImage 文件名（见上） |
| `CHANGELOG.md`＋三份 `release-notes/` | 三个端的新版入口与说明（见上） |

## 实现那步的自查清单（写给接手的自己）

- #28：逐行重读 `enable()`／`disable()`／`restoreSavedProxy()` 的改动
  区，括号平衡；`reg delete` 的参数顺序对着 `reg delete /?` 的形状核
  一次；确认 `CoreBridge.stop()` 的注释现在是真话；确认设置页按钮三档
  文案与 `disable()` 的返回值口径对得上。Windows 注册表行为本地
  （Linux 虚拟机）验不了、CI 也只编不跑，真机验三项：①用户自己配了
  代理时连接再断开，用户的代理还在；②开代理前用户的 `ProxyServer`／
  `ProxyOverride` 在断开后原样回来；③上次崩溃留下的死端口残留，横幅
  「清理」按下去后开关关掉、server 值清掉。
- #29：`Main.kt` 两处 `when` 分支确认 `Launched` 才 `stop()`＋
  `exitProcess`，`Failed` 只写 `statusNote`；`exitProcess` 的 import
  在 `Main.kt` 里；PowerShell 那行里的单引号转义（启动器路径含空格／
  单引号时）对着现有 `escaped` 的写法核一次。真机验三项（都要 Windows
  真机）：①UAC 点“否”，程序留在原地、状态栏写明点了取消；②UAC 点
  “是”，新进程提权起来、旧进程退出；③开发运行（`./gradlew run`）下
  点 TUN，诚实提示没有安装启动器、程序不消失。
- #30：三个 mihomo 哈希按卡里取法现算，提交说明贴哈希＋大小＋两次下载
  一致；`core/` 里放损坏旧文件跑 `processResources`，确认重下重验；
  `wintun-0.14.1.zip` 的哈希与卡里 `07c25618…ef51` 对上；CI
  （build-windows／build-linux／build-mac 任一）绿了才算数——`fetchCore`
  是 `processResources` 的依赖，打包流程会跑到它。
