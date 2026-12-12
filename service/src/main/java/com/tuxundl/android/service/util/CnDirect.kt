package com.tuxundl.android.service.util

import android.content.Context
import com.tuxundl.android.service.R
import com.tuxundl.android.common.log.Log
import java.io.File
import java.security.MessageDigest

/**
 * Built-in mainland-China direct routing for rule mode (1.7.25).
 *
 * Before this, whether domestic traffic went direct depended entirely
 * on the subscription: the app injected no CN rules and shipped no geo
 * data, so a subscription without cn rules — or whose cn rule-set /
 * geodata download failed, which direct GitHub access from the
 * mainland often does — sent domestic apps (Douyin and friends) to
 * the subscription's MATCH fallback, i.e. overseas. They then fail to
 * load, which is exactly what the user reported.
 *
 * The fix ships the MetaCubeX/meta-rules-dat cn rule sets
 * (GPL-3.0, same licence as this repo) as assets and splices a direct
 * block into `config.yaml` after the user's custom rules and before
 * the subscription's own rules, so user rules still win and domestic
 * traffic no longer depends on the subscription. The matching
 * rule-provider definitions are added on the Go side
 * (patchCnDirectProviders in native/config/process.go); the .mrs
 * files are extracted next to the profile's other providers by
 * [extractCnDirectAssets] before the core parses anything.
 *
 * Everything here is fail-soft: extraction or splicing trouble skips
 * the whole group and logs, it never blocks a profile load.
 */

private const val CN_DIRECT_BEGIN = "# TuxunDL-CN-DIRECT-BEGIN"
private const val CN_DIRECT_END = "# TuxunDL-CN-DIRECT-END"
private const val CUSTOM_RULES_BEGIN = "# TuxunDL-CUSTOM-RULES-BEGIN"
private const val CUSTOM_RULES_END = "# TuxunDL-CUSTOM-RULES-END"

private const val ASSET_DIR = "cn-direct"
private const val PROVIDER_DIR = "providers/tuxundl-cn"
private val ASSET_FILES = listOf("geosite-cn.mrs", "geoip-cn.mrs")

/**
 * Well-known mainland services, spelled out so a gap in the bundled
 * domain set can never send one of these overseas. The rule set below
 * covers the long tail; this list is the belt to its braces.
 */
private val CN_DIRECT_SUFFIXES = listOf(
    // Douyin / ByteDance
    "douyin.com", "amemv.com", "snssdk.com", "byteimg.com",
    "bytedance.com", "toutiao.com", "ixigua.com", "pstatp.com",
    // Tencent
    "qq.com", "qpic.cn", "gtimg.com", "tenpay.com", "myqcloud.com",
    // Alibaba
    "taobao.com", "tmall.com", "alipay.com", "alicdn.com", "aliyuncs.com",
    // Baidu / NetEase / Bilibili
    "baidu.com", "bdstatic.com", "163.com", "126.net", "netease.com",
    "bilibili.com", "bilivideo.com", "bilivideo.cn",
    // Everyday mainland apps
    "jd.com", "xiaohongshu.com", "xhscdn.com", "weibo.com",
    "sina.com.cn", "zhihu.com", "meituan.com", "dianping.com",
    "pinduoduo.com", "kuaishou.com", "gifshow.com", "iqiyi.com",
    "youku.com", "douban.com", "amap.com", "ctrip.com", "12306.cn",
    // Device makers / dev
    "mi.com", "xiaomi.com", "huawei.com", "vivo.com.cn", "oppo.com",
    "csdn.net", "gitee.com",
)

private val CN_DIRECT_RULES: List<String> =
    CN_DIRECT_SUFFIXES.map { "DOMAIN-SUFFIX,$it,DIRECT" } + listOf(
        "RULE-SET,tuxundl-cn-domain,DIRECT",
        "RULE-SET,tuxundl-cn-ip,DIRECT,no-resolve",
    )

/**
 * Copy the bundled .mrs files into [profileDir]/providers/tuxundl-cn/
 * where the Go-side provider definitions point. Returns true when
 * both files are in place; false (logged) means the caller must skip
 * rule injection too, because the rules reference these providers.
 */
