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

/**
 * One-line reason for a failed subscription update, in plain words:
 * an HTTP status from the server, a network problem, or content
 * that is not a subscription config at all. Shown on the card of
 * the subscription that failed, not just in the page status line.
 */
private fun updateFailureReason(error: Throwable): String {
    val message = error.message?.trim().orEmpty()
    return when {
        message.startsWith("HTTP ") -> "服务器返回 $message"
        message.contains("不像订阅配置") -> "返回的内容不像订阅配置，链接可能已失效"
        message.contains("10 MB") -> "订阅文件超过 10 MB 上限"
        error is java.net.http.HttpTimeoutException ||
            message.contains("timed out", ignoreCase = true) ->
            "网络超时，请检查网络后重试"
        error is java.io.IOException -> "网络连接失败，请检查网络后重试"
        message.isNotBlank() -> message.take(60)
        else -> "未知错误，请重试"
    }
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
                    "订阅列表读取失败，旧文件已备份保留：" +
                        (it.message?.take(80) ?: "未知错误")
                },
        )
    }
    var busy by remember { mutableStateOf(false) }
    var updateAllProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    // Why the last update of a subscription failed, by subscription
    // id; shown on its card until an update succeeds again.
    var updateErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // Pinned subscription ids (persisted in settings); pinned ones
    // render ahead of the rest, each group keeping its list order.
    var pinned by remember {
        mutableStateOf(SettingsStore.pinnedSubscriptions())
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
                enabled = !busy && updateAllProgress == null &&
                    subscriptions.isNotEmpty(),
                onClick = {
                    val targets = subscriptions.toList()
                    busy = true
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
                        busy = false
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

        Spacer(Modifier.height(12.dp))

        Button(
            enabled = !busy && url.isNotBlank(),
            onClick = {
                val sub = SubscriptionStore.newSubscription(
                    name = name.ifBlank { "未命名订阅" },
                    url = url.trim(),
                )
                busy = true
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
                                    status = "已添加，但设为当前失败：" +
                                        (it.message ?: "未知错误")
                                }
                        }
                        .onFailure {
                            status = "拉取失败：${it.message}"
                        }
                    busy = false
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

        // Stable sort: pinned subscriptions first, both groups in
        // their underlying list order. Display-only — the stored
        // list itself is never reordered.
        val ordered = subscriptions.sortedBy {
            if (it.id in pinned) 0 else 1
        }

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
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(ordered, key = { it.id }) { sub ->
                SubscriptionCard(
                    sub = sub,
                    busy = busy,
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
                        busy = true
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
                            busy = false
                        }
                    },
                    onActivate = {
                        SubscriptionStore.activate(sub)
                            .onSuccess {
                                status = "已把 ${sub.name} 设为当前订阅，" +
                                    "重新连接后生效"
                            }
                            .onFailure {
                                status = "设为当前失败：" +
                                    (it.message ?: "未知错误")
                            }
                    },
                    onDelete = {
                        val remaining = SubscriptionStore.delete(sub, subscriptions.toList())
                        subscriptions.clear()
                        subscriptions.addAll(remaining)
                        if (sub.id in pinned) {
                            pinned = pinned - sub.id
                            SettingsStore.setPinnedSubscriptions(pinned)
                        }
                        persist()
                        status = "已删除 ${sub.name}"
                    },
                )
            }
        }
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
                        if (sub.expireAt > 0) {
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
                TextButton(enabled = !busy, onClick = onTogglePin) {
                    Text(if (pinned) "取消置顶" else "置顶")
                }
                TextButton(enabled = !busy, onClick = onUpdate) {
                    Text("更新")
                }
                TextButton(enabled = !busy, onClick = onActivate) {
                    Text("设为当前")
                }
                TextButton(enabled = !busy, onClick = onDelete) {
                    Text("删除")
                }
            }
        }
    }
}
