package com.tuxundl.android.service.util

import android.content.Context
import com.tuxundl.android.common.log.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Outcome of splicing a user override (custom DNS / custom rules) into
 * `config.yaml` right before the core loads the profile (1.7.11 #13).
 *
 * The old code swallowed every failure with a Log.w and loaded the
 * profile as-is, so the settings page kept showing "enabled" while
 * nothing was actually in effect. Now the injection reports back:
 * [Failed] makes ConfigurationModule fail the load through its
 * existing first-load / reload machinery, and [Skipped]/[Failed] are
 * also written to a status sidecar file so the settings page can show
 * "未生效：<原因>" in red.
 */
sealed interface InjectResult {
    /** Applied — including the no-op "nothing to inject" case. */
    data object Applied : InjectResult

    /** Soft skip: the profile itself is fine, the override just could
     * not be spliced in (e.g. a flow-style section). Never fails the load. */
    data class Skipped(val reason: String) : InjectResult

    /** Hard failure: the settings file is broken, or the profile could
     * not be read or written. The caller must fail the load. */
    data class Failed(val reason: String) : InjectResult
}

/** One row of an inject-status sidecar file (see below). */
data class InjectStatus(
    /** "skipped" or "failed" — only those two states are ever stored. */
    val state: String,
    val reason: String,
    val updatedAt: Long,
)

fun Context.customDnsStatusFile(): File = filesDir.resolve("custom-dns-status.json")

fun Context.customRulesStatusFile(uuid: UUID): File =
    customRulesDir().resolve("$uuid.status.json")

/**
 * Status sidecar for the built-in CN direct rules (#43): the flow-
 * style `rules:` skip used to be log-only, so domestic traffic
 * silently fell back to the subscription's MATCH target with no
 * visible state anywhere. Same contract as the other sidecars: no
 * file means the block is in effect.
 */
fun Context.cnDirectStatusFile(): File = filesDir.resolve("cn-direct-status.json")

/**
 * Status sidecar for the DNS anti-leak bypass-field clearing (#30):
 * while anti-leak is on, the custom-DNS injection also comments out
 * the profile's nameserver-policy / default-nameserver /
 * direct-nameserver so they cannot route resolution around the
 * preset. A flow-style `dns:` section makes that impossible; the
 * skip lands here so the anti-leak switch row can say "not
 * effective" instead of claiming protection it does not provide.
 */
fun Context.dnsAntiLeakStatusFile(): File =
    filesDir.resolve("dns-anti-leak-status.json")

/**
 * Record an injection outcome in its status sidecar file. [Failed] and
 * [Skipped] are written; [Applied] (or the feature being off, which is
 * also [Applied]) deletes the file — no file means "in effect", there is
 * no positive "applied" marker to go stale.
 */
fun recordInjectStatus(file: File, result: InjectResult) {
    try {
        when (result) {
            is InjectResult.Applied -> {
                if (file.exists()) file.delete()
            }
            is InjectResult.Skipped -> writeInjectStatus(file, "skipped", result.reason)
            is InjectResult.Failed -> writeInjectStatus(file, "failed", result.reason)
        }
    } catch (e: Exception) {
        Log.w("Write inject status ${file.name} failed: $e", e)
    }
}

private fun writeInjectStatus(file: File, state: String, reason: String) {
    val item = JSONObject()
        .put("state", state)
        .put("reason", reason)
        .put("updatedAt", System.currentTimeMillis())
    file.parentFile?.mkdirs()
    file.writeText(item.toString())
}

/**
 * Read a status sidecar file. Returns null when there is no file, the
 * file is unreadable, or the stored state is not skipped/failed — i.e.
 * null always means "nothing to flag on the settings page".
 */
fun loadInjectStatus(file: File): InjectStatus? {
    if (!file.exists()) return null
    return try {
        val item = JSONObject(file.readText())
        val state = item.optString("state", "")
        if (state != "skipped" && state != "failed") return null
        InjectStatus(state, item.optString("reason", ""), item.optLong("updatedAt", 0))
    } catch (e: Exception) {
        Log.w("Read inject status ${file.name} failed: $e", e)
        null
    }
}