fun extractCnDirectAssets(context: Context, profileDir: File): Boolean {
    return try {
        val dir = profileDir.resolve(PROVIDER_DIR)
        dir.mkdirs()
        if (!dir.isDirectory) return false

        for (name in ASSET_FILES) {
            val target = dir.resolve(name)
            val bytes = context.assets.open("$ASSET_DIR/$name").use { it.readBytes() }

            // #19: size alone cannot tell a same-length corrupt
            // file from a good one; only an intact copy (size +
            // zstd magic + SHA-256 of the bundled bytes) is kept.
            if (isIntactMrs(target, bytes)) continue

            // Atomic write: a process death mid-write must leave
            // either the old file or the new one, never a torn
            // half that the size check would then bless.
            val tmp = dir.resolve("$name.tmp")
            tmp.writeBytes(bytes)
            if (!isIntactMrs(tmp, bytes)) {
                tmp.delete()
                Log.w("Extract CN direct rule set $name: written copy is not intact")
                return false
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    Log.w("Extract CN direct rule set $name: rename failed")
                    return false
                }
            }
            if (!isIntactMrs(target, bytes)) {
                Log.w("Extract CN direct rule set $name: target is not intact")
                return false
            }
        }

        true
    } catch (e: Exception) {
        Log.w("Extract CN direct rule sets failed: $e", e)
        false
    }
}

/** zstd frame magic every bundled .mrs starts with. */
private val MRS_MAGIC = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())

/**
 * True only when [file] is byte-for-byte the bundled asset:
 * same size, zstd magic up front, and matching SHA-256 (#19).
 * Anything else is treated as corrupt and rewritten.
 */
private fun isIntactMrs(file: File, expected: ByteArray): Boolean {
    if (!file.isFile || file.length() != expected.size.toLong())
        return false

    val actual = try {
        file.readBytes()
    } catch (e: Exception) {
        return false
    }

    if (actual.size < MRS_MAGIC.size ||
        !MRS_MAGIC.indices.all { actual[it] == MRS_MAGIC[it] }
    ) return false

    val digest = MessageDigest.getInstance("SHA-256")
    return MessageDigest.isEqual(
        digest.digest(actual),
        digest.digest(expected),
    )
}

/**
 * Splice the CN direct block into `config.yaml` inside [profileDir],
 * right after the custom-rules block when there is one, otherwise at
 * the top of `rules:`. Any previously injected block is removed
 * first, so repeated loads never stack duplicates. [assetsReady] is
 * the result of [extractCnDirectAssets]: when the .mrs files are not
 * in place the block is stripped and nothing is injected, so the
 * config never references a provider the core cannot load.
 *
 * Fail-soft like the custom-rules soft skip: flow-style `rules:` or
 * any IO trouble leaves the profile untouched and logs. The
 * outcome is also written to the status sidecar (#43) so the
 * settings page can show the skip instead of domestic traffic
 * silently falling back to the subscription's MATCH target.
 */
fun injectCnDirectRules(context: Context, profileDir: File, assetsReady: Boolean) {
    var result: InjectResult = InjectResult.Applied
    try {
        val configFile = profileDir.resolve("config.yaml")

        if (!configFile.exists()) return

        val original = configFile.readText()
        val lines = original.split("\n")
            .map { it.trimEnd('\r') }
            .toMutableList()

        if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        stripCnDirectBlock(lines)

        if (!assetsReady) {
            result = InjectResult.Skipped(
                context.getString(R.string.cn_direct_assets_missing),
            )
        }

        if (assetsReady) {
            // Match the profile's own rules indentation (#1): a
            // hardcoded two spaces corrupts 0-indent profiles into
            // invalid YAML and swallows rules in 4-indent ones.
            val pad = " ".repeat(detectRulesIndent(lines))
            val block = mutableListOf(CN_DIRECT_BEGIN)
            CN_DIRECT_RULES.mapTo(block) { "$pad- $it" }
            block += CN_DIRECT_END

            if (!insertCnDirectBlock(lines, block)) {
                Log.w("CN direct rules skipped: profile uses a flow-style rules list")
                result = InjectResult.Skipped(
                    context.getString(R.string.cn_direct_streaming_skip),
                )
            }
        }

        val updated = lines.joinToString("\n") + "\n"

        if (updated != original) {
            configFile.writeText(updated)
        }
    } catch (e: Exception) {
        Log.w("Inject CN direct rules failed: $e", e)
        result = InjectResult.Skipped(
            context.getString(R.string.cn_direct_inject_failed),
        )
    } finally {
        recordInjectStatus(context.cnDirectStatusFile(), result)
    }
}

private fun stripCnDirectBlock(lines: MutableList<String>) {
    stripMarkerBlocks(lines, CN_DIRECT_BEGIN, CN_DIRECT_END, CN_DIRECT_RULES.toSet())
}

