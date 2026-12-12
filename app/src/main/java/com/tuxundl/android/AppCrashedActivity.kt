package com.tuxundl.android

import com.tuxundl.android.common.compat.versionCodeCompat
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.design.AppCrashedDesign
import com.tuxundl.android.log.SystemLogcat
import com.tuxundl.android.ui.attachOverscrollHaptic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class AppCrashedActivity : BaseActivity<AppCrashedDesign>() {
    override suspend fun main() {
        val design = AppCrashedDesign(this)

        setContentDesign(design)

        // Scroll edge tick (1.7.39) on the view-based scroll root.
        findViewById<android.view.View>(
            com.tuxundl.android.design.R.id.scroll_root,
        )?.attachOverscrollHaptic()

        val packageInfo = withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0)
        }

        Log.i("App version: versionName = ${packageInfo.versionName} versionCode = ${packageInfo.versionCodeCompat}")

        val logs = withContext(Dispatchers.IO) {
            SystemLogcat.dumpCrash()
        }

        design.setAppLogs(logs)

        while (isActive) {
            events.receive()
        }
    }
}