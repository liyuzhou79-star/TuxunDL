package com.tuxundl.windows

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

// Palette duplicated from Main.kt for now; the pages consolidate into
// a shared theme file as they grow.
private val Indigo get() = ThemeState.accent
private val PanelDark = Color(0xFF1E1E2A)
private val TextDim = Color(0xFF9A9AB0)
private val StarGold = Color(0xFFFFB84D)

// Delay tiers for the node list: green under 100 ms, yellow up to
// 300 ms, red beyond that and for timeouts.
private val DelayGood = Color(0xFF4ADE80)
private val DelayMid = Color(0xFFFACC15)
private val DelayBad = Color(0xFFFF6B6B)

private data class ProxyGroup(
    val name: String,
    val now: String?,
    val members: List<String>,
)

// #87: Relay groups are real selectable groups too; without it
// they never showed on this page.
private val GROUP_TYPES =
    setOf("Selector", "Fallback", "URLTest", "LoadBalance", "Relay")

/**
 * One delay-test result with when it was measured (#48). Entries
 * older than [DELAY_TTL_MS] count as untested again, so a same-named
 * node from another subscription never shows a stale number.
 * Expiry is judged when the page recomposes (refresh, clicks), not
 * by a timer.
 */
private data class DelayEntry(val valueMs: Long?, val atMs: Long)

private const val DELAY_TTL_MS = 10 * 60 * 1000L

/**
 * #86: copy [text] via the AWT system clipboard. Returns false
 * instead of throwing when the clipboard is unavailable
 * (headless, owned by another app, ...), so the caller can say
 * so honestly. Kept file-local on purpose: the subscription
 * page carries its own copy (file-set isolation over sharing).
 */
private fun copyToClipboard(text: String): Boolean = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard
        .setContents(StringSelection(text), null)
    true
}.getOrDefault(false)

/** Collapse-state key for the starred-nodes section (not a real group). */
private const val FAVORITES_SECTION = "\u0000favorites"

/**
 * Node page: proxy groups and their nodes from the running core.
 * Tap a node to select it in its group; the delay label on the right
 * runs a fresh delay test for that node.
 */
