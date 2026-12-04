package com.tuxundl.windows

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * TUN mode needs the core to create a virtual network adapter, which
 * Windows only allows for administrators. When the user picks TUN and
 * the app is not elevated, the home page offers a restart as
 * administrator: the system shows its standard UAC prompt and the
 * elevated instance replaces this one. Nothing is bypassed or hidden.
 *
 * Linux reaches the same end differently: the app itself never
 * elevates — TUN mode starts only the core as root through pkexec
 * (see CoreBridge), and the helpers for that live here too.
 *
 * macOS has no TUN support in 1.0.0: starting the core as root
 * through osascript was not verified on a real Mac, so TUN is
 * honestly unavailable there instead of half-working. The settings
 * page says so and [CoreBridge.start] refuses TUN mode on Mac
 * with a plain message; system-proxy mode is the way to connect.
 */
object Elevation {

    fun isWindows(): Boolean =
        System.getProperty("os.name").contains("Windows", true)

    fun isLinux(): Boolean = Platform.isLinux

    fun isMac(): Boolean = Platform.isMac

    /** True when this platform can run the core with TUN at all. */
    fun tunSupported(): Boolean = isWindows() || isLinux()

    /** True when this process already runs as root (Linux). */
    fun isRoot(): Boolean {
        if (!isLinux()) return false
        if (System.getProperty("user.name") == "root") return true
        return runCatching {
            val proc = ProcessBuilder("id", "-u")
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out == "0"
        }.getOrDefault(false)
    }

    /**
     * On Linux the app itself never elevates: TUN mode launches only
     * the core through pkexec, the desktop's standard graphical
     * privilege prompt (part of polkit). False when pkexec is not
     * installed, in which case TUN cannot be offered honestly.
     */
    fun pkexecAvailable(): Boolean {
        if (!isLinux()) return false
        return runCatching {
            val proc = ProcessBuilder("pkexec", "--version")
                .redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    /** True when this process already runs with administrator rights. */
    suspend fun isElevated(): Boolean = withContext(Dispatchers.IO) {
        if (!isWindows()) return@withContext false
        runCatching {
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "([Security.Principal.WindowsPrincipal]" +
                    "[Security.Principal.WindowsIdentity]::GetCurrent())" +
                    ".IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out.equals("True", ignoreCase = true)
        }.getOrDefault(false)
    }

    /** What [relaunchElevated] managed to do. */
    sealed interface RelaunchResult {
        /** The elevated instance is up; this one may exit now. */
        data object Launched : RelaunchResult

        /** Nothing was relaunched; this instance stays as it is. */
        data class Failed(val reason: String) : RelaunchResult
    }

    /**
     * Restart this app elevated (UAC prompt). Waits for PowerShell
     * to report whether Start-Process really launched a new process
     * and only then returns [RelaunchResult.Launched]; the caller
     * decides when to stop the core and exit. A refused UAC prompt
     * or any other launch failure returns [RelaunchResult.Failed]
     * and this instance stays put, so the app never vanishes on a
     * failed elevation. No timeout: the UAC box may sit there until
     * the user answers, and that is not a failure.
     */
    suspend fun relaunchElevated(): RelaunchResult = withContext(Dispatchers.IO) {
        val launcher = launcherPath()
            ?: return@withContext RelaunchResult.Failed(
                "找不到安装后的启动器。开发运行（java.exe 直接跑）下没有安装启动器，" +
                    "TUN 提权重启不可用。",
            )
        val escaped = launcher.absolutePath.replace("'", "''")
        val exitCode = try {
            val process = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "try { \$p = Start-Process -FilePath '$escaped' -Verb RunAs -PassThru; " +
                    "if (\$null -eq \$p) { exit 2 }; exit 0 } " +
                    "catch { if (\$_.Exception.Message -match 'cancel') { exit 1 }; exit 2 }",
            ).redirectErrorStream(true).start()
            // Drain the output so a chatty PowerShell cannot block
            // on a full pipe, then wait for its exit code.
            process.inputStream.bufferedReader().readText()
            process.waitFor()
        } catch (e: Exception) {
            return@withContext RelaunchResult.Failed(
                "提权重启失败（${e.message}），程序还留在原地，TUN 没开。",
            )
        }
        when (exitCode) {
            0 -> RelaunchResult.Launched
            1 -> RelaunchResult.Failed(
                "你点了取消，TUN 需要管理员权限才能开。想用 TUN 的话再点一次连接，" +
                    "UAC 弹出来时点“是”。",
            )
            else -> RelaunchResult.Failed(
                "没能以管理员身份重启。请右键点 TuxunDL，选“以管理员身份运行”，" +
                    "再开 TUN。",
            )
        }
    }

    /**
     * The installed launcher exe, for the elevated restart. Three
     * levels, first hit wins:
     * 1. `jpackage.app-path`, the system property the jpackage
     *    launcher writes at startup — the installed exe itself.
     * 2. `TuxunDL.exe` next to the bundled runtime (`java.home`'s
     *    parent): the MSI/Exe install layout puts the launcher at
     *    the install root and the runtime in `runtime/` below it.
     * 3. The current process command, but only when it already is
     *    `TuxunDL.exe` — a dev run under `java.exe` is never it.
     * Null when none of those answers, so the caller can say so
     * honestly instead of relaunching the wrong thing.
     */
    private fun launcherPath(): File? {
        System.getProperty("jpackage.app-path")?.let { path ->
            val file = File(path)
            if (file.isFile) return file
        }
        System.getProperty("java.home")?.let { home ->
            val parent = File(home).parentFile ?: return@let
            val file = File(parent, "TuxunDL.exe")
            if (file.isFile) return file
        }
        ProcessHandle.current().info().command().orElse(null)?.let { command ->
            val file = File(command)
            if (file.name.equals("TuxunDL.exe", ignoreCase = true) && file.isFile) {
                return file
            }
        }
        return null
    }
}
