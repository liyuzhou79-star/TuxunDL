package com.tuxundl.android.service.clash.module

import android.app.Service
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.core.Clash
import com.tuxundl.android.service.StatusProvider
import com.tuxundl.android.service.data.AgeKeyStore
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.data.SelectionDao
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.InjectResult
import com.tuxundl.android.service.util.ageKeyLock
import com.tuxundl.android.service.util.extractCnDirectAssets
import com.tuxundl.android.service.util.importedDir
import com.tuxundl.android.service.util.injectCnDirectRules
import com.tuxundl.android.service.util.injectCustomDns
import com.tuxundl.android.service.util.injectCustomRules
import com.tuxundl.android.service.util.profileFilesLock
import com.tuxundl.android.service.util.restoreProfileDirIfNeeded
import com.tuxundl.android.service.util.scrubUrl
import com.tuxundl.android.service.util.sendProfileLoadFailed
import com.tuxundl.android.service.util.sendProfileLoaded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.*

class ConfigurationModule(service: Service) : Module<ConfigurationModule.ConfigEvent>(service) {
    /**
     * Configuration load outcome, consumed by the service runtime loop.
     *
     * [Loaded] is sent on every successful load (first and reloads); the
     * loop sends the "started" broadcast only on the first one (#8).
     * [LoadFailed] is only sent when the FIRST load fails — the service
     * then stops with the reason. A reload failure never produces an
     * event: the old config keeps running and the user is told via the
     * load-failed broadcast instead (#7).
     */
    sealed interface ConfigEvent {
        data object Loaded : ConfigEvent
        data class LoadFailed(val message: String) : ConfigEvent
    }

    override val critical: Boolean = true

    private val store = ServiceStore(service)
    private val reload = Channel<Unit>(Channel.CONFLATED)