/**
 * Remove every previously injected marker block (markers
 * inclusive), shared by the CN-direct and custom-rules injection
 * (#114). Entries may sit at any indentation (#1: blocks written
 * by older builds always used two spaces, current ones follow the
 * profile), so the scan accepts rule lines at any indent —
 * removing an old two-space block from a 0/4-indent profile is
 * what lets a config an older build already broke heal itself on
 * the next load.
 *
 * A well-formed block (only rule/comment/blank lines between the
 * markers) is removed whole, exactly as before. The loop then
 * keeps going: stacked duplicates from earlier broken loads are
 * all removed, not just the first (#114 — the old strip stopped
 * after one block, so every load added another).
 *
 * A residual block whose END marker is missing or unreachable
 * (hand-edited file, write torn in half) is cleaned by rule-line
 * features: the BEGIN marker plus the following lines that are
 * recognisably ours — an exact [knownRuleTexts] entry, or a
 * truncated prefix of one — skipping over blank/comment lines
 * between them. The first foreign rule line stops the sweep, so
 * the profile's own rules are never eaten; a leftover END marker
 * with no BEGIN is dropped as an orphan. A single well-formed
 * block strips exactly as it did before this change.
 */
internal fun stripMarkerBlocks(
    lines: MutableList<String>,
    beginMarker: String,
    endMarker: String,
    knownRuleTexts: Set<String>,
) {
    while (true) {
        val begin = lines.indexOfFirst { it.trim() == beginMarker }

        if (begin < 0) break

        var end = -1
        for (i in begin + 1 until lines.size) {
            val line = lines[i]
            if (line.trim() == endMarker) {
                end = i
                break
            }
            if (line.isNotBlank() && !line.trimStart().startsWith("#") &&
                !RULE_ENTRY.matches(line)
            ) break
        }

        if (end >= 0) {
            lines.subList(begin, end + 1).clear()
            continue
        }

        // Residual block: sweep our own rule lines after BEGIN.
        var last = begin
        var i = begin + 1
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.trimStart().startsWith("#")) {
                i++
                continue
            }
            val entry = RULE_ENTRY.matchEntire(line) ?: break
            val text = entry.groupValues[2].trim()
            val ours = text in knownRuleTexts ||
                (text.length >= 8 &&
                    knownRuleTexts.any { it.startsWith(text) })
            if (!ours) break
            last = i
            i++
        }
        lines.subList(begin, last + 1).clear()
    }

    // Orphan END markers (their BEGIN was already stripped as a
    // residual, or hand-deleted) carry no meaning on their own.
    lines.removeAll { it.trim() == endMarker }
}

internal val RULE_ENTRY = Regex("""^(\s*)-\s+(.*)$""")

/**
 * Indentation of the first entry of the profile's own top-level
 * `rules:` list (#1), skipping blanks, comments and whole injected
 * blocks (custom rules and CN direct, including broken two-space
 * blocks older builds left in 0/4-indent profiles — learning the
 * indent from those would re-inject the same corruption instead of
 * healing it). Defaults to two spaces when there is no entry to
 * learn from (no rules section, empty list, or flow style — the
 * caller handles flow style separately).
 */
internal fun detectRulesIndent(lines: List<String>): Int {
    val index = lines.indexOfFirst { CN_RULES_KEY.matches(it) }

    if (index < 0) return 2

    var inInjectedBlock = false

    for (i in index + 1 until lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        if (trimmed == CN_DIRECT_BEGIN || trimmed == CUSTOM_RULES_BEGIN) {
            inInjectedBlock = true
            continue
        }
        if (trimmed == CN_DIRECT_END || trimmed == CUSTOM_RULES_END) {
            inInjectedBlock = false
            continue
        }
        if (inInjectedBlock) continue
        if (line.isBlank() || line.trimStart().startsWith("#")) continue

        val entry = RULE_ENTRY.matchEntire(line)
        if (entry != null) return entry.groupValues[1].length

        // A non-entry line ends the list (next top-level key or a
        // malformed section); nothing to learn from it.
        return 2
    }

    return 2
}

private val CN_RULES_KEY = Regex("""^rules\s*:.*$""")
private val CN_RULES_EMPTY_FLOW = Regex("""^rules\s*:\s*\[\s*]\s*$""")
private val CN_RULES_FLOW = Regex("""^rules\s*:\s*\[.*$""")

/**
 * Insert [block] after the custom-rules block when present (user
 * rules keep priority), else at the top of the top-level `rules:`
 * section. Returns false for a non-empty flow-style list.
 */
private fun insertCnDirectBlock(lines: MutableList<String>, block: List<String>): Boolean {
    val customEnd = lines.indexOfFirst { it.trim() == CUSTOM_RULES_END }

    if (customEnd >= 0) {
        lines.addAll(customEnd + 1, block)
        return true
    }

    val index = lines.indexOfFirst { CN_RULES_KEY.matches(it) }

    return when {
        index < 0 -> {
            lines += "rules:"
            lines += block
            true
        }
        CN_RULES_EMPTY_FLOW.matches(lines[index]) -> {
            lines[index] = "rules:"
            lines.addAll(index + 1, block)
            true
        }
        CN_RULES_FLOW.matches(lines[index]) -> false
        else -> {
            lines.addAll(index + 1, block)
            true
        }
    }
}
