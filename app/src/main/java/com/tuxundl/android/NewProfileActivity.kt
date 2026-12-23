package com.tuxundl.android

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.lifecycle.lifecycleScope
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.design.NewProfileDesign
import com.tuxundl.android.design.R
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.model.ProfileProvider
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.ui.NewProfileScreen
import com.tuxundl.android.ui.NewProfileUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.ImportLink
import com.tuxundl.android.util.createProfileFromImportLink
import com.tuxundl.android.util.importLinkErrorMessage
import com.tuxundl.android.util.parseImportLink
import com.tuxundl.android.util.withProfile
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.QRResult.QRError
import io.github.g00fy2.quickie.QRResult.QRMissingPermission
import io.github.g00fy2.quickie.QRResult.QRSuccess
import io.github.g00fy2.quickie.QRResult.QRUserCanceled
import io.github.g00fy2.quickie.ScanQRCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.*

class NewProfileActivity : BaseActivity<NewProfileDesign>() {
    private val self: NewProfileActivity
        get() = this

    private val uiState = NewProfileUiState()
    private val uiRequests = Channel<NewProfileDesign.Request>(Channel.UNLIMITED)

    private val scanLauncher = registerForActivityResult(ScanQRCode(), ::scanResultHandler)

    private val albumLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            decodeQrFromImage(uri)
        }
    }

    // #73: one failure surface; snackbar in a child coroutine so
    // it never blocks the select loop.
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
        runCatching {
            uiState.providers = queryProfileProviders()
        }.onFailure { e ->
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                uiRequests.onReceive {
                    // #73: Create/OpenDetail/scanner failures toast
                    // here instead of crashing the loop.
                    runCatching {
                    when (it) {
                        is NewProfileDesign.Request.Create -> {
                            withProfile {
                                val name = it.name.ifBlank {
                                    getString(R.string.new_profile)
                                }

                                val uuid: UUID? = when (val p = it.provider) {
                                    is ProfileProvider.File ->
                                        create(Profile.Type.File, name)

                                    is ProfileProvider.Url ->
                                        // 1.7.50: the paste box takes
                                        // more than a subscription
                                        // address — clash:// deep
                                        // links unpack, node links
                                        // become a File profile.
                                        createFromImportText(it.source, it.name)

                                    is ProfileProvider.QR -> {
                                        null
                                    }

                                    is ProfileProvider.External -> {
                                        val data = p.get()

                                        if (data != null) {
                                            val (uri, initialName) = data

                                            create(
                                                Profile.Type.External,
                                                initialName ?: name,
                                                uri.toString()
                                            )
                                        } else {
                                            null
                                        }
                                    }
                                }

                                if (uuid != null)
                                    launchProperties(uuid)
                            }
                        }

                        is NewProfileDesign.Request.OpenDetail -> {
                            launchAppDetailed(it.provider)
                        }

                        is NewProfileDesign.Request.LaunchScanner -> {
                            scanLauncher.launch(null)
                        }

                        NewProfileDesign.Request.ScanFromAlbum -> {
                            albumLauncher.launch("image/*")
                        }
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }
                }
            }
        }
    }

    private fun launchAppDetailed(provider: ProfileProvider.External) {
        val data = Uri.fromParts(
            "package",
            provider.intent.component?.packageName ?: return,
            null
        )

        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(data))
    }

    private suspend fun launchProperties(uuid: UUID) {
        val r = startActivityForResult(
            ActivityResultContracts.StartActivityForResult(),
            PropertiesActivity::class.intent.setUUID(uuid)
        )

        if (r.resultCode == Activity.RESULT_OK)
            finish()
    }

    private suspend fun ProfileProvider.External.get(): Pair<Uri, String?>? {
        val result = startActivityForResult(
            ActivityResultContracts.StartActivityForResult(),
            intent
        )

        if (result.resultCode != RESULT_OK)
            return null

        val uri = result.data?.data
        val name = result.data?.getStringExtra(Intents.EXTRA_NAME)

        if (uri != null) {
            return uri to name
        }

        return null
    }

    private suspend fun queryProfileProviders(): List<ProfileProvider> {
        return withContext(Dispatchers.IO) {
            val providers = packageManager.queryIntentActivities(
                Intent(Intents.ACTION_PROVIDE_URL),
                0
            ).map {
                val activity = it.activityInfo

                val name = activity.applicationInfo.loadLabel(packageManager)
                val summary = activity.loadLabel(packageManager)
                val icon = activity.loadIcon(packageManager)
                val intent = Intent(Intents.ACTION_PROVIDE_URL)
                    .setComponent(
                        ComponentName(
                            activity.packageName,
                            activity.name
                        )
                    )

                ProfileProvider.External(name.toString(), summary.toString(), icon, intent)
            }

            listOf(
                ProfileProvider.File(self),
                ProfileProvider.Url(self),
                ProfileProvider.QR(self)
            ) + providers
        }
    }

    private fun scanResultHandler(result: QRResult) {
        lifecycleScope.launch {
            runCatching {
            when (result) {
                is QRSuccess -> {
                    val url = result.content.rawValue
                        ?: result.content.rawBytes?.let { String(it) }.orEmpty()

                    createProfileByQrCode(url)
                }

                QRUserCanceled -> {}
                QRMissingPermission -> uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.import_from_qr_no_permission),
                    duration = SnackbarDuration.Long,
                )
                is QRError -> uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.import_from_qr_exception),
                    duration = SnackbarDuration.Long,
                )
            }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                showOperationFailed(e)
            }
        }
    }

    /**
     * Create a profile from scanned / pasted import text (1.7.50):
     * subscription addresses and clash:// deep links become Url
     * profiles, node links become File profiles holding the node
     * text, and anything unrecognized is said out loud instead of
     * creating a profile whose save then fails on the scheme check.
     * Returns null when nothing was created.
     */
    private suspend fun createFromImportText(
        text: String,
        typedName: String,
    ): UUID? {
        return when (val link = parseImportLink(text)) {
            is ImportLink.Invalid -> {
                // #95: snackbar in a child launch so it never
                // blocks the select loop behind it.
                launch {
                    uiState.snackbarHostState.showSnackbar(
                        message = importLinkErrorMessage(link),
                        duration = SnackbarDuration.Long,
                    )
                }
                null
            }
            else -> createProfileFromImportLink(link, typedName)
        }
    }

    private suspend fun createProfileByQrCode(url: String) {
        createFromImportText(url, "")?.let { uuid ->
            launchProperties(uuid)
        }
    }

    /**
     * Decode a QR code from an album image (shared util since 1.4.0),
     * then follow the exact same success path as a camera scan.
     */
    private fun decodeQrFromImage(uri: Uri) {
        lifecycleScope.launch {
            runCatching {
            val value = com.tuxundl.android.util.decodeQrFromImage(
                this@NewProfileActivity,
                uri,
            )

            if (value != null) {
                createProfileByQrCode(value)
            } else {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(com.tuxundl.android.R.string.import_from_album_failed),
                    duration = SnackbarDuration.Long,
                )
            }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                showOperationFailed(e)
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
                    NewProfileScreen(
                        state = uiState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
