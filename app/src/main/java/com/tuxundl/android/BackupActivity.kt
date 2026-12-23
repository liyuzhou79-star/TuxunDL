package com.tuxundl.android

import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.ui.BackupScreen
import com.tuxundl.android.ui.overscrollVerticalScroll
import com.tuxundl.android.ui.BackupUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.AutoBackupFile
import com.tuxundl.android.util.BackupPasswordException
import com.tuxundl.android.util.BackupWeakEnvelopeException
import com.tuxundl.android.util.BackupPreview
import com.tuxundl.android.util.previewBackupJson
import com.tuxundl.android.util.decryptBackupJson
import com.tuxundl.android.util.encryptBackupJson
import com.tuxundl.android.util.isEncryptedBackup
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.util.autoBackupDir
import com.tuxundl.android.util.buildBackupJson
import com.tuxundl.android.util.deleteAutoBackup
import com.tuxundl.android.util.fetchNeedsOfflineDialog
import com.tuxundl.android.util.listAutoBackups
import com.tuxundl.android.util.restoreBackupJson
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Hosts backup & restore.
 *
 * Export builds one JSON document (profiles, custom rules, custom DNS,
 * favorites and preferences — see Backup.kt) and hands it to the system
 * file picker; import reads a picked file back, validates the
 * `tuxundl_backup_version` field and restores it piece by piece,
 * reporting how many items were restored and how many were skipped.
 * Uses AppSettingsDesign as its (never instantiated) design type, like
 * RulesActivity and DnsSettingsActivity.
 */
class BackupActivity : BaseActivity<AppSettingsDesign>() {
    private val uiState = BackupUiState()

    /**
     * The backup waiting to be written by the file picker, staged
     * in a private temp file (#124). It used to be a ByteArray
     * field: rotating while the picker was open rebuilt the
     * activity, the bytes were gone, and picking a destination
     * then wrote nothing and said nothing. A file survives the
     * rebuild, and the picker callback copies from it. Deleted as
     * soon as the callback runs, picked or cancelled.
     */
    private fun pendingExportFile(): File =
        File(cacheDir, PENDING_EXPORT_FILE)

    /** Backup text held back by the offline dialog (1.7.22). */
    private var pendingRestoreText: String? = null

    /** Encrypted envelope waiting for its password (1.7.24). */
    private var pendingEncryptedText: String? = null

    /** Auto backup waiting for an export password (1.7.24). */
    private var pendingAutoExport: AutoBackupFile? = null

    /**
     * Import preview waiting for confirmation (#70): the parsed
     * preview plus the plain backup text it came from. Nothing is
     * restored, fetched or overwritten until the user confirms;
     * cancelling just drops both.
     */
    private var preview by mutableStateOf<BackupPreview?>(null)
    private var pendingPreviewText: String? = null

    /** The preview's switch-to-active checkbox, carried into the
     * offline dialog when that follows the preview (#70). */
    private var pendingSwitchActive = true

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        lifecycleScope.launch {
            // #124: working stayed true from the export tap until
            // here, so the picker being open never re-enabled the
            // export buttons behind it. It clears now, whatever
            // the picker came back with. (After a rotation the
            // rebuilt activity starts with working=false, but the
            // picker covers the screen until this callback runs,
            // and the staged file below is what gets copied.)
            uiState.working = true
            try {
                if (uri == null) return@launch

                val staged = pendingExportFile()
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        if (!staged.isFile) {
                            throw IllegalStateException(
                                "Staged export is gone",
                            )
                        }
                        val output = contentResolver
                            .openOutputStream(uri)
                            ?: throw IllegalStateException(
                                "Cannot open output",
                            )
                        output.use { out ->
                            staged.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        }
                    }
                }.isSuccess

