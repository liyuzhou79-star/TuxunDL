package com.tuxundl.android

import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.design.MetaFeatureSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.ui.MetaFeatureSettingsScreen
import com.tuxundl.android.ui.OverrideUiState
import com.tuxundl.android.ui.applyChangedOverrideFields
import com.tuxundl.android.ui.deepCopyOverride
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.DnsAntiLeak
import com.tuxundl.android.util.clashDir
import com.tuxundl.android.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import com.tuxundl.android.R as AppR
import com.tuxundl.android.design.R

class MetaFeatureSettingsActivity : BaseActivity<MetaFeatureSettingsDesign>() {
    private val uiState = OverrideUiState()
    private val uiRequests = Channel<MetaFeatureSettingsDesign.Request>(Channel.UNLIMITED)
    private var configuration by mutableStateOf<ConfigurationOverride?>(null)

    override suspend fun main() {
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }
        // #78: snapshot at entry; on exit only this page's changed
        // fields are applied onto a freshly queried override, so
        // changes made elsewhere meanwhile are not reverted.
        val initial = configuration.deepCopyOverride()
        this.configuration = configuration

        defer {
            val fresh = withClash {
                queryOverride(Clash.OverrideSlot.Persist)
            }
            if (applyChangedOverrideFields(initial, configuration, fresh)) {
                withClash {
                    patchOverride(Clash.OverrideSlot.Persist, fresh)
                }
            }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                uiRequests.onReceive {
                    when (it) {
                        MetaFeatureSettingsDesign.Request.ResetOverride -> {
                            uiState.showResetConfirm = true
                        }
                        MetaFeatureSettingsDesign.Request.ImportGeoIp -> {
                            val uri = startActivityForResult(
                                ActivityResultContracts.GetContent(),
                                "*/*")
                            importGeoFile(uri, MetaFeatureSettingsDesign.Request.ImportGeoIp)
                        }
                        MetaFeatureSettingsDesign.Request.ImportGeoSite -> {
                            val uri = startActivityForResult(
                                ActivityResultContracts.GetContent(),
                                "*/*")
                            importGeoFile(uri, MetaFeatureSettingsDesign.Request.ImportGeoSite)
                        }
                        MetaFeatureSettingsDesign.Request.ImportCountry -> {
                            val uri = startActivityForResult(
                                ActivityResultContracts.GetContent(),
                                "*/*")
                            importGeoFile(uri, MetaFeatureSettingsDesign.Request.ImportCountry)
                        }
                        MetaFeatureSettingsDesign.Request.ImportASN -> {
                            val uri = startActivityForResult(
                                ActivityResultContracts.GetContent(),
                                "*/*")
                            importGeoFile(uri, MetaFeatureSettingsDesign.Request.ImportASN)
                        }
                    }
                }
            }
        }
    }

    private fun resetOverride() {
        defer {
            withClash {
                clearOverride(Clash.OverrideSlot.Persist)
            }
            // #21: same reset hook as the override page — the
            // anti-leak preset is gone, its switch goes off.
            DnsAntiLeak.onOverrideReset(this@MetaFeatureSettingsActivity)
        }

        finish()
    }

    private val validDatabaseExtensions = listOf(
        ".metadb", ".db", ".dat", ".mmdb"
    )

    /**
     * #80: import a Geo database without ever endangering the file
     * already in place. The picked stream is copied to a temporary
     * file first (512 MB cap, same value as the backup import),
     * checked non-empty, and only then renamed over the target.
     * A null stream, an empty/oversized file or any IO failure
     * leaves the original untouched and reports the failure
     * instead of claiming success.
     */
    private suspend fun importGeoFile(uri: Uri?, importType: MetaFeatureSettingsDesign.Request) {
        if (uri == null) {
            Toast.makeText(this, R.string.geofile_import_failed,
                Toast.LENGTH_LONG).show()
            return
        }

        val displayName = try {
            contentResolver.query(uri, null, null, null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use ""
                    val columnIndex =
                        cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (columnIndex != -1) {
                        cursor.getString(columnIndex) ?: ""
                    } else {
                        ""
                    }
                } ?: ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }

        val ext = ("." + displayName.substringAfterLast(".", "")).lowercase()
        if (ext !in validDatabaseExtensions) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.geofile_unknown_db_format)
                .setMessage(getString(R.string.geofile_unknown_db_format_message,
                    validDatabaseExtensions.joinToString("/")))
                .setPositiveButton("OK") { _, _ -> }
                .show()
            return
        }

        val outputFileName = when (importType) {
            MetaFeatureSettingsDesign.Request.ImportGeoIp -> "geoip$ext"
            MetaFeatureSettingsDesign.Request.ImportGeoSite -> "geosite$ext"
            MetaFeatureSettingsDesign.Request.ImportCountry -> "country$ext"
            MetaFeatureSettingsDesign.Request.ImportASN -> "ASN$ext"
            else -> ""
        }
        if (outputFileName.isEmpty()) {
            Toast.makeText(this, R.string.geofile_import_failed,
                Toast.LENGTH_LONG).show()
            return
        }

        // 0 = imported, 1 = failed, 2 = too large.
        val result = withContext(Dispatchers.IO) {
            clashDir.mkdirs()
            val outputFile = File(clashDir, outputFileName)
            val tempFile = File(
                clashDir,
                "$outputFileName.tmp-${System.nanoTime()}",
            )
            try {
                val ins = contentResolver.openInputStream(uri)
                    ?: return@withContext 1

                var total = 0L
                var tooLarge = false
                ins.use { input ->
                    FileOutputStream(tempFile).use { outs ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > GEO_IMPORT_MAX_BYTES) {
                                tooLarge = true
                                break
                            }
                            outs.write(buffer, 0, read)
                        }
                    }
                }

                when {
                    tooLarge -> {
                        tempFile.delete()
                        2
                    }
                    total <= 0L || !tempFile.exists() ||
                        tempFile.length() <= 0L -> {
                        tempFile.delete()
                        1
                    }
                    // Same directory, so the rename replaces the
                    // target in one step; the original stays in
                    // place until this moment.
                    tempFile.renameTo(outputFile) -> 0
                    else -> {
                        tempFile.delete()
                        1
                    }
                }
            } catch (e: CancellationException) {
                tempFile.delete()
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                1
            }
        }

        when (result) {
            0 -> Toast.makeText(
                this,
                getString(R.string.geofile_imported, displayName),
                Toast.LENGTH_LONG,
            ).show()
            2 -> Toast.makeText(
                this,
                AppR.string.geofile_import_too_large,
                Toast.LENGTH_LONG,
            ).show()
            else -> Toast.makeText(
                this,
                R.string.geofile_import_failed,
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private companion object {
        /** #80: same 512 MB cap as the backup import (#96). */
        const val GEO_IMPORT_MAX_BYTES = 512L * 1024 * 1024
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
                    val config = configuration
                    if (config != null) {
                        MetaFeatureSettingsScreen(
                            configuration = config,
                            state = uiState,
                            onRequest = { request -> uiRequests.trySend(request) },
                            onResetConfirmed = { resetOverride() },
                            onBack = { finish() },
                        )
                    }
                }
            }
        }
    }
}
