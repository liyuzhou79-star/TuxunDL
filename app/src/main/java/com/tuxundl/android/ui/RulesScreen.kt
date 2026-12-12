package com.tuxundl.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.service.util.CustomRule
import com.tuxundl.android.service.util.validationError
import com.tuxundl.android.design.R as DesignR

/**
 * State holder for the custom routing rules editor.
 *
 * Written by RulesActivity (rules come from the per-profile JSON file,
 * group names from withClash) and read by [RulesScreen]. Every mutation is
 * handed back through onRulesChanged; the activity persists it.
 */
class RulesUiState {
    var hasProfile by mutableStateOf(false)
    var profileName by mutableStateOf<String?>(null)
    var rules by mutableStateOf<List<CustomRule>>(emptyList())
    var groupNames by mutableStateOf<List<String>>(emptyList())

    /** Reason the rules are not in effect, from the inject status
     * sidecar (1.7.11 #13); null means nothing to flag. */
    var notEffectiveReason by mutableStateOf<String?>(null)

    /** Reason the built-in CN direct rules are not in effect
     * (#43), from their status sidecar; null means in effect. */
    var cnDirectNotEffectiveReason by mutableStateOf<String?>(null)

    val snackbarHostState = SnackbarHostState()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RulesScreen(
    state: RulesUiState,
    onRulesChanged: (List<CustomRule>) -> Unit,
    onBack: () -> Unit,
) {
    // #93: rememberSaveable so an open add/edit dialog (and which
    // rule it edits) survives rotation instead of vanishing.
    var adding by rememberSaveable { mutableStateOf(false) }
    var editingIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    // Bumped on every dialog open and passed as the dialog fields'
    // saveable key: rotation restores the same session's draft,
    // while a fresh open never resurrects the previous rule's text.
    var dialogSession by rememberSaveable { mutableStateOf(0) }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            SubTopBar(
                title = stringResource(R.string.custom_rules),
                onBack = onBack,
                actions = {
                    if (state.hasProfile) {
                        IconButton(
                            onClick = {
                                dialogSession++
                                adding = true
                            },
                        ) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_add),
                                contentDescription = stringResource(R.string.rule_add),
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
                .padding(padding)
                .tuxunPageEnter(),
        ) {
            // 1.7.11 #13: the red "未生效" banner, above the list (and
            // above the empty hint, so a broken rules file still flags).
            state.notEffectiveReason?.let { reason ->
                Text(
                    text = stringResource(R.string.custom_rules_not_effective, reason),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 12.dp),
                )
            }
            // #43: the CN direct skip (flow-style rules:) used to
            // be log-only; it gets the same visible banner.
            state.cnDirectNotEffectiveReason?.let { reason ->
                Text(
                    text = stringResource(
                        R.string.cn_direct_not_effective,
                        reason,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 12.dp),
                )
            }
            when {
                !state.hasProfile -> {
                    CenteredHint(
                        text = stringResource(R.string.rules_no_profile),
                        modifier = Modifier.weight(1f),
                    )
                }
                state.rules.isEmpty() -> {
                    CenteredHint(
                        text = stringResource(R.string.rules_empty),
                        modifier = Modifier.weight(1f),
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        itemsIndexed(
                            state.rules,
                            key = { index, rule -> "$index:${rule.type}:${rule.payload}:${rule.target}" },
                        ) { index, rule ->
                            RuleRow(
                                rule = rule,
                                isFirst = index == 0,
                                isLast = index == state.rules.lastIndex,
                                onToggleEnabled = { enabled ->
                                    onRulesChanged(
                                        state.rules.toMutableList().apply {
                                            set(index, rule.copy(enabled = enabled))
                                        },
                                    )
                                },
                                onMoveUp = {
                                    onRulesChanged(state.rules.swapped(index, index - 1))
                                },
                                onMoveDown = {
                                    onRulesChanged(state.rules.swapped(index, index + 1))
                                },
                                onDelete = {
                                    onRulesChanged(
                                        state.rules.toMutableList().apply { removeAt(index) },
                                    )
                                },
                                onClick = {
                                    dialogSession++
                                    editingIndex = index
                                },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        RuleEditDialog(
            initial = null,
            session = dialogSession,
            groupNames = state.groupNames,
            onDismiss = { adding = false },
            onConfirm = { rule ->
                adding = false
                onRulesChanged(state.rules + rule)
            },
        )
    }

    val editing = editingIndex
    if (editing != null && editing in state.rules.indices) {
        RuleEditDialog(
            initial = state.rules[editing],
            session = dialogSession,
            groupNames = state.groupNames,
            onDismiss = { editingIndex = null },
            onConfirm = { rule ->
                editingIndex = null
                onRulesChanged(
                    state.rules.toMutableList().apply { set(editing, rule) },
                )
            },
        )
    }
}

@Composable
private fun CenteredHint(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RuleRow(
    rule: CustomRule,
    isFirst: Boolean,
    isLast: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TuxunCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (rule.type == "MATCH") {
                        "MATCH"
                    } else {
                        "${rule.type} · ${rule.payload}"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append("→ ")
                        append(rule.target)
                        if (rule.noResolve && rule.type in CustomRule.NO_RESOLVE_TYPES) {
                            append(" · no-resolve")
                        }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            TuxunSwitch(
                checked = rule.enabled,
                onCheckedChange = onToggleEnabled,
            )

            Column {
                IconButton(onClick = onMoveUp, enabled = !isFirst) {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_arrow_upward),
                        contentDescription = stringResource(R.string.move_up),
                    )
                }
                IconButton(onClick = onMoveDown, enabled = !isLast) {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_arrow_downward),
                        contentDescription = stringResource(R.string.move_down),
                    )
                }
            }

            IconButton(onClick = onDelete) {
                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_delete),
                    contentDescription = stringResource(DesignR.string.delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun RuleEditDialog(
    initial: CustomRule?,
    session: Int,
    groupNames: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (CustomRule) -> Unit,
) {
    // #93: fields are rememberSaveable keyed by the dialog session
    // (see RulesScreen), so rotation keeps the draft but opening a
    // different rule starts from that rule's own values.
    var type by rememberSaveable(session) {
        mutableStateOf(initial?.type ?: CustomRule.TYPES.first())
    }
    var payload by rememberSaveable(session) {
        mutableStateOf(initial?.payload ?: "")
    }
    var target by rememberSaveable(session) {
        mutableStateOf(initial?.target ?: "DIRECT")
    }
    var noResolve by rememberSaveable(session) {
        mutableStateOf(initial?.noResolve ?: false)
    }
    var targetMenuExpanded by remember { mutableStateOf(false) }

    val isMatch = type == "MATCH"
    val showNoResolve = type in CustomRule.NO_RESOLVE_TYPES
    // #45: the same validation injection applies (type, commas,
    // CR/LF, CIDR/port shape) gates the confirm button, with the
    // reason shown under the fields instead of a dead button.
    val validationError = CustomRule(
        type = type,
        payload = if (isMatch) "" else payload.trim(),
        target = target.trim(),
    ).validationError()
    val valid = validationError == null

    val targetPresets = buildList {
        add("DIRECT")
        add("REJECT")
        groupNames.forEach { if (it !in this) add(it) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (initial == null) R.string.rule_add else R.string.rule_edit,
                ),
            )
        },
        text = {
            Column {
                SelectRow(
                    title = stringResource(R.string.rule_type),
                    options = CustomRule.TYPES,
                    selectedIndex = CustomRule.TYPES.indexOf(type).coerceAtLeast(0),
                    onSelect = { index -> type = CustomRule.TYPES[index] },
                )

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = payload,
                    onValueChange = { payload = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = stringResource(R.string.rule_payload)) },
                    enabled = !isMatch,
                    singleLine = true,
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = target,
                        onValueChange = { target = it },
                        modifier = Modifier.weight(1f),
                        label = { Text(text = stringResource(R.string.rule_target)) },
                        singleLine = true,
                    )
                    Box {
                        IconButton(onClick = { targetMenuExpanded = true }) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_arrow_downward),
                                contentDescription = stringResource(R.string.rule_target),
                            )
                        }
                        DropdownMenu(
                            expanded = targetMenuExpanded,
                            onDismissRequest = { targetMenuExpanded = false },
                        ) {
                            targetPresets.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text(text = preset) },
                                    onClick = {
                                        target = preset
                                        targetMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.rule_custom_target_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (validationError != null &&
                    (payload.isNotBlank() || target.isNotBlank())
                ) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.rule_invalid_input,
                            validationError,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (showNoResolve) {
                    Spacer(modifier = Modifier.height(8.dp))
                    SwitchRow(
                        title = stringResource(R.string.rule_no_resolve),
                        checked = noResolve,
                        onCheckedChange = { noResolve = it },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        CustomRule(
                            type = type,
                            payload = if (isMatch) "" else payload.trim(),
                            target = target.trim(),
                            noResolve = if (showNoResolve) noResolve else false,
                            enabled = initial?.enabled ?: true,
                        ),
                    )
                },
                enabled = valid,
            ) {
                Text(text = stringResource(DesignR.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

private fun <T> List<T>.swapped(a: Int, b: Int): List<T> {
    if (a !in indices || b !in indices) return this

    return toMutableList().apply {
        val tmp = this[a]
        this[a] = this[b]
        this[b] = tmp
    }
}
