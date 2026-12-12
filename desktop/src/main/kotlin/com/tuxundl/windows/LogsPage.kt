package com.tuxundl.windows

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

private val Indigo get() = ThemeState.accent
private val PanelDark = Color(0xFF1E1E2A)
private val TextDim = Color(0xFF9A9AB0)
private val LogText = Color(0xFFC9C9D6)
private val LogWarn = Color(0xFFFFB84D)
private val LogError = Color(0xFFFF6B6B)

/** #62: how close to the bottom (px) still counts as following it. */
private const val NEAR_BOTTOM_PX = 96

/**
 * Logs page: tails of the app log (bridge decisions, errors) and the
 * core log (mihomo's own output), both kept in the app data folder.
 * Lines are colored by level (errors red, warnings amber) and the
 * search keyword is highlighted in place, so a failure stands out
 * instead of hiding in a wall of grey text.
 */
@Composable
internal fun LogsPage(
    searchFocusRequester: FocusRequester = FocusRequester(),
) {
    var source by remember { mutableStateOf("app") }
    var tick by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var autoRefresh by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var autoScroll by remember { mutableStateOf(true) }
    // #62: whether auto-scroll may pull the view to the bottom.
    // True while the user sits at (or near) the bottom and from
    // the start; the moment they scroll up to read history it
    // turns false and refresh ticks stop yanking the view back
    // down, until they scroll back near the bottom themselves.
    var followBottom by remember { mutableStateOf(true) }
    var exportNote by remember { mutableStateOf<String?>(null) }
    val scrollState = rememberScrollState()

    // While auto-refresh is on, re-read the current log every 2 seconds.
    LaunchedEffect(autoRefresh, source) {
        while (autoRefresh) {
            delay(2000)
            tick++
        }
    }

    // The armed "confirm clear" state disarms itself after 3 seconds.
    LaunchedEffect(confirmClear) {
        if (confirmClear) {
            delay(3000)
            confirmClear = false
        }
    }

    val file = File(
        CoreBridge.workDir,
        if (source == "app") "app.log" else "core.log",
    )

    // #62: track whether the user is parked near the bottom.
    // Only a change of the scroll position itself counts: new
    // lines growing maxValue under a stationary view must not
    // read as "user scrolled away", or following would switch
    // itself off on the first refresh tick. Scrolling up past the
    // near-bottom band pauses following; scrolling back into the
    // band (or the programmatic jump to the very bottom) resumes
    // it. The band is in pixels, a few log lines tall.
    LaunchedEffect(scrollState) {
        var prevValue = scrollState.value
        snapshotFlow { scrollState.value to scrollState.maxValue }
            .collect { position ->
                val value = position.first
                val maxValue = position.second
                if (value != prevValue) {
                    followBottom = maxValue - value <= NEAR_BOTTOM_PX
                }
                prevValue = value
            }
    }

    // Keep the newest line in view on open and on every refresh
    // tick, but only while the auto-scroll switch is on AND the
    // user is still following the bottom (#62): someone who
    // scrolled up to read old lines is left where they are.
    // Switching source re-arms following (see the tab clicks), so
    // the other log opens at its newest line. Typing in the
    // search box deliberately does not jump anywhere: the view
    // keeps its position (clamped if the filtered text shrinks)
    // instead of being thrown to the bottom on every keystroke.
    // The small delay lets the scroll state learn the new content
    // height first; followBottom is read after it, so a scroll-up
    // inside that window is still honoured.
    LaunchedEffect(autoScroll, tick, source) {
        if (autoScroll) {
            delay(60)
            if (followBottom) {
                scrollState.scrollTo(scrollState.maxValue)
            }
        }
    }

    // The newest 300 lines of the current source, before filtering.
    // Null when the file is missing or cannot be read.
    // #13: read from the tail instead of readLines() over the whole
    // file, so a 50 MB core.log no longer freezes the page. The 300
    // line cap matches the write-side 5 MB rotation threshold
    // (see the design card's #13 contract).
    val rawLines = remember(source, tick) {
        if (!file.exists()) {
            null
        } else {
            runCatching { tailLines(file, 300) }.getOrNull()
        }
    }
    val lines = remember(rawLines, query) {
        val all = rawLines ?: return@remember emptyList()
        if (query.isBlank()) {
            all
        } else {
            all.filter { it.contains(query, ignoreCase = true) }
        }
    }
    val placeholder = when {
        rawLines == null && !file.exists() -> "暂无日志"
        rawLines == null -> "日志读取失败"
        lines.isEmpty() && query.isNotBlank() -> "没有包含「$query」的日志行"
        lines.isEmpty() -> "暂无日志"
        else -> null
    }
    // Plain-text view of what is on screen, for the export fallback.
    val text = placeholder ?: lines.joinToString("\n")

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "日志",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LogTab("应用", source == "app") {
                    source = "app"
                    confirmClear = false
                    // #62: the other log opens at its newest line.
                    followBottom = true
                }
                LogTab("核心", source == "core") {
                    source = "core"
                    confirmClear = false
                    followBottom = true
                }
                LogTab("自动刷新", autoRefresh) { autoRefresh = !autoRefresh }
                LogTab("自动滚到底", autoScroll) {
                    autoScroll = !autoScroll
                    // #62: switching auto-scroll on is an explicit
                    // "take me to the bottom and follow", even if
                    // the user had scrolled up before.
                    if (autoScroll) followBottom = true
                }
                LogTab("导出", false) {
                    val target = pickLogExportFile(source)
                    if (target != null) {
                        exportNote = runCatching {
                            val content = if (file.exists()) {
                                file.readText()
                            } else {
                                text
                            }
                            target.writeText(content)
                            "已导出到 ${target.name}"
                        }.getOrElse { "导出失败：${it.message}" }
                    }
                }
                LogTab("刷新", false) { tick++ }
                LogTab(if (confirmClear) "确认清空？" else "清空", confirmClear) {
                    if (confirmClear) {
                        runCatching { file.writeText("") }
                        confirmClear = false
                        tick++
                    } else {
                        confirmClear = true
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索日志", color = TextDim, fontSize = 14.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
        )

        if (exportNote != null) {
            Spacer(Modifier.height(10.dp))
            Text(text = exportNote!!, color = TextDim, fontSize = 13.sp)
        }

        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(PanelDark)
                .verticalScroll(scrollState)
                .padding(14.dp),
        ) {
            if (placeholder != null) {
                Text(
                    text = placeholder,
                    color = LogText,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            } else {
                lines.forEach { line ->
                    LogLine(line = line, query = query)
                }
            }
        }
    }
}

