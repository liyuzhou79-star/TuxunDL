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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

// Each page file keeps its own private palette copy (the package has
// several, so a new file must declare its own to stay unambiguous).
private val Indigo get() = ThemeState.accent
private val PanelDark = Color(0xFF1E1E2A)
private val TextDim = Color(0xFF9A9AB0)

private fun fmtBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    // #108: Locale.ROOT pins the decimal point; a comma-decimal
    // locale would otherwise render "1,5 MB" here.
    bytes < 1024 * 1024 ->
        String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 ->
        String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
    else ->
        String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
}

@Composable
private fun SortChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (active) Color.White else TextDim,
        fontSize = 13.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Indigo else PanelDark)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/**
 * The connections page: every connection the core is holding open,
 * refreshed every three seconds, with per-connection and close-all
 * actions. This is the page the 1.1.0 update adds.
 */
@Composable
fun ConnectionsPage(
    searchFocusRequester: FocusRequester = FocusRequester(),
) {
    var connections by remember {
        mutableStateOf<List<MihomoApi.ConnectionInfo>>(emptyList())
    }
    var loaded by remember { mutableStateOf(false) }
    // #58: consecutive failed reads; while > 0 the list on screen
    // is the last successful result, not a live "0 connections".
    var readFailures by remember { mutableStateOf(0) }
    // #59: outcome of the last close action, shown in-page; a
    // failed close must say so instead of hiding behind refresh().
    var actionNote by remember { mutableStateOf<String?>(null) }
    var actionFailed by remember { mutableStateOf(false) }
    // #60: two-step confirm for close-all, same as the logs page
    // clear button (armed state disarms itself after 3 seconds).
    var confirmCloseAll by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // List order: "default" keeps the core's newest-first order;
    // the others sort the filtered list by traffic volume — total
    // (down + up combined), download only, or upload only.
    var sortMode by remember { mutableStateOf("default") }
    val scope = rememberCoroutineScope()
    val api = CoreBridge.api

    // #96: filter/sort/totals are remembered on their inputs so
    // an unrelated recomposition does not re-scan and re-sort
    // the whole connection list; a fresh poll (new list), a new
    // query or a new sort mode still recomputes immediately.
    val filtered = remember(connections, query) {
        if (query.isBlank()) {
            connections
        } else {
            connections.filter { conn ->
                conn.target.contains(query, ignoreCase = true) ||
                    conn.process.contains(query, ignoreCase = true) ||
                    conn.rule.contains(query, ignoreCase = true) ||
                    conn.node.contains(query, ignoreCase = true)
            }
        }
    }
    val shown = remember(connections, query, sortMode) {
        when (sortMode) {
            "total" -> filtered.sortedByDescending { it.download + it.upload }
            "download" -> filtered.sortedByDescending { it.download }
            "upload" -> filtered.sortedByDescending { it.upload }
            else -> filtered
        }
    }
    val totalDownload = remember(connections) {
        connections.sumOf { it.download }
    }
    val totalUpload = remember(connections) {
        connections.sumOf { it.upload }
    }

    suspend fun refresh() {
        if (api != null && CoreBridge.running) {
            // #58: null means the read failed (api.lastError has
            // the cause); keep the previous list on screen and
            // count the failure instead of clearing to "0".
            val result = api.connections()
            if (result != null) {
                connections = result
                readFailures = 0
            } else {
                readFailures++
            }
        } else {
            connections = emptyList()
            readFailures = 0
            confirmCloseAll = false
        }
        loaded = true
    }

    // #60: the armed "confirm close all" state disarms itself
    // after 3 seconds, exactly like LogsPage's confirmClear.
    LaunchedEffect(confirmCloseAll) {
        if (confirmCloseAll) {
            delay(3000)
            confirmCloseAll = false
        }
    }

    // #60: if the list empties while armed (auto-refresh, single
    // closes), the button disappears; do not stay armed for a
    // list that comes back inside the 3-second window.
    LaunchedEffect(connections.isEmpty()) {
        if (connections.isEmpty()) confirmCloseAll = false
    }

    LaunchedEffect(CoreBridge.running) {
        refresh()
        while (true) {
            delay(3000)
            refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "连接",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (connections.isNotEmpty()) {
                // #60: first tap only arms the confirm state
                // (LogsPage LogTab active styling: Indigo/white);
                // a second tap within 3 seconds actually closes.
                Text(
                    text = if (confirmCloseAll) {
                        "确认全部断开？"
                    } else {
                        "全部断开"
                    },
                    color = if (confirmCloseAll) Color.White else TextDim,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (confirmCloseAll) Indigo else PanelDark,
                        )
                        .clickable {
                            if (confirmCloseAll) {
                                confirmCloseAll = false
                                scope.launch {
                                    // #59: report the DELETE result
                                    // itself; refresh() only pulls
                                    // the real state afterwards.
                                    val ok =
                                        api?.closeAllConnections() == true
                                    actionFailed = !ok
                                    actionNote = if (ok) {
                                        "已断开全部连接"
                                    } else {
                                        "断开失败，请重试"
                                    }
                                    refresh()
                                }
                            } else {
                                confirmCloseAll = true
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                !CoreBridge.running -> "尚未连接"
                loaded && connections.isNotEmpty() -> {
                    val totals = "共 ${connections.size} 条连接 · 累计 " +
                        "↓ ${fmtBytes(totalDownload)} " +
                        "↑ ${fmtBytes(totalUpload)}"
                    if (query.isNotBlank()) {
                        "$totals · 筛出 ${shown.size} 条"
                    } else {
                        totals
                    }
                }
                loaded && readFailures > 0 -> "暂时读不到连接，每 3 秒自动重试"
                loaded -> "当前 0 条连接，每 3 秒自动刷新"
                else -> "正在读取…"
            },
            color = TextDim,
            fontSize = 13.sp,
        )
        // #58: failure banner over the retained list; repeated
        // failures point at the core itself.
        if (readFailures > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (readFailures >= 3) {
                    "读取失败，显示的是上次结果 · 已连续失败 " +
                        "$readFailures 次，请检查核心是否还在运行"
                } else {
                    "读取失败，显示的是上次结果"
                },
                color = Color(0xFFFF6B6B),
                fontSize = 13.sp,
            )
        }
        // #59: last close action's own outcome.
        if (actionNote != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = actionNote!!,
                color = if (actionFailed) {
                    Color(0xFFFF6B6B)
                } else {
                    Color(0xFF4ADE80)
                },
                fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索连接（目标、进程、规则或节点）", color = TextDim, fontSize = 14.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
        )
        Spacer(Modifier.height(12.dp))

        if (loaded && connections.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SortChip("默认排序", sortMode == "default") { sortMode = "default" }
                SortChip("按总流量", sortMode == "total") { sortMode = "total" }
                SortChip("按下载量", sortMode == "download") { sortMode = "download" }
                SortChip("按上传量", sortMode == "upload") { sortMode = "upload" }
            }
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(12.dp))

        if (loaded && connections.isEmpty()) {
            Text(
                text = when {
                    // #58: no retained list and the read is
                    // failing; same wording as Nodes/Rules #51.
                    readFailures > 0 -> "核心无响应，请检查连接"
                    CoreBridge.running ->
                        "现在没有打开的连接，浏览网页或打开 App 后这里会多起来。"
                    else -> "先在首页点大圆按钮连上，这里才会显示连接。"
                },
                color = if (readFailures > 0) {
                    Color(0xFFFF6B6B)
                } else {
                    TextDim
                },
                fontSize = 14.sp,
            )
        }
        if (loaded && connections.isNotEmpty() && shown.isEmpty()) {
            Text(
                text = "没有包含「$query」的连接，换个关键词试试",
                color = TextDim,
                fontSize = 14.sp,
            )
        }

        LazyColumn {
            items(shown, key = { it.id }) { conn ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(PanelDark)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = conn.target.ifBlank { "（未知目标）" },
                            color = Color.White,
                            fontSize = 14.sp,
                        )
                        Text(
                            text = listOf(
                                conn.network.uppercase(),
                                conn.node,
                                conn.rule,
                                conn.process,
                            ).filter { it.isNotBlank() }.joinToString(" · "),
                            color = TextDim,
                            fontSize = 12.sp,
                        )
                    }
                    Text(
                        text = "↓ ${fmtBytes(conn.download)}  ↑ ${fmtBytes(conn.upload)}",
                        color = TextDim,
                        fontSize = 12.sp,
                    )
                    Text(
                        text = "断开",
                        color = Color(0xFFFF8080),
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clickable {
                                scope.launch {
                                    // #59: consume the result; a
                                    // failed close says so even
                                    // though refresh() still runs.
                                    val ok =
                                        api?.closeConnection(conn.id) ==
                                            true
                                    actionFailed = !ok
                                    actionNote = if (ok) {
                                        "已断开"
                                    } else {
                                        "断开失败，请重试"
                                    }
                                    refresh()
                                }
                            }
                            .padding(start = 14.dp, top = 4.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}
