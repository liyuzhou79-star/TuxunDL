package com.tuxundl.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.R
import com.tuxundl.android.core.model.Proxy
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.core.model.TunnelState
import com.tuxundl.android.design.ProxyDesign
import com.tuxundl.android.util.TestSource
import com.tuxundl.android.design.model.AnimationStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.tuxundl.android.design.R as DesignR

/** HH:mm:ss clock format for the "last tested" line. */
private val lastTestTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

/**
 * State of one proxy group on the Compose proxy screen.
 *
 * Written by ProxyActivity (from withClash, exactly like the old
 * ProxyDesign.updateGroup did) and read by [ProxyScreen].
 */
class ProxyGroupUiState(
    val name: String,
) {
    var type by mutableStateOf("")
    var now by mutableStateOf("")
    var selectable by mutableStateOf(false)
    var proxies by mutableStateOf<List<Proxy>>(emptyList())
    var loaded by mutableStateOf(false)
    var urlTesting by mutableStateOf(false)
    var expanded by mutableStateOf(false)
}

/**
 * State holder for the Compose proxy screen.
 *
 * All values are written by ProxyActivity and read by [ProxyScreen].
 */
class ProxyUiState {
    /**
     * Effective tunnel mode shown selected in the mode selector,
     * same source as the home page: the Session override mode when
     * one is set, otherwise queryTunnelState().mode (1.7.37).
     * Null only before the first load lands.
     */
    var mode by mutableStateOf<TunnelState.Mode?>(null)

    /**
     * Whether the Session override currently pins a mode. False =
     * "do not modify" (the effective mode comes from the config);
     * drives the overflow menu check mark, which used to key off
     * mode == null back when mode held the raw override.
     */
    var modeOverrideSet by mutableStateOf(false)
    var groups by mutableStateOf<List<ProxyGroupUiState>>(emptyList())
    var sort by mutableStateOf(ProxySort.Default)
    var excludeNotSelectable by mutableStateOf(false)

    /** Node search keyword; blank shows everything. */
    var searchQuery by mutableStateOf("")

    /** Favorite nodes as "group|node" keys (mirrors UiStore.favoriteProxies). */
    var favorites by mutableStateOf<Set<String>>(emptySet())

    /** Nodes with a delay test in flight, as "group|node" keys. */
    var testingNodes by mutableStateOf<Set<String>>(emptySet())

    /**
     * Nodes that finished at least one delay test this session, as
     * "group|node" keys. The core reports both untested and timed-out
     * nodes as delay 65535; this set is what tells them apart (timeout
     * shows in red, untested shows "not tested").
     */
    var testedNodes by mutableStateOf<Set<String>>(emptySet())

    /** Epoch millis of the last completed delay test (mirrors UiStore.proxyLastTestAt); 0 = never. */
    var lastTestAt by mutableStateOf(0L)

    /** Delay-test source URL (mirrors UiStore.testSourceUrl); "" = built-in default. */
    var testSourceUrl by mutableStateOf("")

