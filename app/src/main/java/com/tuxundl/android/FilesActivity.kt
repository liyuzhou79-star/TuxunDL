@file:Suppress("BlockingMethodInNonBlockingContext")

package com.tuxundl.android

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import com.tuxundl.android.common.util.grantPermissions
import com.tuxundl.android.common.util.ticker
import com.tuxundl.android.common.util.uuid
import com.tuxundl.android.design.FilesDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.model.File
import com.tuxundl.android.remote.FilesClient
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.ui.FilesScreen
import com.tuxundl.android.ui.FilesUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.FileTooLargeException
import com.tuxundl.android.util.fileName
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.Stack
import java.util.concurrent.TimeUnit

class FilesActivity : BaseActivity<FilesDesign>() {
    private val uiState = FilesUiState()
    private val uiRequests = Channel<FilesDesign.Request>(Channel.UNLIMITED)

    private lateinit var client: FilesClient
    private lateinit var root: String
    private val stack = Stack<String>()

    private var pendingImportUri: Uri? = null

    override suspend fun main() {
        val uuid = intent.uuid ?: return finish()
        // #73: a dead profile service must not crash the page open.
        val profile = runCatching {
            withProfile { queryByUUID(uuid) }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Toast.makeText(
                this,
                getString(
                    R.string.operation_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                Toast.LENGTH_LONG,
            ).show()
        }.getOrNull() ?: return finish()
        root = uuid.toString()

        client = FilesClient(this)

        uiState.configurationEditable = profile.type != Profile.Type.Url
        fetch()

        val ticker = ticker(TimeUnit.MINUTES.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ActivityStop -> {
                            fetch()
                        }
                        else -> Unit
                    }
                }
                uiRequests.onReceive {
                    try {
                        when (it) {
                            FilesDesign.Request.PopStack -> {
                                if (stack.empty()) {
                                    finish()
                                } else {
                                    stack.pop()
                                }
                            }
                            is FilesDesign.Request.OpenDirectory -> {
                                stack.push(it.file.id)
                            }
                            is FilesDesign.Request.OpenFile -> {
                                startActivityForResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                    Intent(Intent.ACTION_VIEW).setDataAndType(
                                        client.buildDocumentUri(it.file.id),
                                        "text/plain"
                                    ).grantPermissions()
                                )
                            }
                            is FilesDesign.Request.DeleteFile -> {
                                client.deleteDocument(it.file.id)
                            }
                            is FilesDesign.Request.RenameFile -> {
                                // Handled by the Compose rename dialog instead:
                                // it calls renameFile() after the user confirms.
                                uiState.renameFile = it.file
                            }
                            is FilesDesign.Request.ImportFile -> {
                                val uri: Uri? = startActivityForResult(
                                    ActivityResultContracts.GetContent(),
                                    "*/*"
                                )

                                if (uri != null) {
                                    if (it.file == null) {
                                        pendingImportUri = uri
                                        // The picked file's real
                                        // name, not the content
                                        // Uri's trailing id
                                        // (1.7.50).
                                        uiState.importNameDefault =
                                            displayName(uri)
                                                ?: uri.fileName
                                                ?: "File"
                                    } else {
                                        // Importing onto a file
                                        // replaces it whatever the
                                        // picked file is called —
                                        // onto config.yaml it lands
                                        // as config.yaml. The cap
                                        // matches the core's: 32 MiB
                                        // for the configuration,
                                        // 64 MiB for provider files.
                                        client.copyDocument(
                                            it.file!!.id,
                                            uri,
                                            if (stack.empty()) {
                                                CONFIG_MAX_BYTES
                                            } else {
                                                PROVIDER_MAX_BYTES
                                            },
                                        )
                                    }
                                }
                            }
                            is FilesDesign.Request.ExportFile -> {
                                val uri: Uri? = startActivityForResult(
                                    ActivityResultContracts.CreateDocument("text/plain"),
                                    it.file.name
                                )

                                if (uri != null) {
                                    client.copyDocument(uri, it.file.id)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showError(e)
                    }

                    fetch()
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
        if (!::client.isInitialized || !::root.isInitialized) return

        // #87: a failed listing keeps the old list on screen and
        // must never kill the event loop.
        runCatching {
            val documentId = stack.lastOrNull() ?: root
            // #155: always show the full listing. A 0-byte
            // config.yaml used to hide every other file, leaving
            // them impossible to view, export or delete exactly
            // when the configuration was already broken.
            val files = client.list(documentId)

            uiState.files = files
            uiState.currentInBaseDir = stack.empty()
        }.onFailure { e ->
            if (e is CancellationException) throw e
            showError(e)
        }
    }

    private fun renameFile(file: File, newName: String) {
        launch {
            try {
                client.renameDocument(file.id, newName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e)
            }

            fetch()
        }
    }

    private fun importWithName(name: String) {
        val uri = pendingImportUri ?: return
        pendingImportUri = null

        // #87: the root directory has an empty stack; importing
        // there targets root itself, not stack.last().
        val documentId = stack.lastOrNull() ?: root

        launch {
            try {
                client.importDocument(
                    documentId,
                    uri,
                    name,
                    PROVIDER_MAX_BYTES,
                )

                // 1.7.50: a new file can only land in providers/,
                // so importing the main configuration here (under
                // any name) leaves config.yaml empty and the save
                // then fails with no hint why. The import itself
                // is legitimate — provider files live here — so it
                // stands; just say where the configuration has to
                // go while config.yaml is still empty.
                val config = client.list(root)
                    .firstOrNull { it.id == "$root/config.yaml" }
                if (config == null || config.size == 0L) {
                    showMessage(
                        getString(
                            R.string.import_file_not_config_hint,
                            name,
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e)
            }

            fetch()
        }
    }

    /** The picked document's display name, when the provider has one. */
    private fun displayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(
                    OpenableColumns.DISPLAY_NAME
                )
                if (index >= 0 && cursor.moveToFirst()) {
                    cursor.getString(index)
                        ?.substringAfterLast('/')
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    // #95: showSnackbar suspends for seconds; it runs in a child
    // coroutine so the select loop keeps handling events.
    private fun showError(e: Throwable) {
        // 1.7.50: the size cap is said in the user's language with
        // the limit, not as a raw English exception message.
        val message = if (e is FileTooLargeException) {
            getString(
                R.string.import_file_too_large,
                (e.maxBytes / (1024 * 1024)).toInt(),
            )
        } else {
            e.message ?: "Unknown"
        }
        showMessage(message)
    }

    private fun showMessage(message: String) {
        launch {
            uiState.snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long,
            )
        }
    }

    private companion object {
        // The core's caps (maxConfigBytes / maxProviderBytes):
        // config.yaml at most 32 MiB, provider files 64 MiB.
        const val CONFIG_MAX_BYTES = 32L * 1024 * 1024
        const val PROVIDER_MAX_BYTES = 64L * 1024 * 1024
    }

    override fun onBackPressed() {
        uiRequests.trySend(FilesDesign.Request.PopStack)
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
                    FilesScreen(
                        state = uiState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onRenameConfirmed = { file, name -> renameFile(file, name) },
                        onImportNameConfirmed = { name -> importWithName(name) },
                        onBack = { onBackPressed() },
                    )
                }
            }
        }
    }
}
