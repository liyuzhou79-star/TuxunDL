package com.tuxundl.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.tuxundl.android.R
import com.tuxundl.android.design.AccessControlDesign
import com.tuxundl.android.design.model.AppInfo
import com.tuxundl.android.design.model.AppInfoSort
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.design.util.AppIconCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.tuxundl.android.service.model.AccessControlMode
import com.tuxundl.android.design.R as DesignR

/** State holder for the Compose access control screen. */
class AccessControlUiState {
    var apps by mutableStateOf<List<AppInfo>>(emptyList())

    /** False until the first app-list load lands; drives the spinner. */
    var loaded by mutableStateOf(false)

    /** The live access-control mode, mirrored from the service store. */
    var mode by mutableStateOf(AccessControlMode.AcceptAll)

    /** Bumped whenever the selection set changes so checkboxes re-render. */
    var selectionTick by mutableStateOf(0)

    val snackbarHostState = SnackbarHostState()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccessControlScreen(
    state: AccessControlUiState,
    uiStore: UiStore,
    selected: MutableSet<String>,
    running: Boolean,
    onModeChange: (AccessControlMode) -> Unit,
    onRequest: (AccessControlDesign.Request) -> Unit,
    onBack: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }

    // One source of truth for the system-apps filter: the switch below and
    // the overflow menu's "system apps" item read and write the same flag.
    // Default off (third-party only) — most users only proxy their own apps.
    var systemApps by remember { mutableStateOf(uiStore.accessControlSystemApp) }
    var sort by remember { mutableStateOf(uiStore.accessControlSort) }
    var reverse by remember { mutableStateOf(uiStore.accessControlReverse) }

