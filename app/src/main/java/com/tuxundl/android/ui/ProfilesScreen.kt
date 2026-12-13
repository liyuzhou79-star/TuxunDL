package com.tuxundl.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.R
import com.tuxundl.android.design.ProfilesDesign
import com.tuxundl.android.design.util.toBytesString
import com.tuxundl.android.design.util.toDateStr
import com.tuxundl.android.design.util.toString as profileTypeString
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.design.R as DesignR
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * State holder for the Compose profiles screen.
 *
 * Written by ProfilesActivity (from withProfile, exactly like the old
 * ProfilesDesign setters did) and read by [ProfilesScreen].
 */
class ProfilesUiState {
    var profiles by mutableStateOf<List<Profile>>(emptyList())
    var updatable by mutableStateOf(false)
    var allUpdating by mutableStateOf(false)

    /**
     * Profiles with an update in flight (single update or update
     * all); their cards show a spinner until the service reports
     * the update completed or failed (1.3.1).
     */
    var updatingUuids by mutableStateOf<Set<UUID>>(emptySet())

    /** Refreshed once a minute by the activity so elapsed labels stay fresh. */
    var now by mutableStateOf(System.currentTimeMillis())

    /** Pinned profile uuids as strings (mirrors UiStore.pinnedProfiles). */
    var pinnedUuids by mutableStateOf<Set<String>>(emptySet())

    /** Profile whose bottom-sheet menu is open, if any. */
    var menuProfile by mutableStateOf<Profile?>(null)

    /**
     * Profiles whose auto-update is deferred until the proxy
     * connects (1.7.22 fetch-via-proxy); their cards show the
     * waiting line.
     */
    var waitingUuids by mutableStateOf<Set<UUID>>(emptySet())

    /** Offline fetch-via-proxy dialog is showing (1.7.22). */
    var showFetchOfflineDialog by mutableStateOf(false)

