package com.tuxundl.android.service.clash.module

import android.app.Service
import android.content.Intent
import com.tuxundl.android.core.Clash
import java.util.*

class TimeZoneModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        val timeZones = receiveBroadcast {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }

        while (true) {
            val timeZone = TimeZone.getDefault()

            // #115: getOffset(now) includes DST; rawOffset is off by
            // an hour in daylight-saving regions.
            Clash.notifyTimeZoneChanged(
                timeZone.id,
                timeZone.getOffset(System.currentTimeMillis()) / 1000
            )

            timeZones.receive()
        }
    }
}