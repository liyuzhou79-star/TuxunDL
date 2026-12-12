package com.tuxundl.android.service

import android.content.Context
import android.net.Uri
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.FetchStatus
import com.tuxundl.android.service.data.AgeKeyStore
import com.tuxundl.android.service.data.Imported
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.data.Pending
import com.tuxundl.android.service.data.PendingDao
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.remote.IFetchObserver
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.cleanupProfileSwapDirs
import com.tuxundl.android.service.util.extractCnDirectAssets
import com.tuxundl.android.service.util.importedDir
import com.tuxundl.android.service.util.pendingDir
import com.tuxundl.android.service.util.processingDir
import com.tuxundl.android.service.util.profileFilesLock
import com.tuxundl.android.service.util.replaceProfileDir
import com.tuxundl.android.service.util.restoreProfileDirIfNeeded
import com.tuxundl.android.service.util.sendProfileChanged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.*
import java.util.concurrent.TimeUnit

object ProfileProcessor {
    // profileFilesLock (util/Files.kt) is shared with
    // ConfigurationModule so loads and swaps cannot interleave (#6).
    private val processLock = Mutex()

    /**
     * Apply a pending profile. Returns true when the fetch went
     * direct because the target host is a private IP while
     * fetch-via-proxy is on (1.7.22), so callers can note it in
     * the result.
     */
    suspend fun apply(context: Context, uuid: UUID, callback: IFetchObserver? = null): Boolean {
        return withContext(NonCancellable) {
            processLock.withLock {
                val snapshot = profileFilesLock.withLock {
                    val pending =
                        PendingDao().queryByUUID(uuid) ?: throw IllegalArgumentException("profile $uuid not found")

                    pending.enforceFieldValid()

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    context.pendingDir.resolve(pending.uuid.toString())
                        .copyRecursively(context.processingDir, overwrite = true)

                    pending
                }

                // #21: snapshot is a raw Pending row — its ageSecretKey
                // column is NULL after migration, so the key must be
                // read from the encrypted store by UUID. The Room
                // value is only the pre-migration / API 21-22 fallback.
                Clash.setAgeSecretKey(
                    (AgeKeyStore.get(context, snapshot.uuid) ?: snapshot.ageSecretKey)
                        ?.takeIf { it.isNotBlank() }
                )

                val force = snapshot.type != Profile.Type.File
                val fetched = fetchProfile(context, snapshot.uuid, snapshot.source, force, callback)
                val subscriptionInfo = fetched.subscriptionInfo

                profileFilesLock.withLock {
                    if (PendingDao().queryByUUID(snapshot.uuid) == snapshot) {
                        // Atomic swap (#6): copy to a temp dir and
                        // rename into place; the old profile
                        // survives any failure before the swap.
                        replaceProfileDir(context.processingDir, context.importedDir, snapshot.uuid)

                        val old = ImportedDao().queryByUUID(snapshot.uuid)
                        val updateInterval = subscriptionInfo?.subUpdateInterval
                            ?.takeIf { old == null && snapshot.interval == 0L }
                            ?: snapshot.interval
                        val new = Imported(
                            snapshot.uuid,
                            snapshot.name,
                            snapshot.type,
                            snapshot.source,
                            updateInterval,
                            subscriptionInfo?.subUpload ?: 0,
                            subscriptionInfo?.subDownload ?: 0,
                            subscriptionInfo?.subTotal ?: 0,
                            subscriptionInfo?.subExpire ?: 0,
                            old?.createdAt ?: System.currentTimeMillis(),
                            // #21: the key stays in the encrypted store
                            // under this UUID; the Room column only
                            // carries it on API 21/22.
                            ageSecretKey = if (AgeKeyStore.isSupported()) null else snapshot.ageSecretKey
                        )
                        if (old != null) {
                            ImportedDao().update(new)
                        } else {
                            ImportedDao().insert(new)
                        }

                        PendingDao().remove(snapshot.uuid)

                        context.pendingDir.resolve(snapshot.uuid.toString()).deleteRecursively()

                        context.sendProfileChanged(snapshot.uuid)
                    } else {
                        // #10: the pending row changed mid-save
                        // (ProfileManager.patch() writes PendingDao with
                        // no lock while apply() holds no lock during
                        // fetchProfile). Fail loudly instead of silently
                        // dropping the save: PropertiesActivity's
                        // verifyAndCommit catch shows this in a snackbar,
                        // and Backup's restore counts it as failed.
                        // Note: kaidl rewrites any server-side exception
                        // as IllegalArgumentException across Binder, but
                        // the message arrives verbatim, and both call
                        // sites only use e.message — so the wording here
                        // is what the user sees.
                        throw IllegalStateException(context.getString(R.string.profile_save_interrupted))
                    }
                }

                fetched.privateDirect
            }
        }
    }

