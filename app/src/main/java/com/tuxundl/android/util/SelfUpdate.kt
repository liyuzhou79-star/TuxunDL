package com.tuxundl.android.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update downloads (1.6.1).
 *
 * Before 1.6.1 the update page handed the APK link to the browser:
 * the user left the app, downloaded from the GitHub release page and
 * installed the file by hand. Now the page can do the whole trip
 * itself — download the asset [UpdateChecker] already picked for
 * this device, verify it, and hand it to the system installer.
 *
 * Verification is two-layered, and both layers must pass before the
 * installer is ever offered:
 *
 *  1. Size: the downloaded byte count must equal the asset size the
 *     release list reported (when it reported one), so a truncated
 *     or substituted download is caught even before parsing.
 *  2. Signature + version (#207): the APK's package name must be
 *     this app's own, its versionName must equal the release the
 *     checker announced, its versionCode must be strictly newer
 *     than the installed one (no same-signature rollback), and its
 *     signing certificates must match the installed app's —
 *     compared dynamically through [PackageManager], never against
 *     a hardcoded fingerprint, and including the certificate
 *     history on API 28+ so a signing-key rotation the system
 *     itself would accept is not refused here.
 *
 * Any failure lands in [State.Failed] and the page falls back to
 * the old browser route; nothing here ever installs silently — the
 * final install confirmation is the system's own dialog, as Android
 * requires.
 *
 * Like the update checker, the download runs on this object's own
 * scope: closing the update page must not kill a download the user
 * explicitly started, and reopening the page reattaches to the same
 * state.
 */
object SelfUpdate {

    /** Why a self-update attempt failed, in user-presentable terms. */
    enum class FailReason {
        /** The download never completed (offline, blocked, timed out). */
        NETWORK,

        /** The downloaded bytes do not match the reported asset size. */
        SIZE_MISMATCH,

        /**
         * The APK is not an update of this app: different package
         * name, or signed with different certificates.
         */
        SIGNATURE_MISMATCH,

        /** Anything else (I/O errors, unparseable APK, …). */
        OTHER,
    }

    sealed interface State {
        /** The version this state belongs to; null only for [Idle]. */
        val version: String?

        object Idle : State {
            override val version: String? = null
        }

        data class Downloading(
            override val version: String,
            val downloadedBytes: Long,
            /** Expected total bytes; -1 when the server did not say. */
            val totalBytes: Long,
        ) : State

        data class Verifying(override val version: String) : State

        data class Ready(
            override val version: String,
            val file: File,
        ) : State

        data class Failed(
            override val version: String,
            val reason: FailReason,
        ) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)

    /** The one download state; the update page renders from this. */
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null

    /**
     * Monotonic download generation (#183). Every start/cancel bumps
     * it, and a download may only publish state while its generation
     * is still current — a cancelled or superseded job can never
     * resurrect itself as Ready (which would auto-open the
     * installer) or roll back a newer download's progress.
     */
    private var generation = 0L

    /**
     * The connection the in-flight download is blocked on, so
     * [cancel] can disconnect it and unblock the read instead of
     * leaving a zombie coroutine writing to the same .part file.
     */
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    /** Partial file of the in-flight download, so [cancel] can drop it. */
    @Volatile
    private var activePartial: File? = null

    /** Sidecar metadata file belonging to [activePartial]. */
    @Volatile
    private var activeMeta: File? = null

    /**
     * Version whose download finished in this process and whose
     * installer may still auto-launch exactly once (#211). Set only
     * by a download the user started now — never by a Ready state
     * restored from disk — and consumed by the first auto-launch,
     * so reopening the update page later never pops the installer
     * up unasked again.
     */
    private var pendingAutoLaunchVersion: String? = null

    /** Publish Ready, arming the one-shot auto-launch when asked. */
    private fun publishReady(
        gen: Long,
        version: String,
        file: File,
        autoLaunch: Boolean,
    ) {
        synchronized(this) {
            if (gen == generation) {
                if (autoLaunch) pendingAutoLaunchVersion = version
                _state.value = State.Ready(version, file)
            }
        }
    }

    /**
     * True exactly once after [version] finished downloading in
     * this process; the update page auto-launches the installer
     * only when this returns true (#211).
     */
    fun consumeAutoLaunch(version: String): Boolean {
        synchronized(this) {
            if (pendingAutoLaunchVersion != version) return false
            pendingAutoLaunchVersion = null
            return true
        }
    }

    /** Publish [newState] only if [gen] is still the live generation. */
    private fun publish(gen: Long, newState: State) {
        synchronized(this) {
            if (gen == generation) _state.value = newState
        }
    }

    /** True when the system will let this app start an install. */
    fun canInstall(context: Context): Boolean {
        // canRequestPackageInstalls exists from API 26; before that,
        // installing a downloaded APK goes through the legacy global
        // "unknown sources" switch and the installer handles it.
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    /** Settings page where the user allows installs from this app. */
    fun unknownSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * Start (or reattach to) the download of [info]'s APK. A call
     * for a version already downloading or already downloaded is a
     * no-op; a call after a failure retries, resuming a validated
     * partial download with a Range request when one is kept (#210).
     */
    fun start(context: Context, info: UpdateInfo) {
        // Audit #206: only an https download URL may start; a
        // non-https one converges to the same failure as a missing
        // URL below instead of being fetched.
        val url = httpsUrlOrNull(info.downloadUrl)
        val appContext = context.applicationContext

        synchronized(this) {
            val current = _state.value

            if (current.version == info.version &&
                (current is State.Downloading ||
                    current is State.Verifying ||
                    current is State.Ready)
            ) {
                return
            }

            // Supersede whatever was running: bump the generation so
            // the old job can no longer publish state, disconnect it
            // so a blocked read wakes up, and cancel it. The new job
            // joins the old one before touching the .part file, so
            // two coroutines never write it at once (#183).
            val gen = ++generation
            val previous = job
            activeConnection?.disconnect()
            previous?.cancel()

            // A missing/non-https URL no longer fails on the spot:
            // the job first reuses an already-downloaded, verified
            // file for this version when one is on disk (#210), and
            // only fails when there is nothing to reuse either.

            // Synchronous Downloading: the re-entry guard above must
            // see this attempt immediately, not after the first
            // 256 KB progress report (#183).
            _state.value = State.Downloading(
                info.version, 0L, info.downloadSize,
            )

            job = scope.launch {
                // NonCancellable: if this job is itself superseded
                // while waiting, it must still not complete before
                // the previous writer has finished, or the next job
                // joining us would start writing too early.
                withContext(NonCancellable) { previous?.join() }
                currentCoroutineContext().ensureActive()
                runDownload(appContext, info, url, gen)
            }
        }
    }

    /** Cancel an in-flight download and drop the partial file. */
    fun cancel() {
        synchronized(this) {
            // Invalidate the generation first: even if the job is
            // already past its last cancellation check (verifying /
            // renaming), it can no longer publish Ready (#183).
            generation++
            pendingAutoLaunchVersion = null
            activeConnection?.disconnect()
            job?.cancel()
            job = null

            // An explicit cancel drops the partial download (#210);
            // a network failure, by contrast, keeps it so the retry
            // can resume with a Range request. The cancelled job
            // may still hold the file open briefly — it can no
            // longer publish state (generation guard) and the next
            // download joins it before touching the path again.
            activePartial?.delete()
            activeMeta?.delete()
            activePartial = null
            activeMeta = null

            val current = _state.value
            if (current is State.Downloading || current is State.Verifying) {
                _state.value = State.Idle
            }
        }
    }

    /**
     * Recover a Ready state from disk (#210): when this version's
     * APK is already in cache/updates — downloaded before the
     * process died, say — verify it again and publish Ready
     * without re-downloading. Also prunes other versions' files.
     * Never arms the auto-launch (#211): reopening the page shows
     * the install button, it does not pop the installer up.
     * A download already in flight is left untouched.
     */
    fun restoreReady(context: Context, info: UpdateInfo) {
        val appContext = context.applicationContext
        val gen = synchronized(this) {
            val current = _state.value
            if (current is State.Downloading ||
                current is State.Verifying ||
                (current is State.Ready && current.version == info.version)
            ) {
                return
            }
            generation
        }

        scope.launch {
            val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            cleanupUpdates(dir, info.version)
            val target = File(dir, "tuxundl-update-${info.version}.apk")

            if (!target.isFile) return@launch

            val sizeOk = info.downloadSize <= 0 ||
                target.length() == info.downloadSize

            if (sizeOk && signatureMatches(appContext, target, info.version)) {
                publishReady(gen, info.version, target, autoLaunch = false)
            } else {
                // Stale or substituted file: drop it rather than
                // offering it again on the next page open. A
                // download for this version may have started in
                // the meantime — its rename target must not be
                // deleted under it.
                synchronized(this@SelfUpdate) {
                    val current = _state.value
                    if (current.version != info.version ||
                        (current !is State.Downloading &&
                            current !is State.Verifying)
                    ) {
                        target.delete()
                    }
                }
            }
        }
    }

    /**
     * Hand a verified APK to the system installer (#211). The file
     * is re-checked first — it must still exist and still pass the
     * signature + version verification, because the cache may have
     * been cleared or the file replaced since Ready was published
     * — and every step is guarded: no installer on the device or a
     * revoked permission returns false (the page falls back to the
     * browser route) instead of crashing. [version] is the release
     * the file is supposed to be; when omitted it is read back
     * from the file name this object gave it.
     */
    fun install(context: Context, file: File, version: String? = null): Boolean {
        val expected = version ?: file.name
            .removePrefix("tuxundl-update-")
            .removeSuffix(".apk")
            .takeIf { it.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")) }

        if (!file.isFile) {
            failInstall(expected, FailReason.OTHER)
            return false
        }

        if (!signatureMatches(context, file, expected)) {
            failInstall(expected, FailReason.SIGNATURE_MISMATCH)
            return false
        }

        val launched = runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            context.startActivity(intent)
        }.isSuccess

        if (!launched) failInstall(expected, FailReason.OTHER)
        return launched
    }

    /** Reflect a failed install attempt in [state] when it is ours. */
    private fun failInstall(version: String?, reason: FailReason) {
        if (version == null) return
        synchronized(this) {
            if (pendingAutoLaunchVersion == version) {
                pendingAutoLaunchVersion = null
            }
            val current = _state.value
            if (current is State.Ready && current.version == version) {
                _state.value = State.Failed(version, reason)
            }
        }
    }

    private suspend fun runDownload(
        context: Context,
        info: UpdateInfo,
        url: String?,
        gen: Long,
    ) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "tuxundl-update-${info.version}.apk")
        val partial = File(dir, "tuxundl-update-${info.version}.apk.part")
        val meta = File(dir, "tuxundl-update-${info.version}.apk.part.meta")

        activePartial = partial
        activeMeta = meta
        try {
            runDownloadInner(context, info, url, gen, dir, target, partial, meta)
        } finally {
            if (activePartial === partial) activePartial = null
            if (activeMeta === meta) activeMeta = null
        }
    }

    private suspend fun runDownloadInner(
        context: Context,
        info: UpdateInfo,
        url: String?,
        gen: Long,
        dir: File,
        target: File,
        partial: File,
        meta: File,
    ) {
        // #210: other versions' APKs and partials never accumulate;
        // only this version's files survive a download start.
        cleanupUpdates(dir, info.version)

        // #210: an already-downloaded file for this exact version
        // is reused after re-verification instead of downloading
        // the whole APK again (process death, page reopen, retry
        // after the installer was backed out of, ...).
        if (target.isFile) {
            val sizeOk = info.downloadSize <= 0 ||
                target.length() == info.downloadSize
            if (sizeOk && signatureMatches(context, target, info.version)) {
                currentCoroutineContext().ensureActive()
                publishReady(gen, info.version, target, autoLaunch = true)
                return
            }
            target.delete()
        }

        if (url == null) {
            publish(gen, State.Failed(info.version, FailReason.OTHER))
            return
        }

        // #210: a leftover .part is only resumed when its sidecar
        // proves it belongs to this version, this asset URL and
        // this expected size; anything else (asset replaced under
        // the same version, pre-resume leftover with no sidecar,
        // oversized partial) is discarded and downloaded fresh.
        preparePartial(partial, meta, info, url)

        val alreadyComplete = info.downloadSize > 0 &&
            partial.isFile && partial.length() == info.downloadSize

        if (!alreadyComplete) {
            try {
                downloadTo(url, partial, info, gen)
                currentCoroutineContext().ensureActive()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    partial.delete()
                    meta.delete()
                    throw e
                }
                if (e is DownloadTooLargeException) {
                    partial.delete()
                    meta.delete()
                    publish(
                        gen,
                        State.Failed(info.version, FailReason.SIZE_MISMATCH),
                    )
                } else {
                    // Network failure: keep .part + sidecar so the
                    // retry resumes with a Range request (#210)
                    // instead of starting a large APK from zero.
                    publish(
                        gen,
                        State.Failed(info.version, FailReason.NETWORK),
                    )
                }
                return
            }
        }

        // Verification and the rename are not cancellable by
        // themselves: re-check before each step, and publish only
        // through the generation guard, so a download cancelled
        // here never turns Ready (#183).
        currentCoroutineContext().ensureActive()
        publish(gen, State.Verifying(info.version))

        // Layer 1: exact size, when the release reported one.
        if (info.downloadSize > 0 && partial.length() != info.downloadSize) {
            partial.delete()
            meta.delete()
            publish(
                gen,
                State.Failed(info.version, FailReason.SIZE_MISMATCH),
            )
            return
        }

        // Layer 2: the APK must be an update of this very app, at
        // exactly the announced version (#207).
        if (!signatureMatches(context, partial, info.version)) {
            partial.delete()
            meta.delete()
            publish(
                gen,
                State.Failed(info.version, FailReason.SIGNATURE_MISMATCH),
            )
            return
        }

        currentCoroutineContext().ensureActive()

        if (target.exists()) target.delete()
        if (!partial.renameTo(target)) {
            partial.delete()
            meta.delete()
            publish(gen, State.Failed(info.version, FailReason.OTHER))
            return
        }
        meta.delete()

        publishReady(gen, info.version, target, autoLaunch = true)
    }

    /**
     * Delete every update file in [dir] that does not belong to
     * [keepVersion] (#210): finished APKs of superseded versions
     * and their partials/sidecars. Files not named like ours are
     * left alone.
     */
    private fun cleanupUpdates(dir: File, keepVersion: String) {
        val keep = setOf(
            "tuxundl-update-$keepVersion.apk",
            "tuxundl-update-$keepVersion.apk.part",
            "tuxundl-update-$keepVersion.apk.part.meta",
        )
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("tuxundl-update-") &&
                file.name !in keep
            ) {
                file.delete()
            }
        }
    }

    /**
     * Validate a leftover [partial] against its [meta] sidecar
     * (#210) and (re)write the sidecar for the download about to
     * run. A partial whose sidecar is missing or names a different
     * version/URL/size — or that is already larger than the asset
     * it claims to be part of — is deleted, never resumed.
     */
    private fun preparePartial(
        partial: File,
        meta: File,
        info: UpdateInfo,
        url: String,
    ) {
        val expectedMeta = "${info.version}\n$url\n${info.downloadSize}"
        if (partial.isFile) {
            val recorded = runCatching { meta.readText() }.getOrNull()
            val oversized = info.downloadSize > 0 &&
                partial.length() > info.downloadSize
            if (recorded != expectedMeta || oversized) {
                partial.delete()
            }
        }
        runCatching { meta.writeText(expectedMeta) }
    }

    /**
     * GET [url] into [dest], following redirects by hand (GitHub
     * asset URLs redirect to storage hosts) and publishing progress
     * into [state] as it goes. Every hop — the first URL and each
     * redirect target — must be https (audit #206); a downgrade or
     * a non-http scheme fails the download instead of being
     * followed. Hosts are not allow-listed, so GitHub's redirect
     * to *.githubusercontent.com keeps working.
     *
     * Resume (#210): when [dest] already holds a validated partial
     * (see preparePartial), a Range request asks for the rest.
     * A 206 whose Content-Range starts exactly at the partial size
     * appends; a 200 means the server ignored Range, so the file
     * is truncated and rewritten from zero; a 416 with the partial
     * already at the full size counts as complete; any other
     * range answer discards the partial and retries once from
     * zero. The final size + signature verification still decides
     * whether the assembled file is ever offered for install.
     */
    private suspend fun downloadTo(
        url: String,
        dest: File,
        info: UpdateInfo,
        gen: Long,
    ) {
        var currentUrl = url
        var redirects = 0
        var restartedFromZero = false

        while (true) {
            if (httpsUrlOrNull(currentUrl) == null) {
                throw java.io.IOException("non-https download URL")
            }
            val offset = if (dest.isFile) dest.length() else 0L
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            activeConnection = connection

            try {
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", "TuxunDL-Android")
                if (offset > 0) {
                    connection.setRequestProperty("Range", "bytes=$offset-")
                }

                val code = connection.responseCode

                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (location == null || ++redirects > 5) {
                        throw java.io.IOException("bad redirect")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    if (httpsUrlOrNull(currentUrl) == null) {
                        throw java.io.IOException("non-https redirect")
                    }
                    continue
                }

                if (code == 416 && offset > 0) {
                    // Range not satisfiable: complete when the
                    // partial already is the whole asset, else the
                    // partial does not belong to this asset.
                    val rangeTotal = contentRangeTotal(
                        connection.getHeaderField("Content-Range"),
                    )
                    if ((info.downloadSize > 0 &&
                            offset == info.downloadSize) ||
                        (rangeTotal > 0 && offset == rangeTotal)
                    ) {
                        publish(
                            gen,
                            State.Downloading(info.version, offset, offset),
                        )
                        return
                    }
                    if (!restartedFromZero) {
                        restartedFromZero = true
                        dest.delete()
                        currentUrl = url
                        redirects = 0
                        continue
                    }
                    throw java.io.IOException("HTTP 416")
                }

                val append: Boolean
                val startAt: Long
                when (code) {
                    HttpURLConnection.HTTP_OK -> {
                        // Fresh download, or the server ignored the
                        // Range header: rewrite from zero (#210).
                        append = false
                        startAt = 0L
                    }

                    HttpURLConnection.HTTP_PARTIAL -> {
                        val rangeStart = contentRangeStart(
                            connection.getHeaderField("Content-Range"),
                        )
                        if (rangeStart != offset) {
                            if (!restartedFromZero) {
                                restartedFromZero = true
                                dest.delete()
                                currentUrl = url
                                redirects = 0
                                continue
                            }
                            throw java.io.IOException(
                                "bad Content-Range start $rangeStart, want $offset",
                            )
                        }
                        append = offset > 0
                        startAt = offset
                    }

                    else -> throw java.io.IOException("HTTP $code")
                }

                val rangeTotal = contentRangeTotal(
                    connection.getHeaderField("Content-Range"),
                )
                val total = when {
                    info.downloadSize > 0 -> info.downloadSize
                    rangeTotal > 0 -> rangeTotal
                    append && (connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L) > 0 ->
                        startAt + (connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L)
                    (connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L) > 0 ->
                        (connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L)
                    else -> -1L
                }

                // #91: hard size ceiling, checked while streaming.
                // The expected total (release asset size, else the
                // response Content-Length) caps the download when
                // known; 500 MB caps it always, so a broken or
                // hijacked update source cannot fill the cache disk.
                val limit = if (total > 0) {
                    minOf(total, MAX_DOWNLOAD_BYTES)
                } else {
                    MAX_DOWNLOAD_BYTES
                }
                if (total > MAX_DOWNLOAD_BYTES || startAt > limit) {
                    throw DownloadTooLargeException(
                        "expected $total bytes, limit $MAX_DOWNLOAD_BYTES",
                    )
                }

                var downloaded = startAt
                var lastReport = startAt
                publish(
                    gen,
                    State.Downloading(info.version, downloaded, total),
                )

                connection.inputStream.use { input ->
                    FileOutputStream(dest, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (downloaded + read > limit) {
                                throw DownloadTooLargeException(
                                    "download exceeded $limit bytes",
                                )
                            }
                            output.write(buffer, 0, read)
                            downloaded += read

                            if (downloaded - lastReport >= 256 * 1024) {
                                lastReport = downloaded
                                // The read loop blocks on I/O, so
                                // cancellation is only observed here,
                                // at each progress checkpoint.
                                currentCoroutineContext().ensureActive()
                                publish(
                                    gen,
                                    State.Downloading(
                                        info.version, downloaded, total,
                                    ),
                                )
                            }
                        }
                    }
                }

                publish(
                    gen,
                    State.Downloading(info.version, downloaded, total),
                )
                return
            } finally {
                if (activeConnection === connection) {
                    activeConnection = null
                }
                connection.disconnect()
            }
        }
    }

    /** Start offset of a "bytes <start>-<end>/<total>" header; -1 if absent. */
    private fun contentRangeStart(header: String?): Long {
        if (header == null) return -1L
        val range = header.trim().removePrefix("bytes").trim()
        return range.substringBefore('-').trim().toLongOrNull() ?: -1L
    }

    /** Total of a "bytes <start>-<end>/<total>" header; -1 if absent/"*". */
    private fun contentRangeTotal(header: String?): Long {
        if (header == null) return -1L
        return header.substringAfter('/', "").trim().toLongOrNull() ?: -1L
    }

    /** Absolute download ceiling (#91): 500 MB. */
    private const val MAX_DOWNLOAD_BYTES = 500L * 1024L * 1024L

    /** The stream ran past its expected size or the 500 MB cap. */
    private class DownloadTooLargeException(
        message: String,
    ) : java.io.IOException(message)

    /**
     * True when [apk] parses, belongs to this app's package, is
     * exactly [expectedVersion] (when given) with a versionCode
     * strictly newer than the installed app's — so a same-signature
     * old package or a different variant of the same version can
     * never pose as the announced update (#207) — and is signed
     * with certificates the installed app trusts. On API 28+ the
     * certificate history counts on both sides: after a key
     * rotation the new APK's history still names the installed
     * app's certificate (and vice versa), which is exactly the
     * lineage the system installer itself accepts. Below API 28
     * there is no history API, so the current certificates must
     * match exactly, as before.
     */
    private fun signatureMatches(
        context: Context,
        apk: File,
        expectedVersion: String?,
    ): Boolean {
        val pm = context.packageManager

        val archive = packageArchiveInfo(pm, apk) ?: return false
        if (archive.packageName != context.packageName) return false
        if (expectedVersion != null &&
            archive.versionName != expectedVersion
        ) {
            return false
        }

        val installed = try {
            packageInfoWithSigners(pm, context.packageName)
        } catch (e: Exception) {
            return false
        } ?: return false

        if (versionCodeOf(archive) <= versionCodeOf(installed)) {
            return false
        }

        val apkCurrent = signerBytes(archive, includeHistory = false)
            .map { it.toList() }.toSet()
        val installedCurrent = signerBytes(installed, includeHistory = false)
            .map { it.toList() }.toSet()
        if (apkCurrent.isEmpty() || installedCurrent.isEmpty()) return false

        val apkAll = signerBytes(archive, includeHistory = true)
            .map { it.toList() }.toSet()
        val installedAll = signerBytes(installed, includeHistory = true)
            .map { it.toList() }.toSet()

        return installedAll.containsAll(apkCurrent) ||
            apkAll.containsAll(installedCurrent)
    }

    /** longVersionCode on API 28+, the legacy int code below it. */
    private fun versionCodeOf(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun packageArchiveInfo(pm: PackageManager, apk: File): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.GET_SIGNATURES,
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun packageInfoWithSigners(
        pm: PackageManager,
        packageName: String,
    ): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    }

    /**
     * Signing certificates of [info]; with [includeHistory] the
     * API 28+ certificate history (previous keys in a rotation
     * lineage) is included as well. History is null for
     * multi-signer packages and unavailable below API 28 — both
     * simply contribute nothing extra.
     */
    private fun signerBytes(
        info: PackageInfo,
        includeHistory: Boolean,
    ): List<ByteArray> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptyList()
            val current = signingInfo.apkContentsSigners
                ?.map { it.toByteArray() } ?: emptyList()
            if (!includeHistory) {
                current
            } else {
                val history = signingInfo.signingCertificateHistory
                    ?.map { it.toByteArray() } ?: emptyList()
                current + history
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
    }
}
