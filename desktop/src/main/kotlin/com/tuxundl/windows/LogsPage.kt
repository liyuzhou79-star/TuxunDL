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
import androidx.compose.runtime.rememberCoroutineScope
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
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    // #97/#113: one note line reports export and clear outcomes.
    var actionNote by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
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
                LogTab(if (exporting) "导出中…" else "导出", false) {
                    // #97: the save dialog itself is modal UI, but the
                    // read/write of a possibly large log runs on the IO
                    // dispatcher so the page never freezes; the note
                    // gives the full path, not just the file name.
                    // #112: only the exported copy is redacted, the
                    // log file on disk is left untouched.
                    if (!exporting) {
                        val target = pickLogExportFile(source)
                        if (target != null) {
                            exporting = true
                            actionNote = "正在导出…"
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val content = if (file.exists()) {
                                            file.readText()
                                        } else {
                                            text
                                        }
                                        target.writeText(redactLogForExport(content))
                                    }
                                }
                                exporting = false
                                actionNote = result.fold(
                                    onSuccess = { "已导出到 ${target.absolutePath}" },
                                    onFailure = { "导出失败：${it.message}" },
                                )
                            }
                        }
                    }
                }
                LogTab("刷新", false) { tick++ }
                LogTab(if (confirmClear) "确认清空？" else "清空", confirmClear) {
                    if (confirmClear) {
                        confirmClear = false
                        // #113: say plainly whether clearing worked.
                        // A failure usually means the core still holds
                        // the file open, so point at disconnecting first
                        // instead of swallowing the exception in silence.
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { file.writeText("") }
                            }
                            actionNote = result.fold(
                                onSuccess = { "日志已清空" },
                                onFailure = {
                                    "清空失败：${it.message}。" +
                                        "可能核心正在占用日志文件，请先断开连接再清空。"
                                },
                            )
                            tick++
                        }
                    } else {
                        confirmClear = true
                    }
                }
            }
        }

        // #112: honest heads-up next to the export action. Export
        // redacts known secret shapes, but a log can still carry
        // subscription details in forms redaction does not know.
        Spacer(Modifier.height(8.dp))
        Text(
            text = "导出时会自动打码密码、令牌等敏感信息；" +
                "日志仍可能含订阅信息，分享前请检查。",
            color = TextDim,
            fontSize = 12.sp,
        )

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索日志", color = TextDim, fontSize = 14.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
        )

        if (actionNote != null) {
            Spacer(Modifier.height(10.dp))
            Text(text = actionNote!!, color = TextDim, fontSize = 13.sp)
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

// #95: structured level markers, tried before any word search.
// The core writes logfmt (level=error / level=warning); the app log
// writes a "[yyyy-MM-dd HH:mm:ss] [INFO]" prefix (#61), and older
// app lines may start with the level word itself （错误 / 失败 / 警告）.
private val CoreLevelRegex = Regex(
    """(?i)(?:^|[\s\[])level\s*=\s*"?([a-z]+)"?""",
)
private val AppLevelRegex = Regex(
    """(?i)^\s*(?:\[[^\]]*\]\s*){0,2}""" +
        """\[(error|fatal|panic|warn|warning|info|debug|trace)\]""",
)
private val BareLevelRegex = Regex(
    """(?i)^\s*(?:\[[^\]]*\]\s*)?""" +
        """(error|fatal|panic|warn|warning|错误|失败|警告)(?=[\s:\]：]|$)""",
)

// #95 fallback: a level word standing on its own. The lookarounds
// keep host names out: "error.example.com" (dot right after the
// word), "www.error.com" (dot right before it) and
// "https://error.example.com" (slash before it) must not dye a
// routine dial line red, while "connection error occurred" and a
// sentence-ending "error. Retrying" still count.
private val FallbackErrorRegex = Regex(
    """(?i)(?<![A-Za-z0-9_.\-/])(?:errors?|fatal|panic)""" +
        """(?![A-Za-z0-9_\-])(?!\.[A-Za-z])""",
)
private val FallbackWarnRegex = Regex(
    """(?i)(?<![A-Za-z0-9_.\-/])(?:warnings?|warn)""" +
        """(?![A-Za-z0-9_\-])(?!\.[A-Za-z])""",
)

/**
 * Base color of one log line, by the level it carries: errors red,
 * warnings amber, everything else the plain log grey (#95).
 *
 * A structured level decides on its own, in both directions: a
 * level=info / [INFO] line stays grey even when its message
 * mentions a host named error.example.com or a past 失败， and a
 * level=error line is red whatever else it says. Only a line with
 * no structured level falls back to searching for a standalone
 * level word (word boundaries, host names excluded) or the Chinese
 * level words 错误 / 失败 / 警告 anywhere in the line.
 */
private fun logLineColor(line: String): Color {
    val level = CoreLevelRegex.find(line)?.groupValues?.get(1)
        ?: AppLevelRegex.find(line)?.groupValues?.get(1)
        ?: BareLevelRegex.find(line)?.groupValues?.get(1)
    if (level != null) {
        return when (level.lowercase()) {
            "error", "fatal", "panic", "错误", "失败" -> LogError
            "warn", "warning", "警告" -> LogWarn
            else -> LogText
        }
    }
    return when {
        FallbackErrorRegex.containsMatchIn(line) ||
            "错误" in line || "失败" in line -> LogError
        FallbackWarnRegex.containsMatchIn(line) ||
            "警告" in line -> LogWarn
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

// #112: secret-shaped key names whose values are masked on export.
// Longer alternatives come first so access-token wins over token.
private val SECRET_KEYS =
    "access[-_]?token|refresh[-_]?token|api[-_]?key|private[-_]?key|" +
        "password|passwd|pwd|token|secret|authorization|credential|uuid|psk"

// Bare (unquoted) values use the same keys minus authorization:
// AuthorizationRegex already owns that shape, and a bare match
// would eat the Bearer/Basic scheme word as if it were the value.
private val SECRET_KEYS_BARE =
    "access[-_]?token|refresh[-_]?token|api[-_]?key|private[-_]?key|" +
        "password|passwd|pwd|token|secret|credential|uuid|psk"

private val UrlRegex = Regex("""(?i)https?://[^\s"'<>]+""")
private val AuthorizationRegex = Regex(
    """(?i)(authorization\s*[:=]\s*)(?:(bearer|basic)\s+)?\S+""",
)
private val BearerRegex = Regex(
    """(?i)\bbearer\s+[A-Za-z0-9._\-+/=]{8,}""",
)
private val QuotedSecretRegex = Regex(
    """(?i)("?(?:$SECRET_KEYS)"?\s*[:=]\s*")[^"]*(")""",
)
private val SingleQuotedSecretRegex = Regex(
    """(?i)('?(?:$SECRET_KEYS)'?\s*[:=]\s*')[^']*(')""",
)
private val BareSecretRegex = Regex(
    // The value stops at quotes and &, so an already-masked
    // password="***" or token=***&flag=*** is not re-eaten whole.
    """(?i)\b($SECRET_KEYS_BARE)(\s*[:=]\s*)[^\s,;\]\)}"'&<>]+""",
)

/**
 * #112: mask secrets in an exported copy of a log. Key names stay
 * readable (password=***), only values are replaced: known secret
 * keys in key=value / key: value / JSON forms, Authorization and
 * Bearer credentials, URL userinfo, and every query parameter of
 * any URL (a subscription link carries its token there, under a
 * parameter name redaction cannot guess). Plain mentions without
 * a value ("password changed") and unrelated lines pass through
 * untouched. This runs on the exported text only; the log file
 * on disk is never rewritten.
 */
private fun redactLogForExport(content: String): String {
    var out = UrlRegex.replace(content) { match ->
        // Trailing sentence punctuation is not part of the URL.
        val raw = match.value
        val url = raw.trimEnd(')', '.', ',', ';')
        val suffix = raw.substring(url.length)
        redactUrl(url) + suffix
    }
    out = AuthorizationRegex.replace(out) { match ->
        val scheme = match.groupValues[2]
        if (scheme.isEmpty()) {
            match.groupValues[1] + "***"
        } else {
            match.groupValues[1] + scheme + " ***"
        }
    }
    out = BearerRegex.replace(out, "Bearer ***")
    out = QuotedSecretRegex.replace(out) { match ->
        match.groupValues[1] + "***" + match.groupValues[2]
    }
    out = SingleQuotedSecretRegex.replace(out) { match ->
        match.groupValues[1] + "***" + match.groupValues[2]
    }
    out = BareSecretRegex.replace(out) { match ->
        match.groupValues[1] + match.groupValues[2] + "***"
    }
    return out
}

/** Mask the userinfo and every query value of one URL (#112). */
private fun redactUrl(url: String): String {
    var out = url
    val schemeEnd = out.indexOf("://")
    if (schemeEnd >= 0) {
        val authorityStart = schemeEnd + 3
        val authorityEnd = out.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
            .let { if (it < 0) out.length else it }
        val at = out.lastIndexOf('@', authorityEnd - 1)
        if (at >= authorityStart) {
            out = out.substring(0, authorityStart) + "***@" +
                out.substring(at + 1)
        }
    }
    val queryStart = out.indexOf('?')
    if (queryStart < 0) {
        return out
    }
    val fragmentStart = out.indexOf('#', queryStart)
    val queryEnd = if (fragmentStart < 0) out.length else fragmentStart
    val query = out.substring(queryStart + 1, queryEnd)
    if (query.isEmpty()) {
        return out
    }
    val masked = query.split('&').joinToString("&") { param ->
        val eq = param.indexOf('=')
        if (eq > 0) param.substring(0, eq) + "=***" else "***"
    }
    return out.substring(0, queryStart + 1) + masked +
        out.substring(queryEnd)
}

/**
 * The system save dialog for exporting a log (same AWT pattern as
 * the backup picker in Backup.kt). Returns null when cancelled.
 * #97: the default name carries a timestamp, so repeated exports
 * do not silently overwrite each other.
 */
private fun pickLogExportFile(source: String): File? {
    val dialog = java.awt.FileDialog(
        null as java.awt.Frame?,
        "导出日志",
        java.awt.FileDialog.SAVE,
    )
    val stamp = LocalDateTime.now()
        .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
    dialog.file = if (source == "app") {
        "tuxundl-app-$stamp.log"
    } else {
        "tuxundl-core-$stamp.log"
    }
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
