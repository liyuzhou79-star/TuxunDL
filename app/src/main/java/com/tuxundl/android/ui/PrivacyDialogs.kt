package com.tuxundl.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.design.R as DesignR

/**
 * Hide-icon dialogs shared by the settings home and the More
 * Privacy page (1.7.21): extracted from SettingsScreen.kt so both
 * pages explain the way back in with the exact same words.
 */

/**
 * Turning the hide-icon switch on first explains the recovery code
 * and the fallback path (1.7.20) — it is the one switch that can
 * lock the user out of the app.
 */
@Composable
internal fun HideIconConfirmDialog(
    recoveryCode: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.hide_icon_confirm_title)) },
        text = {
            Text(
                text = stringResource(
                    R.string.hide_icon_confirm_body,
                    recoveryCode.ifEmpty { UiStore.DEFAULT_RECOVERY_CODE },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(R.string.hide_icon_confirm_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/** Edit the custom dialer recovery code (4–10 digits, 1.7.20). */
@Composable
internal fun RecoveryCodeEditorDialog(
    recoveryCode: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var codeInput by remember { mutableStateOf(recoveryCode) }
    var codeError by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.recovery_code_edit_title))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.recovery_code_edit_hint),
                )
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { input ->
                        codeInput = input.filter { it.isDigit() }.take(10)
                        codeError = false
                    },
                    singleLine = true,
                    isError = codeError,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (codeError) {
                    Text(
                        text = stringResource(
                            R.string.recovery_code_edit_error,
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (recoveryCode.isNotEmpty()) {
                    TextButton(onClick = { onSave("") }) {
                        Text(
                            text = stringResource(
                                R.string.recovery_code_reset_default,
                            ),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (codeInput.length in 4..10) {
                        onSave(codeInput)
                    } else {
                        codeError = true
                    }
                },
            ) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}
