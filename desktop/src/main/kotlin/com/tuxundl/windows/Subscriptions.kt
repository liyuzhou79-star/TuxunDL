package com.tuxundl.windows

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID

/** One saved subscription: a name, its URL and the last fetch time. */
@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long = 0,
    /** Traffic used so far (upload + download), from the provider. */
    val trafficUsed: Long = 0,
    /** Total traffic quota; 0 when the provider does not report one. */
    val trafficTotal: Long = 0,
    /** Plan expiry as epoch seconds; 0 when not reported. */
    val expireAt: Long = 0,
)

/** A plan-expiry warning: the text plus whether the plan already expired. */
internal data class ExpiryWarning(val text: String, val expired: Boolean)

/**
 * Warning for a plan that expires within three days or already has.
 * Null when the expiry is unknown or comfortably far away; callers
 * fall back to showing the plain expiry date then.
 */
internal fun expiryWarning(expireAt: Long): ExpiryWarning? {
    if (expireAt <= 0) return null
    if (System.currentTimeMillis() / 1000 >= expireAt) {
        return ExpiryWarning("已到期，请续费或更换订阅", expired = true)
    }
    val today = java.time.LocalDate.now()
    val expireDate = java.time.Instant.ofEpochSecond(expireAt)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
    val days = java.time.temporal.ChronoUnit.DAYS.between(today, expireDate)
    return when {
        days <= 0L -> ExpiryWarning("今天到期，请尽快续费", expired = false)
        days <= 3L -> ExpiryWarning("还有 $days 天到期", expired = false)
        else -> null
    }
}

/** A subscription id is only safe as a file name when it matches this. */
internal fun isValidSubscriptionId(id: String): Boolean =
    id.matches(Regex("[A-Za-z0-9_-]+"))

/**
 * Normalised form of a subscription URL for duplicate comparison,
 * or null when [raw] is not a usable http/https URL with a host.
 * Scheme and host are lower-cased, a default port (80/443) is
 * dropped, trailing slashes on the path are stripped and the
 * fragment (never sent to the server) is ignored. Path and query
 * keep their original case — tokens in them are case-sensitive.
 * The stored URL itself is left untouched; this is only the
 * comparison key.
 */
internal fun normalizedSubscriptionUrl(raw: String): String? {
    val uri = runCatching { URI.create(raw.trim()) }.getOrNull()
        ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host
        ?.removePrefix("[")?.removeSuffix("]")
        ?.lowercase()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    val port = uri.port
    val keepPort = port >= 0 &&
        !(scheme == "http" && port == 80) &&
        !(scheme == "https" && port == 443)
    val path = (uri.rawPath ?: "").trimEnd('/')
    return buildString {
        append(scheme).append("://")
        uri.rawUserInfo?.let { append(it).append('@') }
        if (host.contains(':')) {
            append('[').append(host).append(']')
        } else {
            append(host)
        }
        if (keepPort) append(':').append(port)
        append(path)
        uri.rawQuery?.let { append('?').append(it) }
    }
}

/**
 * Warning for a subscription URL that is plaintext http and/or
 * points at a private, loopback or link-local literal address
 * (or `localhost`), or null when there is nothing to warn about.
 * Only the literal host is classified — no DNS resolution — so a
 * public name that resolves to a private address is not caught.
 * Callers show this under the URL field and still allow saving:
 * a self-hosted subscription on the LAN is a legitimate setup,
 * the user just should know the link is not going to a public
 * https server. Unparseable input returns null; the format error
 * is reported by the existing validation instead.
 */
internal fun subscriptionUrlWarning(raw: String): String? {
    val uri = runCatching { URI.create(raw.trim()) }.getOrNull()
        ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host
        ?.removePrefix("[")?.removeSuffix("]")
        ?.lowercase()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    val local = isPrivateOrLocalHost(host)
    return when {
        scheme == "http" && local ->
            "链接是 http 明文且指向本机／局域网地址，订阅内容可能被窃听，请确认来源可信"
        local ->
            "链接指向本机／局域网地址，请确认这是你自己的订阅服务"
        scheme == "http" ->
            "链接是 http 明文，订阅内容可能被窃听，建议改用 https 链接"
        else -> null
    }
}

