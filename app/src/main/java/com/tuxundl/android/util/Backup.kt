package com.tuxundl.android.util

import android.content.Context
import android.content.pm.PackageManager
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.design.model.AppInfoSort
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.model.ThemePalette
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.design.store.UiStore.Companion.mainActivityAlias
import com.tuxundl.android.service.ProfileProcessor
import com.tuxundl.android.service.model.AccessControlMode
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.remote.IProfileManager
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.customDnsFile
import com.tuxundl.android.service.util.customRulesDir
import com.tuxundl.android.service.util.sendPrivacyNotificationChanged
import com.tuxundl.android.service.util.sendProfileChanged
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Backup & restore for TuxunDL 1.0.0.
 *
 * One .json file, written through the system file picker so the user
 * chooses where it goes. Contents:
 *
 * - profiles: name / type / source (subscription URL) / interval / active
 *   flag, plus (1.7.30) the traffic-chart snapshots as a
 *   traffic_history array of {d, u, dn, t} points. The Age secret
 *   key is NEVER exported (it is a password), and
 *   the file carries a warning that it contains the user's subscription
 *   links. Only Url profiles can be rebuilt on restore; File and
 *   External profiles are exported for reference and counted as skipped.
 * - custom_rules: raw contents of filesDir/custom-rules/<uuid>.json,
 *   keyed by the profile uuid, written back verbatim.
 * - custom_dns: raw contents of filesDir/custom-dns.json (or null).
 * - favorites: the "group|node" keys from UiStore.
 * - prefs: theme / appearance / card toggles and order / proxy sort and
 *   a few other UiStore preferences. The disclaimer flag, the running
 *   timer, the dismissed-update version and the widget cache are NOT
 *   exported (they are per-device runtime state, not settings).
 * - service (1.6.1): the service-level settings from ServiceStore —
 *   per-app proxy mode + package list, bypass-private-network, DNS
 *   hijacking, system proxy, allow bypass, IPv6, TUN stack and the
 *   dynamic-notification switch. Before 1.6.1 these were excluded,
 *   so changing phones meant re-setting them all by hand. Backups
 *   written by older versions simply have no "service" section and
 *   restore exactly as before.
 * - privacy (1.7.28, #72): the More Privacy switches (anti-
 *   screenshot, hide notification details, fetch via proxy, DNS
 *   anti-leak, kill switch, backup encryption, clipboard clear,
 *   log retention, no traffic history, hide app icon). The
 *   recovery code and the app lock are deliberately NOT exported.
 *   Older backups have no "privacy" section and restore as before.
 *
 * Every plain document also carries a top-level "warning" field
 * (#64) saying the file contains subscription links in plain text;
 * automatic backups use this same builder, so they carry it too.
 * Profiles carry their uuid (1.7.28, #63) so custom rules can be
 * re-keyed to the rebuilt profile on restore.
 */
const val BACKUP_FORMAT_VERSION = 1

data class BackupRestoreResult(
    val restoredProfiles: Int,
    val skippedProfiles: Int,
    val failedProfiles: Int,
    val rulesRestored: Int,
    val dnsRestored: Boolean,
    val prefsRestored: Boolean,
    /** True when a "service" section was present and applied (1.6.1). */
    val serviceRestored: Boolean = false,
    /**
     * Restored profiles fetched direct because their host is a
     * private IP while fetch-via-proxy is on (1.7.22); noted in
     * the restore result.
     */
    val privateDirectProfiles: Int = 0,
    /** True when a "privacy" section was present and applied (#72). */
    val privacyRestored: Boolean = false,
    /**
     * Skip summaries from restored profiles that imported with
     * bad nodes pruned (1.7.50), one per affected profile.
     */
    val pruneMessages: List<String> = emptyList(),
)

/**
 * #64: written into every plain backup document (manual plain
 * export and automatic backups alike). Bilingual on purpose: the
 * file may end up read by someone other than its owner.
 */
const val BACKUP_WARNING =
    "警告：此文件包含你的订阅链接（明文），请勿转发或存到不可信的地方。" +
        " / Warning: this file contains your subscription links in " +
        "plain text. Do not share it or store it anywhere untrusted."

/** One profile as shown in the import preview (#70). */
data class BackupPreviewProfile(
    val name: String,
    /** Subscription host, "" when the source has none (File etc.). */
    val host: String,
    val type: String,
    val active: Boolean,
)

/**
 * What an import would do, parsed without touching anything (#70):
 * the profiles it carries and which sections would overwrite
 * current settings. The preview dialog shows this and only a
 * confirm runs the restore, so cancelling has zero side effects.
 */
data class BackupPreview(
    val profiles: List<BackupPreviewProfile>,
    val rulesCount: Int,
    val hasDns: Boolean,
    val hasService: Boolean,
    val favoritesCount: Int,
    val hasPrefs: Boolean,
    val hasPrivacy: Boolean,
) {
    val hasActiveProfile: Boolean
        get() = profiles.any { it.active }
}

/**
 * Parse [root] into a [BackupPreview], or null when it is not a
 * TuxunDL backup of a known format version. Pure read: no profile
 * is created, no file written, nothing fetched.
 */
fun previewBackupJson(root: JSONObject): BackupPreview? {
    if (root.optInt("tuxundl_backup_version", -1) !=
        BACKUP_FORMAT_VERSION
    ) {
        return null
    }

    val profiles = mutableListOf<BackupPreviewProfile>()
    val profilesJson = root.optJSONArray("profiles")
    if (profilesJson != null) {
        for (i in 0 until profilesJson.length()) {
            val item = profilesJson.optJSONObject(i) ?: continue
            val source = item.optString("source", "").trim()
            profiles += BackupPreviewProfile(
                name = item.optString("name", "").ifEmpty { "Profile" },
                host = runCatching { URI(source).host }
                    .getOrNull().orEmpty(),
                type = item.optString("type", ""),
                active = item.optBoolean("active", false),
            )
        }
    }

    var rulesCount = 0
    val rulesJson = root.optJSONObject("custom_rules")
    if (rulesJson != null) {
        for (key in rulesJson.keys()) {
            // Old exports could sweep in "<uuid>.status" sidecars;
            // they are not rules and are not restored (#63).
            if (key.endsWith(".status")) continue
            if (rulesJson.optString(key, "").isNotEmpty()) rulesCount++
        }
    }

    return BackupPreview(
        profiles = profiles,
        rulesCount = rulesCount,
        hasDns = !root.isNull("custom_dns") &&
            root.optString("custom_dns", "").isNotEmpty(),
        hasService = root.optJSONObject("service") != null,
        favoritesCount = root.optJSONArray("favorites")?.length() ?: 0,
        hasPrefs = root.optJSONObject("prefs") != null,
        hasPrivacy = root.optJSONObject("privacy") != null,
    )
}

fun buildBackupJson(
    context: Context,
    uiStore: UiStore,
    profiles: List<Profile>,
    versionName: String,
): JSONObject {
    val profilesJson = JSONArray()

    for (profile in profiles) {
        // Traffic-chart snapshots (1.7.30), same {d, u, dn, t}
        // shape as the on-device files; restore merges them onto
        // the matched/rebuilt profile's uuid. Older apps ignore
        // the extra field.
        val trafficJson = JSONArray()
        for (point in SubscriptionTrafficStore.load(
            context,
            profile.uuid,
        )) {
            trafficJson.put(
                JSONObject()
                    .put("d", point.epochDay)
                    .put("u", point.upload)
                    .put("dn", point.download)
                    .put("t", point.total),
            )
        }
        profilesJson.put(
            JSONObject()
                .put("name", profile.name)
                // #63: the uuid keys this profile's custom-rules
                // file; restore maps it to the rebuilt profile's
                // new uuid instead of writing rules under the old
                // one, where injection would never find them.
                .put("uuid", profile.uuid.toString())
                .put("type", profile.type.name)
                .put("source", profile.source)
                .put("interval", profile.interval)
                .put("active", profile.active)
                .put("traffic_history", trafficJson),
        )
    }

    val rulesJson = JSONObject()
    val rulesDir = context.customRulesDir()

    if (rulesDir.exists()) {
        for (file in rulesDir.listFiles().orEmpty()) {
            // #63: only <uuid>.json rule files. The *.status.json
            // sidecars used to be swept in as fake rules and
            // written back on restore.
            if (!file.isFile || !file.name.endsWith(".json")) continue
            if (file.name.endsWith(".status.json")) continue
            val key = file.nameWithoutExtension
            if (runCatching { UUID.fromString(key) }.isFailure) continue

            runCatching { rulesJson.put(key, file.readText()) }
        }
    }

    val dnsFile = context.customDnsFile()
    val dnsJson: String? = if (dnsFile.exists()) {
        runCatching { dnsFile.readText() }.getOrNull()
    } else {
        null
    }

    val prefsJson = JSONObject()
        .put("theme_palette", uiStore.themePalette.name)
        .put("custom_theme_color", uiStore.customThemeColor)
        .put("dark_mode", uiStore.darkMode.name)
        .put("show_traffic_card", uiStore.showTrafficCard)
        .put("show_proxy_card", uiStore.showProxyCard)
        .put("show_profile_card", uiStore.showProfileCard)
        .put("show_providers_card", uiStore.showProvidersCard)
        .put("show_traffic_monitor_card", uiStore.showTrafficMonitorCard)
        .put("home_card_order", uiStore.homeCardOrder)
        .put("proxy_sort", uiStore.proxySort.name)
        .put("proxy_line", uiStore.proxyLine)
        .put("proxy_exclude_not_selectable", uiStore.proxyExcludeNotSelectable)
        .put("access_control_sort", uiStore.accessControlSort.name)
        .put("access_control_reverse", uiStore.accessControlReverse)
        .put("access_control_system_app", uiStore.accessControlSystemApp)
        .put("hide_from_recents", uiStore.hideFromRecents)

    val favoritesJson = JSONArray()
    for (key in uiStore.favoriteProxies) {
        favoritesJson.put(key)
    }

    // Service-level settings (1.6.1). The active-profile pointer is
    // deliberately not part of this: the profiles section already
    // carries which profile was active, matched by source on restore.
    val serviceStore = ServiceStore(context)
    val packagesJson = JSONArray()
    for (pkg in serviceStore.accessControlPackages.sorted()) {
        packagesJson.put(pkg)
    }
    val serviceJson = JSONObject()
        .put("bypass_private_network", serviceStore.bypassPrivateNetwork)
        .put("access_control_mode", serviceStore.accessControlMode.name)
        .put("access_control_packages", packagesJson)
        .put("dns_hijacking", serviceStore.dnsHijacking)
        .put("system_proxy", serviceStore.systemProxy)
        .put("allow_bypass", serviceStore.allowBypass)
        .put("allow_ipv6", serviceStore.allowIpv6)
        .put("tun_stack_mode", serviceStore.tunStackMode)
        .put("dynamic_notification", serviceStore.dynamicNotification)

    // Privacy switches (1.7.28, #72). Recovery code and app lock
    // are never exported: one is a secret, the other is a lock.
    val privacyJson = JSONObject()
        .put("anti_screenshot", uiStore.privacyAntiScreenshot)
        .put("hide_notification", serviceStore.privacyHideNotification)
        .put("fetch_via_proxy", serviceStore.privacyFetchViaProxy)
        .put("dns_anti_leak", uiStore.privacyDnsAntiLeak)
        .put("kill_switch", serviceStore.privacyKillSwitch)
        .put("backup_encrypt", uiStore.privacyBackupEncrypt)
        .put("clipboard_clear", uiStore.privacyClipboardClear)
        .put("log_retention_days", uiStore.privacyLogRetentionDays)
        .put("no_traffic_history", serviceStore.privacyNoTrafficHistory)
        .put("hide_app_icon", uiStore.hideAppIcon)

    return JSONObject()
        .put("tuxundl_backup_version", BACKUP_FORMAT_VERSION)
        .put("app", "TuxunDL")
        // #64: the file itself says what it contains.
        .put("warning", BACKUP_WARNING)
        .put("version", versionName)
        .put("exported_at", System.currentTimeMillis())
        .put("profiles", profilesJson)
        .put("custom_rules", rulesJson)
        .put("custom_dns", dnsJson)
        .put("favorites", favoritesJson)
        .put("prefs", prefsJson)
        .put("service", serviceJson)
        .put("privacy", privacyJson)
}

/**
 * Restore a backup parsed from [root]. Profiles are rebuilt through the
 * profile manager (create + commit, which fetches the subscription);
 * a Url profile whose source already exists is skipped, not duplicated.
 * Rules and DNS files are written back verbatim and the active profile
 * is nudged with ACTION_PROFILE_CHANGED so the background process
 * reloads with the restored files in place.
 */
suspend fun restoreBackupJson(
    context: Context,
    uiStore: UiStore,
    root: JSONObject,
    profileManager: IProfileManager,
    /**
     * The user picked "direct this once" for the whole restore
     * (1.7.22 fetch-via-proxy, offline): every rebuilt profile
     * gets a one-shot grant, so the restore asks once, not per
     * profile. False keeps the normal route decision per profile
     * (via proxy when connected; the processor refuses a silent
     * direct fetch when offline).
     */
    directOnce: Boolean = false,
    /**
     * #70: whether to switch the current profile to the one marked
     * active in the backup. The preview dialog offers this as its
     * own checkbox (default on, the old behaviour); unchecking
     * restores everything else without moving the current profile.
     */
    switchActive: Boolean = true,
): BackupRestoreResult {
    if (root.optInt("tuxundl_backup_version", -1) != BACKUP_FORMAT_VERSION) {
        throw IllegalArgumentException("Not a TuxunDL backup")
    }

    var restoredProfiles = 0
    var skippedProfiles = 0
    var failedProfiles = 0
    var rulesRestored = 0
    var dnsRestored = false
    var prefsRestored = false
    var serviceRestored = false
    var privateDirectProfiles = 0
    val pruneMessages = mutableListOf<String>()
    var privacyRestored = false
    val fetchViaProxy = ServiceStore(context).privacyFetchViaProxy

    val existing = runCatching { profileManager.queryAll() }.getOrNull().orEmpty()
    val existingSources = existing
        .filter { it.type == Profile.Type.Url }
        .map { it.source.trim() }
        .toSet()
    val existingBySource = existing
        .filter { it.type == Profile.Type.Url }
        .associateBy { it.source.trim() }
    val existingUuids = existing.map { it.uuid.toString() }.toSet()

    // #63: backup uuid -> this device's uuid for the same profile,
    // filled as profiles are matched (by source) or rebuilt (the
    // create() return value). Custom rules are re-keyed through
    // this map; without it they landed under the old device's uuid
    // and injection never read them, while the result still
    // reported them restored.
    val uuidMap = mutableMapOf<String, String>()

    // This device's uuids for every profile matched or rebuilt,
    // for the pre-uuid backup fallback in the rules restore (#63).
    val matchedOrCreatedUuids = mutableListOf<String>()

    // Which profile was active in the backup, matched by (type, source)
    // once the new uuids are known.
    var activeSource: String? = null
    var activeType: String? = null

    // Traffic-chart snapshots (1.7.30) waiting for the uuid their
    // profile ends up with on this device (matched by source,
    // rebuilt, or still present under the backup uuid); merged
    // after the profiles loop. Backups from before 1.7.30 have no
    // traffic_history and simply queue nothing; malformed points
    // are skipped, never fatal to the restore.
    val trafficHistoryToMerge = mutableListOf<
        Pair<UUID, List<SubscriptionTrafficStore.Point>>>()

    fun queueTrafficHistory(item: JSONObject, targetUuid: UUID) {
        val historyJson = item.optJSONArray("traffic_history")
            ?: return
        val points = mutableListOf<SubscriptionTrafficStore.Point>()
        for (i in 0 until historyJson.length()) {
            val entry = historyJson.optJSONObject(i) ?: continue
            val point = runCatching {
                SubscriptionTrafficStore.Point(
                    epochDay = entry.getLong("d"),
                    upload = entry.getLong("u"),
                    download = entry.getLong("dn"),
                    total = entry.getLong("t"),
                )
            }.getOrNull() ?: continue
            if (point.epochDay > 0) points += point
        }
        if (points.isNotEmpty()) {
            trafficHistoryToMerge += targetUuid to points
        }
    }

    val profilesJson = root.optJSONArray("profiles")
    if (profilesJson != null) {
        for (i in 0 until profilesJson.length()) {
            val item = profilesJson.optJSONObject(i) ?: continue
            val type = item.optString("type", "")
            val source = item.optString("source", "").trim()
            val name = item.optString("name", "").ifEmpty { "Profile" }
            val backupUuid = item.optString("uuid", "")

            if (item.optBoolean("active", false)) {
                activeSource = source
                activeType = type
            }

            // Only Url profiles can be rebuilt from a backup; File and
            // External profiles point at device-local content. On the
            // same device the profile may still exist under its old
            // uuid, in which case its rules map onto itself (#63).
            if (type != Profile.Type.Url.name || source.isEmpty()) {
                if (backupUuid in existingUuids) {
                    uuidMap[backupUuid] = backupUuid
                    matchedOrCreatedUuids += backupUuid
                    runCatching { UUID.fromString(backupUuid) }
                        .getOrNull()
                        ?.let { queueTrafficHistory(item, it) }
                }
                skippedProfiles++
                continue
            }
            if (source in existingSources) {
                existingBySource[source]?.let { existingProfile ->
                    matchedOrCreatedUuids +=
                        existingProfile.uuid.toString()
                    if (backupUuid.isNotEmpty()) {
                        uuidMap[backupUuid] =
                            existingProfile.uuid.toString()
                    }
                    queueTrafficHistory(item, existingProfile.uuid)
                }
                skippedProfiles++
                continue
            }

            var createdUuid: UUID? = null
            val ok = runCatching {
                val uuid = profileManager.create(
                    Profile.Type.Url,
                    name,
                    source,
                    null,
                )
                createdUuid = uuid
                // #123: the exported update interval must come
                // back too — create() leaves it at the default 0
                // (no automatic update), so patch it in before
                // commit fetches. Age key stays null: it is never
                // exported, exactly as create() got it.
                val interval = item.optLong("interval", 0L)
                if (interval > 0L) {
                    profileManager.patch(
                        uuid,
                        name,
                        source,
                        interval,
                        null,
                    )
                }
                if (directOnce) {
                    context.grantFetchDirectOnce(listOf(uuid))
                }
                profileManager.commit(uuid, null)?.let { message ->
                    if (message.isNotBlank()) {
                        pruneMessages += message
                    }
                }
            }.isSuccess
            // Even a failed commit leaves the pending profile (and
            // its uuid) in place, so its rules still belong to it.
            createdUuid?.let { created ->
                matchedOrCreatedUuids += created.toString()
                if (backupUuid.isNotEmpty()) {
                    uuidMap[backupUuid] = created.toString()
                }
                queueTrafficHistory(item, created)
            }

            if (ok) {
                restoredProfiles++
                if (fetchViaProxy &&
                    ProfileProcessor.isPrivateIpHost(source)
                ) {
                    privateDirectProfiles++
                }
            } else {
                failedProfiles++
            }
        }
    }

    // Traffic-chart snapshots onto the matched/rebuilt uuids
    // (1.7.30), merged by day with whatever is already on this
    // device. mergePoints itself refuses while no-traffic-history
    // is on, and never throws.
    for ((uuid, points) in trafficHistoryToMerge) {
        SubscriptionTrafficStore.mergePoints(context, uuid, points)
    }

    // Rules: raw file contents back into filesDir/custom-rules/,
    // re-keyed to this device's profile uuids (#63). A rule whose
    // profile could not be matched or rebuilt is skipped and not
    // counted, instead of being written where nothing reads it.
    val rulesJson = root.optJSONObject("custom_rules")
    if (rulesJson != null) {
        val rulesDir = context.customRulesDir()
        rulesDir.mkdirs()

        val ruleKeys = rulesJson.keys().asSequence()
            .filter { !it.endsWith(".status") }
            .toList()
        for (key in ruleKeys) {
            if (!key.matches(Regex("^[A-Za-z0-9_-]+$"))) continue
            val text = rulesJson.optString(key, "")
            if (text.isEmpty()) continue

            val targetUuid = uuidMap[key]
                // Same-device restore: the profile still exists
                // under the backup's uuid.
                ?: key.takeIf { it in existingUuids }
                // Backups from before profiles carried a uuid
                // (#63): with exactly one profile restored/matched
                // and exactly one rules file, they belong together.
                ?: if (ruleKeys.size == 1 &&
                    matchedOrCreatedUuids.distinct().size == 1
                ) {
                    matchedOrCreatedUuids.distinct().single()
                } else {
                    null
                }
                ?: continue
            if (runCatching { UUID.fromString(targetUuid) }.isFailure) {
                continue
            }

            runCatching {
                rulesDir.resolve("$targetUuid.json").writeText(text)
                rulesRestored++
            }
        }
    }

    // DNS: raw file contents back into filesDir/custom-dns.json.
    if (!root.isNull("custom_dns")) {
        val text = root.optString("custom_dns", "")
        if (text.isNotEmpty()) {
            runCatching {
                val dnsFile = context.customDnsFile()
                dnsFile.parentFile?.mkdirs()
                dnsFile.writeText(text)
                dnsRestored = true
            }
        }
    }

    // Preferences (the disclaimer flag and runtime state are excluded).
    val prefs = root.optJSONObject("prefs")
    if (prefs != null) {
        runCatching {
            prefs.optString("theme_palette", "").takeIf { it.isNotEmpty() }?.let {
                uiStore.themePalette = enumValueOrNull<ThemePalette>(it) ?: uiStore.themePalette
            }
            if (prefs.has("custom_theme_color")) {
                uiStore.customThemeColor = prefs.optInt("custom_theme_color", 0)
            }
            prefs.optString("dark_mode", "").takeIf { it.isNotEmpty() }?.let {
                uiStore.darkMode = enumValueOrNull<DarkMode>(it) ?: uiStore.darkMode
            }
            if (prefs.has("show_traffic_card")) uiStore.showTrafficCard = prefs.optBoolean("show_traffic_card")
            if (prefs.has("show_proxy_card")) uiStore.showProxyCard = prefs.optBoolean("show_proxy_card")
            if (prefs.has("show_profile_card")) uiStore.showProfileCard = prefs.optBoolean("show_profile_card")
            if (prefs.has("show_providers_card")) uiStore.showProvidersCard = prefs.optBoolean("show_providers_card")
            if (prefs.has("show_traffic_monitor_card")) uiStore.showTrafficMonitorCard = prefs.optBoolean("show_traffic_monitor_card")
            if (prefs.has("home_card_order")) uiStore.homeCardOrder = prefs.optString("home_card_order", "")
            prefs.optString("proxy_sort", "").takeIf { it.isNotEmpty() }?.let {
                uiStore.proxySort = enumValueOrNull<ProxySort>(it) ?: uiStore.proxySort
            }
            if (prefs.has("proxy_line")) uiStore.proxyLine = prefs.optInt("proxy_line")
            if (prefs.has("proxy_exclude_not_selectable")) uiStore.proxyExcludeNotSelectable = prefs.optBoolean("proxy_exclude_not_selectable")
            prefs.optString("access_control_sort", "").takeIf { it.isNotEmpty() }?.let {
                uiStore.accessControlSort = enumValueOrNull<AppInfoSort>(it) ?: uiStore.accessControlSort
            }
            if (prefs.has("access_control_reverse")) uiStore.accessControlReverse = prefs.optBoolean("access_control_reverse")
            if (prefs.has("access_control_system_app")) uiStore.accessControlSystemApp = prefs.optBoolean("access_control_system_app")
            if (prefs.has("hide_from_recents")) uiStore.hideFromRecents = prefs.optBoolean("hide_from_recents")

            prefsRestored = true
        }
    }

    // Service-level settings (1.6.1). Backups from older versions
    // have no "service" section; skipping it leaves the current
    // device settings untouched, exactly as restores behaved before.
    // Like editing these in the settings UI, restored values apply
    // from the next connection (the running tunnel is not restarted).
    val serviceJson = root.optJSONObject("service")
    if (serviceJson != null) {
        runCatching {
            val serviceStore = ServiceStore(context)

            if (serviceJson.has("bypass_private_network")) {
                serviceStore.bypassPrivateNetwork =
                    serviceJson.optBoolean("bypass_private_network")
            }
            serviceJson.optString("access_control_mode", "")
                .takeIf { it.isNotEmpty() }?.let {
                    serviceStore.accessControlMode =
                        enumValueOrNull<AccessControlMode>(it)
                            ?: serviceStore.accessControlMode
                }
            val packagesJson = serviceJson.optJSONArray("access_control_packages")
            if (packagesJson != null) {
                val packages = mutableSetOf<String>()
                for (i in 0 until packagesJson.length()) {
                    packagesJson.optString(i, "")
                        .takeIf { it.isNotEmpty() }?.let { packages += it }
                }
                serviceStore.accessControlPackages = packages
            }
            if (serviceJson.has("dns_hijacking")) {
                serviceStore.dnsHijacking = serviceJson.optBoolean("dns_hijacking")
            }
            if (serviceJson.has("system_proxy")) {
                serviceStore.systemProxy = serviceJson.optBoolean("system_proxy")
            }
            if (serviceJson.has("allow_bypass")) {
                serviceStore.allowBypass = serviceJson.optBoolean("allow_bypass")
            }
            if (serviceJson.has("allow_ipv6")) {
                serviceStore.allowIpv6 = serviceJson.optBoolean("allow_ipv6")
            }
            serviceJson.optString("tun_stack_mode", "")
                .takeIf { it.isNotEmpty() }?.let {
                    serviceStore.tunStackMode = it
                }
            if (serviceJson.has("dynamic_notification")) {
                serviceStore.dynamicNotification =
                    serviceJson.optBoolean("dynamic_notification")
            }

            serviceRestored = true
        }
    }

    // Favorites.
    val favoritesJson = root.optJSONArray("favorites")
    if (favoritesJson != null) {
        val favorites = mutableSetOf<String>()
        for (i in 0 until favoritesJson.length()) {
            favoritesJson.optString(i, "").takeIf { it.isNotEmpty() }?.let { favorites += it }
        }
        if (favorites.isNotEmpty()) {
            uiStore.favoriteProxies = favorites
        }
    }

    // Privacy switches (1.7.28, #72). Older backups have no
    // "privacy" section; skipping it leaves this device's switches
    // untouched. DNS anti-leak and the kill switch go through
    // their real enable paths, not just the switch bit, so the
    // switch and the actual behaviour cannot drift apart.
    val privacyJson = root.optJSONObject("privacy")
    if (privacyJson != null) {
        runCatching {
            val serviceStore = ServiceStore(context)

            if (privacyJson.has("anti_screenshot")) {
                uiStore.privacyAntiScreenshot =
                    privacyJson.optBoolean("anti_screenshot")
                runCatching { AppLockManager.refreshSecureFlags() }
            }
            if (privacyJson.has("hide_notification")) {
                serviceStore.privacyHideNotification =
                    privacyJson.optBoolean("hide_notification")
                runCatching { context.sendPrivacyNotificationChanged() }
            }
            if (privacyJson.has("fetch_via_proxy")) {
                serviceStore.privacyFetchViaProxy =
                    privacyJson.optBoolean("fetch_via_proxy")
            }
            if (privacyJson.has("kill_switch")) {
                // The kill switch's enable path is this cross-
                // process key, which TunService reads when the
                // core dies. Turning it off here deliberately does
                // not clear a live blackhole: recovering or
                // disconnecting stays an explicit user action.
                serviceStore.privacyKillSwitch =
                    privacyJson.optBoolean("kill_switch")
            }
            if (privacyJson.has("backup_encrypt")) {
                uiStore.privacyBackupEncrypt =
                    privacyJson.optBoolean("backup_encrypt")
            }
            if (privacyJson.has("clipboard_clear")) {
                uiStore.privacyClipboardClear =
                    privacyJson.optBoolean("clipboard_clear")
            }
            if (privacyJson.has("log_retention_days")) {
                uiStore.privacyLogRetentionDays =
                    privacyJson.optInt("log_retention_days", 30)
                        .coerceIn(0, 365)
            }
            if (privacyJson.has("no_traffic_history")) {
                val enable = privacyJson.optBoolean("no_traffic_history")
                val wasEnabled = serviceStore.privacyNoTrafficHistory
                serviceStore.privacyNoTrafficHistory = enable
                if (enable && !wasEnabled) {
                    // Same as turning it on in More Privacy: the
                    // recorded history goes with the switch.
                    runCatching {
                        TrafficSampler.clearTrafficHistory(context)
                    }
                }
            }
            if (privacyJson.has("hide_app_icon")) {
                val hide = privacyJson.optBoolean("hide_app_icon")
                uiStore.hideAppIcon = hide
                runCatching {
                    context.packageManager
                        .setComponentEnabledSetting(
                            context.mainActivityAlias,
                            if (hide) {
                                PackageManager
                                    .COMPONENT_ENABLED_STATE_DISABLED
                            } else {
                                PackageManager
                                    .COMPONENT_ENABLED_STATE_ENABLED
                            },
                            PackageManager.DONT_KILL_APP,
                        )
                }
            }
            if (privacyJson.has("dns_anti_leak")) {
                val enable = privacyJson.optBoolean("dns_anti_leak")
                if (enable != uiStore.privacyDnsAntiLeak) {
                    // The real enable/disable path: writes (or
                    // restores) the preset DNS override and the
                    // hijacking flag, with its snapshot bookkeeping.
                    runCatching {
                        DnsAntiLeak.setEnabled(context, enable)
                    }
                }
            }

            privacyRestored = true
        }
    }

    // Restore the active profile (unless the preview's checkbox
    // said not to, #70), then reload the current profile so
    // restored rules/DNS take effect.
    val after = runCatching { profileManager.queryAll() }.getOrNull().orEmpty()
    val target = after.firstOrNull {
        it.type.name == activeType && it.source.trim() == activeSource
    }

    if (switchActive && target != null) {
        runCatching { profileManager.setActive(target) }
    }

    if (rulesRestored > 0 || dnsRestored) {
        val current = if (switchActive) {
            target
        } else {
            runCatching { profileManager.queryActive() }.getOrNull()
                ?: target
        }
        if (current != null) {
            context.sendProfileChanged(current.uuid)
        }
    }

    return BackupRestoreResult(
        restoredProfiles = restoredProfiles,
        skippedProfiles = skippedProfiles,
        failedProfiles = failedProfiles,
        rulesRestored = rulesRestored,
        dnsRestored = dnsRestored,
        prefsRestored = prefsRestored,
        serviceRestored = serviceRestored,
        privateDirectProfiles = privateDirectProfiles,
        privacyRestored = privacyRestored,
        pruneMessages = pruneMessages,
    )
}

private inline fun <reified T : Enum<T>> enumValueOrNull(name: String): T? {
    return runCatching { enumValueOf<T>(name) }.getOrNull()
}

/** Minimum gap between two automatic backups: 7 days. */
const val AUTO_BACKUP_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L

/** App-private directory holding the automatic backups. */
fun Context.autoBackupDir(): File = File(filesDir, "backups")

/** True when the automatic backup is enabled and one is due. */
fun isAutoBackupDue(
    uiStore: UiStore,
    now: Long = System.currentTimeMillis(),
): Boolean {
    if (!uiStore.autoBackupEnabled) return false

    val last = uiStore.lastAutoBackupAt
    return last == 0L || now - last >= AUTO_BACKUP_INTERVAL_MS
}

/**
 * Weekly automatic backup (1.3.5): when [isAutoBackupDue], build the
 * usual backup document and write it into the app-private backups/
 * directory under a dated file name, then stamp
 * [UiStore.lastAutoBackupAt]. Same format as a manual export; returns
 * true when a file was written. Callers wrap this in runCatching — a
 * failed backup must never break app startup.
 */
fun runAutoBackupIfDue(
    context: Context,
    uiStore: UiStore,
    profiles: List<Profile>,
    versionName: String,
): Boolean {
    if (!isAutoBackupDue(uiStore)) return false

    val json = buildBackupJson(context, uiStore, profiles, versionName)
    val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    val dir = context.autoBackupDir().apply { mkdirs() }

    dir.resolve("TuxunDL-autobackup-$stamp.json").writeText(json.toString(2))
    uiStore.lastAutoBackupAt = System.currentTimeMillis()

    // #65: keep only the newest two automatic backups. Each one is
    // plain JSON with every subscription link; letting them pile up
    // forever also keeps long-rotated tokens on the device.
    runCatching {
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json") }
            .sortedByDescending { it.lastModified() }
            .drop(AUTO_BACKUP_KEEP)
            .forEach { it.delete() }
    }

    return true
}

/** Automatic backups kept on the device (#65). */
const val AUTO_BACKUP_KEEP = 2

/** One automatic backup file kept in the app-private backups/ directory. */
data class AutoBackupFile(
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
)

/**
 * Automatic backups on this device, newest first (1.5.1). Only the
 * .json files the weekly auto-backup writes are listed.
 */
fun Context.listAutoBackups(): List<AutoBackupFile> {
    val dir = autoBackupDir()
    if (!dir.exists()) return emptyList()
    return dir.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".json") }
        .sortedByDescending { it.lastModified() }
        .map { AutoBackupFile(it.name, it.length(), it.lastModified()) }
}