    /** Update an imported profile; see [apply] for the return value. */
    suspend fun update(context: Context, uuid: UUID, callback: IFetchObserver?): Boolean {
        return withContext(NonCancellable) {
            processLock.withLock {
                val snapshot = profileFilesLock.withLock {
                    val imported =
                        ImportedDao().queryByUUID(uuid) ?: throw IllegalArgumentException("profile $uuid not found")

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    // Recover a swap interrupted by process death
                    // before reading the current profile (#6).
                    restoreProfileDirIfNeeded(context.importedDir, imported.uuid)

                    context.importedDir.resolve(imported.uuid.toString())
                        .copyRecursively(context.processingDir, overwrite = true)

                    imported
                }

                // #21: same as apply() — the snapshot's Room column is
                // NULL after migration; read the encrypted store by
                // UUID, with the Room value as fallback.
                Clash.setAgeSecretKey(
                    (AgeKeyStore.get(context, snapshot.uuid) ?: snapshot.ageSecretKey)
                        ?.takeIf { it.isNotBlank() }
                )

                val fetched = fetchProfile(context, snapshot.uuid, snapshot.source, true, callback)
                val subscriptionInfo = fetched.subscriptionInfo

                profileFilesLock.withLock {
                    val imported = ImportedDao().queryByUUID(snapshot.uuid)
                    if (imported != null) {
                        replaceProfileDir(context.processingDir, context.importedDir, snapshot.uuid)

                        val upload = subscriptionInfo?.subUpload
                        if (upload != null) {
                            ImportedDao().update(
                                imported.copy(
                                    upload = upload,
                                    download = subscriptionInfo.subDownload ?: 0,
                                    total = subscriptionInfo.subTotal ?: 0,
                                    expire = subscriptionInfo.subExpire ?: 0,
                                )
                            )
                        }

                        context.sendProfileChanged(snapshot.uuid)
                    }
                }

                fetched.privateDirect
            }
        }
    }

    private class Fetched(
        val subscriptionInfo: FetchStatus?,
        val privateDirect: Boolean,
    )

    private suspend fun fetchProfile(
        context: Context,
        uuid: UUID,
        source: String,
        force: Boolean,
        callback: IFetchObserver?,
    ): Fetched {
        var subscriptionInfo: FetchStatus? = null
        var cb = callback

        // 1.7.22: decide direct vs via-proxy here, in the process
        // that actually fetches, so no caller can silently direct
        // while the switch is on. Throws when offline without a
        // one-shot direct grant.
        val route = resolveFetchRoute(context, uuid, source)
        var privateDirect = route.privateDirect

        // 1.7.25: the bundled CN direct rule sets must sit in the
        // profile before the core parses it for validation — the
        // Go side defines their file providers only when the files
        // are there, and a config that already carries the injected
        // RULE-SET lines needs them present to parse at all.
        extractCnDirectAssets(context, context.processingDir)

        Clash.fetchAndValid(
            context.processingDir,
            source,
            force,
            proxyPort = route.proxyPort,
            proxyAuth = route.proxyAuth,
        ) {
            if (it.args.contains(PRIVATE_DIRECT_ARG)) {
                privateDirect = true
            }

            if (it.action == FetchStatus.Action.SubscriptionInfo) {
                subscriptionInfo = it
                return@fetchAndValid
            }

            try {
                cb?.updateStatus(it)
            } catch (e: Exception) {
                cb = null

                Log.w("Report fetch status: $e", e)
            }
        }.await()

        // A completed fetch settles any deferred auto-update mark.
        clearFetchWaiting(context, uuid)

        return Fetched(subscriptionInfo, privateDirect)
    }

