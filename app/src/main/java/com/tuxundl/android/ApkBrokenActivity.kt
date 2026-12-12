package com.tuxundl.android

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.tuxundl.android.design.ApkBrokenDesign
import com.tuxundl.android.ui.attachOverscrollHaptic
import kotlinx.coroutines.isActive

class ApkBrokenActivity : BaseActivity<ApkBrokenDesign>() {
    override suspend fun main() {
        val design = ApkBrokenDesign(this)

        setContentDesign(design)

        // Scroll edge tick (1.7.39) on the view-based scroll root.
        findViewById<android.view.View>(
            com.tuxundl.android.design.R.id.scroll_root,
        )?.attachOverscrollHaptic()

        while (isActive) {
            val req = design.requests.receive()

            // #148: no browser on the device must not crash here.
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW).setData(Uri.parse(req.url)),
                )
            }.onFailure {
                Toast.makeText(
                    this@ApkBrokenActivity,
                    R.string.no_browser_available,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}