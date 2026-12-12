package com.tuxundl.windows

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Indigo = Color(0xFF5B5BD6)
private val PanelDark = Color(0xFF1E1E2A)
private val TextDim = Color(0xFF9A9AB0)
private val WarnAmber = Color(0xFFFFB84D)
private val WarnRed = Color(0xFFFF6B6B)

private fun fmtBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    else -> "%.2f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
}

/** Sort orders offered above the subscription list. */
private enum class SubscriptionSortMode(val label: String) {
    PINNED_FIRST("置顶优先"),
    NAME("名称"),
    EXPIRY("到期时间"),
}

/**
 * Display order for the subscription list. Pinned subscriptions
 * stay ahead of the rest in EVERY mode: pinning is an explicit
 * "keep this on top", so switching the sort must not bury a
 * pinned card. The chosen mode only orders each of the two
 * groups (pinned / unpinned) internally. Display-only — the
 * stored list itself is never reordered.
 *
 * NAME sorts case-insensitively and ties keep list order (the
 * sort is stable). EXPIRY puts the soonest expiry first;
 * subscriptions with no plausible expiry (expireAt unset, or
 * outside the range the card is willing to format) go last in
 * their group.
 */
private fun sortSubscriptions(
    subscriptions: List<Subscription>,
    pinned: Set<String>,
    mode: SubscriptionSortMode,
): List<Subscription> = when (mode) {
    SubscriptionSortMode.PINNED_FIRST ->
        subscriptions.sortedBy { if (it.id in pinned) 0 else 1 }
    SubscriptionSortMode.NAME ->
        subscriptions.sortedWith(
            compareBy<Subscription> { if (it.id in pinned) 0 else 1 }
                .thenBy { it.name.lowercase(Locale.getDefault()) },
        )
    SubscriptionSortMode.EXPIRY ->
        subscriptions.sortedWith(
            compareBy<Subscription> { if (it.id in pinned) 0 else 1 }
                .thenBy {
                    if (it.expireAt in 1L..4102444800L) {
                        it.expireAt
                    } else {
                        Long.MAX_VALUE
                    }
                },
        )
}

/**
 * Copy text to the system clipboard via AWT. Returns false
 * instead of throwing when the clipboard is unavailable
 * (headless session, another app holding it, ...), so the
 * caller can say so plainly. Deliberately duplicated in the
 * nodes / rules pages rather than shared across files: the
 * pages stay file-isolated.
 */
private fun copyToClipboard(text: String): Boolean = try {
    Toolkit.getDefaultToolkit().systemClipboard
        .setContents(StringSelection(text), null)
    true
} catch (e: Exception) {
    false
}

/**
 * One-line reason for a failed subscription update, in plain words:
 * an HTTP status from the server, a network problem, or content
 * that is not a subscription config at all. Shown on the card of
 * the subscription that failed, not just in the page status line.
 *
 * Only fixed classifications are ever shown. The raw exception
 * message is never echoed: parsing and network errors can embed
 * the full subscription URL, token included, and a screenshot of
 * this page must not leak it.
 */
private fun updateFailureReason(error: Throwable): String {
    val message = error.message?.trim().orEmpty()
    // Only a bare "HTTP <code>" (exactly what fetch produces) is
    // shown; anything longer could be a raw error carrying a URL.
    val httpCode = Regex("""HTTP (\d{3})""")
        .matchEntire(message)?.groupValues?.get(1)
    return when {
        httpCode != null -> "服务器返回 HTTP $httpCode"
        message.contains("不像订阅配置") -> "返回的内容不像订阅配置，链接可能已失效"
        message.contains("10 MB") -> "订阅文件超过 10 MB 上限"
        message.contains("链接格式不正确") ||
            message.contains("只支持 http/https") ||
            message.contains("缺少主机名") ->
            "订阅链接格式不正确，请检查链接"
        message.contains("保存订阅配置失败") -> "保存订阅配置失败，请重试"
        error is java.net.http.HttpTimeoutException ||
            message.contains("网络超时") ||
            message.contains("timed out", ignoreCase = true) ->
            "网络超时，请检查网络后重试"
        error is java.io.IOException ||
            message.contains("网络连接失败") ->
            "网络连接失败，请检查网络后重试"
        else -> "更新失败，请重试"
    }
}

/**
 * Fixed wording for a failed "set as current": the one actionable
 * cause (config not fetched yet) is named, everything else stays
 * generic instead of echoing the raw exception message.
 */
private fun activateFailureReason(error: Throwable): String =
    if (error.message?.contains("请先更新") == true) {
        "请先更新该订阅"
    } else {
        "设为当前失败，请重试"
    }

