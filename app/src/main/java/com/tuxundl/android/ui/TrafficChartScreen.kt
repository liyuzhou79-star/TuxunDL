package com.tuxundl.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tuxundl.android.MorePrivacyActivity
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.design.util.toBytesString
import com.tuxundl.android.util.ConnectionState
import com.tuxundl.android.util.HealthKind
import com.tuxundl.android.util.HealthSegment
import com.tuxundl.android.util.Haptics
import com.tuxundl.android.util.TrafficPoint
import com.tuxundl.android.util.TrafficSampler
import com.tuxundl.android.util.analyzeHealth
import com.tuxundl.android.util.averageDelayIn
import com.tuxundl.android.util.connectionStateAt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.tuxundl.android.design.R as DesignR

/** The five chart windows (1.4.0), shortest first. */
internal val TRAFFIC_WINDOW_MS =
    listOf(120_000L, 600_000L, 1_800_000L, 3_600_000L, 7_200_000L)

internal val TRAFFIC_WINDOW_LABEL_RES = listOf(
    R.string.traffic_win_2m,
    R.string.traffic_win_10m,
    R.string.traffic_win_30m,
    R.string.traffic_win_1h,
    R.string.traffic_win_2h,
)

internal val TRAFFIC_WINDOW_CAPTION_RES = listOf(
    R.string.traffic_last_2_min,
    R.string.traffic_last_10_min,
    R.string.traffic_last_30_min,
    R.string.traffic_last_1_hour,
    R.string.traffic_last_2_hours,
)

/** Closest the fullscreen chart can zoom in. */
private const val MIN_VIEW_SPAN_MS = 10_000L

/**
 * 1.7.8, item 2: the segment log-closest to a span — the highlight
 * during a pinch, and the snap target when the fingers lift.
 */
private fun nearestWindowIndex(spanMs: Long): Int =
    TRAFFIC_WINDOW_MS.indices.minByOrNull { index ->
        abs(ln(spanMs.toDouble() / TRAFFIC_WINDOW_MS[index]))
    } ?: 0

/** Chart colours for the health overlays (the poor yellow matches the delay tiers). */
private val PoorFill = Color(0xFFEAB308)
private val OutageRed = Color(0xFFEF5350)
private val OkGreen = Color(0xFF43A047)
private val PoorText = Color(0xFFF9A825)

/** Stall dot blue (1.7.8, item 5): set apart from the download purple. */
private val StallBlue = Color(0xFF1E88E5)

/** Unstable orange (1.7.8, item 6): the advanced panel's Unstable colour. */
private val UnstableOrange = Color(0xFFEF6C00)