    val snackbarHostState = SnackbarHostState()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProxyScreen(
    state: ProxyUiState,
    onRequest: (ProxyDesign.Request) -> Unit,
    onSortChange: (ProxySort) -> Unit,
    onExcludeNotSelectableChange: (Boolean) -> Unit,
    onExpandedGroupChange: (String) -> Unit,
    onToggleFavorite: (group: String, node: String) -> Unit,
    onTestNode: (group: String, node: String) -> Unit,
    onPickFastest: (group: String) -> Unit,
    onTestSourceChange: (String) -> Unit,
    onOpenRules: () -> Unit,
    onBack: () -> Unit,
) {
    // #93: the node search word lives in the activity-owned state
    // holder, which rotation recreates. Mirror it into a
    // rememberSaveable here and push the restored value back into
    // the holder, so the filter survives rotation / folding.
    var savedSearchQuery by rememberSaveable {
        mutableStateOf(state.searchQuery)
    }
    LaunchedEffect(savedSearchQuery) {
        if (state.searchQuery != savedSearchQuery) {
            state.searchQuery = savedSearchQuery
        }
    }

    // TV initial focus: land the D-pad on the mode selector (the
    // first operable control on the page) so a remote user starts
    // somewhere visible instead of nowhere. Phones never request
    // it, so touch entry is unchanged.
    val modeFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (BuildConfig.IS_TV) {
            runCatching { modeFocusRequester.requestFocus() }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(DesignR.string.proxy)) },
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
                    ProxyOverflowMenu(
                        state = state,
                        onRequest = onRequest,
                        onSortChange = onSortChange,
                        onExcludeNotSelectableChange = onExcludeNotSelectableChange,
                        onSetAllExpanded = { expandAll ->
                            state.groups.forEach { group -> group.expanded = expandAll }
                        },
                        onTestSourceChange = onTestSourceChange,
                        onOpenRules = onOpenRules,
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ModeSelector(
                mode = state.mode,
                onModeChange = { onRequest(ProxyDesign.Request.PatchMode(it)) },
                initialFocusRequester = modeFocusRequester,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )

            // Always-visible node search (same look as the per-app proxy page):
            // live filter over node names, blank shows everything.
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = {
                    state.searchQuery = it
                    savedSearchQuery = it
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
                        IconButton(
                            onClick = {
                                state.searchQuery = ""
                                savedSearchQuery = ""
                            },
                        ) {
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

            // When the last delay test finished (single-node or
            // whole-group); hidden until the first test completes.
            if (state.lastTestAt > 0L) {
                Text(
                    text = stringResource(
                        R.string.proxy_last_test,
                        lastTestTimeFormat.format(Date(state.lastTestAt)),
                    ) + " · " + stringResource(R.string.test_source) + ": " +
                        testSourceLabel(state.testSourceUrl),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }

            // Groups that still have a matching row. A group that has not
            // finished loading yet stays visible — it may still match.
            // Reading group.loaded / group.proxies here subscribes this
            // composable to them, so groups appear as they finish loading.
            val query = state.searchQuery
            val visibleGroups = if (query.isBlank()) {
                state.groups
            } else {
                state.groups.filter { group ->
                    !group.loaded || group.proxies.any { matchesProxyQuery(it, query) }
                }
            }
            val noSearchResult = query.isNotBlank() &&
                state.groups.isNotEmpty() &&
                state.groups.all { it.loaded } &&
                visibleGroups.isEmpty()

            if (state.groups.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(DesignR.string.proxy_empty_tips),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            } else if (noSearchResult) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.proxy_search_no_result),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            } else {
                // group name -> its current selection, for subgroup subtitles
                val links = state.groups.associate { it.name to it.now }

                OverscrollLazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(visibleGroups, key = { _, group -> group.name }) { _, group ->
                        // UrlTest/Select take the group's index in the full
                        // list, not its position in the filtered list.
                        val realIndex = state.groups.indexOf(group)
                        val itemStyle = LocalAnimStyle.current
                        GroupCard(
                            group = group,
                            links = links,
                            favorites = state.favorites,
                            testingNodes = state.testingNodes,
                            testedNodes = state.testedNodes,
                            query = query,
                            sort = state.sort,
                            // While searching, show matching rows without
                            // making the user tap each group open.
                            forceExpand = query.isNotBlank(),
                            onToggleExpand = {
                                group.expanded = !group.expanded
                                if (group.expanded) {
                                    onExpandedGroupChange(group.name)
                                }
                            },
                            onUrlTest = { onRequest(ProxyDesign.Request.UrlTest(realIndex)) },
                            onSelect = { name ->
                                onRequest(ProxyDesign.Request.Select(realIndex, name))
                            },
                            onToggleFavorite = { node ->
                                onToggleFavorite(group.name, node)
                            },
                            onTestNode = { node ->
                                onTestNode(group.name, node)
                            },
                            onPickFastest = { onPickFastest(group.name) },
                            modifier = Modifier.animateItem(
                                fadeInSpec = tuxunFadeSpec(itemStyle, entering = true),
                                placementSpec = tuxunPlacementSpec(itemStyle),
                                fadeOutSpec = tuxunFadeSpec(itemStyle, entering = false),
                            ),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProxyOverflowMenu(
    state: ProxyUiState,
    onRequest: (ProxyDesign.Request) -> Unit,
    onSortChange: (ProxySort) -> Unit,
    onExcludeNotSelectableChange: (Boolean) -> Unit,
    onSetAllExpanded: (Boolean) -> Unit,
    onTestSourceChange: (String) -> Unit,
    onOpenRules: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var showCustomSourceDialog by remember { mutableStateOf(false) }

    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.tvFocusBorder(CircleShape),
        ) {
            Icon(
                painter = painterResource(DesignR.drawable.ic_baseline_more_vert),
                contentDescription = stringResource(DesignR.string.more),
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            // Custom routing rules editor
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.custom_rules)) },
                onClick = {
                    expanded = false
                    onOpenRules()
                },
            )
            // Expand / collapse every group at once (groups are all
            // loaded up front, so this is a pure UI state change).
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.expand_all_groups)) },
                onClick = {
                    expanded = false
                    onSetAllExpanded(true)
                },
            )
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.collapse_all_groups)) },
                onClick = {
                    expanded = false
                    onSetAllExpanded(false)
                },
            )
            // Mode: "do not modify" (the three modes live in the segmented row)
            DropdownMenuItem(
                text = { Text(text = stringResource(DesignR.string.dont_modify)) },
                leadingIcon = { MenuCheckIcon(checked = !state.modeOverrideSet) },
                onClick = {
                    expanded = false
                    onRequest(ProxyDesign.Request.PatchMode(null))
                },
            )
            // Sort
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(DesignR.string.sort) + ": " +
                            stringResource(DesignR.string.default_),
                    )
                },
                leadingIcon = { MenuCheckIcon(checked = state.sort == ProxySort.Default) },
                onClick = {
                    expanded = false
                    onSortChange(ProxySort.Default)
                },
            )
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(DesignR.string.sort) + ": " +
                            stringResource(DesignR.string.name),
                    )
                },
                leadingIcon = { MenuCheckIcon(checked = state.sort == ProxySort.Title) },
                onClick = {
                    expanded = false
                    onSortChange(ProxySort.Title)
                },
            )
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(DesignR.string.sort) + ": " +
                            stringResource(R.string.sort_delay_asc),
                    )
                },
                leadingIcon = { MenuCheckIcon(checked = state.sort == ProxySort.Delay) },
                onClick = {
                    expanded = false
                    onSortChange(ProxySort.Delay)
                },
            )
            // Filter
            DropdownMenuItem(
                text = { Text(text = stringResource(DesignR.string.not_selectable)) },
                leadingIcon = { MenuCheckIcon(checked = state.excludeNotSelectable) },
                onClick = {
                    expanded = false
                    onExcludeNotSelectableChange(!state.excludeNotSelectable)
                },
            )
            // Delay-test source: which endpoint app-initiated tests
            // probe with. The check marks the stored URL; anything
            // that is not a preset counts as the custom entry.
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.test_source) + ": " +
                            testSourceLabel(state.testSourceUrl),
                    )
                },
                enabled = false,
                onClick = {},
            )
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.test_source_gstatic)) },
                leadingIcon = {
                    MenuCheckIcon(
                        checked = TestSource.effectiveUrl(state.testSourceUrl) ==
                            TestSource.DEFAULT_URL,
                    )
                },
                onClick = {
                    expanded = false
                    onTestSourceChange(TestSource.DEFAULT_URL)
                },
            )
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.test_source_google)) },
                leadingIcon = {
                    MenuCheckIcon(
                        checked = TestSource.effectiveUrl(state.testSourceUrl) ==
                            TestSource.GOOGLE_URL,
                    )
                },
                onClick = {
                    expanded = false
                    onTestSourceChange(TestSource.GOOGLE_URL)
                },
            )
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.test_source_cloudflare)) },
                leadingIcon = {
                    MenuCheckIcon(
                        checked = TestSource.effectiveUrl(state.testSourceUrl) ==
                            TestSource.CLOUDFLARE_URL,
                    )
                },
                onClick = {
                    expanded = false
                    onTestSourceChange(TestSource.CLOUDFLARE_URL)
                },
            )
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.test_source_custom)) },
                leadingIcon = {
                    MenuCheckIcon(checked = TestSource.isCustom(state.testSourceUrl))
                },
                onClick = {
                    expanded = false
                    showCustomSourceDialog = true
                },
            )
        }

        if (showCustomSourceDialog) {
            TestSourceCustomDialog(
                initial = if (TestSource.isCustom(state.testSourceUrl)) {
                    state.testSourceUrl
                } else {
                    ""
                },
                onDismiss = { showCustomSourceDialog = false },
                onConfirm = { url ->
                    showCustomSourceDialog = false
                    onTestSourceChange(url)
                },
            )
        }
    }
}

