package com.tuxundl.android.util

import android.content.Context
import android.os.Build
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.common.util.packageName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * [raw] when it is a well-formed https URL with a host and no
 * userinfo, else null (audit #206). Download and page URLs come
 * from release JSON (and, across restarts, from persisted state):
 * only https may ever reach the downloader or an ACTION_VIEW,
 * where a non-http scheme could hand the tap to an arbitrary app.
 * Hosts are deliberately not allow-listed — GitHub asset downloads
 * redirect to *.githubusercontent.com storage hosts, and an
 * over-strict list would break self-update; the APK's size and
 * signature checks remain the trust anchor for the bytes.
 */
internal fun httpsUrlOrNull(raw: String?): String? {
    if (raw.isNullOrEmpty() || raw.any { it.isWhitespace() }) return null
    val url = try {
        URL(raw)
    } catch (e: Exception) {
        return null
    }
    if (!url.protocol.equals("https", ignoreCase = true)) return null
    if (url.host.isNullOrEmpty() || url.userInfo != null) return null
    return raw
}

/**
 * Directory holding the update checker's file cache (#215): the
 * release-list ETag/body and the stored release notes live here as
 * plain files instead of SharedPreferences, whose whole file is
 * parsed on every preference read. Everything in it is a cache —
 * a missing or unreadable file simply means "no cache".
 */
private fun updateCacheDir(context: Context): File =
    File(context.filesDir, "update-check").apply { mkdirs() }

/** Read [file] as UTF-8 when it exists and is at most [maxBytes]. */
private fun readCacheText(file: File, maxBytes: Int): String? {
    return try {
        if (!file.isFile || file.length() > maxBytes) {
            null
        } else {
            file.readText(Charsets.UTF_8)
        }
    } catch (e: Exception) {
        null
    }
}

/**
 * Replace [file] with [text] via a temp file + rename, so a crash
 * mid-write can never leave a truncated cache behind (#214/#215).
 * False when the write failed; the old file is then untouched.
 */
private fun writeCacheText(file: File, text: String): Boolean {
    val tmp = File(file.parentFile, file.name + ".tmp")
    return try {
        tmp.writeText(text, Charsets.UTF_8)
        if (tmp.renameTo(file)) {
            true
        } else {
            tmp.delete()
            false
        }
    } catch (e: Exception) {
        tmp.delete()
        false
    }
}

/** A newer release found on GitHub. */
data class UpdateInfo(
    /** Version without the leading "v", e.g. "0.6.0". */
    val version: String,
    /**
     * Direct APK download URL for this device (matching package variant and
     * ABI), if the release has one; callers fall back to [pageUrl].
     */
    val downloadUrl: String?,
    /**
     * Size in bytes of the asset [downloadUrl] points at, from the
     * release's asset list; -1 when unknown (e.g. the Atom fallback
     * carries no asset data). The in-app updater (1.6.1) verifies the
     * downloaded file against it before offering the install.
     */
    val downloadSize: Long = -1L,
    /** File name of the asset [downloadUrl] points at; "" when unknown. */
    val downloadName: String = "",
    /** The release page URL, used as a fallback target. */
    val pageUrl: String?,
    /** Release notes body (markdown) for the full-screen update page. */
    val notes: String = "",
    /** ISO-8601 publish timestamp from GitHub; "" when absent. */
    val publishedAt: String = "",
    /**
     * The release's versionCode when it states one (a
     * "versionCode: N" line in the notes); -1 when unknown, which
     * is the norm — tags carry only the version name (#213).
     */
    val versionCode: Long = -1L,
)

/** The newest Windows-edition release, for the cross-platform hint. */
data class WindowsInfo(
    /** Version without the "win-v" prefix, e.g. "1.0.1". */
    val version: String,
    /** The Windows release page URL. */
    val pageUrl: String?,
    /** ISO-8601 publish timestamp from GitHub; "" when absent. */
    val publishedAt: String = "",
)

/** Why an update check failed, in user-presentable terms. */
sealed interface UpdateFailure {
    /** The request never completed (offline, blocked, timed out). */
    object Network : UpdateFailure

    /**
     * GitHub refused with 403/429 because the (unauthenticated) API
     * quota for this IP is exhausted — very common behind shared
     * carrier NAT egress addresses.
     */
    object RateLimited : UpdateFailure

    /** GitHub answered with a non-200 status that is not rate limiting. */
    data class Server(val code: Int) : UpdateFailure

    /** The answer was not the JSON the checker expects. */
    object Parse : UpdateFailure
}

/**
 * The three explicit outcomes of an update check. Before 1.1.0 every
 * failure collapsed into a single null, so "could not check at all"
 * (e.g. api.github.com unreachable on a domestic network with the proxy
 * off) was indistinguishable from — and displayed as — a generic error.
 */
sealed interface UpdateCheckResult {
    data class UpdateAvailable(
        val info: UpdateInfo,
        val windows: WindowsInfo? = null,
    ) : UpdateCheckResult

    data class UpToDate(
        val latestVersion: String,
        val windows: WindowsInfo? = null,
        /** ISO-8601 publish date of the newest release; "" when absent. */
        val publishedAt: String = "",
    ) : UpdateCheckResult

    data class Failed(val failure: UpdateFailure) : UpdateCheckResult
}

/**
 * Minimal GitHub Releases update check, parsed with the built-in org.json.
 *
 * Uses the release *list* endpoint rather than `/releases/latest`: the
 * latest endpoint only ever returns non-prerelease releases, so a release
 * accidentally published as a prerelease would make every check fail. The
 * list endpoint includes prereleases; the first entry is the newest.
 *
 * Resilience (1.2.1): a failed list fetch is retried once after a short
 * pause, and if it still fails the `/releases/latest` endpoint gets one
 * try as a fallback before the failure is reported. HTTP 403/429 with
 * rate-limit evidence is classified as [UpdateFailure.RateLimited]
 * instead of the generic server bucket it landed in before.
 *
 * Platform filtering (1.2.2): the Windows edition publishes from this
 * same repository with `win-v`-prefixed tags. Only tags matching the
 * Android shape (`v` + numeric dotted version) count as Android
 * releases; anything else in the list is skipped, and a non-Android
 * `/releases/latest` answer is rejected instead of being mistaken for
 * an Android update (or for "already up to date").
 *
 * Cross-platform hint (1.2.3): the same list scan also remembers the
 * newest Windows release, and the result carries it along so the
 * settings page can mention that a Windows edition exists and is on
 * the same release page. It never affects the Android verdict.
 *
 * Rate-limit relief (1.3.0): the unauthenticated api.github.com quota
 * (60 requests/hour per IP) is easily exhausted behind shared carrier
 * NAT addresses, which used to make checks fail outright. Two defences
 * now: the list request is conditional — the last ETag and response
 * body are cached in a file (#215; they used to sit in
 * SharedPreferences) and a 304 answer (which does
 * not consume quota) replays the cached body — and when a check still
 * ends in [UpdateFailure.RateLimited], the github.com Atom feed of
 * the same releases is tried as a fallback: it is served outside the
 * API quota and carries each release's tag and date, so the verdict
 * and the Windows hint still work (only the direct APK link is
 * missing; callers fall back to the release page).
 *
 * One shared state (1.6.0): callers no longer invoke this object
 * directly. [UpdateCheckCenter] owns the single check pipeline and
 * the single result every surface reads — before, the home card
 * latched whatever the startup check found while Settings ran its
 * own fresh check (and the Windows entry a third one), so the three
 * could and did disagree. The list window also widened from 10 to
 * 30 entries: the list is created-at ordered across all four
 * platforms' tags, and a desktop release burst could push every
 * `win-v` tag (or, worse, the newest Android tag) out of a 10-entry
 * window.
 */
object UpdateChecker {
    private const val RELEASES_URL =
        "https://api.github.com/repos/liyuzhou79-star/TuxunDL/releases?per_page=30"
    private const val LATEST_URL =
        "https://api.github.com/repos/liyuzhou79-star/TuxunDL/releases/latest"

    /** Web (non-API) Atom feed of the same releases; no API quota applies. */
    private const val ATOM_URL =
        "https://github.com/liyuzhou79-star/TuxunDL/releases.atom"

    /**
     * Legacy SharedPreferences cache keys (#215): the ETag/body used
     * to live there; they are migrated to files on first read and
     * the preference entries removed. The prefs file itself is
     * shared with [UpdateCheckCenter]'s small verdict fields.
     */
    private const val CACHE_PREFS = "update_check"
    private const val KEY_ETAG = "releases_etag"
    private const val KEY_BODY = "releases_body"

    /** File-cache names inside [updateCacheDir] (#215). */
    private const val CACHE_ETAG_FILE = "releases-etag.txt"
    private const val CACHE_BODY_FILE = "releases-body.json"

    /**
     * Response size ceilings (#215): a body larger than this is
     * refused instead of being read whole into memory. The list
     * carries 30 releases with notes and asset metadata, hence
     * the generous bound; a single release / the Atom feed need
     * far less, and an error body only has to show whether it
     * mentions the rate limit.
     */
    private const val MAX_LIST_BYTES = 4 * 1024 * 1024
    private const val MAX_SINGLE_BYTES = 2 * 1024 * 1024
    private const val MAX_ERROR_BYTES = 64 * 1024

    /** A response body ran past its size ceiling (#215). */
    private class BodyTooLargeException : Exception()

    /** Tag link inside one Atom entry: …/releases/tag/<tag>. */
    private val ATOM_TAG = Regex("""href="https://github\.com/liyuzhou79-star/TuxunDL/releases/tag/([^"]+)"""")
    private val ATOM_UPDATED = Regex("""<updated>([^<]+)</updated>""")

    /** Android release tags look like `v1.2.2`; Windows uses `win-v…`. */
    private val ANDROID_TAG = Regex("""^v\d+\.\d+\.\d+$""")

    /** Windows release tags look like `win-v1.0.1`. */
    private val WINDOWS_TAG = Regex("""^win-v(\d+\.\d+\.\d+)$""")

    /** A "versionCode: N" line in release notes (#213). */
    private val VERSION_CODE_LINE =
        Regex("""(?m)^\s*versionCode\s*[:=]\s*(\d+)\s*$""")

    private sealed interface FetchOutcome {
        data class Ok(
            val info: UpdateInfo,
            val windows: WindowsInfo? = null,
        ) : FetchOutcome

        data class Error(val failure: UpdateFailure) : FetchOutcome
    }

    /**
     * Check [currentVersion] against the newest GitHub release.
     *
     * [forceFresh] skips the ETag revalidation so the list body is
     * fetched in full; manual checks pass it so a user tapping
     * "check update" always gets a verdict computed from a body the
     * server sent just now, never a replay. A fresh 200 still
     * refreshes the shared ETag/body cache for everyone else.
     */
    suspend fun check(
        context: Context,
        currentVersion: String,
        forceFresh: Boolean = false,
    ): UpdateCheckResult {
        // #184: last-resort guard — any unexpected throw from the
        // fetch/parse chain becomes a Parse failure verdict instead
        // of escaping to the caller and wedging `checking`.
        return try {
            checkUnchecked(context, currentVersion, forceFresh)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            UpdateCheckResult.Failed(UpdateFailure.Parse)
        }
    }

    private suspend fun checkUnchecked(
        context: Context,
        currentVersion: String,
        forceFresh: Boolean,
    ): UpdateCheckResult {
        var outcome = fetchList(context, forceFresh)

        if (outcome is FetchOutcome.Error) {
            // One retry after a short pause covers transient failures.
            delay(2000)
            outcome = fetchList(context, forceFresh)
        }

        if (outcome is FetchOutcome.Error) {
            // Fallback endpoint: a different code path on GitHub's side,
            // worth one try before reporting the failure.
            outcome = fetchLatest()
        }

        if (outcome is FetchOutcome.Error &&
            (outcome.failure == UpdateFailure.RateLimited ||
                outcome.failure == UpdateFailure.Parse)
        ) {
            // RateLimited: the API quota for this IP is gone; the
            // Atom feed lives outside that quota and still names
            // the newest releases. Parse (#208): the newest Android
            // tag may have been pushed out of the 30-entry list
            // window by a desktop release burst (and the latest
            // endpoint then answers with a desktop tag), which is
            // not a broken server — the Atom feed gets its chance
            // before the check is reported as failed.
            val atom = fetchAtom()
            if (atom is FetchOutcome.Ok) {
                outcome = atom
            }
        }

        return when (outcome) {
            is FetchOutcome.Error -> UpdateCheckResult.Failed(outcome.failure)
            is FetchOutcome.Ok -> {
                val info = outcome.info

                if (isNewer(
                        info.version,
                        currentVersion,
                        info.versionCode,
                        installedVersionCode(context),
                    )
                ) {
                    UpdateCheckResult.UpdateAvailable(info, outcome.windows)
                } else {
                    UpdateCheckResult.UpToDate(
                        info.version,
                        outcome.windows,
                        info.publishedAt,
                    )
                }
            }
        }
    }

    /** Installed versionCode, or -1 when it cannot be read (#213). */
    private fun installedVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager
                .getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: Exception) {
            -1L
        }
    }

    /**
     * The release list, with ETag revalidation: a cached ETag goes out
     * as If-None-Match, and a 304 answer (free of API quota) replays
     * the cached body. A 200 answer refreshes the cache — but only
     * when it parses, so a corrupt entry can never wedge every later
     * check onto the 304 path. Errors classify exactly like [fetch].
     * [forceFresh] skips the If-None-Match header (a 304 is then
     * impossible), but a 200 still refreshes the cache as usual.
     *
     * The cache is a pair of files, not SharedPreferences (#215),
     * and the body is read with a size ceiling. A 304 replay that
     * no longer parses — parsing rules changed in an app update, a
     * truncated write from before the file cache — clears the cache
     * and refetches unconditionally once instead of failing every
     * automatic check forever (#214); a 304 with no usable cached
     * body does the same rather than surfacing as a server error.
     */
    private suspend fun fetchList(
        context: Context,
        forceFresh: Boolean = false,
        retriedAfter304: Boolean = false,
    ): FetchOutcome =
        withContext(Dispatchers.IO) {
            val cache = readListCache(context)

            val connection = try {
                URL(RELEASES_URL).openConnection() as HttpURLConnection
            } catch (e: Exception) {
                return@withContext FetchOutcome.Error(UpdateFailure.Network)
            }

            try {
                connection.connectTimeout = 12000
                connection.readTimeout = 12000
                connection.setRequestProperty("User-Agent", "TuxunDL-Android")
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                if (cache != null && !forceFresh) {
                    connection.setRequestProperty("If-None-Match", cache.first)
                }

                val responseCode = try {
                    connection.responseCode
                } catch (e: Exception) {
                    return@withContext FetchOutcome.Error(UpdateFailure.Network)
                }

                // Audit #206: redirects are followed by the
                // platform; never accept a body that arrived over
                // a downgraded (non-https) final hop.
                if (!connection.url.protocol.equals(
                        "https",
                        ignoreCase = true,
                    )
                ) {
                    return@withContext FetchOutcome.Error(UpdateFailure.Network)
                }

                if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    if (cache != null && !forceFresh) {
                        val replayed = parseListBody(cache.second)
                        if (replayed is FetchOutcome.Ok) {
                            return@withContext replayed
                        }
                        // #214: the cached body no longer parses;
                        // drop it so no later check replays it.
                        clearListCache(context)
                    }
                    // #214: 304 with nothing usable to replay is a
                    // cache problem, not a server error — refetch
                    // unconditionally once, then give up as a
                    // network failure rather than Server(304).
                    if (!retriedAfter304) {
                        connection.disconnect()
                        return@withContext fetchList(
                            context,
                            forceFresh = true,
                            retriedAfter304 = true,
                        )
                    }
                    return@withContext FetchOutcome.Error(UpdateFailure.Network)
                }

                if (responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext FetchOutcome.Error(
                        classifyHttpError(connection, responseCode),
                    )
                }

                val body = try {
                    readLimited(connection, MAX_LIST_BYTES)
                } catch (e: BodyTooLargeException) {
                    return@withContext FetchOutcome.Error(UpdateFailure.Parse)
                } catch (e: Exception) {
                    return@withContext FetchOutcome.Error(UpdateFailure.Network)
                }

                val parsed = parseListBody(body)

                if (parsed is FetchOutcome.Ok) {
                    writeListCache(
                        context,
                        connection.getHeaderField("ETag"),
                        body,
                    )
                }

                parsed
            } finally {
                connection.disconnect()
            }
        }

    /**
     * The cached (ETag, body) pair, or null for "no cache" (#215).
     * Reads the file cache first; a legacy SharedPreferences cache
     * from before the file cache is migrated into files and its
     * preference entries removed. Anything unreadable, oversized
     * or incomplete (ETag without body or the reverse) counts as
     * no cache and never throws — the check then simply fetches
     * in full.
     */
    private fun readListCache(context: Context): Pair<String, String>? {
        val dir = updateCacheDir(context)
        val etag = readCacheText(File(dir, CACHE_ETAG_FILE), MAX_ERROR_BYTES)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val body = readCacheText(File(dir, CACHE_BODY_FILE), MAX_LIST_BYTES)

        if (etag != null && body != null) return etag to body

        // Legacy migration: the pre-#215 cache in SharedPreferences.
        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val legacyEtag = try {
            prefs.getString(KEY_ETAG, null)
        } catch (e: Exception) {
            null
        }
        val legacyBody = try {
            prefs.getString(KEY_BODY, null)
        } catch (e: Exception) {
            null
        }

        if (legacyEtag.isNullOrEmpty() || legacyBody.isNullOrEmpty() ||
            legacyBody.length > MAX_LIST_BYTES
        ) {
            if (legacyEtag != null || legacyBody != null) {
                // Unusable legacy entries: drop them so they are
                // not re-read (and do not bloat prefs) forever.
                prefs.edit().remove(KEY_ETAG).remove(KEY_BODY).apply()
            }
            // An orphan half of the file pair (crash between the
            // two writes) is not a cache either; drop it so it can
            // never pair up with a later write by accident.
            File(dir, CACHE_ETAG_FILE).delete()
            File(dir, CACHE_BODY_FILE).delete()
            return null
        }

        if (writeCacheText(File(dir, CACHE_BODY_FILE), legacyBody) &&
            writeCacheText(File(dir, CACHE_ETAG_FILE), legacyEtag)
        ) {
            prefs.edit().remove(KEY_ETAG).remove(KEY_BODY).apply()
        }
        // Even when the file write failed, the legacy pair is
        // usable for this check; migration retries next time.
        return legacyEtag to legacyBody
    }

    /** Store a freshly parsed list body + its ETag as files (#215). */
    private fun writeListCache(context: Context, etag: String?, body: String) {
        val dir = updateCacheDir(context)
        if (etag.isNullOrEmpty()) {
            // No ETag to revalidate with: a body alone can never be
            // replayed, so keep no cache at all.
            clearListCache(context)
            return
        }
        if (writeCacheText(File(dir, CACHE_BODY_FILE), body) &&
            writeCacheText(File(dir, CACHE_ETAG_FILE), etag)
        ) {
            context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_ETAG).remove(KEY_BODY).apply()
        }
    }

    /** Drop the list cache, files and any legacy entries (#214). */
    private fun clearListCache(context: Context) {
        val dir = updateCacheDir(context)
        File(dir, CACHE_ETAG_FILE).delete()
        File(dir, CACHE_BODY_FILE).delete()
        try {
            context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_ETAG).remove(KEY_BODY).apply()
        } catch (e: Exception) {
            // Cache housekeeping must never fail the check itself.
        }
    }

    /**
     * Read a response body as UTF-8 with a hard size ceiling
     * (#215): Content-Length is judged up front when present, and
     * the stream itself is cut off at [maxBytes] either way, so an
     * abnormally large answer cannot exhaust memory. Throws
     * [BodyTooLargeException] past the ceiling.
     */
    private fun readLimited(
        connection: HttpURLConnection,
        maxBytes: Int,
    ): String {
        if ((connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L) > maxBytes) {
            throw BodyTooLargeException()
        }
        return readLimited(connection.inputStream, maxBytes)
    }

    private fun readLimited(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw BodyTooLargeException()
                out.write(buffer, 0, read)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private suspend fun fetchLatest(): FetchOutcome =
        fetch(LATEST_URL) { body -> parseLatestBody(body) }

    private suspend fun fetchAtom(): FetchOutcome =
        fetch(ATOM_URL) { body -> parseAtomBody(body) }

    /**
     * The Atom feed lists releases newest first; each entry links to
     * its tag page and carries an <updated> timestamp. Same platform
     * filter as the API list. The feed has no asset links, so the
     * download URL stays null and callers use the release page.
     */
    private fun parseAtomBody(body: String): FetchOutcome {
        var android: UpdateInfo? = null
        var windows: WindowsInfo? = null

        // Chunk 0 is the feed header (no tag link); entries follow.
        // #208: scan the whole feed and keep the highest version
        // per platform — creation order is not version order (an
        // old-version hotfix re-published later must not pose as
        // the newest release, nor hide the real one).
        for (entry in body.split("<entry>")) {
            val tag = ATOM_TAG.find(entry)?.groupValues?.get(1) ?: continue
            val updated = ATOM_UPDATED.find(entry)?.groupValues?.get(1) ?: ""

            if (ANDROID_TAG.matches(tag)) {
                val version = tag.removePrefix("v")
                if (android == null ||
                    compareVersions(version, android.version) > 0
                ) {
                    android = UpdateInfo(
                        version = version,
                        downloadUrl = null,
                        pageUrl = "https://github.com/liyuzhou79-star/TuxunDL" +
                            "/releases/tag/$tag",
                        notes = "",
                        publishedAt = updated,
                    )
                }
            }

            WINDOWS_TAG.matchEntire(tag)?.let { match ->
                val version = match.groupValues[1]
                if (windows == null ||
                    compareVersions(version, windows.version) > 0
                ) {
                    windows = WindowsInfo(
                        version = version,
                        pageUrl = "https://github.com/liyuzhou79-star/TuxunDL" +
                            "/releases/tag/$tag",
                        publishedAt = updated,
                    )
                }
            }
        }

        return if (android != null) {
            FetchOutcome.Ok(android, windows)
        } else {
            FetchOutcome.Error(UpdateFailure.Parse)
        }
    }

    private fun parseListBody(body: String): FetchOutcome {
        // #184: the whole parse — not just JSONArray(body) — is
        // guarded. A structurally malformed list (non-object
        // elements, assets:[123], …) must converge to
        // FetchOutcome.Error(Parse) so the retry/fallback chain in
        // check() sees it, instead of escaping as an exception that
        // wedges the checker.
        return try {
            parseListBodyUnchecked(body)
        } catch (e: Exception) {
            FetchOutcome.Error(UpdateFailure.Parse)
        }
    }

    private fun parseListBodyUnchecked(body: String): FetchOutcome {
        val releases = JSONArray(body)

        // One pass over the whole list, keeping the highest version
        // per platform (#208): the list is creation-ordered, so the
        // first Android tag is only the most recently created one —
        // a re-published old-version hotfix would otherwise pose as
        // the newest release (or mask it). Only the Android winner
        // decides the update verdict; Windows is a hint.
        var android: UpdateInfo? = null
        var windows: WindowsInfo? = null

        for (i in 0 until releases.length()) {
            val json = releases.getJSONObject(i)

            if (json.optBoolean("draft")) continue

            val tag = json.optString("tag_name")

            if (ANDROID_TAG.matches(tag)) {
                val version = tag.removePrefix("v")
                if (android == null ||
                    compareVersions(version, android.version) > 0
                ) {
                    android = infoFrom(json, version)
                }
            }

            WINDOWS_TAG.matchEntire(tag)?.let { match ->
                val version = match.groupValues[1]
                if (windows == null ||
                    compareVersions(version, windows.version) > 0
                ) {
                    windows = WindowsInfo(
                        version = version,
                        pageUrl = httpsUrlOrNull(json.optString("html_url")),
                        publishedAt = json.optString("published_at"),
                    )
                }
            }
        }

        return if (android != null) {
            FetchOutcome.Ok(android, windows)
        } else {
            FetchOutcome.Error(UpdateFailure.Parse)
        }
    }

    private fun parseLatestBody(body: String): FetchOutcome {
        // #184: same whole-parse guard as parseListBody — infoFrom /
        // pickAsset throwing on malformed assets must not escape.
        return try {
            val json = JSONObject(body)

            if (json.optBoolean("draft")) {
                return FetchOutcome.Error(UpdateFailure.Parse)
            }

            val tag = json.optString("tag_name")

            // The latest release overall may be a Windows release; that is
            // not an Android update and must not pose as one.
            if (!ANDROID_TAG.matches(tag)) {
                return FetchOutcome.Error(UpdateFailure.Parse)
            }

            val version = tag.removePrefix("v")

            FetchOutcome.Ok(infoFrom(json, version))
        } catch (e: Exception) {
            FetchOutcome.Error(UpdateFailure.Parse)
        }
    }

    private fun infoFrom(json: JSONObject, version: String): UpdateInfo {
        val asset = pickAsset(json.optJSONArray("assets"))
        val notes = json.optString("body")

        return UpdateInfo(
            version = version,
            downloadUrl = asset?.url,
            downloadSize = asset?.size ?: -1L,
            downloadName = asset?.name ?: "",
            pageUrl = httpsUrlOrNull(json.optString("html_url")),
            notes = notes,
            publishedAt = json.optString("published_at"),
            // #213: tags carry no versionCode; a release that
            // states one on its own notes line ("versionCode: N")
            // lets the verdict compare codes as well, so a
            // same-name hotfix is not invisible. Absent = unknown.
            versionCode = VERSION_CODE_LINE.find(notes)
                ?.groupValues?.get(1)?.toLongOrNull() ?: -1L,
        )
    }

    /** One release asset, as picked for this device. */
    private data class PickedAsset(
        val name: String,
        val url: String,
        val size: Long,
    )

    private suspend fun fetch(
        url: String,
        parse: (String) -> FetchOutcome,
    ): FetchOutcome = withContext(Dispatchers.IO) {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return@withContext FetchOutcome.Error(UpdateFailure.Network)
        }

        try {
            connection.connectTimeout = 12000
            connection.readTimeout = 12000
            connection.setRequestProperty("User-Agent", "TuxunDL-Android")
            connection.setRequestProperty("Accept", "application/vnd.github+json")

            val responseCode = try {
                connection.responseCode
            } catch (e: Exception) {
                return@withContext FetchOutcome.Error(UpdateFailure.Network)
            }

            // Audit #206: as in fetchList, a redirect chain that
            // downgraded to non-https never yields a usable body.
            if (!connection.url.protocol.equals("https", ignoreCase = true)) {
                return@withContext FetchOutcome.Error(UpdateFailure.Network)
            }

            if (responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext FetchOutcome.Error(
                    classifyHttpError(connection, responseCode),
                )
            }

            val body = try {
                readLimited(connection, MAX_SINGLE_BYTES)
            } catch (e: BodyTooLargeException) {
                return@withContext FetchOutcome.Error(UpdateFailure.Parse)
            } catch (e: Exception) {
                return@withContext FetchOutcome.Error(UpdateFailure.Network)
            }

            // #184: a throwing parser converges to Error(Parse)
            // here too, so no fetch path can leak an exception
            // past check()'s retry/fallback chain.
            try {
                parse(body)
            } catch (e: Exception) {
                FetchOutcome.Error(UpdateFailure.Parse)
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Tell rate limiting apart from other HTTP errors: GitHub answers
     * quota exhaustion with 403 (or 429), an `X-RateLimit-Remaining: 0`
     * header and a body mentioning "rate limit". Anything else keeps
     * its status code so the UI can show it.
     */
    private fun classifyHttpError(
        connection: HttpURLConnection,
        code: Int,
    ): UpdateFailure {
        if (code == 403 || code == 429) {
            val remaining = connection.getHeaderField("X-RateLimit-Remaining")
            val body = try {
                connection.errorStream?.let {
                    readLimited(it, MAX_ERROR_BYTES)
                }
            } catch (e: Exception) {
                // Includes BodyTooLargeException: an error body
                // past the ceiling is not read whole just to look
                // for two words; the header check above still runs.
                null
            }

            if (remaining?.trim() == "0" ||
                body?.contains("rate limit", ignoreCase = true) == true
            ) {
                return UpdateFailure.RateLimited
            }
        }

        return UpdateFailure.Server(code)
    }

    /**
     * Pick the APK asset matching this build: the legacy package
     * (applicationId ending in `.legacy`) takes the `legacy` + `armeabi-v7a`
     * asset; the standard package takes a non-legacy asset for the device's
     * ABI (arm64 when supported, otherwise armeabi-v7a). Since 1.7.5 the
     * release page carries a `-paid-` and a `-free-` APK per ABI: stay on
     * the same variant this build was compiled with. The plain-ABI
     * fallback exists only for older releases whose file names carry
     * no variant marker at all (#209) — when the release does carry
     * variant markers but not this build's variant, the answer is
     * null (browser fallback), never a silent variant swap. Only
     * `.apk` files are candidates, so a same-named symbol/mapping
     * file can never be picked, and a device supporting neither
     * arm64 nor armeabi-v7a (x86-only) gets null instead of an APK
     * without its native libraries. Null when nothing matches.
     */
    private fun pickAsset(assets: JSONArray?): PickedAsset? {
        if (assets == null) return null

        val candidates = mutableListOf<PickedAsset>()

        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")

            // Audit #206: a non-https asset URL is not a download
            // candidate at all; callers fall back to the page.
            // #209: and only a real .apk file is a candidate.
            if (name.endsWith(".apk", ignoreCase = true) &&
                httpsUrlOrNull(url) != null
            ) {
                candidates += PickedAsset(
                    name = name,
                    url = url,
                    size = asset.optLong("size", -1L),
                )
            }
        }

        val isLegacyPackage = packageName.endsWith(".legacy")
        val deviceSupportsArm64 = Build.SUPPORTED_ABIS.contains("arm64-v8a")
        val deviceSupportsArm32 = Build.SUPPORTED_ABIS.contains("armeabi-v7a")
        val variantMarker = if (BuildConfig.PAYWALL_ENABLED) "paid" else "free"
        val hasVariantMarker = candidates.any {
            val lower = it.name.lowercase()
            lower.contains("paid") || lower.contains("free")
        }

        fun pick(legacy: Boolean, abiMarker: String): PickedAsset? {
            fun matches(asset: PickedAsset, variant: Boolean): Boolean {
                val lower = asset.name.lowercase()
                return lower.contains("legacy") == legacy &&
                    lower.contains(abiMarker) &&
                    (!variant || lower.contains(variantMarker))
            }
            return candidates.firstOrNull { matches(it, variant = true) }
                ?: if (hasVariantMarker) {
                    null
                } else {
                    candidates.firstOrNull { matches(it, variant = false) }
                }
        }

        return when {
            isLegacyPackage -> pick(legacy = true, abiMarker = "armeabi-v7a")
            deviceSupportsArm64 -> pick(legacy = false, abiMarker = "arm64")
            deviceSupportsArm32 -> pick(legacy = false, abiMarker = "armeabi-v7a")
            else -> null
        }
    }

    /**
     * Is [remote] strictly newer than [local]? (#213)
     *
     * Version names compare segment by segment, but a segment is
     * no longer forced through toIntOrNull() ?: 0: a suffixed
     * segment keeps its number ("25-beta" is 25, pre-release), a
     * segment too large for Int still compares correctly, and a
     * release segment outranks the same number with a suffix — so
     * a local "1.7.25-beta" is neither older than 1.7.24 (the old
     * downgrade prompt) nor already at 1.7.25.
     *
     * When both versionCodes are known they are compared too:
     * equal names with a higher remote code (a same-name hotfix)
     * count as newer, and a remote code that is not higher vetoes
     * the update even when the name looks newer, because the
     * installer would refuse it anyway. Unknown codes (-1, the
     * norm for a tag) leave the name verdict standing.
     */
    fun isNewer(
        remote: String,
        local: String,
        remoteVersionCode: Long = -1L,
        localVersionCode: Long = -1L,
    ): Boolean {
        if (remoteVersionCode > 0 && localVersionCode > 0) {
            if (remoteVersionCode <= localVersionCode) return false
            if (compareVersions(remote, local) == 0) return true
        }
        return compareVersions(remote, local) > 0
    }

    /**
     * Segment-wise version comparison: negative/zero/positive as
     * [a] is older than / equal to / newer than [b] (#208/#213).
     * See [isNewer] for the suffix and oversized-segment rules.
     */
    internal fun compareVersions(a: String, b: String): Int {
        val aParts = a.trim().removePrefix("v").substringBefore('+')
            .split(".")
        val bParts = b.trim().removePrefix("v").substringBefore('+')
            .split(".")

        for (i in 0 until maxOf(aParts.size, bParts.size)) {
            val aSeg = parseSegment(aParts.getOrElse(i) { "" })
            val bSeg = parseSegment(bParts.getOrElse(i) { "" })

            val byNumber = compareNumeric(aSeg.first, bSeg.first)
            if (byNumber != 0) return byNumber

            // Same number: no suffix (a release) outranks a suffix
            // (a pre-release); two suffixes compare as text. A
            // missing segment parses as (0, "") and a suffix-only
            // segment as (0, suffix), so "1.7.25.beta" counts as
            // older than the plain "1.7.25" release but never
            // older than "1.7.24" (".debug" is normalised away in
            // parseSegment: a build flavour, not a pre-release).
            if (aSeg.second != bSeg.second) {
                if (aSeg.second.isEmpty()) return 1
                if (bSeg.second.isEmpty()) return -1
                return aSeg.second.compareTo(bSeg.second)
            }
        }

        return 0
    }

    /**
     * One version segment as (digits, suffix): "25-beta" is
     * ("25", "-beta"), "beta" is ("0", "beta"), "" is ("0", "").
     * Digits stay a string so oversized segments compare exactly
     * instead of overflowing Int/Long (#213).
     */
    private fun parseSegment(segment: String): Pair<String, String> {
        val trimmed = segment.trim()
        // The debug build type appends ".debug" to the version
        // name; that is a build flavour, not a pre-release, and
        // must not make the same release look like an update.
        if (trimmed == "debug") return "0" to ""
        val digits = trimmed.takeWhile { it.isDigit() }
        return if (digits.isEmpty()) {
            "0" to trimmed
        } else {
            digits to trimmed.substring(digits.length)
        }
    }

    /** Numeric comparison of digit strings of any length. */
    private fun compareNumeric(a: String, b: String): Int {
        val aNorm = a.trimStart('0')
        val bNorm = b.trimStart('0')
        if (aNorm.length != bNorm.length) {
            return if (aNorm.length > bNorm.length) 1 else -1
        }
        return aNorm.compareTo(bNorm)
    }
}

/**
 * The one shared update-check state every surface reads (1.6.0).
 *
 * Before 1.6.0 each surface ran its own check: the home card latched
 * the startup check's verdict for the whole session, Settings ran a
 * fresh check per tap, and the Windows-edition entry ran a third one
 * just to extract the Windows hint. Three independent network checks
 * at three moments can return three different answers — the home
 * screen said "new version" while Settings, checking later against
 * an exhausted API quota or a shifted release-list window, said
 * otherwise. Now there is exactly one pipeline ([UpdateChecker],
 * driven only from here) and exactly one result, held in [state]
 * and persisted across process death.
 */
data class UpdateCheckSnapshot(
    /** True while a check is running. */
    val checking: Boolean = false,
    /** The last completed check's outcome; null before the first one. */
    val result: UpdateCheckResult? = null,
    /** Wall-clock time the last check completed; 0 = never. */
    val checkedAtMillis: Long = 0L,
    /** Installed version [result] was computed for; "" = none. */
    val forVersion: String = "",
)

object UpdateCheckCenter {
    /**
     * Automatic checks (app start) run at most once per this
     * interval for a given installed version; inside the interval
     * the persisted verdict is replayed with no network at all.
     * Manual checks are never throttled.
     */
    private const val AUTO_INTERVAL_MS = 6L * 60 * 60 * 1000

    /** Same prefs file [UpdateChecker] keeps its ETag/body cache in. */
    private const val PREFS = "update_check"
    private const val KEY_VERDICT = "state_verdict"
    private const val KEY_FOR_VERSION = "state_for_version"
    private const val KEY_CHECKED_AT = "state_checked_at"
    private const val KEY_LATEST_VERSION = "state_latest_version"
    private const val KEY_DOWNLOAD_URL = "state_download_url"
    private const val KEY_DOWNLOAD_SIZE = "state_download_size"
    private const val KEY_DOWNLOAD_NAME = "state_download_name"
    private const val KEY_PAGE_URL = "state_page_url"
    /**
     * Legacy notes key (#215): release notes used to be stored in
     * SharedPreferences, duplicating the list body; they now live
     * in [NOTES_FILE] and this entry is only read as a migration
     * fallback, then removed on the next write.
     */
    private const val KEY_NOTES = "state_notes"
    private const val KEY_VERSION_CODE = "state_version_code"

    /** Stored release-notes file inside [updateCacheDir] (#215). */
    private const val NOTES_FILE = "state-notes.md"

    /** Ceiling for the stored-notes file read (#215). */
    private const val MAX_NOTES_BYTES = 2 * 1024 * 1024
    private const val KEY_PUBLISHED_AT = "state_published_at"
    private const val KEY_WIN_VERSION = "state_win_version"
    private const val KEY_WIN_PAGE_URL = "state_win_page_url"
    private const val KEY_WIN_PUBLISHED_AT = "state_win_published_at"

    private const val VERDICT_AVAILABLE = "available"
    private const val VERDICT_UP_TO_DATE = "uptodate"

    // Own scope, like TrafficSampler: a check started by one activity
    // must be able to finish (and publish its result) even when that
    // activity goes away mid-flight.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var inFlight: Deferred<UpdateCheckResult>? = null
    private var inFlightManual = false
    private var inFlightFor = ""

    /**
     * #185: every started check takes a sequence number; only the
     * latest-started check may publish state or persist its verdict.
     * A slow automatic check finishing after a manual one must not
     * roll the manual verdict back (nor refresh its timestamp).
     * Guarded by [seqLock] together with the state writes it gates.
     */
    private val seqLock = Any()
    private var latestSeq = 0L

    private val _state = MutableStateFlow(UpdateCheckSnapshot())

    /** The shared state; surfaces collect this and render from it. */
    val state: StateFlow<UpdateCheckSnapshot> = _state.asStateFlow()

    /**
     * The current snapshot, hydrating from the persisted verdict
     * when this process has not checked yet. Returns an empty
     * snapshot when nothing was ever stored for [currentVersion].
     * Hydration reads prefs and the notes file synchronously, so
     * callers on the main thread must hop to IO first (1.7.44
     * perf: MainActivity's startup path does); once hydrated,
     * later calls — and the automatic [check] throttle below —
     * reuse the in-memory snapshot and never re-read either.
     */
    fun peek(context: Context, currentVersion: String): UpdateCheckSnapshot {
        val current = _state.value

        // #185: never backfill over a running check — that would
        // clear checking=true and resurrect the stored verdict
        // while the fresh one is still in flight.
        if (current.checking) return current

        if (current.result != null && current.forVersion == currentVersion) {
            return current
        }

        // A result computed for another installed version (the app
        // was updated since) must never be presented as current.
        if (current.forVersion.isNotEmpty() &&
            current.forVersion != currentVersion
        ) {
            return UpdateCheckSnapshot()
        }

        val stored = readStored(context, currentVersion) ?: return current
        _state.value = stored
        return stored
    }

    /**
     * Run a check through the single pipeline and publish the
     * outcome to [state].
     *
     * Manual checks always hit the network and force a fresh list
     * body (no ETag replay, no throttle). Automatic checks replay
     * the persisted verdict when the last successful check for this
     * installed version is younger than [AUTO_INTERVAL_MS]. A check
     * already in flight for the same version is shared, never
     * duplicated; a manual check never waits on an automatic one
     * (it starts its own, forced-fresh run instead).
     */
    suspend fun check(
        context: Context,
        currentVersion: String,
        manual: Boolean,
    ): UpdateCheckResult {
        if (!manual) {
            // 1.7.44 perf: reuse the already-hydrated snapshot
            // (peek at startup filled it, notes included) instead
            // of reading prefs + the notes file a second time;
            // only a cold process with no snapshot reads stored
            // state, and that read runs on IO, never the caller's
            // thread.
            val current = _state.value
            val currentResult = current.result
            // A Failed verdict is never persisted, so it must not
            // throttle either: only definitive verdicts replay.
            if (currentResult != null &&
                currentResult !is UpdateCheckResult.Failed &&
                current.forVersion == currentVersion &&
                System.currentTimeMillis() - current.checkedAtMillis <
                AUTO_INTERVAL_MS
            ) {
                return currentResult
            }

            val stored = withContext(Dispatchers.IO) {
                readStored(context, currentVersion)
            }

            if (stored?.result != null &&
                System.currentTimeMillis() - stored.checkedAtMillis <
                AUTO_INTERVAL_MS
            ) {
                // #185: replaying the stored verdict must not clear
                // checking=true of a check already in flight.
                if (!_state.value.checking) {
                    _state.value = stored
                }
                return stored.result
            }
        }

        val appContext = context.applicationContext

        val deferred = mutex.withLock {
            val existing = inFlight

            if (existing != null && existing.isActive &&
                inFlightFor == currentVersion && (inFlightManual || !manual)
            ) {
                existing
            } else {
                val seq = synchronized(seqLock) { ++latestSeq }
                val started = scope.async {
                    runCheck(appContext, currentVersion, manual, seq)
                }
                inFlight = started
                inFlightManual = manual
                inFlightFor = currentVersion
                started
            }
        }

        return deferred.await()
    }

    private suspend fun runCheck(
        context: Context,
        currentVersion: String,
        manual: Boolean,
        seq: Long,
    ): UpdateCheckResult {
        synchronized(seqLock) {
            if (seq == latestSeq) {
                _state.value = _state.value.copy(checking = true)
            }
        }

        try {
            val result = try {
                UpdateChecker.check(
                    context,
                    currentVersion,
                    forceFresh = manual,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // #184: a throw here must still produce a verdict
                // and reset checking, never wedge the center.
                UpdateCheckResult.Failed(UpdateFailure.Parse)
            }
            val now = System.currentTimeMillis()

            synchronized(seqLock) {
                // #185: only the latest-started check publishes.
                if (seq == latestSeq) {
                    // Only definitive verdicts are persisted; a
                    // failure is a momentary report, not a state
                    // worth resurrecting after the process restarts.
                    // The in-memory snapshot still carries it so
                    // every surface shows the same failure.
                    if (result !is UpdateCheckResult.Failed) {
                        writeStored(context, currentVersion, result, now)
                    }

                    _state.value = UpdateCheckSnapshot(
                        checking = false,
                        result = result,
                        checkedAtMillis = now,
                        forVersion = currentVersion,
                    )
                }
            }
            return result
        } finally {
            // #184: checking always resets for the latest check,
            // even on cancellation; a superseded check leaves the
            // flag to its successor.
            synchronized(seqLock) {
                if (seq == latestSeq && _state.value.checking) {
                    _state.value = _state.value.copy(checking = false)
                }
            }
        }
    }

    private fun readStored(
        context: Context,
        currentVersion: String,
    ): UpdateCheckSnapshot? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (prefs.getString(KEY_FOR_VERSION, null) != currentVersion) {
            return null
        }

        val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0L)
        if (checkedAt == 0L) return null

        val latest = prefs.getString(KEY_LATEST_VERSION, null)
            ?.takeIf { it.isNotEmpty() } ?: return null

        val windows = prefs.getString(KEY_WIN_VERSION, null)
            ?.takeIf { it.isNotEmpty() }
            ?.let { version ->
                WindowsInfo(
                    version = version,
                    pageUrl = httpsUrlOrNull(
                        prefs.getString(KEY_WIN_PAGE_URL, null),
                    ),
                    publishedAt = prefs.getString(
                        KEY_WIN_PUBLISHED_AT, "",
                    ) ?: "",
                )
            }

        val publishedAt = prefs.getString(KEY_PUBLISHED_AT, "") ?: ""

        val result = when (prefs.getString(KEY_VERDICT, null)) {
            VERDICT_AVAILABLE -> UpdateCheckResult.UpdateAvailable(
                info = UpdateInfo(
                    version = latest,
                    downloadUrl = httpsUrlOrNull(
                        prefs.getString(KEY_DOWNLOAD_URL, null),
                    ),
                    downloadSize = prefs.getLong(KEY_DOWNLOAD_SIZE, -1L),
                    downloadName = prefs.getString(KEY_DOWNLOAD_NAME, "") ?: "",
                    pageUrl = httpsUrlOrNull(
                        prefs.getString(KEY_PAGE_URL, null),
                    ),
                    // #215: notes from their file; a legacy
                    // SharedPreferences copy is the migration
                    // fallback. Unreadable either way = no notes,
                    // never a crash.
                    notes = readCacheText(
                        File(updateCacheDir(context), NOTES_FILE),
                        MAX_NOTES_BYTES,
                    ) ?: try {
                        prefs.getString(KEY_NOTES, "") ?: ""
                    } catch (e: Exception) {
                        ""
                    },
                    publishedAt = publishedAt,
                    versionCode = prefs.getLong(KEY_VERSION_CODE, -1L),
                ),
                windows = windows,
            )

            VERDICT_UP_TO_DATE -> UpdateCheckResult.UpToDate(
                latestVersion = latest,
                windows = windows,
                publishedAt = publishedAt,
            )

            else -> return null
        }

        return UpdateCheckSnapshot(
            checking = false,
            result = result,
            checkedAtMillis = checkedAt,
            forVersion = currentVersion,
        )
    }

    private fun writeStored(
        context: Context,
        currentVersion: String,
        result: UpdateCheckResult,
        checkedAt: Long,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putString(KEY_FOR_VERSION, currentVersion)
            .putLong(KEY_CHECKED_AT, checkedAt)

        when (result) {
            is UpdateCheckResult.UpdateAvailable -> {
                editor.putString(KEY_VERDICT, VERDICT_AVAILABLE)
                    .putString(KEY_LATEST_VERSION, result.info.version)
                    .putString(
                        KEY_DOWNLOAD_URL,
                        httpsUrlOrNull(result.info.downloadUrl),
                    )
                    .putLong(KEY_DOWNLOAD_SIZE, result.info.downloadSize)
                    .putString(KEY_DOWNLOAD_NAME, result.info.downloadName)
                    .putString(
                        KEY_PAGE_URL,
                        httpsUrlOrNull(result.info.pageUrl),
                    )
                    .putString(KEY_PUBLISHED_AT, result.info.publishedAt)
                    .putLong(KEY_VERSION_CODE, result.info.versionCode)
                // #215: notes go to their file, not prefs; only a
                // failed file write keeps the legacy prefs copy as
                // a fallback so the notes are not lost outright.
                val notesFile = File(updateCacheDir(context), NOTES_FILE)
                if (writeCacheText(notesFile, result.info.notes)) {
                    editor.remove(KEY_NOTES)
                } else {
                    editor.putString(KEY_NOTES, result.info.notes)
                }
                writeWindows(editor, result.windows)
            }

            is UpdateCheckResult.UpToDate -> {
                editor.putString(KEY_VERDICT, VERDICT_UP_TO_DATE)
                    .putString(KEY_LATEST_VERSION, result.latestVersion)
                    .putString(KEY_DOWNLOAD_URL, null)
                    .putLong(KEY_DOWNLOAD_SIZE, -1L)
                    .putString(KEY_DOWNLOAD_NAME, null)
                    .putString(KEY_PAGE_URL, null)
                    .remove(KEY_NOTES)
                    .putString(KEY_PUBLISHED_AT, result.publishedAt)
                    .putLong(KEY_VERSION_CODE, -1L)
                File(updateCacheDir(context), NOTES_FILE).delete()
                writeWindows(editor, result.windows)
            }

            is UpdateCheckResult.Failed -> Unit
        }

        editor.apply()
    }

    private fun writeWindows(
        editor: android.content.SharedPreferences.Editor,
        windows: WindowsInfo?,
    ) {
        editor.putString(KEY_WIN_VERSION, windows?.version)
            .putString(KEY_WIN_PAGE_URL, httpsUrlOrNull(windows?.pageUrl))
            .putString(KEY_WIN_PUBLISHED_AT, windows?.publishedAt)
    }
}