/**
 * Fullscreen traffic overview + connection analysis (1.4.0).
 *
 * One chart over the tiered 2-hour history: five time windows on a
 * plain segmented row, pinch to zoom, two-finger drag to pan,
 * double-tap to reset, and a one-finger scrub that pins a crosshair
 * to any moment — the card under the chart then shows that moment's
 * up/down rates and what the connection was doing (from the delay
 * probes: OK / struggling / down / no data). Outages are drawn as
 * red lines, struggling stretches as yellow filled regions with a
 * yellow top edge. The summary strip totals the selected window:
 * average delay, total traffic, drop count.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrafficChartDialog(
    state: MainUiState,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val uiStore = remember { UiStore(context) }
    // Do not record traffic history (1.7.24): read once when the
    // chart opens; the history windows then show the dashed
    // empty state below while the 2-minute realtime window keeps
    // working from the live file.
    val noTrafficHistory = remember {
        runCatching {
            ServiceStore(context).privacyNoTrafficHistory
        }.getOrDefault(false)
    }
    val style = animStyle()

    val windowIndex = state.trafficWindowIndex
        .coerceIn(0, TRAFFIC_WINDOW_MS.lastIndex)
    val windowMs = TRAFFIC_WINDOW_MS[windowIndex]
    val points = state.historyPoints
    val probes = state.delayHistory
    val segments = remember(probes) {
        analyzeHealth(probes, System.currentTimeMillis())
    }

    // Delay probes now live in the sampler's file (1.7.8, item 1):
    // the activity no longer probes, so read the persisted probes
    // back when the chart opens — otherwise the in-memory list
    // would stay empty and every moment would read "no data".
    // Stall instants ride the same load (1.7.8, item 5): the sampler
    // persists them, the UI process only reads them.
    var stallTimes by remember { mutableStateOf<List<Long>>(emptyList()) }
    LaunchedEffect(Unit) {
        val loaded = TrafficSampler.readDelayHistory()
        state.delayHistory = loaded
        state.delaySamples = loaded.takeLast(40)
        stallTimes = TrafficSampler.readStallTimes()
    }

    // Viewport: in follow mode the right edge tracks the newest data;
    // any pinch/pan drops out of follow until "back to now" is tapped.
    var follow by remember { mutableStateOf(true) }
    var viewSpanMs by remember { mutableStateOf(windowMs) }
    var viewEndMs by remember { mutableStateOf(0L) }
    var selected by remember { mutableStateOf<TrafficPoint?>(null) }

    // Peak cap (1.5.0): null = automatic (the Y axis tops out at the
    // visible peak); a factor caps the axis at that fraction of the
    // window peak, so one huge spike no longer flattens everything
    // else. Display-only — the recorded data never changes.
    var capFactor by remember { mutableStateOf<Float?>(null) }

    // 1.7.8, item 2: pinch highlight. While pinching, the lit segment
    // is the one log-closest to the live span — a local highlight
    // only, never written to state.trafficWindowIndex (writing it
    // would fire LaunchedEffect(windowIndex) and reset the view
    // mid-pinch). It stays on the nearest segment after the fingers
    // lift (even on a free span) until a segment is tapped or the
    // view is reset, when it clears back to the tapped window.
    var pinchHighlight by remember { mutableStateOf<Int?>(null) }
    val snapJob = remember { mutableStateOf<Job?>(null) }

    val dataEnd = points.lastOrNull()?.endMillis
        ?: System.currentTimeMillis()
    val effectiveEnd = if (follow) dataEnd else viewEndMs
    val viewStart = effectiveEnd - viewSpanMs

    val windowPeak = remember(points, windowMs, dataEnd) {
        val from = dataEnd - windowMs
        points.filter { it.endMillis > from }
            .maxOfOrNull { maxOf(it.upRate, it.downRate) } ?: 0L
    }
    val capRate = capFactor?.let { factor ->
        if (windowPeak > 0L) {
            (windowPeak * factor).roundToLong().coerceAtLeast(1L)
        } else {
            null
        }
    }

    LaunchedEffect(windowIndex) {
        snapJob.value?.cancel()
        pinchHighlight = null
        follow = true
        viewSpanMs = windowMs
        selected = null
        capFactor = null
    }

    // 1.7.19, item 3: visible scrollbar on the body's ScrollState.
    // It appears while scrolling and fades 1200ms after the scroll
    // stops (200ms FastOutSlowIn tween, the same pair as the
    // no-data fade). The header stays pinned outside the scroll
    // area, so the thumb only ever covers the body.
    val bodyScrollState = rememberScrollState()
    var scrollBarVisible by remember { mutableStateOf(false) }
    val scrollBarAlpha by animateFloatAsState(
        targetValue = if (scrollBarVisible) 1f else 0f,
        animationSpec = tween(
            durationMillis = 200,
            easing = androidx.compose.animation.core.FastOutSlowInEasing,
        ),
        label = "bodyScrollBar",
    )
    // 1.7.19, item 3 (compile fix): the thumb colour is resolved
    // here, in composition scope — MaterialTheme is @Composable and
    // cannot be called from the DrawScope lambda below; the draw code
    // only copies this already-resolved colour with its animated alpha.
    val scrollBarThumbColor = MaterialTheme.colorScheme.onSurfaceVariant
    val scrollBarScope = rememberCoroutineScope()
    val scrollBarHideJob = remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { bodyScrollState.value }.collect {
            if (bodyScrollState.value != 0 || bodyScrollState.isScrollInProgress) {
                scrollBarVisible = true
                scrollBarHideJob.value?.cancel()
                scrollBarHideJob.value = scrollBarScope.launch {
                    delay(1200)
                    scrollBarVisible = false
                }
            }
        }
    }

    fun buzz() = Haptics.buzz(context, uiStore, Haptics.Kind.Tap)

    // 1.7.8, item 2: settle a finished pinch. If the span ended
    // within 15% (in log space, |ln(span / segment)| <= ln(1.15))
    // of a segment, ease onto that segment with a 300ms
    // FastOutSlowInEasing tween and buzz once; the view end rides
    // the same tween (left edge pinned) so a pan settles with the
    // span instead of jumping on release. Far from every segment
    // the free span stays as-is and the highlight keeps showing
    // the nearest segment. Reduced: straight to the target, buzz
    // as usual (haptics is not a visual animation).
    val snapScope = rememberCoroutineScope()
    fun settlePinch() {
        snapJob.value?.cancel()
        val span = viewSpanMs
        val nearest = nearestWindowIndex(span)
        val target = TRAFFIC_WINDOW_MS[nearest]
        if (target == span) return
        if (abs(ln(span.toDouble() / target)) > ln(1.15)) return
        val start = viewEndMs - span
        val targetEnd = start + target
        buzz()
        if (style == com.tuxundl.android.design.model.AnimationStyle.Reduced) {
            viewSpanMs = target
            viewEndMs = targetEnd
            return
        }
        snapJob.value = snapScope.launch {
            val startSpan = span
            val startEnd = viewEndMs
            val anim = Animatable(0f)
            anim.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 300,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
            ) {
                val t = value
                viewSpanMs = (startSpan + (target - startSpan) * t).roundToLong()
                viewEndMs = (startEnd + (targetEnd - startEnd) * t).roundToLong()
            }
            viewSpanMs = target
            viewEndMs = targetEnd
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .tuxunPageEnter()
                    // Keep the whole page clear of the system bars
                    // (1.5.3): the app draws edge-to-edge, and without
                    // the insets the page bottom slides under the
                    // gesture bar, where taps are eaten by the system.
                    // The header is pinned outside the scroll area,
                    // so the close button stays reachable at any
                    // scroll position; only the body below scrolls.
                    .safeDrawingPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.traffic_chart_title),
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onClose) {
                        Icon(
                            painter = painterResource(DesignR.drawable.ic_baseline_close),
                            contentDescription = stringResource(DesignR.string.close),
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        // The body scrolls (1.5.0): the selection and
                        // summary cards below the chart are always
                        // reachable. The chart itself arbitrates drag
                        // direction — horizontal scrubs, vertical scrolls.
                        .verticalScroll(bodyScrollState)
                        // 1.7.19, item 3: the scrollbar thumb, drawn
                        // over the body (never under the pinned
                        // header). Thumb height is viewport² /
                        // content height; its top tracks
                        // scrollValue / maxValue. Nothing is drawn
                        // when the content fits (maxValue == 0).
                        // drawWithContent sits outside the padding,
                        // so the thumb hugs the body's right edge.
                        .drawWithContent {
                            drawContent()
                            val maxValue = bodyScrollState.maxValue
                            val thumbAlpha = scrollBarAlpha
                            if (maxValue > 0 && thumbAlpha > 0.01f) {
                                val viewportH = size.height
                                val contentH = viewportH + maxValue
                                val thumbH = viewportH * viewportH / contentH
                                val thumbTop = bodyScrollState.value.toFloat() /
                                    maxValue * (viewportH - thumbH)
                                val thumbW = 4.dp.toPx()
                                drawRoundRect(
                                    color = scrollBarThumbColor
                                        .copy(alpha = 0.45f * thumbAlpha),
                                    topLeft = Offset(
                                        size.width - 2.dp.toPx() - thumbW,
                                        thumbTop,
                                    ),
                                    size = androidx.compose.ui.geometry.Size(thumbW, thumbH),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                                        2.dp.toPx(),
                                    ),
                                )
                            }
                        }
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {

                    // Plain segmented window switcher (no big buttons).
                    // 1.7.8, item 2: during/after a pinch the lit
                    // segment is the pinch highlight, not the tapped
                    // window — tapping still writes trafficWindowIndex
                    // and resets the view as before.
                    TuxunSegmentedRow(
                        options = TRAFFIC_WINDOW_LABEL_RES.map { stringResource(it) },
                        selectedIndex = pinchHighlight ?: windowIndex,
                        onSelect = { index ->
                            if (index != windowIndex) {
                                state.trafficWindowIndex = index
                                buzz()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    // Legend: series colours + health marks. A FlowRow
                    // (1.7.4, audit #123): the eight items wrap onto a
                    // second line on narrow screens / large fonts
                    // instead of the last one being pushed off-screen.
                    // 1.7.x note: FlowRow is still @ExperimentalLayoutApi
                    // here (opt-in above) and this version has no
                    // itemVerticalAlignment parameter, so each item
                    // centers itself with FlowRowScope.align.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LegendDot(
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = "↓",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        LegendDot(
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = "↑",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        LegendBar(
                            color = PoorFill,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = stringResource(R.string.traffic_legend_poor),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        LegendBar(
                            color = OutageRed,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = stringResource(R.string.traffic_legend_outage),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        // 1.7.8, items 5 + 6: stall dot and unstable
                        // bar, in that order after the outage item.
                        LegendDot(
                            color = StallBlue,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = stringResource(R.string.traffic_legend_stall),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        LegendBar(
                            color = UnstableOrange,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            text = stringResource(R.string.traffic_legend_unstable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }

                    if (noTrafficHistory && windowIndex > 0) {
                        NoTrafficHistoryEmptyState(
                            onGoClose = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            context,
                                            MorePrivacyActivity::class.java,
                                        ),
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                        )
                    } else if (points.isEmpty()) {
                        ChartEmptyState(
                            text = stringResource(R.string.traffic_chart_empty),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                        )
                    } else if (points.size < 2) {
                        ChartEmptyState(
                            text = stringResource(R.string.traffic_chart_collecting),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                        )
                    } else {
                        InteractiveChart(
                            points = points,
                            segments = segments,
                            disconnectTimes = state.disconnectTimes,
                            stallTimes = stallTimes,
                            viewStart = viewStart,
                            viewSpanMs = viewSpanMs,
                            selected = selected,
                            onSelect = { point ->
                                if (point?.startMillis != selected?.startMillis) {
                                    selected = point
                                }
                            },
                            onTransform = { newEnd, newSpan ->
                                // A fresh gesture cancels any snap
                                // tween still running from last time.
                                snapJob.value?.cancel()
                                follow = false
                                viewEndMs = newEnd
                                viewSpanMs = newSpan
                            },
                            onSpanHighlight = { pinchHighlight = it },
                            onTransformEnd = { settlePinch() },
                            onReset = {
                                snapJob.value?.cancel()
                                pinchHighlight = null
                                follow = true
                                viewSpanMs = windowMs
                                selected = null
                                buzz()
                            },
                            onScrubBuzz = { buzz() },
                            maxCapRate = capRate,
                            fullSpanMs = windowMs,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                        )

                        // Axis labels: start / middle / end of the view.
                        val axisFormat = remember(viewSpanMs) {
                            SimpleDateFormat(
                                if (viewSpanMs <= 600_000L) "HH:mm:ss" else "HH:mm",
                                Locale.US,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = axisFormat.format(Date(viewStart)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = axisFormat.format(Date(viewStart + viewSpanMs / 2)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = axisFormat.format(Date(effectiveEnd)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        // Peak cap bar (1.5.0; 1.7.8 item 4: horizontal
                        // like a real slider — tap/drag sideways to set
                        // the ceiling, vertical drags do nothing).
                        if (windowPeak > 0L) {
                            PeakScaleBar(
                                peakRate = windowPeak,
                                capFactor = capFactor,
                                onCapChange = { capFactor = it },
                                onDragBuzz = { buzz() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    // Selection info / hint, cross-fading between moments.
                    TuxunCard(
                        shape = RoundedCornerShape(TuxunCardCornerLarge),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        AnimatedContent(
                            targetState = selected?.startMillis,
                            transitionSpec = {
                                fadeIn(tuxunFadeSpec(style, entering = true)) togetherWith
                                    fadeOut(tuxunFadeSpec(style, entering = false))
                            },
                            label = "chartSelection",
                        ) { selectedStart ->
                            val point = selected?.takeIf { it.startMillis == selectedStart }
                            if (point == null) {
                                Text(
                                    text = stringResource(R.string.traffic_chart_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                SelectionInfo(
                                    point = point,
                                    probes = probes,
                                    segments = segments,
                                    stallTimes = stallTimes,
                                )
                            }
                        }
                    }

                    // Window summary: average delay / total traffic / drops.
                    val windowStart = dataEnd - windowMs
                    val avgDelay = remember(probes, windowStart, dataEnd) {
                        averageDelayIn(probes, windowStart, dataEnd)
                    }
                    val outageCount = remember(segments, state.disconnectTimes, windowStart, dataEnd) {
                        val outages = segments.count {
                            it.kind == HealthKind.Outage && it.endMillis > windowStart
                        }
                        val resets = state.disconnectTimes.count { at ->
                            at in windowStart..dataEnd && segments.none { segment ->
                                segment.kind == HealthKind.Outage &&
                                    at in segment.startMillis..segment.endMillis
                            }
                        }
                        outages + resets
                    }
                    val windowTotals = remember(points, windowStart, dataEnd) {
                        totalsInWindow(points, windowStart, dataEnd)
                    }

                    TuxunCard(
                        shape = RoundedCornerShape(TuxunCardCornerLarge),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            SummaryStat(
                                label = stringResource(R.string.quality_avg_delay),
                                value = avgDelay?.let { "$it ms" }
                                    ?: stringResource(R.string.traffic_status_nodata),
                                modifier = Modifier.weight(1f),
                            )
                            SummaryStat(
                                label = stringResource(R.string.traffic_summary_traffic),
                                value = "↓ ${windowTotals.second.toBytesString()}\n" +
                                    "↑ ${windowTotals.first.toBytesString()}",
                                modifier = Modifier.weight(1f),
                            )
                            SummaryStat(
                                label = stringResource(R.string.traffic_summary_disconnects),
                                value = outageCount.toString(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    AnimatedVisibility(visible = !follow) {
                        Button(
                            onClick = {
                                follow = true
                                buzz()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.traffic_chart_back_now))
                        }
                    }
                }
            }
        }
    }
}

/** Bytes forwarded inside [fromMillis, toMillis], prorating edge points. */
private fun totalsInWindow(
    points: List<TrafficPoint>,
    fromMillis: Long,
    toMillis: Long,
): Pair<Long, Long> {
    var up = 0L
    var down = 0L
    for (point in points) {
        val overlapStart = maxOf(point.startMillis, fromMillis)
        val overlapEnd = minOf(point.endMillis, toMillis)
        if (overlapEnd <= overlapStart || point.windowMillis <= 0L) continue
        val fraction = (overlapEnd - overlapStart).toDouble() / point.windowMillis
        up += (point.upBytes * fraction).roundToLong()
        down += (point.downBytes * fraction).roundToLong()
    }
    return up to down
}