                if (ok) {
                    uiState.resultLines =
                        listOf(getString(R.string.backup_exported))
                } else {
                    uiState.snackbarHostState.showSnackbar(
                        message = getString(
                            R.string.backup_export_failed,
                        ),
                    )
                }
            } finally {
                withContext(Dispatchers.IO) {
                    runCatching { pendingExportFile().delete() }
                }
                uiState.working = false
            }
        }
    }

    /**
     * Stage [bytes] in the pending-export temp file and open the
     * system picker for it (#124). Callers keep working=true when
     * this returns normally — the picker callback clears it — and
     * clear it themselves when this throws, in which case no
     * picker is open and the staged file is already removed.
     */
    private suspend fun launchExport(bytes: ByteArray, fileName: String) {
        withContext(Dispatchers.IO) {
            pendingExportFile().writeBytes(bytes)
        }
        try {
            exportLauncher.launch(fileName)
        } catch (e: Exception) {
            withContext(Dispatchers.IO) {
                runCatching { pendingExportFile().delete() }
            }
            throw e
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult

        lifecycleScope.launch {
            uiState.working = true

            try {
                val text = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use {
                        // #96: stream with a hard 512 MB ceiling
                        // (same cap as the Geo import) instead of
                        // readBytes() with no limit — an oversized
                        // or hostile file must not OOM the app.
                        readBackupTextLimited(it)
                    } ?: throw IllegalStateException("Cannot open input")
                }

                // 1.7.24: an encrypted backup asks for its
                // password first; nothing is touched until the
                // envelope opens.
                if (isEncryptedBackup(text)) {
                    pendingEncryptedText = text
                    uiState.importPasswordError = false
                    uiState.showImportPasswordDialog = true
                    uiState.working = false
                    return@launch
                }

                startRestore(text)
            } catch (e: BackupTooLargeException) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(
                        R.string.backup_import_too_large,
                        MAX_BACKUP_IMPORT_MB,
                    ),
                )
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_invalid),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    /** The picked backup ran past the import size ceiling (#96). */
    private class BackupTooLargeException : Exception()

    /**
     * Read a backup stream as UTF-8 text, aborting as soon as more
     * than 512 MB has been read (#96). The check runs per chunk
     * before the bytes are kept, so memory stays bounded by the
     * ceiling plus one chunk.
     */
    private fun readBackupTextLimited(input: InputStream): String {
        val limit = MAX_BACKUP_IMPORT_MB.toLong() * 1024L * 1024L
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw BackupTooLargeException()
            output.write(buffer, 0, read)
        }
        return output.toByteArray().decodeToString()
    }

    /**
     * True when this backup would rebuild at least one HTTP
     * subscription that the offline dialog must cover (1.7.22).
     * Unparseable backups return false and fail in doRestore with
     * the usual invalid-backup message.
     */
    private fun restoreNeedsOfflineDialog(text: String): Boolean {
        val profiles = runCatching {
            JSONObject(text).optJSONArray("profiles")
        }.getOrNull() ?: return false

        for (i in 0 until profiles.length()) {
            val item = profiles.optJSONObject(i) ?: continue
            if (item.optString("type", "") != Profile.Type.Url.name) continue

            val source = item.optString("source", "").trim()
            if (source.isNotEmpty() && fetchNeedsOfflineDialog(source, clashRunning)) {
                return true
            }
        }

        return false
    }

    /**
     * Restore plain backup [text]: first the import preview (#70)
     * — what subscriptions it carries and what it would overwrite
     * — and only after the user confirms, the offline
     * fetch-via-proxy question when it applies (1.7.22). Shared by
     * the plain import path and the decrypted path, so an
     * encrypted backup previews exactly like a plain one once its
     * password has opened it. An unparseable backup throws here
     * and the caller shows the invalid-backup message, as before.
     */
    private fun startRestore(text: String) {
        val parsed = previewBackupJson(JSONObject(text))
            ?: throw IllegalArgumentException("Not a TuxunDL backup")

        pendingPreviewText = text
        preview = parsed
    }

    /** Preview confirmed (#70): continue to offline check / restore. */
    private fun onPreviewConfirm(switchActive: Boolean) {
        val text = pendingPreviewText
        pendingPreviewText = null
        preview = null
        if (text == null) return

        lifecycleScope.launch {
            uiState.working = true

            try {
                if (restoreNeedsOfflineDialog(text)) {
                    pendingRestoreText = text
                    pendingSwitchActive = switchActive
                    uiState.showFetchOfflineDialog = true
                    return@launch
                }

                doRestore(
                    text,
                    directOnce = false,
                    switchActive = switchActive,
                )
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_invalid),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    /** Preview cancelled (#70): zero side effects, just drop it. */
    private fun onPreviewDismiss() {
        pendingPreviewText = null
        preview = null
    }

    /**
     * Try the password the user typed for an encrypted backup
     * (1.7.24). Wrong password: error inside the dialog, dialog
     * stays open, no data touched. Success: the decrypted text
     * goes through the exact same restore path as a plain file.
     */
    private fun onImportPassword(password: String) {
        val text = pendingEncryptedText ?: return
        if (uiState.working) return

        lifecycleScope.launch {
            uiState.working = true

            try {
                val plain = withContext(Dispatchers.IO) {
                    decryptBackupJson(text, password)
                }

                pendingEncryptedText = null
                uiState.importPasswordError = false
                uiState.showImportPasswordDialog = false
                startRestore(plain)
            } catch (e: BackupPasswordException) {
                uiState.importPasswordError = true
            } catch (e: BackupWeakEnvelopeException) {
                // #127: downgraded envelope, refused before the
                // password was even tried — say so, not "invalid".
                pendingEncryptedText = null
                uiState.showImportPasswordDialog = false
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_envelope_weak),
                )
            } catch (e: Exception) {
                pendingEncryptedText = null
                uiState.showImportPasswordDialog = false
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_invalid),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    private suspend fun doRestore(
        text: String,
        directOnce: Boolean,
        switchActive: Boolean = true,
    ) {
        val result = withProfile {
            restoreBackupJson(
                this@BackupActivity,
                uiStore,
                JSONObject(text),
                this,
                directOnce = directOnce,
                switchActive = switchActive,
            )
        }

        val lines = mutableListOf(
            getString(
                R.string.backup_result_profiles,
                result.restoredProfiles,
                result.skippedProfiles,
                result.failedProfiles,
            ),
            getString(R.string.backup_result_rules, result.rulesRestored),
            getString(
                if (result.dnsRestored) {
                    R.string.backup_result_dns_yes
                } else {
                    R.string.backup_result_dns_no
                },
            ),
            getString(
                if (result.prefsRestored) {
                    R.string.backup_result_prefs_yes
                } else {
                    R.string.backup_result_prefs_no
                },
            ),
            getString(
                if (result.serviceRestored) {
                    R.string.backup_result_service_yes
                } else {
                    R.string.backup_result_service_no
                },
            ),
            // #72: say whether the privacy switches came back too.
            getString(
                if (result.privacyRestored) {
                    R.string.backup_result_privacy_yes
                } else {
                    R.string.backup_result_privacy_no
                },
            ),
        )

        // 1.7.22: private-IP subscriptions fetched direct on
        // purpose; note it in the result.
        if (result.privateDirectProfiles > 0) {
            lines += getString(
                R.string.backup_result_private_direct,
                result.privateDirectProfiles,
            )
        }

        // 1.7.50: restored profiles that imported with bad nodes
        // skipped say so in the result, one line each.
        lines += result.pruneMessages

        uiState.resultLines = lines
    }

    private fun onFetchConnectFirst() {
        pendingRestoreText = null
        uiState.showFetchOfflineDialog = false

        // Home is where connecting happens; the restore is cancelled.
        startActivity(MainActivity::class.intent)
    }

    private fun onFetchDirectOnce() {
        val text = pendingRestoreText
        pendingRestoreText = null
        uiState.showFetchOfflineDialog = false

        if (text == null) return

        lifecycleScope.launch {
            uiState.working = true

            try {
                doRestore(
                    text,
                    directOnce = true,
                    switchActive = pendingSwitchActive,
                )
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_invalid),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    override suspend fun main() {
        // No design events to handle; all work is driven from the UI
        // callbacks in onCreate (lifecycleScope) above.
    }

    /** Reload the automatic backup file list into the UI state (1.5.1). */
    private fun refreshAutoBackups() {
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { listAutoBackups() }
            uiState.autoBackups = files
        }
    }

    /**
     * Export one automatic backup (1.5.1): read the file and hand it to
     * the same system file picker the manual export uses, so the user
     * chooses where it goes. No FileProvider change needed.
     *
     * With the backup-encryption switch on (1.7.24) this manual
     * export out of the private directory is encrypted too — the
     * switch would be a lie if this path stayed plain. The stored
     * automatic backups themselves stay plain (private directory).
     */
    private fun onExportAutoBackup(file: AutoBackupFile) {
        if (uiState.working) return

        if (uiStore.privacyBackupEncrypt) {
            pendingAutoExport = file
            uiState.showExportPasswordDialog = true
            return
        }

        lifecycleScope.launch {
            uiState.working = true
            var pickerOpen = false

            try {
                val bytes = withContext(Dispatchers.IO) {
                    File(autoBackupDir(), file.name).readBytes()
                }

                launchExport(bytes, file.name)
                pickerOpen = true
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                // #124: once the picker is open, working stays
                // true until its callback — clearing it here let
                // a second export overwrite the first.
                if (!pickerOpen) uiState.working = false
            }
        }
    }

    /** Delete one automatic backup (1.5.1); the UI already asked twice. */
    private fun onDeleteAutoBackup(file: AutoBackupFile) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { deleteAutoBackup(file.name) }

            if (ok) {
                refreshAutoBackups()
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_auto_deleted),
                )
            } else {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_auto_delete_failed),
                )
            }
        }
    }

    /**
     * Export entry (1.7.24): with the backup-encryption switch on,
     * straight to the set-a-password dialog; with it off, a choice
     * dialog offers plain export (exactly as before) or encrypting
     * this once.
     */
    private fun onExport() {
        if (uiState.working) return

        // A cancelled auto-backup password dialog must not leak
        // into this manual export.
        pendingAutoExport = null

        if (uiStore.privacyBackupEncrypt) {
            uiState.showExportPasswordDialog = true
        } else {
            uiState.showExportChoiceDialog = true
        }
    }

    private fun onExportPlain() {
        doExport(password = null)
    }

    private fun onExportEncrypted(password: String) {
        val autoFile = pendingAutoExport
        pendingAutoExport = null

        if (autoFile != null) {
            doExportAutoBackupEncrypted(autoFile, password)
        } else {
            doExport(password = password)
        }
    }

    /** Encrypt one automatic backup file out (1.7.24). */
    private fun doExportAutoBackupEncrypted(
        file: AutoBackupFile,
        password: String,
    ) {
        if (uiState.working) return

        lifecycleScope.launch {
            uiState.working = true
            var pickerOpen = false

            try {
                val text = withContext(Dispatchers.IO) {
                    val plain = File(autoBackupDir(), file.name)
                        .readText()
                    encryptBackupJson(plain, password).toString(2)
                }

                launchExport(
                    text.toByteArray(Charsets.UTF_8),
                    file.name,
                )
                pickerOpen = true
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                if (!pickerOpen) uiState.working = false
            }
        }
    }

    private fun doExport(password: String?) {
        if (uiState.working) return

        lifecycleScope.launch {
            uiState.working = true
            var pickerOpen = false

            try {
                val profiles = withProfile { queryAll() }
                val versionName = packageManager
                    .getPackageInfo(packageName, 0).versionName ?: ""

                val text = withContext(Dispatchers.IO) {
                    val json = buildBackupJson(
                        this@BackupActivity,
                        uiStore,
                        profiles,
                        versionName,
                    )
                    if (password == null) {
                        json.toString(2)
                    } else {
                        encryptBackupJson(json.toString(), password)
                            .toString(2)
                    }
                }

                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                launchExport(
                    text.toByteArray(Charsets.UTF_8),
                    "TuxunDL-backup-$stamp.json",
                )
                pickerOpen = true
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                if (!pickerOpen) uiState.working = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // #124: a fresh entry (not a rotation / process-death
        // rebuild, which carry a saved state and may still get
        // the picker callback) drops any staged export a killed
        // session left behind — it can hold subscription links.
        if (savedInstanceState == null) {
            runCatching { pendingExportFile().delete() }
        }

        uiState.autoBackupEnabled = uiStore.autoBackupEnabled
        uiState.lastAutoBackupAt = uiStore.lastAutoBackupAt

        refreshAutoBackups()

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    BackupScreen(
                        state = uiState,
                        onExport = { onExport() },
                        onImport = { importLauncher.launch(arrayOf("application/json")) },
                        onAutoBackupToggle = { enabled ->
                            uiStore.autoBackupEnabled = enabled
                            uiState.autoBackupEnabled = enabled
                        },
                        onExportAutoBackup = { file -> onExportAutoBackup(file) },
                        onDeleteAutoBackup = { file -> onDeleteAutoBackup(file) },
                        onBack = { finish() },
                        onFetchConnectFirst = { onFetchConnectFirst() },
                        onFetchDirectOnce = { onFetchDirectOnce() },
                        onFetchOfflineDismiss = {
                            pendingRestoreText = null
                            uiState.showFetchOfflineDialog = false
                        },
                        onExportPlain = { onExportPlain() },
                        onExportEncrypted = { password ->
                            onExportEncrypted(password)
                        },
                        onImportPassword = { password ->
                            onImportPassword(password)
                        },
                        onImportPasswordDismiss = {
                            pendingEncryptedText = null
                            uiState.importPasswordError = false
                            uiState.showImportPasswordDialog = false
                        },
                    )

                    // #70: import preview, above the backup page.
                    preview?.let { parsed ->
                        BackupPreviewDialog(
                            preview = parsed,
                            onConfirm = { switchActive ->
                                onPreviewConfirm(switchActive)
                            },
                            onDismiss = { onPreviewDismiss() },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Import preview (#70): the subscriptions the backup carries
 * (name + host), the sections that would overwrite current
 * settings, and a separate checkbox for switching to the backup's
 * active profile (default on, the old behaviour). The list
 * scrolls and long names/hosts ellipsize, so a large backup
 * cannot push the buttons off screen. Confirming is the first
 * moment anything is fetched or written; cancelling drops the
 * backup with zero side effects.
 */
@Composable
private fun BackupPreviewDialog(
    preview: BackupPreview,
    onConfirm: (switchActive: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var switchActive by mutableStateOf(true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.backup_preview_title))
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .overscrollVerticalScroll(),
            ) {
                Text(
                    text = stringResource(
                        R.string.backup_preview_profiles,
                        preview.profiles.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (preview.profiles.isEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.backup_preview_no_profiles,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                preview.profiles.forEach { profile ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    ) {
                        Text(
                            text = if (profile.active) {
                                profile.name + stringResource(
                                    R.string
                                        .backup_preview_active_suffix,
                                )
                            } else {
                                profile.name
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = profile.host.ifEmpty { profile.type },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val overwrites = mutableListOf<String>()
                if (preview.hasDns) {
                    overwrites += stringResource(
                        R.string.backup_preview_dns,
                    )
                }
                if (preview.rulesCount > 0) {
                    overwrites += stringResource(
                        R.string.backup_preview_rules,
                        preview.rulesCount,
                    )
                }
                if (preview.hasService) {
                    overwrites += stringResource(
                        R.string.backup_preview_service,
                    )
                }
                if (preview.favoritesCount > 0) {
                    overwrites += stringResource(
                        R.string.backup_preview_favorites,
                        preview.favoritesCount,
                    )
                }
                if (preview.hasPrefs) {
                    overwrites += stringResource(
                        R.string.backup_preview_prefs,
                    )
                }
                if (preview.hasPrivacy) {
                    overwrites += stringResource(
                        R.string.backup_preview_privacy,
                    )
                }
                if (overwrites.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.backup_preview_overwrite_title,
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                    overwrites.forEach { item ->
                        Text(
                            text = "• $item",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                if (preview.hasActiveProfile) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = switchActive,
                            onCheckedChange = { switchActive = it },
                        )
                        Text(
                            text = stringResource(
                                R.string.backup_preview_switch_active,
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(switchActive) }) {
                Text(
                    text = stringResource(
                        R.string.backup_preview_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(
                        com.tuxundl.android.design.R.string.cancel,
                    ),
                )
            }
        },
    )
}

/** Backup import ceiling in MB (#96; same 512 MB cap as Geo import). */
private const val MAX_BACKUP_IMPORT_MB = 512

/** Staged pending-export file in cacheDir (#124). */
private const val PENDING_EXPORT_FILE = "pending-backup-export.json"
