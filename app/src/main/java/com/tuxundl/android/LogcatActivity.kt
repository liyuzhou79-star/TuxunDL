package com.tuxundl.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import com.tuxundl.android.common.compat.startForegroundServiceCompat
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.fileName
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.ticker
import com.tuxundl.android.core.model.LogMessage
import com.tuxundl.android.design.LogcatDesign
import com.tuxundl.android.design.dialog.withModelProgressBar
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.model.LogFile
import com.tuxundl.android.log.LogcatFilter
import com.tuxundl.android.log.LogcatReader
import com.tuxundl.android.ui.LogcatScreen
import com.tuxundl.android.ui.LogcatUiState
import com.tuxundl.android.ui.filterLogMessages
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.logsDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.tuxundl.android.design.R

class LogcatActivity : BaseActivity<LogcatDesign>() {
    private var conn: ServiceConnection? = null

    private val uiState = LogcatUiState()
    private val uiRequests = Channel<LogcatDesign.Request>(Channel.UNLIMITED)

    /** In-flight filter run; a newer keystroke cancels the older one. */
    private var filterJob: Job? = null

    private var snapshotFailureShown = false

    /**
     * Recompute the visible list off the main thread, so typing or a
     * 500ms streaming tick never stalls the UI on a long log.
     * Filtering only affects what is shown; the stored log is untouched.
     */
    private fun refreshFiltered() {
        filterJob?.cancel()

        val messages = uiState.messages
        val query = uiState.searchQuery
        val level = uiState.levelFilter

        filterJob = launch(Dispatchers.Default) {
            runCatching {
                val filtered = filterLogMessages(messages, query, level)

                withContext(Dispatchers.Main) {
                    uiState.filteredMessages = filtered
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
        }
    }

    override suspend fun main() {
        val fileName = intent?.fileName

        if (fileName != null) {
            val file = LogFile.parseFromFileName(fileName) ?: return showInvalid()

            return mainLocalFile(file)
        }

        return mainStreaming()
    }

    private suspend fun mainLocalFile(file: LogFile) {
        val messages = try {
            LogcatReader(this, file).readAll()
        } catch (e: Exception) {
            Log.e("Fail to read log file ${file.fileName}: ${e.message}")
            return showInvalid()
        }

        uiState.streaming = false
        uiState.logFileName = file.fileName
        uiState.messages = messages
        refreshFiltered()

        while (isActive) {
            when (uiRequests.receive()) {
                LogcatDesign.Request.Delete -> {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            logsDir.resolve(file.fileName).delete()
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }

                    finish()
                }
                LogcatDesign.Request.Export -> {
                    runCatching {
                    val output = startActivityForResult(
                        ActivityResultContracts.CreateDocument("text/plain"),
                        file.fileName
                    )

                    if (output != null) {
                        try {
                            withContext(Dispatchers.IO) {
                                writeLogTo(messages, file, output)
                            }

                            launch {
                                uiState.snackbarHostState.showSnackbar(
                                    message = getString(R.string.file_exported),
                                    duration = SnackbarDuration.Long,
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            showOperationFailed(e)
                        }
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }
                }
                LogcatDesign.Request.Share -> {
                    shareLog(messages, file.date)
                }
                else -> Unit
            }
        }
    }

    private suspend fun mainStreaming() {
        uiState.streaming = true

        // #88: a dead log service toasts and exits instead of
        // crashing or hanging on a blank page.
        val logcat = runCatching {
            startForegroundServiceCompat(LogcatService::class.intent)
            bindLogcatService()
        }.onFailure { e ->
            // withTimeout's TimeoutCancellationException is a
            // CancellationException too; only a real scope
            // cancellation (isActive false) is rethrown.
            if (e is CancellationException && !isActive) throw e
            Toast.makeText(
                this,
                com.tuxundl.android.R.string.logcat_service_unavailable,
                Toast.LENGTH_LONG,
            ).show()
        }.getOrNull() ?: return finish()
        val ticker = ticker(500)

        var initial = true

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                uiRequests.onReceive {
                    runCatching {
                        when (it) {
                            LogcatDesign.Request.Close -> {
                                stopService(LogcatService::class.intent)
                                // #150: the list page stays on the
                                // stack now; clear back to it instead
                                // of stacking a second copy.
                                startActivity(
                                    LogsActivity::class.intent.addFlags(
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                                    ),
                                )
                                finish()
                            }
                            LogcatDesign.Request.Share -> {
                                shareLog(uiState.messages, Date())
                            }
                            else -> Unit
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        // #73: a snapshot failure keeps the old
                        // messages; warn once, not every 500ms.
                        runCatching {
                            val snapshot = logcat.snapshot(initial)
                                ?: return@runCatching

                            uiState.messages = snapshot.messages
                            refreshFiltered()

                            initial = false
                            snapshotFailureShown = false
                        }.onFailure { e ->
                            if (e is CancellationException) throw e
                            if (!snapshotFailureShown) {
                                snapshotFailureShown = true
                                showOperationFailed(e)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        conn?.apply(this::unbindService)

        super.onDestroy()
    }

    // #88: as? null/type check plus a 10s timeout; bindService
    // returning false or throwing fails fast instead of hanging.
    private suspend fun bindLogcatService(): LogcatService {
        return withTimeout(10_000) {
            suspendCancellableCoroutine { ctx ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        val srv = service?.queryLocalInterface("")
                            as? LogcatService

                        if (!ctx.isActive) return
                        if (srv == null) {
                            ctx.resumeWithException(
                                IllegalStateException("Logcat service unavailable"),
                            )
                        } else {
                            ctx.resume(srv)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (conn === this) {
                            conn = null
                        }
                    }
                }

                conn = connection
                ctx.invokeOnCancellation {
                    runCatching { unbindService(connection) }
                    if (conn === connection) {
                        conn = null
                    }
                }

                val bound = try {
                    bindService(
                        LogcatService::class.intent,
                        connection,
                        Context.BIND_AUTO_CREATE,
                    )
                } catch (e: Exception) {
                    if (conn === connection) {
                        conn = null
                    }
                    if (ctx.isActive) {
                        ctx.resumeWithException(e)
                    }
                    false
                }

                if (!bound && ctx.isActive) {
                    // Not registered with the system: onDestroy
                    // must not try to unbind it.
                    if (conn === connection) {
                        conn = null
                    }
                    ctx.resumeWithException(
                        IllegalStateException("Logcat service unavailable"),
                    )
                }
            }
        }
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun writeLogTo(messages: List<LogMessage>, file: LogFile, uri: Uri) {
        LogcatFilter(OutputStreamWriter(contentResolver.openOutputStream(uri)), this).use {
            withContext(Dispatchers.Main) {
                withModelProgressBar {
                    configure {
                        isIndeterminate = true
                        max = messages.size
                    }

                    withContext(Dispatchers.IO) {
                        it.writeHeader(file.date)

                        messages.forEachIndexed { idx, msg ->
                            configure {
                                isIndeterminate = false
                                progress = idx
                            }

                            it.writeMessage(msg)
                        }
                    }
                }
            }
        }
    }

    /**
     * Write [messages] to a .txt in the cache dir and hand it to the
     * system share sheet (1.3.2). The file is served through
     * FileProvider; it never leaves the app cache except via the
     * share target the user picks.
     */
    private suspend fun shareLog(messages: List<LogMessage>, date: Date) {
        try {
            val file = withContext(Dispatchers.IO) {
                val dir = cacheDir.resolve("share").apply { mkdirs() }
                val name = "tuxundl-log-" +
                    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(date) + ".txt"
                val target = dir.resolve(name)

                LogcatFilter(
                    OutputStreamWriter(FileOutputStream(target)),
                    this@LogcatActivity,
                ).use {
                    it.writeHeader(date)

                    messages.forEach { msg -> it.writeMessage(msg) }
                }

                target
            }

            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)

            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    getString(com.tuxundl.android.R.string.share_log),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showOperationFailed(e)
        }
    }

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

    private fun showInvalid() {
        Toast.makeText(this, R.string.invalid_log_file, Toast.LENGTH_LONG).show()
        // #147: do not strand the user on a blank log page.
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Restore the saved level filter before the first frame.
        uiState.levelFilter = uiStore.logLevelFilter

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    LogcatScreen(
                        state = uiState,
                        onRequest = { request -> uiRequests.trySend(request) },
                        onSearchQueryChange = { refreshFiltered() },
                        onLevelFilterChange = {
                            // Persist the choice so it survives reopening.
                            uiStore.logLevelFilter = it
                            refreshFiltered()
                        },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
