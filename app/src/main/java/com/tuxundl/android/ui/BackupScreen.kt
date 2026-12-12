package com.tuxundl.android.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.R as DesignR
import com.tuxundl.android.util.AutoBackupFile
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** State for the backup & restore screen. */
class BackupUiState {
    var working by mutableStateOf(false)

    /** Weekly automatic backup switch (mirrors UiStore). */
    var autoBackupEnabled by mutableStateOf(false)

    /** Epoch millis of the last automatic backup; 0 = never. */
    var lastAutoBackupAt by mutableStateOf(0L)

    /** Automatic backup files on this device, newest first (1.5.1). */
    var autoBackups by mutableStateOf<List<AutoBackupFile>>(emptyList())

    /** Lines shown in the result dialog after a restore (or export). */
    var resultLines by mutableStateOf<List<String>?>(null)

    /** Offline fetch-via-proxy dialog is showing (1.7.22). */
    var showFetchOfflineDialog by mutableStateOf(false)

    /** Export choice dialog (encrypt switch off, 1.7.24). */
    var showExportChoiceDialog by mutableStateOf(false)

    /** Set-a-password dialog before an encrypted export (1.7.24). */
    var showExportPasswordDialog by mutableStateOf(false)

    /** Enter-the-password dialog for an encrypted import (1.7.24). */
    var showImportPasswordDialog by mutableStateOf(false)

    /** Last import password was wrong; shown inside the dialog. */
    var importPasswordError by mutableStateOf(false)