/**
 * Delete one automatic backup (1.5.1). Only a plain file name inside
 * backups/ is accepted, so a path can never escape the directory.
 */
fun Context.deleteAutoBackup(name: String): Boolean {
    if (name.contains('/') || name.contains('\\') || !name.endsWith(".json")) return false
    val file = File(autoBackupDir(), name)
    return runCatching { file.delete() }.getOrDefault(false)
}

/**
 * Encrypted backup envelope (1.7.24, privacy expansion section 7).
 *
 * Manual export with a password wraps the usual backup JSON in an
 * envelope: {tuxundl_backup_encrypted:true, kdf:"PBKDF2-HMAC-SHA256",
 * iterations, salt, iv, data}. The key is AES-256 derived with
 * PBKDF2-HMAC-SHA256; data is the AES-GCM ciphertext (tag included)
 * of the plain backup JSON, base64 like salt and iv. The plain
 * format and BACKUP_FORMAT_VERSION are unchanged, old plain backups
 * import as before, and automatic backups are never encrypted.
 * The password is never stored anywhere.
 */
const val BACKUP_KDF_ITERATIONS = 210_000

/** Thrown when an encrypted backup cannot be opened with the password. */
class BackupPasswordException : Exception("Wrong backup password")

/**
 * Thrown when an encrypted envelope carries KDF parameters weaker
 * than this app ever writes (#127): iterations below 100,000, a
 * salt shorter than 16 bytes, or an IV that is not 12 bytes. The
 * import is refused outright instead of opening a downgraded
 * envelope; backups this app exported (210,000 / 16 / 12) pass.
 */