@Composable
private fun ChartEmptyState(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Mascot(size = 72.dp, animated = false)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * History-window empty state while "do not record traffic
 * history" is on (1.7.24): the 1.7.19 no-data dashed rounded box
 * (faint surfaceVariant wash, dashed outlineVariant border, three
 * guide lines), with the reason and a shortcut to More Privacy
 * to turn it off. The 2-minute realtime window never shows this.
 */
@Composable
private fun NoTrafficHistoryEmptyState(
    onGoClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    val fillColor = MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier = modifier.drawBehind {
            val corner = androidx.compose.ui.geometry.CornerRadius(
                12.dp.toPx(),
            )
            drawRoundRect(
                color = fillColor.copy(alpha = 0.25f),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = outlineColor,
                cornerRadius = corner,
                style = Stroke(
                    width = 1.5.dp.toPx(),
                    pathEffect =
                        androidx.compose.ui.graphics.PathEffect
                            .dashPathEffect(
                                floatArrayOf(
                                    8.dp.toPx(),
                                    6.dp.toPx(),
                                ),
                                0f,
                            ),
                ),
            )
            val lineColor = outlineColor.copy(alpha = 0.5f)
            for (quarter in 1..3) {
                val y = size.height * quarter / 4f
                drawLine(
                    color = lineColor,
                    start = Offset(16.dp.toPx(), y),
                    end = Offset(size.width - 16.dp.toPx(), y),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 24.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.privacy_no_traffic_history_empty,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onGoClose) {
                Text(
                    text = stringResource(
                        R.string.privacy_no_traffic_history_go_close,
                    ),
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(9.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun LegendBar(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .width(14.dp)
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(color),
    )
}

/**
 * Peak cap bar (1.5.0; 1.7.8, item 4: horizontal like a real slider;
 * 1.7.19, item 4: far right is the manual maximum, not auto).
 * Where the finger sits on the bar sets the factor outright —
 * `factor = (x / barWidth).coerceIn(0.02f, 1f)` — so a tap lands
 * exactly where it points and a sideways drag tracks the finger;
 * vertical movement is never read, so the axis can no longer run
 * backwards. The factor tops out at 1.0 (the window peak itself)
 * and the fill width always equals the factor, so a full bar means
 * exactly the peak — never "full bar, number still climbing".
 * All the way right is the manual maximum: factor 1.0 caps the
 * axis at the window peak, the fill runs full-width in primary
 * and the label shows the peak rate. Auto is a mode, not a
 * position — it only comes back from a double-tap on the bar or
 * the replay button; the fill then retracts over a 200ms tween
 * (Reduced: cleared at once). The 5%-step buzz is unchanged.
 */
@Composable
private fun PeakScaleBar(
    peakRate: Long,
    capFactor: Float?,
    onCapChange: (Float?) -> Unit,
    onDragBuzz: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val capFactorRef = rememberUpdatedState(capFactor)
    val onCapChangeRef = rememberUpdatedState(onCapChange)
    val onDragBuzzRef = rememberUpdatedState(onDragBuzz)
    val style = animStyle()

    val manual = capFactor != null
    // The manual fill tracks the finger with no animation (a manual
    // ceiling must follow the finger, lag-free); only the return to
    // auto animates, retracting the fill over 200ms.
    val manualFill by animateFloatAsState(
        targetValue = if (manual) (capFactor ?: 1f) else 0f,
        animationSpec = if (manual ||
            style == com.tuxundl.android.design.model.AnimationStyle.Reduced
        ) {
            snap()
        } else {
            tween(
                durationMillis = 200,
                easing = androidx.compose.animation.core.FastOutSlowInEasing,
            )
        },
        label = "peakFill",
    )
    // Thumb rides the fill's leading edge; in auto (fill gone) it
    // parks at the far right, as before.
    val thumbFraction = if (manual) manualFill else 1f
    var barWidth by remember { mutableStateOf(0) }
    val barWidthRef = rememberUpdatedState(barWidth)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.traffic_cap_label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .height(30.dp)
                .onSizeChanged { barWidth = it.width }
                .clip(RoundedCornerShape(15.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = {
                        if (capFactorRef.value != null) {
                            onCapChangeRef.value(null)
                            onDragBuzzRef.value()
                        }
                    })
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var lastStep = -1

                        // Horizontal only: the finger's X on the bar
                        // is the factor. A tap lands where it points;
                        // a sideways drag is the same thing read
                        // continuously (dx / barWidth added to the
                        // starting factor is the identical result).
                        // Vertical movement is not read at all.
                        fun applyX(x: Float) {
                            val width = barWidthRef.value
                            if (width <= 0) return
                            val factor = (x / width).coerceIn(0.02f, 1f)
                            val step = (factor * 20).toInt()
                            if (lastStep >= 0 && step != lastStep) {
                                onDragBuzzRef.value()
                            }
                            lastStep = step
                            // 1.7.19, item 4: far right is the manual
                            // maximum (factor 1.0 = the window peak),
                            // never auto — the old >= 0.995 branch
                            // sent every full drag back to auto (and
                            // flickered between the two while the
                            // finger wobbled on the threshold). Auto
                            // only comes back from a double-tap or
                            // the replay button.
                            onCapChangeRef.value(factor)
                        }

                        applyX(down.position.x)
                        do {
                            val event = awaitPointerEvent()
                            val change = event.changes
                                .firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            applyX(change.position.x)
                        } while (true)
                    }
                },
        ) {
            // Auto: a full-width grey track. Manual: the primary
            // fill, exactly as wide as the factor. While the fill
            // retracts back to auto both show — the colour drains
            // away over the grey track.
            if (!manual) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(15.dp))
                        .background(
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        ),
                )
            }
            if (manualFill > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(manualFill)
                        .clip(RoundedCornerShape(15.dp))
                        .background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                        ),
                )
            }
            // Thumb riding the fill's leading edge.
            Box(
                modifier = Modifier
                    .offset {
                        val thumbPx = 18.dp.toPx()
                        IntOffset(
                            x = ((barWidth - thumbPx) * thumbFraction).roundToInt(),
                            y = ((30.dp.toPx() - thumbPx) / 2f).roundToInt(),
                        )
                    }
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(
                            if (manual) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outline
                            },
                        ),
                )
            }
        }

        Text(
            text = if (manual) {
                formatRate(
                    (peakRate * (capFactor ?: 1f)).roundToLong().coerceAtLeast(1L),
                )
            } else {
                stringResource(R.string.traffic_cap_auto)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (manual) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )

        if (manual) {
            IconButton(
                onClick = {
                    onCapChange(null)
                    onDragBuzz()
                },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_replay),
                    contentDescription = stringResource(R.string.a11y_reset_to_auto),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun SummaryStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

/** The pinned moment: clock time, both rates, and the connection state then. */
@Composable
private fun SelectionInfo(
    point: TrafficPoint,
    probes: List<com.tuxundl.android.util.DelaySample>,
    segments: List<HealthSegment>,
    stallTimes: List<Long> = emptyList(),
) {
    val center = point.startMillis + point.windowMillis / 2
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val (stateAt, delay) = remember(point.startMillis, probes, segments) {
        connectionStateAt(center, probes, segments)
    }
    val statusColor = when (stateAt) {
        ConnectionState.Ok -> OkGreen
        ConnectionState.Poor -> PoorText
        ConnectionState.Outage -> OutageRed
        ConnectionState.Unstable -> UnstableOrange
        ConnectionState.NoData -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusText = when (stateAt) {
        ConnectionState.Ok -> stringResource(R.string.traffic_status_ok)
        ConnectionState.Poor -> stringResource(R.string.traffic_status_poor)
        ConnectionState.Outage -> stringResource(R.string.traffic_status_outage)
        ConnectionState.Unstable -> stringResource(R.string.traffic_legend_unstable)
        ConnectionState.NoData -> stringResource(R.string.traffic_status_nodata)
    }
    // 1.7.8, item 5: a stall within 10 s either side of the pinned
    // moment earns a small extra tag on the card.
    val hasStallNearby = remember(center, stallTimes) {
        stallTimes.any { kotlin.math.abs(it - center) <= 10_000L }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = timeFormat.format(Date(center)),
                style = MaterialTheme.typography.titleMedium,
            )
            if (point.windowMillis > 1_500L) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.traffic_chart_bucket_avg),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            LegendDot(color = statusColor)
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
                color = statusColor,
            )
            if (delay != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.traffic_status_delay, delay),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "↓ ${formatRate(point.downRate)}",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "↑ ${formatRate(point.upRate)}",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        if (hasStallNearby) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LegendDot(color = StallBlue)
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.traffic_legend_stall),
                    style = MaterialTheme.typography.bodySmall,
                    color = StallBlue,
                )
            }
        }
    }
}

