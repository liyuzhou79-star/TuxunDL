package com.tuxundl.android

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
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
        extractGeoFiles()

        Log.d("Process $processName started")

        if (processName == packageName) {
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
     * 1.7.15 startup guard: this is the only unprotected throw site
     * in Application.onCreate, and a failure here used to kill the
     * process before any activity existed. Now a failure is recorded
     * (kind startup-guard, with the file being copied when it failed)
     * and parked in [CrashLog.geoCopyFailure] for MainActivity to
     * show once, and onCreate keeps running. This is hardening, not
     * a fix for the 1.7.13 crash — its cause is still undiagnosed.
     * The catch is deliberately Throwable and deliberately only here.
     */
    private fun extractGeoFiles() {
        var currentFile = ""
        try {
            clashDir.mkdirs()

            val updateDate = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
            currentFile = "geoip.metadb"
            val geoipFile = File(clashDir, "geoip.metadb")
            if (geoipFile.exists() && geoipFile.lastModified() < updateDate) {
                geoipFile.delete()
            }
            if (!geoipFile.exists()) {
                FileOutputStream(geoipFile).use {
                    assets.open("geoip.metadb").copyTo(it)
                }
            }

            currentFile = "geosite.dat"
            val geositeFile = File(clashDir, "geosite.dat")
            if (geositeFile.exists() && geositeFile.lastModified() < updateDate) {
                geositeFile.delete()
            }
            if (!geositeFile.exists()) {
                FileOutputStream(geositeFile).use {
                    assets.open("geosite.dat").copyTo(it)
                }
            }

            currentFile = "ASN.mmdb"
            val asnFile = File(clashDir, "ASN.mmdb")
            if (asnFile.exists() && asnFile.lastModified() < updateDate) {
                asnFile.delete()
            }
            if (!asnFile.exists()) {
                FileOutputStream(asnFile).use {
                    assets.open("ASN.mmdb").copyTo(it)
                }
            }

            currentFile = "BundleMRS.7z"
            val bundleMRSFile = File(clashDir, "BundleMRS.7z")
            if (bundleMRSFile.exists() && bundleMRSFile.lastModified() < updateDate) {
                bundleMRSFile.delete()
            }
            if (!bundleMRSFile.exists()) {
                FileOutputStream(bundleMRSFile).use {
                    assets.open("BundleMRS.7z").copyTo(it)
                }
            }
        } catch (t: Throwable) {
            CrashLog.writeGuard(this, step = "extractGeoFiles", error = t, file = currentFile)
            CrashLog.geoCopyFailure = t
        }
    }

    fun finalize() {
        Global.destroy()
    }
}