/** Display label for a stored test-source value: preset name, or "Custom (host)". */
@Composable
private fun testSourceLabel(stored: String): String =
    when (TestSource.effectiveUrl(stored)) {
        TestSource.DEFAULT_URL -> stringResource(R.string.test_source_gstatic)
        TestSource.GOOGLE_URL -> stringResource(R.string.test_source_google)
        TestSource.CLOUDFLARE_URL -> stringResource(R.string.test_source_cloudflare)
        else -> stringResource(R.string.test_source_custom) +
            " (" + TestSource.hostLabel(stored) + ")"
    }

/** Custom test-source URL entry; only http(s) addresses can be confirmed. */
@Composable
private fun TestSourceCustomDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.test_source_custom_title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                placeholder = {
                    Text(text = stringResource(R.string.test_source_custom_hint))
                },
            )
        },
        confirmButton = {
            TextButton(
                enabled = TestSource.isValidCustom(text),
                onClick = { onConfirm(text.trim()) },
            ) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}

/**
 * Case-insensitive substring match against a node's display name and raw
 * name. A blank query matches everything.
 */
private fun matchesProxyQuery(proxy: Proxy, query: String): Boolean {
    if (query.isBlank()) return true
    return proxy.title.contains(query, ignoreCase = true) ||
        proxy.name.contains(query, ignoreCase = true)
}