/** Bytes/s formatted like the home chart's peak label. */
private fun formatRate(bytesPerSecond: Long): String = when {
    bytesPerSecond >= 1024L * 1024 * 1024 ->
        String.format("%.2f GiB/s", bytesPerSecond / (1024.0 * 1024 * 1024))
    bytesPerSecond >= 1024L * 1024 ->
        String.format("%.2f MiB/s", bytesPerSecond / (1024.0 * 1024))
    bytesPerSecond >= 1024L ->
        String.format("%.1f KiB/s", bytesPerSecond / 1024.0)
    else -> "$bytesPerSecond B/s"
}

/**
 * No-data stretches inside the view (1.7.19, item 2): the view
 * before the first visible point starts, the gaps between runs
 * (the same gap rule as [splitRuns]), and the view after the last
 * visible point ends — each clipped to the view. Empty when there
 * are fewer than 2 points (the dialog shows ChartEmptyState
 * instead) or when the data covers the whole view.
 */
private fun computeNoDataZones(
    points: List<TrafficPoint>,
    viewStart: Long,
    viewSpanMs: Long,
): List<Pair<Long, Long>> {
    if (points.size < 2) return emptyList()
    val viewEnd = viewStart + viewSpanMs
    val zones = mutableListOf<Pair<Long, Long>>()
    fun add(start: Long, end: Long) {
        val clippedStart = maxOf(start, viewStart)
        val clippedEnd = minOf(end, viewEnd)
        if (clippedEnd > clippedStart) zones += clippedStart to clippedEnd
    }
    val visible = points.filter {
        it.endMillis > viewStart && it.startMillis < viewEnd
    }
    if (visible.isEmpty()) {
        add(viewStart, viewEnd)
        return zones
    }
    add(viewStart, visible.first().startMillis)
    val runs = splitRuns(points)
    for (i in 0 until runs.size - 1) {
        add(runs[i].last().endMillis, runs[i + 1].first().startMillis)
    }
    add(visible.last().endMillis, viewEnd)
    return zones
}