    // Live filter over name and package; a blank keyword shows everything.
    // The selection set lives in the Activity and is keyed by package name,
    // so filtering never loses a checked app. Remembered (1.6.1): without
    // this, every recomposition — each checkbox toggle included — re-ran
    // the scan over the full installed-app list.
    val displayed = remember(keyword, state.apps) {
        if (keyword.isBlank()) {
            state.apps
        } else {
            state.apps.filter {
                it.label.contains(keyword, ignoreCase = true) ||
                    it.packageName.contains(keyword, ignoreCase = true)
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(text = stringResource(DesignR.string.access_control_packages))
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(DesignR.drawable.ic_baseline_arrow_back),
                            contentDescription = stringResource(R.string.a11y_back),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(
                            painter = painterResource(DesignR.drawable.ic_baseline_more_vert),
                            contentDescription = stringResource(DesignR.string.more),
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(text = stringResource(DesignR.string.select_all)) },
                            onClick = {
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.SelectAll)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(DesignR.string.select_none)) },
                            onClick = {
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.SelectNone)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(DesignR.string.select_invert)) },
                            onClick = {
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.SelectInvert)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(DesignR.string.system_apps)) },
                            leadingIcon = {
                                Checkbox(checked = systemApps, onCheckedChange = null)
                            },
                            onClick = {
                                systemApps = !systemApps
                                uiStore.accessControlSystemApp = systemApps
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.ReloadApps)
                            },
                        )
                        listOf(
                            AppInfoSort.Label to DesignR.string.name,
                            AppInfoSort.PackageName to DesignR.string.package_name,
                            AppInfoSort.InstallTime to DesignR.string.install_time,
                            AppInfoSort.UpdateTime to DesignR.string.update_time,
                        ).forEach { (value, labelRes) ->
                            DropdownMenuItem(
                                text = { Text(text = stringResource(labelRes)) },
                                leadingIcon = {
                                    RadioButton(
                                        selected = sort == value,
                                        onClick = null,
                                    )
                                },
                                onClick = {
                                    sort = value
                                    uiStore.accessControlSort = value
                                    menuOpen = false
                                    onRequest(AccessControlDesign.Request.ReloadApps)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(text = stringResource(DesignR.string.reverse)) },
                            leadingIcon = {
                                Checkbox(checked = reverse, onCheckedChange = null)
                            },
                            onClick = {
                                reverse = !reverse
                                uiStore.accessControlReverse = reverse
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.ReloadApps)
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(text = stringResource(DesignR.string.import_from_clipboard))
                            },
                            onClick = {
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.Import)
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(text = stringResource(DesignR.string.export_to_clipboard))
                            },
                            onClick = {
                                menuOpen = false
                                onRequest(AccessControlDesign.Request.Export)
                            },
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
                .tuxunPageEnter(),
        ) {
            // Header card: the mode switch lives on this page now (it
            // used to sit only in Network Settings, while this page
            // showed neither the mode nor whether the list mattered).
            // Below the segmented row, a status block discloses the
            // selected count and when an edit takes effect — with the
            // mode set to "allow all" the checkboxes used to silently
            // do nothing. Reading selectionTick keeps the count live
            // as boxes are toggled.
            val modeLabel = stringResource(
                when (state.mode) {
                    AccessControlMode.AcceptAll ->
                        DesignR.string.allow_all_apps
                    AccessControlMode.AcceptSelected ->
                        DesignR.string.allow_selected_apps
                    AccessControlMode.DenySelected ->
                        DesignR.string.deny_selected_apps
                }
            )
            val selectedCount = state.selectionTick.let { selected.size }

            Box(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                TuxunCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        TuxunSegmentedRow(
                            options = listOf(
                                stringResource(
                                    DesignR.string.access_control_mode_all_short
                                ),
                                stringResource(
                                    DesignR.string.access_control_mode_accept_short
                                ),
                                stringResource(
                                    DesignR.string.access_control_mode_deny_short
                                ),
                            ),
                            selectedIndex = state.mode.ordinal,
                            onSelect = { index ->
                                onModeChange(
                                    AccessControlMode.values()[index]
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = stringResource(
                                DesignR.string.access_control_current_mode,
                                modeLabel,
                            ) + " · " + stringResource(
                                DesignR.string.access_control_selected_count,
                                selectedCount,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.mode == AccessControlMode.AcceptAll) {
                            Text(
                                text = stringResource(
                                    DesignR.string.access_control_all_mode_hint
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            text = stringResource(
                                if (running) {
                                    DesignR.string.access_control_apply_running
                                } else {
                                    DesignR.string.access_control_apply_next
                                }
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                singleLine = true,
                leadingIcon = {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_search),
                        contentDescription = null,
                    )
                },
                trailingIcon = {
                    if (keyword.isNotEmpty()) {
                        IconButton(onClick = { keyword = "" }) {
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(DesignR.string.only_third_party_apps),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                TuxunSwitch(
                    checked = !systemApps,
                    onCheckedChange = { thirdPartyOnly ->
                        systemApps = !thirdPartyOnly
                        uiStore.accessControlSystemApp = systemApps
                        onRequest(AccessControlDesign.Request.ReloadApps)
                    },
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    // First load reads every installed app's label,
                    // which takes a moment on app-heavy phones;
                    // say so instead of showing a blank page.
                    !state.loaded -> {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    displayed.isEmpty() -> {
                        Text(
                            text = stringResource(
                                DesignR.string.access_control_empty
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    else -> OverscrollLazyColumn(
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(displayed, key = { it.packageName }) { app ->
                    // Reading selectionTick subscribes this item to selection changes.
                    val checked = state.selectionTick.let { app.packageName in selected }

                    // Press shows as a soft background wash, like node rows.
                    val rowInteraction = remember { MutableInteractionSource() }
                    val rowPressed by rowInteraction.collectIsPressedAsState()
                    val rowOverlay by animateColorAsState(
                        targetValue = if (rowPressed) {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                        } else {
                            Color.Transparent
                        },
                        animationSpec = tuxunColorSpec(animStyle()),
                        label = "appRowPress",
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = rowInteraction,
                                indication = null,
                            ) {
                                if (checked) {
                                    selected.remove(app.packageName)
                                } else {
                                    selected.add(app.packageName)
                                }
                                state.selectionTick++
                            }
                            .background(rowOverlay)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { nowChecked ->
                                if (nowChecked) {
                                    selected.add(app.packageName)
                                } else {
                                    selected.remove(app.packageName)
                                }
                                state.selectionTick++
                            },
                        )
                        // Row-lazy icon: AppInfo no longer holds
                        // every installed app's Drawable. Cache hits
                        // paint immediately; a miss loads on IO into
                        // the bounded LruCache and the 40.dp slot
                        // stays reserved meanwhile, so rows do not
                        // shift. Final look is unchanged.
                        val iconContext = LocalContext.current
                        var iconBitmap by remember(app.packageName) {
                            mutableStateOf<ImageBitmap?>(
                                AppIconCache.peek(app.packageName)
                                    ?.toBitmap(96, 96)?.asImageBitmap()
                            )
                        }
                        LaunchedEffect(app.packageName) {
                            if (iconBitmap == null) {
                                iconBitmap = withContext(Dispatchers.IO) {
                                    AppIconCache.load(
                                        iconContext.packageManager,
                                        app.packageName,
                                    )?.toBitmap(96, 96)?.asImageBitmap()
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .size(40.dp),
                        ) {
                            iconBitmap?.let { bitmap ->
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Column {
                            Text(
                                text = app.label,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = app.packageName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                        }
                    }
                }
            }
        }
    }
}