/** The four octets of a dotted-quad IPv4 literal, or null. */
private fun parseIpv4Literal(host: String): List<Int>? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = parts.map { part ->
        if (part.isEmpty() || part.length > 3 ||
            !part.all { it.isDigit() }
        ) {
            return null
        }
        part.toInt().takeIf { it in 0..255 } ?: return null
    }
    return octets
}

/** The eight groups of an IPv6 literal, or null when malformed. */
private fun parseIpv6Literal(host: String): List<Int>? {
    // Drop a zone id (`fe80::1%eth0`); it does not change the range.
    val text = host.substringBefore('%')
    if (!text.contains(':')) return null
    val halves = text.split("::")
    if (halves.size > 2) return null

    fun groupsOf(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val groups = mutableListOf<Int>()
        val pieces = part.split(':')
        for ((index, piece) in pieces.withIndex()) {
            if (piece.contains('.')) {
                // Embedded IPv4 tail (`::ffff:192.0.2.1`) counts as
                // two groups and is only legal at the very end.
                if (index != pieces.lastIndex) return null
                val octets = parseIpv4Literal(piece) ?: return null
                groups.add((octets[0] shl 8) or octets[1])
                groups.add((octets[2] shl 8) or octets[3])
            } else {
                if (piece.isEmpty() || piece.length > 4) return null
                groups.add(piece.toIntOrNull(16) ?: return null)
            }
        }
        return groups
    }

    val head = groupsOf(halves[0]) ?: return null
    if (halves.size == 1) return head.takeIf { it.size == 8 }
    val tail = groupsOf(halves[1]) ?: return null
    val missing = 8 - head.size - tail.size
    if (missing < 1) return null
    return head + List(missing) { 0 } + tail
}

/**
 * True when [host] (already lower-cased, brackets stripped) is a
 * loopback literal: `localhost`, 127/8, `::1` or `0.0.0.0`.
 * Literal only, no DNS resolution.
 */
private fun isLoopbackHost(host: String): Boolean {
    val name = host.trimEnd('.')
    if (name == "localhost") return true
    parseIpv4Literal(name)?.let { octets ->
        return octets[0] == 127 || octets.all { it == 0 }
    }
    parseIpv6Literal(name)?.let { groups ->
        return groups.dropLast(1).all { it == 0 } && groups.last() == 1
    }
    return false
}

/**
 * True when [host] is loopback (see [isLoopbackHost]) or a
 * private / link-local / unique-local literal: 10/8, 172.16/12,
 * 192.168/16, 169.254/16, fe80::/10 or fc00::/7. Literal only,
 * no DNS resolution.
 */
private fun isPrivateOrLocalHost(host: String): Boolean {
    if (isLoopbackHost(host)) return true
    val name = host.trimEnd('.')
    parseIpv4Literal(name)?.let { octets ->
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 169 && octets[1] == 254)
    }
    parseIpv6Literal(name)?.let { groups ->
        val first = groups[0]
        return first in 0xfe80..0xfebf || first in 0xfc00..0xfdff
    }
    return false
}

/** Largest subscription body fetch() will read (10 MB); larger fails. */
private const val MAX_FETCH_BYTES = 10L * 1024 * 1024

/**
 * Subscription storage under the app data dir: the list lives in
 * `subscriptions.json`, each fetched config in `profiles/<id>.yaml`,
 * and the active one is copied to the profile file CoreBridge reads.
 * Configs are the same mihomo YAML the Android edition consumes.
 *
 * Failure rules (1.6.13): a damaged `subscriptions.json` is never
 * silently treated as "no subscriptions" — loadResult() fails, the
 * damaged file is renamed to `subscriptions.json.corrupt` and kept,
 * and the error is held in [consumeLoadError] so the UI can tell the
 * user. save() writes a temp file and atomically renames it over the
 * target, so a crash mid-write cannot leave a truncated list.
 */
object SubscriptionStore {

    /**
     * #63: one lock for save/loadResult/consumeLoadError. save()
     * rewrites the whole file and loadResult() can rename a damaged
     * file and write sanitised ids back, so racing calls could lose
     * updates or rename a file another thread just wrote.
     * sanitizeIds() calling save() from inside loadResult() is fine
     * — the monitor is reentrant. [lastLoadError] is only ever
     * touched under this lock.
     */
    private val lock = Any()

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    /**
     * The error from the most recent failed load(), if any. It is
     * sticky on purpose: the app loads subscriptions at startup
     * (auto-update) before the user ever opens the subscriptions
     * page, so the page consumes it there instead of the failure
     * vanishing silently. Cleared by [consumeLoadError] and by a
     * successful [save].
     */
    private var lastLoadError: Throwable? = null

