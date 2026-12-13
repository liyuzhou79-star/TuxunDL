package com.tuxundl.windows

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.system.exitProcess
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

// The accent comes from ThemeState (default indigo, matching the
// Android app) so the settings page can recolor the whole app live.
private val Indigo get() = ThemeState.accent
private val IndigoSoft get() = ThemeState.accentSoft
private val BgDark = Color(0xFF14141C)
private val PanelDark = Color(0xFF1E1E2A)
private val TextDim = Color(0xFF9A9AB0)
private val WarnAmber = Color(0xFFFFB84D)
private val WarnRed = Color(0xFFFF6B6B)

private val NAV_ITEMS =
    listOf("首页", "节点", "连接", "订阅", "规则", "日志", "设置")

// #94: one live-rate sample with the time it was taken, so the
// chart's X axis can space points by real elapsed time instead of
// pretending every poll landed exactly two seconds apart (a slow
// or dropped poll used to be compressed into the same step).
internal data class RateSample(
    val atMillis: Long,
    val down: Long,
    val up: Long,
)

// #1: bumped by the watchdog thread when a second launch asks the
// running instance to show its window.
private val bringToFrontRequests = mutableStateOf(0)

// #2: bumped by the watchdog thread when Explorer restarted (or
// our tray icon vanished); keying the Tray on it rebuilds the icon.
private val trayRebuildRequests = mutableStateOf(0)

// #5: set at startup when an orphan core was found and not cleaned
// up (user said no, the dialog could not open, or the kill failed).
// Shown on the home page; auto-connect stays off while it is set.
private var orphanCoreNote: String? = null

// #3: the crash dialog is shown at most once per process, so the
// uncaught handler and the main() catch cannot pop two dialogs
// for the same failure.
private val crashDialogShown = java.util.concurrent.atomic.AtomicBoolean(false)

// #21: auto-connect is attempted at most once per process. Hiding
// the window destroys the App() composition and reopening rebuilds
// it, so HomePage's LaunchedEffect(Unit) reruns — this process-wide
// flag, CASed at the auto-connect entry, is what stops a tray
// disconnect + reopen from reconnecting (or re-popping UAC in TUN
// mode) behind the user's back. Manual connect stays available.
private val autoConnectAttempted =
    java.util.concurrent.atomic.AtomicBoolean(false)

/**
 * Fallback app.log folder when CoreBridge itself cannot be
 * reached (its init is what crashed). Mirrors
 * CoreBridge.defaultWorkDir per platform instead of always
 * naming the Windows folder; duplicated here on purpose,
 * because touching CoreBridge again is exactly what failed.
 */
private fun crashFallbackDir(): File = when {
    Platform.isLinux -> {
        val xdgBase = System.getenv("XDG_DATA_HOME")
            ?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".local/share").path
        File(xdgBase, "tuxundl")
    }
    Platform.isMac -> File(
        System.getProperty("user.home"),
        "Library/Application Support/tuxundl",
    )
    else -> File(System.getProperty("user.home"), ".tuxundl-windows")
}

/** #3: write an uncaught error to app.log (same file CoreBridge uses). */
private fun logCrash(error: Throwable) {
    val stamp = java.time.LocalDateTime.now().format(
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
    )
    val line = "[$stamp] [ERROR] Uncaught ${error::class.java.name}: " +
        "${error.message}\n${error.stackTraceToString()}\n"
    runCatching {
        val dir = runCatching { CoreBridge.workDir }.getOrNull()
            ?: crashFallbackDir()
        dir.mkdirs()
        File(dir, "app.log").appendText(line)
    }
}

/**
 * Desktop notification for the events a hidden-to-tray user
 * would otherwise never see: the core dying and a connect
 * failing. Linux goes through notify-send (libnotify), macOS
 * through osascript's display notification. Silent degradation
 * by design — no notify-send installed, no notification
 * daemon, osascript refusing, Windows: all just do nothing,
 * the in-app note still carries the same words.
 */
private fun notifyDesktop(title: String, body: String) {
    val text = body.replace('\n', ' ').take(240)
    when {
        Platform.isLinux -> runCatching {
            ProcessBuilder(
                "notify-send",
                "--app-name=TuxunDL",
                title,
                text,
            ).redirectErrorStream(true).start()
        }
        Platform.isMac -> runCatching {
            // AppleScript string literals: backslash and quote
            // are the escapes that matter; the text is already
            // single-line and length-capped above.
            fun quoted(value: String): String =
                "\"" + value.replace("\\", "\\\\")
                    .replace("\"", "\\\"") + "\""
            ProcessBuilder(
                "/usr/bin/osascript",
                "-e",
                "display notification " + quoted(text) +
                    " with title " + quoted(title),
            ).redirectErrorStream(true).start()
        }
        else -> Unit
    }
}

/**
 * #61: append one line to app.log through CoreBridge.log, so it
 * carries the same timestamp prefix as every other app.log line.
 */
private fun logApp(message: String) {
    CoreBridge.log(message)
}

/**
 * #76: take our tray icons out of the system tray before an
 * exitProcess exit (the elevated handoff and the crash path).
 * exitProcess skips Compose disposal, so without this Windows
 * keeps a ghost icon in the tray until the mouse sweeps over it.
 * Best-effort only: a tray that cannot be reached must never
 * block the exit.
 */
private fun removeTrayIcons() {
    runCatching {
        if (java.awt.SystemTray.isSupported()) {
            val tray = java.awt.SystemTray.getSystemTray()
            tray.trayIcons.forEach { icon ->
                runCatching { tray.remove(icon) }
            }
        }
    }
}

// The crash cleanup below runs at most once per process: a
// second uncaught error while the first is still showing its
// dialog (or stopping the core) must not race a second
// stop()/exit against it.
private val crashCleanupStarted =
    java.util.concurrent.atomic.AtomicBoolean(false)

/** #3: tell the user visibly instead of vanishing silently. */
private fun showCrashDialog(error: Throwable) {
    if (!crashDialogShown.compareAndSet(false, true)) return
    runCatching {
        javax.swing.JOptionPane.showMessageDialog(
            null,
            "TuxunDL 遇到未处理的错误，即将退出：\n" +
                "${error::class.java.simpleName}: ${error.message}\n\n" +
                "详情已写入 app.log（数据目录里），可以在日志页查看。",
            "TuxunDL 出现错误",
            javax.swing.JOptionPane.ERROR_MESSAGE,
        )
    }
}

/**
 * Uncaught-error exit, shared by the default handler and the
 * main() catch: log, dialog, then actually do what the dialog
 * promises — stop the core (which also restores the system
 * proxy), take the tray icons down, flush traffic history and
 * exit(1). The old handler only showed the dialog and left a
 * half-dead process claiming it was about to exit, with the
 * core and proxy stranded. Shared by all three platforms: the
 * dialog wording, CoreBridge.stop() and the shutdown hook
 * already mean the same thing everywhere. A loser of the CAS
 * (a second uncaught error mid-cleanup) just returns; the
 * winner is already on its way out.
 */
private fun crashExit(error: Throwable) {
    logCrash(error)
    // Already shutting down (the error came out of CoreBridge's
    // shutdown hook itself): a dialog and a nested exitProcess
    // would only deadlock the shutdown sequence.
    if (Thread.currentThread().name == "tuxundl-shutdown-hook") return
    showCrashDialog(error)
    if (!crashCleanupStarted.compareAndSet(false, true)) return
    runCatching { CoreBridge.stop() }
    removeTrayIcons()
    // #91: history writes are throttled; force the last seconds
    // out before exiting. runCatching so a failed flush can
    // never keep this process alive.
    runCatching { TrafficHistory.flush() }
    exitProcess(1)
}

/**
 * Minimal Win32 surface for the single-instance mutex and the
 * taskbar handle check, declared by hand so the build only needs
 * the JNA core jar (no jna-platform). Top-level internal
 * interfaces: JNA builds a proxy for them, so they must stay
 * public at bytecode level (internal is). Windows-only; every
 * call site tolerates a null library — JNA missing must never
 * block startup.
 */
internal interface Win32Kernel32 : Library {
    fun CreateMutexA(
        lpMutexAttributes: Pointer?,
        bInitialOwner: Boolean,
        lpName: String?,
    ): Pointer?

    fun GetLastError(): Int

    fun CloseHandle(hObject: Pointer?): Boolean
}

internal interface Win32User32 : Library {
    fun FindWindowA(lpClassName: String?, lpWindowName: String?): Pointer?
    fun ShowWindow(hWnd: Pointer?, nCmdShow: Int): Boolean
    fun SetForegroundWindow(hWnd: Pointer?): Boolean
    fun IsIconic(hWnd: Pointer?): Boolean
}

private object Win32 {
    val kernel32: Win32Kernel32? = runCatching {
        Native.load("kernel32", Win32Kernel32::class.java)
    }.getOrNull()

    val user32: Win32User32? = runCatching {
        Native.load("user32", Win32User32::class.java)
    }.getOrNull()
}

/**
 * #1: one running instance. The named mutex is held for the life
 * of the process; a second launch wakes the running window and
 * exits instead of fighting over the same ports, proxy and
 * settings file. "Global\" first (per the design card); a plain
 * user without the privilege to create a global object falls back
 * to the session-local name, which still covers the case that
 * matters — a second launch in the same session.
 */