class BackupWeakEnvelopeException :
    IllegalArgumentException("Weak backup KDF parameters")

/** True when [text] is an encrypted backup envelope, not plain JSON. */
fun isEncryptedBackup(text: String): Boolean {
    return runCatching {
        JSONObject(text).optBoolean("tuxundl_backup_encrypted", false)
    }.getOrDefault(false)
}

/** Wrap [plainJson] in an encrypted envelope under [password]. */
fun encryptBackupJson(plainJson: String, password: String): JSONObject {
    val random = java.security.SecureRandom()
    val salt = ByteArray(16).also { random.nextBytes(it) }
    val iv = ByteArray(12).also { random.nextBytes(it) }
    val key = deriveBackupKey(password, salt, BACKUP_KDF_ITERATIONS)

    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        javax.crypto.Cipher.ENCRYPT_MODE,
        javax.crypto.spec.SecretKeySpec(key, "AES"),
        javax.crypto.spec.GCMParameterSpec(128, iv),
    )
    val data = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))

    return JSONObject()
        .put("tuxundl_backup_encrypted", true)
        .put("kdf", "PBKDF2-HMAC-SHA256")
        .put("iterations", BACKUP_KDF_ITERATIONS)
        .put("salt", android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP))
        .put("iv", android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP))
        .put("data", android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP))
}

