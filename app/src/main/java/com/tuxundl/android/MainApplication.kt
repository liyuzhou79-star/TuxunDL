package com.tuxundl.android

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.Process
import com.tuxundl.android.common.Global
import com.tuxundl.android.common.compat.currentProcessName
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.log.CrashLog
import com.tuxundl.android.remote.Remote
import com.tuxundl.android.service.util.sendServiceRecreated
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.util.PrivacyCleanup
import com.tuxundl.android.util.TrafficSampler
import com.tuxundl.android.util.clashDir
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

@Suppress("unused")
class MainApplication : Application() {

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base?.let { applyAppLanguage(it) })

        // 1.7.15 diagnostics: install the crash handler first, before
        // Global.init — anything init throws must already be caught.
        CrashLog.install(this)

        Global.init(this)
    }

    /**
     * Same in-app language wrap as [BaseActivity.applyAppLanguage]:
     * the Application (and therefore the foreground service and its
     * notification strings) reads resources through this context, so
     * without the wrap the notification bar follows the system
     * language instead of the language picked inside the app.
     */
    private fun applyAppLanguage(base: Context): Context {
        val tag = UiStore(base).appLanguage

        if (tag.isEmpty()) return base

        val locale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocales(LocaleList(locale))
        }

        return base.createConfigurationContext(config)
    }

    override fun onCreate() {
        super.onCreate()

        val processName = currentProcessName

        Log.d("Process $processName started")

        if (processName == packageName) {
            // 1.7.44 perf A11: extract the Geo assets in the UI
            // process only. Both processes used to run the same
            // copy check (and, after an upgrade, the same ~15 MB
            // copy) racing each other. The UI process is the one
            // every normal flow opens first — including the
            // first-ever connect — so the files are in place
            // before the tunnel process needs them, exactly as
            // before; a headless tile/boot start after an upgrade
            // now uses the previous Geo files until the app is
            // next opened, instead of re-copying them itself.
            extractGeoFiles()
            Remote.launch()
            AppLockManager.attach(this)
            // The UI process only mirrors the sampler's shared
            // files into the home UI state (1.6.1).
            // 1.7.15 startup guard: a sampler that fails to start
            // must not kill the process — record it and keep going;
            // the UI degrades to its empty traffic state.
            try {
                TrafficSampler.init(this)
            } catch (t: Throwable) {
                CrashLog.writeGuard(this, step = "TrafficSampler.init", error = t)
            }
            // Log retention sweep (1.7.24): UI process only, off the
            // main thread, internally throttled to one check a day.
            Thread {
                runCatching { PrivacyCleanup.runRetentionCleanupIfDue(this) }
            }.start()
        } else {
            sendServiceRecreated()
            // Traffic sampling runs in the tunnel's own process
            // (1.6.1; application scope since 1.5.3): it follows
            // the tunnel, not any activity, visibility — or the UI
            // process being alive at all.
            try {
                TrafficSampler.init(this)
            } catch (t: Throwable) {
                CrashLog.writeGuard(this, step = "TrafficSampler.init", error = t)
            }
        }
    }

    /**
     * 1.7.15 startup guard, 1.7.29 #82: copying the four Geo assets
     * used to run synchronously on the main thread in onCreate
     * (first-install / post-upgrade jank), and a copy that died
     * halfway left a truncated file whose fresh mtime made every
     * later launch skip re-copying it — a permanently broken Geo
     * file. Now the copy runs on a background thread, each file is
     * written to a per-process temp file first, size-checked, and
     * only then renamed over the target; a failure deletes the
     * temp file and leaves any previous target untouched, so the
     * next launch retries. Failures are recorded (kind
     * startup-guard, with the file being copied) and parked in
     * [CrashLog.geoCopyFailure] for MainActivity to show once.
     * The catch is deliberately Throwable and deliberately only here.
     */
    private fun extractGeoFiles() {
        Thread {
            var currentFile = ""
            try {
                clashDir.mkdirs()

                val updateDate =
                    packageManager.getPackageInfo(packageName, 0).lastUpdateTime
                for (name in listOf(
                    "geoip.metadb",
                    "geosite.dat",
                    "ASN.mmdb",
                    "BundleMRS.7z",
                )) {
                    currentFile = name
                    extractGeoFile(name, updateDate)
                }
            } catch (t: Throwable) {
                CrashLog.writeGuard(
                    this,
                    step = "extractGeoFiles",
                    error = t,
                    file = currentFile,
                )
                CrashLog.geoCopyFailure = t
            }
        }.start()
    }

    /**
     * Copy one Geo asset to [clashDir] via a temp file + rename
     * (#82). A target that already exists, is non-empty and is not
     * older than the last app update is left alone. The temp name
     * carries the pid so the UI and :background processes extracting
     * at the same time never write into each other's temp file;
     * the rename itself replaces the target in one step.
     */
    private fun extractGeoFile(name: String, updateDate: Long) {
        val target = File(clashDir, name)
        if (target.exists() && target.length() > 0L &&
            target.lastModified() >= updateDate
        ) {
            return
        }

        val temp = File(clashDir, ".$name.tmp-${Process.myPid()}")
        try {
            temp.delete()
            val copied = assets.open(name).use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output)
                }
            }
            if (copied <= 0L || temp.length() != copied) {
                throw IllegalStateException(
                    "Geo copy size mismatch for $name: " +
                        "copied=$copied file=${temp.length()}",
                )
            }
            if (!temp.renameTo(target)) {
                throw IllegalStateException("Geo rename failed for $name")
            }
        } catch (t: Throwable) {
            // Never leave a partial temp behind; the previous target
            // (if any) stays as it was and the next launch retries.
            temp.delete()
            throw t
        }
    }

    fun finalize() {
        Global.destroy()
    }
}
