package com.tuxundl.windows

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Owns the mihomo core process, the same core the Android edition
 * embeds. The core ships as a sidecar executable in the install
 * directory (on Windows with `wintun.dll` beside it for TUN mode;
 * Linux needs no driver — the kernel provides /dev/net/tun), and
 * this bridge starts it with a generated config, waits for its REST
 * API, and stops it cleanly.
 *
 * Modes:
 * - System proxy (default): the core runs unelevated and the user's
 *   system proxy is pointed at the core's mixed port while connected.
 * - TUN: the config gains a `tun:` block (see ConfigFactory) and the
 *   core must run with administrator/root rights. On Windows the
 *   whole app restarts elevated (see Elevation); on Linux the app
 *   stays unprivileged and only the core is started as root through
 *   pkexec.
 */
object CoreBridge {

    /**
     * The platform-default data root, before any user override.
     * Windows keeps its historical ~/.tuxundl-windows folder; Linux
     * follows the XDG base directory convention
     * (~/.local/share/tuxundl, honouring $XDG_DATA_HOME); macOS
     * follows the platform convention
     * (~/Library/Application Support/tuxundl).
     */
    val defaultWorkDir: File = when {
        Platform.isLinux -> {
            // XDG spec: a relative XDG_DATA_HOME is invalid and
            // must be ignored — honouring it would scatter the
            // data dir relative to whatever cwd the launcher
            // happened to use.
            val xdgBase = System.getenv("XDG_DATA_HOME")
                ?.takeIf { it.startsWith("/") }
                ?: File(System.getProperty("user.home"), ".local/share").path
            File(xdgBase, "tuxundl")
        }
        Platform.isMac -> File(
            System.getProperty("user.home"),
            "Library/Application Support/tuxundl",
        )
        else -> File(System.getProperty("user.home"), ".tuxundl-windows")
    }

    private const val DATA_DIR_POINTER_NAME = "data-dir.txt"

    /**
     * File in the default data dir recording a user-chosen data dir
     * (one line: its absolute path). It has to live outside the data
     * it points at — the settings file sits inside the data dir, so
     * it cannot hold the pointer to itself.
     */
    private val dataDirPointer: File
        get() = File(defaultWorkDir, DATA_DIR_POINTER_NAME)

    /**
     * App data root: config, profiles and the core log live here.
     * This is the single resolution point for the data dir: it is
     * resolved once at startup from [defaultWorkDir] plus the
     * pointer file, and [changeDataDir] re-points it live. Every
     * consumer reads this property at call time (never caches it),
     * so flipping it moves all later file access to the new folder.
     */
    @Volatile
    var workDir: File = resolveDataDir()
        private set

    private fun resolveDataDir(): File {
        val pointed = runCatching {
            val pointer = dataDirPointer
            if (pointer.exists()) {
                pointer.readText().trim()
                    .takeIf { it.isNotEmpty() && File(it).isAbsolute }
                    ?.let { File(it) }
            } else {
                null
            }
        }.getOrNull()
        return pointed ?: defaultWorkDir
    }

    /** True when the data dir is a user-chosen one, not the default. */
    val usesCustomDataDir: Boolean
        get() = canonical(workDir) != canonical(defaultWorkDir)

    private fun canonical(file: File): File =
        runCatching { file.canonicalFile }.getOrDefault(file)

    /**
     * Move the data dir to [target]: copy everything across, record
     * the choice in the pointer file and switch [workDir] over, so
     * later file access uses the new folder right away. Pointing
     * back at the default removes the pointer instead. A core that
     * is already running keeps the home folder it was started with;
     * it picks the new dir up on its next start. False when the
     * target overlaps the current dir (#115), or when the copy
     * or the pointer write failed — [workDir] is untouched
     * then, so nothing is left half-switched.
     */
    fun changeDataDir(target: File): Boolean {
        val from = workDir
        val fromCanonical = canonical(from)
        val to = canonical(target)
        if (fromCanonical == to) return true
        // #115: refuse a target inside the current data dir, or
        // the other way round — copying a tree into itself would
        // nest recursively until paths overflow, leaving nested
        // garbage behind. Nothing is touched on refusal; the
        // settings page already shows a failure note for false.
        if (to.path.startsWith(fromCanonical.path + File.separator) ||
            fromCanonical.path.startsWith(to.path + File.separator)
        ) {
            log(
                "changeDataDir refused: $to overlaps the current " +
                    "data dir $fromCanonical",
            )
            return false
        }
        return runCatching {
            ensurePrivateDir(to)
            check(to.isDirectory) { "target is not a directory" }
            if (from.exists()) {
                from.listFiles()?.forEach { child ->
                    // The pointer records where the data lives; it
                    // belongs to the default dir, not to the data.
                    if (child.name == DATA_DIR_POINTER_NAME) return@forEach
                    check(
                        child.copyRecursively(
                            File(to, child.name),
                            overwrite = true,
                        ),
                    ) { "copy failed for ${child.name}" }
                }
            }
            if (to == canonical(defaultWorkDir)) {
                dataDirPointer.delete()
            } else {
                ensurePrivateDir(defaultWorkDir)
                // Atomic: a crash mid-write must not leave a
                // truncated pointer that strands the data.
                check(writeTextAtomic(dataDirPointer, to.absolutePath)) {
                    "pointer write failed"
                }
            }
            workDir = to
            tightenDataPermissions()
            true
        }.getOrDefault(false)
    }

