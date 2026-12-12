package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.design.NetworkSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.ui.NetworkSettingsScreen
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class NetworkSettingsActivity : BaseActivity<NetworkSettingsDesign>() {
    private val uiRequests = Channel<NetworkSettingsDesign.Request>(Channel.UNLIMITED)
    private val snackbarHostState = SnackbarHostState()

    /** #94: observable running state; start/stop no longer recreates the page. */
    private var running by mutableStateOf(false)

    override suspend fun main() {
        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart -> running = true
                        Event.ClashStop, Event.ServiceRecreated ->
                            running = false
                        else -> Unit
                    }
                }
                uiRequests.onReceive {
                    when (it) {
                        NetworkSettingsDesign.Request.StartAccessControlList ->
                            startActivity(AccessControlActivity::class.intent)
                    }
                }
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

        running = clashRunning

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    NetworkSettingsScreen(
                        uiStore = uiStore,
                        srvStore = ServiceStore(this),
                        running = running,
                        snackbarHostState = snackbarHostState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
