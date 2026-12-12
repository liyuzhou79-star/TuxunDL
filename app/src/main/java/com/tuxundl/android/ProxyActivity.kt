package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.design.ProxyDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.ui.ProxyGroupUiState
import com.tuxundl.android.ui.ProxyScreen
import com.tuxundl.android.ui.ProxyUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.TestSource
import com.tuxundl.android.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.tuxundl.android.design.R as DesignR

class ProxyActivity : BaseActivity<ProxyDesign>() {
    private val uiState = ProxyUiState()
    private val uiRequests = Channel<ProxyDesign.Request>(Channel.UNLIMITED)
    private val uiActions = Channel<Action>(Channel.UNLIMITED)

    private sealed interface Action {
        data class SetSort(val sort: ProxySort) : Action
        data class SetExcludeNotSelectable(val exclude: Boolean) : Action
        data class ToggleFavorite(val group: String, val node: String) : Action

        /** Single-node delay test (probes only that node; see ProxyScreen). */
        data class TestNode(val group: String, val node: String) : Action

        /** Test a whole group, then auto-select its fastest node (1.4.1). */
        data class PickFastest(val group: String) : Action

        /** Change the delay-test source URL ("" = built-in default). */
        data class SetTestSource(val url: String) : Action
    }

    // #73: one failure surface for the event loop and its child
    // launches; the snackbar runs in a child coroutine so it
    // never blocks select.
    private fun showOperationFailed(e: Throwable) {
        launch {
            uiState.snackbarHostState.showSnackbar(
                message = getString(
                    R.string.operation_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                duration = SnackbarDuration.Long,
            )
        }
    }

    override suspend fun main() {
        var names = listOf<String>()
        val reloadLock = Semaphore(10)

        // Groups with a group-wide delay test in flight. When such a
        // group's reload lands, all its testing nodes settle into
        // testedNodes (see the Reload handler).
        val pendingTestGroups = mutableSetOf<String>()

        // Groups whose in-flight test was fired by "pick fastest":
        // when their reload lands, the lowest-delay node is selected
        // automatically (see the Reload handler).
        val pendingPickFastest = mutableSetOf<String>()

        // Single-node tests that already finished and are waiting for
        // their group's reload to settle just that node ("group|node"
        // keys). Group tests do not use this set.
        val completedTestNodes = mutableSetOf<String>()

        // Record a finished delay test (single-node or whole-group)
        // for the "last tested" line on the proxy screen; persisted
        // so it survives leaving and re-entering the page.
        fun markTestFinished() {
            val now = System.currentTimeMillis()

            uiStore.proxyLastTestAt = now
            uiState.lastTestAt = now
        }

        // 1.7.37: the mode selector shows the effective tunnel
        // mode, same source as the home page. The Session override
        // alone is nullable ("do not modify" = follow the config),
        // so reading only it left nothing selected whenever the
        // override was unset (fresh start, core restart, profile
        // reload) while home showed the real mode.
        suspend fun refreshMode() {
            runCatching {
                val (overrideMode, effectiveMode) = withClash {
                    queryOverride(Clash.OverrideSlot.Session).mode to
                        queryTunnelState().mode
                }

                uiState.mode = overrideMode ?: effectiveMode
                uiState.modeOverrideSet = overrideMode != null
            }.onFailure { e ->
                if (e is CancellationException) throw e
                showOperationFailed(e)
            }
        }

        suspend fun reloadNames() {
            // #73: keep the old groups when the core query fails.
            runCatching {
                names = withClash {
                    queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                }

                val lastGroup = uiStore.proxyLastGroup

                uiState.groups = names.map { name ->
                    ProxyGroupUiState(name).apply {
                        expanded = name == lastGroup
                    }
                }

                uiRequests.trySend(ProxyDesign.Request.ReloadAll)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                showOperationFailed(e)
            }
        }

        refreshMode()
        uiState.sort = uiStore.proxySort
        uiState.excludeNotSelectable = uiStore.proxyExcludeNotSelectable
        uiState.favorites = uiStore.favoriteProxies
        uiState.lastTestAt = uiStore.proxyLastTestAt
        uiState.testSourceUrl = uiStore.testSourceUrl

        reloadNames()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ProfileLoaded -> {
                            // A profile reload can clear the Session
                            // override / change the config mode, so
                            // re-read the effective mode too (1.7.37).
                            refreshMode()

                            runCatching {
                                val newNames = withClash {
                                    queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                                }

                                if (newNames != names) {
                                    reloadNames()
                                }
                            }.onFailure { e ->
                                if (e is CancellationException) throw e
                                showOperationFailed(e)
                            }
                        }
                        else -> Unit
                    }
                }
                uiActions.onReceive {
                    runCatching {
                    when (it) {
                        is Action.SetSort -> {
                            uiStore.proxySort = it.sort

                            uiState.sort = it.sort

                            uiRequests.trySend(ProxyDesign.Request.ReloadAll)
                        }
                        is Action.SetExcludeNotSelectable -> {
                            uiStore.proxyExcludeNotSelectable = it.exclude

                            uiState.excludeNotSelectable = it.exclude

                            reloadNames()
                        }
                        is Action.SetTestSource -> {
                            uiStore.testSourceUrl = it.url

                            uiState.testSourceUrl = it.url
                        }
                        is Action.ToggleFavorite -> {
                            val key = "${it.group}|${it.node}"
                            val updated = uiState.favorites.toMutableSet().apply {
                                if (!add(key)) remove(key)
                            }

                            uiStore.favoriteProxies = updated
                            uiState.favorites = updated
                        }
                        is Action.TestNode -> {
                            val key = "${it.group}|${it.node}"

                            if (key !in uiState.testingNodes) {
                                val index = names.indexOf(it.group)

                                if (index >= 0) {
                                    uiState.testingNodes = uiState.testingNodes + key

                                    launch {
                                        // Single-node delay test: only
                                        // this proxy is probed (the
                                        // native equivalent of
                                        // /proxies/{name}/delay); the
                                        // group then reloads to read
                                        // its new delay back. Every
                                        // other node keeps its last
                                        // result and stays idle.
                                        runCatching {
                                            withClash {
                                                healthCheckProxy(
                                                    it.node,
                                                    TestSource.effectiveUrl(uiStore.testSourceUrl),
                                                )
                                            }

                                            completedTestNodes += key

                                            markTestFinished()

                                            uiRequests.send(ProxyDesign.Request.Reload(index))
                                        }.onFailure { e ->
                                            uiState.testingNodes =
                                                uiState.testingNodes - key
                                            completedTestNodes.remove(key)
                                            if (e is CancellationException) throw e
                                            showOperationFailed(e)
                                        }
                                    }
                                }
                            }
                        }
                        is Action.PickFastest -> {
                            val index = names.indexOf(it.group)
                            val groupState = uiState.groups.getOrNull(index)

                            // Only Selector groups can be switched,
                            // and a group test already in flight is
                            // never doubled. The reload that follows
                            // the health check settles the pick (see
                            // the Reload handler).
                            if (groupState != null && groupState.selectable &&
                                !groupState.urlTesting
                            ) {
                                groupState.urlTesting = true
                                pendingTestGroups += groupState.name
                                pendingPickFastest += groupState.name
                                uiState.testingNodes = uiState.testingNodes +
                                    groupState.proxies.map { p ->
                                        "${groupState.name}|${p.name}"
                                    }

                                launch {
                                    runCatching {
                                        withClash {
                                            healthCheck(
                                                groupState.name,
                                                TestSource.effectiveUrl(uiStore.testSourceUrl),
                                            )
                                        }

                                        markTestFinished()

                                        uiRequests.send(
                                            ProxyDesign.Request.Reload(index),
                                        )
                                    }.onFailure { e ->
                                        // Reset the testing state; no
                                        // reload will settle it now.
                                        groupState.urlTesting = false
                                        pendingTestGroups.remove(groupState.name)
                                        pendingPickFastest.remove(groupState.name)
                                        val prefix = "${groupState.name}|"
                                        uiState.testingNodes =
                                            uiState.testingNodes.filterNot { key ->
                                                key.startsWith(prefix)
                                            }.toSet()
                                        if (e is CancellationException) throw e
                                        showOperationFailed(e)
                                    }
                                }
                            }
                        }
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }
                }
                uiRequests.onReceive {
                    when (it) {
                        ProxyDesign.Request.ReLaunch -> {
                            reloadNames()
                        }
                        ProxyDesign.Request.ReloadAll -> {
                            names.indices.forEach { idx ->
                                uiRequests.trySend(ProxyDesign.Request.Reload(idx))
                            }
                        }
                        is ProxyDesign.Request.Reload -> {
                            val index = it.index

                            if (index in names.indices) {
                                val groupName = names[index]
                                launch {
                                    runCatching {
                                    val group = reloadLock.withPermit {
                                        withClash {
                                            queryProxyGroup(groupName, uiStore.proxySort)
                                        }
                                    }

                                    uiState.groups.getOrNull(index)?.apply {
                                        type = group.type
                                        now = group.now
                                        proxies = group.proxies
                                        selectable = group.type == "Selector"
                                        loaded = true
                                        urlTesting = false

                                        // Settle finished tests into
                                        // the tested set so a 65535
                                        // delay reads as "timeout", not
                                        // "not tested". A group test
                                        // settles every testing node of
                                        // the group; single-node tests
                                        // settle only their own node.
                                        val prefix = "$name|"
                                        val finished = if (name in pendingTestGroups) {
                                            pendingTestGroups.remove(name)

                                            uiState.testingNodes
                                                .filter { key -> key.startsWith(prefix) }
                                        } else {
                                            uiState.testingNodes
                                                .filter { key ->
                                                    key.startsWith(prefix) &&
                                                        key in completedTestNodes
                                                }
                                        }

                                        if (finished.isNotEmpty()) {
                                            uiState.testingNodes =
                                                uiState.testingNodes - finished
                                            uiState.testedNodes =
                                                uiState.testedNodes + finished
                                            completedTestNodes
                                                .removeAll(finished.toSet())
                                        }
                                    }

                                    // "Pick fastest" settle (1.4.1):
                                    // the group's fresh delays just
                                    // landed — select the lowest one.
                                    // Timed-out nodes (delay sentinel)
                                    // never count; plain nodes win
                                    // over subgroups, which are only
                                    // picked when a group holds
                                    // nothing else.
                                    if (groupName in pendingPickFastest) {
                                        pendingPickFastest.remove(groupName)

                                        val loaded =
                                            uiState.groups.getOrNull(index)
                                        val tested = loaded?.proxies.orEmpty()
                                            .filter { it.delay in 1..65534 }
                                        val best = tested
                                            .filter { !it.isGroup }
                                            .ifEmpty { tested }
                                            .minByOrNull { it.delay }

                                        if (loaded != null) {
                                            if (best != null) {
                                                withClash {
                                                    patchSelector(
                                                        loaded.name,
                                                        best.name,
                                                    )
                                                }
                                                loaded.now = best.name

                                                com.tuxundl.android.util.Haptics
                                                    .buzz(
                                                        this@ProxyActivity,
                                                        uiStore,
                                                        com.tuxundl.android.util
                                                            .Haptics.Kind.Tap,
                                                    )

                                                uiState.snackbarHostState
                                                    .showSnackbar(
                                                        message = getString(
                                                            R.string
                                                                .proxy_fastest_picked,
                                                            best.name,
                                                            best.delay,
                                                        ),
                                                        duration =
                                                            SnackbarDuration.Short,
                                                    )
                                            } else {
                                                uiState.snackbarHostState
                                                    .showSnackbar(
                                                        message = getString(
                                                            R.string
                                                                .proxy_fastest_none,
                                                        ),
                                                        duration =
                                                            SnackbarDuration.Short,
                                                    )
                                            }
                                        }
                                    }
                                    }.onFailure { e ->
                                        // Reset testing/selection state;
                                        // the old group data stays.
                                        uiState.groups.getOrNull(index)?.apply {
                                            urlTesting = false
                                        }
                                        pendingTestGroups.remove(groupName)
                                        pendingPickFastest.remove(groupName)
                                        val prefix = "$groupName|"
                                        uiState.testingNodes =
                                            uiState.testingNodes.filterNot { key ->
                                                key.startsWith(prefix)
                                            }.toSet()
                                        if (e is CancellationException) throw e
                                        showOperationFailed(e)
                                    }
                                }
                            }
                        }
                        is ProxyDesign.Request.Select -> {
                            val groupName = names.getOrNull(it.index) ?: return@onReceive
                            // #73: only move the selected marker when
                            // the core accepted the switch.
                            runCatching {
                                withClash {
                                    patchSelector(groupName, it.name)
                                }

                                uiState.groups.getOrNull(it.index)?.now = it.name

                                com.tuxundl.android.util.Haptics.buzz(
                                    this@ProxyActivity,
                                    uiStore,
                                    com.tuxundl.android.util.Haptics.Kind.Tap,
                                )
                            }.onFailure { e ->
                                if (e is CancellationException) throw e
                                showOperationFailed(e)
                            }
                        }
                        is ProxyDesign.Request.UrlTest -> {
                            val index = it.index
                            val groupName = names.getOrNull(index) ?: return@onReceive

                            // Mark every node of the group as testing so
                            // rows show "testing" instead of stale delays
                            // while the health check runs.
                            uiState.groups.getOrNull(index)?.let { group ->
                                group.urlTesting = true
                                pendingTestGroups += group.name
                                uiState.testingNodes = uiState.testingNodes +
                                    group.proxies.map { "${group.name}|${it.name}" }
                            }

                            launch {
                                runCatching {
                                    withClash {
                                        healthCheck(
                                            groupName,
                                            TestSource.effectiveUrl(uiStore.testSourceUrl),
                                        )
                                    }

                                    markTestFinished()

                                    uiRequests.send(ProxyDesign.Request.Reload(index))

                                    com.tuxundl.android.util.Haptics.buzz(
                                        this@ProxyActivity,
                                        uiStore,
                                        com.tuxundl.android.util.Haptics.Kind.Success,
                                    )
                                }.onFailure { e ->
                                    uiState.groups.getOrNull(index)?.apply {
                                        urlTesting = false
                                    }
                                    pendingTestGroups.remove(groupName)
                                    val prefix = "$groupName|"
                                    uiState.testingNodes =
                                        uiState.testingNodes.filterNot { key ->
                                            key.startsWith(prefix)
                                        }.toSet()
                                    if (e is CancellationException) throw e
                                    showOperationFailed(e)
                                }
                            }
                        }
                        is ProxyDesign.Request.PatchMode -> {
                            // #73: keep the old mode on failure; the
                            // tips snackbar only follows success.
                            runCatching {
                                withClash {
                                    val o = queryOverride(Clash.OverrideSlot.Session)

                                    o.mode = it.mode

                                    patchOverride(Clash.OverrideSlot.Session, o)
                                }

                                if (it.mode != null) {
                                    uiState.mode = it.mode
                                    uiState.modeOverrideSet = true
                                } else {
                                    // "Do not modify": the override is
                                    // cleared, so fall back to the
                                    // effective mode instead of
                                    // showing no selection (1.7.37).
                                    refreshMode()
                                }

                                launch {
                                    uiState.snackbarHostState.showSnackbar(
                                        message = getString(DesignR.string.mode_switch_tips),
                                        duration = SnackbarDuration.Short,
                                    )
                                }
                            }.onFailure { e ->
                                if (e is CancellationException) throw e
                                showOperationFailed(e)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStopped(cause: String?) {
        super.onStopped(cause)

        // BaseActivity shows stop causes through the Design toast, which the
        // Compose proxy screen no longer has; surface it as a snackbar instead.
        if (cause != null && activityStarted) {
            launch {
                uiState.snackbarHostState.showSnackbar(message = cause)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    ProxyScreen(
                        state = uiState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onSortChange = { sort -> uiActions.trySend(Action.SetSort(sort)) },
                        onExcludeNotSelectableChange = { exclude ->
                            uiActions.trySend(Action.SetExcludeNotSelectable(exclude))
                        },
                        onExpandedGroupChange = { name -> uiStore.proxyLastGroup = name },
                        onToggleFavorite = { group, node ->
                            uiActions.trySend(Action.ToggleFavorite(group, node))
                        },
                        onTestNode = { group, node ->
                            uiActions.trySend(Action.TestNode(group, node))
                        },
                        onPickFastest = { group ->
                            uiActions.trySend(Action.PickFastest(group))
                        },
                        onTestSourceChange = { url ->
                            uiActions.trySend(Action.SetTestSource(url))
                        },
                        onOpenRules = { startActivity(RulesActivity::class.intent) },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
