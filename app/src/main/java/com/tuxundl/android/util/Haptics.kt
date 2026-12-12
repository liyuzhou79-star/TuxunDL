package com.tuxundl.android.util

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import com.tuxundl.android.design.store.UiStore

/**
 * Haptic feedback for key actions (1.2.5): a short tap when a node is
 * picked, a double buzz when the core connects, one longer buzz when
 * it disconnects. Strength is user-tunable in settings
 * (0 light / 1 medium / 2 strong); the switch there turns it all off.
 */
object Haptics {

    enum class Kind { Tap, Success, Disconnect }

    /** Strength index meaning "use the stored custom amplitude" (1.4.0). */
    const val CUSTOM_STRENGTH = 3

    private fun amplitude(strength: Int): Int = when (strength) {
        0 -> 70
        2 -> 255
        else -> 140
    }

    private fun timings(kind: Kind): LongArray = when (kind) {
        Kind.Tap -> longArrayOf(0, 30)
        Kind.Success -> longArrayOf(0, 40, 60, 40)
        Kind.Disconnect -> longArrayOf(0, 90)
    }

    /** Buzz with the user's stored settings; no-op when disabled. */
    fun buzz(context: Context, store: UiStore, kind: Kind) {
        if (!store.hapticsEnabled) return

        val amp = if (store.hapticsStrength == CUSTOM_STRENGTH) {
            // #238: a restored/corrupt preference can hold an
            // out-of-range value; createWaveform throws on
            // amplitudes outside 0..255.
            store.hapticsCustomAmplitude.coerceIn(1, 255)
        } else {
            amplitude(store.hapticsStrength)
        }

        vibrate(context, amp, kind)
    }

    /** Buzz at an explicit strength (the settings preview uses this). */
    fun buzz(context: Context, strength: Int, kind: Kind) {
        vibrate(context, amplitude(strength), kind)
    }

    /**
     * Light tick for hitting a scroll edge (1.7.39), CLOCK_TICK
     * class: one short pulse well below [Kind.Tap], scaled by
     * the stored strength so the settings slider still means
     * something, and silent when either the in-app switch or
     * the system touch-haptics setting is off. A minimum
     * interval keeps nested containers (inner list + outer
     * page) from double-ticking in one gesture and a fast
     * bounce between edges from turning into a string of ticks.
     * Main thread only, like every scroll callback feeding it.
     */
    fun buzzEdge(context: Context, store: UiStore) {
        if (!store.hapticsEnabled) return
        if (!systemHapticsEnabled(context)) return

        val now = SystemClock.uptimeMillis()
        if (now - lastEdgeBuzzAt < EDGE_MIN_INTERVAL_MS) return
        lastEdgeBuzzAt = now

        val amp = when (store.hapticsStrength) {
            0 -> 50
            2 -> 110
            CUSTOM_STRENGTH ->
                (store.hapticsCustomAmplitude * 45 / 100)
                    .coerceIn(25, 120)
            else -> 75
        }
        vibratePulse(context, amp, EDGE_PULSE_MS)
    }

    private var lastEdgeBuzzAt = 0L

    private const val EDGE_MIN_INTERVAL_MS = 280L
    private const val EDGE_PULSE_MS = 15L

    private fun systemHapticsEnabled(context: Context): Boolean =
        runCatching {
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1,
            ) != 0
        }.getOrDefault(true)

    /** Buzz at an explicit amplitude, 1..255 (custom slider preview, 1.4.0). */
    fun buzzAmplitude(context: Context, amplitude: Int, kind: Kind) {
        vibrate(context, amplitude.coerceIn(1, 255), kind)
    }

    private fun vibratePulse(context: Context, amp: Int, durationMs: Long) {
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE)
            as? Vibrator ?: return
        if (!vibrator.hasVibrator()) return

        // #238: never let a bad amplitude (or a vendor vibrator
        // quirk) crash a scroll callback.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(
                        durationMs,
                        amp.coerceIn(1, 255),
                    ),
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }

    private fun vibrate(context: Context, amp: Int, kind: Kind) {
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE)
            as? Vibrator ?: return
        if (!vibrator.hasVibrator()) return

        val pattern = timings(kind)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val amplitudes = IntArray(pattern.size) { index ->
                    if (index % 2 == 0) 0 else amp.coerceIn(1, 255)
                }
                vibrator.vibrate(
                    VibrationEffect.createWaveform(pattern, amplitudes, -1),
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        }
    }
}