@Composable
internal fun NodesPage(
    searchFocusRequester: FocusRequester = FocusRequester(),
) {
    val scope = rememberCoroutineScope()
    var groups by remember { mutableStateOf<List<ProxyGroup>>(emptyList()) }
    var delays by remember { mutableStateOf<Map<String, DelayEntry>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) }
    // #51: last refresh came back empty because the core did not
    // answer (api.lastError set), not because there are no groups.
    var coreError by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sortByDelay by remember { mutableStateOf(false) }
    var testingAll by remember { mutableStateOf(false) }
    var pickingFastest by remember { mutableStateOf<String?>(null) }
    // #50: test-all and pick-fastest share one speed-test job slot,
    // so they can never write delays concurrently.
    var speedJob by remember { mutableStateOf<Job?>(null) }
    // #47: per-group switch job plus the node it is switching to.
    val switchJobs = remember { mutableMapOf<String, Job>() }
    var switchingTargets by remember {
        mutableStateOf<Map<String, String>>(emptyMap())
    }
    var switchError by remember { mutableStateOf<String?>(null) }
    // #86/#89: short-lived page notice (copy result, pick-fastest
    // finding nothing), shown in the same spot/style as
    // switchError and cleared after a couple of seconds. The
    // sequence restarts the timer on every new notice.
    var pageNotice by remember { mutableStateOf<String?>(null) }
    var pageNoticeOk by remember { mutableStateOf(true) }
    var pageNoticeSeq by remember { mutableStateOf(0) }

    fun showNotice(text: String, ok: Boolean) {
        pageNotice = text
        pageNoticeOk = ok
        pageNoticeSeq++
    }

    fun copyNodeName(node: String) {
        if (copyToClipboard(node)) {
            showNotice("已复制节点名：$node", ok = true)
        } else {
            showNotice("复制失败，剪贴板不可用", ok = false)
        }
    }
    // #49: nodes with a single test in flight, and a per-node
    // sequence so only the latest test's result is adopted.
    var testingNodes by remember { mutableStateOf<Set<String>>(emptySet()) }
    val testSeq = remember { mutableMapOf<String, Int>() }
    var favorites by remember { mutableStateOf(SettingsStore.favoriteNodes()) }
    // Sections folded away on this page, by group name (plus
    // FAVORITES_SECTION for the starred list). Everything starts
    // expanded, exactly how the page behaved before folding existed.
    var collapsedSections by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun toggleSection(key: String) {
        collapsedSections = if (key in collapsedSections) {
            collapsedSections - key
        } else {
            collapsedSections + key
        }
    }
    // When the most recent speed test finished (any kind: single
    // node, test-all, pick-fastest); shown under the toolbar.
    var lastTestAt by remember { mutableStateOf<Long?>(null) }

    fun markTested() {
        lastTestAt = System.currentTimeMillis()
        if (SettingsStore.autoSortAfterTest()) sortByDelay = true
    }

    fun toggleFavorite(node: String) {
        val updated = if (node in favorites) {
            favorites - node
        } else {
            favorites + node
        }
        // #101: adding past the cap prunes absent-from-current-list
        // names first instead of silently dropping the oldest
        // visible favorite; the user is told it happened.
        val currentNames = groups.flatMap { it.members }.toSet()
        favorites = if (currentNames.isNotEmpty()) {
            SettingsStore.pruneFavoriteNodes(updated, currentNames)
        } else {
            updated
        }
        if (favorites.size < updated.size) {
            showNotice(
                "收藏已超过 ${SettingsStore.MAX_FAVORITE_NODES} 个上限，" +
                    "已自动清理最早／失效的收藏",
                ok = true,
            )
        }
        SettingsStore.setFavoriteNodes(favorites)
    }

    // #48: a delay counts only while it is fresh; expired entries
    // display and sort as untested.
    fun freshEntry(node: String): DelayEntry? = delays[node]?.takeIf {
        System.currentTimeMillis() - it.atMs < DELAY_TTL_MS
    }

    fun freshDelay(node: String): Long? = freshEntry(node)?.valueMs

    fun refresh() {
        val api = CoreBridge.api ?: return
        scope.launch {
            // #52: safe casts only (a dirty entry such as now: null
            // or a non-string member is skipped, never thrown), and
            // the whole parse is guarded so a failure lands in the
            // #51 error state instead of killing the refresh.
            val parsed = runCatching {
                api.proxies().entries
                    .mapNotNull { (name, obj) ->
                        val type = (obj["type"] as? JsonPrimitive)
                            ?.contentOrNull
                        if (type !in GROUP_TYPES) return@mapNotNull null
                        val members = (obj["all"] as? JsonArray)
                            ?.mapNotNull {
                                (it as? JsonPrimitive)?.contentOrNull
                            }
                            ?: return@mapNotNull null
                        ProxyGroup(
                            name = name,
                            now = (obj["now"] as? JsonPrimitive)
                                ?.contentOrNull,
                            members = members,
                        )
                    }
                    // GLOBAL first, then the rest in core order.
                    .sortedBy { if (it.name == "GLOBAL") 0 else 1 }
            }
            val result = parsed.getOrNull()
            if (result != null) {
                groups = result
                // #101: a successfully loaded, non-empty node list is
                // the one moment stale favorites can be told apart
                // from current ones — but only over the cap, so
                // switching subscriptions never clears another
                // subscription's favorites. An empty result (core
                // down / empty config) prunes nothing.
                if (result.isNotEmpty()) {
                    favorites = SettingsStore.pruneFavoriteNodes(
                        favorites,
                        result.flatMap { it.members }.toSet(),
                    )
                }
                // #51: empty + core error means "core not
                // answering"; empty alone is a genuinely empty
                // config.
                coreError = result.isEmpty() && api.lastError != null
            } else {
                if (parsed.exceptionOrNull() is CancellationException) {
                    throw parsed.exceptionOrNull()!!
                }
                coreError = true
            }
            loaded = true
        }
    }

    /**
     * #47: switch [groupName] to [node]. One job per group: a new
     * click cancels the previous switch and waits for it to settle
     * before sending, so the last click wins even though the
     * blocking HTTP send itself cannot be interrupted. Clicking the
     * node already being switched to is disabled at the row; a
     * different node stays clickable precisely so it can supersede.
     */
    fun selectNode(groupName: String, node: String) {
        val api = CoreBridge.api ?: return
        val previous = switchJobs[groupName]
        previous?.cancel()
        switchError = null
        switchingTargets = switchingTargets + (groupName to node)
        val job = scope.launch {
            try {
                previous?.join()
                ensureActive()
                if (api.selectProxy(groupName, node)) {
                    refresh()
                } else {
                    switchError = "切换失败，请重试"
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (switchJobs[groupName] == coroutineContext[Job]) {
                    switchJobs.remove(groupName)
                    switchingTargets = switchingTargets - groupName
                }
            }
        }
        switchJobs[groupName] = job
    }

    /** #49: one delay test for [node], latest result only. */
    fun testNode(node: String) {
        if (testingAll || node in testingNodes) return
        val api = CoreBridge.api ?: return
        val seq = (testSeq[node] ?: 0) + 1
        testSeq[node] = seq
        testingNodes = testingNodes + node
        scope.launch {
            try {
                val result = api.delay(node)
                if (testSeq[node] == seq) {
                    delays = delays + (
                        node to DelayEntry(
                            result,
                            System.currentTimeMillis(),
                        )
                        )
                    markTested()
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (testSeq[node] == seq) {
                    testingNodes = testingNodes - node
                }
            }
        }
    }

    /**
     * #50: test every group in turn under the shared [speedJob].
     * Single tests and pick-fastest are disabled meanwhile; the
     * cancel button cancels this job. Cancelling keeps the groups
     * already measured but does not trigger the auto-sort — that
     * only fires when the whole run completes. Cancellation takes
     * effect between groups: a group call already sent to the core
     * finishes (or times out) first, and its result is dropped.
     */
    fun startTestAll() {
        if (speedJob != null) return
        val api = CoreBridge.api ?: return
        val snapshot = groups
        testingAll = true
        val job = scope.launch {
            try {
                // One core call per group; nodes the core does not
                // report count as failed.
                for (group in snapshot) {
                    ensureActive()
                    val result = api.groupDelay(group.name)
                    ensureActive()
                    val now = System.currentTimeMillis()
                    delays = delays + group.members.associateWith {
                        DelayEntry(result[it], now)
                    }
                }
                markTested()
            } catch (e: CancellationException) {
                throw e
            } finally {
                testingAll = false
                if (speedJob == coroutineContext[Job]) speedJob = null
            }
        }
        speedJob = job
    }

    LaunchedEffect(Unit) { refresh() }

    LaunchedEffect(pageNoticeSeq) {
        if (pageNoticeSeq > 0) {
            delay(2000)
            pageNotice = null
        }
    }

    if (CoreBridge.api == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "核心还没启动，先到首页点连接",
                color = TextDim,
                fontSize = 16.sp,
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "节点",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "全部展开",
                    color = Indigo,
                    fontSize = 15.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { collapsedSections = emptySet() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Text(
                    text = "全部折叠",
                    color = Indigo,
                    fontSize = 15.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            collapsedSections =
                                groups.map { it.name }.toSet() +
                                    FAVORITES_SECTION
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Text(
                    text = if (testingAll) "测速中…" else "全部测速",
                    color = if (speedJob != null) TextDim else Indigo,
                    fontSize = 15.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = speedJob == null) {
                            startTestAll()
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                if (testingAll) {
                    Text(
                        text = "取消",
                        color = DelayBad,
                        fontSize = 15.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { speedJob?.cancel() }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Text(
                    text = "刷新",
                    color = Indigo,
                    fontSize = 15.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { refresh() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索节点", color = TextDim, fontSize = 14.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f).focusRequester(searchFocusRequester),
            )
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(
                text = "按延迟排序",
                color = if (sortByDelay) Color.White else TextDim,
                fontSize = 14.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (sortByDelay) Indigo else PanelDark)
                    .clickable { sortByDelay = !sortByDelay }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        Spacer(Modifier.height(16.dp))

        if (lastTestAt != null) {
            val timeText = java.time.Instant.ofEpochMilli(lastTestAt!!)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalTime()
                .format(
                    java.time.format.DateTimeFormatter
                        .ofPattern("HH:mm:ss"),
                )
            Text(
                text = "上次测速 $timeText",
                color = TextDim,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
        }

        if (switchError != null) {
            Text(
                text = switchError!!,
                color = DelayBad,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
        }

        if (pageNotice != null) {
            Text(
                text = pageNotice!!,
                color = if (pageNoticeOk) DelayGood else DelayBad,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
        }

        if (loaded && groups.isEmpty()) {
            if (coreError) {
                // #51: the core did not answer; do not blame the
                // subscription config.
                Column {
                    Text(
                        text = "核心无响应，请检查连接",
                        color = DelayBad,
                        fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "重试",
                        color = Indigo,
                        fontSize = 15.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { refresh() }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                Text(
                    text = "当前配置里没有可选的节点组",
                    color = TextDim,
                    fontSize = 15.sp,
                )
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            // Starred nodes gathered into one group on top. A node is
            // selected through the first group that contains it; the
            // search filter and delay sort apply here just like in
            // the regular groups below.
            val favoriteHome = groups
                .flatMap { group -> group.members.map { it to group } }
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.first() }
            val displayFavorites = favorites
                .filter { it in favoriteHome }
                .filter {
                    query.isBlank() ||
                        it.contains(query, ignoreCase = true)
                }
                .let { list ->
                    if (sortByDelay) {
                        list.sortedBy { freshDelay(it) ?: Long.MAX_VALUE }
                    } else {
                        list.sorted()
                    }
                }
            if (displayFavorites.isNotEmpty()) {
                item {
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { toggleSection(FAVORITES_SECTION) }
                                .padding(vertical = 4.dp),
                        ) {
                            Text(
                                text = "★ 收藏",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (FAVORITES_SECTION in collapsedSections) {
                                    "▸"
                                } else {
                                    "▾"
                                },
                                color = TextDim,
                                fontSize = 14.sp,
                            )
                        }
                        // Folded away: render no rows (the header
                        // above stays, with its ▸ marker).
                        val visibleFavorites =
                            if (FAVORITES_SECTION in collapsedSections) {
                                emptyList()
                            } else {
                                displayFavorites
                            }
                        if (visibleFavorites.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                        }
                        visibleFavorites.forEach { node ->
                            val home = favoriteHome.getValue(node)
                            NodeRow(
                                name = node,
                                selected = node == home.now,
                                delayMs = freshDelay(node),
                                tested = freshEntry(node) != null,
                                favorite = true,
                                testing = node in testingNodes,
                                selectEnabled =
                                    switchingTargets[home.name] != node,
                                testEnabled = !testingAll &&
                                    node !in testingNodes,
                                onToggleFavorite = { toggleFavorite(node) },
                                onCopy = { copyNodeName(node) },
                                onSelect = { selectNode(home.name, node) },
                                onTest = { testNode(node) },
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                }
            }
            items(groups) { group ->
                // Search filters members (a group-name match keeps the
                // whole group); delay sort floats the fastest tested
                // nodes up and leaves untested ones at the bottom.
                val displayMembers = group.members
                    .filter {
                        query.isBlank() ||
                            it.contains(query, ignoreCase = true) ||
                            group.name.contains(query, ignoreCase = true)
                    }
                    .let { list ->
                        if (sortByDelay) {
                            list.sortedBy { member ->
                                freshDelay(member) ?: Long.MAX_VALUE
                            }
                        } else {
                            list
                        }
                    }
                if (displayMembers.isEmpty()) return@items
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = group.name,
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { toggleSection(group.name) }
                                .padding(vertical = 4.dp),
                        )
                        Text(
                            text = if (pickingFastest == group.name) {
                                "测速中…"
                            } else {
                                "选最快"
                            },
                            color = if (speedJob == null) {
                                Indigo
                            } else {
                                TextDim
                            },
                            fontSize = 14.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                // #50: disabled while the shared
                                // speed job (test-all) runs.
                                .clickable(enabled = speedJob == null) {
                                    val api = CoreBridge.api
                                        ?: return@clickable
                                    pickingFastest = group.name
                                    val job = scope.launch {
                                        try {
                                            // One group test, then jump
                                            // straight to the fastest
                                            // node that answered; nodes
                                            // the core does not report
                                            // are skipped. The switch
                                            // itself goes through the
                                            // per-group job (#47).
                                            val result =
                                                api.groupDelay(group.name)
                                            val now =
                                                System.currentTimeMillis()
                                            delays = delays +
                                                group.members
                                                    .associateWith {
                                                        DelayEntry(
                                                            result[it],
                                                            now,
                                                        )
                                                    }
                                            val best = group.members
                                                .mapNotNull { member ->
                                                    result[member]?.let {
                                                        member to it
                                                    }
                                                }
                                                .minByOrNull { it.second }
                                            if (best != null) {
                                                selectNode(
                                                    group.name,
                                                    best.first,
                                                )
                                            } else {
                                                // #89: nothing in
                                                // this group answered;
                                                // say so instead of
                                                // silently keeping
                                                // the old node.
                                                showNotice(
                                                    "「${group.name}」里" +
                                                        "没有测通的节点，" +
                                                        "未切换",
                                                    ok = false,
                                                )
                                            }
                                            markTested()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } finally {
                                            pickingFastest = null
                                            if (speedJob ==
                                                coroutineContext[Job]
                                            ) {
                                                speedJob = null
                                            }
                                        }
                                    }
                                    speedJob = job
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                        Text(
                            text = if (group.name in collapsedSections) {
                                "▸"
                            } else {
                                "▾"
                            },
                            color = TextDim,
                            fontSize = 14.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { toggleSection(group.name) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                    // Folded away: render no member rows (the header
                    // above stays, with its ▸ marker).
                    val visibleMembers =
                        if (group.name in collapsedSections) {
                            emptyList()
                        } else {
                            displayMembers
                        }
                    if (visibleMembers.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                    }
                    visibleMembers.forEach { node ->
                        NodeRow(
                            name = node,
                            selected = node == group.now,
                            delayMs = freshDelay(node),
                            tested = freshEntry(node) != null,
                            favorite = node in favorites,
                            testing = node in testingNodes,
                            selectEnabled =
                                switchingTargets[group.name] != node,
                            testEnabled = !testingAll &&
                                node !in testingNodes,
                            onToggleFavorite = { toggleFavorite(node) },
                            onCopy = { copyNodeName(node) },
                            onSelect = { selectNode(group.name, node) },
                            onTest = { testNode(node) },
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeRow(
    name: String,
    selected: Boolean,
    delayMs: Long?,
    tested: Boolean,
    favorite: Boolean,
    testing: Boolean,
    selectEnabled: Boolean,
    testEnabled: Boolean,
    onToggleFavorite: () -> Unit,
    onCopy: () -> Unit,
    onSelect: () -> Unit,
    onTest: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Indigo else PanelDark)
            .clickable(enabled = selectEnabled) { onSelect() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            color = Color.White,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (favorite) "★" else "☆",
            color = if (favorite) StarGold else TextDim,
            fontSize = 15.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onToggleFavorite() }
                .padding(horizontal = 6.dp, vertical = 4.dp),
        )
        // #86: copy the node name; feedback shows as the page
        // notice above the list.
        Text(
            text = "复制",
            color = if (selected) Color.White else TextDim,
            fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onCopy() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        Text(
            text = when {
                testing -> "测速中…"
                !tested -> "测速"
                delayMs == null -> "超时 · 再测"
                else -> "$delayMs ms"
            },
            color = when {
                testing -> if (selected) Color.White else TextDim
                !testEnabled -> TextDim
                !tested -> if (selected) Color.White else TextDim
                delayMs == null -> DelayBad
                delayMs < 100 -> DelayGood
                delayMs <= 300 -> DelayMid
                else -> DelayBad
            },
            fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = testEnabled) { onTest() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
