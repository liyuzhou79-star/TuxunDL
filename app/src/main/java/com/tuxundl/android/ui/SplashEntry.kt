package com.tuxundl.android.ui

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import com.tuxundl.android.common.compat.isLightNavigationBarCompat
import com.tuxundl.android.common.util.SplashTaskMarker
import com.tuxundl.android.common.compat.isLightStatusBarsCompat
import com.tuxundl.android.design.model.AnimationStyle
import com.tuxundl.android.design.util.resolveThemedBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Cold-start entry animation: the launcher icon assembles itself on a
 * fixed deep-blue field (white bar pops in, cyan stem spears down
 * through it, the bar squashes, everything settles into the icon).
 * Design card: docs/design/splash-entry.md. The overlay sits on top
 * of the main content, which composes and loads underneath in the
 * same frame; nothing waits for the animation.
 */

/** Fixed brand colours, independent of theme and palette. */
private val SplashBackground = Color(0xFF2A2666)
private val SplashStem = Color(0xFF6EE7F0)
private val SplashBar = Color(0xFFFFFFFF)

/** Motion timeline ends here (seconds); the fade runs to 1.40s. */
private const val SPLASH_MOTION_SECONDS = 1.22f
private const val SPLASH_FADE_MILLIS = 180
private const val SPLASH_SKIP_FADE_MILLIS = 150
private const val SPLASH_REDUCED_HOLD_MILLIS = 350L

/**
 * Play decision for the entry animation (design card section six).
 * Plays on the first entry of a fresh process (cold start), and
 * again after the user swiped the task away from recents — that
 * leaves a persistent marker via Service.onTaskRemoved, consumed
 * here exactly once. Plain background returns (task untouched, no
 * marker, latch already claimed), configuration-change recreations
 * and app-lock unlocks never replay it. No heuristics: without the
 * platform callback there is no marker and no replay.
 */
object SplashEntryGate {
    private var claimed = false

    @Synchronized
    fun claim(context: Context): Boolean {
        val taskRemoved =
            SplashTaskMarker.consumeTaskRemoved(context)
        val play = !claimed || taskRemoved
        claimed = true
        return play
    }
}

/**
 * Temporarily paints the status/navigation bars the splash colour
 * with light icons, then restores whatever BaseActivity's day/night
 * pass had set. Colours apply immediately; the light-icon flags go
 * through decorView.post because the insets controller only exists
 * once the decor is attached.
 */
class SplashEntryBars(activity: Activity) {
    private val window = activity.window
    private val oldStatusBarColor = window.statusBarColor
    private val oldNavigationBarColor = window.navigationBarColor
    private val oldLightStatusBars =
        if (Build.VERSION.SDK_INT >= 23) {
            activity.resolveThemedBoolean(
                android.R.attr.windowLightStatusBar,
            )
        } else {
            false
        }
    private val oldLightNavigationBars =
        if (Build.VERSION.SDK_INT >= 27) {
            activity.resolveThemedBoolean(
                android.R.attr.windowLightNavigationBar,
            )
        } else {
            false
        }
    private var restored = false

    init {
        val splash = 0xFF2A2666.toInt()
        window.statusBarColor = splash
        window.navigationBarColor = splash
        window.decorView.post {
            if (!restored) {
                if (Build.VERSION.SDK_INT >= 23) {
                    window.isLightStatusBarsCompat = false
                }
                if (Build.VERSION.SDK_INT >= 27) {
                    window.isLightNavigationBarCompat = false
                }
            }
        }
    }

    fun restore() {
        if (restored) return
        restored = true
        window.statusBarColor = oldStatusBarColor
        window.navigationBarColor = oldNavigationBarColor
        if (Build.VERSION.SDK_INT >= 23) {
            window.isLightStatusBarsCompat = oldLightStatusBars
        }
        if (Build.VERSION.SDK_INT >= 27) {
            window.isLightNavigationBarCompat = oldLightNavigationBars
        }
    }
}