/**
 * The subscriptions page: add a subscription by URL, fetch its config,
 * and choose which one the home page connects with. Mirrors the
 * Android edition's profile flow at skeleton depth.
 */
@Composable
fun SubscriptionsPage() {
    val initialLoad = remember { SubscriptionStore.loadResult() }
    val subscriptions = remember {
        mutableStateListOf<Subscription>().apply {
            addAll(initialLoad.getOrDefault(emptyList()))
        }
    }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    // A damaged subscriptions.json fails the load instead of
    // silently emptying the list; tell the user here (the old file
    // is kept as subscriptions.json.corrupt). The failure may also
    // have happened earlier, at startup auto-update, before this
    // page ever opened — consumeLoadError() surfaces that one.
    var status by remember {
        mutableStateOf<String?>(
            (initialLoad.exceptionOrNull() ?: SubscriptionStore.consumeLoadError())
                ?.let {
                    // Fixed wording only: a JSON parse error can
                    // quote the file content, subscription URLs
                    // and tokens included.
                    "订阅列表读取失败，旧文件已备份保留"
                },
        )
    }
    // Per-card busy state: a single card's update locks only that
    // card (its update / activate / delete buttons), never the
    // whole page. "Update all" puts every id in here. The add
    // form has its own flag, and pinning is never locked.
    var busyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var addingBusy by remember { mutableStateOf(false) }
    var updateAllProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    // Why the last update of a subscription failed, by subscription
    // id; shown on its card until an update succeeds again.
    var updateErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // Pinned subscription ids (persisted in settings); pinned ones
    // render ahead of the rest, each group keeping its list order.
    var pinned by remember {
        mutableStateOf(SettingsStore.pinnedSubscriptions())
    }
    // List sort order; page-local only, deliberately not
    // persisted — reopening the page starts at pinned-first.
    var sortMode by remember {
        mutableStateOf(SubscriptionSortMode.PINNED_FIRST)
    }
    // Subscription waiting on the delete confirmation, with
    // whether it is the current one (deleting that also clears
    // the active profile, which the dialog must say out loud).
    var pendingDelete by remember {
        mutableStateOf<Pair<Subscription, Boolean>?>(null)
    }
    val scope = rememberCoroutineScope()

    fun persist() = SubscriptionStore.save(subscriptions.toList())

    // Opening the page also refreshes any config older than a day, in
    // the background; the list re-reads itself when that lands.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val updated = runCatching { SubscriptionStore.autoUpdateStale() }
            .getOrDefault(0)
        if (updated > 0) {
            subscriptions.clear()
            subscriptions.addAll(SubscriptionStore.load())
            status = "已自动更新 $updated 个订阅"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "订阅",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )

            Spacer(Modifier.weight(1f))

            Button(
                enabled = busyIds.isEmpty() &&
                    updateAllProgress == null &&
                    subscriptions.isNotEmpty(),
                onClick = {
                    val targets = subscriptions.toList()
                    busyIds = targets.map { it.id }.toSet()
                    scope.launch {
                        var failures = 0
                        val failedNames = mutableListOf<String>()
                        targets.forEachIndexed { index, sub ->
                            updateAllProgress = index to targets.size
                            status = "正在更新 ${sub.name}" +
                                "（${index + 1}/${targets.size}）…"
                            // Refresh the live profile too when this
                            // subscription is the active one, same as
                            // the automatic updater does.
                            val wasActive = runCatching {
                                val active = CoreBridge.profileFile()
                                active.exists() && active.readText() ==
                                    SubscriptionStore.profileFile(sub).readText()
                            }.getOrDefault(false)
                            SubscriptionStore.fetch(sub)
                                .onSuccess { fetched ->
                                    val i = subscriptions.indexOfFirst {
                                        it.id == sub.id
                                    }
                                    if (i >= 0) subscriptions[i] = fetched
                                    updateErrors = updateErrors - sub.id
                                    if (wasActive) {
                                        SubscriptionStore.activate(fetched)
                                    }
                                }
                                .onFailure {
                                    failures++
                                    failedNames.add(sub.name)
                                    updateErrors = updateErrors +
                                        (sub.id to updateFailureReason(it))
                                }
                            updateAllProgress = (index + 1) to targets.size
                        }
                        persist()
                        status = if (failures == 0) {
                            "全部更新完成（共 ${targets.size} 个）"
                        } else {
                            "更新完成：成功 ${targets.size - failures} 个，" +
                                "失败 $failures 个" +
                                "（${failedNames.joinToString("、")}）"
                        }
                        updateAllProgress = null
                        busyIds = emptySet()
                    }
                },
            ) {
                Text(
                    text = updateAllProgress?.let { (done, total) ->
                        "更新中 $done/$total"
                    } ?: "更新全部",
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("名称") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("订阅链接") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // Plain-http / private-network links get a warning line,
        // but adding is not blocked: a self-hosted subscription
        // on the LAN is a legitimate setup.
        subscriptionUrlWarning(url)?.let { warning ->
            Spacer(Modifier.height(6.dp))
            Text(text = warning, color = WarnAmber, fontSize = 13.sp)
        }

        Spacer(Modifier.height(12.dp))

        Button(
            enabled = !addingBusy && url.isNotBlank(),
            onClick = {
                val trimmedName = name.trim()
                val trimmedUrl = url.trim()
                val normalized = normalizedSubscriptionUrl(trimmedUrl)
                if (normalized == null) {
                    status = "订阅链接格式不正确：需要以 http:// 或 " +
                        "https:// 开头并带主机名的链接"
                    return@Button
                }
                val duplicate = subscriptions.firstOrNull {
                    normalizedSubscriptionUrl(it.url) == normalized
                }
                if (duplicate != null) {
                    status = "该订阅链接已存在（${duplicate.name}），" +
                        "已拒绝重复添加"
                    return@Button
                }
                val sub = SubscriptionStore.newSubscription(
                    name = trimmedName.ifBlank { "未命名订阅" },
                    url = trimmedUrl,
                )
                addingBusy = true
                status = "正在拉取…"
                scope.launch {
                    SubscriptionStore.fetch(sub)
                        .onSuccess { fetched ->
                            subscriptions.add(fetched)
                            persist()
                            name = ""
                            url = ""
                            SubscriptionStore.activate(fetched)
                                .onSuccess {
                                    status = "已添加并设为当前订阅"
                                }
                                .onFailure {
                                    status = "已添加，但" +
                                        activateFailureReason(it)
                                }
                        }
                        .onFailure {
                            status = "拉取失败：${updateFailureReason(it)}"
                        }
                    addingBusy = false
                }
            },
        ) {
            Text("添加并拉取")
        }

        status?.let {
            Spacer(Modifier.height(10.dp))
            Text(text = it, color = TextDim, fontSize = 14.sp)
        }

        Spacer(Modifier.height(20.dp))

        // Display order per the chosen sort mode; pinned cards
        // stay first in every mode (see sortSubscriptions).
        val ordered = sortSubscriptions(subscriptions, pinned, sortMode)

        // One-line summary above the list: how many subscriptions
        // there are, and how many need attention soon — counted
        // with the same rule as the per-card warning (expired, or
        // three days or less left), so the two never disagree.
        if (subscriptions.isNotEmpty()) {
            val expiring = subscriptions.count {
                expiryWarning(it.expireAt) != null
            }
            Text(
                text = if (expiring > 0) {
                    "共 ${subscriptions.size} 个订阅，其中 $expiring 个" +
                        "已过期或 3 天内到期"
                } else {
                    "共 ${subscriptions.size} 个订阅"
                },
                color = if (expiring > 0) WarnAmber else TextDim,
                fontSize = 13.sp,
            )

            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "排序",
                    color = TextDim,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.width(4.dp))
                SubscriptionSortMode.entries.forEach { mode ->
                    TextButton(onClick = { sortMode = mode }) {
                        Text(
                            text = mode.label,
                            color = if (mode == sortMode) {
                                Indigo
                            } else {
                                TextDim
                            },
                            fontSize = 13.sp,
                            fontWeight = if (mode == sortMode) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(ordered, key = { it.id }) { sub ->
                SubscriptionCard(
                    sub = sub,
                    busy = sub.id in busyIds,
                    pinned = sub.id in pinned,
                    updateError = updateErrors[sub.id],
                    onTogglePin = {
                        pinned = if (sub.id in pinned) {
                            pinned - sub.id
                        } else {
                            pinned + sub.id
                        }
                        SettingsStore.setPinnedSubscriptions(pinned)
                        status = if (sub.id in pinned) {
                            "已置顶 ${sub.name}"
                        } else {
                            "已取消置顶 ${sub.name}"
                        }
                    },
                    onUpdate = {
                        busyIds = busyIds + sub.id
                        updateErrors = updateErrors - sub.id
                        status = "正在更新 ${sub.name}…"
                        scope.launch {
                            SubscriptionStore.fetch(sub)
                                .onSuccess { fetched ->
                                    val index = subscriptions.indexOfFirst { it.id == sub.id }
                                    if (index >= 0) subscriptions[index] = fetched
                                    persist()
                                    status = "已更新 ${sub.name}"
                                }
                                .onFailure {
                                    val reason = updateFailureReason(it)
                                    updateErrors = updateErrors +
                                        (sub.id to reason)
                                    status = "更新失败：$reason"
                                }
                            busyIds = busyIds - sub.id
                        }
                    },
                    onActivate = {
                        SubscriptionStore.activate(sub)
                            .onSuccess {
                                status = "已把 ${sub.name} 设为当前订阅，" +
                                    "重新连接后生效"
                            }
                            .onFailure {
                                status = activateFailureReason(it)
                            }
                    },
                    onCopyLink = {
                        status = if (copyToClipboard(sub.url)) {
                            "已复制 ${sub.name} 的订阅链接" +
                                "（链接含凭证，请勿外发）"
                        } else {
                            "复制链接失败，请重试"
                        }
                    },
                    onDelete = {
                        pendingDelete =
                            sub to SubscriptionStore.isActive(sub)
                    },
                )
            }
        }
    }

    pendingDelete?.let { (sub, wasActive) ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除订阅") },
            text = {
                Text(
                    text = if (wasActive) {
                        "确定删除「${sub.name}」吗？它现在是当前订阅，" +
                            "删除后当前连接将失效，需要重新选择" +
                            "订阅后再连接。"
                    } else {
                        "确定删除「${sub.name}」吗？"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        val remaining = SubscriptionStore.delete(
                            sub,
                            subscriptions.toList(),
                        )
                        subscriptions.clear()
                        subscriptions.addAll(remaining)
                        updateErrors = updateErrors - sub.id
                        if (sub.id in pinned) {
                            pinned = pinned - sub.id
                            SettingsStore.setPinnedSubscriptions(pinned)
                        }
                        persist()
                        status = if (wasActive) {
                            "已删除 ${sub.name}，当前连接已失效，" +
                                "请重新选择订阅后再连接"
                        } else {
                            "已删除 ${sub.name}"
                        }
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun SubscriptionCard(
    sub: Subscription,
    busy: Boolean,
    pinned: Boolean,
    updateError: String?,
    onTogglePin: () -> Unit,
    onUpdate: () -> Unit,
    onActivate: () -> Unit,
    onCopyLink: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = PanelDark),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = sub.name,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (pinned) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "已置顶",
                        color = Indigo,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            Text(
                text = if (sub.updatedAt > 0) {
                    "上次更新：" + SimpleDateFormat(
                        "yyyy-MM-dd HH:mm",
                        Locale.getDefault(),
                    ).format(Date(sub.updatedAt))
                } else {
                    "尚未拉取"
                },
                color = TextDim,
                fontSize = 13.sp,
            )

            if (sub.trafficTotal > 0) {
                Spacer(Modifier.height(2.dp))

                Text(
                    text = buildString {
                        append("已用 ${fmtBytes(sub.trafficUsed)} / 共 ${fmtBytes(sub.trafficTotal)}")
                        // Only a plausible expiry (up to
                        // 2100-01-01) is formatted; anything
                        // larger would overflow expireAt * 1000
                        // into a bogus date.
                        if (sub.expireAt in 1L..4102444800L) {
                            append(" · 到期 ")
                            append(
                                SimpleDateFormat(
                                    "yyyy-MM-dd",
                                    Locale.getDefault(),
                                ).format(Date(sub.expireAt * 1000)),
                            )
                        }
                    },
                    color = TextDim,
                    fontSize = 13.sp,
                )
            }

            val warning = expiryWarning(sub.expireAt)
            if (warning != null) {
                Spacer(Modifier.height(2.dp))

                Text(
                    text = warning.text,
                    color = if (warning.expired) WarnRed else WarnAmber,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (updateError != null) {
                Spacer(Modifier.height(2.dp))

                Text(
                    text = "更新失败：$updateError",
                    color = WarnRed,
                    fontSize = 13.sp,
                )
            }

            Spacer(Modifier.height(8.dp))

            Row {
                // Pinning is a pure local reorder: never locked,
                // not even while this card is updating.
                TextButton(onClick = onTogglePin) {
                    Text(if (pinned) "取消置顶" else "置顶")
                }
                TextButton(enabled = !busy, onClick = onUpdate) {
                    Text("更新")
                }
                TextButton(enabled = !busy, onClick = onActivate) {
                    Text("设为当前")
                }
                // Copying the link is read-only: never locked,
                // not even while this card is updating.
                TextButton(onClick = onCopyLink) {
                    Text("复制链接")
                }
                TextButton(enabled = !busy, onClick = onDelete) {
                    Text("删除")
                }
            }
        }
    }
}