    val snackbarHostState = SnackbarHostState()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
    state: BackupUiState,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onAutoBackupToggle: (Boolean) -> Unit,
    onExportAutoBackup: (AutoBackupFile) -> Unit,
    onDeleteAutoBackup: (AutoBackupFile) -> Unit,
    onBack: () -> Unit,
    onFetchConnectFirst: () -> Unit = {},
    onFetchDirectOnce: () -> Unit = {},
    onFetchOfflineDismiss: () -> Unit = {},
    onExportPlain: () -> Unit = {},
    onExportEncrypted: (String) -> Unit = {},
    onImportPassword: (String) -> Unit = {},
    onImportPasswordDismiss: () -> Unit = {},
) {
    // Delete needs two taps within 3 seconds; the arming auto-expires.
    var deleteArmedName by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(deleteArmedName) {
        if (deleteArmedName != null) {
            delay(3000)
            deleteArmedName = null
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(state.snackbarHostState) },
        topBar = {
            SubTopBar(
                title = stringResource(R.string.backup_restore),
                onBack = onBack,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .tuxunPageEnter()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SectionCard(title = stringResource(R.string.backup_restore)) {
                Text(
                    text = stringResource(R.string.backup_warning),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }

            SectionCard(title = stringResource(R.string.backup_export)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.backup_export_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val exportInteraction = remember { MutableInteractionSource() }
                    Button(
                        onClick = onExport,
                        enabled = !state.working,
                        interactionSource = exportInteraction,
                        modifier = Modifier
                            .fillMaxWidth()
                            .tuxunPressScale(exportInteraction, pressedScale = 0.97f),
                    ) {
                        Text(text = stringResource(R.string.backup_export))
                    }
                }
            }

            SectionCard(title = stringResource(R.string.backup_import)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.backup_import_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val importInteraction = remember { MutableInteractionSource() }
                    OutlinedButton(
                        onClick = onImport,
                        enabled = !state.working,
                        interactionSource = importInteraction,
                        modifier = Modifier
                            .fillMaxWidth()
                            .tuxunPressScale(importInteraction, pressedScale = 0.97f),
                    ) {
                        Text(text = stringResource(R.string.backup_import))
                    }
                }
            }

            SectionCard(title = stringResource(R.string.backup_auto_title)) {
                Text(
                    text = stringResource(R.string.backup_auto_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                SwitchRow(
                    title = stringResource(R.string.backup_auto_switch),
                    summary = if (state.lastAutoBackupAt > 0L) {
                        stringResource(
                            R.string.backup_auto_last,
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                                .format(Date(state.lastAutoBackupAt)),
                        )
                    } else {
                        stringResource(R.string.backup_auto_never)
                    },
                    checked = state.autoBackupEnabled,
                    onCheckedChange = onAutoBackupToggle,
                )
            }

            SectionCard(title = stringResource(R.string.backup_auto_files_title)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.backup_auto_files_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.autoBackups.isEmpty()) {
                        Text(
                            text = stringResource(R.string.backup_auto_files_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        state.autoBackups.forEach { file ->
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = SimpleDateFormat(
                                        "yyyy-MM-dd HH:mm",
                                        Locale.getDefault(),
                                    ).format(Date(file.lastModified)),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    text = file.name + " · " + formatAutoBackupSize(file.sizeBytes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = { onExportAutoBackup(file) },
                                        enabled = !state.working,
                                    ) {
                                        Text(text = stringResource(R.string.backup_auto_export))
                                    }
                                    TextButton(
                                        onClick = {
                                            if (deleteArmedName == file.name) {
                                                deleteArmedName = null
                                                onDeleteAutoBackup(file)
                                            } else {
                                                deleteArmedName = file.name
                                            }
                                        },
                                        enabled = !state.working,
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (deleteArmedName == file.name) {
                                                    R.string.backup_auto_delete_confirm
                                                } else {
                                                    R.string.backup_auto_delete
                                                },
                                            ),
                                            color = if (deleteArmedName == file.name) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (state.working) {
                Spacer(modifier = Modifier.height(16.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(R.string.backup_working),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (state.showFetchOfflineDialog) {
        FetchOfflineDialog(
            onConnectFirst = onFetchConnectFirst,
            onDirectOnce = onFetchDirectOnce,
            onDismiss = onFetchOfflineDismiss,
        )
    }

    if (state.showExportChoiceDialog) {
        ExportChoiceDialog(
            onPlain = {
                state.showExportChoiceDialog = false
                onExportPlain()
            },
            onEncrypted = {
                state.showExportChoiceDialog = false
                state.showExportPasswordDialog = true
            },
            onDismiss = { state.showExportChoiceDialog = false },
        )
    }

    if (state.showExportPasswordDialog) {
        ExportPasswordDialog(
            onConfirm = { password ->
                state.showExportPasswordDialog = false
                onExportEncrypted(password)
            },
            onDismiss = { state.showExportPasswordDialog = false },
        )
    }

    if (state.showImportPasswordDialog) {
        ImportPasswordDialog(
            passwordError = state.importPasswordError,
            onConfirm = onImportPassword,
            onDismiss = onImportPasswordDismiss,
        )
    }

    val lines = state.resultLines
    if (lines != null) {
        AlertDialog(
            onDismissRequest = { state.resultLines = null },
            title = { Text(text = stringResource(R.string.backup_restore)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    lines.forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { state.resultLines = null }) {
                    Text(text = stringResource(DesignR.string.ok))
                }
            },
        )
    }
}

/** Human-readable file size for the automatic backup list (1.5.1). */
private fun formatAutoBackupSize(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024f)
        else -> "%.1f MB".format(bytes / (1024f * 1024f))
    }
}

/**
 * Export choice when the backup-encryption switch is off (1.7.24):
 * plain export exactly as before, or tick "encrypt this once" to
 * set a password for this file only (the switch stays off).
 */
@Composable
private fun ExportChoiceDialog(
    onPlain: () -> Unit,
    onEncrypted: () -> Unit,
    onDismiss: () -> Unit,
) {
    var encryptOnce by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.backup_export)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.backup_export_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = encryptOnce,
                            role = Role.Checkbox,
                            onValueChange = { encryptOnce = it },
                        )
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = encryptOnce,
                        onCheckedChange = null,
                    )
                    Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                    Text(
                        text = stringResource(
                            R.string.privacy_backup_encrypt_once,
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                if (encryptOnce) {
                    Text(
                        text = stringResource(
                            R.string.privacy_backup_password_warn,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (encryptOnce) onEncrypted() else onPlain()
                },
            ) {
                Text(
                    text = stringResource(
                        if (encryptOnce) {
                            R.string.privacy_backup_encrypt_once
                        } else {
                            R.string.backup_export
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/** One password field with a show/hide toggle (1.7.24). */
@Composable
private fun BackupPasswordField(
    value: String,
    labelRes: Int,
    isError: Boolean,
    onValueChange: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(text = stringResource(labelRes)) },
        singleLine = true,
        isError = isError,
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
        ),
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) {
                Text(
                    text = stringResource(
                        if (visible) {
                            R.string.privacy_backup_password_hide
                        } else {
                            R.string.privacy_backup_password_show
                        },
                    ),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Set the export password (1.7.24): password + confirmation, at
 * least 8 characters and matching, or the export button stays
 * disabled. The warning says plainly that a forgotten password
 * cannot be recovered.
 */
@Composable
private fun ExportPasswordDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    // #127: 8, not 6 — a 6-digit password is offline-guessable
    // even at 210,000 PBKDF2 iterations.
    val tooShort = password.length < 8
    val mismatch = confirm.isNotEmpty() && confirm != password
    val valid = !tooShort && confirm == password

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.privacy_backup_encrypt_once))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(
                        R.string.privacy_backup_password_warn,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                BackupPasswordField(
                    value = password,
                    labelRes = R.string.privacy_backup_password,
                    isError = password.isNotEmpty() && tooShort,
                    onValueChange = { password = it },
                )
                BackupPasswordField(
                    value = confirm,
                    labelRes = R.string.privacy_backup_password_confirm,
                    isError = mismatch,
                    onValueChange = { confirm = it },
                )
                if (password.isNotEmpty() && tooShort) {
                    Text(
                        text = stringResource(
                            R.string.privacy_backup_password_too_short,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (mismatch) {
                    Text(
                        text = stringResource(
                            R.string.privacy_backup_password_mismatch,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(password) },
                enabled = valid,
            ) {
                Text(
                    text = stringResource(
                        R.string.privacy_backup_encrypt_once,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/**
 * Enter the password of an encrypted backup being imported
 * (1.7.24). A wrong password only shows the error inside this
 * dialog; nothing is restored until decryption succeeds.
 */
@Composable
private fun ImportPasswordDialog(
    passwordError: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.backup_import)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BackupPasswordField(
                    value = password,
                    labelRes = R.string.privacy_backup_password,
                    isError = passwordError,
                    onValueChange = { password = it },
                )
                if (passwordError) {
                    Text(
                        text = stringResource(
                            R.string.privacy_backup_password_wrong,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(password) },
                enabled = password.isNotEmpty(),
            ) {
                Text(text = stringResource(R.string.backup_import))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}