private object SingleInstance {
    private const val MUTEX_NAME = "Global\\TuxunDL-SingleInstance"
    private const val FALLBACK_MUTEX_NAME = "Local\\TuxunDL-SingleInstance"
    private const val ERROR_ALREADY_EXISTS = 183
    private const val SW_RESTORE = 9

    /** Held for the life of the process; closing it would release
     * the mutex. Never read on purpose — the reference itself is
     * the lock. */
    @Suppress("unused")
    private var mutexHandle: Pointer? = null

    /** True when this process owns the mutex (or the mutex could
     * not be created at all — a broken lock must never brick
     * startup, it only risks a second instance). */
    fun tryAcquire(): Boolean {
        val k32 = Win32.kernel32 ?: return true
        val handle = runCatching {
            k32.CreateMutexA(null, false, MUTEX_NAME)
        }.getOrNull()
            ?: runCatching {
                k32.CreateMutexA(null, false, FALLBACK_MUTEX_NAME)
            }.getOrNull()
            ?: return true
        return if (Native.getLastError() == ERROR_ALREADY_EXISTS) {
            // Not ours: drop our handle to the existing mutex so
            // repeated polls (#23) do not pile handles up.
            runCatching { k32.CloseHandle(handle) }
            false
        } else {
            mutexHandle = handle
            true
        }
    }

    /**
     * #23: the elevated handoff instance waits here for the old
     * instance to see the heartbeat and exit, releasing the
     * mutex. False when it never frees in time — the caller then
     * exits on its own instead of lingering as a second instance.
     */
    fun waitAcquire(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (tryAcquire()) return true
            if (System.currentTimeMillis() >= deadline) return false
            runCatching { Thread.sleep(250) }
        }
    }

    /** Wake the running instance: its window if it is open, plus
     * the wake file the running instance's watchdog watches, so a
     * window hidden to the tray comes back too. */
    fun requestBringToFront() {
        runCatching {
            val u32 = Win32.user32
            val hwnd = u32?.FindWindowA(null, "TuxunDL")
            if (hwnd != null) {
                if (u32.IsIconic(hwnd)) u32.ShowWindow(hwnd, SW_RESTORE)
                u32.SetForegroundWindow(hwnd)
            }
        }
        runCatching {
            File(CoreBridge.workDir, "bring-to-front.request")
                .writeText(System.currentTimeMillis().toString())
        }
    }
}

/**
 * Linux/macOS single instance (#1's counterpart; Windows keeps
 * its named mutex above): an exclusive file lock held for the
 * life of the process. On macOS this is what stops a second
 * launch — LaunchAgent starting the binary directly, open -n,
 * a copied .app — from treating the first instance's core as
 * an orphan and fighting it over settings and the proxy.
 * The lock file lives
 * in the DEFAULT data dir, deliberately decoupled from a
 * user-chosen data dir — the pointer to a custom dir lives in
 * the default dir too, and a second launch must find the same
 * lock no matter where the data itself was moved. A second
 * launch that cannot take the lock leaves the same
 * bring-to-front.request the watchdog already consumes and
 * exits, instead of fighting the running instance over
 * settings, ports and the proxy snapshot. A lock that cannot
 * even be attempted (unwritable default dir) fails open like
 * the Windows mutex: a broken lock must never brick startup.
 */
private object PosixSingleInstance {
    // Held for the life of the process; closing either would
    // release the lock. The references themselves are the lock.
    @Suppress("unused")
    private var lockFile: java.io.RandomAccessFile? = null

    @Suppress("unused")
    private var lock: java.nio.channels.FileLock? = null

    /** True when this process owns the lock (or the lock could
     * not be attempted at all); false when another instance
     * already holds it. */
    fun tryAcquire(): Boolean {
        if (lock != null || lockFile != null) return true
        return runCatching {
            val dir = CoreBridge.defaultWorkDir
            dir.mkdirs()
            val file = java.io.RandomAccessFile(
                File(dir, "instance.lock"), "rw",
            )
            val acquired = try {
                file.channel.tryLock()
            } catch (e: java.nio.channels.OverlappingFileLockException) {
                // This JVM already holds it (a repeat call);
                // that is us, not a second instance.
                lockFile = file
                return true
            }
            if (acquired == null) {
                runCatching { file.close() }
                false
            } else {
                lockFile = file
                lock = acquired
                true
            }
        }.getOrDefault(true)
    }

    /** Wake the running instance through the file its watchdog
     * watches, so a window hidden to the tray comes back. */
    fun requestBringToFront() {
        runCatching {
            CoreBridge.workDir.mkdirs()
            File(CoreBridge.workDir, "bring-to-front.request")
                .writeText(System.currentTimeMillis().toString())
        }
    }

    /** Drop a wake request left by a run that died before its
     * watchdog consumed it; the lock owner is the only
     * instance, so anything already here is stale and must not
     * defeat a --minimized start. */
    fun clearStaleBringToFrontRequest() {
        runCatching {
            File(CoreBridge.workDir, "bring-to-front.request").delete()
        }
    }
}

/**
 * #25: the saved window geometry, made safe to restore — size
 * clamped to something usable, and the position dropped (back to
 * the platform default spot) when it no longer lands on any
 * visible screen, e.g. the external monitor it was saved on is
 * gone. Saved dp are compared against AWT screen bounds in
 * device pixels; under display scaling the two differ by the
 * scale factor, so the test only asks for a usable slice of the
 * window (title bar included) to overlap a screen — enough to
 * never restore fully off-screen, never so strict it throws
 * away a good position.
 */
private fun restoredWindowGeometry(): SettingsStore.WindowGeometry? {
    val saved = runCatching { SettingsStore.windowGeometry() }
        .getOrNull() ?: return null
    val width = saved.width.coerceIn(640, 3840)
    val height = saved.height.coerceIn(480, 2160)
    val x = saved.x
    val y = saved.y
    val onScreen = x != null && y != null && runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
            .screenDevices.any { device ->
                val bounds = device.defaultConfiguration.bounds
                x < bounds.x + bounds.width - 80 &&
                    x + width > bounds.x + 80 &&
                    y >= bounds.y - 8 &&
                    y < bounds.y + bounds.height - 40
            }
    }.getOrDefault(false)
    return saved.copy(
        width = width,
        height = height,
        x = if (onScreen) x else null,
        y = if (onScreen) y else null,
    )
}

/**
 * Background watchdog for #1 (wake requests from a second launch)
 * and #2 (the tray icon going missing when Explorer — or a Linux
 * tray host — restarts). It
 * only bumps Compose state; the UI thread does the actual showing
 * and rebuilding. Daemon thread, polls every 2 seconds.
 */
private fun startWatchdogThread() {
    Thread({
        var lastTaskbarHwnd: Pointer? = null
        var seenTrayIcon = false
        while (true) {
            runCatching { Thread.sleep(2000) }
            // #1: a second launch left a wake request.
            runCatching {
                val request = File(CoreBridge.workDir, "bring-to-front.request")
                if (request.exists()) {
                    request.delete()
                    bringToFrontRequests.value++
                }
            }
            // #2's tray-loss check below runs on all three
            // platforms (a Linux tray host restarting wipes
            // icons the same way Explorer does, and a lost Mac
            // menu-bar icon rebuilds the same way); only the
            // taskbar-handle signal is Windows-only. The
            // bring-to-front consumer above runs everywhere, so
            // a Mac second launch wakes this instance too.
            if (!Platform.isWindows && !Platform.isLinux &&
                !Platform.isMac
            ) {
                continue
            }
            // #2: Explorer restarts hand out a new Shell_TrayWnd.
            if (Platform.isWindows) runCatching {
                val hwnd = Win32.user32?.FindWindowA("Shell_TrayWnd", null)
                if (hwnd != null) {
                    if (lastTaskbarHwnd == null) {
                        lastTaskbarHwnd = hwnd
                    } else if (hwnd != lastTaskbarHwnd) {
                        lastTaskbarHwnd = hwnd
                        trayRebuildRequests.value++
                    }
                }
            }
            // #2, second signal: our AWT tray icon vanished from
            // the tray. Only fires once it was seen, so the window
            // before the icon first appears does not trigger a
            // rebuild. On Linux the tooltip is not reliably
            // reported back, so any icon counts — AWT only ever
            // lists this process's own icons. Desktops with no
            // tray at all report unsupported and skip this.
            runCatching {
                if (java.awt.SystemTray.isSupported()) {
                    val icons =
                        java.awt.SystemTray.getSystemTray().trayIcons
                    val ours = if (Platform.isLinux || Platform.isMac) {
                        icons.isNotEmpty()
                    } else {
                        icons.any {
                            it.toolTip?.startsWith("TuxunDL") == true
                        }
                    }
                    if (ours) {
                        seenTrayIcon = true
                    } else if (seenTrayIcon) {
                        seenTrayIcon = false
                        trayRebuildRequests.value++
                    }
                }
            }
        }
    }, "tuxundl-watchdog").apply { isDaemon = true; start() }
}

/**
 * #3: program-drawn spare tray icon — an indigo rounded square
 * with a white window glyph, echoing the WindowMascot. Used when
 * tray-icon.png cannot be loaded, so a broken resource can never
 * kill startup.
 */