@Composable
private fun MenuCheckIcon(checked: Boolean) {
    Box(modifier = Modifier.size(24.dp)) {
        if (checked) {
            Icon(
                painter = painterResource(DesignR.drawable.ic_outline_check_circle),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ModeSelector(
    mode: TunnelState.Mode?,
    onModeChange: (TunnelState.Mode) -> Unit,
    modifier: Modifier = Modifier,
    initialFocusRequester: FocusRequester? = null,
) {
    // #83 consistency: a Script effective mode gets its own
    // segment so it shows as selected instead of matching nothing.
    val modes = buildList {
        add(TunnelState.Mode.Rule)
        add(TunnelState.Mode.Global)
        add(TunnelState.Mode.Direct)
        if (mode == TunnelState.Mode.Script) {
            add(TunnelState.Mode.Script)
        }
    }

    // Sliding-pill segmented row (see Components.kt): the selected
    // background glides between modes instead of jumping. The mode
    // is the effective tunnel mode (1.7.37), so a segment is always
    // selected once loaded; null (not loaded yet) shows none.
    TuxunSegmentedRow(
        options = modes.map { entry ->
            stringResource(
                when (entry) {
                    TunnelState.Mode.Rule -> DesignR.string.rule_mode
                    TunnelState.Mode.Global -> DesignR.string.global_mode
                    TunnelState.Mode.Direct -> DesignR.string.direct_mode
                    TunnelState.Mode.Script -> DesignR.string.script_mode
                },
            )
        },
        selectedIndex = mode?.let { modes.indexOf(it) } ?: -1,
        onSelect = { onModeChange(modes[it]) },
        modifier = modifier,
        initialFocusRequester = initialFocusRequester,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupCard(
    group: ProxyGroupUiState,
    links: Map<String, String>,
    favorites: Set<String>,
    testingNodes: Set<String>,
    testedNodes: Set<String>,
    query: String,
    sort: ProxySort,
    forceExpand: Boolean,
    onToggleExpand: () -> Unit,
    onUrlTest: () -> Unit,
    onSelect: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onTestNode: (String) -> Unit,
    onPickFastest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Search filter first, then — for delay sort only — untested and
    // timed-out nodes (delay 65535 sentinel, or legacy 0) last. The Go
    // core sorts Delay ascending with the sentinel mixed in, so the UI
    // re-orders: tested ascending, untested/timeout last. Favorites
    // first; sortedBy is stable, so each partition keeps the order above.
    val sortedProxies = remember(group.proxies, favorites, query, sort) {
        val filtered = if (query.isBlank()) {
            group.proxies
        } else {
            group.proxies.filter { matchesProxyQuery(it, query) }
        }
        val ordered = if (sort == ProxySort.Delay) {
            filtered.sortedWith(
                compareBy<Proxy> { it.delay <= 0 || it.delay >= 65535 }
                    .thenBy { it.delay },
            )
        } else {
            filtered
        }
        ordered.sortedBy { proxy ->
            if ("${group.name}|${proxy.name}" in favorites) 0 else 1
        }
    }

    val style = animStyle()
    val fadeInMs = tuxunFadeInMs(style)
    val fadeOutMs = tuxunFadeOutMs(style)

    TuxunCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(tuxunSizeSpec(style)),
        ) {
            // Header: press shows as a soft background wash (top corners
            // clipped to the card corner), chevron rotates with expansion.
            val headerInteraction = remember { MutableInteractionSource() }
            val headerPressed by headerInteraction.collectIsPressedAsState()
            val headerBackground by animateColorAsState(
                targetValue = if (headerPressed) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                } else {
                    Color.Transparent
                },
                animationSpec = tuxunColorSpec(style),
                label = "groupHeaderBackground",
            )
            val chevronRotation by animateFloatAsState(
                targetValue = if (group.expanded || forceExpand) 180f else 0f,
                animationSpec = tuxunSnapSpec(style),
                label = "groupChevron",
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(
                        RoundedCornerShape(
                            topStart = TuxunCardCorner,
                            topEnd = TuxunCardCorner,
                        ),
                    )
                    .background(headerBackground)
                    // Remote focus ring (TV): the header uses
                    // indication = null, so without this a D-pad
                    // user cannot see the group title is focused.
                    .tvFocusBorder(
                        RoundedCornerShape(
                            topStart = TuxunCardCorner,
                            topEnd = TuxunCardCorner,
                        ),
                    )
                    .clickable(
                        interactionSource = headerInteraction,
                        indication = null,
                        // While searching every group is force-expanded,
                        // so toggling would change nothing on screen;
                        // disable the header instead of faking a button.
                        enabled = !forceExpand,
                        onClick = onToggleExpand,
                    )
                    .padding(start = 20.dp, top = 16.dp, bottom = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = group.name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (group.type.isNotEmpty()) {
                        Text(
                            text = group.type,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (group.now.isNotEmpty()) {
                        Text(
                            text = group.now,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                AnimatedContent(
                    targetState = group.urlTesting,
                    transitionSpec = {
                        fadeIn(
                            animationSpec = tween(
                                durationMillis = fadeInMs,
                                easing = FastOutSlowInEasing,
                            ),
                        ) togetherWith fadeOut(
                            animationSpec = tween(
                                durationMillis = fadeOutMs,
                                easing = FastOutSlowInEasing,
                            ),
                        )
                    },
                    label = "urlTestSwap",
                ) { testing ->
                    if (testing) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(12.dp)
                                .size(24.dp),
                        )
                    } else {
                        IconButton(
                            onClick = onUrlTest,
                            modifier = Modifier.tvFocusBorder(CircleShape),
                        ) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_flash_on),
                                contentDescription = stringResource(DesignR.string.delay_test),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // "Pick fastest" (1.4.1): test the whole group, then
                // auto-select its lowest-delay node. Only Selector
                // groups can be switched, and the button steps aside
                // while a group test is already running.
                if (group.selectable && !group.urlTesting) {
                    TextButton(
                        onClick = onPickFastest,
                        modifier = Modifier.tvFocusBorder(
                            RoundedCornerShape(20.dp),
                        ),
                    ) {
                        Text(
                            text = stringResource(R.string.proxy_pick_fastest),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_expand_more),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .size(24.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }

            AnimatedVisibility(
                visible = group.expanded || forceExpand,
                enter = tuxunEnterTransition(),
                exit = tuxunExitTransition(),
            ) {
                if (!group.loaded) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        sortedProxies.forEachIndexed { index, proxy ->
                            val nodeKey = "${group.name}|${proxy.name}"
                            ProxyRow(
                                proxy = proxy,
                                selected = proxy.name == group.now,
                                links = links,
                                enabled = group.selectable,
                                favorite = nodeKey in favorites,
                                testing = nodeKey in testingNodes || group.urlTesting,
                                tested = nodeKey in testedNodes,
                                onToggleFavorite = { onToggleFavorite(proxy.name) },
                                onTestClick = { onTestNode(proxy.name) },
                                onClick = { onSelect(proxy.name) },
                                // Entrance stagger only for the first
                                // screenful of rows (1.6.1): a large
                                // group can hold hundreds of nodes, and
                                // giving every row its own Animatable +
                                // effect made expanding such a group
                                // start hundreds of animations at once.
                                // Rows past the fold appear instantly —
                                // they were never seen animating anyway.
                                modifier = if (index < 12) {
                                    Modifier.tuxunStagger(index)
                                } else {
                                    Modifier
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProxyRow(
    proxy: Proxy,
    selected: Boolean,
    links: Map<String, String>,
    enabled: Boolean,
    favorite: Boolean,
    testing: Boolean,
    tested: Boolean,
    onToggleFavorite: () -> Unit,
    onTestClick: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = if (proxy.isGroup) proxy.name else proxy.title
    val subtitle = if (proxy.isGroup) {
        val linkNow = links[proxy.name]
        if (linkNow == null) {
            proxy.type
        } else {
            "%s(%s)".format(proxy.type, linkNow.ifEmpty { "*" })
        }
    } else {
        proxy.subtitle
    }

    val style = animStyle()
    val rowInteraction = remember { MutableInteractionSource() }
    val rowPressed by rowInteraction.collectIsPressedAsState()
    val rowBaseColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        animationSpec = tuxunColorSpec(style),
        label = "proxyRowBackground",
    )
    val rowPressOverlay by animateColorAsState(
        targetValue = if (rowPressed) {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        } else {
            Color.Transparent
        },
        animationSpec = tuxunColorSpec(style),
        label = "proxyRowPress",
    )
    val starTint by animateColorAsState(
        targetValue = if (favorite) {
            Color(0xFFFFB300)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tuxunColorSpec(style),
        label = "favoriteStarTint",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(rowBaseColor)
            // Remote focus ring (TV): indication = null below
            // would otherwise hide the D-pad focus entirely.
            .tvFocusBorder(RoundedCornerShape(12.dp))
            .clickable(
                enabled = enabled,
                interactionSource = rowInteraction,
                indication = null,
                onClick = onClick,
            )
            .background(rowPressOverlay)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        DelayCell(
            proxy = proxy,
            testing = testing,
            tested = tested,
            onTestClick = onTestClick,
        )
        if (selected) {
            Icon(
                painter = painterResource(DesignR.drawable.ic_outline_check_circle),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(
            onClick = onToggleFavorite,
            modifier = Modifier
                .size(36.dp)
                .tvFocusBorder(CircleShape),
        ) {
            Icon(
                painter = painterResource(
                    if (favorite) {
                        DesignR.drawable.ic_baseline_star
                    } else {
                        DesignR.drawable.ic_outline_star
                    },
                ),
                contentDescription = stringResource(R.string.favorite),
                tint = starTint,
                modifier = Modifier
                    .size(20.dp)
                    .tuxunPopOnSelect(favorite, peak = 1.3f),
            )
        }
    }
}

/**
 * The delay cell of a proxy row, with its own tap target: tapping it
 * re-tests just this node (the row's other areas still select it).
 *
 * Display states, in priority order:
 * - testing: a breathing dot + "Testing…" (never a stale number);
 * - a real delay (1..65534): "X ms", coloured by tier — the same
 *   tiers as the desktop node list (1.3.6): green up to 200 ms,
 *   yellow 201–400 ms, orange 401–600 ms, red beyond 600 ms.
 *   A delay measured over 60 s ago (#48) is greyed and marked
 *   stale instead of posing as current; unknown timestamps
 *   (delayAtMillis = 0) keep the tier colour;
 * - tested but the core sentinel (65535 / 0): red "Timeout";
 * - group rows without a delay: "-";
 * - otherwise: "Not tested".
 */
@Composable
private fun DelayCell(
    proxy: Proxy,
    testing: Boolean,
    tested: Boolean,
    onTestClick: () -> Unit,
) {
    // Tier thresholds and hues are the user's fixed scale (#132):
    // green <=200, yellow 201-400, orange 401-600, red >600.
    val delayColor = when {
        proxy.delay <= 200 -> Color(0xFF22C55E)
        proxy.delay <= 400 -> Color(0xFFEAB308)
        proxy.delay <= 600 -> Color(0xFFF97316)
        else -> Color(0xFFEF4444)
    }
    val delayDescription = stringResource(
        R.string.proxy_delay_a11y,
        proxy.delay,
    )
    // #48: stale = measured more than 60 s ago. 0 means the
    // timestamp is unknown, which must not grey a fresh delay.
    val delayStale = proxy.delayAtMillis > 0 &&
        System.currentTimeMillis() - proxy.delayAtMillis > 60_000

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            // Remote focus ring (TV) for the single-node test
            // target; group rows have no click target, so the
            // ring simply never appears there.
            .tvFocusBorder(RoundedCornerShape(8.dp))
            .then(
                if (proxy.isGroup) {
                    Modifier
                } else {
                    Modifier.clickable(onClick = onTestClick)
                },
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        when {
            testing -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TestingDot()
                    Text(
                        text = stringResource(R.string.proxy_testing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            proxy.delay in 1..65534 -> {
                Text(
                    text = if (delayStale) {
                        "${proxy.delay} ms · " +
                            stringResource(R.string.proxy_delay_stale)
                    } else {
                        "${proxy.delay} ms"
                    },
                    modifier = Modifier.semantics {
                        contentDescription = delayDescription
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (delayStale) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        delayColor
                    },
                )
            }
            tested -> {
                Text(
                    text = stringResource(R.string.proxy_timeout),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFFF6B6B),
                )
            }
            proxy.isGroup -> {
                Text(
                    text = "-",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> {
                Text(
                    text = stringResource(R.string.proxy_not_tested),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Breathing dot shown while a node is being tested (static in Reduced style). */
@Composable
private fun TestingDot() {
    val color = MaterialTheme.colorScheme.primary

    if (animStyle() == AnimationStyle.Reduced) {
        Canvas(modifier = Modifier.size(8.dp)) {
            drawCircle(color = color)
        }
        return
    }

    val transition = rememberInfiniteTransition(label = "testingDot")
    val alpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "testingDotAlpha",
    )

    Canvas(modifier = Modifier.size(8.dp)) {
        drawCircle(color = color.copy(alpha = alpha))
    }
}
