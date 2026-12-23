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
import com.tuxundl.android.service.data.SourceCrypto
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.remote.IFetchObserver
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.ageKeyLock
import com.tuxundl.android.service.util.cleanupProfileSwapDirs
import com.tuxundl.android.service.util.customRulesFile
import com.tuxundl.android.service.util.customRulesStatusFile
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
     * #111: serializes this process's read-modify-write cycles on
     * the waiting / direct-once uuid sets in [ServiceStore]. The
     * sets live in the cross-process store, and the other writers
     * (the app process granting direct-once, ProfileWorker marking
     * waiting) cannot take this lock — but every cycle here
     * (consume grant, clear waiting, delete cleanup) now runs
     * atomically against the others here instead of interleaving
     * get/put pairs and losing each other's updates.
     */
    private val fetchGrantLock = Any()

    /**
     * What a successful apply/update has to tell the user besides
     * "done": [privateDirect] when the fetch went direct because
     * the target host is a private IP while fetch-via-proxy is on
     * (1.7.22), and [pruneMessage] when bad nodes were skipped
     * during validation (1.7.50, the core's ready-made summary).
     * Callers surface both; neither is ever silently dropped.
     */
    class Outcome(
        val privateDirect: Boolean,
        val pruneMessage: String?,
    )

    /** Apply a pending profile; see [Outcome] for the return value. */
    suspend fun apply(context: Context, uuid: UUID, callback: IFetchObserver? = null): Outcome {
        return withContext(NonCancellable) {
            processLock.withLock {
                // #71: snapshot stays the raw Pending row (the
                // mid-save equality check below compares it with
                // the stored row), so the decrypted link travels
                // beside it instead of replacing snapshot.source.
                val (snapshot, plainSource) = profileFilesLock.withLock {
                    val pending =
                        PendingDao().queryByUUID(uuid) ?: throw IllegalArgumentException("profile $uuid not found")

                    val plainSource = SourceCrypto.decrypt(pending.source)
                    if (plainSource == SourceCrypto.KEEP_EXISTING) {
                        throw IllegalStateException(
                            "Subscription source could not be decrypted"
                        )
                    }

                    pending.enforceFieldValid(plainSource)

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    context.pendingDir.resolve(pending.uuid.toString())
                        .copyRecursively(context.processingDir, overwrite = true)

                    pending to plainSource
                }

                // #21: snapshot is a raw Pending row — its ageSecretKey
                // column is NULL after migration, so the key must be
                // read from the encrypted store by UUID. The Room
                // value is only the pre-migration / API 21-22 fallback.
                // #31: the Age key is a Go global; hold ageKeyLock
                // across set+fetch so a concurrent config load cannot
                // swap the key mid-parse (ConfigurationModule takes
                // the same lock around set+load). Released before the
                // profileFilesLock swap below — never hold both.
                val force = snapshot.type != Profile.Type.File
                val fetched = ageKeyLock.withLock {
                    Clash.setAgeSecretKey(
                        (AgeKeyStore.get(context, snapshot.uuid) ?: snapshot.ageSecretKey)
                            ?.takeIf { it.isNotBlank() }
                    )

                    fetchProfile(context, snapshot.uuid, plainSource, force, callback)
                }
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
                            // #71: ciphertext verbatim from the
                            // pending row (encrypt is idempotent);
                            // a plaintext row is upgraded here.
                            SourceCrypto.encrypt(snapshot.source),
                            updateInterval,
                            // #51: a missing subscription-userinfo
                            // field keeps the old value instead of
                            // zeroing the traffic/expiry display.
                            keepOldSubscriptionValue(subscriptionInfo?.subUpload, old?.upload),
                            keepOldSubscriptionValue(subscriptionInfo?.subDownload, old?.download),
                            keepOldSubscriptionValue(subscriptionInfo?.subTotal, old?.total),
                            keepOldSubscriptionValue(subscriptionInfo?.subExpire, old?.expire),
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

                        // #105: anchor the next scheduled round at
                        // this success, not config.yaml's mtime.
                        ProfileReceiver.recordSuccessfulUpdate(context, snapshot.uuid)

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

                Outcome(fetched.privateDirect, fetched.pruneMessage)
            }
        }
    }

    /** Update an imported profile; see [Outcome] for the return value. */
    suspend fun update(context: Context, uuid: UUID, callback: IFetchObserver?): Outcome {
        return withContext(NonCancellable) {
            processLock.withLock {
                // #71: same raw-snapshot discipline as apply():
                // the decrypted link travels beside the row so
                // the changed-mid-fetch equality check below
                // still compares stored form with stored form.
                val (snapshot, plainSource) = profileFilesLock.withLock {
                    val imported =
                        ImportedDao().queryByUUID(uuid) ?: throw IllegalArgumentException("profile $uuid not found")

                    val plainSource = SourceCrypto.decrypt(imported.source)
                    if (plainSource == SourceCrypto.KEEP_EXISTING) {
                        throw IllegalStateException(
                            "Subscription source could not be decrypted"
                        )
                    }

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    // Recover a swap interrupted by process death
                    // before reading the current profile (#6).
                    restoreProfileDirIfNeeded(context.importedDir, imported.uuid)

                    context.importedDir.resolve(imported.uuid.toString())
                        .copyRecursively(context.processingDir, overwrite = true)

                    imported to plainSource
                }

                // #21: same as apply() — the snapshot's Room column is
                // NULL after migration; read the encrypted store by
                // UUID, with the Room value as fallback. #31: same
                // ageKeyLock discipline as apply().
                val fetched = ageKeyLock.withLock {
                    Clash.setAgeSecretKey(
                        (AgeKeyStore.get(context, snapshot.uuid) ?: snapshot.ageSecretKey)
                            ?.takeIf { it.isNotBlank() }
                    )

                    fetchProfile(context, snapshot.uuid, plainSource, true, callback)
                }
                val subscriptionInfo = fetched.subscriptionInfo

                profileFilesLock.withLock {
                    // #27: same snapshot check as apply(). If the row
                    // changed or was deleted while fetching, the
                    // fetched content belongs to the old source —
                    // cancel loudly instead of overwriting the edit
                    // or reporting success for a deleted profile.
                    val imported = ImportedDao().queryByUUID(snapshot.uuid)
                    if (imported != snapshot) {
                        throw IllegalStateException(
                            context.getString(R.string.profile_update_cancelled_changed)
                        )
                    }

                    replaceProfileDir(context.processingDir, context.importedDir, snapshot.uuid)

                    // #51: merge per field; a field the server did
                    // not send keeps its old value (see
                    // keepOldSubscriptionValue).
                    if (subscriptionInfo != null) {
                        ImportedDao().update(
                            imported.copy(
                                upload = keepOldSubscriptionValue(
                                    subscriptionInfo.subUpload, imported.upload
                                ),
                                download = keepOldSubscriptionValue(
                                    subscriptionInfo.subDownload, imported.download
                                ),
                                total = keepOldSubscriptionValue(
                                    subscriptionInfo.subTotal, imported.total
                                ),
                                expire = keepOldSubscriptionValue(
                                    subscriptionInfo.subExpire, imported.expire
                                ),
                            )
                        )
                    }

                    // #105: anchor the next scheduled round at
                    // this success, not config.yaml's mtime.
                    ProfileReceiver.recordSuccessfulUpdate(context, snapshot.uuid)

                    context.sendProfileChanged(snapshot.uuid)
                }

                Outcome(fetched.privateDirect, fetched.pruneMessage)
            }
        }
    }

    private class Fetched(
        val subscriptionInfo: FetchStatus?,
        val privateDirect: Boolean,
        val pruneMessage: String?,
    )

    /**
     * #51: one subscription-userinfo field after a fetch. The Go
     * side reports every field whenever the header is present at
     * all, with 0 for fields the server omitted, so a null or 0
     * here means "not sent" and the old value stands; only a
     * positive value replaces it. Trade-off: a genuine reset to
     * exactly 0 cannot overwrite a positive old value until the
     * core reports per-field presence.
     */
    private fun keepOldSubscriptionValue(new: Long?, old: Long?): Long =
        new?.takeIf { it > 0 } ?: old ?: 0

    private suspend fun fetchProfile(
        context: Context,
        uuid: UUID,
        source: String,
        force: Boolean,
        callback: IFetchObserver?,
    ): Fetched {
        var subscriptionInfo: FetchStatus? = null
        var pruneMessage: String? = null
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

            // 1.7.50: the core emits this only after a successful
            // validation, carrying the skip summary. Intercept it
            // like SubscriptionInfo and hand it to the caller in
            // the Outcome; it is not a progress step for the
            // observer dialog.
            if (it.action == FetchStatus.Action.PruneReport) {
                pruneMessage = it.args.firstOrNull()?.takeIf { message ->
                    message.isNotBlank()
                }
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

        return Fetched(subscriptionInfo, privateDirect, pruneMessage)
    }

    private class FetchRoute(
        val proxyPort: Int,
        val proxyAuth: String?,
        val privateDirect: Boolean,
    )

    /**
     * The fetch route for one profile (1.7.22, tightened #16):
     * - switch off, non-HTTP source, or a private-IP host: direct
     *   (private-IP is noted in the result);
     * - switch on + core ready (config loaded, not blackhole — see
     *   [coreProxyReady]): via the local mixed port from the
     *   override store, and a failed proxy dial errors in the
     *   core — never direct;
     * - switch on + core not ready + a one-shot grant for this
     *   uuid (the user picked "direct this once"): direct, and
     *   only then is the grant consumed (#111);
     * - switch on + core not ready without a grant: throw. The UI
     *   asks first and the auto-update worker defers, so reaching
     *   this is a race or an unguarded caller — either way it must
     *   not silently go direct, and must not hand the subscription
     *   URL to whatever happens to listen on the mixed port while
     *   the core is still starting, dead, or in the blackhole.
     */
    private fun resolveFetchRoute(context: Context, uuid: UUID, source: String): FetchRoute =
        // #111: the grant check-and-consume below is a
        // read-modify-write on the shared set; hold the lock for
        // the whole route decision so a concurrent fetch/delete
        // in this process cannot interleave and resurrect or lose
        // a grant. (resolveMixedPort's override query is a short
        // in-process read, safe under the lock.)
        synchronized(fetchGrantLock) {
            resolveFetchRouteLocked(context, uuid, source)
        }

    private fun resolveFetchRouteLocked(context: Context, uuid: UUID, source: String): FetchRoute {
        val store = ServiceStore(context)

        // #111: only peek at the grant here. It used to be consumed
        // on entry, so a fetch that never went direct (switch off,
        // LAN host, proxy route, or an error before dialing) still
        // burned the user's one-shot "direct this once" and the
        // next attempt asked again. It is consumed below, at the
        // one branch that actually fetches direct because of it.
        val directOnce = uuid.toString() in store.privacyFetchDirectOnceUuids

        if (!store.privacyFetchViaProxy) {
            return FetchRoute(0, null, privateDirect = false)
        }

        if (!isHttpSource(source)) {
            // File/content profile: the config itself is local,
            // but providers inside it may still fetch over HTTP.
            // Route those through the proxy when the core is ready;
            // when it is not, a local import must not be blocked,
            // so it proceeds (provider hosts are the stated
            // boundary). When the core IS ready but no mixed port
            // is configured, refuse instead of silently fetching
            // providers direct (#16).
            if (!coreProxyReady(store)) {
                return FetchRoute(0, null, privateDirect = false)
            }

            val (port, auth) = resolveMixedPort(context)
            return FetchRoute(port, auth, privateDirect = false)
        }

        if (isPrivateIpHost(source)) {
            return FetchRoute(0, null, privateDirect = true)
        }

        if (!coreProxyReady(store)) {
            if (directOnce) {
                // The grant is what makes this fetch go direct —
                // consume it now (single-use), under fetchGrantLock
                // via resolveFetchRoute.
                store.privacyFetchDirectOnceUuids =
                    store.privacyFetchDirectOnceUuids - uuid.toString()
                return FetchRoute(0, null, privateDirect = false)
            }

            throw IllegalStateException(
                context.getString(R.string.profile_fetch_proxy_not_connected)
            )
        }

        val (port, auth) = resolveMixedPort(context)
        return FetchRoute(port, auth, privateDirect = false)
    }

    /**
     * #16: "connected" for fetch-via-proxy means the core has a
     * config loaded and is not holding the kill-switch blackhole.
     * serviceRunning alone flips in onCreate — before the first
     * load, while blackholed, and while the core is dead — and
     * trusting it handed the subscription URL to any local program
     * that had taken the mixed port. currentProfile is set only
     * after a successful load; the blackhole flag is the persisted
     * kill-switch state TunService maintains.
     */
    private fun coreProxyReady(store: ServiceStore): Boolean =
        StatusProvider.serviceRunning &&
            StatusProvider.currentProfile != null &&
            !store.killSwitchBlackhole

    /**
     * The running core's mixed port, from runtime state only
     * (#16): session override first, then the persisted override.
     * The old fallback regex-guessed mixed-port out of the active
     * profile's config.yaml text — a port the core may never have
     * bound (load failed, listener taken, config since edited) —
     * and dialing it could hand the subscription URL to a foreign
     * local listener. No override port is an error, not a reason
     * to guess or go direct.
     */
    private fun resolveMixedPort(context: Context): Pair<Int, String?> {
        val session = Clash.queryOverride(Clash.OverrideSlot.Session)
        val persist = Clash.queryOverride(Clash.OverrideSlot.Persist)

        val auth = (session.authentication ?: persist.authentication)
            ?.firstOrNull { it.isNotBlank() }

        val port = session.mixedPort?.takeIf { it > 0 }
            ?: persist.mixedPort?.takeIf { it > 0 }

        if (port == null || port !in 1..65535) {
            throw IllegalStateException(
                context.getString(R.string.profile_fetch_no_mixed_port)
            )
        }

        return port to auth
    }

    private fun clearFetchWaiting(context: Context, uuid: UUID) {
        // #111: same lock as the grant cycle — waiting and
        // direct-once are sibling sets written by the same flows.
        synchronized(fetchGrantLock) {
            val store = ServiceStore(context)
            if (uuid.toString() in store.privacyFetchWaitingUuids) {
                store.privacyFetchWaitingUuids =
                    store.privacyFetchWaitingUuids - uuid.toString()
            }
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
                val store = ServiceStore(context)
                val wasActive = store.activeProfile == uuid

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

                // #112: no leftovers pointing at the deleted uuid —
                // its custom rules and their status sidecar, the
                // last-update anchor (#105), and any waiting /
                // direct-once marks (under the #111 lock).
                context.customRulesFile(uuid).delete()
                context.customRulesStatusFile(uuid).delete()
                ProfileReceiver.clearSuccessfulUpdate(context, uuid)
                synchronized(fetchGrantLock) {
                    if (uuid.toString() in store.privacyFetchWaitingUuids) {
                        store.privacyFetchWaitingUuids =
                            store.privacyFetchWaitingUuids - uuid.toString()
                    }
                    if (uuid.toString() in store.privacyFetchDirectOnceUuids) {
                        store.privacyFetchDirectOnceUuids =
                            store.privacyFetchDirectOnceUuids - uuid.toString()
                    }
                }

                // #112: deleting the active profile used to leave
                // activeProfile pointing at a uuid that no longer
                // exists, so the next connect failed with "no
                // profile selected" until the user re-picked one.
                // Switch to another imported profile when there is
                // one, otherwise clear it (the profiles page tells
                // the user which happened).
                if (wasActive) {
                    store.activeProfile =
                        ImportedDao().queryAllUUIDs().firstOrNull()
                }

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

    // #71: validates the decrypted link, not the stored column
    // (ciphertext would fail the scheme check as "enc").
    private fun Pending.enforceFieldValid(source: String) {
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