/**
 * 1.7.19, item 2: one no-data zone's fade. A separate @Composable
 * so each zone owns its own animateFloatAsState — calling key() or
 * animateFloatAsState inside a mapIndexed lambda would be illegal,
 * because that lambda is not a @Composable scope. Callers loop over
 * the zones directly in composition scope instead. Animation per the
 * design card: 200ms FastOutSlowIn across the 8dp threshold,
 * 120ms when Reduced.
 */
@Composable
private fun noDataZoneAlpha(
    zone: Pair<Long, Long>,
    viewSpanMs: Long,
    chartWidthPx: Int,
    reduced: Boolean,
): Float {
    val density = LocalDensity.current
    val widthDp = with(density) {
        ((zone.second - zone.first).toFloat() / viewSpanMs * chartWidthPx).toDp()
    }
    return animateFloatAsState(
        targetValue = if (widthDp >= 8.dp) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (reduced) 120 else 200,
            easing = androidx.compose.animation.core.FastOutSlowInEasing,
        ),
        label = "noDataZoneAlpha",
    ).value
}

/**
 * The interactive chart itself: pinch zoom (10 s … the whole
 * window), two-finger pan, double-tap reset, one-finger scrub with
 * a crosshair. Health overlays come from [segments] (yellow poor
 * regions, red outage lines) plus the raw counter-reset instants.
 */
