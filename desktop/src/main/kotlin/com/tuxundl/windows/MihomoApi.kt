package com.tuxundl.windows

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/**
 * Client for the mihomo core's loopback REST API, the same control
 * surface the Android service talks to: version, proxy groups, node
 * selection, delay tests and connection totals.
 *
 * Failure vs. empty (#40): read calls keep their historical return
 * shapes (null / empty map / empty list) so existing callers do not
 * change (#58: connections() is the exception, it returns null on
 * failure), but every failure is recorded in [lastError] /
 * [lastErrorKind] and cleared by the next successful request. A
 * caller that shows "no data" can therefore tell "the core answered
 * with nothing" (lastError == null) apart from "the core did not
 * answer" (lastError != null). The fields are best-effort
 * diagnostics: concurrent calls race, last writer wins.
 */
class MihomoApi(
    private val base: String = "http://127.0.0.1:9090",
    // #107: per-start random controller secret (see CoreBridge).
    // Sent as a Bearer token on every request; empty means the
    // core was started without one and no header is sent. The
    // value must never reach a log line or an error message —
    // every message below names only the path and the status.
    private val secret: String = "",
) {

    /** Why the most recent request failed; null after a success. */
    enum class ErrorKind {
        /** No answer within the request timeout (core wedged/slow). */
        TIMEOUT,

        /** Connection refused/reset or connect timeout (core down). */
        CONNECT,

        /** The core answered with a non-200 status. */
        HTTP,

        /** The core answered 200 but the body did not parse. */
        PARSE,
    }

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lastErrorKind: ErrorKind? = null
        private set

    /** Epoch millis of the most recent failure; 0 if none yet. */
    @Volatile
    var lastErrorAtMs: Long = 0L
        private set

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    // #52: dirty-data-safe accessors. The jsonObject / jsonArray /
    // jsonPrimitive extension getters throw on a type mismatch (a
    // field arriving as null, an object where a string belongs),
    // which used to fail a whole page refresh over one bad entry.
    // These return null instead; callers skip or default the entry.
    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray

    private fun JsonElement?.asString(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.asLong(): Long? =
        (this as? JsonPrimitive)?.longOrNull

    private fun recordError(kind: ErrorKind, message: String) {
        lastErrorKind = kind
        lastError = message
        lastErrorAtMs = System.currentTimeMillis()
    }

    private fun clearError() {
        lastErrorKind = null
        lastError = null
    }

    private fun request(path: String, timeoutMs: Long): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofMillis(timeoutMs))
        // #107: every request goes through here (GET, PUT, DELETE),
        // so this is the one place the Authorization header is set.
        if (secret.isNotEmpty()) {
            builder.header("Authorization", "Bearer $secret")
        }
        return builder
    }

    /**
     * GET [path], returning the body on HTTP 200 and null otherwise.
     *
     * #40: connection-class failures (refused, reset, connect
     * timeout — the core restarting or a momentary socket hiccup)
     * are retried up to [retries] times with short backoff, so one
     * transient blip no longer blanks a page. A read timeout is NOT
     * retried: the core accepted the connection but is wedged, and
     * retrying would multiply the caller's wait (the home-page
     * watchdog polls totals() and counts failures). A non-200 is
     * not retried either — the core answered. Delay tests pass
     * retries = 0 because re-issuing them re-runs the test.
     *
     * Cancellation is honoured between attempts and during backoff;
     * a send already in flight is bounded by [timeoutMs] (the JDK
     * blocking send cannot be interrupted).
     */
    private suspend fun get(
        path: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        retries: Int = 2,
    ): String? {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                val response = withContext(Dispatchers.IO) {
                    client.send(
                        request(path, timeoutMs).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                }
                if (response.statusCode() == 200) {
                    clearError()
                    return response.body()
                }
                recordError(
                    ErrorKind.HTTP,
                    "GET $path answered HTTP ${response.statusCode()}",
                )
                return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpConnectTimeoutException) {
                // Connect timeout: retryable, like a refusal.
                if (!backoffBeforeRetry(path, attempt, retries, e)) return null
            } catch (e: HttpTimeoutException) {
                recordError(
                    ErrorKind.TIMEOUT,
                    "GET $path timed out after ${timeoutMs}ms",
                )
                return null
            } catch (e: IOException) {
                // Refused / reset / other socket failure.
                if (!backoffBeforeRetry(path, attempt, retries, e)) return null
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                recordError(ErrorKind.CONNECT, "GET $path interrupted")
                return null
            }
            attempt++
        }
    }

    /**
     * Record a connection-class failure and, if a retry is left,
     * wait a short backoff. Returns true when the caller should
     * retry. The backoff delay is cancellable.
     */
    private suspend fun backoffBeforeRetry(
        path: String,
        attempt: Int,
        retries: Int,
        cause: Exception,
    ): Boolean {
        recordError(
            ErrorKind.CONNECT,
            "GET $path failed: ${cause.javaClass.simpleName}" +
                (cause.message?.let { " ($it)" } ?: ""),
        )
        if (attempt >= retries) return false
        delay(RETRY_BACKOFF_MS.getOrElse(attempt) { 400L })
        return true
    }

    /** Core version string, or null when the core is not answering. */
    suspend fun version(): String? = versionProbe(DEFAULT_TIMEOUT_MS, retries = 2)

    private suspend fun versionProbe(timeoutMs: Long, retries: Int): String? =
        get("/version", timeoutMs, retries)?.let { body ->
            runCatching {
                json.parseToJsonElement(body).asObject()
                    ?.get("version").asString()
            }.getOrElse {
                recordError(ErrorKind.PARSE, "GET /version body did not parse")
                null
            }
        }

    /**
     * Poll until the core answers (#39). Bounded by a total
     * [totalTimeoutMs] deadline (15s) AND [attempts], whichever
     * comes first; each probe gets only [PROBE_TIMEOUT_MS] so a
     * black-holed port cannot stretch one probe to the old 10s and
     * 50 probes to minutes. A normally starting core refuses
     * connections instantly until it binds, so the 200ms poll still
     * notices it within a fraction of a second, and the 15s budget
     * is more generous than the old nominal 50 x 200ms (the default
     * attempt cap is high enough that the deadline, not the count,
     * is what binds). Returning
     * false keeps its old meaning for CoreBridge's cleanup path.
     */
    suspend fun waitReady(
        attempts: Int = 100,
        totalTimeoutMs: Long = 15_000,
    ): Boolean {
        val deadlineMs = System.currentTimeMillis() + totalTimeoutMs
        var tries = 0
        while (tries < attempts) {
            currentCoroutineContext().ensureActive()
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) return false
            val probeMs = minOf(PROBE_TIMEOUT_MS, remainingMs)
            if (versionProbe(probeMs, retries = 0) != null) return true
            tries++
            val leftMs = deadlineMs - System.currentTimeMillis()
            if (leftMs <= 0) return false
            delay(minOf(200L, leftMs))
        }
        return false
    }

    /**
     * All proxy entries by name. Group entries carry an `all` list of
     * member names and a `now` field with the current selection.
     */
    suspend fun proxies(): Map<String, JsonObject> =
        get("/proxies")?.let { body ->
            runCatching {
                // #52: entries that are not objects are dropped,
                // not fatal; a missing/non-object "proxies" field
                // is a parse failure, recorded so the UI can show
                // its core-error state (#51) instead of "no nodes".
                val proxiesObj = json.parseToJsonElement(body)
                    .asObject()?.get("proxies").asObject()
                    ?: error("no proxies object")
                proxiesObj.mapNotNull { (name, value) ->
                    value.asObject()?.let { name to it }
                }.toMap()
            }.getOrElse {
                recordError(ErrorKind.PARSE, "GET /proxies body did not parse")
                null
            }
        } ?: emptyMap()

    /** The core's effective rule list, in evaluation order. */
    suspend fun rules(): List<JsonObject> =
        get("/rules")?.let { body ->
            runCatching {
                // #52: same contract as proxies() — dirty entries
                // dropped, missing/non-array "rules" is a recorded
                // parse failure (#51).
                val rulesArray = json.parseToJsonElement(body)
                    .asObject()?.get("rules").asArray()
                    ?: error("no rules array")
                rulesArray.mapNotNull { it.asObject() }
            }.getOrElse {
                recordError(ErrorKind.PARSE, "GET /rules body did not parse")
                null
            }
        } ?: emptyList()

    /**
     * The node traffic currently exits through, for the home page.
     *
     * #80: only the GLOBAL group's selection answers this. Without
     * a GLOBAL group there is no honest answer, so return null and
     * let the page show its empty state — the old fallback reported
     * the first Selector group it found, which could be a group
     * traffic never passes through.
     */
    suspend fun currentNode(): String? =
        proxies()["GLOBAL"]?.get("now").asString()
            ?.takeIf { it.isNotBlank() }

    /** Switch the selected node of a proxy group. Never retried. */
    suspend fun selectProxy(group: String, name: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(group, "UTF-8").replace("+", "%20")
                val body = buildJsonObject { put("name", name) }.toString()
                val response = client.send(
                    request("/proxies/$encoded", DEFAULT_TIMEOUT_MS)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                val ok = response.statusCode() in listOf(200, 204)
                if (ok) {
                    clearError()
                } else {
                    recordError(
                        ErrorKind.HTTP,
                        "PUT /proxies/$group answered HTTP " +
                            response.statusCode(),
                    )
                }
                ok
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                recordError(
                    if (e is HttpTimeoutException) ErrorKind.TIMEOUT
                    else ErrorKind.CONNECT,
                    "PUT /proxies/$group failed: ${e.javaClass.simpleName}",
                )
                false
            }
        }

    /**
     * Delay-test every node of a group in one call. Returns the raw
     * name-to-delay map the core answers with; nodes missing from it
     * failed the test.
     *
     * #38: this gets its own, much longer HTTP timeout than the
     * default 10s. The core needs up to [timeoutMs] per node and
     * large groups do not finish instantly, so the old shared 10s
     * cut big groups off mid-test and the empty map read as "every
     * node is dead". Budget: max(30s, 4 x timeoutMs + 10s), capped
     * at 120s so a wedged core still fails in bounded time. With
     * the default timeoutMs = 5000 that is 30s. If the HTTP layer
     * does time out, [lastErrorKind] is TIMEOUT (and a line goes to
     * stderr), which distinguishes it from the core answering with
     * an empty map; the empty-map return shape is unchanged for
     * existing callers. Not retried: re-issuing re-runs the test.
     */
    suspend fun groupDelay(
        group: String,
        timeoutMs: Int = 5000,
    ): Map<String, Long?> {
        val encoded = URLEncoder.encode(group, "UTF-8").replace("+", "%20")
        val httpTimeoutMs = groupDelayHttpTimeoutMs(timeoutMs)
        // #111: nothing measured at all (empty map, or every
        // value null) is the only outcome worth a whole-group
        // re-test against a fallback target; a partial result is
        // already comparable within the group, and re-testing
        // could only shuffle it.
        val result = withDelayFallback<Map<String, Long?>>(
            isFailure = { map -> map.values.all { it == null } },
        ) { target ->
            val url = URLEncoder.encode(target, "UTF-8")
            val body = get(
                "/group/$encoded/delay?timeout=$timeoutMs&url=$url",
                timeoutMs = httpTimeoutMs,
                retries = 0,
            ) ?: return@withDelayFallback emptyMap()
            runCatching {
                val obj = json.parseToJsonElement(body).asObject()
                    ?: error("group delay body is not an object")
                // A non-numeric value reads as a failed test for
                // that node instead of failing the whole group
                // (#52); a node the core could not measure is
                // simply absent from the map.
                obj.mapValues { it.value.asLong() }
            }.getOrElse {
                recordError(
                    ErrorKind.PARSE,
                    "GET /group/$group/delay body did not parse",
                )
                emptyMap()
            }
        }
        if (result.values.all { it == null } &&
            lastErrorKind == ErrorKind.TIMEOUT
        ) {
            System.err.println(
                "MihomoApi: group delay test for '$group' timed out " +
                    "at the HTTP layer after ${httpTimeoutMs}ms " +
                    "(per-node timeout ${timeoutMs}ms); this is not " +
                    "the core reporting every node dead",
            )
        }
        return result
    }

    /**
     * One delay test for a node, in milliseconds; null on failure.
     * The HTTP timeout scales past [timeoutMs] so a caller asking
     * the core to wait longer than the default 10s is not cut off
     * by the client first. Not retried (re-issuing re-runs it).
     */
    suspend fun delay(name: String, timeoutMs: Int = 5000): Long? {
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val httpTimeoutMs = (timeoutMs.toLong() + 5_000L)
            .coerceIn(DEFAULT_TIMEOUT_MS, 60_000L)
        return withDelayFallback<Long?>(isFailure = { it == null }) { target ->
            val url = URLEncoder.encode(target, "UTF-8")
            get(
                "/proxies/$encoded/delay?timeout=$timeoutMs&url=$url",
                timeoutMs = httpTimeoutMs,
                retries = 0,
            )?.let { body ->
                runCatching {
                    json.parseToJsonElement(body).asObject()
                        ?.get("delay").asLong()
                }.getOrElse {
                    recordError(
                        ErrorKind.PARSE,
                        "GET /proxies/$name/delay body did not parse",
                    )
                    null
                }
            }
        }
    }

    /**
     * #111: run one delay test against [DELAY_TEST_URLS] in order
     * until one target produces a result. The preferred target
     * can be unreachable from a node's exit (Google hosts are
     * blocked from some exits), which used to read as every node
     * being dead; a fallback target on another provider separates
     * "target unreachable" from "node dead". A whole group is
     * re-tested against the same fallback, so the numbers stay
     * comparable within the group.
     *
     * Only a failure the core itself answered (an HTTP error from
     * the delay endpoint, or a group answer with nothing measured)
     * moves on to the next target. A timeout, a refused
     * connection or an unparseable body is the core's problem, not
     * the target's, and retrying it against another target would
     * only multiply the wait — those return at once.
     */
    private suspend fun <T> withDelayFallback(
        isFailure: (T) -> Boolean,
        attempt: suspend (target: String) -> T,
    ): T {
        var result = attempt(DELAY_TEST_URLS.first())
        for (target in DELAY_TEST_URLS.drop(1)) {
            if (!isFailure(result)) return result
            val kind = lastErrorKind
            if (kind != null && kind != ErrorKind.HTTP) return result
            result = attempt(target)
        }
        return result
    }

    /** One live connection as the connections page shows it. */
    data class ConnectionInfo(
        val id: String,
        val target: String,
        val network: String,
        val node: String,
        val download: Long,
        val upload: Long,
        val startedAt: String,
        val rule: String,
        /** Originating process, when the core reports one. */
        val process: String = "",
    )

    // #40: totals() (home page, every 2s) and connections()
    // (connections page, every 3s) read the same endpoint. They now
    // share one snapshot with a short TTL, so near-simultaneous
    // readers see the same numbers and the core is not asked for
    // two full snapshots back to back. The TTL stays well under
    // both poll intervals, so no poll is served a previous poll's
    // data. Failures are never cached and stale data is never
    // served on failure: the home-page watchdog relies on a null
    // totals() to count a dead core.
    private class ConnectionsSnapshot(
        val body: String,
        val fetchedAtMs: Long,
    )

    @Volatile
    private var connectionsSnapshot: ConnectionsSnapshot? = null

    private val connectionsMutex = Mutex()

    private suspend fun connectionsBody(): String? {
        connectionsSnapshot?.let { snap ->
            if (System.currentTimeMillis() - snap.fetchedAtMs <
                CONNECTIONS_TTL_MS
            ) {
                return snap.body
            }
        }
        return connectionsMutex.withLock {
            val snap = connectionsSnapshot
            if (snap != null &&
                System.currentTimeMillis() - snap.fetchedAtMs <
                CONNECTIONS_TTL_MS
            ) {
                return@withLock snap.body
            }
            val body = get("/connections")
            if (body != null) {
                connectionsSnapshot = ConnectionsSnapshot(
                    body,
                    System.currentTimeMillis(),
                )
            }
            body
        }
    }

    /**
     * The core's currently open connections, newest first.
     *
     * #58: null when the read failed (request failed, non-200, or
     * the body did not parse; [lastError] says which), so the page
     * can keep showing the previous list instead of flashing to a
     * fake "0 connections". A successful read with none open is
     * still an empty list. totals() is unchanged.
     */
    suspend fun connections(): List<ConnectionInfo>? =
        connectionsBody()?.let { body ->
            runCatching {
                // #52: a missing/null "connections" field is the
                // core's way of saying "none open", not an error;
                // dirty entries are dropped, dirty fields default.
                val items = json.parseToJsonElement(body).asObject()
                    ?.get("connections").asArray()
                    ?: return@runCatching emptyList<ConnectionInfo>()
                items.mapNotNull { item ->
                    val conn = item.asObject() ?: return@mapNotNull null
                    val meta = conn["metadata"].asObject()
                    val host = meta?.get("host").asString().orEmpty()
                    val ip = meta?.get("destinationIP").asString()
                        .orEmpty()
                    val port = meta?.get("destinationPort").asString()
                        .orEmpty()
                    val shown = host.ifBlank { ip }
                    ConnectionInfo(
                        id = conn["id"].asString().orEmpty(),
                        target = if (port.isBlank()) {
                            shown
                        } else {
                            "$shown:$port"
                        },
                        network = meta?.get("network").asString()
                            .orEmpty(),
                        node = conn["chains"].asArray()?.firstOrNull()
                            .asString().orEmpty(),
                        download = conn["download"].asLong() ?: 0L,
                        upload = conn["upload"].asLong() ?: 0L,
                        startedAt = conn["start"].asString().orEmpty(),
                        rule = conn["rule"].asString().orEmpty(),
                        process = meta?.get("process").asString()
                            .orEmpty(),
                    )
                }.reversed()
            }.getOrElse {
                recordError(
                    ErrorKind.PARSE,
                    "GET /connections body did not parse",
                )
                null
            }
        }

    /** Close requests are never retried (not read-only). */
    private suspend fun delete(path: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val response = client.send(
                    request(path, DEFAULT_TIMEOUT_MS).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                val ok = response.statusCode() in listOf(200, 204)
                if (ok) {
                    clearError()
                    // The shared snapshot no longer matches reality.
                    connectionsSnapshot = null
                } else {
                    recordError(
                        ErrorKind.HTTP,
                        "DELETE $path answered HTTP ${response.statusCode()}",
                    )
                }
                ok
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                recordError(
                    if (e is HttpTimeoutException) ErrorKind.TIMEOUT
                    else ErrorKind.CONNECT,
                    "DELETE $path failed: ${e.javaClass.simpleName}",
                )
                false
            }
        }

    /** Close one connection by id. */
    suspend fun closeConnection(id: String): Boolean {
        // #81: encode like every other path segment in this file;
        // a raw id containing a space or slash would break the URL
        // (or address a different connection).
        val encoded = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        return delete("/connections/$encoded")
    }

    /** Close every open connection. */
    suspend fun closeAllConnections(): Boolean = delete("/connections")

    /** Cumulative (download, upload) bytes across all connections. */
    suspend fun totals(): Pair<Long, Long>? =
        connectionsBody()?.let { body ->
            runCatching {
                val root = json.parseToJsonElement(body).asObject()
                    ?: error("connections body is not an object")
                val down = root["downloadTotal"].asLong() ?: 0L
                val up = root["uploadTotal"].asLong() ?: 0L
                down to up
            }.getOrElse {
                recordError(
                    ErrorKind.PARSE,
                    "GET /connections body did not parse",
                )
                null
            }
        }

    companion object {
        /** Default per-request HTTP timeout for ordinary reads. */
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L

        /** Per-probe timeout inside waitReady (#39). */
        const val PROBE_TIMEOUT_MS: Long = 1_500L

        /** Shared /connections snapshot lifetime (#40). */
        const val CONNECTIONS_TTL_MS: Long = 1_000L

        /** Backoff before retry 1 and 2 of a read (#40). */
        private val RETRY_BACKOFF_MS = listOf(150L, 400L)

        /**
         * Delay-test targets in preference order (#111). All three
         * are generate_204 connectivity-check endpoints, so a
         * successful test measures the same thing whichever target
         * answered:
         * - www.gstatic.com: the historical target, kept first so
         *   numbers stay comparable with earlier versions;
         * - connectivitycheck.gstatic.com: Google's dedicated
         *   connectivity-check host, reachable from some exits
         *   where the www host is not;
         * - cp.cloudflare.com: Cloudflare's captive-portal check,
         *   the non-Google fallback for exits where Google is
         *   blocked outright. HTTPS, so the figure includes a TLS
         *   handshake the HTTP targets skip — one more reason it
         *   is last, not first.
         */
        private val DELAY_TEST_URLS = listOf(
            "http://www.gstatic.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204",
        )

        /**
         * HTTP timeout for a group delay test (#38): at least 30s,
         * scaling with the per-node [timeoutMs], capped at 120s.
         */
        fun groupDelayHttpTimeoutMs(timeoutMs: Int): Long =
            maxOf(30_000L, timeoutMs.toLong() * 4L + 10_000L)
                .coerceAtMost(120_000L)
    }
}