private fun fallbackTrayPainter(): Painter {
    val size = 64
    val image = java.awt.image.BufferedImage(
        size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB,
    )
    val g = image.createGraphics()
    try {
        g.setRenderingHint(
            java.awt.RenderingHints.KEY_ANTIALIASING,
            java.awt.RenderingHints.VALUE_ANTIALIAS_ON,
        )
        g.color = java.awt.Color(0x5B, 0x5B, 0xD6)
        g.fillRoundRect(2, 2, size - 4, size - 4, 16, 16)
        g.color = java.awt.Color.WHITE
        val pane = 18
        val gap = 6
        val x0 = (size - pane * 2 - gap) / 2
        val y0 = (size - pane * 2 - gap) / 2
        for (row in 0..1) {
            for (col in 0..1) {
                g.fillRoundRect(
                    x0 + col * (pane + gap), y0 + row * (pane + gap),
                    pane, pane, 5, 5,
                )
            }
        }
    } finally {
        g.dispose()
    }
    return BitmapPainter(image.toComposeImageBitmap())
}

fun main(args: Array<String>) {
    // #3: no more silent deaths — a jpackage GUI process has no
    // console, so an uncaught exception used to vanish with the
    // core and the proxy left behind. Everything uncaught is now
    // written to app.log and shown in a dialog.
    Thread.setDefaultUncaughtExceptionHandler { _, error ->
        crashExit(error)
    }
    try {
        runMain(args)
    } catch (t: Throwable) {
        crashExit(t)
    }
}

/**
 * macOS Dock reopen + Cmd+Q handling, installed reflectively:
 * com.apple.eawt exists only in the macOS JDK, so a direct
 * reference would break the Windows/Linux compiles of this
 * shared source tree. AppReopened (clicking the Dock icon
 * while the window is hidden to the menu bar) shows the
 * window again. The QuitHandler routes Cmd+Q / Dock Quit
 * through the same stop-first path as the tray's 退出 item:
 * [onQuit] returns true only when the core stopped, and only
 * then is the quit performed; a failed stop cancels the quit
 * and [onQuit] has already surfaced the window with the note.
 * Any reflection failure just leaves the old behaviour
 * (shutdown hook backstop) and is logged, never fatal.
 */
private fun installMacAppHandlers(
    onReopen: () -> Unit,
    onQuit: () -> Boolean,
) {
    if (!Platform.isMac) return
    runCatching {
        val appClass = Class.forName("com.apple.eawt.Application")
        val app = appClass.getMethod("getApplication").invoke(null)
        val reopenInterface =
            Class.forName("com.apple.eawt.AppReopenedListener")
        val reopenListener = java.lang.reflect.Proxy.newProxyInstance(
            reopenInterface.classLoader,
            arrayOf(reopenInterface),
        ) { _, method, _ ->
            if (method.name == "appReopened") onReopen()
            null
        }
        appClass.getMethod(
            "addAppEventListener",
            Class.forName("com.apple.eawt.AppEventListener"),
        ).invoke(app, reopenListener)
        val quitInterface = Class.forName("com.apple.eawt.QuitHandler")
        val quitResponseClass =
            Class.forName("com.apple.eawt.QuitResponse")
        val quitHandler = java.lang.reflect.Proxy.newProxyInstance(
            quitInterface.classLoader,
            arrayOf(quitInterface),
        ) { _, method, args ->
            if (method.name == "handleQuitRequestWith") {
                val response = args?.getOrNull(1)
                val stopped = runCatching { onQuit() }
                    .getOrDefault(false)
                val answer = if (stopped) "performQuit" else "cancelQuit"
                runCatching {
                    quitResponseClass.getMethod(answer).invoke(response)
                }
            }
            null
        }
        appClass.getMethod("setQuitHandler", quitInterface)
            .invoke(app, quitHandler)
    }.onFailure {
        logApp("Mac Dock 重开/Cmd+Q 处理没装上，退回关闭收尾兜底：${it.message}")
    }
}

