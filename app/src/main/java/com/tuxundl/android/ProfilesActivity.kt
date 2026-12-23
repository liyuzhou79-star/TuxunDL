package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.common.util.ticker
import com.tuxundl.android.design.ProfilesDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.ui.ProfilesScreen
import com.tuxundl.android.ui.ProfilesUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.SubscriptionTrafficStore
import com.tuxundl.android.util.UpdateAllTracker
import com.tuxundl.android.util.fetchNeedsOfflineDialog
import com.tuxundl.android.util.fetchWaitingUuids
import com.tuxundl.android.util.grantFetchDirectOnce
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.*
import java.util.concurrent.TimeUnit
import com.tuxundl.android.design.R

class ProfilesActivity : BaseActivity<ProfilesDesign>() {
    private val uiState = ProfilesUiState()
    private val uiRequests = Channel<ProfilesDesign.Request>(Channel.UNLIMITED)

    /**
     * "Update all" batch tracking (1.3.5, extracted into a reusable
     * tracker in 1.4.1): while a batch is running, the per-profile
     * callbacks feed the tracker instead of popping an individual
     * snackbar for every profile; when the last one lands, a single
     * summary is shown.
     */
    private val updateAllTracker = UpdateAllTracker { succeeded, failedNames, pruneMessages ->
        launch {
            var message = if (failedNames.isEmpty()) {
                getString(R.string.toast_update_all_done, succeeded)
            } else {
                getString(
                    R.string.toast_update_all_summary,
                    succeeded,
                    failedNames.size,
                    failedNames.joinToString(", "),
                )
            }
            // 1.7.50: skipped-node summaries ride along in the
            // batch summary instead of popping per profile.
            if (pruneMessages.isNotEmpty()) {
                message += "\n" + pruneMessages.joinToString("\n")
            }
            uiState.snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long,
            )
        }
    }

    /**
     * Fetch held back by the offline fetch-via-proxy dialog
     * (1.7.22): the uuids a direct-once grant would cover, and
     * the update to run if the user picks it.
     */
    private var pendingFetchUuids: List<UUID> = emptyList()
    private var pendingFetchAction: (suspend () -> Unit)? = null

    // #73: one failure surface for the event loop and its child
    // launches; the snackbar itself runs in a child coroutine so
    // it never blocks select.
    private fun showOperationFailed(e: Throwable) {
        launch {
            uiState.snackbarHostState.showSnackbar(
                message = getString(
                    com.tuxundl.android.R.string.operation_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                duration = SnackbarDuration.Long,
            )
        }
    }

    override suspend fun main() {
        val ticker = ticker(TimeUnit.MINUTES.toMillis(1))

        fetch()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileChanged,
                        Event.ClashStart -> {
                            fetch()
                        }
                        else -> Unit
                    }
                }
                uiRequests.onReceive {
                    // #73: delete/activate/duplicate/update failures
                    // toast here instead of crashing the loop.
                    runCatching {
                    when (it) {
                        ProfilesDesign.Request.Create ->
                            startActivity(NewProfileActivity::class.intent)
                        ProfilesDesign.Request.UpdateAll ->
                            handleUpdateAll()
                        is ProfilesDesign.Request.Update ->
                            handleUpdate(it.profile)
                        is ProfilesDesign.Request.Delete -> {
                            val uuid = it.profile.uuid
                            val wasActive = it.profile.active
                            // #112: deleting the active profile now
                            // switches to another imported one (or
                            // clears the selection) in the service;
                            // tell the user which, judged from the
                            // list on screen.
                            val hasOtherImported = uiState.profiles.any {
                                p -> p.uuid != uuid && p.imported
                            }
                            withProfile { delete(uuid) }
                            // Drop the deleted profile's traffic
                            // snapshots too (1.7.30).
                            launch(Dispatchers.IO) {
                                SubscriptionTrafficStore.delete(
                                    this@ProfilesActivity,
                                    uuid,
                                )
                            }
                            if (wasActive) {
                                launch {
                                    uiState.snackbarHostState.showSnackbar(
                                        message = getString(
                                            if (hasOtherImported) {
                                                R.string.toast_active_profile_deleted_switched
                                            } else {
                                                R.string.toast_active_profile_deleted_none
                                            }
                                        ),
                                        duration = SnackbarDuration.Long,
                                    )
                                }
                            }
                        }
                        is ProfilesDesign.Request.Edit ->
                            startActivity(PropertiesActivity::class.intent.setUUID(it.profile.uuid))
                        is ProfilesDesign.Request.Active -> {
                            withProfile {
                                if (it.profile.imported)
                                    setActive(it.profile)
                                else
                                    requestSave(it.profile)
                            }
                        }
                        is ProfilesDesign.Request.Duplicate -> {
                            val uuid = withProfile { clone(it.profile.uuid) }

                            startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                        }
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        // A failed update-all must not leave the
                        // button spinning (see #74); other failures
                        // must not clear a running batch's spinner.
                        if (it == ProfilesDesign.Request.UpdateAll) {
                            uiState.allUpdating = false
                        }
                        showOperationFailed(e)
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        uiState.now = System.currentTimeMillis()
                    }
                }
            }
        }
    }

    private suspend fun fetch() {
        // #73: keep the old list when the profile service fails.
        runCatching {
            val profiles = withProfile {
                val profiles = queryAll()

                uiState.profiles = profiles
                uiState.updatable = profiles.any { it.imported && it.type != Profile.Type.File }
                uiState.pinnedUuids = uiStore.pinnedProfiles

                profiles
            }
            // Snapshot today's subscription traffic for the
            // trend chart (1.7.30). Only on a successful fetch:
            // a failure keeps the old list and records nothing.
            // The store swallows its own errors.
            launch(Dispatchers.IO) {
                SubscriptionTrafficStore.record(this@ProfilesActivity, profiles)
            }
            uiState.waitingUuids = fetchWaitingUuids()
        }.onFailure { e ->
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }
    }

    /**
     * Manual update entry points (1.7.22): with fetch-via-proxy
     * on and the proxy offline, the dialog decides first —
     * connect (update cancelled) or direct exactly once. One
     * dialog covers a whole update-all batch.
     */
    private suspend fun handleUpdate(profile: Profile) {
        if (fetchNeedsOfflineDialog(profile.source, clashRunning)) {
            pendingFetchUuids = listOf(profile.uuid)
            pendingFetchAction = { executeUpdate(profile) }
            uiState.showFetchOfflineDialog = true
        } else {
            executeUpdate(profile)
        }
    }

    private suspend fun executeUpdate(profile: Profile) {
        uiState.updatingUuids = uiState.updatingUuids + profile.uuid
        // #73: if queueing the update fails no completion callback
        // will ever clear the spinner, so clear it here.
        runCatching {
            withProfile { update(profile.uuid) }
        }.onFailure { e ->
            uiState.updatingUuids = uiState.updatingUuids - profile.uuid
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }
    }

    private suspend fun handleUpdateAll() {
        val targets = runCatching {
            withProfile {
                queryAll().filter { p -> p.imported && p.type != Profile.Type.File }
            }
        }.onFailure { e ->
            uiState.allUpdating = false
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }.getOrNull() ?: return

        if (targets.any { fetchNeedsOfflineDialog(it.source, clashRunning) }) {
            pendingFetchUuids = targets.map { it.uuid }
            pendingFetchAction = { executeUpdateAll(targets) }
            uiState.showFetchOfflineDialog = true
        } else {
            executeUpdateAll(targets)
        }
    }

    private suspend fun executeUpdateAll(targets: List<Profile>) {
        if (targets.isEmpty()) {
            uiState.allUpdating = false
            return
        }

        uiState.allUpdating = true
        // #107: remember which updates actually got fired, so a
        // failure midway can report "sent N, not sent M" instead
        // of abandoning the batch with no summary at all.
        val fired = mutableSetOf<UUID>()
        var firingFailed = false
        try {
            uiState.updatingUuids =
                uiState.updatingUuids + targets.map { it.uuid }
            updateAllTracker.begin(targets.map { it.uuid })
            withProfile {
                targets.forEach { p ->
                    update(p.uuid)
                    fired += p.uuid
                }
            }
        } catch (e: CancellationException) {
            firingFailed = true
            updateAllTracker.abandon()
            throw e
        } catch (e: Exception) {
            firingFailed = true
            val notSent = targets.filter { it.uuid !in fired }
            if (fired.isEmpty()) {
                updateAllTracker.abandon()
            } else {
                // Resolve the never-sent members as failed in the
                // tracker (names are already known), so the batch
                // still finishes with its normal summary once the
                // sent ones land; their spinners stay up until
                // then instead of being cleared here.
                notSent.forEach { p ->
                    if (updateAllTracker.onFailed(p.uuid)) {
                        updateAllTracker.onFailureNameResolved(p.uuid, p.name)
                    }
                }
            }
            launch {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(
                        R.string.toast_update_all_partial,
                        fired.size,
                        notSent.size,
                    ),
                    duration = SnackbarDuration.Long,
                )
            }
            showOperationFailed(e)
        } finally {
            // #74/#107: on the normal path update() has merely
            // queued the work; the per-profile callbacks clear
            // updatingUuids one by one and the last one clears
            // allUpdating. A firing failure clears only the
            // never-sent members' spinners — the sent ones keep
            // theirs until their callbacks land — and clears
            // allUpdating only when nothing was sent (or the
            // whole thing was cancelled).
            if (firingFailed) {
                val notSentUuids = targets.map { it.uuid }
                    .filter { it !in fired }.toSet()
                uiState.updatingUuids =
                    uiState.updatingUuids - notSentUuids
                if (fired.isEmpty() || !isActive) {
                    uiState.allUpdating = false
                }
            }
        }
    }

    private fun onFetchConnectFirst() {
        pendingFetchUuids = emptyList()
        pendingFetchAction = null
        uiState.showFetchOfflineDialog = false
        uiState.allUpdating = false

        // Home is where connecting happens; the update is cancelled.
        startActivity(MainActivity::class.intent)
    }

    private fun onFetchDirectOnce() {
        val action = pendingFetchAction
        grantFetchDirectOnce(pendingFetchUuids)
        pendingFetchUuids = emptyList()
        pendingFetchAction = null
        uiState.showFetchOfflineDialog = false

        if (action != null) {
            launch {
                runCatching { action() }.onFailure { e ->
                    if (e is CancellationException) throw e
                    showOperationFailed(e)
                }
            }
        } else {
            uiState.allUpdating = false
        }
    }

    private fun onFetchOfflineDismiss() {
        pendingFetchUuids = emptyList()
        pendingFetchAction = null
        uiState.showFetchOfflineDialog = false
        uiState.allUpdating = false
    }

    /** Pin/unpin a profile; pinned profiles sort to the top of the list. */
    private fun togglePin(profile: Profile) {
        val key = profile.uuid.toString()
        val updated = uiStore.pinnedProfiles.toMutableSet().apply {
            if (!add(key)) remove(key)
        }

        uiStore.pinnedProfiles = updated
        uiState.pinnedUuids = updated
    }

    private suspend fun requestSave(profile: Profile) {
        val result = uiState.snackbarHostState.showSnackbar(
            message = getString(R.string.active_unsaved_tips),
            actionLabel = getString(R.string.edit),
            duration = SnackbarDuration.Long,
        )

        if (result == SnackbarResult.ActionPerformed) {
            uiRequests.trySend(ProfilesDesign.Request.Edit(profile))
        }
    }

    override fun onProfileUpdateCompleted(uuid: UUID?, pruneMessage: String?) {
        if (uuid == null)
            return
        uiState.updatingUuids = uiState.updatingUuids - uuid

        if (updateAllTracker.onCompleted(uuid, pruneMessage)) {
            // #74: the last batch member clears the batch spinner.
            if (!updateAllTracker.isActive) {
                uiState.allUpdating = false
            }
            return
        }

        launch {
            var name: String? = null
            runCatching {
                withProfile {
                    name = queryByUUID(uuid)?.name
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
            var message = getString(R.string.toast_profile_updated_complete, name)
            // 1.7.50: say which nodes were skipped, not just done.
            if (!pruneMessage.isNullOrBlank()) {
                message += "\n" + pruneMessage
            }
            uiState.snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long,
            )
        }
    }

    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        if (uuid == null)
            return
        uiState.updatingUuids = uiState.updatingUuids - uuid

        val inBatch = updateAllTracker.onFailed(uuid)

        launch {
            var name: String? = null
            runCatching {
                withProfile {
                    name = queryByUUID(uuid)?.name
                }
            }.onFailure { e ->
                if (e is CancellationException) {
                    // Still resolve the batch member, or the batch
                    // (and its spinner) would never finish.
                    if (inBatch) {
                        updateAllTracker.onFailureNameResolved(uuid, null)
                        if (!updateAllTracker.isActive) {
                            uiState.allUpdating = false
                        }
                    }
                    throw e
                }
            }

            if (inBatch) {
                updateAllTracker.onFailureNameResolved(uuid, name)
                // #74: the last batch member clears the spinner.
                if (!updateAllTracker.isActive) {
                    uiState.allUpdating = false
                }
                return@launch
            }

            val result = uiState.snackbarHostState.showSnackbar(
                message = getString(R.string.toast_profile_updated_failed, name, reason),
                actionLabel = getString(R.string.edit),
                duration = SnackbarDuration.Long,
            )

            if (result == SnackbarResult.ActionPerformed) {
                startActivity(PropertiesActivity::class.intent.setUUID(uuid))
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
                    ProfilesScreen(
                        state = uiState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onTogglePin = { profile -> togglePin(profile) },
                        onBack = { finish() },
                        onTrafficChart = { profile ->
                            startActivity(
                                SubscriptionTrafficActivity.intent(
                                    this@ProfilesActivity,
                                    profile.uuid,
                                    profile.name,
                                ),
                            )
                        },
                        onFetchConnectFirst = { onFetchConnectFirst() },
                        onFetchDirectOnce = { onFetchDirectOnce() },
                        onFetchOfflineDismiss = { onFetchOfflineDismiss() },
                    )
                }
            }
        }
    }
}