@Composable
private fun InteractiveChart(
    points: List<TrafficPoint>,
    segments: List<HealthSegment>,
    disconnectTimes: List<Long>,
    stallTimes: List<Long> = emptyList(),
    viewStart: Long,
    viewSpanMs: Long,
    selected: TrafficPoint?,
    onSelect: (TrafficPoint?) -> Unit,
    onTransform: (endMs: Long, spanMs: Long) -> Unit,
    // 1.7.8, item 2: live highlight while pinching (segment index
    // only — the dialog owns the highlight state and never writes
    // trafficWindowIndex for it), and a settle call when the
    // fingers lift so the span can snap to a nearby segment.
    onSpanHighlight: (Int) -> Unit,
    onTransformEnd: () -> Unit,
    onReset: () -> Unit,
    onScrubBuzz: () -> Unit,
    maxCapRate: Long? = null,
    fullSpanMs: Long,
    modifier: Modifier = Modifier,
) {
    val downColor = MaterialTheme.colorScheme.primary
    val upColor = MaterialTheme.colorScheme.tertiary
    val baselineColor = MaterialTheme.colorScheme.outlineVariant
    val crosshairColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
    val style = animStyle()

    // 1.7.19, item 2: no-data zone colours + label. The label is
    // drawn with a plain Paint through the canvas (no new strings:
    // it reuses traffic_status_nodata).
    val noDataOutline = MaterialTheme.colorScheme.outlineVariant
    val noDataFill = MaterialTheme.colorScheme.surfaceVariant
    val noDataTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    val noDataText = stringResource(R.string.traffic_status_nodata)
    val noDataPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }

    val visible = remember(points, viewStart, viewSpanMs) {
        points.filter {
            it.endMillis > viewStart && it.startMillis < viewStart + viewSpanMs
        }
    }
    val targetMax = visible.maxOfOrNull { maxOf(it.upRate, it.downRate) }
        ?.toFloat() ?: 1f
    val animatedMax by animateFloatAsState(
        targetValue = targetMax.coerceAtLeast(1f),
        animationSpec = tween(
            durationMillis = if (style == com.tuxundl.android.design.model.AnimationStyle.Reduced) 120 else 300,
            easing = androidx.compose.animation.core.FastOutSlowInEasing,
        ),
        label = "chartViewMax",
    )

    // A manual peak cap replaces the animated auto max outright, so
    // dragging the scale bar tracks the finger with no lag (1.5.0).
    val displayMax = maxCapRate?.toFloat()?.coerceAtLeast(1f) ?: animatedMax

    // Entrance sweep: the series draws itself left to right once.
    val sweep = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) {
        sweep.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = if (style == com.tuxundl.android.design.model.AnimationStyle.Reduced) 150 else 900,
                easing = androidx.compose.animation.core.FastOutSlowInEasing,
            ),
        )
    }

    // Latest values for the gesture coroutine (it outlives frames).
    val pointsRef = androidx.compose.runtime.rememberUpdatedState(points)
    val viewStartRef = androidx.compose.runtime.rememberUpdatedState(viewStart)
    val viewSpanRef = androidx.compose.runtime.rememberUpdatedState(viewSpanMs)
    val onSelectRef = androidx.compose.runtime.rememberUpdatedState(onSelect)
    val onTransformRef = androidx.compose.runtime.rememberUpdatedState(onTransform)
    val onSpanHighlightRef = androidx.compose.runtime.rememberUpdatedState(onSpanHighlight)
    val onTransformEndRef = androidx.compose.runtime.rememberUpdatedState(onTransformEnd)
    val onResetRef = androidx.compose.runtime.rememberUpdatedState(onReset)
    val onScrubBuzzRef = androidx.compose.runtime.rememberUpdatedState(onScrubBuzz)
    val fullSpanRef = rememberUpdatedState(fullSpanMs)

    // Shared between the gesture handler and the edge-pan frame loop.
    val chartWidthPx = remember { mutableStateOf(0) }
    val edgePanVelocity = remember { mutableStateOf(0f) }
    val scrubXPx = remember { mutableStateOf(0f) }
    val lastBuzzStart = remember { mutableStateOf(Long.MIN_VALUE) }
    val lastBuzzAt = remember { mutableStateOf(0L) }

    // 1.7.19, item 2: the no-data stretches inside the view —
    // before the first visible point, between runs (the same gap
    // rule as splitRuns), and after the last point. They are pure
    // functions of viewStart / viewSpanMs, so they grow and shrink
    // with the window on every frame of a pinch or pan; only the
    // fade across the 8dp threshold is animated (200ms,
    // FastOutSlowIn; Reduced 120ms — the same pair as animatedMax).
    // The key() keeps each zone's fade attached to its position
    // while zones slide in and out of view.
    val noDataZones = remember(points, viewStart, viewSpanMs) {
        computeNoDataZones(points, viewStart, viewSpanMs)
    }
    // The for loop calls the @Composable helper directly in
    // composition scope — a mapIndexed lambda is not one, so key()
    // and animateFloatAsState cannot live there (same class of
    // compile error as the scrollbar thumb above).
    val noDataAlphas = ArrayList<Float>(noDataZones.size)
    for ((index, zone) in noDataZones.withIndex()) {
        key(index) {
            noDataAlphas.add(
                noDataZoneAlpha(
                    zone = zone,
                    viewSpanMs = viewSpanMs,
                    chartWidthPx = chartWidthPx.value,
                    reduced = style == com.tuxundl.android.design.model.AnimationStyle.Reduced,
                ),
            )
        }
    }

    fun timeAtX(x: Float): Long {
        val width = chartWidthPx.value
        return viewStartRef.value +
            if (width > 0) (x / width * viewSpanRef.value).roundToLong() else 0L
    }

    fun selectAt(x: Float) {
        val target = timeAtX(x)
        val candidate = pointsRef.value.minByOrNull {
            abs(it.startMillis + it.windowMillis / 2 - target)
        } ?: return
        onSelectRef.value(candidate)
        val now = System.currentTimeMillis()
        if (candidate.startMillis != lastBuzzStart.value &&
            now - lastBuzzAt.value > 70L
        ) {
            lastBuzzStart.value = candidate.startMillis
            lastBuzzAt.value = now
            onScrubBuzzRef.value()
        }
    }

    fun clampEnd(end: Long, span: Long): Long {
        val pts = pointsRef.value
        val dataEnd = pts.lastOrNull()?.endMillis ?: end
        val dataStart = pts.firstOrNull()?.startMillis ?: (dataEnd - span)
        val minEnd = dataStart + span
        return if (minEnd >= dataEnd) dataEnd else end.coerceIn(minEnd, dataEnd)
    }

    // Edge auto-pan (1.5.0): while a scrub is held inside the edge
    // zone of a zoomed-in view, this loop keeps sliding the view so
    // the whole window can be crossed in a single press — no lift,
    // no zoom-out shuffle. The selection re-pins every frame, so the
    // info card tracks the moment sliding under the finger.
    //
    // 1.7.4 (audit #74): the loop only runs while there is edge
    // velocity to consume. At rest the coroutine suspends on
    // snapshotFlow instead of waking every frame — the old
    // while(true) + withFrameMillis loop idled at full frame rate
    // even with the finger up and the velocity at 0.
    LaunchedEffect(Unit) {
        while (true) {
            snapshotFlow { edgePanVelocity.value }.first { it != 0f }
            var lastFrameMs = 0L
            while (edgePanVelocity.value != 0f) {
                withFrameMillis { frameMs ->
                    val velocity = edgePanVelocity.value
                    if (velocity != 0f && lastFrameMs > 0L) {
                        val dtSec = (frameMs - lastFrameMs) / 1000f
                        if (dtSec in 0.001f..0.1f) {
                            val span = viewSpanRef.value
                            val shift = (velocity * span * dtSec).roundToLong()
                            if (shift != 0L) {
                                val end = viewStartRef.value + span
                                val newEnd = clampEnd(end + shift, span)
                                if (newEnd != end) {
                                    onTransformRef.value(newEnd, span)
                                }
                                selectAt(scrubXPx.value)
                            }
                        }
                    }
                    lastFrameMs = frameMs
                }
            }
        }
    }

    Canvas(
        modifier = modifier
            .onSizeChanged { chartWidthPx.value = it.width }
            .pointerInput(Unit) {
                // How hard the held scrub pushes against an edge:
                // signed spans/second for the frame loop, eased with
                // a smoothstep of the penetration depth so the slide
                // starts and stops without a jolt (1.5.0).
                fun updateEdgePan(x: Float) {
                    scrubXPx.value = x
                    val width = size.width.toFloat()
                    val zone = 56.dp.toPx()
                    edgePanVelocity.value =
                        if (viewSpanRef.value < fullSpanRef.value &&
                            width > 0f && zone > 0f
                        ) {
                            val signed = when {
                                x > width - zone ->
                                    ((x - (width - zone)) / zone).coerceIn(0f, 1f)
                                x < zone ->
                                    -((zone - x) / zone).coerceIn(0f, 1f)
                                else -> 0f
                            }
                            val depth = abs(signed)
                            val eased = depth * depth * (3f - 2f * depth)
                            if (signed < 0f) -eased * 0.9f else eased * 0.9f
                        } else {
                            0f
                        }
                }

                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    var transformed = false
                    var lastCentroidX = firstDown.position.x
                    var lastDist = 0f

                    // Direction gate (1.5.0): the page scrolls
                    // vertically now, so a one-finger drag only turns
                    // into a scrub once it is clearly horizontal. A
                    // mostly vertical drag is never consumed here and
                    // the page takes it over. A tap selects on release.
                    var scrubbing = false
                    var yielded = false

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }

                        if (pressed.size >= 2) {
                            transformed = true
                            edgePanVelocity.value = 0f
                            val p0 = pressed[0].position
                            val p1 = pressed[1].position
                            val centroidX = (p0.x + p1.x) / 2f
                            val dist = (p0 - p1).getDistance()

                            if (lastDist > 0f) {
                                val span = viewSpanRef.value
                                val end = viewStartRef.value + span
                                val anchor = timeAtX(centroidX)
                                val ratio = if (size.width > 0) {
                                    centroidX / size.width
                                } else {
                                    0.5f
                                }
                                val newSpan = (span / (dist / lastDist))
                                    .roundToLong()
                                    .coerceIn(MIN_VIEW_SPAN_MS, TRAFFIC_WINDOW_MS.last())
                                var newEnd = anchor + (newSpan * (1f - ratio)).roundToLong()
                                // Centroid drift pans the view.
                                val panDt = ((centroidX - lastCentroidX) / size.width * newSpan)
                                    .roundToLong()
                                newEnd -= panDt
                                onTransformRef.value(clampEnd(newEnd, newSpan), newSpan)
                                // 1.7.8, item 2: highlight follows the
                                // live span in log space; the dialog
                                // only lights the segment, it never
                                // writes trafficWindowIndex for it.
                                onSpanHighlightRef.value(nearestWindowIndex(newSpan))
                            }
                            lastDist = dist
                            lastCentroidX = centroidX
                        } else if (pressed.size == 1) {
                            val change = pressed[0]

                            if (!transformed && !yielded) {
                                if (scrubbing) {
                                    change.consume()
                                    selectAt(change.position.x)
                                    updateEdgePan(change.position.x)
                                } else {
                                    val dx = change.position.x - firstDown.position.x
                                    val dy = change.position.y - firstDown.position.y
                                    val slop = viewConfiguration.touchSlop

                                    if (abs(dx) > slop || abs(dy) > slop) {
                                        if (abs(dx) >= abs(dy)) {
                                            scrubbing = true
                                            change.consume()
                                            selectAt(change.position.x)
                                            updateEdgePan(change.position.x)
                                        } else {
                                            // Vertical wins: hand the
                                            // gesture to the page scroll.
                                            yielded = true
                                        }
                                    }
                                }
                            }
                            lastDist = 0f
                            lastCentroidX = change.position.x
                        }
                    } while (event.changes.any { it.pressed })

                    // A plain tap never crossed the slop in either
                    // direction: pin the moment under the finger.
                    if (!transformed && !yielded && !scrubbing) {
                        selectAt(firstDown.position.x)
                    }

                    // Finger up: the edge slide stops with it.
                    edgePanVelocity.value = 0f

                    // 1.7.8, item 2: a finished pinch/pan settles —
                    // snap to a nearby segment, or keep the free span.
                    if (transformed) {
                        onTransformEndRef.value()
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onResetRef.value() })
            },
    ) {
        fun x(t: Long): Float =
            (t - viewStart).toFloat() / viewSpanMs * size.width

        // 1.7.19, item 2: no-data zones first — a dashed rounded
        // box with three faint guide lines and a centred "no data"
        // label. Grey lines + box only, no grey fill (just a very
        // faint surfaceVariant wash for layering). Everything else
        // — health stretches, lines, dots, crosshair — draws over
        // them. The box edges are pure functions of the view, so
        // they track every pinch/pan frame; the alpha fades across
        // the 8dp threshold and rides the entrance sweep, and the
        // settle tween carries the view with it, so nothing jumps.
        for ((index, zone) in noDataZones.withIndex()) {
            val zoneAlpha = (noDataAlphas.getOrNull(index) ?: 0f) * sweep.value
            if (zoneAlpha <= 0.01f) continue
            val x0 = x(zone.first).coerceIn(0f, size.width)
            val x1 = x(zone.second).coerceIn(0f, size.width)
            if (x1 - x0 < 1f) continue
            val zoneSize = androidx.compose.ui.geometry.Size(x1 - x0, size.height)
            val zoneCorner = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx())
            drawRoundRect(
                color = noDataFill.copy(alpha = 0.25f * zoneAlpha),
                topLeft = Offset(x0, 0f),
                size = zoneSize,
                cornerRadius = zoneCorner,
            )
            drawRoundRect(
                color = noDataOutline.copy(alpha = zoneAlpha),
                topLeft = Offset(x0, 0f),
                size = zoneSize,
                cornerRadius = zoneCorner,
                style = Stroke(
                    width = 1.5.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                        floatArrayOf(8.dp.toPx(), 6.dp.toPx()),
                        0f,
                    ),
                ),
            )
            if (x1 - x0 > 32.dp.toPx()) {
                val lineColor = noDataOutline.copy(alpha = 0.5f * zoneAlpha)
                for (quarter in 1..3) {
                    val y = size.height * quarter / 4f
                    drawLine(
                        color = lineColor,
                        start = Offset(x0 + 16.dp.toPx(), y),
                        end = Offset(x1 - 16.dp.toPx(), y),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }
            if (x1 - x0 > 48.dp.toPx()) {
                noDataPaint.color = noDataTextColor.copy(alpha = zoneAlpha).toArgb()
                noDataPaint.textSize = 12.sp.toPx()
                val cx = (x0 + x1) / 2f
                val cy = size.height / 2f -
                    (noDataPaint.descent() + noDataPaint.ascent()) / 2f
                drawContext.canvas.nativeCanvas.drawText(noDataText, cx, cy, noDataPaint)
            }
        }

        // Poor stretches: yellow fill + a yellow line along the top.
        for (segment in segments) {
            if (segment.kind != HealthKind.Poor) continue
            if (segment.endMillis <= viewStart || segment.startMillis >= viewStart + viewSpanMs) {
                continue
            }
            val x0 = x(segment.startMillis).coerceIn(0f, size.width)
            val x1 = x(segment.endMillis).coerceIn(0f, size.width)
            if (x1 <= x0) continue
            drawRect(
                color = PoorFill.copy(alpha = 0.13f),
                topLeft = Offset(x0, 0f),
                size = androidx.compose.ui.geometry.Size(x1 - x0, size.height),
            )
            drawLine(
                color = PoorFill.copy(alpha = 0.6f),
                start = Offset(x0, 2.dp.toPx()),
                end = Offset(x1, 2.dp.toPx()),
                strokeWidth = 2.dp.toPx(),
            )
        }

        // Unstable stretches (1.7.8, item 6): same treatment as poor,
        // in the advanced panel's Unstable orange.
        for (segment in segments) {
            if (segment.kind != HealthKind.Unstable) continue
            if (segment.endMillis <= viewStart || segment.startMillis >= viewStart + viewSpanMs) {
                continue
            }
            val x0 = x(segment.startMillis).coerceIn(0f, size.width)
            val x1 = x(segment.endMillis).coerceIn(0f, size.width)
            if (x1 <= x0) continue
            drawRect(
                color = UnstableOrange.copy(alpha = 0.13f),
                topLeft = Offset(x0, 0f),
                size = androidx.compose.ui.geometry.Size(x1 - x0, size.height),
            )
            drawLine(
                color = UnstableOrange.copy(alpha = 0.6f),
                start = Offset(x0, 2.dp.toPx()),
                end = Offset(x1, 2.dp.toPx()),
                strokeWidth = 2.dp.toPx(),
            )
        }

        // Outages: a solid red line where the connection dropped.
        for (segment in segments) {
            if (segment.kind != HealthKind.Outage) continue
            if (segment.startMillis !in viewStart..(viewStart + viewSpanMs)) continue
            val sx = x(segment.startMillis)
            drawLine(
                color = OutageRed.copy(alpha = 0.9f),
                start = Offset(sx, 0f),
                end = Offset(sx, size.height),
                strokeWidth = 2.5.dp.toPx(),
            )
        }
        // Raw counter resets (tunnel reconnects) get a thinner line.
        for (at in disconnectTimes) {
            if (at !in viewStart..(viewStart + viewSpanMs)) continue
            val sx = x(at)
            drawLine(
                color = OutageRed.copy(alpha = 0.45f),
                start = Offset(sx, 0f),
                end = Offset(sx, size.height),
                strokeWidth = 1.5.dp.toPx(),
            )
        }

        // Mid gridline + baseline.
        drawLine(
            color = baselineColor.copy(alpha = 0.5f),
            start = Offset(0f, size.height / 2f),
            end = Offset(size.width, size.height / 2f),
            strokeWidth = 1.dp.toPx(),
        )
        drawLine(
            color = baselineColor,
            start = Offset(0f, size.height - 1f),
            end = Offset(size.width, size.height - 1f),
            strokeWidth = 1.dp.toPx(),
        )

        clipRect(right = size.width * sweep.value) {
            drawHistoryRuns(visible, viewStart, viewSpanMs, displayMax, downColor, upColor)
        }

        // Stall dots (1.7.8, item 5): one per stall instant, on the
        // baseline, drawn like the crosshair dots — white ring 4dp,
        // blue core 3dp. Density-adaptive: stalls sharing one 3px
        // column collapse into a single dot, so zooming out thins
        // them instead of smearing. The radius is a fixed 3dp and
        // never scales with the zoom.
        val stallXs = stallTimes
            .filter { it in viewStart..(viewStart + viewSpanMs) }
            .map { x(it) }
            .filter { it in 0f..size.width }
            .sorted()
        var lastDrawnPx = Float.NEGATIVE_INFINITY
        val stallBaselineY = size.height - 4.dp.toPx()
        for (px in stallXs) {
            if (px - lastDrawnPx < 3f) continue
            lastDrawnPx = px
            drawCircle(
                color = Color.White,
                radius = 4.dp.toPx(),
                center = Offset(px, stallBaselineY),
            )
            drawCircle(
                color = StallBlue,
                radius = 3.dp.toPx(),
                center = Offset(px, stallBaselineY),
            )
        }

        // Crosshair on the pinned moment.
        val pinned = selected
        if (pinned != null) {
            val cx = x(pinned.startMillis + pinned.windowMillis / 2)
            if (cx in 0f..size.width) {
                drawLine(
                    color = crosshairColor,
                    start = Offset(cx, 0f),
                    end = Offset(cx, size.height),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                        floatArrayOf(6f, 6f),
                    ),
                )
                val usable = size.height - 6.dp.toPx()
                // With a peak cap the pinned point can sit above the
                // visible range; keep its dots pinned to the top edge.
                val downY = (size.height - (pinned.downRate / displayMax) * usable)
                    .coerceIn(0f, size.height)
                val upY = (size.height - (pinned.upRate / displayMax) * usable)
                    .coerceIn(0f, size.height)
                drawCircle(color = Color.White, radius = 4.dp.toPx(), center = Offset(cx, downY))
                drawCircle(color = downColor, radius = 3.dp.toPx(), center = Offset(cx, downY))
                drawCircle(color = Color.White, radius = 4.dp.toPx(), center = Offset(cx, upY))
                drawCircle(color = upColor, radius = 3.dp.toPx(), center = Offset(cx, upY))
            }
        }
    }
}

