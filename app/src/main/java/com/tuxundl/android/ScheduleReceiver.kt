package com.tuxundl.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tuxundl.android.util.ProxyScheduler

/**
 * Entry point for the 1.5.4 proxy schedule: alarm events fired by
 * [ProxyScheduler]'s single armed alarm land here, and boot /
 * package-replaced / clock-change broadcasts re-arm and reconcile
 * the schedule (alarms do not survive a reboot, and wall-clock
 * events shift when the user changes the time or time zone).
 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ProxyScheduler.ACTION_EVENT -> {
                val kind = intent.getStringExtra(ProxyScheduler.EXTRA_KIND) ?: return

                // #190: re-arm the next alarm synchronously, before
                // any long work. The event work may wait up to 20 s
                // on the clash bind — past the ~10 s goAsync budget
                // — and if the process is killed there, the alarm
                // chain must already be armed for the next event.
                // handleEventAsync additionally caps how long the
                // goAsync hold itself is kept.
                runCatching { ProxyScheduler.reschedule(context) }

                val pending = goAsync()

                ProxyScheduler.handleEventAsync(context, kind) { pending.finish() }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                // #190: same re-arm-first discipline as above.
                runCatching { ProxyScheduler.reschedule(context) }

                val pending = goAsync()

                ProxyScheduler.handleRealignAsync(context) { pending.finish() }
            }
        }
    }
}
