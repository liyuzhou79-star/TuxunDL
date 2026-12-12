package com.tuxundl.android

import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.lifecycle.lifecycleScope
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.ui.BackupScreen
import com.tuxundl.android.ui.BackupUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.AutoBackupFile
import com.tuxundl.android.util.BackupPasswordException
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

    /** Bytes of the backup waiting to be written by the file picker. */
    private var pendingExport: ByteArray? = null

    /** Backup text held back by the offline dialog (1.7.22). */
    private var pendingRestoreText: String? = null

    /** Encrypted envelope waiting for its password (1.7.24). */
    private var pendingEncryptedText: String? = null

    /** Auto backup waiting for an export password (1.7.24). */
    private var pendingAutoExport: AutoBackupFile? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        lifecycleScope.launch {
            val bytes = pendingExport
            pendingExport = null

            if (uri == null || bytes == null) return@launch

            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("Cannot open output")
                }
            }.isSuccess

            if (ok) {
                uiState.resultLines = listOf(getString(R.string.backup_exported))
            } else {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            }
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
                        it.readBytes().decodeToString()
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
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_invalid),
                )
            } finally {
                uiState.working = false
            }
        }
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
     * Restore plain backup [text], asking the offline
     * fetch-via-proxy question first when it applies (1.7.22).
     * Shared by the plain import path and the decrypted path.
     */
    private suspend fun startRestore(text: String) {
        if (restoreNeedsOfflineDialog(text)) {
            pendingRestoreText = text
            uiState.showFetchOfflineDialog = true
            return
        }

        doRestore(text, directOnce = false)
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

    private suspend fun doRestore(text: String, directOnce: Boolean) {
        val result = withProfile {
            restoreBackupJson(
                this@BackupActivity,
                uiStore,
                JSONObject(text),
                this,
                directOnce = directOnce,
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
        )

        // 1.7.22: private-IP subscriptions fetched direct on
        // purpose; note it in the result.
        if (result.privateDirectProfiles > 0) {
            lines += "局域网订阅已直连：${result.privateDirectProfiles} 个"
        }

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
                doRestore(text, directOnce = true)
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

            try {
                val bytes = withContext(Dispatchers.IO) {
                    File(autoBackupDir(), file.name).readBytes()
                }

                pendingExport = bytes
                exportLauncher.launch(file.name)
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                uiState.working = false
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

            try {
                val text = withContext(Dispatchers.IO) {
                    val plain = File(autoBackupDir(), file.name)
                        .readText()
                    encryptBackupJson(plain, password).toString(2)
                }

                pendingExport = text.toByteArray(Charsets.UTF_8)
                exportLauncher.launch(file.name)
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    private fun doExport(password: String?) {
        if (uiState.working) return

        lifecycleScope.launch {
            uiState.working = true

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

                pendingExport = text.toByteArray(Charsets.UTF_8)

                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                exportLauncher.launch("TuxunDL-backup-$stamp.json")
            } catch (e: Exception) {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.backup_export_failed),
                )
            } finally {
                uiState.working = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
                }
            }
        }
    }
}
