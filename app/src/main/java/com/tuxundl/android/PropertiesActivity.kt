package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.common.util.uuid
import com.tuxundl.android.core.model.FetchStatus
import com.tuxundl.android.design.PropertiesDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.data.AgeKeyStore
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.util.scrubUrl
import com.tuxundl.android.ui.PropertiesScreen
import com.tuxundl.android.ui.PropertiesUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.fetchNeedsOfflineDialog
import com.tuxundl.android.util.grantFetchDirectOnce
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import com.tuxundl.android.design.R

class PropertiesActivity : BaseActivity<PropertiesDesign>() {
    private var canceled: Boolean = false
    private lateinit var original: Profile
    private lateinit var current: Profile

    private val uiState = PropertiesUiState()

    /**
     * #69: true when the Age key could not be read from the
     * encrypted store when this page opened (and no Room fallback
     * value exists). The key field is then locked — edits to it
     * are reverted — and saves pass the KEEP_EXISTING sentinel so
     * patch never deletes the stored key it could not see.
     */
    private var ageKeyUnreadable by mutableStateOf(false)

    /** The ageSecretKey argument for patch (see [ageKeyUnreadable]). */
    private fun patchAgeKey(profile: Profile): String? =
        if (ageKeyUnreadable) {
            AgeKeyStore.KEEP_EXISTING
        } else {
            profile.ageSecretKey
        }
    private val uiRequests = Channel<PropertiesDesign.Request>(Channel.UNLIMITED)

    /**
     * #93: unsaved edits restored after rotation / process death.
     * Captured in onCreate before super (which launches main) and
     * applied in main once the stored profile is loaded, so a
     * half-edited name / URL / interval / age key is not lost.
     */
    private var restoredDraft: Profile? = null

