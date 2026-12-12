package com.tuxundl.android.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.core.model.LogMessage
import com.tuxundl.android.design.LogcatDesign
import com.tuxundl.android.design.util.format
import com.tuxundl.android.util.copySensitive
import kotlinx.coroutines.launch
import com.tuxundl.android.design.R as DesignR

/** State holder for the Compose logcat screen. */
class LogcatUiState {
    var messages by mutableStateOf<List<LogMessage>>(emptyList())

    /** Search keyword typed by the user; blank shows everything. */
    var searchQuery by mutableStateOf("")

    /** Level filter: "all" / "error" / "warning" / "info"; persisted in UiStore. */
    var levelFilter by mutableStateOf("all")

    /** Messages after search + level filtering; computed off the main thread. */
    var filteredMessages by mutableStateOf<List<LogMessage>>(emptyList())
    var streaming by mutableStateOf(false)

    /**
     * Name of the log file being viewed (#90, for the delete
     * confirmation title); null in streaming mode. Set by
     * LogcatActivity when it opens a local log file.
     */
    var logFileName by mutableStateOf<String?>(null)

    val snackbarHostState = SnackbarHostState()
}

/** Level filter options in display order: key to label string resource. */
private val logLevelOptions = listOf(
    "all" to R.string.log_level_all,
    "error" to R.string.log_level_error,
    "warning" to R.string.log_level_warning,
    "info" to R.string.log_level_info,
)

/** Pure filter: keyword match (case-insensitive, content only) + level. */
fun filterLogMessages(
    messages: List<LogMessage>,
    query: String,
    levelFilter: String,
): List<LogMessage> {
    if (query.isBlank() && levelFilter == "all") return messages

    return messages.filter { message ->
        (query.isBlank() || message.message.contains(query, ignoreCase = true)) &&
            matchesLogLevel(message.level, levelFilter)
    }
}

private fun matchesLogLevel(level: LogMessage.Level, filter: String): Boolean {
    return when (filter) {
        "error" -> level == LogMessage.Level.Error
        "warning" -> level == LogMessage.Level.Warning
        // Debug lines are informational, so they ride along with Info.
        "info" -> level == LogMessage.Level.Info || level == LogMessage.Level.Debug
        else -> true // "all" (and anything unknown): show everything.
    }
}

@OptIn(
    ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)
@Composable
fun LogcatScreen(
    state: LogcatUiState,
    onRequest: (LogcatDesign.Request) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onLevelFilterChange: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // #90: single-log delete asks first (delete-all on the Logs
    // page already had its own confirmation and is untouched).
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val copiedText = stringResource(DesignR.string.copied)
    val sensitiveCopiedText = stringResource(R.string.privacy_clipboard_copied)

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            SubTopBar(
                title = stringResource(DesignR.string.logcat),
                onBack = onBack,
                actions = {
                    if (state.streaming) {
                        IconButton(onClick = { onRequest(LogcatDesign.Request.Share) }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_share),
                                contentDescription = stringResource(R.string.share_log),
                            )
                        }
                        IconButton(onClick = { onRequest(LogcatDesign.Request.Close) }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_close),
                                contentDescription = stringResource(DesignR.string.close),
                            )
                        }
                    } else {
                        IconButton(onClick = { showDeleteConfirm = true }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_delete),
                                contentDescription = stringResource(DesignR.string.delete),
                            )
                        }
                        IconButton(onClick = { onRequest(LogcatDesign.Request.Export) }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_save),
                                contentDescription = stringResource(DesignR.string.export),
                            )
                        }
                        IconButton(onClick = { onRequest(LogcatDesign.Request.Share) }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_share),
                                contentDescription = stringResource(R.string.share_log),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Always-visible log search (same look as the node page):
            // live filter over message content, blank shows everything.
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = {
                    state.searchQuery = it
                    onSearchQueryChange(it)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                singleLine = true,
                leadingIcon = {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_search),
                        contentDescription = null,
                    )
                },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = {
                            state.searchQuery = ""
                            onSearchQueryChange("")
                        }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_close),
                                contentDescription = stringResource(R.string.a11y_clear_search),
                            )
                        }
                    }
                },
                placeholder = {
                    Text(text = stringResource(DesignR.string.search))
                },
            )

            // Level filter chips; the choice is saved and restored on reopen.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                logLevelOptions.forEach { (key, labelRes) ->
                    FilterChip(
                        selected = state.levelFilter == key,
                        onClick = {
                            state.levelFilter = key
                            onLevelFilterChange(key)
                        },
                        label = { Text(text = stringResource(labelRes)) },
                        modifier = Modifier.tuxunPopOnSelect(
                            trigger = state.levelFilter == key,
                            peak = 1.06f,
                        ),
                    )
                }
            }

            // Stable row keys (#149), precomputed in one pass:
            // time+level+content hash, plus an occurrence suffix so
            // identical repeated lines stay distinct. Keys survive
            // appends and filtering, so scroll position holds.
            val messageKeys = remember(state.filteredMessages) {
                val seen = mutableMapOf<String, Int>()
                state.filteredMessages.map { message ->
                    val base = "${message.time.time}|${message.level}|" +
                        message.message.hashCode()
                    val occurrence = seen.getOrDefault(base, 0)
                    seen[base] = occurrence + 1
                    "$base|$occurrence"
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                reverseLayout = state.streaming,
            ) {
                if (state.filteredMessages.isEmpty() && state.messages.isNotEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.log_search_no_result),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                }

                itemsIndexed(
                    state.filteredMessages,
                    key = { index, _ -> messageKeys[index] },
                ) { _, message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .tuxunFadeInOnce()
                            .combinedClickable(
                                onClick = {},
                                onLongClick = {
                                    val scheduled = copySensitive(
                                        context,
                                        message.message,
                                        "log",
                                    )

                                    scope.launch {
                                        state.snackbarHostState.showSnackbar(
                                            message = if (scheduled) {
                                                sensitiveCopiedText
                                            } else {
                                                copiedText
                                            },
                                            duration = SnackbarDuration.Short,
                                        )
                                    }
                                },
                            )
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Row {
                            Text(
                                text = message.level.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "  " + message.time.format(context, false, true),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = message.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        // #90: M3E delete confirmation. The title carries the log
        // name when the activity provided one (long names wrap);
        // confirm is error-coloured, cancel takes default focus,
        // and the delete request is only sent after confirmation.
        val cancelFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            runCatching { cancelFocus.requestFocus() }
        }
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = {
                Text(
                    text = state.logFileName?.let { name ->
                        stringResource(R.string.delete_log_confirm_title, name)
                    } ?: stringResource(
                        R.string.delete_log_confirm_title_generic,
                    ),
                    softWrap = true,
                )
            },
            text = {
                Text(text = stringResource(R.string.delete_confirm_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onRequest(LogcatDesign.Request.Delete)
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(text = stringResource(DesignR.string.delete))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                    modifier = Modifier.focusRequester(cancelFocus),
                ) {
                    Text(text = stringResource(DesignR.string.cancel))
                }
            },
        )
    }
}
