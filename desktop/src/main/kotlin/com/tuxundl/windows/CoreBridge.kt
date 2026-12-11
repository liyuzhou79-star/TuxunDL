package com.tuxundl.windows

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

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
            val xdgBase = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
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
                    .takeIf { it.isNotEmpty() }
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
     * copy or the pointer write failed — [workDir] is untouched
     * then, so nothing is left half-switched.
     */
    fun changeDataDir(target: File): Boolean {
        val from = workDir
        val to = canonical(target)
        if (canonical(from) == to) return true
        return runCatching {
            to.mkdirs()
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
                defaultWorkDir.mkdirs()
                dataDirPointer.writeText(to.absolutePath)
            }
            workDir = to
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

    /** True when nothing is bound to the port yet. */
    private fun isPortFree(port: Int): Boolean = runCatching {
        java.net.ServerSocket(port).use { }
        true
    }.getOrDefault(false)

    private var process: Process? = null

    /**
     * Controller port the current (or last) core was started with.
     * The controller port has no settings entry — start() always
     * passes 9090 unless a caller overrides it — so this is only
     * ever 9090 in practice, but the probe functions read it from
     * here instead of hard-coding the number a second time.
     */
    private var activeControllerPort: Int = 9090

    /**
     * Log rotation threshold: 5 MB. When app.log grows past this,
     * it is renamed to app.log.1 (only one old file is kept) and a
     * fresh app.log is started; core.log gets the same treatment at
     * core start. The 5 MB / 300-line pair is shared with the log
     * page's tail reader (LogsPage, E 棒) — do not change one side
     * without the other.
     */
    private const val LOG_ROTATE_BYTES = 5L * 1024 * 1024

    init {
        // #5: JVM 正常退出（main 正常返回）或异常退出（未捕获异常）
        // 时兜底停核心、还原系统代理。注意：任务管理器“结束任务”、
        // kill -9 这类强制杀进程 JVM 根本收不到信号，shutdown hook
        // 不会跑——那条路无解，靠下次启动时的
        // isOrphanCoreRunning()/stopOrphanCore() 兜底。
        Runtime.getRuntime().addShutdownHook(
            Thread({ stop() }, "tuxundl-shutdown-hook"),
        )
    }

    /**
     * When the running core was started through pkexec (Linux TUN),
     * the pkill pattern that matches exactly this instance's command
     * line; null for a normally started core. See [stop].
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
     * Write the effective config and start the core. Returns false with
     * no side effects beyond the log when the executable is missing or
     * the API never comes up.
     */
    suspend fun start(
        profileYaml: String,
        tunMode: Boolean,
        mixedPort: Int = 7890,
        controllerPort: Int = 9090,
    ): Boolean = withContext(Dispatchers.IO) {
        if (running) return@withContext true
        lastStartError = null
        activeControllerPort = controllerPort

        val exe = coreExecutable()
        if (!exe.exists()) {
            // First run of the packaged app: unpack the core that
            // ships inside the app resources (see the fetchCore task
            // in build.gradle.kts).
            extractBundled(exe.name, exe)
            if (Platform.isWindows) {
                extractBundled("wintun.dll", File(exe.parentFile, "wintun.dll"))
            }
        }
        if (!exe.exists()) {
            log("core executable not found at ${exe.absolutePath}")
            return@withContext false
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
            return@withContext false
        }

        // Mac 1.0.0 has no TUN support: the root launch was never
        // verified on a real Mac, so refuse plainly instead of
        // starting a core that cannot create its tunnel.
        if (tunMode && Platform.isMac) {
            val message = "Mac 版 1.0.0 暂不支持 TUN 模式，请用系统代理模式连接"
            log(message)
            lastStartError = message
            return@withContext false
        }

        workDir.mkdirs()
        val configFile = File(workDir, "config.yaml")
        configFile.writeText(
            ConfigFactory.build(
                profileYaml, mixedPort, controllerPort, tunMode,
                SettingsStore.logLevel(),
                SettingsStore.coreMode(),
            ),
        )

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
        if (tunMode && Platform.isLinux && !Elevation.isRoot()) {
            if (!Elevation.pkexecAvailable()) {
                log(
                    "TUN mode on Linux starts the core as root through " +
                        "pkexec, but pkexec was not found. Install polkit " +
                        "(pkexec) or use system-proxy mode instead.",
                )
                return@withContext false
            }
            val tunHome = File(workDir, "tun-home")
            tunHome.mkdirs()
            command = listOf(
                "pkexec", exe.absolutePath, "-d", tunHome.absolutePath,
                "-f", configFile.absolutePath,
            )
            pkexecKillPattern = "mihomo -d ${tunHome.absolutePath}"
        }

        // #13: core.log 启动时若超 5 MB 先轮转再追加，避免它无限长大。
        rotateLogIfOversized(File(workDir, "core.log"))

        val started = runCatching {
            ProcessBuilder(command)
                .directory(workDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(File(workDir, "core.log")))
                .start()
        }.getOrElse {
            log("failed to launch core: ${it.message}")
            pkexecKillPattern = null
            return@withContext false
        }
        process = started

        val client = MihomoApi("http://127.0.0.1:$controllerPort")
        if (!client.waitReady()) {
            log("core did not answer its API in time, killing it")
            started.destroy()
            killPkexecCore()
            process = null
            return@withContext false
        }

        api = client
        running = true

        // In TUN mode the core routes everything itself; only the
        // system-proxy mode touches the user's proxy settings. A
        // failed switch is logged honestly — on Linux it usually
        // means the desktop is not GNOME, where the user has to set
        // the proxy by hand (the log line says so).
        if (!tunMode && !SystemProxy.enable(mixedPort)) {
            log(
                when {
                    Platform.isLinux -> {
                        "the system proxy was NOT set automatically: on " +
                            "Linux that needs a GNOME desktop. Set your " +
                            "system proxy to 127.0.0.1:$mixedPort manually " +
                            "to use this connection."
                    }
                    Platform.isMac -> {
                        "the system proxy was NOT set automatically: on " +
                            "macOS that needs an admin account and a " +
                            "network service networksetup can see. Set " +
                            "your system proxy to 127.0.0.1:$mixedPort " +
                            "manually to use this connection."
                    }
                    else -> "the system proxy could not be set (registry write failed)"
                },
            )
        }

        log("core started, version ${client.version()}")
        true
    }

    /** Stop the core and always restore the user's proxy state. */
    fun stop() {
        SystemProxy.disable()
        process?.let {
            it.destroy()
            runCatching { it.waitFor() }
        }
        killPkexecCore()
        process = null
        api = null
        running = false
    }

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
        return probeVersionSync(activeControllerPort) != null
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
        return probeVersionSync(activeControllerPort) != null
    }

    /**
     * #5：杀掉孤儿核心。按控制器端口找 PID 再杀，尽力而为：找不到 PID、
     * 杀不掉、杀完端口还没释放，都诚实返回 false 并记日志，不撒谎。
     * 绝不杀自己的进程或自己的子进程（那是 stop() 的活）。
     *
     * 同步调用，最坏阻塞约 2 秒（等端口释放）。
     */
    fun stopOrphanCore(): Boolean {
        val controllerPort = activeControllerPort
        val pid = findPidListeningOn(controllerPort)
        if (pid == null) {
            log(
                "stopOrphanCore: no process found listening on " +
                    "controller port $controllerPort",
            )
            return false
        }
        val ownPid = ProcessHandle.current().pid()
        val childPid = process?.pid()
        if (pid == ownPid || pid == childPid) {
            log("stopOrphanCore: refusing to kill our own process (pid $pid)")
            return false
        }
        val killed = runCatching {
            ProcessHandle.of(pid).map { it.destroyForcibly() }.orElse(false)
        }.getOrDefault(false)
        if (!killed) {
            log(
                "stopOrphanCore: failed to kill pid $pid on " +
                    "controller port $controllerPort",
            )
            return false
        }
        repeat(20) {
            if (isPortFree(controllerPort)) return true
            Thread.sleep(100)
        }
        log(
            "stopOrphanCore: killed pid $pid but controller port " +
                "$controllerPort is still busy",
        )
        return false
    }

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
                    ProcessBuilder("ss", "-ltnp")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull()
                    ?.lineSequence()
                    ?.firstOrNull { it.contains(":$port") && it.contains("LISTEN") }
                    ?.let {
                        Regex("pid=(\\d+)").find(it)
                            ?.groupValues?.getOrNull(1)?.toLongOrNull()
                    }
                fromSs ?: runCatching {
                    ProcessBuilder("lsof", "-t", "-i", ":$port", "-sTCP:LISTEN")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull()
                    ?.lineSequence()?.firstOrNull()?.trim()?.toLongOrNull()
            }
            else -> {
                runCatching {
                    ProcessBuilder("lsof", "-t", "-iTCP:$port", "-sTCP:LISTEN")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().readText()
                }.getOrNull()
                    ?.lineSequence()?.firstOrNull()?.trim()?.toLongOrNull()
            }
        }
    }.getOrNull()

    /**
     * 同步探活控制器 /version：200 且 body 里有 "version" 字段才算通。
     * 只做形状检查——占着端口的若是别的程序，不会回 mihomo 的
     * /version 格式。连接／读取各 1 秒超时，失败返回 null。
     */
    private fun probeVersionSync(controllerPort: Int): String? = runCatching {
        val connection =
            java.net.URL("http://127.0.0.1:$controllerPort/version")
                .openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 1000
            connection.readTimeout = 1000
            connection.requestMethod = "GET"
            if (connection.responseCode != 200) return@runCatching null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            if (body.contains("\"version\"")) body else null
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /**
     * Best-effort cleanup for a core started through pkexec (Linux
     * TUN): destroying the pkexec wrapper does not guarantee the
     * root-owned core died with it, so when the controller still
     * answers afterwards, ask pkexec to kill exactly this instance
     * (matched by its unique home folder). If even that fails, the
     * leftover core holds the ports and the next start fails loudly
     * instead of silently — see the release notes' honesty section.
     */
    private fun killPkexecCore() {
        val pattern = pkexecKillPattern ?: return
        pkexecKillPattern = null
        val alive = runCatching {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", 9090), 300)
                true
            }
        }.getOrDefault(false)
        if (!alive) return
        runCatching {
            ProcessBuilder("pkexec", "pkill", "-f", pattern)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
    }

    /** Copy a bundled core file out of the app resources, once. */
    private fun extractBundled(fileName: String, target: File) {
        if (target.exists()) return
        val stream = CoreBridge::class.java
            .getResourceAsStream("/core/$fileName") ?: return
        target.parentFile?.mkdirs()
        stream.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setExecutable(true)
    }

    private fun log(message: String) {
        runCatching {
            workDir.mkdirs()
            val file = File(workDir, "app.log")
            // #13: app.log 超 5 MB 时轮转为 app.log.1 再新建。
            rotateLogIfOversized(file)
            file.appendText("$message\n")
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
