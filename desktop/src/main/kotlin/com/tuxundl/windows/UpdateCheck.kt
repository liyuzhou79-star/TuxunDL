package com.tuxundl.windows

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Update check for the desktop editions. Reads this repository's
 * release list and only considers tags shaped `<prefix><version>`
 * for the edition that is running — `win-v<version>` on Windows,
 * `linux-v<version>` on Linux, `mac-v<version>` on macOS. Android
 * releases (`v<version>`) and the other desktop editions' releases
 * are different products and never count here, mirroring the
 * platform filter the Android checker gained in 1.2.2. The three
 * desktop editions version independently; the running edition's
 * version comes from [BuildInfo.EDITION_VERSION], generated at
 * build time from `editionVersion` in desktop/build.gradle.kts —
 * that value is the single source of truth, and there is no
 * hand-synced copy of it in this file (#102).
 *
 * Two data sources, tried in order:
 * 1. The GitHub REST API (api.github.com). Unauthenticated requests
 *    are rate-limited per IP (60/hour), and behind shared carrier
 *    NAT egress addresses that quota is often already exhausted, so
 *    this source failing is a normal event, not an edge case.
 * 2. The releases Atom feed on github.com proper, which is not
 *    subject to the API quota. Entry links carry the tag
 *    (`/releases/tag/win-v<x.y.z>`), which is all the check needs.
 *
 * Outcomes are explicit (Windows 1.6.1): before that version every
 * failure — offline, timeout, rate limit, unparsable answer —
 * collapsed into the same "no newer version" result, so the
 * settings page happily reported "already up to date" when the
 * check had never succeeded. Failures now surface as [Result.Failed]
 * and the UI says so.
 */
object DesktopUpdateCheck {

    /** Release tag prefix of the running edition: "win-v" / "linux-v" / "mac-v". */
    val TAG_PREFIX: String = when {
        Platform.isLinux -> "linux-v"
        Platform.isMac -> "mac-v"
        else -> "win-v"
    }

    /**
     * Version of the running edition. #102: read straight from the
     * generated [BuildInfo], whose only source is `editionVersion`
     * in desktop/build.gradle.kts (each edition's build generates
     * its own value) — bumping a version there is enough, nothing
     * in this file needs a matching edit.
     */
    val CURRENT_VERSION: String = BuildInfo.EDITION_VERSION

    private const val RELEASES_URL =
        "https://api.github.com/repos/liyuzhou79-star/TuxunDL/releases?per_page=100"

    private const val ATOM_URL =
        "https://github.com/liyuzhou79-star/TuxunDL/releases.atom"

    private const val TAG_PAGE_PREFIX =
        "https://github.com/liyuzhou79-star/TuxunDL/releases/tag/"

    private val tagPattern =
        Regex("^" + Regex.escape(TAG_PREFIX) + "(\\d+)\\.(\\d+)\\.(\\d+)$")

    /** Release tags as they appear in Atom entry links. */
    private val atomTagPattern = Regex(
        "/releases/tag/(" + Regex.escape(TAG_PREFIX) + "\\d+\\.\\d+\\.\\d+)",
    )

    /** The three honest outcomes of an update check. */
    sealed interface Result {
        /** A strictly newer release of this edition exists. */
        data class UpdateAvailable(
            /** Newer version without the prefix, e.g. "1.1.0". */
            val version: String,
            /** Release page of the newer version. */
            val pageUrl: String?,
        ) : Result

        /** The newest release of this edition is not newer than the running one. */
        object UpToDate : Result

        /** The check produced no verdict; [reason] says why. */
        data class Failed(val reason: String) : Result
    }

    /**
     * One source's outcome (audit #69). "Parsed fine but holds no
     * release of this edition" is its own state: with the release
     * list spanning every edition, an empty window says nothing
     * about the network, and must not be reported as a network
     * failure.
     */
    private sealed interface SourceOutcome {
        /** The source named this edition's newest release. */
        data class Found(val result: Result) : SourceOutcome

        /** The source answered and parsed, but has no release of this edition. */
        object NoRelease : SourceOutcome

        /** Network error, bad status, or an unparsable answer. */
        object Failed : SourceOutcome
    }

    suspend fun check(): Result = withContext(Dispatchers.IO) {
        val api = checkViaApi()
        if (api is SourceOutcome.Found) return@withContext api.result
        val atom = checkViaAtom()
        if (atom is SourceOutcome.Found) return@withContext atom.result
        // Either source parsing cleanly with no release of this
        // edition means the network worked — say that, not
        // "network down". Only two outright failures are a
        // network / rate-limit problem.
        if (api is SourceOutcome.NoRelease || atom is SourceOutcome.NoRelease) {
            Result.Failed("没找到本版的发布记录，可能还没发布新版")
        } else {
            Result.Failed("网络不通或接口限流")
        }
    }

    /** Primary source: the REST release list. */
    private fun checkViaApi(): SourceOutcome {
        val body = httpGet(RELEASES_URL, "application/vnd.github+json")
            ?: return SourceOutcome.Failed

        // Parse and scan as one step: a malformed entry anywhere
        // makes the whole answer unparsable, not "no release".
        val found = runCatching {
            val releases = Json.parseToJsonElement(body).jsonArray
            var best: Triple<Int, Int, Int>? = null
            var bestText: String? = null
            var bestUrl: String? = null
            for (release in releases) {
                val obj = release.jsonObject
                // #103: drafts and prereleases are not updates a
                // user should be offered.
                if (obj["draft"]?.jsonPrimitive?.content == "true") continue
                if (obj["prerelease"]?.jsonPrimitive?.content == "true") {
                    continue
                }
                val tag = obj["tag_name"]?.jsonPrimitive?.content ?: continue
                val match = tagPattern.matchEntire(tag) ?: continue
                val version = Triple(
                    match.groupValues[1].toInt(),
                    match.groupValues[2].toInt(),
                    match.groupValues[3].toInt(),
                )
                if (best == null || compare(version, best!!) > 0) {
                    best = version
                    bestText = "${version.first}.${version.second}.${version.third}"
                    bestUrl = obj["html_url"]?.jsonPrimitive?.content
                }
            }
            if (best == null) null else verdict(best!!, bestText!!, bestUrl)
        }.getOrElse { return SourceOutcome.Failed }

        // A parsed list without a single release of this edition is
        // not a trustworthy "up to date" — let the fallback source
        // try, and remember the parse itself succeeded.
        return if (found == null) {
            SourceOutcome.NoRelease
        } else {
            SourceOutcome.Found(found)
        }
    }

    /**
     * Fallback source: the releases Atom feed. Entries are
     * newest-first public releases (drafts never appear) and the
     * tag in each entry link is enough to find the newest version
     * of this edition. Boundary (#103): the feed carries no
     * prerelease marker, so unlike the API path this fallback
     * cannot skip prereleases — if the newest release of this
     * edition were a prerelease, the fallback could offer it. It
     * only runs when the API path has already failed, which is
     * the accepted trade-off for still answering at all.
     */
    private fun checkViaAtom(): SourceOutcome {
        val body = httpGet(ATOM_URL, "application/atom+xml")
            ?: return SourceOutcome.Failed

        // A 200 that is not a feed at all (a proxy error page, say)
        // is a parse failure, not "parsed, but no release of this
        // edition" — only a real feed with no matching tag counts
        // as the latter.
        if (!body.contains("<feed")) return SourceOutcome.Failed

        val found = runCatching {
            var best: Triple<Int, Int, Int>? = null
            var bestTag: String? = null
            for (match in atomTagPattern.findAll(body)) {
                val tag = match.groupValues[1]
                val parts = tag.removePrefix(TAG_PREFIX).split(".")
                val version = Triple(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
                if (best == null || compare(version, best!!) > 0) {
                    best = version
                    bestTag = tag
                }
            }
            if (best == null || bestTag == null) {
                null
            } else {
                val bestText = bestTag!!.removePrefix(TAG_PREFIX)
                verdict(best!!, bestText, TAG_PAGE_PREFIX + bestTag)
            }
        }.getOrElse { return SourceOutcome.Failed }

        return if (found == null) {
            SourceOutcome.NoRelease
        } else {
            SourceOutcome.Found(found)
        }
    }

    /** Compare the newest found version against the running one. */
    private fun verdict(
        best: Triple<Int, Int, Int>,
        bestText: String,
        pageUrl: String?,
    ): Result {
        val current = CURRENT_VERSION.split(".").map { it.toInt() }
        val currentTriple = Triple(current[0], current[1], current[2])
        return if (compare(best, currentTriple) > 0) {
            Result.UpdateAvailable(bestText, pageUrl)
        } else {
            Result.UpToDate
        }
    }

    /** GET with generous timeouts; null unless the answer is 200. */
    private fun httpGet(url: String, accept: String): String? = runCatching {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
        val request = HttpRequest.newBuilder(URI.create(url))
            .header("Accept", accept)
            .header("User-Agent", "TuxunDL-${Platform.editionName}")
            .timeout(Duration.ofSeconds(20))
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() == 200) response.body() else null
    }.getOrNull()

    private fun compare(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int =
        compareValuesBy(a, b, { it.first }, { it.second }, { it.third })
}
