package com.tuxundl.android.service.clash.module

import android.app.Service
import android.content.Intent
import android.content.pm.PackageInfo
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.core.Clash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

class AppListCacheModule(service: Service) : Module<Unit>(service) {
    private fun PackageInfo.uniqueUidName(): String =
        if (sharedUserId?.isNotBlank() == true) sharedUserId!! else packageName

    private fun reload() {
        val packages = service.packageManager.getInstalledPackages(0)
            .filter { it.applicationInfo != null }
            .groupBy { it.uniqueUidName() }
            .map { (_, v) ->
                val info = v[0]

                if (v.size == 1) {
                    // Force use package name if only one app in a single sharedUid group
                    // Example: firefox

                    info.applicationInfo!!.uid to info.packageName
                } else {
                    info.applicationInfo!!.uid to info.uniqueUidName()
                }
            }

        Clash.notifyInstalledAppsChanged(packages)

        Log.d("Installed ${packages.size} packages cached")
    }

    /**
     * #39: a failed reload (package manager hiccup, JNI error) used
     * to kill this module, so the UID table never refreshed again.
     * Log it, wait briefly, and retry once; a second failure is
     * logged and the next install/uninstall broadcast tries again.
     */
    private suspend fun reloadWithRetry() {
        try {
            reload()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("App list reload failed, retrying once: $e", e)
            delay(TimeUnit.SECONDS.toMillis(3))
            try {
                reload()
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                Log.w("App list reload retry failed: $e2", e2)
            }
        }
    }

    override suspend fun run() {
        val packageChanged = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }

        reloadWithRetry()

        while (true) {
            packageChanged.receive()

            // #39: refresh within a second of the broadcast (the old
            // code waited 10 s, so PROCESS-NAME/UID rules missed a
            // just-installed app). Bursts (install + update + remove)
            // are debounced: keep draining for up to 800 ms total,
            // then reload once.
            val deadline = System.currentTimeMillis() + 800
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                withTimeoutOrNull(remaining) { packageChanged.receive() }
                    ?: break
            }

            reloadWithRetry()
        }
    }
}