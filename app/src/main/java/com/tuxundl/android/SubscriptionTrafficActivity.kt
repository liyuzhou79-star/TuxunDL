package com.tuxundl.android

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.ui.SubscriptionTrafficIntroScreen
import com.tuxundl.android.ui.SubscriptionTrafficScreen
import com.tuxundl.android.ui.SubscriptionTrafficUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.SubscriptionTrafficStore
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Hosts the subscription traffic trend page (1.7.30): a full page,
 * never a dialog. The first visit shows the plain-language privacy
 * intro once (UiStore flag, synchronous commit, not tied to the app
 * version); the back key on the intro just closes the page without
 * marking it seen, so an accidental back press is not read as
 * "already explained".
 *
 * Uses AppSettingsDesign as its (never instantiated) design type,
 * like MorePrivacyActivity.
 */
class SubscriptionTrafficActivity : BaseActivity<AppSettingsDesign>() {
    private val uiState = SubscriptionTrafficUiState()

    /** True while the first-visit intro is on screen. */
    private var showIntro by mutableStateOf(false)

    private val profileUuid: UUID?
        get() = intent.getStringExtra(EXTRA_UUID)?.let {
            runCatching { UUID.fromString(it) }.getOrNull()
        }

    override suspend fun main() {
        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
            }
        }
    }

    /**
     * (Re)read the snapshot and the subscription's current figures.
     * Called on create and on resume, so coming back from More
     * privacy (where the no-history switch lives) is reflected at
     * once. With "don't record traffic history" on, neither the
     * snapshot nor the current figures are read: the page shows
     * the switched-off state instead of a chart.
     */
    private fun refresh() {
        val uuid = profileUuid ?: run {
            uiState.loading = false
            return
        }

        uiState.profileName =
            intent.getStringExtra(EXTRA_NAME).orEmpty()
        uiState.noHistory =
            ServiceStore(this).privacyNoTrafficHistory

        if (uiState.noHistory) {
            uiState.points = emptyList()
            uiState.loading = false
            return
        }

        launch {
            val points = withContext(Dispatchers.IO) {
                runCatching {
                    SubscriptionTrafficStore.load(
                        this@SubscriptionTrafficActivity,
                        uuid,
                    )
                }.getOrDefault(emptyList())
            }
            uiState.points = points

            // Current figures straight from the service when it
            // answers; otherwise the newest snapshot point stands
            // in, so the header never shows invented numbers.
            val profile = runCatching {
                withTimeoutOrNull(3_000) {
                    withProfile { queryByUUID(uuid) }
                }
            }.getOrNull()

            if (profile != null) {
                if (profile.name.isNotEmpty()) {
                    uiState.profileName = profile.name
                }
                uiState.currentUpload = profile.upload
                uiState.currentDownload = profile.download
                uiState.currentTotal = profile.total
                uiState.currentExpire = profile.expire
            } else {
                val last = points.lastOrNull()
                uiState.currentUpload = last?.upload ?: 0L
                uiState.currentDownload = last?.download ?: 0L
                uiState.currentTotal = last?.total ?: 0L
                uiState.currentExpire = 0L
            }

            uiState.loading = false
        }
    }

    override fun onResume() {
        super.onResume()

        if (!showIntro) {
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        showIntro = !uiStore.subscriptionTrafficIntroSeen

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    if (showIntro) {
                        SubscriptionTrafficIntroScreen(
                            onGotIt = {
                                // Synchronous commit, one retry,
                                // then let the user through either
                                // way: a failed write only means
                                // the intro shows once more next
                                // time, never a stuck page.
                                if (!uiStore.markSubscriptionTrafficIntroSeen()) {
                                    uiStore.markSubscriptionTrafficIntroSeen()
                                }
                                showIntro = false
                                refresh()
                            },
                            onBack = { finish() },
                        )
                    } else {
                        SubscriptionTrafficScreen(
                            state = uiState,
                            onBack = { finish() },
                            onOpenMorePrivacy = {
                                startActivity(
                                    Intent(
                                        this@SubscriptionTrafficActivity,
                                        MorePrivacyActivity::class.java,
                                    ),
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    companion object {
        private const val EXTRA_UUID = "uuid"
        private const val EXTRA_NAME = "name"

        fun intent(context: Context, uuid: UUID, name: String): Intent {
            return Intent(context, SubscriptionTrafficActivity::class.java)
                .putExtra(EXTRA_UUID, uuid.toString())
                .putExtra(EXTRA_NAME, name)
        }
    }
}
