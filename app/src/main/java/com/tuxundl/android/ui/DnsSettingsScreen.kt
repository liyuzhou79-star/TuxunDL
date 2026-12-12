package com.tuxundl.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.service.util.CustomDnsSettings
import com.tuxundl.android.service.util.isValidDnsAddress
import com.tuxundl.android.util.DnsAntiLeak
import com.tuxundl.android.design.R as DesignR
import kotlinx.coroutines.launch

/** Editable state for the custom DNS screen; one server per line. */
class DnsSettingsUiState {
    var enabled by mutableStateOf(false)
    var nameserverText by mutableStateOf("")
    var fallbackText by mutableStateOf("")

    /** Reason the override is not in effect, from the inject status
     * sidecar (1.7.11 #13); null means nothing to flag. */
    var notEffectiveReason by mutableStateOf<String?>(null)

    /**
     * #93: true once a rememberSaveable draft has been restored
     * into the texts, so the activity's initial file load does not
     * overwrite the user's unsaved input after rotation.
     */
    var draftRestored: Boolean = false

    val snackbarHostState = SnackbarHostState()

    fun load(settings: CustomDnsSettings) {
        enabled = settings.enabled
        nameserverText = settings.nameservers.joinToString("\n")
        fallbackText = settings.fallback.joinToString("\n")
    }

    fun toSettings(): CustomDnsSettings = CustomDnsSettings(
        enabled = enabled,
        nameservers = nameserverText.toLines(),
        fallback = fallbackText.toLines(),
    )

    private fun String.toLines(): List<String> =
        split("\n").map { it.trim() }.filter { it.isNotEmpty() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DnsSettingsScreen(
    state: DnsSettingsUiState,
    onSave: () -> Unit,
    onBack: () -> Unit,
) {
    // 1.7.22: let DNS anti-leak react to this save first (custom DNS
    // turning off while anti-leak is on writes the preset server
    // lists into the override), then run the normal save/reload.
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nameserverLabel = stringResource(R.string.dns_nameserver)
    val fallbackLabel = stringResource(R.string.dns_fallback)

    // #93: unsaved DNS text survives rotation / process recreation.
    // The draft mirrors every edit; after recreation it is applied
    // back over the file values (see DnsSettingsUiState.draftRestored).
    var draftNameserver by rememberSaveable { mutableStateOf("") }
    var draftFallback by rememberSaveable { mutableStateOf("") }
    var hasDraft by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (hasDraft) {
            state.nameserverText = draftNameserver
            state.fallbackText = draftFallback
            state.draftRestored = true
        }
    }

    // #79: per-field validation errors, shown as M3E supporting
    // text under the field they belong to.
    var nameserverError by rememberSaveable { mutableStateOf("") }
    var fallbackError by rememberSaveable { mutableStateOf("") }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            SubTopBar(
                title = stringResource(R.string.custom_dns),
                onBack = onBack,
                actions = {
                    IconButton(onClick = {
                        // #44/#79: validate every line before saving,
                        // naming the field and the exact line, so a
                        // typo is caught here instead of failing
                        // the whole profile load in the core.
                        // Accepted forms are exactly what the
                        // injection chain accepts (isValidDnsAddress):
                        // plain IP / fully-qualified hostname, with
                        // optional port, udp/tcp/tls/quic/https/http
                        // URLs, system://, dhcp://interface, and
                        // #proxy / #interface fragments. Invalid
                        // lines block the save and are listed under
                        // their field; nothing is persisted.
                        val nameserverErrors = invalidDnsLines(
                            context,
                            nameserverLabel,
                            state.nameserverText,
                        )
                        val fallbackErrors = invalidDnsLines(
                            context,
                            fallbackLabel,
                            state.fallbackText,
                        )
                        nameserverError =
                            nameserverErrors.joinToString("\n")
                        fallbackError = fallbackErrors.joinToString("\n")
                        if (nameserverErrors.isNotEmpty() ||
                            fallbackErrors.isNotEmpty()
                        ) {
                            // Errors are on screen under the fields;
                            // no save, no success message.
                        } else {
                            scope.launch {
                                DnsAntiLeak.onCustomDnsSaved(
                                    context,
                                    state.toSettings(),
                                )
                                onSave()
                            }
                        }
                    }) {
                        Icon(
                            painter = painterResource(DesignR.drawable.ic_baseline_save),
                            contentDescription = stringResource(DesignR.string.save),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .tuxunPageEnter()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            SectionCard(title = stringResource(R.string.custom_dns)) {
                SwitchRow(
                    title = stringResource(R.string.dns_enable),
                    summary = stringResource(R.string.dns_summary),
                    checked = state.enabled,
                    onCheckedChange = { state.enabled = it },
                )
                // 1.7.11 #13: the switch only says the user wants the
                // override on; the red line says whether it took effect.
                state.notEffectiveReason?.let { reason ->
                    Text(
                        text = stringResource(R.string.custom_dns_not_effective, reason),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            SectionCard(title = stringResource(R.string.dns_nameserver)) {
                OutlinedTextField(
                    value = state.nameserverText,
                    onValueChange = {
                        state.nameserverText = it
                        draftNameserver = it
                        hasDraft = true
                        nameserverError = ""
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    label = { Text(text = stringResource(R.string.dns_nameserver_hint)) },
                    isError = nameserverError.isNotEmpty(),
                    supportingText = if (nameserverError.isNotEmpty()) {
                        { Text(text = nameserverError) }
                    } else {
                        null
                    },
                    minLines = 3,
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
            }

            SectionCard(title = stringResource(R.string.dns_fallback)) {
                OutlinedTextField(
                    value = state.fallbackText,
                    onValueChange = {
                        state.fallbackText = it
                        draftFallback = it
                        hasDraft = true
                        fallbackError = ""
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    label = { Text(text = stringResource(R.string.dns_fallback_hint)) },
                    isError = fallbackError.isNotEmpty(),
                    supportingText = if (fallbackError.isNotEmpty()) {
                        { Text(text = fallbackError) }
                    } else {
                        null
                    },
                    minLines = 3,
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

/**
 * Every invalid line of a custom DNS text field as ready-to-show
 * messages (#44/#79), empty when every non-blank line is a valid
 * DNS address. Line numbers count the raw text, blank lines
 * included, so they match what the user sees in the editor.
 */
private fun invalidDnsLines(
    context: android.content.Context,
    label: String,
    text: String,
): List<String> =
    text.split("\n").mapIndexedNotNull { index, raw ->
        val value = raw.trim()
        if (value.isNotEmpty() && !isValidDnsAddress(value)) {
            context.getString(
                R.string.custom_dns_invalid_line,
                label,
                index + 1,
                value,
            )
        } else {
            null
        }
    }
