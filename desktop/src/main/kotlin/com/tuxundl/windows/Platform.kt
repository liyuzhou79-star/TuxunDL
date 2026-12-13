package com.tuxundl.windows

import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Which desktop edition this build is, decided once from the OS the
 * app runs on. The Windows, Linux and Mac editions share this whole
 * source tree (the package name is historical); every platform
 * difference — system proxy, autostart, TUN elevation, update
 * tags — branches on these flags and keeps the other platforms'
 * behaviour untouched.
 */
object Platform {

    val isWindows: Boolean =
        System.getProperty("os.name").contains("Windows", ignoreCase = true)

    val isLinux: Boolean =
        System.getProperty("os.name").contains("Linux", ignoreCase = true)

    val isMac: Boolean =
        System.getProperty("os.name").contains("Mac", ignoreCase = true)

    /** "Windows", "Linux" or "Mac", for the version labels in the UI. */
    val editionName: String
        get() = when {
            isLinux -> "Linux"
            isMac -> "Mac"
            else -> "Windows"
        }

    /**
     * Open a folder in the OS file manager: Explorer through AWT
     * on Windows (AWT's Desktop is unreliable on Linux desktops),
     * xdg-open on Linux, open on macOS. False when neither route
     * worked, so the caller can fall back to just showing the path.
     */
    fun openInFileManager(dir: File): Boolean = when {
        isLinux -> runHelper("xdg-open", dir.absolutePath)
        isMac -> runHelper("/usr/bin/open", dir.absolutePath)
        else -> runCatching {
            val desktop = java.awt.Desktop.getDesktop()
            check(
                desktop.isSupported(java.awt.Desktop.Action.OPEN),
            )
            desktop.open(dir)
        }.isSuccess
    }

    /**
     * Open a web link in the default browser. AWT's Desktop is
     * unreliable on Linux desktops, so Linux goes through xdg-open
     * and macOS through open; Windows keeps Desktop.browse. Only
     * http/https links are opened. False when the helper is
     * missing, exits non-zero, or Desktop refuses — the caller can
     * then show the link for manual copying instead of failing
     * silently.
     */
    fun openUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme != "http" && uri.scheme != "https") return false
        return when {
            isLinux -> runHelper("xdg-open", url)
            isMac -> runHelper("/usr/bin/open", url)
            else -> runCatching {
                val desktop = java.awt.Desktop.getDesktop()
                check(
                    desktop.isSupported(java.awt.Desktop.Action.BROWSE),
                )
                desktop.browse(uri)
            }.isSuccess
        }
    }

    /**
     * Run a desktop helper (xdg-open / open) and briefly wait for
     * its exit code: these helpers report a missing browser or
     * file manager by exiting non-zero almost immediately, and
     * ignoring that made failures silent. One still running after
     * the short wait has handed off to the real application, so
     * that counts as success and the process is left alone.
     */
    private fun runHelper(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (process.waitFor(3, TimeUnit.SECONDS)) {
                process.exitValue() == 0
            } else {
                true
            }
        }.getOrDefault(false)

    /**
     * Directory chooser for the data-dir pickers (onboarding and
     * settings). AWT's FileDialog cannot pick folders portably, so
     * this is Swing's JFileChooser in directories-only mode. Null
     * when the user cancels or the dialog cannot open — callers
     * then just keep the current folder and say so, never fail
     * silently.
     */
    fun pickDirectory(title: String): File? {
        if (isMac) return pickDirectoryMac(title)
        return pickDirectorySwing(title)
    }

    /**
     * macOS native folder chooser: AWT's FileDialog with the
     * apple.awt.fileDialogForDirectories property picks folders
     * in the real Finder-style dialog instead of Swing's
     * cross-platform one. The property is restored afterwards so
     * no later file dialog inherits folder mode. Null on cancel.
     * Windows/Linux keep the Swing chooser below, untouched.
     */
    private fun pickDirectoryMac(title: String): File? = runCatching {
        val key = "apple.awt.fileDialogForDirectories"
        val previous = System.getProperty(key)
        System.setProperty(key, "true")
        try {
            val dialog = java.awt.FileDialog(
                null as java.awt.Frame?,
                title,
                java.awt.FileDialog.LOAD,
            )
            dialog.isVisible = true
            val dir = dialog.directory
            val file = dialog.file
            if (dir != null && file != null) File(dir, file) else null
        } finally {
            if (previous == null) {
                System.clearProperty(key)
            } else {
                System.setProperty(key, previous)
            }
        }
    }.getOrNull()

    private fun pickDirectorySwing(title: String): File? = runCatching {
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        if (chooser.showOpenDialog(null) ==
            javax.swing.JFileChooser.APPROVE_OPTION
        ) {
            chooser.selectedFile
        } else {
            null
        }
    }.getOrNull()
}