@Composable
fun SplashEntryOverlay(
    style: AnimationStyle,
    onReveal: () -> Unit,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    val reduced = style == AnimationStyle.Reduced
    val soft = style == AnimationStyle.Soft

    // One master clock in seconds; every segment derives from it so
    // the choreography cannot drift. Reduced starts already settled.
    val time = remember {
        Animatable(if (reduced) SPLASH_MOTION_SECONDS else 0f)
    }
    val fade = remember { Animatable(1f) }
    var skipRequested by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    val sound = remember { SplashEntrySound(context.applicationContext) }

    DisposableEffect(Unit) {
        onDispose { sound.release() }
    }

    suspend fun reveal(fadeMillis: Int) {
        if (revealed) return
        revealed = true
        onReveal()
        sound.stop()
        fade.animateTo(
            targetValue = 0f,
            animationSpec = tween(
                durationMillis = fadeMillis,
                easing = LinearEasing,
            ),
        )
        if (!finished) {
            finished = true
            onFinished()
        }
    }

    LaunchedEffect(Unit) {
        try {
            if (reduced) {
                // Reduced motion: no assembly, no sound, just the
                // finished mark for a beat, then fade.
                delay(SPLASH_REDUCED_HOLD_MILLIS)
            } else {
                sound.startIfAllowed()
                time.animateTo(
                    targetValue = SPLASH_MOTION_SECONDS,
                    animationSpec = tween(
                        durationMillis =
                            (SPLASH_MOTION_SECONDS * 1000).toInt(),
                        easing = LinearEasing,
                    ),
                )
            }
            reveal(SPLASH_FADE_MILLIS)
        } catch (e: CancellationException) {
            throw e
        }
    }

    LaunchedEffect(skipRequested) {
        if (skipRequested) {
            // Cancels the master clock; the main effect ends via
            // CancellationException and this effect runs the reveal.
            time.stop()
            reveal(SPLASH_SKIP_FADE_MILLIS)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .alpha(fade.value)
            .pointerInput(Unit) {
                detectTapGestures { skipRequested = true }
            },
    ) {
        // Safe area inside system bars and the display cutout, so
        // the mark is never hidden under a notch/punch-hole or a
        // curved edge; the background still fills the whole canvas
        // and the bars themselves are painted the same colour.
        val density = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val safeInsets = WindowInsets.systemBars
            .union(WindowInsets.displayCutout)
        val safeLeft = safeInsets.getLeft(density, layoutDirection)
        val safeTop = safeInsets.getTop(density)
        val safeRightInset =
            safeInsets.getRight(density, layoutDirection)
        val safeBottomInset = safeInsets.getBottom(density)

        Canvas(modifier = Modifier.fillMaxSize()) {
            val t = time.value
            val width = size.width
            val height = size.height
            drawRect(color = SplashBackground)

            // Icon box: 64% of the safe width (preview: 460 of
            // 720), capped by safe height (landscape, split-screen)
            // and by an absolute size so tablets/foldables do not
            // get a giant mark. Proportions inside the box are
            // fixed, so the capsules keep the icon's shape at any
            // resolution or density.
            val safeWidth = (width - safeLeft - safeRightInset)
                .coerceAtLeast(1f)
            val safeHeight = (height - safeTop - safeBottomInset)
                .coerceAtLeast(1f)
            val box = min(
                min(safeWidth * 0.64f, safeHeight * 0.62f),
                340.dp.toPx(),
            )
            val centerX = safeLeft + safeWidth / 2f
            val boxTop = (safeTop + safeHeight / 2f - box / 2f -
                safeHeight * 0.03125f)
                .coerceIn(
                    safeTop.toFloat(),
                    (safeTop + safeHeight - box)
                        .coerceAtLeast(safeTop.toFloat()),
                )
            val amplitude = if (soft) 0.5f else 1f

            // Cyan stem: spears down in one continuous motion,
            // fast through the middle, easing into the landing.
            if (t >= 0.40f) {
                val stemWidth = box * 0.177f
                val stemHeight = box * 0.75f
                val stemTopFinal = boxTop + box * 0.125f
                val stemTopStart = stemTopFinal - box * 1.3913f
                val move = ((t - 0.40f) / 0.45f).coerceIn(0f, 1f)
                val eased = move * move * (3f - 2f * move)
                val stemTop =
                    stemTopStart + (stemTopFinal - stemTopStart) * eased
                val squash = if (t >= 0.85f) {
                    val dt = (t - 0.85f).toDouble()
                    (exp(-dt * 10.0) * sin(dt * 26.0) * 0.04)
                        .toFloat() * amplitude
                } else {
                    0f
                }
                val drawWidth = stemWidth * (1f + squash * 0.55f)
                val drawHeight = stemHeight * (1f - squash)
                val drawTop = stemTop + (stemHeight - drawHeight) / 2f
                drawRoundRect(
                    color = SplashStem,
                    topLeft = Offset(centerX - drawWidth / 2f, drawTop),
                    size = Size(drawWidth, drawHeight),
                    cornerRadius = CornerRadius(
                        drawWidth / 2f,
                        drawWidth / 2f,
                    ),
                )
            }

            // White bar: pops in with an ease-out-back overshoot,
            // then squashes wider/thinner as the stem pierces it.
            val barProgress = ((t - 0.08f) / 0.24f).coerceIn(0f, 1f)
            if (barProgress > 0f) {
                val scale = easeOutBack(
                    barProgress,
                    if (soft) 0.9f else 1.70158f,
                )
                val feedback = if (t >= 0.56f && t < 0.82f) {
                    sin(((t - 0.56f) / 0.26f * PI).toFloat()) * amplitude
                } else {
                    0f
                }
                val barWidth = box * 0.70f
                val barHeight = box * 0.17f
                val barTop = boxTop + box * 0.247f
                val drawWidth = barWidth * scale * (1f + feedback * 0.045f)
                val drawHeight = barHeight * scale * (1f - feedback * 0.13f)
                val dip = feedback * box * (6f / 460f)
                val drawTop = barTop + (barHeight - drawHeight) / 2f + dip
                drawRoundRect(
                    color = SplashBar,
                    topLeft = Offset(centerX - drawWidth / 2f, drawTop),
                    size = Size(drawWidth, drawHeight),
                    cornerRadius = CornerRadius(
                        drawHeight / 2f,
                        drawHeight / 2f,
                    ),
                )
            }
        }
    }
}

private fun easeOutBack(t: Float, strength: Float): Float {
    val u = t - 1f
    return 1f + (strength + 1f) * u * u * u + strength * u * u
}

/**
 * Two soft synthesized blips (bar landing, stem piercing) baked into
 * one static AudioTrack buffer and played on the media stream, so
 * they follow the media volume and stay silent at volume zero.
 * Silent/vibrate ringer modes skip playback entirely. No permission
 * is involved.
 */
private class SplashEntrySound(private val context: Context) {
    private var track: AudioTrack? = null

    fun startIfAllowed() {
        if (track != null) return
        runCatching {
            val audioManager = context.getSystemService(
                Context.AUDIO_SERVICE,
            ) as? AudioManager ?: return
            if (audioManager.ringerMode !=
                AudioManager.RINGER_MODE_NORMAL
            ) {
                return
            }
            if (audioManager.getStreamVolume(
                    AudioManager.STREAM_MUSIC,
                ) == 0
            ) {
                return
            }
            val sampleRate = 44100
            val frames = (sampleRate * 0.85).toInt()
            val pcm = ShortArray(frames)
            addBlip(pcm, sampleRate, 0.30, 880.0, 0.12, 0.14)
            addBlip(pcm, sampleRate, 0.62, 520.0, 0.16, 0.22)
            val created = createTrack(sampleRate, frames * 2)
            created.write(pcm, 0, frames)
            track = created
            created.play()
        }
    }

    fun stop() {
        runCatching { track?.pause() }
        runCatching { track?.flush() }
    }

    fun release() {
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
    }

    private fun addBlip(
        pcm: ShortArray,
        sampleRate: Int,
        startSeconds: Double,
        frequency: Double,
        durationSeconds: Double,
        amplitude: Double,
    ) {
        val start = (startSeconds * sampleRate).toInt()
        val count = (durationSeconds * sampleRate).toInt()
        for (k in 0 until count) {
            val index = start + k
            if (index >= pcm.size) break
            val envelope = exp(-k / (sampleRate * 0.03))
            val sample = amplitude * envelope *
                sin(2.0 * PI * frequency * k / sampleRate)
            val mixed = pcm[index] / 32767.0 + sample
            pcm[index] = (mixed.coerceIn(-1.0, 1.0) * 32767).toInt()
                .toShort()
        }
    }

    private fun createTrack(sampleRate: Int, bufferBytes: Int): AudioTrack {
        return if (Build.VERSION.SDK_INT >= 23) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_SONIFICATION,
                        )
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
                AudioTrack.MODE_STATIC,
            )
        }
    }
}
