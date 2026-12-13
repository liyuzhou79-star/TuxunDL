package com.tuxundl.windows

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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
 * macOS has no TUN support yet: starting the core as root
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

    /**
     * Absolute path for a system helper (pkexec, pkill, ss, ...):
     * /usr/bin first, then /bin, then /usr/sbin (macOS keeps
     * lsof there), and only then the bare name for a PATH lookup.
     * A writable directory early in PATH must never be able to
     * shadow the binary that runs with, or asks for, root rights.
     */
    internal fun helperPath(name: String): String {
        for (dir in listOf("/usr/bin", "/bin", "/usr/sbin")) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.canExecute()) {
                return candidate.absolutePath
            }
        }
        return name
    }

    /**
     * This process's effective uid. On Linux it is read from
     * /proc/self/status (the Uid line is real, effective, saved,
     * fs — the second number is the one that decides what we may
     * do); macOS has no /proc, so it goes straight to
     * /usr/bin/id -u, which is also the Linux fallback. The
     * user.name property is never trusted: it is a plain JVM
     * property any launcher flag can spoof. Null on Windows and
     * when neither source answers.
     */
    fun effectiveUid(): Int? {
        if (isWindows()) return null
        if (isLinux()) {
            val fromProc = runCatching {
                File("/proc/self/status").readLines()
                    .firstOrNull { it.startsWith("Uid:") }
                    ?.split(Regex("\\s+"))
                    ?.getOrNull(2)?.toIntOrNull()
            }.getOrNull()
            if (fromProc != null) return fromProc
        }
        return runCatching {
            val idPath = if (isMac()) "/usr/bin/id" else helperPath("id")
            val proc = ProcessBuilder(idPath, "-u")
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            if (proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                out.toIntOrNull()
            } else {
                proc.destroyForcibly()
                null
            }
        }.getOrNull()
    }

    /** True when this process already runs as root (Linux/macOS). */
    fun isRoot(): Boolean = effectiveUid() == 0

    /**
     * TUN pre-flight: /dev/net/tun must exist and be openable.
     * A permission refusal for this unprivileged process still
     * counts as usable — the core runs as root (pkexec, or the
     * app itself already is root) and root opens it regardless;
     * what must fail here is a kernel/container with no tun
     * device at all, which would otherwise surface only as a
     * core that starts and silently routes nothing.
     */
    fun tunDeviceUsable(): Boolean {
        if (!isLinux()) return false
        val device = File("/dev/net/tun")
        if (!device.exists() || device.isDirectory) return false
        return runCatching {
            java.io.RandomAccessFile(device, "rw").close()
            true
        }.getOrElse { e ->
            val message = e.message.orEmpty()
            message.contains("Permission denied", ignoreCase = true) ||
                message.contains("Operation not permitted", ignoreCase = true)
        }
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
            val proc = ProcessBuilder(helperPath("pkexec"), "--version")
                .redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            if (proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.exitValue() == 0
            } else {
                proc.destroyForcibly()
                false
            }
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
        /**
         * The elevated instance proved it is alive (handoff
         * heartbeat matched, #23); this one may exit now.
         */
        data object Launched : RelaunchResult

        /**
         * #22: an elevation is already in flight — the UAC box is
         * up or the handoff is being confirmed. The caller shows
         * "正在等 UAC" instead of stacking a second prompt.
         */
        data object Waiting : RelaunchResult

        /** Nothing was relaunched; this instance stays as it is. */
        data class Failed(val reason: String) : RelaunchResult
    }

    // #22: one elevation at a time, process-wide. The auto-connect
    // path and the power button can both reach relaunchElevated();
    // without this, a second click while UAC is up stacked a
    // second prompt and could start two elevated instances.
    private val relaunchInFlight = AtomicBoolean(false)

    // #23: one-time handoff token. Start-Process only proves a
    // process was created, and the single-instance mutex would
    // make the elevated instance exit as a "second instance"
    // before this one leaves. So the token travels as a command
    // line argument, is checked against a short-lived token file,
    // and the new instance answers with a heartbeat file carrying
    // the same token and its PID. Only a matching heartbeat lets
    // this instance exit; the new instance meanwhile waits for
    // the mutex and gives up on its own if it never frees.
    const val HANDOFF_ARG_PREFIX = "--elevation-handoff="

    /** Token stays valid long enough to answer the UAC box. */
    private const val HANDOFF_TOKEN_TTL_MS = 5 * 60 * 1000L

    /** How long the old instance waits for the heartbeat. */
    private const val HANDOFF_HEARTBEAT_TIMEOUT_MS = 30_000L

    private fun handoffTokenFile(): File =
        File(CoreBridge.workDir, "elevation-handoff.token")

    private fun handoffHeartbeatFile(): File =
        File(CoreBridge.workDir, "elevation-handoff.heartbeat")

    /**
     * #23, new-instance side: if [args] carry a handoff token
     * that matches the token file and has not expired, write the
     * heartbeat (token + PID), consume the token file so it
     * cannot be replayed, and return true — the caller then
     * waits for the old instance to release the single-instance
     * mutex instead of exiting as a second instance. A missing,
     * mismatched or expired token returns false and changes
     * nothing, so the token can never bypass single-instance
     * for anyone who does not hold it.
     */
    fun consumeHandoffToken(args: Array<String>): Boolean {
        val token = args.firstOrNull { it.startsWith(HANDOFF_ARG_PREFIX) }
            ?.removePrefix(HANDOFF_ARG_PREFIX)
            ?.takeIf { it.isNotBlank() }
            ?: return false
        return runCatching {
            val file = handoffTokenFile()
            if (!file.isFile) return@runCatching false
            val lines = file.readText().lines()
            val expected = lines.getOrNull(0)?.trim()
            val expiresAt = lines.getOrNull(1)?.trim()?.toLongOrNull()
                ?: return@runCatching false
            if (expected != token ||
                System.currentTimeMillis() > expiresAt
            ) {
                return@runCatching false
            }
            // Consume before answering: one token, one handoff.
            file.delete()
            CoreBridge.workDir.mkdirs()
            handoffHeartbeatFile().writeText(
                "$token\n${ProcessHandle.current().pid()}\n",
            )
            true
        }.getOrDefault(false)
    }

    /**
     * #23: after the mutex is ours, drop any handoff leftovers.
     * The old instance normally cleans the heartbeat itself
     * before exiting; this covers it dying mid-handoff.
     */
    fun clearHandoffFiles() {
        runCatching { handoffTokenFile().delete() }
        runCatching { handoffHeartbeatFile().delete() }
    }

    /**
     * Restart this app elevated (UAC prompt). Waits for PowerShell
     * to report whether Start-Process really launched a new process
     * and then, #23, for the new instance's handoff heartbeat;
     * only a matching heartbeat returns [RelaunchResult.Launched]
     * and lets the caller stop the core and exit. A refused UAC
     * prompt, any launch failure, or a new instance that never
     * proves it is alive returns [RelaunchResult.Failed] and this
     * instance stays put, so the app never vanishes on a failed
     * elevation. No timeout on the UAC box itself: it may sit
     * there until the user answers, and that is not a failure —
     * but #22, a second call while one is in flight returns
     * [RelaunchResult.Waiting] at once instead of stacking
     * another prompt.
     *
     * #78: [connectNow] carries the user's connect intent across
     * the restart — the new instance gets a --connect-now argument
     * and connects on its own instead of waiting for a second
     * click when auto-connect is off.
     */
    suspend fun relaunchElevated(
        connectNow: Boolean = false,
    ): RelaunchResult {
        if (!relaunchInFlight.compareAndSet(false, true)) {
            return RelaunchResult.Waiting
        }
        try {
            return withContext(Dispatchers.IO) {
                relaunchElevatedLocked(connectNow)
            }
        } finally {
            relaunchInFlight.set(false)
        }
    }

    private fun relaunchElevatedLocked(
        connectNow: Boolean,
    ): RelaunchResult {
        val launcher = launcherPath()
            ?: return RelaunchResult.Failed(
                "找不到安装后的启动器。开发运行（java.exe 直接跑）下没有安装启动器，" +
                    "TUN 提权重启不可用。",
            )
        // #23: mint the one-time token and leave it where the new
        // instance can check it; clear any stale heartbeat first
        // so only this handoff can answer.
        val token = UUID.randomUUID().toString()
        val tokenWritten = runCatching {
            CoreBridge.workDir.mkdirs()
            handoffHeartbeatFile().delete()
            handoffTokenFile().writeText(
                "$token\n" +
                    "${System.currentTimeMillis() + HANDOFF_TOKEN_TTL_MS}\n",
            )
        }.isSuccess
        if (!tokenWritten) {
            return RelaunchResult.Failed(
                "没能准备提权交接（数据目录写不进去），程序还留在原地，TUN 没开。",
            )
        }
        val escaped = launcher.absolutePath.replace("'", "''")
        // #78: same ArgumentList string, space-separated, so the
        // new instance sees --connect-now as its own argument.
        val connectArg = if (connectNow) " --connect-now" else ""
        val exitCode = try {
            val process = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "try { \$p = Start-Process -FilePath '$escaped' " +
                    "-ArgumentList '$HANDOFF_ARG_PREFIX$token$connectArg' " +
                    "-Verb RunAs -PassThru; " +
                    "if (\$null -eq \$p) { exit 2 }; exit 0 } " +
                    // #75: a refused UAC prompt is HRESULT
                    // 0x800704C7 (ERROR_CANCELLED, signed
                    // -2147023673), usually wrapped so the
                    // Win32Exception sits in InnerException.
                    // Check the code first — the message text is
                    // localized (Chinese Windows never says
                    // "cancel") — and keep the text match only
                    // as a fallback.
                    "catch { if (\$_.Exception.HResult -eq -2147023673 -or " +
                    "(\$null -ne \$_.Exception.InnerException -and " +
                    "\$_.Exception.InnerException.HResult -eq -2147023673) -or " +
                    "\$_.Exception.Message -match 'cancel') { exit 1 }; exit 2 }",
            ).redirectErrorStream(true).start()
            // Drain the output so a chatty PowerShell cannot block
            // on a full pipe, then wait for its exit code.
            process.inputStream.bufferedReader().readText()
            process.waitFor()
        } catch (e: Exception) {
            clearHandoffFiles()
            return RelaunchResult.Failed(
                "提权重启失败（${e.message}），程序还留在原地，TUN 没开。",
            )
        }
        return when (exitCode) {
            0 -> awaitHandoffHeartbeat(token)
            1 -> {
                clearHandoffFiles()
                RelaunchResult.Failed(
                    "你点了取消，TUN 需要管理员权限才能开。想用 TUN 的话再点一次连接，" +
                        "UAC 弹出来时点“是”。",
                )
            }
            else -> {
                clearHandoffFiles()
                RelaunchResult.Failed(
                    "没能以管理员身份重启。请右键点 TuxunDL，选“以管理员身份运行”，" +
                        "再开 TUN。",
                )
            }
        }
    }

    /**
     * #23: Start-Process succeeding only proves a process was
     * created. Poll for the heartbeat carrying our token and a
     * different PID; only then is the elevated instance really
     * up. On timeout this instance stays put and says so — the
     * new instance, if it is alive at all, is waiting for the
     * mutex and exits on its own when that wait runs out, so
     * two instances never linger side by side.
     */
    private fun awaitHandoffHeartbeat(token: String): RelaunchResult {
        val deadline = System.currentTimeMillis() +
            HANDOFF_HEARTBEAT_TIMEOUT_MS
        val ownPid = ProcessHandle.current().pid()
        while (System.currentTimeMillis() < deadline) {
            val matched = runCatching {
                val file = handoffHeartbeatFile()
                if (!file.isFile) return@runCatching false
                val lines = file.readText().lines()
                lines.getOrNull(0)?.trim() == token &&
                    lines.getOrNull(1)?.trim()?.toLongOrNull()
                        ?.let { it != ownPid } == true
            }.getOrDefault(false)
            if (matched) {
                clearHandoffFiles()
                return RelaunchResult.Launched
            }
            runCatching { Thread.sleep(250) }
        }
        clearHandoffFiles()
        return RelaunchResult.Failed(
            "以管理员身份启动的新实例没能确认自己活着（可能启动就退出了），" +
                "所以这个实例没有退出。TUN 没开，可以再点一次连接重试。",
        )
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