/**
 * Open an encrypted envelope with [password] and return the plain
 * backup JSON. A wrong password (GCM tag mismatch) throws
 * [BackupPasswordException]; a malformed envelope throws
 * [IllegalArgumentException]. Nothing is restored here — callers
 * hand the result to [restoreBackupJson] only after this succeeds.
 */
fun decryptBackupJson(envelopeText: String, password: String): String {
    val root = runCatching { JSONObject(envelopeText) }.getOrElse {
        throw IllegalArgumentException("Not a TuxunDL backup")
    }
    if (!root.optBoolean("tuxundl_backup_encrypted", false) ||
        root.optString("kdf", "") != "PBKDF2-HMAC-SHA256"
    ) {
        throw IllegalArgumentException("Not an encrypted TuxunDL backup")
    }

    val iterations = root.optInt("iterations", 0)
    // The count comes from the file; cap it so a crafted envelope
    // cannot stall the import for minutes, and floor it (#127) so
    // a downgraded envelope cannot weaken the password guessing
    // cost below what this app itself writes (210,000).
    if (iterations > 2_000_000) {
        throw IllegalArgumentException("Bad backup KDF parameters")
    }
    if (iterations < 100_000) {
        throw BackupWeakEnvelopeException()
    }

    val salt: ByteArray
    val iv: ByteArray
    val data: ByteArray
    try {
        salt = android.util.Base64.decode(
            root.getString("salt"),
            android.util.Base64.NO_WRAP,
        )
        iv = android.util.Base64.decode(
            root.getString("iv"),
            android.util.Base64.NO_WRAP,
        )
        data = android.util.Base64.decode(
            root.getString("data"),
            android.util.Base64.NO_WRAP,
        )
    } catch (e: Exception) {
        throw IllegalArgumentException("Bad encrypted backup envelope")
    }
    if (data.isEmpty()) {
        throw IllegalArgumentException("Bad encrypted backup envelope")
    }
    // #127: same floor for the salt and the exact GCM IV size
    // this app writes; anything weaker is a downgrade, refused.
    if (salt.size < 16 || iv.size != 12) {
        throw BackupWeakEnvelopeException()
    }

    if (password.isEmpty()) throw BackupPasswordException()

    val key = deriveBackupKey(password, salt, iterations)
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        javax.crypto.Cipher.DECRYPT_MODE,
        javax.crypto.spec.SecretKeySpec(key, "AES"),
        javax.crypto.spec.GCMParameterSpec(128, iv),
    )

    val plain = try {
        cipher.doFinal(data)
    } catch (e: javax.crypto.AEADBadTagException) {
        throw BackupPasswordException()
    } catch (e: javax.crypto.BadPaddingException) {
        throw BackupPasswordException()
    }

    return plain.decodeToString()
}

/**
 * PBKDF2-HMAC-SHA256 with a 32-byte output (one block, since the
 * hash length already equals the AES-256 key length). Written out
 * by hand because SecretKeyFactory's PBKDF2WithHmacSHA256 only
 * exists on API 26+ and minSdk is 21; the password is UTF-8.
 */
internal fun deriveBackupKey(
    password: String,
    salt: ByteArray,
    iterations: Int,
): ByteArray {
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(
        javax.crypto.spec.SecretKeySpec(
            password.toByteArray(Charsets.UTF_8),
            "HmacSHA256",
        ),
    )

    // U1 = HMAC(password, salt || INT32BE(1)); then iterate and XOR.
    mac.update(salt)
    var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
    val result = u.copyOf()
    repeat(iterations - 1) {
        u = mac.doFinal(u)
        for (i in result.indices) {
            result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
        }
    }

    return result
}