private fun runMain(args: Array<String>) {
    // #24: autostart entries pass --minimized so signing in lands
    // in the tray instead of popping the main window; a manual
    // launch has no such argument and shows the window as before.
    val startMinimized = args.contains("--minimized")

    // #78: the elevated handoff instance carries --connect-now
    // when the old instance was in the middle of connecting
    // (manual power-button click or auto-connect), so the new
    // instance connects right away instead of waiting for a
    // second click when auto-connect is off.
    val connectNow = args.contains("--connect-now")

    // #23: an elevated handoff instance carries a one-time token.
    // A valid token means: answer with the heartbeat (done inside
    // consumeHandoffToken) and wait for the old instance to
    // release the mutex, instead of exiting as a second instance.
    // No token, a mismatched one, or an expired one changes
    // nothing — single-instance behaves exactly as before.
    val handoff = Platform.isWindows &&
        Elevation.consumeHandoffToken(args)
    if (Platform.isWindows && !SingleInstance.tryAcquire()) {
        if (handoff) {
            if (!SingleInstance.waitAcquire(30_000)) {
                // The old instance never left (heartbeat missed,
                // or it is stuck). Give up quietly rather than
                // run as a second instance beside it.
                return
            }
            Elevation.clearHandoffFiles()
        } else {
            // #1: single instance — a second launch wakes the
            // running window and exits; it never starts a second
            // core or a second tray icon.
            SingleInstance.requestBringToFront()
            return
        }
    } else if (handoff) {
        Elevation.clearHandoffFiles()
    }

    // Linux/macOS #1: same promise as the Windows mutex — a
    // second launch writes bring-to-front.request for the
    // running instance's watchdog, wakes its window and exits;
    // it never starts a second core, tray icon or settings
    // writer, and never mistakes the first core for an orphan.
    if (Platform.isLinux || Platform.isMac) {
        if (!PosixSingleInstance.tryAcquire()) {
            PosixSingleInstance.requestBringToFront()
            return
        }
        PosixSingleInstance.clearStaleBringToFrontRequest()
    }

    // Desktops without a system tray / menu-bar icon (stock
    // GNOME / Wayland without an indicator extension on Linux;
    // a Mac where AWT reports no tray): hiding the window there
    // strands the app with no way back, so close-to-tray is
    // disabled and --minimized degrades to showing the window
    // (both below). Probed once at startup. Windows keeps its
    // exact old behaviour — the flag is forced true there
    // whatever AWT reports.
    val traySupported = Platform.isWindows ||
        runCatching { java.awt.SystemTray.isSupported() }
            .getOrDefault(false)
    if (!Platform.isWindows && !traySupported) {
        logApp(
            if (Platform.isMac) {
                "这台 Mac 没有可用的菜单栏图标：关闭窗口将直接退出，" +
                    "--minimized 自启也会直接显示窗口"
            } else {
                "这台 Linux 桌面没有系统托盘：关闭窗口将直接退出，" +
                    "--minimized 自启也会直接显示窗口"
            },
        )
    }

    // #24: refresh an autostart entry written by an older version
    // so it gains --minimized without a settings toggle.
    runCatching { SettingsStore.refreshAutoStartEntry() }

    // #5: an orphan core from a run that did not exit cleanly —
    // ask before touching it; never kill silently. A "no" (or a
    // dialog that could not open, or a kill that failed) leaves a
    // note on the home page and skips auto-connect instead of
    // ploughing into a busy port.
    if (runCatching { CoreBridge.isOrphanCoreRunning() }.getOrDefault(false)) {
        val answer = runCatching {
            javax.swing.JOptionPane.showConfirmDialog(
                null,
                "检测到上次残留的核心进程，端口还被占着。\n停止旧核心并继续吗？",
                "TuxunDL",
                javax.swing.JOptionPane.YES_NO_OPTION,
                javax.swing.JOptionPane.WARNING_MESSAGE,
            )
        }.getOrNull()
        when (answer) {
            javax.swing.JOptionPane.YES_OPTION -> {
                val stopped = runCatching { CoreBridge.stopOrphanCore() }
                    .getOrDefault(false)
                if (!stopped) {
                    // A refusal (the listener is not verified as
                    // our core) carries its own wording: telling
                    // the user to kill mihomo would be wrong
                    // when the port belongs to another program.
                    orphanCoreNote = CoreBridge.lastOrphanRefusal
                        ?: ("上次残留的核心进程停不掉（端口还被占着），" +
                            "请手动结束 mihomo 进程后再点连接")
                }
            }
            javax.swing.JOptionPane.NO_OPTION -> {
                orphanCoreNote = "检测到上次残留的核心进程，你点了取消、没有清理；" +
                    "端口还被占着，连接可能会失败"
            }
            else -> {
                orphanCoreNote = "检测到上次残留的核心进程（确认框没能弹出来），" +
                    "端口还被占着，连接可能会失败"
            }
        }
    }

    startWatchdogThread()

    // Refresh stale subscription configs in the background; the UI
    // never waits on the network to open.
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        runCatching { SubscriptionStore.autoUpdateStale() }
        // Weekly automatic backup, when the user turned it on:
        // exports at most once a week, checked here at startup.
        runCatching { BackupManager.maybeAutoBackup() }
    }
    application {
    // #24: --minimized (autostart) starts hidden in the tray —
    // unless there is no tray to hide into (Linux probe above),
    // where it degrades to showing the window.
    var windowVisible by remember {
        mutableStateOf(!(startMinimized && traySupported))
    }
    // #27: set when a stop() from the tray or the close button
    // reports the core did not stop; shown on the home page and
    // in the tray tooltip until a stop or connect succeeds, so a
    // failed stop is never silently swallowed.
    var stopFailedNote by remember { mutableStateOf<String?>(null) }

    // #25: window size/position/maximized persist across launches.
    // The state lives here, above the windowVisible gate, so
    // hiding to the tray and reopening keeps the same geometry
    // instead of snapping back to defaults.
    val savedGeometry = remember { restoredWindowGeometry() }
    val windowState = rememberWindowState(
        placement = if (savedGeometry?.maximized == true) {
            WindowPlacement.Maximized
        } else {
            WindowPlacement.Floating
        },
        position = savedGeometry?.let { geometry ->
            val x = geometry.x
            val y = geometry.y
            if (x != null && y != null) {
                WindowPosition.Absolute(x.dp, y.dp)
            } else {
                WindowPosition.PlatformDefault
            }
        } ?: WindowPosition.PlatformDefault,
        size = DpSize(
            (savedGeometry?.width ?: 800).dp,
            (savedGeometry?.height ?: 600).dp,
        ),
    )
    // Last floating geometry seen; while maximized the state's
    // size/position are the full-screen bounds, which must not
    // overwrite the floating geometry the user returns to.
    var lastFloatingGeometry by remember {
        mutableStateOf(savedGeometry)
    }

    // #25: persist the current geometry. Declared before every
    // caller (the save effect, close request, tray exit).
    fun saveWindowGeometryNow() {
        if (windowState.placement == WindowPlacement.Fullscreen) return
        val maximized =
            windowState.placement == WindowPlacement.Maximized
        val position = windowState.position
        val floating = if (!maximized &&
            position is WindowPosition.Absolute
        ) {
            SettingsStore.WindowGeometry(
                width = windowState.size.width.value.toInt(),
                height = windowState.size.height.value.toInt(),
                x = position.x.value.toInt(),
                y = position.y.value.toInt(),
                maximized = false,
            )
        } else {
            lastFloatingGeometry
        }
        val toSave = floating?.copy(maximized = maximized)
            ?: if (maximized) {
                // Maximized before any floating geometry was ever
                // seen: keep the maximized flag, invent no size.
                null
            } else {
                SettingsStore.WindowGeometry(
                    width = windowState.size.width.value.toInt(),
                    height = windowState.size.height.value.toInt(),
                    x = null,
                    y = null,
                    maximized = false,
                )
            }
        if (floating != null) lastFloatingGeometry = floating
        if (toSave != null) {
            runCatching { SettingsStore.setWindowGeometry(toSave) }
        }
    }

    // #25: save on change, debounced so dragging the window does
    // not rewrite settings.json on every pixel; hide/close/exit
    // also save explicitly at their call sites.
    LaunchedEffect(windowState) {
        snapshotFlow {
            Triple(
                windowState.placement,
                windowState.position,
                windowState.size,
            )
        }.collectLatest {
            delay(600)
            withContext(Dispatchers.IO) { saveWindowGeometryNow() }
        }
    }
    // #3: a missing or broken tray-icon.png used to kill startup
    // outright; fall back to a program-drawn icon instead.
    val trayIcon = runCatching { painterResource("tray-icon.png") }
        .getOrElse { fallbackTrayPainter() }

    // #1: a second launch asks to be shown through the watchdog
    // thread; bring the window back even if it is hidden to tray.
    LaunchedEffect(bringToFrontRequests.value) {
        if (bringToFrontRequests.value > 0) windowVisible = true
    }

    // macOS: Dock-icon reopen shows the window; Cmd+Q / Dock
    // Quit go through the tray exit's stop-first path — quit
    // only when the core stopped, otherwise cancel the quit,
    // bring the window up and say why (same note as the tray).
    DisposableEffect(Unit) {
        installMacAppHandlers(
            onReopen = { windowVisible = true },
            onQuit = {
                if (CoreBridge.stop()) {
                    saveWindowGeometryNow()
                    true
                } else {
                    stopFailedNote =
                        "核心没停掉，还在运行，可以再点一次断开"
                    windowVisible = true
                    false
                }
            },
        )
        onDispose { }
    }

    // #12: live traffic state, sampled at this top level (next to
    // the tray poll) so leaving the home page — or hiding the
    // window — no longer stops sampling. The home page only reads
    // these values and draws them.
    var liveRateText by remember { mutableStateOf("↓ 0 B/s   ↑ 0 B/s") }
    var liveSessionText by remember { mutableStateOf("本次会话 0 B") }
    var liveDurationText by remember { mutableStateOf("") }
    var liveCurrentNode by remember { mutableStateOf<String?>(null) }
    var liveSamples by remember { mutableStateOf<List<RateSample>>(emptyList()) }
    var liveDayHistory by remember { mutableStateOf(TrafficHistory.last24Hours()) }
    var liveWeekHistory by remember { mutableStateOf(TrafficHistory.last7Days()) }
    // #4: set when the watchdog below decides the core died; the
    // home page and the tray show it until the user reconnects or
    // disconnects by hand.
    var coreDiedNote by remember { mutableStateOf<String?>(null) }
    // #40: set while the sampling loop below has seen 1-2 failed
    // polls in a row, so the home page can say the core is not
    // answering and a retry is under way instead of freezing
    // silently until the third failure turns into coreDiedNote.
    var coreStaleNote by remember { mutableStateOf<String?>(null) }
    // Auto-connect runs at this application level (below, next
    // to the onboarding gate), not inside the home page, so a
    // --minimized start connects without the window ever being
    // composed. Its busy flag and failure note live here and
    // are handed to the home page for display.
    var autoConnectBusy by remember { mutableStateOf(false) }
    var autoConnectNote by remember { mutableStateOf<String?>(null) }

    // While connected, poll the core every two seconds: live rates
    // for the home cards, and — #4 — a watchdog that stops
    // claiming "connected" when the core is gone. A failed poll is
    // counted, never silently skipped the way
    // `api.totals()?.let { ... }` used to skip it.
    LaunchedEffect(CoreBridge.running) {
        if (!CoreBridge.running) {
            liveRateText = "↓ 0 B/s   ↑ 0 B/s"
            liveSessionText = "本次会话 0 B"
            liveDurationText = ""
            liveCurrentNode = null
            coreStaleNote = null
            return@LaunchedEffect
        }
        val startedAt = System.currentTimeMillis()
        var prevDown = 0L
        var prevUp = 0L
        // #56: when the baseline above was sampled. The rate
        // denominator is the measured gap between two successful
        // samples, not a hard-coded 2 s — the real period is two
        // API round trips plus the 2 s delay, and a failed round
        // stretches it further, so /2 systematically overstated
        // the rate and doubled it after a dropped poll.
        var prevSampleAtMs = 0L
        var first = true
        var failures = 0
        while (true) {
            val api = CoreBridge.api ?: break
            val totals = api.totals()
            val sampledAtMs = System.currentTimeMillis()
            // isAlive() blocks (up to ~2 s when the API is wedged),
            // so it runs on IO, never on the UI thread.
            val alive = withContext(Dispatchers.IO) {
                runCatching { CoreBridge.isAlive() }.getOrDefault(true)
            }
            if (totals == null || !alive) {
                failures++
                if (failures < 3) {
                    // #40: first two failed polls — say so on the
                    // home page while the retry runs, instead of
                    // leaving the rates and node name frozen with
                    // no hint until the core is declared dead.
                    coreStaleNote = "核心暂时没响应，正在重试…"
                }
                if (failures >= 3) {
                    coreStaleNote = null
                    // stop() flips running to false and restores
                    // the system proxy; disable() once more,
                    // explicitly, so the cleanup does not depend
                    // on stop()'s internals. #27: when stop()
                    // reports failure, do not claim the cleanup
                    // happened — say the core may still be there.
                    val stopped = CoreBridge.stop()
                    SystemProxy.disable()
                    coreDiedNote = when {
                        !stopped ->
                            "核心已退出（连续 $failures 次读不到核心数据），" +
                                "但停止核心没成功，进程或系统代理可能还留着；" +
                                "请再点一次断开，或手动结束 mihomo 进程"
                        totals == null ->
                            "核心已退出（连续 $failures 次读不到核心数据），" +
                                "已清理系统代理，请重新连接"
                        else ->
                            "核心已退出（核心进程不在了），已清理系统代理，" +
                                "请重新连接"
                    }
                    // Hidden to the tray, the home-page note is
                    // invisible; Linux gets a desktop
                    // notification with the same words.
                    notifyDesktop(
                        "TuxunDL 核心已退出",
                        coreDiedNote ?: "核心已退出，请重新连接",
                    )
                    break
                }
            } else {
                // #56: only a successful sample moves the baseline
                // (values and timestamp). A failed round above
                // leaves both untouched, so the next delta is
                // divided by the real, longer interval instead of
                // showing up as a doubled-rate spike.
                failures = 0
                coreStaleNote = null
                val (down, up) = totals
                if (first) {
                    // No baseline yet: this sample only sets it,
                    // the rate below comes out as 0.
                    prevDown = down
                    prevUp = up
                    prevSampleAtMs = sampledAtMs
                    first = false
                }
                // #57: totals are the core's cumulative counters;
                // a core restart resets them, so a value below the
                // baseline means the interval straddles a restart.
                // That interval's traffic cannot be recovered from
                // the counters — count it as 0 and restart from
                // the new baseline (as the old coerceAtLeast(0)
                // did), but leave a line in app.log instead of
                // dropping it silently. The baseline moves below,
                // so this logs once per restart, not every round.
                val rolledBack = down < prevDown || up < prevUp
                if (rolledBack) {
                    logApp(
                        "核心累计流量回落（核心可能已重启）：下载 $prevDown -> $down，" +
                            "上传 $prevUp -> $up；本采样间隔按新基线起算，该间隔流量不计",
                    )
                }
                val downDelta = if (rolledBack) 0L else down - prevDown
                val upDelta = if (rolledBack) 0L else up - prevUp
                val elapsedMs = sampledAtMs - prevSampleAtMs
                val downRate =
                    if (elapsedMs > 0) downDelta * 1000 / elapsedMs else 0L
                val upRate =
                    if (elapsedMs > 0) upDelta * 1000 / elapsedMs else 0L
                prevDown = down
                prevUp = up
                prevSampleAtMs = sampledAtMs
                liveRateText = "↓ ${fmtBytes(downRate)}/s   ↑ ${fmtBytes(upRate)}/s"
                liveSessionText = "本次会话 ${fmtBytes(down + up)}"
                liveSamples = (liveSamples +
                    RateSample(sampledAtMs, downRate, upRate)).takeLast(60)
                if (downDelta > 0 || upDelta > 0) {
                    TrafficHistory.add(downDelta, upDelta)
                    liveDayHistory = TrafficHistory.last24Hours()
                    liveWeekHistory = TrafficHistory.last7Days()
                }
            }
            api.currentNode()?.let { liveCurrentNode = it }
            val elapsed = (System.currentTimeMillis() - startedAt) / 1000
            liveDurationText = " · %02d:%02d:%02d".format(
                elapsed / 3600, elapsed / 60 % 60, elapsed % 60,
            )
            delay(2000)
        }
    }

    // The tray menu names the current exit node while connected.
    var trayNode by remember { mutableStateOf<String?>(null) }
    // The tray menu also switches the routing mode; like every other
    // mode control it writes the setting and applies on next connect.
    var trayMode by remember { mutableStateOf(SettingsStore.coreMode()) }
    // Today's totals for the tray menu, from the same persisted
    // history as the home page's 24-hour chart. The tray menu is
    // declarative — there is no "menu opened" event — so the poll
    // loop below refreshes the figures every few seconds while
    // connected, which is also the only time they change.
    var trayToday by remember { mutableStateOf(TrafficHistory.todayTotals()) }
    LaunchedEffect(CoreBridge.running) {
        trayNode = null
        while (CoreBridge.running) {
            CoreBridge.api?.currentNode()?.let { trayNode = it }
            trayToday = TrafficHistory.todayTotals()
            delay(5000)
        }
    }

    // Closing the window hides it to the tray by default (the
    // "关闭时最小化到系统匣" setting, read fresh at close time); the
    // app lives in the tray and the core keeps running, like every
    // desktop proxy client. With the setting off, closing quits —
    // stopping the core first, which also restores the system proxy.
    // Quitting from the tray menu works either way.
    // #2: Explorer restarts wipe every tray icon. The watchdog
    // thread bumps trayRebuildRequests when it sees the taskbar
    // handle change (or our icon vanish); keying the Tray on it
    // makes Compose drop the dead icon and add a fresh one.
    key(trayRebuildRequests.value) {
    Tray(
        icon = trayIcon,
        tooltip = when {
            coreDiedNote != null -> "TuxunDL — 核心已退出"
            stopFailedNote != null -> "TuxunDL — 核心没停掉"
            CoreBridge.running -> "TuxunDL — 已连接"
            else -> "TuxunDL — 未连接"
        },
        // On macOS a menu-bar click only opens the menu; the
        // window toggle is not installed there (below), and the
        // action must not also pop the window up behind it.
        onAction = { if (!Platform.isMac) windowVisible = true },
        menu = {
            Item(
                text = "打开主界面",
                onClick = { windowVisible = true },
            )
            Item(
                text = if (CoreBridge.running) "断开连接" else "连接（打开主界面）",
                onClick = {
                    if (CoreBridge.running) {
                        // A manual disconnect means the user is
                        // handling the connection; the "core died"
                        // note stops applying either way.
                        coreDiedNote = null
                        // #27: a failed stop is said out loud and
                        // the window comes up so the user can
                        // retry from the power button.
                        if (CoreBridge.stop()) {
                            stopFailedNote = null
                        } else {
                            stopFailedNote =
                                "核心没停掉，还在运行，可以再点一次断开"
                            windowVisible = true
                        }
                    } else {
                        windowVisible = true
                    }
                },
            )
            if (CoreBridge.running && trayNode != null) {
                Item(
                    text = "当前节点：$trayNode",
                    onClick = { windowVisible = true },
                )
            }
            Item(
                text = "今日流量：↓ ${fmtBytes(trayToday.first)} · " +
                    "↑ ${fmtBytes(trayToday.second)}",
                onClick = { windowVisible = true },
            )
            Separator()
            Item(
                text = "模式（下次连接生效）",
                onClick = {},
            )
            Item(
                text = (if (trayMode == "rule") "✓ " else "") + "规则模式",
                onClick = {
                    trayMode = "rule"
                    SettingsStore.setCoreMode("rule")
                },
            )
            Item(
                text = (if (trayMode == "global") "✓ " else "") + "全局模式",
                onClick = {
                    trayMode = "global"
                    SettingsStore.setCoreMode("global")
                },
            )
            Item(
                text = (if (trayMode == "direct") "✓ " else "") + "直连模式",
                onClick = {
                    trayMode = "direct"
                    SettingsStore.setCoreMode("direct")
                },
            )
            Separator()
            Item(
                text = "退出",
                onClick = {
                    // #27: if the core refuses to stop, staying
                    // alive with the window up beats exiting and
                    // orphaning the core plus the system proxy.
                    if (CoreBridge.stop()) {
                        saveWindowGeometryNow()
                        exitApplication()
                    } else {
                        stopFailedNote =
                            "核心没停掉，还在运行，可以再点一次断开"
                        windowVisible = true
                    }
                },
            )
        },
    )
    }

    // Single-clicking the tray icon toggles the window. Compose's
    // Tray only reports an action on double-click (and the handler
    // above can only ever show the window, never hide it), so find
    // the AWT tray icon Compose installed and add our own mouse
    // listener to it. AWT listeners are additive — the right-click
    // menu and the double-click action keep working untouched. On
    // desktops without an AWT system tray (some Linux setups) the
    // icon never appears and nothing changes.
    // Keyed on the tray rebuild counter (#2): after the Tray is
    // recreated, the AWT icon is a new object and the listener
    // must be attached to that one, not the dead one.
    DisposableEffect(trayRebuildRequests.value) {
        val disposed = java.util.concurrent.atomic.AtomicBoolean(false)
        var trayIcon: java.awt.TrayIcon? = null
        val listener = object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (!disposed.get() &&
                    e.button == java.awt.event.MouseEvent.BUTTON1 &&
                    e.clickCount == 1
                ) {
                    windowVisible = !windowVisible
                }
            }
        }
        // The icon is added to the system tray by the Tray
        // composable's own effect; poll briefly until it shows up.
        val finder = Thread {
            var tries = 0
            while (!disposed.get() && trayIcon == null && tries < 50) {
                val icon = runCatching {
                    if (java.awt.SystemTray.isSupported()) {
                        java.awt.SystemTray.getSystemTray()
                            .trayIcons.firstOrNull()
                    } else {
                        null
                    }
                }.getOrNull()
                if (icon != null) {
                    icon.addMouseListener(listener)
                    trayIcon = icon
                } else {
                    tries++
                    runCatching { Thread.sleep(200) }
                }
            }
            // #77: giving up silently left the left-click window
            // toggle dead with no trace anywhere. A normal dispose
            // (window hidden, tray rebuilt) is not a failure and
            // stays unlogged.
            if (trayIcon == null && !disposed.get()) {
                logApp(
                    "等了约 10 秒没找到托盘图标，左键切换窗口不可用，" +
                        "右键菜单仍可用",
                )
            }
        }
        finder.isDaemon = true
        finder.name = "tray-click-toggle"
        // No tray (Linux/Mac probe): there is no icon to find,
        // and polling for one would only log a misleading
        // failure. macOS menu-bar icons only open their menu
        // on click, so the window toggle is not installed.
        if (traySupported && !Platform.isMac) finder.start()
        onDispose {
            disposed.set(true)
            trayIcon?.removeMouseListener(listener)
        }
    }

    // First-run onboarding gate: until it is finished once (the
    // flag lives in the settings file), the window shows the
    // onboarding instead of the main UI. Declining the disclaimer
    // exits, like the Android edition's first-run gate.
    var onboardingDone by remember {
        mutableStateOf(SettingsStore.onboardingDone())
    }

    // Auto-connect once per process, from the application top
    // level: it must fire on a --minimized autostart where the
    // window (and with it the home page) is never composed —
    // hanging it off the home page meant minimized starts
    // never connected. Keyed on the onboarding gate: until
    // onboarding is finished nothing connects, and finishing
    // it in this session then triggers the same one attempt
    // the home page used to make on first composition.
    // #21: the CAS comes first among the checks — only the
    // first eligible composition of the process may
    // auto-connect, so a manual disconnect stays disconnected
    // across hide/reopen and TUN never re-pops UAC on reopen;
    // the power button still connects by hand.
    LaunchedEffect(onboardingDone) {
        if (!onboardingDone) return@LaunchedEffect
        // #109: the off-screen preview (PreviewMain) renders
        // the whole App() to a PNG; it must never really
        // connect (or pop UAC in TUN mode) just because this
        // machine has auto-connect on. PreviewMain sets this
        // property (and never composes this effect anyway).
        if (System.getProperty("tuxundl.preview") == "true") {
            return@LaunchedEffect
        }
        if (!autoConnectAttempted.compareAndSet(false, true)) {
            return@LaunchedEffect
        }
        // #5: an orphan core the user did not agree to stop
        // (or that could not be stopped) blocks auto-connect —
        // ploughing on would only hit the busy port and fail.
        // The orphan block also outranks #78 connectNow below.
        if (orphanCoreNote != null) return@LaunchedEffect
        // #78: connectNow (the elevated handoff was
        // mid-connect) counts the same as the auto-connect
        // setting here.
        if (CoreBridge.running ||
            !(SettingsStore.autoConnect() || connectNow)
        ) {
            return@LaunchedEffect
        }
        val profile = CoreBridge.profileFile()
        if (!profile.exists()) return@LaunchedEffect
        // #31: busy resets in finally on every path — success,
        // failure, exception — so the power button can never
        // be stuck on "处理中…" until restart.
        autoConnectBusy = true
        try {
            if (SettingsStore.tunMode() &&
                Elevation.isWindows() &&
                !Elevation.isElevated()
            ) {
                autoConnectNote = "TUN 需要管理员权限，正在等 UAC…"
                when (
                    val result =
                        Elevation.relaunchElevated(connectNow = true)
                ) {
                    is Elevation.RelaunchResult.Launched -> {
                        // The elevated instance is up and waiting
                        // for the mutex; this one must exit to
                        // release it even if the core stop
                        // reports failure — the new instance's
                        // orphan-core check catches a leftover
                        // core.
                        CoreBridge.stop()
                        removeTrayIcons()
                        // #91: force throttled history to disk
                        // before the handoff exit; runCatching
                        // so a failed flush cannot block
                        // releasing the mutex for the elevated
                        // instance.
                        runCatching { TrafficHistory.flush() }
                        exitProcess(0)
                    }
                    // #22: another path is already elevating.
                    is Elevation.RelaunchResult.Waiting ->
                        autoConnectNote =
                            "正在等 UAC，点“是”后会自动以管理员身份重启"
                    is Elevation.RelaunchResult.Failed ->
                        autoConnectNote = result.reason
                }
                return@LaunchedEffect
            }
            val ok = CoreBridge.start(
                profileYaml = profile.readText(),
                tunMode = SettingsStore.tunMode(),
                mixedPort = SettingsStore.mixedPort(),
            )
            if (ok) {
                coreDiedNote = null
                stopFailedNote = null
                autoConnectNote = null
            } else {
                autoConnectNote = CoreBridge.lastStartError
                    ?: "自动连接失败，细节在日志页"
                notifyDesktop("TuxunDL 自动连接失败", autoConnectNote!!)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            autoConnectNote = "自动连接失败（${e.message}），细节在日志页"
            notifyDesktop("TuxunDL 自动连接失败", autoConnectNote!!)
        } finally {
            autoConnectBusy = false
        }
    }

    if (windowVisible) {
        Window(
            onCloseRequest = {
                // #25: geometry is saved on hide and on quit.
                saveWindowGeometryNow()
                // No tray (Linux probe): hiding would strand
                // the window, so close-to-tray is inert and
                // closing quits through the stop path below.
                if (SettingsStore.closeToTray() && traySupported) {
                    windowVisible = false
                } else if (CoreBridge.stop()) {
                    exitApplication()
                } else {
                    // #27: core would not stop — keep the window
                    // open and say so instead of quitting into an
                    // orphaned core.
                    stopFailedNote =
                        "核心没停掉，还在运行，可以再点一次断开"
                }
            },
            state = windowState,
            title = "TuxunDL",
            icon = trayIcon,
        ) {
            // Floor under the window size — the same 640x480
            // the saved-geometry restore already clamps to —
            // so the sidebar and cards can never be squeezed
            // into an unusable sliver.
            DisposableEffect(window) {
                window.minimumSize = java.awt.Dimension(640, 480)
                onDispose { }
            }
            MaterialTheme {
                if (onboardingDone) {
                    App(
                        liveRateText = liveRateText,
                        liveSessionText = liveSessionText,
                        liveDurationText = liveDurationText,
                        liveCurrentNode = liveCurrentNode,
                        liveSamples = liveSamples,
                        liveDayHistory = liveDayHistory,
                        liveWeekHistory = liveWeekHistory,
                        coreDiedNote = coreDiedNote,
                        onClearCoreDiedNote = { coreDiedNote = null },
                        stopFailedNote = stopFailedNote,
                        onClearStopFailedNote = { stopFailedNote = null },
                        orphanNote = orphanCoreNote,
                        coreStaleNote = coreStaleNote,
                        autoConnectBusy = autoConnectBusy,
                        autoConnectNote = autoConnectNote,
                        onClearAutoConnectNote = {
                            autoConnectNote = null
                        },
                    )
                } else {
                    OnboardingScreen(
                        onFinish = { onboardingDone = true },
                        onExit = {
                            // Declining the disclaimer before the
                            // home page ever composed: no core can
                            // be running yet, so the stop result
                            // cannot strand anything.
                            CoreBridge.stop()
                            exitApplication()
                        },
                    )
                }
            }
        }
    }
    }
}