/**
 * The last [maxLines] lines of [file], read from the tail backwards
 * so a huge log file is never loaded whole. Reads in 8 KB chunks
 * from the end and stops once enough line breaks have been seen;
 * the bytes are decoded once, so a multi-byte character split by a
 * chunk boundary still decodes correctly. A trailing newline does
 * not produce a phantom empty line.
 */
private fun tailLines(file: File, maxLines: Int): List<String> {
    RandomAccessFile(file, "r").use { raf ->
        val chunkSize = 8192L
        var pos = raf.length()
        val chunks = ArrayDeque<ByteArray>()
        var newlines = 0
        while (pos > 0 && newlines <= maxLines) {
            val start = maxOf(0L, pos - chunkSize)
            val size = (pos - start).toInt()
            val buf = ByteArray(size)
            raf.seek(start)
            raf.readFully(buf)
            chunks.addFirst(buf)
            newlines += buf.count { it == '\n'.code.toByte() }
            pos = start
        }
        val bytes = chunks.fold(ByteArray(0)) { acc, b -> acc + b }
        val lines = bytes.decodeToString().split('\n')
        val trimmed = if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.dropLast(1)
        } else {
            lines
        }
        return trimmed.takeLast(maxLines).map { it.removeSuffix("\r") }
    }
}

/**
 * Base color of one log line, by the level it carries: errors red,
 * warnings amber, everything else the plain log grey. Both log
 * sources are plain text, so the level is read from the line itself
 * (the core writes level=error / level=warning; the app log uses
 * words like 错误 / 失败）. A line with no level marker keeps the
 * default color. Matching is by containment, not line start, so
 * the app log's "[yyyy-MM-dd HH:mm:ss] [INFO]" prefix (#61) does
 * not hide the level words behind it.
 */
private fun logLineColor(line: String): Color {
    val lower = line.lowercase()
    return when {
        "error" in lower || "fatal" in lower || "panic" in lower ||
            "错误" in line || "失败" in line -> LogError
        "warn" in lower || "警告" in line -> LogWarn
        else -> LogText
    }
}

/**
 * One log line: colored by level, with every occurrence of the
 * search keyword highlighted (accent background, bold white text)
 * so matches are visible while scrolling, not just filtered to.
 */
@Composable
private fun LogLine(line: String, query: String) {
    val annotated = remember(line, query) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = logLineColor(line))) {
                append(line.ifEmpty { " " })
            }
            if (query.isNotBlank()) {
                var from = 0
                while (true) {
                    val start = line.indexOf(query, from, ignoreCase = true)
                    if (start < 0) break
                    addStyle(
                        SpanStyle(
                            background = Indigo.copy(alpha = 0.55f),
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        ),
                        start,
                        start + query.length,
                    )
                    from = start + query.length
                }
            }
        }
    }
    Text(
        text = annotated,
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
    )
}

/**
 * The system save dialog for exporting a log (same AWT pattern as
 * the backup picker in Backup.kt). Returns null when cancelled.
 */
private fun pickLogExportFile(source: String): File? {
    val dialog = java.awt.FileDialog(
        null as java.awt.Frame?,
        "导出日志",
        java.awt.FileDialog.SAVE,
    )
    dialog.file = if (source == "app") "tuxundl-app.log" else "tuxundl-core.log"
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name)
}

@Composable
private fun LogTab(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (active) Color.White else TextDim,
        fontSize = 14.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Indigo else PanelDark)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