/**
 * The home card's chart for windows longer than 2 minutes: the same
 * tiered history, drawn without gestures (the 2-minute window keeps
 * the original morphing chart). Window changes replay the sweep.
 */
@Composable
internal fun HistoryChart(
    points: List<TrafficPoint>,
    windowMs: Long,
    modifier: Modifier = Modifier,
) {
    val downColor = MaterialTheme.colorScheme.primary
    val upColor = MaterialTheme.colorScheme.tertiary
    val baselineColor = MaterialTheme.colorScheme.outlineVariant
    val style = animStyle()

    val dataEnd = points.lastOrNull()?.endMillis ?: System.currentTimeMillis()
    // 1.7.8 item 3: fit the X axis to the data span — with only 40
    // minutes of data in a 2-hour window, draw those 40 minutes across
    // the full width instead of leaving the left side blank. The window
    // itself (and the "last 2 hours" title) is unchanged; only the
    // canvas X mapping follows the data.
    val viewStart = maxOf(dataEnd - windowMs, points.firstOrNull()?.startMillis ?: (dataEnd - windowMs))
    val viewSpanMs = (dataEnd - viewStart).coerceAtLeast(1L)
    val visible = points.filter {
        it.endMillis > viewStart && it.startMillis < dataEnd
    }
    // 1.7.8 item 7: the Y axis takes the 95th percentile of the
    // visible points' rates x 1.1, so one lone spike no longer flattens
    // the rest into the baseline. Fewer than 20 points still use the
    // absolute peak. The spike itself runs off the top edge; the peak
    // figure stays in the title-row label.
    val targetMax = if (visible.size < 20) {
        visible.maxOfOrNull { maxOf(it.upRate, it.downRate) }?.toFloat() ?: 1f
    } else {
        val sortedRates = visible.map { maxOf(it.upRate, it.downRate) }.sorted()
        val p95Index = (ceil(0.95 * sortedRates.size) - 1).toInt()
            .coerceIn(0, sortedRates.size - 1)
        sortedRates[p95Index].toFloat() * 1.1f
    }
    val animatedMax by animateFloatAsState(
        targetValue = targetMax.coerceAtLeast(1f),
        animationSpec = tween(durationMillis = 300, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "historyChartMax",
    )

    val sweep = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(windowMs) {
        sweep.snapTo(0f)
        sweep.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = if (style == com.tuxundl.android.design.model.AnimationStyle.Reduced) 120 else 700,
                easing = androidx.compose.animation.core.FastOutSlowInEasing,
            ),
        )
    }

    Canvas(modifier = modifier) {
        drawLine(
            color = baselineColor,
            start = Offset(0f, size.height - 1f),
            end = Offset(size.width, size.height - 1f),
            strokeWidth = 1.dp.toPx(),
        )
        if (visible.size < 2) return@Canvas
        clipRect(right = size.width * sweep.value) {
            drawHistoryRuns(visible, viewStart, viewSpanMs, animatedMax, downColor, upColor)
        }
    }
}

