package com.tuxundl.android.service.util

import android.content.Context
import com.tuxundl.android.service.R
import com.tuxundl.android.common.log.Log
import java.io.File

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
 * The fix uses the MetaCubeX/meta-rules-dat cn rule sets
 * (GPL-3.0, same licence as this repo) and splices a direct
 * block into `config.yaml` after the user's custom rules and before
 * the subscription's own rules, so user rules still win and domestic
 * traffic no longer depends on the subscription. The matching
 * rule-provider definitions are added on the Go side
 * (patchCnDirectProviders in native/config/process.go), which since
 * 1.7.45 also extracts the .mrs files from the bundled
 * BundleMRS.7z (geo/geosite/cn.mrs, geo/geoip/cn.mrs -- verified
 * byte-identical to the copies that used to ship as assets) next
 * to the profile's other providers before the core parses
 * anything.
 *
 * Everything here is fail-soft: extraction or splicing trouble skips
 * the whole group and logs, it never blocks a profile load.
 */

private const val CN_DIRECT_BEGIN = "# TuxunDL-CN-DIRECT-BEGIN"
private const val CN_DIRECT_END = "# TuxunDL-CN-DIRECT-END"
private const val CUSTOM_RULES_BEGIN = "# TuxunDL-CUSTOM-RULES-BEGIN"
private const val CUSTOM_RULES_END = "# TuxunDL-CUSTOM-RULES-END"

private const val PROVIDER_DIR = "providers/tuxundl-cn"

/**
 * Well-known mainland services, spelled out so a gap in the bundled
 * domain set can never send one of these overseas (1.7.49: widened
 * from 50 to 119 suffixes -- each vendor's main domains plus its
 * CDN / image / video / payment domain families, checked against
 * the geosite-cn upstream and the vendors' public main domains).
 * The rule set below covers the long tail; this list is the belt
 * to its braces, and it is also what survives if the rule set ever
 * degrades to the empty inline providers. The Go side carries the
 * same list for its flow-style fallback injection
 * (cnDirectSuffixes in native/config/process.go) -- keep the two
 * in step, entry for entry.
 */
private val CN_DIRECT_SUFFIXES = listOf(
    // Douyin / ByteDance
    "douyin.com", "amemv.com", "snssdk.com", "byteimg.com",
    "bytedance.com", "toutiao.com", "ixigua.com", "pstatp.com",
    "iesdouyin.com", "douyinpic.com", "douyincdn.com", "douyinstatic.com",
    "zjcdn.com", "bdurl.net", "volcanocdn.com", "bytecdn.cn",
    "volcengine.com", "feishu.cn",
    // Pinduoduo
    "pinduoduo.com", "yangkeduo.com", "pddpic.com", "ykdimg.com",
    // Tencent
    "qq.com", "qpic.cn", "gtimg.com", "tenpay.com",
    "myqcloud.com", "tencent.com", "tencentcloud.com",
    // Alibaba
    "taobao.com", "tmall.com", "alipay.com", "alicdn.com",
    "aliyuncs.com", "alibaba.com", "aliyun.com", "1688.com",
    "cainiao.com", "youku.com", "ele.me", "fliggy.com",
    "goofish.com",
    // Meituan
    "meituan.com", "meituan.net", "dianping.com", "dpfile.com",
    "sankuai.com",
    // Kuaishou
    "kuaishou.com", "gifshow.com", "kwaicdn.com", "ksapisrv.com",
    // Bilibili
    "bilibili.com", "bilivideo.com", "bilivideo.cn", "hdslb.com",
    // JD
    "jd.com", "360buyimg.com", "jdcloud.com",
    // NetEase
    "163.com", "126.com", "126.net", "127.net",
    "netease.com",
    // Baidu
    "baidu.com", "bdstatic.com", "bcebos.com",
    // Xiaohongshu
    "xiaohongshu.com", "xhscdn.com",
    // Everyday mainland apps
    "weibo.com", "sina.com.cn", "zhihu.com", "iqiyi.com",
    "douban.com", "amap.com", "ctrip.com", "trip.com",
    "12306.cn", "didiglobal.com", "didistatic.com", "hellobike.com",
    "dewu.com", "poizon.com", "vip.com", "suning.com",
    "ly.com", "mafengwo.cn", "autohome.com.cn", "dongchedi.com",
    "lianjia.com", "ke.com", "58.com", "zhipin.com",
    "liepin.com", "zhaopin.com",
    // Media / carriers / banks
    "xuexi.cn", "cctv.com", "cntv.cn", "people.com.cn",
    "xinhuanet.com", "10086.cn", "10010.com", "189.cn",
    "chinamobile.com", "chinaunicom.com", "chinatelecom.com.cn", "icbc.com.cn",
    "ccb.com", "abchina.com", "boc.cn", "bankcomm.com",
    "unionpay.com", "95516.com",
    // Device makers / dev
    "mi.com", "xiaomi.com", "huawei.com", "vivo.com.cn",
    "oppo.com", "csdn.net", "gitee.com",
)

private val CN_DIRECT_RULES: List<String> =
    CN_DIRECT_SUFFIXES.map { "DOMAIN-SUFFIX,$it,DIRECT" } + listOf(
        "RULE-SET,tuxundl-cn-domain,DIRECT",
        // No no-resolve on the IP set (1.7.49): mihomo's own
        // example leaves GEOIP,CN / cn_ip without it on purpose,
        // so a domain connection that reaches this line triggers
        // one resolution and goes direct when it lands on a
        // mainland IP. With no-resolve, long-tail domestic CDN
        // domains absent from geosite-cn fell through to the
        // subscription MATCH and exited overseas.
        "RULE-SET,tuxundl-cn-ip,DIRECT",
    )

/**
 * Make sure the provider directory exists. The .mrs files
 * themselves are extracted from BundleMRS.7z and validated on the
 * Go side (ensureCnMrsFiles in native/config/process.go) before
 * any parse; when that fails the Go side defines empty inline
 * providers, so the spliced rules match nothing instead of
 * breaking the profile load. Returns false only when the
 * directory cannot be created, in which case the caller skips
 * rule injection too.
 */
fun extractCnDirectAssets(context: Context, profileDir: File): Boolean {
    return try {
        val dir = profileDir.resolve(PROVIDER_DIR)
        dir.mkdirs()
        dir.isDirectory
    } catch (e: Exception) {
        Log.w("Prepare CN direct provider dir failed: $e", e)
        false
    }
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
 * any IO trouble leaves the profile untouched and logs -- since
 * 1.7.49 the Go side then injects the same block into the parsed
 * rules (patchCnDirectProviders), so a flow-style profile no
 * longer loses domestic direct routing altogether. The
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
    // The pre-1.7.49 cn-ip line carried no-resolve; recognise it
    // as ours so a residual old block (END marker lost) is swept
    // whole instead of leaving that one rule behind.
    stripMarkerBlocks(
        lines, CN_DIRECT_BEGIN, CN_DIRECT_END,
        CN_DIRECT_RULES.toSet() + "RULE-SET,tuxundl-cn-ip,DIRECT,no-resolve",
    )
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