    /**
     * The program's own file: the running executable (on Linux the
     * AppImage file itself when running from one). Shown in the
     * onboarding and the settings page so users can tell the
     * program's install location apart from their data folder.
     */
    fun programFile(): File {
        if (Platform.isLinux) {
            System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() }
                ?.let { return File(it) }
        }
        val command = runCatching {
            ProcessHandle.current().info().command().orElse("")
        }.getOrDefault("")
        return if (command.isNotBlank()) {
            File(command)
        } else {
            File(System.getProperty("user.dir"))
        }
    }

    // Compose state (not a plain flag) so the tray menu and the home
    // page both observe connection changes immediately.
    var running: Boolean by mutableStateOf(false)
        private set

    /** API client for the running core; null while stopped. */
    @Volatile
    var api: MihomoApi? = null
        private set

    /**
     * Why the last [start] failed, in user-facing words, when the
     * cause is one the user can act on (a busy port). Null when the
     * last start succeeded or failed for a generic reason — the UI
     * falls back to its "details in the log" message then.
     */
    @Volatile
    var lastStartError: String? = null
        private set

    /**
     * Why a start that DID bring the core up is still not a
     * working connection — on Linux and macOS, the system proxy
     * could not be set automatically (unsupported desktop /
     * gsettings or kwriteconfig refused, or no usable network
     * service / a non-admin
     * account), so traffic goes direct until the user sets
     * 127.0.0.1:<port> by hand. Compose state so the home-page
     * banner (Main) observes it; set on such a start, cleared at
     * the next start attempt and when the core stops. Null on
     * Windows, whose behaviour (rollback) is unchanged.
     */
    var lastStartWarning: String? by mutableStateOf(null)
        private set

    /**
     * Why [stopOrphanCore] last refused to kill the process on
     * the controller port (macOS identity check: the listener
     * could not be verified as this app's own mihomo), in
     * user-facing words for the home-page orphan note. Null
     * when the last orphan cleanup was not refused this way.
     */
    @Volatile
    var lastOrphanRefusal: String? = null
        private set

    /** True when nothing is bound to the port yet. */
    private fun isPortFree(port: Int): Boolean = runCatching {
        java.net.ServerSocket(port).use { }
        true
    }.getOrDefault(false)

    private var process: Process? = null

    /**
     * #26: one permit serialising the whole start/stop critical
     * section, so auto-connect and the power button can never both
     * pass the running check and launch two cores (the second would
     * overwrite [process] and orphan the first). A semaphore rather
     * than a monitor or coroutine Mutex: start() suspends in
     * waitReady() and may resume on another IO thread, and stop()
     * is a plain blocking call from the tray, the window and the
     * shutdown hook. Internal cleanup goes through stopLocked(),
     * never the public stop(), so nothing re-enters the permit.
     */
    private val lifecycleLock = Semaphore(1, true)

    /**
     * Controller port the current (or last launched) core was
     * started with (#33). Recorded at launch time in startLocked(),
     * never before the leftover cleanup, so a retained pkexec core
     * is probed on the port it actually bound even when the new
     * start() asks for a different one. The pkexec kill probe and
     * the orphan/alive probes read it from here instead of
     * hard-coding 9090; 9090 is only the pre-first-start default,
     * matching start()'s own default parameter.
     */
    private var activeControllerPort: Int = 9090

    /**
     * #107: this start's random controller secret, recorded at
     * launch time next to [activeControllerPort] for the same
     * reason: the probes must authenticate as the core that is
     * actually running, and a start that fails its pre-flight
     * checks must not rotate the secret away from a retained core.
     * Memory only — never written to settings, never logged, never
     * put in an error message. (It necessarily appears in the
     * generated config.yaml the core itself reads; that file is
     * the core's own input, rewritten on every start.) Empty
     * before the first start, when no core of ours exists; a
     * leftover core from an earlier session then answers the
     * probe with 401, which the orphan check reads as "occupied
     * by a core that is not ours", never as a free port.
     */
    @Volatile
    private var activeControllerSecret: String = ""

    /** A fresh controller secret: 32 random bytes as hex (#107). */
    private fun newControllerSecret(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }

    /**
     * Log rotation threshold: 5 MB. When app.log grows past this,
     * it is renamed to app.log.1 (only one old file is kept) and a
     * fresh app.log is started; core.log gets the same treatment at
     * core start. The 5 MB / 300-line pair is shared with the log
     * page's tail reader (LogsPage, E 棒) — do not change one side
     * without the other.
     */
    private const val LOG_ROTATE_BYTES = 5L * 1024 * 1024

    /**
     * #61: timestamp prefix for every app.log line, same shape as
     * Main.kt's crash line ("[yyyy-MM-dd HH:mm:ss] [ERROR] ..."),
     * so app.log can be lined up against core.log by time.
     * DateTimeFormatter is thread-safe, one shared instance is fine.
     */
    private val logStampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    init {
        // #5: JVM 正常退出（main 正常返回）或异常退出（未捕获异常）
        // 时兜底停核心、还原系统代理。注意：任务管理器“结束任务”、
        // kill -9 这类强制杀进程 JVM 根本收不到信号，shutdown hook
        // 不会跑——那条路无解，靠下次启动时的
        // isOrphanCoreRunning()/stopOrphanCore() 兜底。
        Runtime.getRuntime().addShutdownHook(
            Thread({ stopFromShutdownHook() }, "tuxundl-shutdown-hook"),
        )
        // Stock data dirs/files from older versions may be
        // world-readable; tighten once at startup (Linux/macOS).
        tightenDataPermissions()
    }

    /**
     * When the running core was started through pkexec (Linux TUN),
     * the pkill -f pattern that matches exactly this instance's
     * command line (the data-dir path in it is regex-escaped, #33,
     * so a dot in the path cannot match another mihomo's folder);
     * null for a normally started core. Cleared only once the core
     * is confirmed dead — a failed or cancelled kill keeps it so a
     * retry stop() can try again. See [killPkexecCore].
     */
    private var pkexecKillPattern: String? = null

    /** The profile the home page connects with, once subscriptions land. */
    fun profileFile(): File = File(workDir, "profiles/current.yaml")

    /**
     * Locate the bundled core executable. `tuxundl.coreDir` (set by the
     * packaged launcher) wins; otherwise look next to the working dir
     * for development runs.
     */
    fun coreExecutable(): File {
        val fileName = if (System.getProperty("os.name").contains("Windows", true)) {
            "mihomo.exe"
        } else {
            "mihomo"
        }
        val dir = System.getProperty("tuxundl.coreDir")
            ?.let { File(it) }
            ?: File(workDir, "core")
        return File(dir, fileName)
    }

    /**
     * Write the effective config and start the core. Returns false
     * when the profile is unusable, the executable cannot be
     * verified, a port is taken, the API never comes up, or (on
     * Windows) the system proxy cannot be taken over; the reason
     * the user can act on lands in [lastStartError].
     */
    suspend fun start(
        profileYaml: String,
        tunMode: Boolean,
        mixedPort: Int = 7890,
        controllerPort: Int = 9090,
    ): Boolean = withContext(Dispatchers.IO) {
        // #26: the permit covers the full start, waitReady included;
        // a concurrent stop() waits here instead of racing us.
        lifecycleLock.acquireUninterruptibly()
        try {
            startLocked(profileYaml, tunMode, mixedPort, controllerPort)
        } finally {
            lifecycleLock.release()
        }
    }

    /** [start] with the lifecycle permit already held. */
    private suspend fun startLocked(
        profileYaml: String,
        tunMode: Boolean,
        mixedPort: Int,
        controllerPort: Int,
    ): Boolean {
        if (running) return true
        lastStartError = null
        lastStartWarning = null

        // Mac has no TUN support: the root launch was never
        // verified on a real Mac, so refuse plainly instead of
        // starting a core that cannot create its tunnel. First,
        // before any other pre-flight writes or launches.
        if (tunMode && Platform.isMac) {
            val message = "Mac 版暂不支持 TUN 模式，请用系统代理模式连接"
            log(message)
            lastStartError = message
            return false
        }

        // Running the whole app as root on Linux/macOS: the
        // system proxy belongs to root's session, not the
        // desktop user's, so system-proxy mode would report
        // connected while the user's traffic goes direct —
        // refuse it plainly. Linux TUN is kept: the core needs
        // root anyway and then simply runs directly, no pkexec.
        // (Mac TUN never reaches here; it is refused above.)
        if ((Platform.isLinux || Platform.isMac) && Elevation.isRoot()) {
            if (!tunMode) {
                val message = if (Platform.isMac) {
                    "连接失败：检测到 TuxunDL 正以 root 身份运行，" +
                        "系统代理模式已拒绝——它改的是 root 会话的代理设置，" +
                        "你的桌面流量不会走核心，报“已连接”就是假的。" +
                        "请用普通用户重新打开 TuxunDL"
                } else {
                    "连接失败：检测到 TuxunDL 正以 root 身份运行，" +
                        "系统代理模式已拒绝——它改的是 root 会话的代理设置，" +
                        "你的桌面流量不会走核心，报“已连接”就是假的。" +
                        "请用普通用户重新打开 TuxunDL，或者改用 TUN 模式"
                }
                log("WARNING: app running as root (euid=0); " +
                    "system-proxy mode refused")
                log(message)
                lastStartError = message
                return false
            }
            log("WARNING: app running as root (euid=0); " +
                "TUN core will run directly as root, no pkexec")
        }

        // Linux TUN pre-flight, before anything is written or
        // launched: a usable /dev/net/tun, and pkexec when the
        // core still needs elevating. Failing here names the
        // missing piece instead of a core that starts, cannot
        // create its tunnel, and routes nothing.
        if (tunMode && Platform.isLinux) {
            if (!Elevation.tunDeviceUsable()) {
                val message = "连接失败：这台机器的 /dev/net/tun 不存在或打不开，" +
                    "TUN 模式开不了虚拟网卡（容器里常见：需要 --device=/dev/net/tun " +
                    "并放开 NET_ADMIN）。补上设备，或者改用系统代理模式"
                log(message)
                lastStartError = message
                return false
            }
            if (!Elevation.isRoot() && !Elevation.pkexecAvailable()) {
                val message = "连接失败：Linux 的 TUN 模式要用 pkexec " +
                    "以管理员身份启动核心，但这台机器上没找到 pkexec。" +
                    "安装 polkit（pkexec），或者改用系统代理模式"
                log(message)
                lastStartError = message
                return false
            }
        }
        // #33: activeControllerPort is deliberately NOT overwritten
        // here. The leftover cleanup below must probe the port the
        // retained core was started with; the new controllerPort is
        // recorded at launch time, once cleanup has passed.

        // #28: a core retained from an earlier failed start (it
        // refused to die) must be cleaned up before a new one is
        // launched, never silently overwritten and leaked. A
        // retained pkexec kill pattern counts as a leftover even
        // without a process reference (#33).
        val leftover = process
        if (leftover != null || pkexecKillPattern != null) {
            if (leftover?.isAlive == true || pkexecKillPattern != null) {
                if (!stopLocked()) {
                    val message = "连接失败：上次启动留下的核心还没停掉，" +
                        "端口可能还被它占着。先点一次断开把它停掉，再重新连接"
                    log(message)
                    lastStartError = message
                    return false
                }
            } else {
                process = null
                api = null
            }
        }

        // #31: refuse an empty or node-less profile up front instead
        // of generating a five-line config and reporting "connected"
        // with no proxies and no rules behind it.
        val problem = profileProblem(profileYaml)
        if (problem != null) {
            log(problem)
            lastStartError = problem
            return false
        }

        // #32: mihomo and wintun are verified separately on every
        // start, so a truncated core or a deleted wintun.dll heals
        // itself instead of poisoning every later launch.
        val exe = coreExecutable()
        if (!ensureBundled(exe.name, exe)) {
            val message = "连接失败：内置核心文件缺失、损坏或正被占用，" +
                "自动修复没成功。关掉可能占用它的程序后重试，" +
                "还不行就重新安装一遍"
            log("$message (${exe.absolutePath})")
            lastStartError = message
            return false
        }
        if (Platform.isWindows) {
            val wintun = File(exe.parentFile, "wintun.dll")
            val wintunOk = ensureBundled("wintun.dll", wintun)
            if (!wintunOk && tunMode) {
                val message = "连接失败：TUN 模式需要的 wintun.dll " +
                    "缺失、损坏或正被占用，自动修复没成功。" +
                    "关掉可能占用它的程序后重试，还不行就重新安装一遍"
                log("$message (${wintun.absolutePath})")
                lastStartError = message
                return false
            }
            // System-proxy mode does not need the driver; a failed
            // repair there is logged by ensureBundled and must not
            // block a connection that never touches TUN.
            if (tunMode) {
                // #41: the TUN checks used to live only in the UI,
                // so any caller bypassing it (auto-connect, a
                // future entry point) launched a core that could
                // not create its adapter and failed silently.
                // Self-check here, after the #32 unpack/verify
                // above: elevated, and wintun.dll really present
                // beside the core. Non-TUN and non-Windows starts
                // never reach this.
                if (!Elevation.isElevated()) {
                    val message = "连接失败：TUN 模式需要管理员权限，" +
                        "当前程序没有以管理员身份运行，核心开不了虚拟网卡。" +
                        "请以管理员身份重新打开 TuxunDL 再连接 TUN，" +
                        "或者改用系统代理模式"
                    log(message)
                    lastStartError = message
                    return false
                }
                if (!wintun.isFile) {
                    val message = "连接失败：TUN 模式需要的 wintun.dll " +
                        "不在核心旁边（解包后复查没找到）。" +
                        "重新安装一遍，或者改用系统代理模式"
                    log("$message (${wintun.absolutePath})")
                    lastStartError = message
                    return false
                }
            }
        }

        // Port pre-flight: if the mixed or controller port is already
        // taken (another proxy client, or a leftover core from a run
        // that did not exit cleanly), the core would die on its bind
        // and the only symptom here would be a generic API timeout.
        // Name the port and the fix instead.
        val busyPort = listOf(mixedPort, controllerPort)
            .firstOrNull { !isPortFree(it) }
        if (busyPort != null) {
            val message = if (busyPort == mixedPort) {
                "连接失败：混合端口 $busyPort 已被占用，多半是其他代理程序" +
                    "或上次残留的核心还在用它。到设置页把混合端口改成别的" +
                    "数字，或者关掉占用它的程序再试"
            } else {
                "连接失败：控制端口 $busyPort 已被占用，多半是其他代理程序" +
                    "或上次残留的核心还在用它。关掉占用它的程序再试"
            }
            log(message)
            lastStartError = message
            return false
        }

        // #31: config.yaml is replaced atomically; a failed write
        // leaves the previous config intact and is reported, never
        // thrown up through the power button.
        ensurePrivateDir(workDir)
        val configFile = File(workDir, "config.yaml")
        // #107: a fresh secret for every start, so a core left
        // over from an earlier session (or any other local
        // process) cannot be driven with, or impersonate, this
        // session's credentials. Held in this local until launch,
        // when it is recorded in activeControllerSecret.
        val controllerSecret = newControllerSecret()
        val configWritten = runCatching {
            val text = ConfigFactory.build(
                profileYaml, mixedPort, controllerPort, tunMode,
                SettingsStore.logLevel(),
                SettingsStore.coreMode(),
                controllerSecret,
                // Linux TUN runs the core as root: clamp the
                // profile keys a root core must not obey.
                clampRootTun = tunMode && Platform.isLinux,
            )
            writeTextAtomic(configFile, text)
        }.getOrElse {
            log("failed to write config: ${it.message}")
            false
        }
        if (!configWritten) {
            val message = "连接失败：配置文件写不进去，旧配置没有被覆盖。" +
                "检查数据目录是否可写、磁盘是否已满，然后再试"
            log(message)
            lastStartError = message
            return false
        }

        // Linux TUN: the core itself needs root (it creates the tun
        // device), so it is launched through pkexec while the app
        // stays unprivileged. Without pkexec there is no honest way
        // to do this — fail loudly instead of pretending. The root
        // core gets its own home folder (tun-home) so the files it
        // creates as root never block later unprivileged runs.
        var command = listOf(
            exe.absolutePath, "-d", workDir.absolutePath,
            "-f", configFile.absolutePath,
        )
        pkexecKillPattern = null
        var pkexecTunHome: File? = null
        if (tunMode && Platform.isLinux && Elevation.isRoot()) {
            // Root app, TUN kept: core runs directly, but still
            // in tun-home so root-created cache files never
            // block later unprivileged runs in the data dir.
            val tunHome = File(workDir, "tun-home")
            ensurePrivateDir(tunHome)
            command = listOf(
                exe.absolutePath, "-d", tunHome.absolutePath,
                "-f", configFile.absolutePath,
            )
        }
        if (tunMode && Platform.isLinux && !Elevation.isRoot()) {
            // pkexec presence was pre-flighted above.
            val tunHome = File(workDir, "tun-home")
            ensurePrivateDir(tunHome)
            pkexecTunHome = tunHome
            command = pkexecCoreCommand(exe, tunHome, configFile)
                ?: run {
                    val message = "连接失败：核心文件哈希复验没能准备好" +
                        "（读不了核心文件，或缺 sha256sum），" +
                        "TUN 没启动。检查核心文件完整性后重试，" +
                        "或者改用系统代理模式"
                    log(message)
                    lastStartError = message
                    return false
                }
            // #33: pkill -f takes a regex; escape both paths so
            // their dots and friends cannot match another mihomo
            // started from a look-alike folder, and anchor at the
            // start so the pattern cannot match the pkexec/pkill
            // command line itself (which contains the pattern).
            pkexecKillPattern = "^${regexEscape(exe.absolutePath)}" +
                " -d ${regexEscape(tunHome.absolutePath)}"
        }

        // #13: core.log 启动时若超 5 MB 先轮转再追加，避免它无限长大。
        val coreLog = File(workDir, "core.log")
        rotateLogIfOversized(coreLog)
        createPrivateFileIfAbsent(coreLog)
        // #29: remember where this run's log output begins, so a
        // bind failure can be read back without mistaking an older
        // run's identical error for this one's.
        val coreLogOffset = if (coreLog.exists()) coreLog.length() else 0L

        // #33: from here on the probes (alive/orphan/pkexec kill)
        // must talk to this core's controller port. Recording it
        // only now keeps a start that failed its pre-flight checks
        // from repointing the probes away from a retained core.
        activeControllerPort = controllerPort
        activeControllerSecret = controllerSecret
        val started = runCatching {
            val builder = ProcessBuilder(command)
                .directory(workDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(coreLog))
            if (!Platform.isWindows) {
                // A *_proxy inherited from the desktop session
                // (often pointing at this very core from a
                // previous run, or at another client) must not
                // steer the core's own outbound dials into a
                // loop. The core gets its routing from the
                // config, never from the environment.
                builder.environment().keys.removeAll {
                    it.lowercase().endsWith("_proxy")
                }
            }
            builder.start()
        }.getOrElse {
            log("failed to launch core: ${it.message}")
            pkexecKillPattern = null
            return false
        }
        process = started

        val client = MihomoApi(
            "http://127.0.0.1:$controllerPort",
            controllerSecret,
        )
        // pkexec: waiting for the user to type their password
        // is not the core failing to start, so authorization
        // gets its own minutes-long budget, separate from the
        // API budget that starts once the core process exists.
        val tunHomeForWait = pkexecTunHome
        val waitOutcome = if (tunHomeForWait != null) {
            waitReadyPkexec(
                started, client, exe, tunHomeForWait, controllerPort,
            )
        } else if (client.waitReady()) {
            WaitOutcome.READY
        } else {
            WaitOutcome.FAILED
        }
        if (waitOutcome != WaitOutcome.READY) {
            // #28/#29: kill with the same timed escalation as stop(),
            // and only drop the reference once death is confirmed.
            // A core that refuses to die stays referenced (and the
            // next start cleans it up first) instead of becoming an
            // unreferenced zombie holding the ports.
            log("core did not answer its API in time, killing it")
            val bindError = bindErrorFromCoreLog(
                coreLog, coreLogOffset, mixedPort, controllerPort,
            )
            val processStopped = terminateProcess(started)
            var pkexecStopped = killPkexecCore()
            if (waitOutcome == WaitOutcome.AUTH_TIMEOUT &&
                tunHomeForWait != null
            ) {
                // The authorization may have completed in the
                // same instant we gave up: the core can appear
                // after the cleanup above already saw a quiet
                // controller and dropped the kill pattern.
                // Re-probe after a delay; a core that answers
                // now gets its pattern back, so 断开 can still
                // stop it, and the message says so.
                delay(3_000)
                if (controllerAnswers(controllerPort)) {
                    pkexecKillPattern = "^${regexEscape(exe.absolutePath)}" +
                        " -d ${regexEscape(tunHomeForWait.absolutePath)}"
                    pkexecStopped = false
                    log(
                        "core answered after the authorization " +
                            "timeout cleanup; kill pattern restored",
                    )
                }
            }
            val authCancelled = tunHomeForWait != null &&
                !started.isAlive &&
                runCatching { started.exitValue() }.getOrNull()
                    ?.let { it == 126 || it == 127 } == true
            if (processStopped && pkexecStopped) {
                process = null
                api = null
                running = false
                val message = bindError ?: when {
                    authCancelled ->
                        "连接失败：管理员授权被取消了，TUN 核心没有启动。" +
                            "想用 TUN 的话再点一次连接，授权框里输入密码确认"
                    waitOutcome == WaitOutcome.AUTH_TIMEOUT ->
                        "连接失败：等管理员授权等太久了，TUN 没启动。" +
                            "再点一次连接，授权框出现后尽快输入密码"
                    else -> null
                }
                if (message != null) {
                    log(message)
                    lastStartError = message
                }
            } else {
                api = null
                running = false
                val message = bindError ?: if (
                    waitOutcome == WaitOutcome.AUTH_TIMEOUT
                ) {
                    "连接失败：等管理员授权超时后核心却启动了，" +
                        "而且还没停掉，端口可能还被它占着。" +
                        "先点一次断开把它停掉，再重新连接"
                } else {
                    "连接失败：核心没能正常启动，而且还没停掉，" +
                        "端口可能还被它占着。先点一次断开把它停掉，再重新连接"
                }
                log(message)
                lastStartError = message
            }
            return false
        }

        api = client
        running = true

        // In TUN mode the core routes everything itself; only the
        // system-proxy mode touches the user's proxy settings.
        if (!tunMode && !SystemProxy.enable(mixedPort)) {
            if (Platform.isWindows) {
                // #30: on Windows the registry proxy is the whole
                // point of this mode. If it cannot be taken over,
                // roll this start back instead of reporting
                // "connected" while traffic goes direct.
                val rolledBack = stopLocked()
                val message = if (rolledBack) {
                    "连接失败：系统代理没能接管（注册表写入失败），" +
                        "核心已经停下，没有假装连上。检查安全软件是否" +
                        "拦了注册表写入，然后再试"
                } else {
                    "连接失败：系统代理没能接管（注册表写入失败），" +
                        "核心还没停掉。先点一次断开把它停掉，再重新连接"
                }
                log(message)
                lastStartError = message
                return false
            }
            // Linux/macOS keep the honest manual-proxy path: an
            // unsupported desktop or no usable network service is
            // not a core failure. The warning is also carried to the UI
            // (lastStartWarning) so "connected" is never shown
            // while traffic still goes direct.
            if (Platform.isLinux || Platform.isMac) {
                val supported = runCatching { SystemProxy.isSupported() }
                    .getOrDefault(false)
                lastStartWarning = when {
                    supported ->
                        "核心已启动，但系统代理没能自动设置，流量暂时不会走核心。" +
                            "手动把系统代理设为 127.0.0.1:$mixedPort 才能用这条连接"
                    Platform.isMac ->
                        "核心已启动，但这台 Mac 没有可自动设置的网络服务，" +
                            "流量暂时不会走核心。" +
                            "手动把系统代理设为 127.0.0.1:$mixedPort 才能用这条连接"
                    else ->
                        "核心已启动，但这台机器没有可自动设置的系统代理" +
                            "（自动管理只支持 GNOME 系与 KDE 桌面），" +
                            "流量暂时不会走核心。" +
                            "手动把系统代理设为 127.0.0.1:$mixedPort 才能用这条连接"
                }
                log("WARNING: ${lastStartWarning}")
            }
            log(
                if (Platform.isLinux) {
                    "the system proxy was NOT set automatically: on " +
                        "Linux that needs a GNOME-family or KDE " +
                        "desktop. Set your " +
                        "system proxy to 127.0.0.1:$mixedPort manually " +
                        "to use this connection."
                } else {
                    "the system proxy was NOT set automatically: on " +
                        "macOS that needs an admin account and a " +
                        "network service networksetup can see. Set " +
                        "your system proxy to 127.0.0.1:$mixedPort " +
                        "manually to use this connection."
                },
            )
        }

        log("core started, version ${client.version()}")
        return true
    }

    /**
     * Stop the core and restore the user's proxy state. True only
     * when the core is confirmed dead and the proxy restore did not
     * fail; false keeps the process reference (and [running], when
     * it was set) so the caller can say so and the user can retry.
     * Blocks while a start is in flight (#26) and while the core
     * is being given its timed chance to exit (#27).
     */
    fun stop(): Boolean {
        lifecycleLock.acquireUninterruptibly()
        try {
            return stopLocked()
        } finally {
            lifecycleLock.release()
        }
    }

    /**
     * Shutdown-hook stop: never pops a pkexec authorization
     * dialog while the JVM is going away. The wrapper gets its
     * SIGTERM and the proxy is restored without a prompt; a
     * root core that survives is logged and left for the next
     * start's orphan handling, which can ask then.
     */
    private fun stopFromShutdownHook() {
        if (Platform.isMac) {
            stopFromShutdownHookMac()
            return
        }
        val acquired = runCatching {
            lifecycleLock.tryAcquire(5, TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (!acquired) {
            log("shutdown hook: lifecycle busy, skipping core stop")
            return
        }
        try {
            stopLocked(allowPkexecPrompt = false)
        } finally {
            lifecycleLock.release()
        }
    }

    /**
     * Mac shutdown hook (Cmd+Q / logout backstop behind the
     * QuitHandler in Main): a hard total budget so a wedged stop
     * can never hold the JVM — and with it the logout — hostage,
     * and the system proxy is restored first either way.
     * stopLocked() already disables the proxy before touching
     * the core; here it runs on a daemon worker joined only
     * until the deadline. When the lifecycle is busy (a start
     * or stop is in flight) the old behaviour skipped cleanup
     * entirely; on Mac the proxy restore is still attempted
     * directly, because a stranded proxy pointing at a dead
     * core breaks the whole machine's networking, while the
     * in-flight operation is about to die with the JVM anyway.
     * Windows/Linux keep the original hook above, unchanged.
     */
    private fun stopFromShutdownHookMac() {
        val deadline = System.currentTimeMillis() + 15_000
        val acquired = runCatching {
            lifecycleLock.tryAcquire(5, TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (!acquired) {
            log(
                "shutdown hook: lifecycle busy, restoring the " +
                    "system proxy only",
            )
            runCatching { SystemProxy.disable() }
            return
        }
        val worker = Thread(
            { stopLocked(allowPkexecPrompt = false) },
            "tuxundl-shutdown-stop",
        )
        worker.isDaemon = true
        worker.start()
        val remaining = deadline - System.currentTimeMillis()
        if (remaining > 0) {
            runCatching { worker.join(remaining) }
        }
        if (worker.isAlive) {
            // The proxy restore runs first inside stopLocked, so
            // by the deadline it has had its chance; do not wait
            // past the budget for the core itself.
            log(
                "shutdown hook: stop did not finish within the " +
                    "total budget, exiting anyway",
            )
        } else {
            lifecycleLock.release()
        }
    }

    /** [stop] with the lifecycle permit already held. */
    private fun stopLocked(allowPkexecPrompt: Boolean = true): Boolean {
        val proxyRestored = runCatching {
            val ok = SystemProxy.disable()
            // On Linux without a supported desktop / macOS
            // without a usable network service, disable() may
            // report false because
            // there was never anything of ours to restore — the
            // manual-proxy path. That is not a restore failure and
            // must not make every disconnect look like the core
            // refused to stop.
            ok || (!Platform.isWindows && !SystemProxy.isSupported())
        }.getOrElse {
            log("stop: restoring the system proxy threw: ${it.message}")
            false
        }
        if (!proxyRestored) {
            log("stop: system proxy restore failed, see the log above")
        }
        val proc = process
        val processStopped = proc == null || terminateProcess(proc)
        val pkexecStopped = killPkexecCore(allowPkexecPrompt)
        val coreStopped = processStopped && pkexecStopped
        if (coreStopped) {
            process = null
            api = null
            running = false
            lastStartWarning = null
        } else {
            // #27: never pretend a core that is still alive has
            // disconnected. The reference (and the pkexec pattern)
            // stays, so a retry stop() can finish the job.
            log("stop: core is still alive, keeping its reference for a retry")
        }
        return coreStopped && proxyRestored
    }

    /**
     * #27/#28: destroy, wait a bounded time, force-kill, wait again.
     * True only when the process is confirmed dead; the old code
     * waited forever in stop() and did not wait at all after a
     * failed start.
     */
    private fun terminateProcess(proc: Process): Boolean {
        if (!proc.isAlive) return true
        runCatching { proc.destroy() }
        val exited = runCatching {
            proc.waitFor(5, TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (exited || !proc.isAlive) return true
        log("core did not exit within 5s, forcing it down")
        runCatching { proc.destroyForcibly() }
        runCatching { proc.waitFor(5, TimeUnit.SECONDS) }
        return !proc.isAlive
    }

    /**
     * #31: why this profile cannot be connected with, or null when
     * it carries usable nodes. A profile must be non-blank and hold
     * a top-level proxies list or proxy-providers map with actual
     * content; anything else would start a core with no nodes.
     */
    private fun profileProblem(profileYaml: String): String? {
        if (profileYaml.isBlank()) {
            return "连接失败：订阅内容是空的，没有可用的代理节点。" +
                "先更新一次订阅，再重新连接"
        }
        val usable = hasUsableTopLevel(profileYaml, "proxies") ||
            hasUsableTopLevel(profileYaml, "proxy-providers")
        return if (usable) {
            null
        } else {
            "连接失败：订阅内容里没有可用的代理节点" +
                "（缺 proxies / proxy-providers，或里面是空的）。" +
                "先更新一次订阅，再重新连接"
        }
    }

    /**
     * True when the column-0 [key] holds content: a non-empty flow
     * value on the same line, list items under it (proxies), or
     * child keys under it (proxy-providers).
     */
    private fun hasUsableTopLevel(yaml: String, key: String): Boolean {
        val lines = yaml.lines()
        for (index in lines.indices) {
            val line = lines[index]
            if (!line.startsWith("$key:")) continue
            val inline = line.substringAfter(':').trim()
            if (inline.isNotEmpty()) {
                val emptyFlow = inline == "[]" || inline == "[ ]" ||
                    inline == "{}" || inline == "{ }" ||
                    inline == "null" || inline == "~"
                if (!emptyFlow) return true
                continue
            }
            for (next in index + 1 until lines.size) {
                val child = lines[next]
                if (child.isBlank() || child.trimStart().startsWith("#")) {
                    continue
                }
                val trimmed = child.trimStart()
                // YAML allows a sequence at the same indent as its
                // key, so a column-0 "- " still belongs to proxies.
                if (key == "proxies" &&
                    (trimmed == "-" || trimmed.startsWith("- "))
                ) {
                    return true
                }
                val indented = child.startsWith(" ") || child.startsWith("\t")
                if (!indented) break
                if (key == "proxy-providers" && trimmed.contains(':')) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * #31: write [text] to [file] via a temp file in the same
     * folder and an atomic rename, so a crash mid-write can never
     * leave a half-written file behind. False (old file intact)
     * when the write or the rename fails.
     */
    private fun writeTextAtomic(file: File, text: String): Boolean {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val result = runCatching {
            // The tmp file is created and tightened to 0600
            // BEFORE any content lands in it (Linux/macOS), so
            // the secret-bearing config is never briefly
            // world-readable between write and rename.
            if (!Platform.isWindows) {
                runCatching { tmp.delete() }
                check(tmp.createNewFile()) { "tmp create failed" }
                setPrivateFilePermissions(tmp)
            }
            tmp.writeText(text)
            try {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
        if (result.isFailure) {
            log(
                "atomic write of ${file.name} failed: " +
                    "${result.exceptionOrNull()?.message}",
            )
            runCatching { tmp.delete() }
        } else {
            setPrivateFilePermissions(file)
        }
        return result.isSuccess
    }

    // ---- sensitive-file permissions (Linux/macOS) ----
    //
    // config.yaml carries the controller secret, profiles and
    // subscriptions carry node credentials, backups carry both.
    // On Linux and macOS the data dir and its profiles/backups
    // folders are 0700 and those files 0600. Windows keeps its
    // historical behaviour untouched (no POSIX permissions).

    private val privateDirPermissions: Set<PosixFilePermission> =
        PosixFilePermissions.fromString("rwx------")
    private val privateFilePermissions: Set<PosixFilePermission> =
        PosixFilePermissions.fromString("rw-------")

    /** mkdirs plus 0700 on Linux/macOS; plain mkdirs on Windows. */
    internal fun ensurePrivateDir(dir: File) {
        runCatching {
            if (!Platform.isWindows && !dir.exists()) {
                // Parents (e.g. ~/.local/share) keep their
                // own permissions; only our dir is tightened.
                dir.absoluteFile.parentFile?.mkdirs()
                Files.createDirectory(
                    dir.toPath(),
                    PosixFilePermissions.asFileAttribute(
                        privateDirPermissions,
                    ),
                )
            } else {
                dir.mkdirs()
            }
            if (!Platform.isWindows && dir.isDirectory &&
                Files.getPosixFilePermissions(dir.toPath()) !=
                privateDirPermissions
            ) {
                Files.setPosixFilePermissions(
                    dir.toPath(), privateDirPermissions,
                )
            }
        }
    }

    /** 0600 on Linux/macOS, no-op on Windows. Best-effort. */
    internal fun setPrivateFilePermissions(file: File) {
        if (Platform.isWindows) return
        runCatching {
            if (file.isFile &&
                Files.getPosixFilePermissions(file.toPath()) !=
                privateFilePermissions
            ) {
                Files.setPosixFilePermissions(
                    file.toPath(), privateFilePermissions,
                )
            }
        }
    }

    /** Create [file] empty at 0600 when absent (Linux/macOS). */
    private fun createPrivateFileIfAbsent(file: File) {
        if (Platform.isWindows) return
        runCatching {
            if (!file.exists()) {
                file.parentFile?.let { ensurePrivateDir(it) }
                if (file.createNewFile()) {
                    setPrivateFilePermissions(file)
                }
            }
        }
    }

    /**
     * Tighten stock sensitive files once per call site
     * (startup, data-dir move): directories 0700, the known
     * secret-bearing files and everything under profiles/ and
     * backups/ 0600. Other writers (subscriptions, backups)
     * create their tmp files inside these 0700 folders, so
     * their content is covered even before their own rename;
     * they can also call [setPrivateFilePermissions] /
     * [ensurePrivateDir] directly. Linux/macOS only,
     * best-effort, never throws into startup.
     */
    internal fun tightenDataPermissions() {
        if (Platform.isWindows) return
        runCatching {
            ensurePrivateDir(workDir)
            ensurePrivateDir(defaultWorkDir)
            for (name in listOf("profiles", "backups", "tun-home")) {
                val dir = File(workDir, name)
                if (dir.exists()) ensurePrivateDir(dir)
            }
            for (name in listOf(
                "config.yaml", "subscriptions.json",
                "subscriptions.json.corrupt", "settings.json",
                "settings.json.corrupt", "current-subscription-id.txt",
                "app.log", "app.log.1", "core.log", "core.log.1",
                DATA_DIR_POINTER_NAME,
            )) {
                setPrivateFilePermissions(File(workDir, name))
                setPrivateFilePermissions(File(defaultWorkDir, name))
            }
            for (name in listOf("profiles", "backups")) {
                File(workDir, name).walkTopDown()
                    .filter { it.isFile }
                    .forEach { setPrivateFilePermissions(it) }
            }
        }
    }

    /**
     * #29: when this run's core.log output shows a bind failure
     * (the port was free at pre-flight and grabbed before the core
     * bound it), name the port and the fix instead of leaving the
     * UI with a generic timeout. Only the bytes written since
     * [offset] are read, capped at the last 64 KB.
     */
    private fun bindErrorFromCoreLog(
        coreLog: File,
        offset: Long,
        mixedPort: Int,
        controllerPort: Int,
    ): String? = runCatching {
        if (!coreLog.exists()) return@runCatching null
        val length = coreLog.length()
        if (length <= offset) return@runCatching null
        val from = maxOf(offset, length - 64L * 1024)
        val text = java.io.RandomAccessFile(coreLog, "r").use { raf ->
            raf.seek(from)
            val bytes = ByteArray((length - from).toInt())
            raf.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
        val bindLine = text.lineSequence().firstOrNull { line ->
            val lower = line.lowercase()
            "address already in use" in lower ||
                "only one usage of each socket address" in lower ||
                ("bind" in lower && "already" in lower)
        } ?: return@runCatching null
        val port = Regex(":(\\d{2,5})\\b").findAll(bindLine)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in 1..65535 }
        when (port) {
            mixedPort -> "连接失败：混合端口 $mixedPort 在启动瞬间被别的程序" +
                "抢先占用了。到设置页把混合端口改成别的数字，" +
                "或者关掉占用它的程序再试"
            controllerPort -> "连接失败：控制端口 $controllerPort 在启动瞬间" +
                "被别的程序抢先占用了。关掉占用它的程序再试"
            null -> "连接失败：端口在启动瞬间被别的程序抢先占用了" +
                "（混合端口 $mixedPort / 控制端口 $controllerPort）。" +
                "关掉占用端口的程序，或者到设置页换一个混合端口再试"
            else -> "连接失败：端口 $port 在启动瞬间被别的程序抢先占用了。" +
                "关掉占用它的程序再试"
        }
    }.getOrNull()

    /**
     * #4（核心侧）：核心是不是真活着。只看 process?.isAlive 不够——
     * 进程可能还活着但 API 已经僵死；只看 API 也不够——进程死后端口
     * 可能被别的程序接手。只有“进程活着且 /version 探活成功”才算活。
     * process 为 null（没启动过／已停）时 false。
     *
     * 同步调用，最坏阻塞约 2 秒（探活连接＋读取各 1 秒超时），只在
     * 核心进程活着但 API 不响应时才会等满；调用方应在 Dispatchers.IO
     * 上调，别直接放在 UI 线程的轮询里。
     */
    fun isAlive(): Boolean {
        val proc = process ?: return false
        if (!proc.isAlive) return false
        // #107: only a 200 to our own secret counts. A 401 means
        // whatever answers on the port is not the core we started
        // (its secret is not ours), so it must not read as alive.
        return probeControllerSync(activeControllerPort) ==
            ControllerAnswer.OURS
    }

    /**
     * #5：是不是有上次残留的孤儿核心在跑。判定三条缺一不可：
     * 混合端口或控制器端口被占，且控制器 /version 能通（说明占着端口
     * 的确实是 mihomo，不是别的程序），且那进程不是本 App 自己的子进程
     * （自己刚启动的核心也满足前两条，不能误判成孤儿）。
     */
    fun isOrphanCoreRunning(): Boolean {
        // Our own core answers /version too — never mistake it for
        // an orphan.
        if (running && process?.isAlive == true) return false
        val portBusy = !isPortFree(SettingsStore.mixedPort()) ||
            !isPortFree(activeControllerPort)
        if (!portBusy) return false
        // #107: a leftover core from an earlier session holds a
        // secret this session never knew, so it answers 401
        // instead of the old unauthenticated 200. That is still
        // "a core is sitting on the port" and must take the same
        // orphan-confirmation path — never read as a free port
        // just because we cannot authenticate to it. But a 401
        // alone could also be some other guarded service that
        // grabbed the port, so on Linux the listener's process
        // name is checked when it is visible: a visible
        // non-mihomo listener is not our orphan. An invisible
        // one (a root TUN core ss cannot attribute for us)
        // stays an orphan candidate — stopOrphanCore's pkexec
        // pattern only ever matches our own core, so nothing
        // else can be killed by mistake.
        val answer = probeControllerSync(activeControllerPort)
        if (answer == ControllerAnswer.NONE) return false
        if (answer == ControllerAnswer.UNAUTHORIZED && Platform.isLinux) {
            val pid = findPidListeningOn(activeControllerPort)
            val cmdline = pid?.let { processCmdline(it) }
            if (cmdline != null && "mihomo" !in cmdline) {
                log(
                    "isOrphanCoreRunning: port $activeControllerPort " +
                        "answers 401 but pid $pid is not mihomo; " +
                        "not treating it as an orphan core",
                )
                return false
            }
        }
        if (answer == ControllerAnswer.UNAUTHORIZED && Platform.isMac) {
            // Same check through ps: a visible listener that is
            // not this app's mihomo (command carries neither
            // mihomo nor our data dir) is somebody else's
            // program on the port, not a leftover core — the
            // orphan dialog must not claim otherwise. An
            // unreadable command stays a candidate here;
            // stopOrphanCore re-verifies and refuses to kill
            // anything it cannot identify.
            val pid = findPidListeningOn(activeControllerPort)
            val command = pid?.let { macProcessCommand(it) }
            if (command != null && !isOwnMacCoreCommand(command)) {
                log(
                    "isOrphanCoreRunning: port $activeControllerPort " +
                        "answers 401 but pid $pid is not this app's " +
                        "mihomo; not treating it as an orphan core",
                )
                return false
            }
        }
        return true
    }

    /** /proc/<pid>/cmdline as one space-joined string, or null. */
    private fun processCmdline(pid: Long): String? = runCatching {
        val raw = File("/proc/$pid/cmdline").readBytes()
        if (raw.isEmpty()) {
            null
        } else {
            String(raw, Charsets.UTF_8).replace('\u0000', ' ').trim()
        }
    }.getOrNull()

    /**
     * Run a helper and capture its combined output with a hard
     * timeout: drained on a side thread while the wait is
     * bounded, so a hung helper is killed instead of blocking
     * the caller in a read that only returns when it exits
     * (the same shape as SystemProxy's runHelperCapture).
     * Exit-success to output; null when it cannot even launch.
     */
    private fun runHelperCapture(
        args: List<String>,
        timeoutSeconds: Long = 5,
    ): Pair<Boolean, String>? = runCatching {
        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()
        val captured = StringBuilder()
        val drain = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(captured) { captured.appendLine(line) }
                }
            }
        }
        drain.isDaemon = true
        drain.start()
        val ok = if (process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.exitValue() == 0
        } else {
            process.destroyForcibly()
            false
        }
        drain.join(1000)
        ok to synchronized(captured) { captured.toString() }
    }.getOrNull()

    /** macOS: a process's full command line via ps, or null. */
    private fun macProcessCommand(pid: Long): String? {
        val (_, output) = runHelperCapture(
            listOf("/usr/bin/ps", "-p", pid.toString(), "-o", "command="),
        ) ?: return null
        return output.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * macOS orphan identity: the command must name mihomo AND
     * carry this app's data dir (the core is always launched
     * with -d <workDir>), so another client's core — or any
     * other program that grabbed the port — never matches.
     */
    private fun isOwnMacCoreCommand(command: String): Boolean =
        "mihomo" in command && workDir.absolutePath in command

    /**
     * #5：杀掉孤儿核心。按控制器端口找 PID 再杀，尽力而为：找不到 PID、
     * 杀不掉、杀完端口还没释放，都诚实返回 false 并记日志，不撒谎。
     * 绝不杀自己的进程或自己的子进程（那是 stop() 的活）。
     *
     * 同步调用，最坏阻塞约 2 秒（等端口释放）。
     */
    fun stopOrphanCore(): Boolean {
        lastOrphanRefusal = null
        val controllerPort = activeControllerPort
        val pid = findPidListeningOn(controllerPort)
        val ownPid = ProcessHandle.current().pid()
        val childPid = process?.pid()
        if (pid != null && (pid == ownPid || pid == childPid)) {
            log("stopOrphanCore: refusing to kill our own process (pid $pid)")
            return false
        }
        if (pid != null) {
            // Never kill by port alone: on Linux the listener's
            // command line must actually be a mihomo before any
            // signal is sent (another program may have taken
            // the port since the orphan check).
            val cmdline = if (Platform.isLinux) processCmdline(pid) else null
            if (cmdline != null && "mihomo" !in cmdline) {
                log(
                    "stopOrphanCore: pid $pid on controller port " +
                        "$controllerPort is not mihomo, refusing to kill it",
                )
                return false
            }
            if (Platform.isMac) {
                // Never kill by port alone on macOS either: ps
                // must prove the listener is this app's own
                // mihomo (mihomo + our data dir in its command)
                // before any signal. Unverifiable means refuse
                // and say the port is occupied by something
                // else, instead of killing a stranger's process.
                val command = macProcessCommand(pid)
                if (command == null || !isOwnMacCoreCommand(command)) {
                    log(
                        "stopOrphanCore: pid $pid on controller port " +
                            "$controllerPort could not be verified as " +
                            "this app's mihomo, refusing to kill it",
                    )
                    lastOrphanRefusal =
                        "控制端口被别的程序占着，不是本程序残留的核心，" +
                            "所以没有结束它；请关掉占用端口的程序后再点连接"
                    return false
                }
            }
            if (terminatePid(pid, controllerPort)) return true
            log(
                "stopOrphanCore: could not stop pid $pid directly" +
                    if (Platform.isLinux) {
                        " (a root TUN core needs pkexec), falling through"
                    } else {
                        ""
                    },
            )
            if (!Platform.isLinux) return false
        } else {
            log(
                "stopOrphanCore: no process found listening on " +
                    "controller port $controllerPort" +
                    if (Platform.isLinux) {
                        " (a root core is invisible to ss/lsof " +
                            "without rights), trying pkexec"
                    } else {
                        ""
                    },
            )
            if (!Platform.isLinux) return false
        }
        // Linux TUN orphan: root-owned, so neither ss nor a
        // plain signal can reach it. pkexec pkill with the same
        // anchored, escaped pattern the live core uses — it can
        // only ever match this app's own core home — SIGTERM
        // first, SIGKILL only if the port stays busy.
        return killOrphanViaPkexec(controllerPort)
    }

    /**
     * SIGTERM, wait for the port, then SIGKILL. True only when
     * the controller port is actually free afterwards.
     */
    private fun terminatePid(pid: Long, controllerPort: Int): Boolean {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return false
        if (!handle.isAlive) return isPortFree(controllerPort)
        val termSent = runCatching { handle.destroy() }.getOrDefault(false)
        if (termSent && waitPortFree(controllerPort, 2_000)) return true
        if (!handle.isAlive) return isPortFree(controllerPort)
        val killSent = runCatching { handle.destroyForcibly() }
            .getOrDefault(false)
        if (killSent && waitPortFree(controllerPort, 2_000)) return true
        return !handle.isAlive && isPortFree(controllerPort)
    }

    private fun waitPortFree(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isPortFree(port)) return true
            Thread.sleep(100)
        }
        return isPortFree(port)
    }

    /** pkexec pkill route for a root TUN orphan; see above. */
    private fun killOrphanViaPkexec(controllerPort: Int): Boolean {
        if (!Elevation.pkexecAvailable()) {
            log("stopOrphanCore: pkexec unavailable, orphan left running")
            return false
        }
        val exe = coreExecutable()
        val tunHome = File(workDir, "tun-home")
        val pattern = "^${regexEscape(exe.absolutePath)}" +
            " -d ${regexEscape(tunHome.absolutePath)}"
        for (signal in listOf("-TERM", "-KILL")) {
            val exit = runPkexecPkill(pattern, signal)
            log("stopOrphanCore: pkexec pkill $signal exited with $exit")
            if (waitPortFree(controllerPort, 2_000)) return true
            // 126/127: authorization cancelled/refused — a
            // second prompt for SIGKILL would just nag.
            if (exit == 126 || exit == 127) break
        }
        log(
            "stopOrphanCore: controller port $controllerPort " +
                "still busy after pkexec pkill",
        )
        return false
    }

    /**
     * One pkexec pkill, waited on with a bound: the
     * authorization dialog gets minutes, not forever. Null on
     * timeout (wrapper destroyed) or launch failure.
     */
    private fun runPkexecPkill(pattern: String, signal: String): Int? =
        runCatching {
            val proc = ProcessBuilder(
                Elevation.helperPath("pkexec"),
                Elevation.helperPath("pkill"),
                signal, "-f", pattern,
            ).redirectErrorStream(true).start()
            if (proc.waitFor(90, TimeUnit.SECONDS)) {
                proc.exitValue()
            } else {
                log("pkexec pkill $signal timed out waiting for authorization")
                proc.destroyForcibly()
                null
            }
        }.getOrNull()

    /**
     * 找出正在监听 [port] 的进程 PID。Windows 上走 netstat -ano，
     * Linux 上走 ss -ltnp（没有 ss 时退到 lsof），macOS 上走 lsof。
     * 哪个工具都没有／解析失败就返回 null——调用方按“找不到”诚实
     * 处理，不编一个 PID 出来。
     */
    private fun findPidListeningOn(port: Int): Long? = runCatching {
        when {
            Platform.isWindows -> {
                val output = runCatching {
                    ProcessBuilder("netstat", "-ano")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull() ?: return@runCatching null
                output.lineSequence()
                    .map { it.trim().split(Regex("\\s+")) }
                    .firstOrNull { parts ->
                        parts.size >= 5 &&
                            parts[0].equals("TCP", ignoreCase = true) &&
                            parts[1].substringAfterLast(':') == port.toString() &&
                            parts[3].equals("LISTENING", ignoreCase = true)
                    }
                    ?.get(4)?.toLongOrNull()
            }
            Platform.isLinux -> {
                // ss -ltnp prints users:(("mihomo",pid=1234,fd=...))
                // in the last column; fall back to lsof when ss is absent.
                val fromSs = runCatching {
                    ProcessBuilder(Elevation.helperPath("ss"), "-ltnp")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull()
                    ?.lineSequence()
                    // Exact column match: State, Recv-Q, Send-Q,
                    // Local Address:Port, Peer, Process. A
                    // substring search for ":$port" also hits
                    // peer addresses and longer ports (19090
                    // contains :9090's digits), which could hand
                    // back a stranger's PID to kill.
                    ?.map { it.trim().split(Regex("\\s+")) }
                    ?.firstOrNull { parts ->
                        parts.size >= 5 &&
                            parts[0] == "LISTEN" &&
                            parts[3].substringAfterLast(':') ==
                            port.toString()
                    }
                    ?.joinToString(" ")
                    ?.let {
                        Regex("pid=(\\d+)").find(it)
                            ?.groupValues?.getOrNull(1)?.toLongOrNull()
                    }
                fromSs ?: runCatching {
                    ProcessBuilder(
                        Elevation.helperPath("lsof"),
                        "-t", "-i", ":$port", "-sTCP:LISTEN",
                    )
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull()
                    ?.lineSequence()?.firstOrNull()?.trim()?.toLongOrNull()
            }
            else -> {
                // macOS: absolute lsof path (never a PATH lookup
                // for a binary whose answer decides a kill) and
                // a 5-second bound, so a wedged lsof cannot hang
                // the orphan check. lsof exits non-zero when
                // nothing listens; the output is parsed either
                // way and simply yields no pid then.
                runHelperCapture(
                    listOf(
                        "/usr/sbin/lsof", "-t",
                        "-iTCP:$port", "-sTCP:LISTEN",
                    ),
                )?.second
                    ?.lineSequence()?.firstOrNull()?.trim()?.toLongOrNull()
            }
        }
    }.getOrNull()

    /** What answered on the controller port (#107). */
    private enum class ControllerAnswer {
        /** 200 with a mihomo /version body, to our own secret. */
        OURS,

        /**
         * 401: something is listening and demands a secret that
         * is not ours — a leftover core from an earlier session
         * (its secret rotated away) or another guarded service.
         * Occupied, but not ours.
         */
        UNAUTHORIZED,

        /** No answer, or an answer that is not a core's. */
        NONE,
    }

    /**
     * 同步探活控制器 /version，带当前 secret（#107）。200 且 body 里
     * 有 "version" 字段是 OURS；401 是 UNAUTHORIZED（端口上有东西、
     * 但不是我们的核心）；其余（连不上、别的程序回的别的格式）是
     * NONE。连接／读取各 1 秒超时。secret 只进请求头，绝不进日志。
     */
    private fun probeControllerSync(
        controllerPort: Int,
    ): ControllerAnswer = runCatching {
        val connection =
            java.net.URL("http://127.0.0.1:$controllerPort/version")
                .openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 1000
            connection.readTimeout = 1000
            connection.requestMethod = "GET"
            val secret = activeControllerSecret
            if (secret.isNotEmpty()) {
                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $secret",
                )
            }
            when (connection.responseCode) {
                200 -> {
                    val body = connection.inputStream.bufferedReader()
                        .use { it.readText() }
                    if (body.contains("\"version\"")) {
                        ControllerAnswer.OURS
                    } else {
                        ControllerAnswer.NONE
                    }
                }
                401 -> ControllerAnswer.UNAUTHORIZED
                else -> ControllerAnswer.NONE
            }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(ControllerAnswer.NONE)

    /**
     * Escape [text] for use inside a pkill -f pattern: pkill takes
     * an extended regex, so every metacharacter in a data-dir path
     * (the dot in ~/.local is the common one) must be backslashed
     * or it matches look-alike folders of other mihomo processes
     * (#33). In an extended regex a backslashed metacharacter is
     * the literal character.
     */
    private fun regexEscape(text: String): String = buildString {
        for (ch in text) {
            if (ch in "\\.^$|()[]{}*+?") append('\\')
            append(ch)
        }
    }

    /**
     * Cleanup for a core started through pkexec (Linux TUN):
     * destroying the pkexec wrapper does not guarantee the
     * root-owned core died with it, so when the controller still
     * answers afterwards, ask pkexec to kill exactly this instance
     * (matched by its unique home folder). The probe uses the
     * controller port this core was started with (#33), not a
     * hard-coded 9090. True only when the core is confirmed dead
     * (controller no longer answering); the pattern is cleared
     * only then. A failed kill or a cancelled authorization
     * dialog keeps the pattern, logs the pkill exit code, and
     * returns false so a retry stop() can try again.
     */
    private fun killPkexecCore(allowPrompt: Boolean = true): Boolean {
        val pattern = pkexecKillPattern ?: return true
        val controllerPort = activeControllerPort
        if (!controllerAnswers(controllerPort)) {
            // Already dead (it went down with the wrapper): no
            // authorization dialog needed, pattern can go.
            pkexecKillPattern = null
            return true
        }
        if (!allowPrompt) {
            // Shutdown hook: no authorization dialog while the
            // JVM exits. The root core is left for the next
            // start's orphan handling, which can ask then.
            log(
                "pkexec core still answering on controller port " +
                    "$controllerPort at shutdown; not prompting, " +
                    "next start's orphan handling will offer cleanup",
            )
            return false
        }
        val killExit = runPkexecPkill(pattern, "-TERM")
        if (killExit != 0) {
            // 126/127 from pkexec mean the authorization was
            // cancelled or refused; 1 from pkill means nothing
            // matched; null means the wait timed out. Either
            // way the outcome is logged, not discarded, and
            // death is still re-checked below before the
            // pattern is dropped.
            log(
                "pkexec pkill exited with $killExit " +
                    "(authorization cancelled, or no process matched); " +
                    "re-checking whether the core is really gone",
            )
        }
        // Give the root core a moment to actually release the port.
        repeat(20) {
            if (!controllerAnswers(controllerPort)) {
                pkexecKillPattern = null
                return true
            }
            Thread.sleep(100)
        }
        log(
            "pkexec core still answering on controller port " +
                "$controllerPort after pkill (exit $killExit); " +
                "keeping the kill pattern for a retry stop()",
        )
        return false
    }

    /**
     * A bare TCP connect, no HTTP and no secret (#107): any
     * listener at all — including our own core answering 401
     * to a stale secret — counts as "still answering", which
     * is the safe direction for a kill confirmation.
     */
    private fun controllerAnswers(controllerPort: Int): Boolean =
        runCatching {
            java.net.Socket().use { socket ->
                socket.connect(
                    java.net.InetSocketAddress("127.0.0.1", controllerPort),
                    300,
                )
                true
            }
        }.getOrDefault(false)

    /** How a pkexec launch's wait ended. */
    private enum class WaitOutcome { READY, FAILED, AUTH_TIMEOUT }

    /**
     * Wait for a pkexec-launched core, with authorization and
     * API readiness on separate clocks: while no core process
     * exists yet the user may still be typing their password,
     * so that phase gets five minutes (and ends at once if the
     * pkexec wrapper exits — cancelled or refused); once the
     * core process is seen, the usual 15-second API budget
     * runs from there. A core that never appears within the
     * authorization budget is AUTH_TIMEOUT, which the caller
     * cleans up and then re-probes, in case authorization
     * completed in the same instant.
     */
    private suspend fun waitReadyPkexec(
        started: Process,
        client: MihomoApi,
        exe: File,
        tunHome: File,
        controllerPort: Int,
    ): WaitOutcome {
        val authDeadline = System.currentTimeMillis() + 5 * 60_000L
        var coreSeenAt: Long? = null
        while (true) {
            if (!started.isAlive) {
                // Wrapper gone: either authorization was
                // refused, or the core started and died. One
                // last probe covers a core that outlived its
                // wrapper and is already answering.
                return if (client.waitReady(attempts = 5, totalTimeoutMs = 1_000)) {
                    WaitOutcome.READY
                } else {
                    WaitOutcome.FAILED
                }
            }
            if (client.waitReady(attempts = 5, totalTimeoutMs = 1_000)) {
                return WaitOutcome.READY
            }
            val now = System.currentTimeMillis()
            if (coreSeenAt == null &&
                (controllerAnswers(controllerPort) ||
                    coreProcessRunning(exe, tunHome))
            ) {
                coreSeenAt = now
                log("pkexec authorization done, core process is up; " +
                    "waiting for its API")
            }
            val seenAt = coreSeenAt
            if (seenAt != null && now - seenAt > 15_000) {
                return WaitOutcome.FAILED
            }
            if (seenAt == null && now > authDeadline) {
                return WaitOutcome.AUTH_TIMEOUT
            }
            delay(200)
        }
    }

    /**
     * True when a process whose command line is this core with
     * this tun home exists. Root processes' cmdline is normally
     * readable; under hidepid it is not, and the controller
     * probe in the caller covers that case instead.
     */
    private fun coreProcessRunning(exe: File, tunHome: File): Boolean =
        runCatching {
            File("/proc").listFiles { file ->
                file.name.all { it.isDigit() }
            }?.any { procDir ->
                val cmdline = processCmdline(procDir.name.toLong())
                cmdline != null &&
                    cmdline.startsWith(exe.absolutePath) &&
                    tunHome.absolutePath in cmdline
            } == true
        }.getOrDefault(false)

    /**
     * The pkexec command for the TUN core, with the core's
     * SHA-256 re-verified inside the same pkexec invocation,
     * immediately before exec: ensureBundled verified the file
     * unprivileged, but between that check and the root exec
     * another process could have swapped it. The shell only
     * ever execs the exact bytes whose hash was computed here;
     * a mismatch exits non-zero and nothing runs as root.
     * Null when the hash or sha256sum cannot be had — the
     * caller then refuses TUN rather than launch unverified.
     */
    private fun pkexecCoreCommand(
        exe: File,
        tunHome: File,
        configFile: File,
    ): List<String>? {
        val hash = runCatching {
            exe.inputStream().use { sha256Hex(it) }
        }.getOrNull() ?: return null
        val sha256sum = Elevation.helperPath("sha256sum")
        if (!File(sha256sum).isFile) {
            log("sha256sum not found at an absolute path; " +
                "refusing to launch the TUN core unverified")
            return null
        }
        fun quoted(path: String): String =
            "'" + path.replace("'", "'\\''") + "'"
        val check = "echo " + quoted("$hash  ${exe.absolutePath}") +
            " | " + quoted(sha256sum) + " -c - >/dev/null 2>&1" +
            " && exec \"\$@\""
        return listOf(
            Elevation.helperPath("pkexec"),
            Elevation.helperPath("sh"), "-c", check, "sh",
            exe.absolutePath, "-d", tunHome.absolutePath,
            "-f", configFile.absolutePath,
        )
    }

    /**
     * #32: make sure the bundled [fileName] is present at [target]
     * and byte-identical to the copy inside the app. The resource
     * is hashed and compared with the existing file on every call;
     * a missing or different file (truncated unpack, deleted
     * wintun.dll, older core after an upgrade) is rewritten via a
     * temp file and an atomic rename. False when the repair fails
     * — the old file is left in place, never replaced by a
     * half-written one and never reported as fine.
     *
     * With no bundled resource (a development run), an existing
     * non-empty target is accepted as-is.
     */
    private fun ensureBundled(fileName: String, target: File): Boolean {
        val resourceHash = runCatching {
            CoreBridge::class.java.getResourceAsStream("/core/$fileName")
                ?.use { sha256Hex(it) }
        }.getOrNull()
        if (resourceHash == null) {
            val usable = target.isFile && target.length() > 0
            if (!usable) {
                log("bundled $fileName not found and no usable copy at ${target.absolutePath}")
            }
            return usable
        }
        val existingHash = if (target.isFile && target.length() > 0) {
            runCatching { target.inputStream().use { sha256Hex(it) } }
                .getOrNull()
        } else {
            null
        }
        if (existingHash == resourceHash) {
            return markExecutable(fileName, target)
        }
        log(
            "bundled $fileName at ${target.absolutePath} is " +
                if (existingHash == null) {
                    "missing or unreadable, unpacking it"
                } else {
                    "different from the bundled copy, replacing it"
                },
        )
        val parent = target.parentFile
        val tmp = File(parent, "${target.name}.tmp")
        val written = runCatching {
            parent?.mkdirs()
            val stream = CoreBridge::class.java
                .getResourceAsStream("/core/$fileName")
                ?: error("bundled $fileName vanished")
            stream.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            val tmpHash = tmp.inputStream().use { sha256Hex(it) }
            check(tmpHash == resourceHash) { "unpacked $fileName hash mismatch" }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
        if (written.isFailure) {
            log(
                "unpacking $fileName to ${target.absolutePath} failed: " +
                    "${written.exceptionOrNull()?.message}; " +
                    "the previous file was left in place",
            )
            runCatching { tmp.delete() }
            return false
        }
        return markExecutable(fileName, target)
    }

    /**
     * The core needs its executable bit on Linux/macOS; a failed
     * chmod there means the launch would fail, so it is reported.
     * On Windows (and for wintun.dll) the bit means nothing.
     */
    private fun markExecutable(fileName: String, target: File): Boolean {
        val ok = runCatching { target.setExecutable(true) }
            .getOrDefault(false)
        if (!ok && !Platform.isWindows && !fileName.endsWith(".dll")) {
            log("could not mark ${target.absolutePath} executable")
            return false
        }
        return true
    }

    private fun sha256Hex(stream: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * #61: the one app.log writer. Every line carries a
     * "[yyyy-MM-dd HH:mm:ss] [INFO]" prefix (the crash writer in
     * Main.kt uses the same shape with [ERROR]); without it the log
     * page cannot place a line in time or line it up against
     * core.log. Internal, not private, so other files append
     * through here instead of writing app.log directly and drifting
     * out of format again. Best-effort: a failed append is dropped,
     * never thrown into the caller.
     */
    internal fun log(message: String) {
        runCatching {
            ensurePrivateDir(workDir)
            val file = File(workDir, "app.log")
            createPrivateFileIfAbsent(file)
            // #13: app.log 超 5 MB 时轮转为 app.log.1 再新建。
            rotateLogIfOversized(file)
            val stamp = LocalDateTime.now().format(logStampFormat)
            file.appendText("[$stamp] [INFO] $message\n")
        }
    }

    /**
     * #13（写侧）：日志文件超 5 MB 时轮转——旧文件改名 .1（已有的 .1
     * 先删，只留一份旧文件），再从空开始写。失败（比如文件正被别的
     * 进程占着）时不抛异常，继续往原文件追加，不丢这条日志。
     */
    private fun rotateLogIfOversized(file: File) {
        if (!file.exists() || file.length() <= LOG_ROTATE_BYTES) return
        val old = File(file.parentFile, "${file.name}.1")
        runCatching {
            old.delete()
            file.renameTo(old)
        }
    }
}