/**
 * Draw both series of a point list, breaking the lines wherever the
 * sampling has a real gap (app paused) instead of bridging it.
 */
private fun DrawScope.drawHistoryRuns(
    points: List<TrafficPoint>,
    viewStart: Long,
    viewSpanMs: Long,
    maxRate: Float,
    downColor: Color,
    upColor: Color,
) {
    val usableHeight = size.height - 6.dp.toPx()

    fun offsetOf(point: TrafficPoint, rate: Long): Offset = Offset(
        x = (point.startMillis + point.windowMillis / 2 - viewStart).toFloat() /
            viewSpanMs * size.width,
        y = size.height - (rate / maxRate) * usableHeight,
    )

    for (run in splitRuns(points)) {
        if (run.size == 1) {
            val point = run.first()
            drawCircle(
                color = downColor,
                radius = 2.dp.toPx(),
                center = offsetOf(point, point.downRate),
            )
            continue
        }

        val downOffsets = run.map { offsetOf(it, it.downRate) }
        val downPath = smoothPathOf(downOffsets)
        val fillPath = Path().apply {
            addPath(downPath)
            lineTo(downOffsets.last().x, size.height)
            lineTo(downOffsets.first().x, size.height)
            close()
        }
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(downColor.copy(alpha = 0.32f), downColor.copy(alpha = 0f)),
                startY = 0f,
                endY = size.height,
            ),
        )
        drawPath(
            path = downPath,
            color = downColor,
            style = Stroke(width = 2.dp.toPx()),
        )
        drawPath(
            path = smoothPathOf(run.map { offsetOf(it, it.upRate) }),
            color = upColor,
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

/** Split points wherever the gap between neighbours is implausibly large. */
private fun splitRuns(points: List<TrafficPoint>): List<List<TrafficPoint>> {
    if (points.isEmpty()) return emptyList()

    val runs = mutableListOf<MutableList<TrafficPoint>>()
    var current = mutableListOf(points.first())
    runs += current

    for (i in 1 until points.size) {
        val prev = points[i - 1]
        val next = points[i]
        val gap = next.startMillis - prev.endMillis
        val limit = maxOf(prev.windowMillis, next.windowMillis) * 2 + 500L
        if (gap > limit) {
            current = mutableListOf()
            runs += current
        }
        current += next
    }
    return runs
}

/** Catmull-Rom smoothing, the same curve family as the home chart. */
private fun smoothPathOf(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path

    path.moveTo(points.first().x, points.first().y)
    if (points.size == 2) {
        path.lineTo(points[1].x, points[1].y)
        return path
    }

    for (i in 0 until points.size - 1) {
        val p0 = points[(i - 1).coerceAtLeast(0)]
        val p1 = points[i]
        val p2 = points[i + 1]
        val p3 = points[(i + 2).coerceAtMost(points.size - 1)]
        val c1 = Offset(
            x = p1.x + (p2.x - p0.x) / 6f,
            y = p1.y + (p2.y - p0.y) / 6f,
        )
        val c2 = Offset(
            x = p2.x - (p3.x - p1.x) / 6f,
            y = p2.y - (p3.y - p1.y) / 6f,
        )
        path.cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
    }
    return path
}