    override suspend fun run() {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        var loaded: UUID? = null

        reload.trySend(Unit)

        while (true) {
            var badBroadcast = false
            var overrideChanged = false

            var changed: UUID? = select {
                broadcasts.onReceive {
                    if (it.action == Intents.ACTION_PROFILE_CHANGED) {
                        // #32: parse inside runCatching — a missing or
                        // malformed UUID must be ignored, not kill this
                        // critical module (and with it the service).
                        val parsed = runCatching {
                            UUID.fromString(it.getStringExtra(Intents.EXTRA_UUID))
                        }.getOrNull()

                        if (parsed == null) {
                            Log.w("Ignoring profile-changed broadcast with bad UUID")
                            badBroadcast = true
                        }

                        parsed
                    } else {
                        overrideChanged = true
                        null
                    }
                }
                reload.onReceive {
                    null
                }
            }

            if (badBroadcast)
                continue

            if (overrideChanged) {
                // #41 debounce: toggling several override switches
                // in a row used to queue one full reload (inject +
                // Clash.load + re-apply selections) per broadcast.
                // Coalesce everything that arrives inside a 400ms
                // window into the single load below; a profile
                // change inside the window is kept, not dropped,
                // and a bad-UUID one is ignored like above (#32).
                val deadline = System.currentTimeMillis() + OVERRIDE_DEBOUNCE_MS
                while (true) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break

                    val intent = withTimeoutOrNull(remaining) {
                        broadcasts.receive()
                    } ?: break

                    if (intent.action == Intents.ACTION_PROFILE_CHANGED) {
                        changed = runCatching {
                            UUID.fromString(intent.getStringExtra(Intents.EXTRA_UUID))
                        }.getOrNull() ?: changed
                    }
                }
            }

            try {
                val current = store.activeProfile
                    ?: throw NullPointerException("No profile selected")

                if (current == loaded && changed != null && changed != loaded)
                    continue

                val active = ImportedDao().queryByUUID(current)
                    ?: throw NullPointerException("No profile selected")

                // Inject + load under the shared profile-files
                // lock (#6): ProfileProcessor swaps imported/<uuid>
                // under the same lock, so this load can never read
                // a half-copied profile and a swap can never land
                // mid-parse.
                profileFilesLock.withLock {
                    // #31: the Age key is a Go global; hold
                    // ageKeyLock from setAgeSecretKey until the
                    // load that decrypts with it has finished
                    // (timeout invalidate included), so a
                    // concurrent subscription update cannot swap
                    // the key mid-parse. Lock order:
                    // profileFilesLock -> ageKeyLock.
                    ageKeyLock.withLock {
                        // #21: active is a raw Imported row, NOT a Profile from
                        // resolveProfile() — its ageSecretKey column is NULL
                        // after migration, so the key must be read from the
                        // encrypted store by UUID. (The design card's "no
                        // change needed here" assumed resolveProfile output;
                        // the code reads the DAO row directly.) Room value is
                        // only the pre-migration / API 21-22 fallback.
                        Clash.setAgeSecretKey(
                            (AgeKeyStore.get(service, active.uuid) ?: active.ageSecretKey)
                                ?.takeIf { it.isNotBlank() }
                        )

                        val profileDir = service.importedDir.resolve(active.uuid.toString())

                        // Recover a profile swap interrupted by process
                        // death before reading anything (#6).
                        restoreProfileDirIfNeeded(service.importedDir, active.uuid)

                        // Splice the user's custom routing rules into config.yaml
                        // before the core reads it (no-op when there are none).
                        // 1.7.11 #13: a hard injection failure fails the load
                        // through the existing machinery below — first load stops
                        // the service with the reason, a reload keeps the old
                        // config running and toasts. A soft skip never throws.
                        val rulesResult = injectCustomRules(service, profileDir, active.uuid)
                        if (rulesResult is InjectResult.Failed) {
                            throw IllegalStateException(rulesResult.reason)
                        }

                        // Same for the custom DNS override: independent section,
                        // applied right after the rules, still before Clash.load.
                        val dnsResult = injectCustomDns(service, profileDir)
                        if (dnsResult is InjectResult.Failed) {
                            throw IllegalStateException(dnsResult.reason)
                        }

                        // Built-in CN direct routing (1.7.25): extract the
                        // bundled rule sets, then splice the direct block
                        // after the custom rules and before the
                        // subscription's own. Fail-soft by design — trouble
                        // here skips the group, it never blocks the load.
                        val cnAssetsReady = extractCnDirectAssets(service, profileDir)
                        injectCnDirectRules(service, profileDir, cnAssetsReady)

                        // No timeout before: a lost Go callback hung the load
                        // forever. 30 seconds, then this counts as a load
                        // failure like any other (#7). On timeout the Go
                        // load is invalidated (#3): its goroutine cannot be
                        // cancelled, but its generation is now stale, so
                        // when it eventually finishes it discards the result
                        // instead of applying it over whatever runs then.
                        // The running config is untouched, so a reload
                        // timeout keeps the previous config (#7 semantics).
                        val loadResult = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                            Clash.load(profileDir).await()
                        }
                        if (loadResult == null) {
                            Clash.invalidateLoad()
                            throw IllegalStateException("Profile load timed out after 30 seconds")
                        }
                    }
                }

                // Only a successful load counts: on a reload failure
                // [loaded] must stay on the old config so the next
                // change retries instead of skipping it (#7).
                loaded = current

                val remove = SelectionDao().querySelections(active.uuid)
                    .filterNot { Clash.patchSelector(it.proxy, it.selected) }
                    .map { it.proxy }

                SelectionDao().removeSelections(active.uuid, remove)

                StatusProvider.currentProfile = active.name

                service.sendProfileLoaded(current)

                Log.d("Profile ${active.name} loaded")

                enqueueEvent(ConfigEvent.Loaded)
            } catch (e: CancellationException) {
                // Genuine cancellation (service stopping) is not a load
                // failure and must propagate.
                throw e
            } catch (e: Exception) {
                // #12 (beyond the design card's two scrubber points:
                // this reason also reaches the user — first-load
                // failure via sendClashStopped -> toast, reload failure
                // via sendProfileLoadFailed -> toast — and a config
                // load error can name a remote provider URL, so scrub
                // it once here instead of trusting the raw message).
                val reason = scrubUrl(service, e.message ?: "Unknown")

                if (loaded == null) {
                    // First load failed: nothing to fall back to, the
                    // service stops and the reason reaches the user.
                    return enqueueEvent(ConfigEvent.LoadFailed(reason))
                }

                // Reload failed: keep the old config running, tell the
                // user this change did not take effect, and wait for the
                // next change instead of killing the service (#7).
                Log.e("Profile reload failed, keeping previous config: $reason", e)

                service.sendProfileLoadFailed(reason)
            }
        }
    }

    companion object {
        private const val LOAD_TIMEOUT_MS = 30_000L
    
        /** Override-changed coalescing window (#41). */
        private const val OVERRIDE_DEBOUNCE_MS = 400L
    }
}