    private class FetchRoute(
        val proxyPort: Int,
        val proxyAuth: String?,
        val privateDirect: Boolean,
    )

    /**
     * The fetch route for one profile (1.7.22):
     * - switch off, non-HTTP source, or a private-IP host: direct
     *   (private-IP is noted in the result);
     * - switch on + connected: via the local mixed port, and a
     *   failed proxy dial errors in the core — never direct;
     * - switch on + offline + a one-shot grant for this uuid (the
     *   user picked "direct this once"): direct, grant consumed;
     * - switch on + offline without a grant: throw. The UI asks
     *   first and the auto-update worker defers, so reaching this
     *   is a race or an unguarded caller — either way it must not
     *   silently go direct.
     */
    private fun resolveFetchRoute(context: Context, uuid: UUID, source: String): FetchRoute {
        val store = ServiceStore(context)

        // A grant is single-use whatever happens next: consume it
        // now so it cannot leak into a later fetch.
        val directOnce = uuid.toString() in store.privacyFetchDirectOnceUuids
        if (directOnce) {
            store.privacyFetchDirectOnceUuids =
                store.privacyFetchDirectOnceUuids - uuid.toString()
        }

        if (!store.privacyFetchViaProxy) {
            return FetchRoute(0, null, privateDirect = false)
        }

        if (!isHttpSource(source)) {
            // File/content profile: the config itself is local,
            // but providers inside it may still fetch over HTTP.
            // Route those through the proxy when connected; when
            // offline a local import must not be blocked, so it
            // proceeds (provider hosts are the stated boundary).
            if (!StatusProvider.serviceRunning) {
                return FetchRoute(0, null, privateDirect = false)
            }

            return try {
                val (port, auth) = resolveMixedPort(context)
                FetchRoute(port, auth, privateDirect = false)
            } catch (e: IllegalStateException) {
                Log.w("Fetch via proxy unavailable for local profile: ${e.message}")
                FetchRoute(0, null, privateDirect = false)
            }
        }

        if (isPrivateIpHost(source)) {
            return FetchRoute(0, null, privateDirect = true)
        }

        if (!StatusProvider.serviceRunning) {
            if (directOnce) {
                return FetchRoute(0, null, privateDirect = false)
            }

            throw IllegalStateException(
                "订阅更新走代理已开启，但代理未连接，已取消更新（不会直连）"
            )
        }

        val (port, auth) = resolveMixedPort(context)
        return FetchRoute(port, auth, privateDirect = false)
    }

    /**
     * The running core's mixed port: session override first, then
     * the persisted override (the override store is the source of
     * truth, never a hardcoded 7890), then the active profile's
     * own mixed-port, which is what the core actually loaded when
     * no override is set. No usable port is an error, not a reason
     * to go direct.
     */
    private fun resolveMixedPort(context: Context): Pair<Int, String?> {
        val session = Clash.queryOverride(Clash.OverrideSlot.Session)
        val persist = Clash.queryOverride(Clash.OverrideSlot.Persist)

        val auth = (session.authentication ?: persist.authentication)
            ?.firstOrNull { it.isNotBlank() }

        val port = session.mixedPort?.takeIf { it > 0 }
            ?: persist.mixedPort?.takeIf { it > 0 }
            ?: activeProfileMixedPort(context)

        if (port == null || port !in 1..65535) {
            throw IllegalStateException(
                "订阅更新走代理已开启，但找不到混合端口：" +
                    "请在覆写设置里填写混合端口后重试（不会直连）"
            )
        }

        return port to auth
    }