    val snackbarHostState = SnackbarHostState()
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ProfilesScreen(
    state: ProfilesUiState,
    onRequest: (ProfilesDesign.Request) -> Unit,
    onTogglePin: (Profile) -> Unit,
    onBack: () -> Unit,
    onTrafficChart: (Profile) -> Unit = {},
    onFetchConnectFirst: () -> Unit = {},
    onFetchDirectOnce: () -> Unit = {},
    onFetchOfflineDismiss: () -> Unit = {},
) {
    // TV initial focus: the first profile card when the list is
    // already loaded, otherwise the add button (the one control
    // that always exists). Requested once at entry, TV only, so
    // touch entry on phones is unchanged.
    val firstCardFocusRequester = remember { FocusRequester() }
    val fabFocusRequester = remember { FocusRequester() }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(DesignR.string.profiles)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.tvFocusBorder(CircleShape),
                    ) {
                        Icon(
                            painter = painterResource(DesignR.drawable.ic_baseline_arrow_back),
                            contentDescription = stringResource(R.string.a11y_back),
                        )
                    }
                },
                actions = {
                    if (state.updatable) {
                        if (state.allUpdating) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(horizontal = 12.dp)
                                    .size(24.dp),
                            )
                        } else {
                            IconButton(
                                onClick = {
                                    state.allUpdating = true
                                    onRequest(ProfilesDesign.Request.UpdateAll)
                                },
                                modifier = Modifier.tvFocusBorder(CircleShape),
                            ) {
                                Icon(
                                    painter = painterResource(DesignR.drawable.ic_baseline_sync),
                                    contentDescription = stringResource(DesignR.string.update_all),
                                )
                            }
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            val fabInteraction = remember { MutableInteractionSource() }
            FloatingActionButton(
                onClick = { onRequest(ProfilesDesign.Request.Create) },
                interactionSource = fabInteraction,
                modifier = Modifier
                    .focusRequester(fabFocusRequester)
                    .tvFocusBorder(RoundedCornerShape(16.dp))
                    .tuxunPressScale(fabInteraction, pressedScale = 0.92f),
            ) {
                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_add),
                    contentDescription = stringResource(DesignR.string.create_profile),
                )
            }
        },
    ) { padding ->
        // Pinned profiles first; sortedBy is stable, so each
        // partition keeps the service's original order. Computed
        // here, not inside the LazyColumn scope (not composable).
        val orderedProfiles = remember(state.profiles, state.pinnedUuids) {
            state.profiles.sortedBy { profile ->
                if (profile.uuid.toString() in state.pinnedUuids) 0 else 1
            }
        }
        LaunchedEffect(Unit) {
            if (BuildConfig.IS_TV) {
                runCatching {
                    if (orderedProfiles.isNotEmpty()) {
                        firstCardFocusRequester.requestFocus()
                    } else {
                        fabFocusRequester.requestFocus()
                    }
                }
            }
        }
        OverscrollLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Summary line above the list (1.3.6), mirroring the
            // desktop subscriptions page: how many profiles there
            // are, and how many need attention — expired or within
            // 3 days of expiring, the same judgement the cards use.
            if (orderedProfiles.isNotEmpty()) {
                item(key = "profiles_summary") {
                    val expiringCount = state.profiles.count { profile ->
                        profile.expire > 0L &&
                            daysUntilProfileExpiry(profile.expire, state.now) <= 3L
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                R.string.profiles_summary_total,
                                state.profiles.size,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (expiringCount > 0) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.profiles_summary_expiring,
                                    expiringCount,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                    }
                }
            }
            itemsIndexed(
                orderedProfiles,
                key = { _, profile -> profile.uuid },
            ) { index, profile ->
                val itemStyle = LocalAnimStyle.current
                ProfileCard(
                    modifier = Modifier
                        .then(
                            if (index == 0) {
                                Modifier.focusRequester(
                                    firstCardFocusRequester,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .animateItem(
                            fadeInSpec = tuxunFadeSpec(itemStyle, entering = true),
                            placementSpec = tuxunPlacementSpec(itemStyle),
                            fadeOutSpec = tuxunFadeSpec(itemStyle, entering = false),
                        ),
                    profile = profile,
                    now = state.now,
                    updating = profile.uuid in state.updatingUuids,
                    waitingForProxy = profile.uuid in state.waitingUuids,
                    pinned = profile.uuid.toString() in state.pinnedUuids,
                    onClick = { onRequest(ProfilesDesign.Request.Active(profile)) },
                    onMenu = { state.menuProfile = profile },
                    onTrafficChart = onTrafficChart,
                )
            }
        }
    }

    if (state.showFetchOfflineDialog) {
        FetchOfflineDialog(
            onConnectFirst = onFetchConnectFirst,
            onDirectOnce = onFetchDirectOnce,
            onDismiss = onFetchOfflineDismiss,
        )
    }

    val menuProfile = state.menuProfile
    if (menuProfile != null) {
        ProfileMenuSheet(
            profile = menuProfile,
            pinned = menuProfile.uuid.toString() in state.pinnedUuids,
            onDismiss = { state.menuProfile = null },
            onRequest = { request ->
                state.menuProfile = null
                onRequest(request)
            },
            onTogglePin = {
                state.menuProfile = null
                onTogglePin(menuProfile)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileCard(
    profile: Profile,
    now: Long,
    updating: Boolean,
    waitingForProxy: Boolean,
    pinned: Boolean,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    onTrafficChart: (Profile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current

    TuxunCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left column (1.7.30): traffic chart entry on top,
            // aligned with the profile name row, selection radio
            // below it. The icon button consumes its own click,
            // so opening the chart never selects the profile.
            Column(
                modifier = Modifier
                    .width(48.dp)
                    .align(Alignment.Top),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                IconButton(
                    onClick = { onTrafficChart(profile) },
                    modifier = Modifier
                        .size(48.dp)
                        .tvFocusBorder(CircleShape),
                ) {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_show_chart),
                        contentDescription = stringResource(R.string.profile_traffic_chart),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
                // Null handler: the card owns the click, so a
                // remote stops on the card once, not card + radio.
                RadioButton(selected = profile.active, onClick = null)
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (pinned) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.pinned_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
                Text(
                    text = if (profile.pending) {
                        stringResource(
                            DesignR.string.format_type_unsaved,
                            profile.type.profileTypeString(context),
                        )
                    } else {
                        profile.type.profileTypeString(context)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (profile.total > 1) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val used = profile.download + profile.upload
                    Row {
                        Text(
                            text = "${used.toBytesString()} / ${profile.total.toBytesString()}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (profile.expire > 0) {
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = profile.expire.toDateStr(),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    val animatedProgress by animateFloatAsState(
                        targetValue = (used.toFloat() / profile.total.toFloat())
                            .coerceIn(0f, 1f),
                        animationSpec = tuxunProgressSpec(animStyle()),
                        label = "profileUsage",
                    )
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (updating) {
                        stringResource(DesignR.string.profile_updating)
                    } else if (profile.updatedAt > 0L) {
                        stringResource(
                            DesignR.string.profile_last_updated,
                            profile.updatedAt.toMonthDayTimeStr(),
                        )
                    } else {
                        stringResource(DesignR.string.profile_never_updated)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Deferred auto-update (1.7.22): fetch-via-proxy is
                // on and the proxy was offline at the scheduled
                // time; it catches up on connect.
                if (waitingForProxy && !updating) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.privacy_fetch_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                // Expiry reminder, mirroring the home subscription
                // card: red once expired, highlighted within the
                // last 3 days. Shown whenever the profile carries
                // an expiry date, even without traffic data.
                // Display only.
                if (profile.expire > 0L) {
                    val daysLeft = daysUntilProfileExpiry(profile.expire, now)
                    if (daysLeft < 0L) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.subscription_expired),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (daysLeft <= 3L) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(
                                R.string.subscription_expires_soon,
                                daysLeft.toInt(),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }
            if (updating) {
                // Same footprint as the overflow button it replaces,
                // so the card does not jump while the update runs.
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(12.dp)
                        .size(24.dp),
                )
            } else {
                IconButton(
                    onClick = onMenu,
                    modifier = Modifier.tvFocusBorder(CircleShape),
                ) {
                    Icon(
                        painter = painterResource(DesignR.drawable.ic_baseline_more_vert),
                        contentDescription = stringResource(DesignR.string.more),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileMenuSheet(
    profile: Profile,
    pinned: Boolean,
    onDismiss: () -> Unit,
    onRequest: (ProfilesDesign.Request) -> Unit,
    onTogglePin: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 24.dp)) {
            MenuItem(
                text = stringResource(
                    if (pinned) R.string.unpin_profile else R.string.pin_profile,
                ),
                onClick = onTogglePin,
            )
            if (profile.imported && profile.type != Profile.Type.File) {
                MenuDivider()
                MenuItem(
                    text = stringResource(DesignR.string.update),
                    onClick = { onRequest(ProfilesDesign.Request.Update(profile)) },
                )
            }
            MenuDivider()
            MenuItem(
                text = stringResource(DesignR.string.edit),
                onClick = { onRequest(ProfilesDesign.Request.Edit(profile)) },
            )
            if (profile.imported) {
                MenuDivider()
                MenuItem(
                    text = stringResource(DesignR.string.duplicate),
                    onClick = { onRequest(ProfilesDesign.Request.Duplicate(profile)) },
                )
            }
            MenuDivider()
            MenuItem(
                text = stringResource(DesignR.string.delete),
                onClick = { onRequest(ProfilesDesign.Request.Delete(profile)) },
            )
        }
    }
}

@Composable
private fun MenuDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 4.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
private fun MenuItem(
    text: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .tvFocusBorder(RoundedCornerShape(12.dp)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
        ) {
            Text(text = text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Days until [expireMillis] from [nowMillis], rounded up; -1 means already expired. */
private fun daysUntilProfileExpiry(expireMillis: Long, nowMillis: Long): Long {
    val diff = expireMillis - nowMillis
    if (diff <= 0L) return -1L
    return (diff + 86_400_000L - 1L) / 86_400_000L
}

/** Epoch millis to "MM-dd HH:mm" for the profile last-updated line. */
private fun Long.toMonthDayTimeStr(): String {
    val format = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    return format.format(Date(this))
}

/**
 * Offline fetch-via-proxy choice (1.7.22), shared by the profiles,
 * properties and backup screens: connect first (the update is
 * cancelled) or fetch direct exactly once. There is deliberately
 * no "remember this" and dismissing counts as cancelling — a
 * silent direct fetch is the one outcome this dialog exists to
 * prevent.
 */
@Composable
internal fun FetchOfflineDialog(
    onConnectFirst: () -> Unit,
    onDirectOnce: () -> Unit,
    onDismiss: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.privacy_fetch_offline_title))
        },
        text = {
            Text(text = stringResource(R.string.privacy_fetch_offline_body))
        },
        confirmButton = {
            TextButton(onClick = onConnectFirst) {
                Text(text = stringResource(R.string.privacy_fetch_connect_first))
            }
        },
        dismissButton = {
            TextButton(onClick = onDirectOnce) {
                Text(text = stringResource(R.string.privacy_fetch_direct_once))
            }
        },
    )
}