    /** Take the pending load error, if any, and clear it. */
    fun consumeLoadError(): Throwable? = synchronized(lock) {
        val error = lastLoadError
        lastLoadError = null
        error
    }

    private fun listFile(): File = File(CoreBridge.workDir, "subscriptions.json")

    private fun profilesDir(): File =
        File(CoreBridge.workDir, "profiles").apply { mkdirs() }

    /**
     * Load the list, failing instead of returning an empty list when
     * the file is damaged. On failure the damaged file is renamed to
     * `subscriptions.json.corrupt` (one copy, replaced) so a later
     * save() cannot overwrite it, and the error is recorded for
     * [consumeLoadError]. A missing file is not an error — it just
     * means no subscriptions yet. Loaded ids are sanitised (see
     * [sanitizeIds]): illegal ids and duplicates get a fresh id, and
     * the fixed list is written back.
     */
    fun loadResult(): Result<List<Subscription>> = synchronized(lock) {
        val file = listFile()
        if (!file.exists()) {
            Result.success(emptyList())
        } else {
            runCatching {
                sanitizeIds(json.decodeFromString<List<Subscription>>(file.readText()))
            }.onFailure { error ->
                lastLoadError = error
                runCatching {
                    Files.move(
                        file.toPath(),
                        File(CoreBridge.workDir, "subscriptions.json.corrupt").toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
        }
    }

    /**
     * Best-effort load for callers that only need "whatever is
     * there" (backup export, onboarding): a damaged file still
     * yields an empty list here, but the damage is recorded and the
     * file is preserved — see [loadResult]. The subscriptions page
     * uses [loadResult] so the user gets told.
     */
    fun load(): List<Subscription> = loadResult().getOrDefault(emptyList())

    /**
     * Atomically replace the stored list: write the whole file to
     * `subscriptions.json.tmp` first, then rename it over the
     * target (ATOMIC_MOVE, with a plain rename as fallback), so a
     * crash mid-write leaves the old complete file, never a
     * truncated one.
     */
    fun save(list: List<Subscription>) {
        synchronized(lock) {
            saveLocked(list)
        }
    }

    /** Body of [save]; callers must already hold [lock]. */
    private fun saveLocked(list: List<Subscription>) {
        CoreBridge.workDir.mkdirs()
        writeTextAtomically(listFile(), json.encodeToString(list))
        lastLoadError = null
    }

    /**
     * Replace [target] with [text] atomically: write the whole
     * content to a uniquely named temp file in the same directory
     * first, then rename it over the target (ATOMIC_MOVE, with a
     * plain rename as fallback). The unique temp name keeps two
     * concurrent writers of the same target (an automatic and a
     * manual update of one subscription) from tearing each
     * other's temp file; whoever renames last wins with a
     * complete file either way.
     */
    private fun writeTextAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(
            target.parentFile,
            "${target.name}.${UUID.randomUUID()}.tmp",
        )
        try {
            tmp.writeText(text)
            runCatching {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.onFailure {
                // ATOMIC_MOVE is not guaranteed on every
                // filesystem; fall back to a plain rename of the
                // complete temp file.
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    /**
     * Reassign ids that are illegal (anything outside
     * `[A-Za-z0-9_-]+`, so they can never escape `profiles/` as a
     * file name) or duplicated (the second and later owners get a
     * fresh id, so two subscriptions can no longer overwrite each
     * other's config or delete each other's file). When [persist] is
     * true and anything changed, the fixed list is written back so
     * the repair sticks.
     */
    private fun sanitizeIds(
        list: List<Subscription>,
        persist: Boolean = true,
    ): List<Subscription> {
        val seen = mutableSetOf<String>()
        var changed = false
        val fixed = list.map { sub ->
            var id = sub.id
            if (!isValidSubscriptionId(id) || !seen.add(id)) {
                id = UUID.randomUUID().toString()
                seen.add(id)
                changed = true
            }
            if (id != sub.id) sub.copy(id = id) else sub
        }
        if (changed && persist) runCatching { save(fixed) }
        return fixed
    }

    fun newSubscription(name: String, url: String): Subscription =
        Subscription(
            id = UUID.randomUUID().toString(),
            name = name,
            url = url,
        )

    /**
     * The fetched config file of a subscription. Refuses illegal
     * ids instead of letting them become a path outside `profiles/`;
     * every id that reaches here has already passed [sanitizeIds]
     * (load/replaceAll) or is a fresh full UUID, so this only fires
     * on a hand-built Subscription.
     */
    fun profileFile(sub: Subscription): File {
        require(isValidSubscriptionId(sub.id)) { "订阅 id 非法：${sub.id}" }
        return File(profilesDir(), "${sub.id}.yaml")
    }

    /**
     * A network-class fetch failure (timeout, connection failure)
     * worth retrying. [failure] is the sanitised exception handed
     * back to the caller when retries run out — its message is a
     * fixed classification, never the raw error (which can embed
     * the subscription URL and its token).
     */
    private class RetryableFetchException(
        val failure: Exception,
    ) : Exception()

    /**
     * Parse and validate a subscription URL before any request is
     * built. Every failure is a fixed message: URI parsing errors
     * embed the full input (token included), so the raw exception
     * must never reach the UI.
     */
    private fun validatedSubscriptionUri(raw: String): URI {
        val uri = runCatching { URI.create(raw.trim()) }.getOrNull()
            ?: error("订阅链接格式不正确")
        val scheme = uri.scheme?.lowercase()
        check(scheme == "http" || scheme == "https") {
            "只支持 http/https 订阅链接"
        }
        check(!uri.host.isNullOrBlank()) { "订阅链接缺少主机名" }
        // The core's own controller listens on loopback port 9090
        // by default; a "subscription" pointing there is never a
        // provider config, so refuse it outright instead of
        // fetching the controller API. When 9090 is taken the
        // controller moves to another port (not exposed here), so
        // other loopback ports only get the URL warning.
        val host = uri.host
            .removePrefix("[").removeSuffix("]")
            .lowercase()
        check(!(uri.port == 9090 && isLoopbackHost(host))) {
            "订阅链接指向本机控制器端口（9090），已拒绝拉取"
        }
        return uri
    }

    /**
     * Download the subscription's config and store it. The URL must
     * be http/https with a host; the body is read with a 10 MB cap
     * (larger fails instead of filling memory); and the body must
     * structurally look like a mihomo config — a top-level
     * `proxies:` list, each item carrying `name`, `type` and
     * `server` — otherwise it fails as "内容不像订阅配置". That
     * keeps HTML error pages and login walls out of the profile dir.
     *
     * Network-class failures (timeout, connection failure) retry
     * twice with 1s/3s backoff, so one weak-network hiccup does not
     * fail the update. HTTP errors and content validation failures
     * never retry — the server already answered. Cancellation is
     * honoured between attempts and never swallowed into a Result.
     * Every failure message is a fixed classification; the raw
     * exception (which can contain the URL and its token) is never
     * passed on.
     */
    suspend fun fetch(sub: Subscription): Result<Subscription> =
        withContext(Dispatchers.IO) {
            val uri = try {
                validatedSubscriptionUri(sub.url)
            } catch (e: IllegalStateException) {
                return@withContext Result.failure(e)
            }
            var lastFailure: Exception? = null
            for (attempt in 0..2) {
                if (attempt > 0) {
                    // Backoff before retry 1 and 2; delay() throws
                    // CancellationException when the caller cancels.
                    delay(if (attempt == 1) 1_000 else 3_000)
                    currentCoroutineContext().ensureActive()
                }
                try {
                    return@withContext Result.success(fetchOnce(sub, uri))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RetryableFetchException) {
                    lastFailure = e.failure
                } catch (e: Exception) {
                    return@withContext Result.failure(e)
                }
            }
            Result.failure(
                lastFailure ?: IllegalStateException("拉取失败，请重试"),
            )
        }

    /** One fetch attempt; see [fetch] for the retry policy. */
    private fun fetchOnce(sub: Subscription, uri: URI): Subscription {
        val request = try {
            HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "clash.meta")
                .GET()
                .build()
        } catch (e: IllegalArgumentException) {
            error("订阅链接格式不正确")
        }
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: HttpTimeoutException) {
            throw RetryableFetchException(
                HttpTimeoutException("网络超时，请检查网络后重试"),
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("拉取已取消")
        } catch (e: IOException) {
            throw RetryableFetchException(
                IOException("网络连接失败，请检查网络后重试"),
            )
        }
        if (response.statusCode() != 200) {
            runCatching { response.body().close() }
            error("HTTP ${response.statusCode()}")
        }

        val body = try {
            readCapped(response.body(), MAX_FETCH_BYTES)
        } catch (e: IOException) {
            throw RetryableFetchException(
                IOException("网络连接失败，请检查网络后重试"),
            )
        } ?: error("订阅内容超过 10 MB 上限")
        check(looksLikeSubscriptionConfig(body)) {
            "返回的内容不像订阅配置"
        }

        try {
            writeTextAtomically(profileFile(sub), body)
        } catch (e: IOException) {
            error("保存订阅配置失败，请重试")
        } catch (e: IllegalArgumentException) {
            error("订阅数据异常，请删除后重新添加")
        }
        val userInfo = response.headers()
            .firstValue("subscription-userinfo")
            .map { parseUserInfo(it) }
            .orElse(null)
        return if (userInfo != null) {
            sub.copy(
                updatedAt = System.currentTimeMillis(),
                trafficUsed = userInfo.first,
                trafficTotal = userInfo.second,
                expireAt = userInfo.third,
            )
        } else {
            // No usage header this time: keep what we already
            // knew instead of wiping the traffic info.
            sub.copy(updatedAt = System.currentTimeMillis())
        }
    }

    /**
     * Read at most [maxBytes] bytes from [stream] as UTF-8 text.
     * Returns null as soon as the stream passes the cap, without
     * reading the rest into memory.
     */
    private fun readCapped(stream: InputStream, maxBytes: Long): String? {
        stream.use {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8)
        }
    }

    /**
     * Minimal structural check that [body] is a mihomo subscription
     * config: a top-level `proxies:` key holding a non-empty list,
     * each item a mapping with non-blank `name`, `type` and `server`
     * keys. This is a validator, not a general YAML parser — it only
     * understands the block mappings and sequences it needs (plus
     * the `proxies: [{...}, ...]` flow form), and anything it cannot
     * recognise fails closed instead of guessing. There is no YAML
     * library in the desktop dependencies, so this is hand-rolled.
     */
    private fun looksLikeSubscriptionConfig(body: String): Boolean {
        val lines = body.lines()
        var index = 0

        /** Leading-space count; -1 when the line uses tab indentation. */
        fun indentOf(line: String): Int {
            var i = 0
            while (i < line.length && line[i] == ' ') i++
            if (i < line.length && line[i] == '\t') return -1
            return i
        }

        /** Cut a ` # comment` tail, keeping `#` inside quotes. */
        fun stripComment(line: String): String {
            var inSingle = false
            var inDouble = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    c == '\'' && !inDouble -> inSingle = !inSingle
                    c == '"' && !inSingle -> inDouble = !inDouble
                    c == '#' && !inSingle && !inDouble &&
                        (i == 0 || line[i - 1] == ' ' || line[i - 1] == '\t') ->
                        return line.substring(0, i)
                }
                i++
            }
            return line
        }

        fun isIgnorable(line: String): Boolean {
            val trimmed = line.trim()
            return trimmed.isEmpty() || trimmed.startsWith("#") ||
                trimmed == "---" || trimmed == "..."
        }

        /** The key of a `key:` / `key: value` line, or null. */
        fun mappingKey(text: String): String? =
            Regex("""^["']?([A-Za-z0-9_-]+)["']?\s*:""")
                .find(text.trimStart())?.groupValues?.get(1)

        /** The (comment-free, unquoted) value after a `key:`. */
        fun valueAfterKey(text: String): String {
            val colon = text.indexOf(':')
            if (colon < 0) return ""
            val raw = stripComment(text.substring(colon + 1)).trim()
            if (raw.length >= 2 &&
                (raw.startsWith('"') && raw.endsWith("\"") ||
                    raw.startsWith('\'') && raw.endsWith("'"))
            ) {
                return raw.substring(1, raw.length - 1).trim()
            }
            return raw
        }

        /** Split a `[...]` flow list on top-level commas. */
        fun splitFlowList(value: String): List<String>? {
            if (!value.startsWith("[") || !value.endsWith("]")) return null
            val inner = value.substring(1, value.length - 1)
            val items = mutableListOf<String>()
            var depth = 0
            var inSingle = false
            var inDouble = false
            var start = 0
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                when {
                    c == '\'' && !inDouble -> inSingle = !inSingle
                    c == '"' && !inSingle -> inDouble = !inDouble
                    !inSingle && !inDouble && (c == '{' || c == '[') -> depth++
                    !inSingle && !inDouble && (c == '}' || c == ']') -> {
                        depth--
                        if (depth < 0) return null
                    }
                    !inSingle && !inDouble && c == ',' && depth == 0 -> {
                        items.add(inner.substring(start, i).trim())
                        start = i + 1
                    }
                }
                i++
            }
            if (depth != 0 || inSingle || inDouble) return null
            val tail = inner.substring(start).trim()
            if (tail.isNotEmpty()) items.add(tail)
            return items.filter { it.isNotEmpty() }
        }

        /** True when a `{...}` flow mapping holds all [keys] non-blank. */
        fun flowMappingHasKeys(item: String, vararg keys: String): Boolean {
            val trimmed = item.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
            return keys.all { key ->
                val match = Regex(
                    """["']?${Regex.escape(key)}["']?\s*:\s*("[^"]*"|'[^']*'|[^,}\s][^,}]*)""",
                ).find(trimmed) ?: return@all false
                match.groupValues[1].trim().trim('"', '\'').isNotBlank()
            }
        }

        // Find the top-level `proxies:` line.
        var proxiesAt = -1
        var proxiesInline = ""
        while (index < lines.size) {
            val raw = lines[index]
            if (isIgnorable(raw)) {
                index++
                continue
            }
            val indent = indentOf(raw)
            if (indent < 0) return false
            if (indent == 0) {
                val text = stripComment(raw).trimEnd()
                if (mappingKey(text) == "proxies") {
                    proxiesAt = index
                    proxiesInline = valueAfterKey(text)
                    break
                }
            }
            index++
        }
        if (proxiesAt < 0) return false

        // Flow style: `proxies: [{name: ..., type: ..., server: ...}]`.
        if (proxiesInline.isNotEmpty()) {
            if (!proxiesInline.startsWith("[")) return false
            val items = splitFlowList(proxiesInline) ?: return false
            if (items.isEmpty()) return false
            return items.all {
                flowMappingHasKeys(it, "name", "type", "server")
            }
        }

        // Block style: a sequence of `- ` items after the key.
        index = proxiesAt + 1
        var dashIndent = -1
        fun keyIndent() = dashIndent + 2
        var currentKeys = mutableSetOf<String>()
        var items = 0
        fun closeItem(): Boolean {
            if (items == 0) return true
            return currentKeys.containsAll(listOf("name", "type", "server"))
        }

        while (index < lines.size) {
            val raw = lines[index]
            if (isIgnorable(raw)) {
                index++
                continue
            }
            val indent = indentOf(raw)
            if (indent < 0) return false
            val text = stripComment(raw).trimEnd()
            if (dashIndent < 0) {
                // First content line after `proxies:` must be a `- `
                // item (an indentless sequence at indent 0 is valid
                // YAML too); anything else means no list at all.
                val trimmed = text.trimStart()
                if (!trimmed.startsWith("-") ||
                    (trimmed.length > 1 && trimmed[1] != ' ')
                ) {
                    return false
                }
                dashIndent = indent
                // Fall through to the item handling below.
            }
            if (indent < dashIndent) break
            if (indent == dashIndent) {
                val trimmed = text.trimStart()
                if (!trimmed.startsWith("-")) break
                if (trimmed.length > 1 && trimmed[1] != ' ') return false
                if (!closeItem()) return false
                items++
                currentKeys = mutableSetOf()
                val afterDash = trimmed.substring(1).trimStart()
                if (afterDash.isNotEmpty()) {
                    if (afterDash.startsWith("{")) {
                        if (!flowMappingHasKeys(
                                afterDash,
                                "name",
                                "type",
                                "server",
                            )
                        ) {
                            return false
                        }
                        currentKeys.addAll(listOf("name", "type", "server"))
                    } else {
                        val key = mappingKey(afterDash) ?: return false
                        if (valueAfterKey(afterDash).isNotBlank()) {
                            currentKeys.add(key)
                        }
                    }
                }
                index++
                continue
            }
            // Deeper than the dash: content of the current item.
            if (items == 0) return false
            if (indent == keyIndent()) {
                val key = mappingKey(text.trimStart())
                if (key != null &&
                    valueAfterKey(text.trimStart()).isNotBlank()
                ) {
                    currentKeys.add(key)
                }
            }
            // Lines deeper than the key indent are nested values.
            index++
        }
        if (!closeItem()) return false
        return items > 0
    }

    /**
     * Parse a `subscription-userinfo` response header
     * (`upload=..; download=..; total=..; expire=..`, expire in epoch
     * seconds) into used bytes, total bytes and expiry. Returns null
     * when the header carries no usable total.
     */
    private fun parseUserInfo(header: String): Triple<Long, Long, Long>? {
        val fields = header.split(';').mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2) {
                kv[0].trim() to kv[1].trim().toLongOrNull()
            } else {
                null
            }
        }.toMap()
        // Clamp provider-supplied numbers to sane ranges: a
        // negative or absurd header must not turn into negative
        // traffic or an expiry date past 2100-01-01. A total that
        // clamps to zero carries no usable quota, same as a
        // missing total.
        val total = (fields["total"] ?: return null).coerceAtLeast(0L)
        if (total <= 0L) return null
        val used = ((fields["upload"] ?: 0L) +
            (fields["download"] ?: 0L)).coerceAtLeast(0L)
        val expire = (fields["expire"] ?: 0L)
            .coerceIn(0L, 4102444800L)
        return Triple(used, total, expire)
    }

    /**
     * File holding the id of the current subscription, next to
     * `subscriptions.json` in the data dir. The id is the active
     * mark: comparing `current.yaml` contents against each
     * subscription's own file (the old way) loses the mark as
     * soon as the current subscription is updated — its own file
     * moves on while `current.yaml` still holds the old copy —
     * and picks the wrong owner when two subscriptions happen to
     * hold identical configs.
     */
    private fun currentIdFile(): File =
        File(CoreBridge.workDir, "current-subscription-id.txt")

    /** The persisted current subscription id, if a valid one. */
    private fun readCurrentId(): String? = runCatching {
        val file = currentIdFile()
        if (!file.exists()) {
            null
        } else {
            file.readText().trim()
                .takeIf { isValidSubscriptionId(it) }
        }
    }.getOrNull()

    /** Persist [id] as the current subscription; best effort. */
    private fun writeCurrentId(id: String) {
        runCatching {
            CoreBridge.workDir.mkdirs()
            writeTextAtomically(currentIdFile(), id)
        }
    }

    /** Forget the persisted current subscription id. */
    private fun clearCurrentId() {
        runCatching { currentIdFile().delete() }
    }

    /**
     * The subscription whose config is currently the active
     * profile (the one the home page connects with), if any.
     * The persisted current id decides when it names a
     * subscription still in the list. Without an id file (users
     * from before the id was persisted) this falls back to
     * comparing `current.yaml` contents, and a match writes the
     * id down so later calls take the id path.
     */
    fun active(): Subscription? {
        val list = load()
        readCurrentId()?.let { currentId ->
            list.firstOrNull { it.id == currentId }?.let { return it }
        }
        val activeFile = CoreBridge.profileFile()
        if (!activeFile.exists()) return null
        val activeText = runCatching { activeFile.readText() }.getOrNull()
            ?: return null
        val matched = list.firstOrNull { sub ->
            isValidSubscriptionId(sub.id) && runCatching {
                val file = profileFile(sub)
                file.exists() && file.readText() == activeText
            }.getOrDefault(false)
        }
        if (matched != null) writeCurrentId(matched.id)
        return matched
    }

    /**
     * Make a fetched subscription the one the home page connects
     * with. Fails instead of crashing when the fetched config file
     * is not there yet (for example right after a backup restore,
     * before the first update): the caller tells the user to update
     * the subscription first.
     */
    fun activate(sub: Subscription): Result<Unit> = runCatching {
        val file = profileFile(sub)
        check(file.exists()) { "请先更新该订阅" }
        file.copyTo(CoreBridge.profileFile(), overwrite = true)
        writeCurrentId(sub.id)
    }

    /**
     * Refresh every subscription whose config is older than [maxAgeMs]
     * (the interval from settings, 24 hours by default). Runs at
     * startup and when the subscriptions page opens, so configs stay
     * fresh without the user remembering to update them. If the stale
     * subscription is the active one, the active profile is refreshed
     * with it. Returns how many updated.
     */
    suspend fun autoUpdateStale(
        maxAgeMs: Long = SettingsStore.autoUpdateIntervalHours()
            .toLong() * 60 * 60 * 1000,
    ): Int {
        val now = System.currentTimeMillis()
        val list = load()
        var updated = 0
        val newList = list.map { sub ->
            val file = profileFile(sub)
            // A missing config file is stale by definition: a
            // restored or never-fetched subscription must be
            // pulled here instead of waiting for a manual update.
            val stale = !file.exists() || now - sub.updatedAt > maxAgeMs
            if (!stale) {
                sub
            } else {
                // Same active check as the UI mark (persisted id,
                // content comparison only as the legacy fallback);
                // isActive never throws, so one bad file cannot
                // abort the whole batch.
                val wasActive = isActive(sub)
                fetch(sub).getOrElse { return@map sub }.also { fresh ->
                    updated++
                    if (wasActive) activate(fresh)
                }
            }
        }
        if (updated > 0) save(newList)
        return updated
    }

    /**
     * True when [sub] is the current subscription (the one whose
     * config the home page connects with). The persisted current
     * id decides when it names a subscription still in the list,
     * so updating the current subscription no longer drops the
     * mark while `current.yaml` holds the older copy. Without an
     * id file this falls back to comparing contents (the legacy
     * mark), and a match writes the id down for next time — the
     * same rule as [active], so the two never disagree.
     */
    fun isActive(sub: Subscription): Boolean {
        if (!isValidSubscriptionId(sub.id)) return false
        readCurrentId()?.let { currentId ->
            if (load().any { it.id == currentId }) {
                return currentId == sub.id
            }
        }
        val matched = runCatching {
            val activeFile = CoreBridge.profileFile()
            val ownFile = profileFile(sub)
            activeFile.exists() && ownFile.exists() &&
                activeFile.readText() == ownFile.readText()
        }.getOrDefault(false)
        if (matched) writeCurrentId(sub.id)
        return matched
    }

    /**
     * Delete a subscription and its fetched config. When it is the
     * active one, `current.yaml` and the persisted current id are
     * cleared too: leaving them behind
     * would keep the core connecting with a deleted subscription's
     * config while the UI shows no current subscription. Callers
     * check [isActive] first so they can tell the user the current
     * connection is gone and a new subscription must be picked.
     */
    fun delete(sub: Subscription, list: List<Subscription>): List<Subscription> {
        val wasActive = isActive(sub)
        if (isValidSubscriptionId(sub.id)) {
            runCatching { profileFile(sub).delete() }
        }
        if (wasActive) {
            runCatching { CoreBridge.profileFile().delete() }
        }
        if (wasActive || readCurrentId() == sub.id) {
            clearCurrentId()
        }
        return list.filterNot { it.id == sub.id }
    }

    /**
     * Replace the whole subscription list (backup restore). Fetched
     * configs of subscriptions that do not survive the restore are
     * removed; restored subscriptions re-fetch on the next update.
     * Incoming ids are sanitised first: illegal ones get a fresh id
     * instead of becoming a path, so a crafted backup cannot make
     * this write or delete outside `profiles/`.
     */
    fun replaceAll(list: List<Subscription>) {
        val oldList = load()
        val sanitized = sanitizeIds(list, persist = false)
        val keep = sanitized.map { it.id }.toSet()
        oldList.forEach { old ->
            if (old.id !in keep && isValidSubscriptionId(old.id)) {
                runCatching { profileFile(old).delete() }
            }
        }
        save(sanitized)
        // A current id that did not survive the restore must not
        // keep marking a subscription that is no longer there.
        readCurrentId()?.let { currentId ->
            if (currentId !in keep) clearCurrentId()
        }
    }
}