    private fun activeProfileMixedPort(context: Context): Int? {
        val active = ServiceStore(context).activeProfile ?: return null
        val config = context.importedDir.resolve(active.toString()).resolve("config.yaml")
        if (!config.isFile) return null

        // Top-level "mixed-port: 7890" only; a nested key of the
        // same name is indented and does not match.
        val match = Regex("""(?m)^mixed-port:\s*(\d+)""")
            .find(runCatching { config.readText() }.getOrNull() ?: return null)

        return match?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun clearFetchWaiting(context: Context, uuid: UUID) {
        val store = ServiceStore(context)
        if (uuid.toString() in store.privacyFetchWaitingUuids) {
            store.privacyFetchWaitingUuids =
                store.privacyFetchWaitingUuids - uuid.toString()
        }
    }

    /** True for http/https sources (content/file never fetch). */
    fun isHttpSource(source: String): Boolean {
        val scheme = Uri.parse(source)?.scheme?.lowercase(Locale.getDefault())
        return scheme == "http" || scheme == "https"
    }

    /**
     * True when the source host is a private/loopback/link-local
     * IP literal (1.7.22): those fetch direct even with
     * fetch-via-proxy on. Hostnames are never resolved — that
     * would leak the name to DNS and race the dial.
     */
    fun isPrivateIpHost(source: String): Boolean {
        val host = Uri.parse(source)?.host ?: return false

        // IP literal only: dotted-quad or anything with a colon
        // (IPv6, Uri strips the brackets). getByName on a literal
        // never touches DNS.
        val literal = host.contains(':') ||
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        if (!literal) return false

        val address = runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: return false

        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress ||
            address.isAnyLocalAddress
        ) {
            return true
        }

        // CGNAT 100.64.0.0/10 counts as private in the core's
        // net.IP.IsPrivate but is not site-local to Java.
        val bytes = address.address
        return bytes.size == 4 &&
            (bytes[0].toInt() and 0xff) == 100 &&
            (bytes[1].toInt() and 0xc0) == 64
    }

    private const val PRIVATE_DIRECT_ARG = "private-direct"

    suspend fun delete(context: Context, uuid: UUID) {
        withContext(NonCancellable) {
            profileFilesLock.withLock {
                ImportedDao().remove(uuid)
                PendingDao().remove(uuid)

                // #21: no orphan keys — the subscription is gone, so
                // its encrypted-store entry goes with it.
                AgeKeyStore.remove(context, uuid)

                val pending = context.pendingDir.resolve(uuid.toString())
                val imported = context.importedDir.resolve(uuid.toString())

                pending.deleteRecursively()
                imported.deleteRecursively()
                cleanupProfileSwapDirs(context.importedDir, uuid)

                context.sendProfileChanged(uuid)
            }
        }
    }

    suspend fun release(context: Context, uuid: UUID): Boolean {
        return withContext(NonCancellable) {
            profileFilesLock.withLock {
                PendingDao().remove(uuid)

                context.pendingDir.resolve(uuid.toString()).deleteRecursively()
            }
        }
    }

    suspend fun active(context: Context, uuid: UUID) {
        withContext(NonCancellable) {
            profileFilesLock.withLock {
                if (ImportedDao().exists(uuid)) {
                    val store = ServiceStore(context)

                    store.activeProfile = uuid

                    context.sendProfileChanged(uuid)
                }
            }
        }
    }

    private fun Pending.enforceFieldValid() {
        val scheme = Uri.parse(source)?.scheme?.lowercase(Locale.getDefault())

        when {
            name.isBlank() -> throw IllegalArgumentException("Empty name")

            source.isEmpty() && type != Profile.Type.File -> throw IllegalArgumentException("Invalid url")

            source.isNotEmpty() && scheme != "https" && scheme != "http" && scheme != "content" -> throw IllegalArgumentException(
                // #12: never put the full subscription URL (it may
                // carry a token) into an exception message — the
                // scheme name alone is enough to diagnose this.
                "Unsupported url scheme: $scheme"
            )

            interval != 0L && TimeUnit.MILLISECONDS.toMinutes(interval) < 15 -> throw IllegalArgumentException("Invalid interval")
        }
    }

}
