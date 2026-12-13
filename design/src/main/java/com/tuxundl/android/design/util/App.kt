package com.tuxundl.android.design.util

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.LruCache
import com.tuxundl.android.common.compat.foreground
import com.tuxundl.android.design.model.AppInfo

fun PackageInfo.toAppInfo(pm: PackageManager): AppInfo {
    return AppInfo(
        packageName = packageName,
        label = applicationInfo!!.loadLabel(pm).toString(),
        installTime = firstInstallTime,
        updateDate = lastUpdateTime,
    )
}

/**
 * Bounded icon cache for the access-control list. Icons load lazily
 * per visible row instead of all at list-build time; at most
 * [MAX_ENTRIES] Drawables stay resident however many apps are
 * installed. The cache is process-wide so re-entering the page (or
 * the search dialog) reuses the icons already on screen.
 */
object AppIconCache {
    private const val MAX_ENTRIES = 64

    private val cache = LruCache<String, Drawable>(MAX_ENTRIES)

    /** Cached icon only, never loads. */
    fun peek(packageName: String): Drawable? = cache.get(packageName)

    /**
     * Cached icon, loading (and caching) it on a miss. Does
     * PackageManager IPC/disk work on a miss — call off the main
     * thread where the caller can. Null when the package is gone.
     */
    fun load(pm: PackageManager, packageName: String): Drawable? {
        cache.get(packageName)?.let { return it }

        val icon = try {
            pm.getApplicationInfo(packageName, 0).loadIcon(pm).foreground()
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }

        cache.put(packageName, icon)
        return icon
    }
}