    override suspend fun main() {
        setResult(RESULT_CANCELED)

        val uuid = intent.uuid ?: return finish()

        original = withProfile { queryByUUID(uuid) } ?: return finish()
        // #93: re-apply the pre-rotation draft for this same
        // profile; a draft for any other uuid is ignored.
        val draft = restoredDraft?.takeIf { it.uuid == uuid }
        restoredDraft = null
        current = draft ?: original
        uiState.profile = current
        ageKeyUnreadable = original.ageSecretKey == null &&
            AgeKeyStore.read(this, uuid) ==
            AgeKeyStore.ReadResult.Unreadable

        defer {
            canceled = true

            withProfile { release(uuid) }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStop -> {
                            if (!canceled && current != original) {
                                withProfile {
                                    patch(current.uuid, current.name, current.source, current.interval, patchAgeKey(current))
                                }
                            }
                        }
                        Event.ServiceRecreated -> {
                            finish()
                        }
                        else -> Unit
                    }
                }
                uiRequests.onReceive {
                    when (it) {
                        PropertiesDesign.Request.BrowseFiles -> {
                            startActivity(FilesActivity::class.intent.setUUID(uuid))
                        }
                        PropertiesDesign.Request.Commit -> {
                            verifyAndCommit()
                        }
                    }
                }
            }
        }
    }

    override fun onBackPressed() {
        if (uiState.progressing) {
            return
        }

        if (!::original.isInitialized || !::current.isInitialized || original == current) {
            finish()
        } else {
            uiState.showExitConfirm = true
        }
    }

    private suspend fun verifyAndCommit(directOnce: Boolean = false) {
        val profile = current

        when {
            profile.name.isBlank() -> {
                // #95: showSnackbar suspends until the message is
                // done; run it in a child launch so it never blocks
                // the select event loop behind it.
                launch {
                    uiState.snackbarHostState.showSnackbar(
                        message = getString(R.string.empty_name),
                        duration = SnackbarDuration.Long,
                    )
                }
            }
            profile.type != Profile.Type.File && profile.source.isBlank() -> {
                launch {
                    uiState.snackbarHostState.showSnackbar(
                        message = getString(R.string.invalid_url),
                        duration = SnackbarDuration.Long,
                    )
                }
            }
            else -> {
                // 1.7.22: first add / edit-save fetches the
                // subscription. Fetch-via-proxy on + offline asks
                // first; the dialog callbacks re-enter here with a
                // one-shot grant or cancel the save.
                if (!directOnce && profile.type != Profile.Type.File &&
                    fetchNeedsOfflineDialog(profile.source, clashRunning)
                ) {
                    uiState.showFetchOfflineDialog = true
                    return
                }

                try {
                    uiState.progressing = true
                    uiState.progressText = getString(R.string.initializing)
                    uiState.progressIndeterminate = true

                    var pruneMessage: String? = null
                    try {
                        withProfile {
                            patch(profile.uuid, profile.name, profile.source, profile.interval, patchAgeKey(profile))

                            coroutineScope {
                                pruneMessage = commit(profile.uuid) {
                                    launch {
                                        applyStatus(it)
                                    }
                                }
                            }
                        }
                    } finally {
                        uiState.progressing = false
                    }

                    setResult(RESULT_OK)

                    // 1.7.50: the import succeeded but bad nodes
                    // were skipped. This page normally closes the
                    // instant the save lands, which would swallow
                    // the news; stay until the user acknowledges
                    // it, then close as usual.
                    val skippedMessage = pruneMessage
                    if (!skippedMessage.isNullOrBlank()) {
                        uiState.snackbarHostState.showSnackbar(
                            message = skippedMessage,
                            actionLabel = getString(R.string.ok),
                            duration = SnackbarDuration.Indefinite,
                        )
                    }

                    finish()
                } catch (e: Exception) {
                    // #12: the error may carry the full subscription
                    // URL (unsupported-scheme and Go HTTP errors); show
                    // the scrubbed text in the snackbar, never the raw
                    // link.
                    launch {
                        uiState.snackbarHostState.showSnackbar(
                            message = scrubUrl(
                                this@PropertiesActivity,
                                e.message ?: e.toString(),
                            ),
                            duration = SnackbarDuration.Long,
                        )
                    }
                }
            }
        }
    }

    private fun onFetchConnectFirst() {
        uiState.showFetchOfflineDialog = false

        // Home is where connecting happens; this save is cancelled
        // (the pending profile stays, so saving again after
        // connecting still works).
        startActivity(MainActivity::class.intent)
    }

    private fun onFetchDirectOnce() {
        uiState.showFetchOfflineDialog = false
        grantFetchDirectOnce(listOf(current.uuid))

        launch { verifyAndCommit(directOnce = true) }
    }

    private fun applyStatus(status: FetchStatus) {
        when (status.action) {
            FetchStatus.Action.FetchConfiguration -> {
                // 1.7.22: private-IP hosts fetch direct on purpose;
                // the core flags it in the status args.
                val note = if (status.args.contains("private-direct")) {
                    getString(
                        com.tuxundl.android.R.string
                            .fetch_private_direct_note,
                    )
                } else {
                    ""
                }
                uiState.progressText =
                    getString(R.string.format_fetching_configuration, status.args.firstOrNull() ?: "") + note
                uiState.progressIndeterminate = true
            }
            FetchStatus.Action.FetchProviders -> {
                uiState.progressText = getString(R.string.format_fetching_provider, status.args.firstOrNull() ?: "")
                uiState.progressIndeterminate = false
                uiState.progressMax = status.max
                uiState.progressValue = status.progress
            }
            FetchStatus.Action.SubscriptionInfo -> Unit
            // Intercepted in ProfileProcessor and returned from
            // commit(); never a progress step here.
            FetchStatus.Action.PruneReport -> Unit
            FetchStatus.Action.Verifying -> {
                uiState.progressText = getString(R.string.verifying)
                uiState.progressIndeterminate = false
                uiState.progressMax = status.max
                uiState.progressValue = status.progress
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        // #93: keep unsaved edits across rotation / process death.
        if (::current.isInitialized && ::original.isInitialized &&
            current != original
        ) {
            outState.putParcelable(KEY_DRAFT_PROFILE, current)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Capture before super.onCreate launches main().
        restoredDraft = savedInstanceState?.let { bundle ->
            if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.TIRAMISU
            ) {
                bundle.getParcelable(KEY_DRAFT_PROFILE, Profile::class.java)
            } else {
                @Suppress("DEPRECATION")
                bundle.getParcelable(KEY_DRAFT_PROFILE)
            }
        }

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
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (ageKeyUnreadable) {
                            // #69: say why the key field is locked
                            // instead of showing a misleading empty
                            // field that a save would act on.
                            Text(
                                text = getString(
                                    com.tuxundl.android.R.string
                                        .age_key_unreadable,
                                ),
                                style = MaterialTheme.typography
                                    .bodyMedium,
                                color = MaterialTheme.colorScheme
                                    .error,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = 16.dp,
                                        vertical = 12.dp,
                                    ),
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                    PropertiesScreen(
                        state = uiState,
                        onProfileChange = { profile ->
                            // #69: locked key field — revert any
                            // edit to it while unreadable.
                            val fixed = if (ageKeyUnreadable &&
                                ::original.isInitialized
                            ) {
                                profile.copy(
                                    ageSecretKey =
                                        original.ageSecretKey,
                                )
                            } else {
                                profile
                            }
                            current = fixed
                            uiState.profile = fixed
                        },
                        onRequest = { request -> uiRequests.trySend(request) },
                        onBack = { onBackPressed() },
                        onExitConfirmed = { finish() },
                        onFetchConnectFirst = { onFetchConnectFirst() },
                        onFetchDirectOnce = { onFetchDirectOnce() },
                        onFetchOfflineDismiss = {
                            uiState.showFetchOfflineDialog = false
                        },
                    )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val KEY_DRAFT_PROFILE = "draft_profile"
    }
}