@Composable
internal fun App(
    // Live traffic values sampled at the application top level
    // (#12); defaults keep the off-screen preview (PreviewMain)
    // compiling without a running core.
    liveRateText: String = "↓ 0 B/s   ↑ 0 B/s",
    liveSessionText: String = "本次会话 0 B",
    liveDurationText: String = "",
    liveCurrentNode: String? = null,
    liveSamples: List<RateSample> = emptyList(),
    liveDayHistory: List<HourTraffic> = TrafficHistory.last24Hours(),
    liveWeekHistory: List<HourTraffic> = TrafficHistory.last7Days(),
    coreDiedNote: String? = null,
    onClearCoreDiedNote: () -> Unit = {},
    stopFailedNote: String? = null,
    onClearStopFailedNote: () -> Unit = {},
    orphanNote: String? = null,
    coreStaleNote: String? = null,
    autoConnectBusy: Boolean = false,
    autoConnectNote: String? = null,
    onClearAutoConnectNote: () -> Unit = {},
) {
    var selectedNav by remember { mutableStateOf(0) }

    // Ctrl+F targets for the pages that have a search field; the
    // root key handler below routes the shortcut to whichever page
    // is on screen. Pages without a search field ignore it.
    val nodesSearchFocus = remember { FocusRequester() }
    val connectionsSearchFocus = remember { FocusRequester() }
    val rulesSearchFocus = remember { FocusRequester() }
    val logsSearchFocus = remember { FocusRequester() }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    event.isCtrlPressed && event.key == Key.F
                ) {
                    val target = when (selectedNav) {
                        1 -> nodesSearchFocus
                        2 -> connectionsSearchFocus
                        4 -> rulesSearchFocus
                        5 -> logsSearchFocus
                        else -> null
                    }
                    if (target != null) {
                        runCatching { target.requestFocus() }
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            },
    ) {
        Sidebar(
            selected = selectedNav,
            onSelect = { selectedNav = it },
        )

        Box(modifier = Modifier.fillMaxSize()) {
            when (selectedNav) {
                0 -> HomePage(
                    liveRateText = liveRateText,
                    liveSessionText = liveSessionText,
                    liveDurationText = liveDurationText,
                    liveCurrentNode = liveCurrentNode,
                    liveSamples = liveSamples,
                    liveDayHistory = liveDayHistory,
                    liveWeekHistory = liveWeekHistory,
                    coreDiedNote = coreDiedNote,
                    onClearCoreDiedNote = onClearCoreDiedNote,
                    stopFailedNote = stopFailedNote,
                    onClearStopFailedNote = onClearStopFailedNote,
                    orphanNote = orphanNote,
                    coreStaleNote = coreStaleNote,
                    autoConnectBusy = autoConnectBusy,
                    autoConnectNote = autoConnectNote,
                    onClearAutoConnectNote = onClearAutoConnectNote,
                )
                1 -> NodesPage(nodesSearchFocus)
                2 -> ConnectionsPage(connectionsSearchFocus)
                3 -> SubscriptionsPage()
                4 -> RulesPage(rulesSearchFocus)
                5 -> LogsPage(logsSearchFocus)
                6 -> SettingsPage()
                else -> Text(
                    text = "${NAV_ITEMS[selectedNav]}（开发中）",
                    color = TextDim,
                    fontSize = 16.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}

@Composable
private fun Sidebar(selected: Int, onSelect: (Int) -> Unit) {
    Column(
        modifier = Modifier
            .width(180.dp)
            .fillMaxHeight()
            .background(PanelDark)
            .padding(vertical = 20.dp, horizontal = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WindowMascot(size = 34)
            Spacer(Modifier.width(10.dp))
            Text(
                text = "TuxunDL",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        Spacer(Modifier.height(28.dp))

        NAV_ITEMS.forEachIndexed { index, label ->
            val active = index == selected
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) Indigo else Color.Transparent)
                    .clickable { onSelect(index) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = label,
                    color = if (active) Color.White else TextDim,
                    fontSize = 15.sp,
                )
            }
            Spacer(Modifier.height(4.dp))
        }

        Spacer(Modifier.weight(1f))

        Text(
            text = "${Platform.editionName} 版 v${DesktopUpdateCheck.CURRENT_VERSION}",
            color = TextDim,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun HomePage(
    liveRateText: String = "↓ 0 B/s   ↑ 0 B/s",
    liveSessionText: String = "本次会话 0 B",
    liveDurationText: String = "",
    liveCurrentNode: String? = null,
    liveSamples: List<RateSample> = emptyList(),
    liveDayHistory: List<HourTraffic> = TrafficHistory.last24Hours(),
    liveWeekHistory: List<HourTraffic> = TrafficHistory.last7Days(),
    coreDiedNote: String? = null,
    onClearCoreDiedNote: () -> Unit = {},
    stopFailedNote: String? = null,
    onClearStopFailedNote: () -> Unit = {},
    orphanNote: String? = null,
    coreStaleNote: String? = null,
    autoConnectBusy: Boolean = false,
    autoConnectNote: String? = null,
    onClearAutoConnectNote: () -> Unit = {},
) {
    // Connection state lives in CoreBridge (Compose state), so this
    // page and the tray menu never disagree about it.
    val connected = CoreBridge.running
    // Core up but traffic not going through it (Linux system
    // proxy could not be set automatically): Compose state in
    // CoreBridge, so this banner appears when the warning is
    // set and disappears when it is cleared.
    val startWarning = CoreBridge.lastStartWarning
    var busy by remember { mutableStateOf(false) }
    var statusNote by remember { mutableStateOf(orphanNote) }
    // Routing mode (rule / global / direct), edited right here under
    // the power button; stored in SettingsStore and written into the
    // generated config, so a change applies on the next connect —
    // the same behaviour as the log level and port settings.
    var coreMode by remember { mutableStateOf(SettingsStore.coreMode()) }
    val scope = rememberCoroutineScope()
    // Leftover system proxy from an unclean exit (crash, killed
    // process): Windows still points browsers at our port while the
    // core is down. Detected read-only; the banner offers the fix.
    var staleProxy by remember { mutableStateOf(false) }

    // Check for a leftover system proxy whenever the connection
    // state settles to stopped (page open included).
    LaunchedEffect(connected) {
        staleProxy = !connected &&
            SystemProxy.pointsAtAppPort(SettingsStore.mixedPort())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (staleProxy) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF3A2A1E))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "系统代理还开着并指向本程序的端口，但核心没有在运行——" +
                        "多半是上次没正常退出留下的，浏览器会因此上不了网。",
                    color = Color(0xFFF0D9B5),
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "清理",
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Indigo)
                        .clickable {
                            // Say only what disable() actually
                            // did: on failure the banner stays
                            // (the proxy is still pointing at
                            // the dead port) and the note says
                            // the cleanup did not happen.
                            if (SystemProxy.disable()) {
                                staleProxy = false
                                statusNote = "已清理残留的系统代理"
                            } else {
                                statusNote =
                                    "残留的系统代理没清掉，" +
                                        "还指向本程序的端口；" +
                                        "可以再点一次清理，" +
                                        "或到系统设置里手动关掉代理"
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        if (startWarning != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF3A2A1E))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = startWarning,
                    color = Color(0xFFF0D9B5),
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        Spacer(Modifier.height(12.dp))

        WindowMascot(size = 84)

        Spacer(Modifier.height(20.dp))

        PowerButton(
            connected = connected,
            onClick = {
                if (busy || autoConnectBusy) return@PowerButton
                scope.launch {
                    // A manual toggle means the user is handling
                    // the connection themselves; the "core died"
                    // and auto-connect notes stop applying
                    // either way.
                    onClearCoreDiedNote()
                    onClearAutoConnectNote()
                    // #31: busy resets in finally on every path —
                    // success, failure, exception, early return —
                    // so the button never sticks on "处理中…".
                    busy = true
                    try {
                        if (CoreBridge.running) {
                            // #27: never pretend a failed stop
                            // disconnected; the core is still
                            // running and the user can retry.
                            if (CoreBridge.stop()) {
                                statusNote = null
                                onClearStopFailedNote()
                            } else {
                                statusNote =
                                    "核心没停掉，还在运行，可以再点一次断开"
                            }
                        } else {
                            val profile = CoreBridge.profileFile()
                            if (!profile.exists()) {
                                statusNote = "还没有订阅配置，先到订阅页添加"
                            } else if (SettingsStore.tunMode() &&
                                Elevation.isWindows() &&
                                !Elevation.isElevated()
                            ) {
                                // TUN needs administrator rights:
                                // restart elevated; Windows shows
                                // its UAC prompt. Only when the new
                                // instance proves it is alive (#23
                                // heartbeat) does this one stop and
                                // exit; a failed elevation leaves
                                // the app in place with the reason
                                // on screen. busy stays on while
                                // waiting, and #22 turns any second
                                // trigger into a Waiting answer
                                // instead of a second UAC box.
                                statusNote =
                                    "TUN 需要管理员权限，正在等 UAC…"
                                when (
                                    val result = Elevation
                                        .relaunchElevated(connectNow = true)
                                ) {
                                    is Elevation.RelaunchResult.Launched -> {
                                        // Release the mutex for the
                                        // elevated instance even if
                                        // the core stop reports
                                        // failure; its orphan-core
                                        // check catches a leftover.
                                        CoreBridge.stop()
                                        removeTrayIcons()
                                        // #91: force throttled history
                                        // to disk before the handoff
                                        // exit; runCatching so a failed
                                        // flush cannot block releasing
                                        // the mutex for the elevated
                                        // instance.
                                        runCatching { TrafficHistory.flush() }
                                        exitProcess(0)
                                    }
                                    is Elevation.RelaunchResult.Waiting ->
                                        statusNote =
                                            "正在等 UAC，点“是”后会自动以管理员身份重启"
                                    is Elevation.RelaunchResult.Failed ->
                                        statusNote = result.reason
                                }
                            } else {
                                val ok = CoreBridge.start(
                                    profileYaml = profile.readText(),
                                    tunMode = SettingsStore.tunMode(),
                                    mixedPort = SettingsStore.mixedPort(),
                                )
                                if (ok) onClearStopFailedNote()
                                statusNote = if (ok) {
                                    null
                                } else {
                                    CoreBridge.lastStartError
                                        ?: "核心启动失败，细节在日志页"
                                }
                                if (!ok) {
                                    notifyDesktop(
                                        "TuxunDL 连接失败",
                                        statusNote!!,
                                    )
                                }
                            }
                        }
                    } catch (
                        e: kotlinx.coroutines.CancellationException
                    ) {
                        throw e
                    } catch (e: Exception) {
                        statusNote =
                            "操作失败（${e.message}），细节在日志页"
                    } finally {
                        busy = false
                    }
                }
            },
        )

        Spacer(Modifier.height(16.dp))

        Text(
            text = when {
                busy || autoConnectBusy -> "处理中…"
                statusNote != null -> statusNote!!
                autoConnectNote != null -> autoConnectNote!!
                // #27: a stop that failed outranks "已连接" — the
                // core is running, but not because the user wants
                // it to be.
                stopFailedNote != null -> stopFailedNote!!
                coreDiedNote != null -> coreDiedNote!!
                // #40: 1-2 failed polls — below every failure note
                // above, above the plain connected line.
                coreStaleNote != null -> coreStaleNote!!
                connected -> "已连接$liveDurationText"
                else -> "未连接"
            },
            color = when {
                coreDiedNote != null -> WarnRed
                stopFailedNote != null && statusNote == null -> WarnAmber
                // #40: amber only when the stale note is the text
                // actually shown (busy / statusNote outrank it).
                coreStaleNote != null && !busy &&
                    !autoConnectBusy &&
                    statusNote == null &&
                    autoConnectNote == null -> WarnAmber
                connected -> IndigoSoft
                else -> TextDim
            },
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
        )

        Spacer(Modifier.height(14.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(
                "rule" to "规则",
                "global" to "全局",
                "direct" to "直连",
            ).forEach { (value, label) ->
                HomeModeChip(label, coreMode == value) {
                    if (coreMode != value) {
                        coreMode = value
                        SettingsStore.setCoreMode(value)
                        statusNote = "已切换为${label}模式，下次连接生效"
                    }
                }
            }
        }

        Spacer(Modifier.height(28.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            InfoCard(
                title = "当前节点",
                main = if (connected) (liveCurrentNode ?: "读取中…") else "尚未选择",
                sub = "到节点页选择",
                modifier = Modifier.weight(1f),
            )
            InfoCard(
                title = "流量",
                main = liveRateText,
                sub = liveSessionText,
                modifier = Modifier.weight(1f),
            )
        }

        // The active subscription's data plan, when the provider
        // reports one: used / total as a bar, plus the expiry date.
        val activeSub = remember { SubscriptionStore.active() }
        if (activeSub != null && activeSub.trafficTotal > 0) {
            Spacer(Modifier.height(16.dp))
            SubscriptionTrafficCard(
                sub = activeSub,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (connected) {
            Spacer(Modifier.height(16.dp))
            TrafficChart(samples = liveSamples, modifier = Modifier.fillMaxWidth())
        }

        Spacer(Modifier.height(16.dp))
        TrafficDayCard(
            buckets = liveDayHistory,
            weekBuckets = liveWeekHistory,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * The active subscription's data plan at a glance: how much of the
 * quota is used, as a bar, and when the plan expires. Only composed
 * when the provider reports usage (subscription-userinfo).
 */
@Composable
private fun SubscriptionTrafficCard(
    sub: Subscription,
    modifier: Modifier = Modifier,
) {
    val fraction = if (sub.trafficTotal > 0) {
        (sub.trafficUsed.toDouble() / sub.trafficTotal.toDouble())
            .coerceIn(0.0, 1.0)
            .toFloat()
    } else {
        0f
    }
    val warning = expiryWarning(sub.expireAt)
    val expireText = if (sub.expireAt > 0 && warning == null) {
        val date = java.time.Instant.ofEpochSecond(sub.expireAt)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
        " · 到期 $date"
    } else {
        ""
    }
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = PanelDark),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row {
                Text(
                    text = "订阅流量 · ${sub.name}",
                    color = TextDim,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(fraction * 100).toInt()}%",
                    color = IndigoSoft,
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0xFF2A2A3A)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(4.dp))
                        .background(Indigo),
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "已用 ${fmtBytes(sub.trafficUsed)} / 共 " +
                    "${fmtBytes(sub.trafficTotal)}$expireText",
                color = Color.White,
                fontSize = 14.sp,
            )
            if (warning != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = warning.text,
                    color = if (warning.expired) WarnRed else WarnAmber,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/**
 * The last two minutes of traffic as two lines: download in indigo,
 * upload in soft indigo, scaled to the busiest sample in the window.
 */
@Composable
private fun TrafficChart(
    samples: List<RateSample>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(PanelDark)
            .padding(16.dp),
    ) {
        Row {
            Text(
                text = "实时流量",
                color = TextDim,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Text(text = "↓ 下载", color = IndigoSoft, fontSize = 12.sp)
            Text(text = "   ↑ 上传", color = Color(0xFF6E6E8C), fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        androidx.compose.foundation.Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(88.dp),
        ) {
            if (samples.size < 2) return@Canvas
            val maxValue = samples.maxOf { maxOf(it.down, it.up) }
                .coerceAtLeast(1L)
                .toFloat()
            // #94: X is proportional to elapsed time between the
            // first and last sample, not to the sample index, so
            // poll jitter and pauses keep their real width.
            val firstAt = samples.first().atMillis
            val spanMs = (samples.last().atMillis - firstAt)
                .coerceAtLeast(1L)
                .toFloat()
            fun line(valueOf: (RateSample) -> Long, color: Color) {
                val path = androidx.compose.ui.graphics.Path()
                samples.forEachIndexed { index, sample ->
                    val x = (size.width *
                        (sample.atMillis - firstAt).toFloat() / spanMs)
                        .coerceIn(0f, size.width)
                    val y = size.height -
                        size.height * (valueOf(sample) / maxValue) * 0.92f
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f))
            }
            line({ it.down }, IndigoSoft)
            line({ it.up }, Color(0xFF6E6E8C))
        }
        // #93: the window's peak rates as a caption line, so the
        // chart's scale is readable without guessing from the
        // current-rate card. Plain Text, never drawn in Canvas.
        Spacer(Modifier.height(6.dp))
        Text(
            text = "峰值 ↓ ${fmtBytes(samples.maxOfOrNull { it.down } ?: 0L)}/s" +
                " · ↑ ${fmtBytes(samples.maxOfOrNull { it.up } ?: 0L)}/s",
            color = TextDim,
            fontSize = 11.sp,
        )
    }
}

/**
 * Recent traffic as stacked bars: download in soft indigo below,
 * upload in grey on top. Two views over the same persisted
 * TrafficHistory data — the last 24 hours by hour, or the last
 * 7 days with each day's hours summed into one bar. The data
 * survives restarts; hours when the app was not running simply
 * stay empty. Day-level history only reaches back as far as the
 * hour buckets are kept (7 days since 1.6.4), so right after
 * upgrading the 7-day view may show fewer days with data.
 */
@Composable
private fun TrafficDayCard(
    buckets: List<HourTraffic>,
    weekBuckets: List<HourTraffic>,
    modifier: Modifier = Modifier,
) {
    var showWeek by remember { mutableStateOf(false) }
    val shown = if (showWeek) weekBuckets else buckets
    val totalDown = shown.sumOf { it.down }
    val totalUp = shown.sumOf { it.up }
    fun bucketLabel(epochSec: Long): String =
        java.time.Instant.ofEpochSecond(epochSec)
            .atZone(java.time.ZoneId.systemDefault())
            .format(
                java.time.format.DateTimeFormatter.ofPattern(
                    if (showWeek) "M月d日" else "HH:00",
                ),
            )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(PanelDark)
            .padding(16.dp),
    ) {
        Row {
            Text(
                text = if (showWeek) "7 天流量" else "24 小时流量",
                color = TextDim,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "↓ ${fmtBytes(totalDown)} · ↑ ${fmtBytes(totalUp)}",
                color = IndigoSoft,
                fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TrafficRangeChip("24 小时", !showWeek) { showWeek = false }
            TrafficRangeChip("7 天", showWeek) { showWeek = true }
        }
        Spacer(Modifier.height(12.dp))
        if (totalDown + totalUp == 0L) {
            Text(
                text = if (showWeek) {
                    "还没有记录到流量，连接后会按天累积起来"
                } else {
                    "还没有记录到流量，连接后会按小时累积起来"
                },
                color = TextDim,
                fontSize = 13.sp,
            )
        } else {
            androidx.compose.foundation.Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(90.dp),
            ) {
                val maxTotal = shown.maxOf { it.down + it.up }
                    .coerceAtLeast(1L)
                    .toFloat()
                val gap = 3.dp.toPx()
                val barWidth = (size.width - gap * (shown.size - 1)) / shown.size
                shown.forEachIndexed { index, bucket ->
                    val x = index * (barWidth + gap)
                    val downH = size.height * (bucket.down.toFloat() / maxTotal)
                    val upH = size.height * (bucket.up.toFloat() / maxTotal)
                    drawRect(
                        color = IndigoSoft,
                        topLeft = Offset(x, size.height - downH),
                        size = Size(barWidth, downH),
                    )
                    drawRect(
                        color = Color(0xFF6E6E8C),
                        topLeft = Offset(x, size.height - downH - upH),
                        size = Size(barWidth, upH),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = bucketLabel(shown.first().hour),
                    color = TextDim,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = bucketLabel(shown[shown.size / 2].hour),
                    color = TextDim,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (showWeek) "今天" else "现在",
                    color = TextDim,
                    fontSize = 11.sp,
                )
            }
            // #93: name the busiest bucket and when it was, so
            // the tallest bar is not anonymous. bucketLabel
            // already switches HH:00 / M月d日 with the view.
            shown.maxByOrNull { it.down + it.up }?.let { peak ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (showWeek) {
                        "单日最高 ${fmtBytes(peak.down + peak.up)}" +
                            "（${bucketLabel(peak.hour)}）"
                    } else {
                        "单小时最高 ${fmtBytes(peak.down + peak.up)}" +
                            "（${bucketLabel(peak.hour)}）"
                    },
                    color = TextDim,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

/** One range toggle chip inside the traffic history card. */
@Composable
private fun TrafficRangeChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (active) Color.White else TextDim,
        fontSize = 12.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Indigo else Color(0xFF2A2A3A))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

@Composable
private fun PowerButton(connected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(148.dp)
            .clip(CircleShape)
            .background(if (connected) Indigo else PanelDark)
            .border(
                width = 3.dp,
                color = if (connected) IndigoSoft else TextDim,
                shape = CircleShape,
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        // The power symbol is drawn, not a font glyph: the ⏻ character
        // is missing from common fonts and rendered as a tofu box.
        Canvas(modifier = Modifier.size(56.dp)) {
            val stroke = size.minDimension * 0.11f
            val radius = size.minDimension * 0.36f
            drawArc(
                color = Color.White,
                startAngle = -55f,
                sweepAngle = 290f,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = Size(radius * 2, radius * 2),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            drawLine(
                color = Color.White,
                start = Offset(center.x, center.y - radius * 1.28f),
                end = Offset(center.x, center.y - radius * 0.1f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** One routing-mode chip under the power button (cf. settings chips). */
@Composable
private fun HomeModeChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = Color.White,
        fontSize = 14.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Indigo else PanelDark)
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 8.dp),
    )
}

private fun fmtBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    // #108: Locale.ROOT pins the decimal point; a comma-decimal
    // locale would otherwise render "1,5 MB" here.
    bytes < 1024 * 1024 ->
        String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 ->
        String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
    else ->
        String.format(Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
}

@Composable
private fun InfoCard(
    title: String,
    main: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = PanelDark),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(text = title, color = TextDim, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                text = main,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Text(text = sub, color = TextDim, fontSize = 13.sp)
        }
    }
}

/**
 * The Windows mascot: a four-pane window character (the Android robot
 * stays exclusive to the Android edition). Drawn in Compose for the
 * skeleton; the final art replaces this placeholder.
 */
@Composable
internal fun WindowMascot(size: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        // Antenna with the glowing node dot, shared with the Android mascot.
        Box(
            modifier = Modifier
                .size(3.dp, 8.dp)
                .background(TextDim),
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(IndigoSoft),
        )

        Spacer(Modifier.height(2.dp))

        Column(
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Indigo)
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(2) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    repeat(2) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.White.copy(alpha = 0.85f)),
                        )
                    }
                }
            }
        }
    }
}
