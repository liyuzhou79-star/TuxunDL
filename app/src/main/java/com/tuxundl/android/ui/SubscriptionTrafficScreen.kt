package com.tuxundl.android.ui

import android.graphics.Paint
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.util.toBytesString
import com.tuxundl.android.util.SubscriptionTrafficStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import com.tuxundl.android.design.R as DesignR

/**
 * State for the subscription traffic trend page (1.7.30). Written by
 * SubscriptionTrafficActivity; [points] are the daily snapshots
 * (provider-reported cumulative upload/download), the current*
 * fields are the subscription's live figures when the service
 * answered, otherwise the newest snapshot point.
 */
class SubscriptionTrafficUiState {
    var loading by mutableStateOf(true)
    var noHistory by mutableStateOf(false)
    var profileName by mutableStateOf("")
    var points by mutableStateOf<List<SubscriptionTrafficStore.Point>>(
        emptyList(),
    )
    var currentUpload by mutableStateOf(0L)
    var currentDownload by mutableStateOf(0L)
    var currentTotal by mutableStateOf(0L)
    var currentExpire by mutableStateOf(0L)
}

private enum class TrafficMode { Both, Total, Upload, Download }

private val SubscriptionTrafficStore.Point.used: Long
    get() = upload + download

/** Epoch day (local) -> "yyyy-MM-dd", via a UTC formatter. */
private fun formatDay(epochDay: Long): String {
    val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    format.timeZone = TimeZone.getTimeZone("UTC")
    return format.format(Date(epochDay * 86_400_000L))
}

private fun formatDayShort(epochDay: Long, pattern: String): String {
    val format = SimpleDateFormat(pattern, Locale.US)
    format.timeZone = TimeZone.getTimeZone("UTC")
    return format.format(Date(epochDay * 86_400_000L))
}

/**
 * One day's increase over the previous recorded day. When the
 * provider resets the cycle the cumulative figure drops; that day
 * then counts from its new total instead of going negative.
 */
private fun dailyGain(
    points: List<SubscriptionTrafficStore.Point>,
    index: Int,
): Long {
    if (index <= 0) return 0L
    val delta = points[index].used - points[index - 1].used
    return if (delta >= 0) delta else points[index].used
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionTrafficScreen(
    state: SubscriptionTrafficUiState,
    onBack: () -> Unit,
    onOpenMorePrivacy: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = state.profileName.ifEmpty {
                            stringResource(
                                R.string.subscription_traffic_title,
                            )
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(
                                DesignR.drawable.ic_baseline_arrow_back,
                            ),
                            contentDescription = stringResource(
                                R.string.subscription_traffic_back,
                            ),
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .tuxunPageEnter(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                state.loading -> item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 64.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                state.noHistory -> {
                    item(key = "header") { HeaderCard(state) }
                    item(key = "disabled") {
                        DisabledCard(onOpenMorePrivacy)
                    }
                }

                state.points.size < 2 -> {
                    item(key = "header") { HeaderCard(state) }
                    item(key = "empty") { EmptyCard(state) }
                    item(key = "note") { Footnote() }
                }

                else -> {
                    item(key = "header") { HeaderCard(state) }
                    item(key = "chart") { ChartSection(state) }
                    item(key = "stats") { StatsSection(state) }
                    item(key = "note") { Footnote() }
                }
            }
        }
    }
}

/** Name (full, wraps), recorded range, used/total + bar, expiry. */
@Composable
private fun HeaderCard(state: SubscriptionTrafficUiState) {
    val used = state.currentUpload + state.currentDownload
    val points = state.points

    TuxunCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    MaterialTheme.colorScheme.primary,
                                    MaterialTheme.colorScheme.tertiary,
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            DesignR.drawable.ic_baseline_show_chart,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = state.profileName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }

            if (points.isNotEmpty() && !state.noHistory) {
                Spacer(modifier = Modifier.height(6.dp))
                val spanDays =
                    (points.last().epochDay - points.first().epochDay + 1)
                        .toInt()
                Text(
                    text = stringResource(
                        R.string.subscription_traffic_range,
                        formatDay(points.first().epochDay),
                        formatDay(points.last().epochDay),
                        spanDays,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!state.noHistory) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = if (state.currentTotal > 0) {
                            stringResource(
                                R.string.subscription_traffic_used_of_total,
                                used.toBytesString(),
                                state.currentTotal.toBytesString(),
                            )
                        } else {
                            stringResource(
                                R.string.subscription_traffic_used_only,
                                used.toBytesString(),
                            )
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.currentTotal > 0) {
                        val percent =
                            (used * 100 / state.currentTotal).toInt()
                        Text(
                            text = stringResource(
                                R.string.subscription_traffic_percent,
                                percent,
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (state.currentTotal > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val fraction =
                        (used.toFloat() / state.currentTotal.toFloat())
                            .coerceIn(0f, 1f)
                    val animated by animateFloatAsState(
                        targetValue = fraction,
                        animationSpec = tuxunProgressSpec(animStyle()),
                        label = "trafficProgress",
                    )
                    LinearProgressIndicator(
                        progress = { animated },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                }

                if (state.currentExpire > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val expiry = SimpleDateFormat(
                        "yyyy-MM-dd",
                        Locale.getDefault(),
                    ).format(Date(state.currentExpire))
                    Text(
                        text = stringResource(
                            R.string.subscription_expires,
                            expiry,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun Footnote() {
    Column {
        Text(
            text = stringResource(R.string.subscription_traffic_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(
                R.string.subscription_traffic_reset_note,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

/** Mode switch + chart card + legend + selected-day info bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChartSection(state: SubscriptionTrafficUiState) {
    val points = state.points
    var mode by remember { mutableStateOf(TrafficMode.Both) }
    var selectedIndex by remember(points) {
        mutableIntStateOf(points.lastIndex)
    }

    val fullStart = points.first().epochDay - 0.5
    val fullEnd = points.last().epochDay + 0.5
    val fullSpan = max(fullEnd - fullStart, 1.0)
    var viewStart by remember(points) { mutableDoubleStateOf(fullStart) }
    var viewEnd by remember(points) { mutableDoubleStateOf(fullEnd) }
    var canvasWidthPx by remember { mutableStateOf(0f) }

    val density = LocalDensity.current
    val leftPadPx = with(density) { 54.dp.toPx() }
    val rightPadPx = with(density) { 14.dp.toPx() }

    fun clampView(start: Double, span: Double) {
        val clampedSpan = span.coerceIn(fullSpan / 50.0, fullSpan)
        val clampedStart = start.coerceIn(
            fullStart,
            fullEnd - clampedSpan,
        )
        viewStart = clampedStart
        viewEnd = clampedStart + clampedSpan
    }

    fun resetView() {
        viewStart = fullStart
        viewEnd = fullEnd
        selectedIndex = points.lastIndex
    }

    fun selectAt(xPx: Float) {
        val plotWidth = canvasWidthPx - leftPadPx - rightPadPx
        if (plotWidth <= 0f) return
        val span = viewEnd - viewStart
        val day = viewStart + (xPx - leftPadPx) / plotWidth * span
        selectedIndex = points.indices.minByOrNull {
            abs(points[it].epochDay - day)
        } ?: points.lastIndex
    }

    fun panBy(dxPx: Float) {
        val plotWidth = canvasWidthPx - leftPadPx - rightPadPx
        if (plotWidth <= 0f) return
        val span = viewEnd - viewStart
        clampView(viewStart - dxPx / plotWidth * span, span)
    }

    fun zoomPan(centroidXPx: Float, panPx: Float, zoom: Float) {
        val plotWidth = canvasWidthPx - leftPadPx - rightPadPx
        if (plotWidth <= 0f || zoom <= 0f) return
        val span = viewEnd - viewStart
        val anchorFraction = (centroidXPx - leftPadPx) / plotWidth
        val anchorDay = viewStart + anchorFraction * span
        val newSpan = (span / zoom).coerceIn(fullSpan / 50.0, fullSpan)
        clampView(
            anchorDay - anchorFraction * newSpan -
                panPx / plotWidth * newSpan,
            newSpan,
        )
    }

    val modes = listOf(
        TrafficMode.Both to R.string.subscription_traffic_mode_both,
        TrafficMode.Total to R.string.subscription_traffic_mode_total,
        TrafficMode.Upload to R.string.subscription_traffic_mode_upload,
        TrafficMode.Download to
            R.string.subscription_traffic_mode_download,
    )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            modes.forEachIndexed { index, (value, labelRes) ->
                SegmentedButton(
                    selected = mode == value,
                    onClick = { mode = value },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = modes.size,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(labelRes),
                        maxLines = 1,
                    )
                }
            }
        }

        TuxunCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                LegendRow(points, mode)
                Spacer(modifier = Modifier.height(10.dp))
                TrafficChart(
                    points = points,
                    mode = mode,
                    viewStart = viewStart,
                    viewEnd = viewEnd,
                    selectedIndex = selectedIndex,
                    leftPadPx = leftPadPx,
                    rightPadPx = rightPadPx,
                    onCanvasWidth = { canvasWidthPx = it },
                    onTap = { selectAt(it) },
                    onDoubleTap = { resetView() },
                    onPan = { panBy(it) },
                    onZoomPan = { centroidX, pan, zoom ->
                        zoomPan(centroidX, pan, zoom)
                    },
                )
                Spacer(modifier = Modifier.height(12.dp))
                SelectedDayBar(points, selectedIndex)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.subscription_traffic_gesture_hint,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LegendRow(
    points: List<SubscriptionTrafficStore.Point>,
    mode: TrafficMode,
) {
    val last = points.last()
    val entries: List<Triple<Color, Int, Long>> = when (mode) {
        TrafficMode.Both -> listOf(
            Triple(
                MaterialTheme.colorScheme.primary,
                R.string.traffic_download,
                last.download,
            ),
            Triple(
                MaterialTheme.colorScheme.tertiary,
                R.string.traffic_upload,
                last.upload,
            ),
        )
        TrafficMode.Total -> listOf(
            Triple(
                MaterialTheme.colorScheme.primary,
                R.string.subscription_traffic_mode_total,
                last.used,
            ),
        )
        TrafficMode.Upload -> listOf(
            Triple(
                MaterialTheme.colorScheme.tertiary,
                R.string.traffic_upload,
                last.upload,
            ),
        )
        TrafficMode.Download -> listOf(
            Triple(
                MaterialTheme.colorScheme.primary,
                R.string.traffic_download,
                last.download,
            ),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        entries.forEach { (color, labelRes, value) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(color),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = value.toBytesString(),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** Date / upload / download / total / that day's increase. */
@Composable
private fun SelectedDayBar(
    points: List<SubscriptionTrafficStore.Point>,
    selectedIndex: Int,
) {
    val point = points[selectedIndex.coerceIn(0, points.lastIndex)]

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = formatDay(point.epochDay),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            DayValue(
                labelRes = R.string.traffic_upload,
                value = point.upload.toBytesString(),
                modifier = Modifier.weight(1f),
            )
            DayValue(
                labelRes = R.string.traffic_download,
                value = point.download.toBytesString(),
                modifier = Modifier.weight(1f),
            )
            DayValue(
                labelRes = R.string.subscription_traffic_mode_total,
                value = point.used.toBytesString(),
                modifier = Modifier.weight(1f),
            )
            DayValue(
                labelRes = R.string.subscription_traffic_day_gain_label,
                value = if (selectedIndex <= 0) {
                    "—"
                } else {
                    stringResource(
                        R.string.subscription_traffic_day_gain,
                        dailyGain(points, selectedIndex).toBytesString(),
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DayValue(labelRes: Int, value: String, modifier: Modifier) {
    Column(modifier = modifier) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/**
 * The chart itself: hand-drawn Canvas, Catmull-Rom smoothed
 * cumulative curves with gradient area fills, 4 grid lines with
 * byte labels, adaptive date ticks, end-point halo, crosshair on
 * the selected day. Gestures: horizontal drag pans, pinch zooms
 * the X range (1x-50x, Y refits), double-tap resets, tap /
 * long-press selects a day; a mostly-vertical drag is left to the
 * page scroll (direction lock).
 */
@Composable
private fun TrafficChart(
    points: List<SubscriptionTrafficStore.Point>,
    mode: TrafficMode,
    viewStart: Double,
    viewEnd: Double,
    selectedIndex: Int,
    leftPadPx: Float,
    rightPadPx: Float,
    onCanvasWidth: (Float) -> Unit,
    onTap: (Float) -> Unit,
    onDoubleTap: () -> Unit,
    onPan: (Float) -> Unit,
    onZoomPan: (Float, Float, Float) -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    val series: List<Pair<Color, List<Long>>> = when (mode) {
        TrafficMode.Both -> listOf(
            primary to points.map { it.download },
            tertiary to points.map { it.upload },
        )
        TrafficMode.Total -> listOf(primary to points.map { it.used })
        TrafficMode.Upload -> listOf(tertiary to points.map { it.upload })
        TrafficMode.Download ->
            listOf(primary to points.map { it.download })
    }

    // Entrance reveal, replayed (shorter) on every mode switch so
    // the new curve visibly draws itself in.
    val reveal = remember { Animatable(0f) }
    var firstReveal by remember { mutableStateOf(true) }
    LaunchedEffect(mode, points) {
        if (firstReveal) {
            firstReveal = false
            reveal.snapTo(0f)
        } else {
            reveal.snapTo(0.2f)
        }
        reveal.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 650,
                easing = FastOutSlowInEasing,
            ),
        )
    }

    val summary = stringResource(
        R.string.subscription_traffic_chart_summary,
        formatDay(points.first().epochDay),
        formatDay(points.last().epochDay),
        points.first().used.toBytesString(),
        points.last().used.toBytesString(),
    )

    val density = LocalDensity.current
    val axisPaint = remember(axisColor, density) {
        Paint().apply {
            isAntiAlias = true
            textSize = with(density) { 11.dp.toPx() }
            color = axisColor.toArgb()
        }
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(264.dp)
            .semantics { contentDescription = summary }
            .pointerInput(points) {
                detectTapGestures(
                    onTap = { onTap(it.x) },
                    onLongPress = { onTap(it.x) },
                    onDoubleTap = { onDoubleTap() },
                )
            }
            .pointerInput(points) {
                awaitPointerEventScope {
                    while (true) {
                        var down = awaitFirstDown(
                            requireUnconsumed = false,
                        )
                        var decided = false
                        var prevCentroid: Offset? = null
                        var prevDistance = 0f
                        var prevCount = 1

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter {
                                it.pressed
                            }
                            if (pressed.isEmpty()) break

                            if (pressed.size >= 2) {
                                decided = true
                                val a = pressed[0].position
                                val b = pressed[1].position
                                val centroid = Offset(
                                    (a.x + b.x) / 2f,
                                    (a.y + b.y) / 2f,
                                )
                                val distance = hypot(
                                    a.x - b.x,
                                    a.y - b.y,
                                )
                                val previous = prevCentroid
                                if (prevCount >= 2 && previous != null &&
                                    prevDistance > 0f
                                ) {
                                    onZoomPan(
                                        centroid.x,
                                        centroid.x - previous.x,
                                        distance / prevDistance,
                                    )
                                }
                                prevCentroid = centroid
                                prevDistance = distance
                                prevCount = pressed.size
                                pressed.forEach { it.consume() }
                            } else {
                                val change = pressed[0]
                                if (prevCount >= 2) {
                                    // One finger lifted out of a
                                    // pinch: re-anchor so the
                                    // remaining finger pans from
                                    // where it is, not from the
                                    // original touch-down.
                                    down = change
                                    prevCentroid = null
                                }
                                if (!decided) {
                                    val dx = change.position.x -
                                        down.position.x
                                    val dy = change.position.y -
                                        down.position.y
                                    if (hypot(dx, dy) >
                                        viewConfiguration.touchSlop
                                    ) {
                                        if (abs(dx) >= abs(dy)) {
                                            decided = true
                                        } else {
                                            // Mostly vertical:
                                            // hand the gesture to
                                            // the page scroll.
                                            break
                                        }
                                    }
                                }
                                if (decided) {
                                    onPan(change.positionChange().x)
                                    change.consume()
                                }
                                prevCount = 1
                            }
                        }
                    }
                }
            },
    ) {
        onCanvasWidth(size.width)

        val topPad = 14.dp.toPx()
        val bottomPad = 26.dp.toPx()
        val plotLeft = leftPadPx
        val plotRight = size.width - rightPadPx
        val plotTop = topPad
        val plotBottom = size.height - bottomPad
        val plotWidth = max(plotRight - plotLeft, 1f)
        val plotHeight = max(plotBottom - plotTop, 1f)
        val span = max(viewEnd - viewStart, 0.001)

        fun xFor(day: Double): Float =
            plotLeft + ((day - viewStart) / span).toFloat() * plotWidth

        // Y range from the visible window (plus one neighbour on
        // each side), so zooming refits the axis.
        val visibleIndices = points.indices.filter {
            points[it].epochDay >= viewStart - 1 &&
                points[it].epochDay <= viewEnd + 1
        }.ifEmpty { points.indices.toList() }
        var yMin = Long.MAX_VALUE
        var yMax = Long.MIN_VALUE
        series.forEach { (_, values) ->
            visibleIndices.forEach { index ->
                yMin = min(yMin, values[index])
                yMax = max(yMax, values[index])
            }
        }
        if (yMax <= yMin) {
            val bump = max(yMax / 10, 1L)
            yMax += bump
            yMin = max(yMin - bump, 0L)
        }
        val yRange = (yMax - yMin).toDouble()
        val yLow = max(yMin - yRange * 0.08, 0.0)
        val yHigh = yMax + yRange * 0.12

        fun yFor(value: Long): Float {
            val fraction = (value - yLow) / (yHigh - yLow)
            return plotBottom - fraction.toFloat() * plotHeight
        }

        // Grid: 4 lines with byte labels.
        axisPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..3) {
            val fraction = i / 3f
            val y = plotBottom - fraction * plotHeight
            drawLine(
                color = gridColor.copy(alpha = 0.55f),
                start = Offset(plotLeft, y),
                end = Offset(plotRight, y),
                strokeWidth = 1.dp.toPx(),
                pathEffect = if (i == 0) {
                    null
                } else {
                    PathEffect.dashPathEffect(
                        floatArrayOf(4.dp.toPx(), 4.dp.toPx()),
                    )
                },
            )
            val labelValue =
                (yLow + fraction * (yHigh - yLow)).toLong()
            drawContext.canvas.nativeCanvas.drawText(
                labelValue.toBytesString(),
                plotLeft - 8.dp.toPx(),
                y + axisPaint.textSize / 3f,
                axisPaint,
            )
        }

        // Date ticks, step chosen for the visible span.
        val steps = listOf(1L, 2L, 3L, 7L, 14L, 30L, 60L, 90L, 180L, 365L)
        val step = steps.firstOrNull { span / it <= 5.0 } ?: 365L
        val pattern = when {
            span > 370 -> "yy/M"
            span > 62 -> "M/d"
            else -> "M/d"
        }
        axisPaint.textAlign = Paint.Align.CENTER
        var tickDay = (viewStart / step).toLong() * step
        if (tickDay < viewStart) tickDay += step
        while (tickDay <= viewEnd) {
            val x = xFor(tickDay.toDouble())
            if (x in plotLeft..plotRight) {
                drawContext.canvas.nativeCanvas.drawText(
                    formatDayShort(tickDay, pattern),
                    x,
                    size.height - 6.dp.toPx(),
                    axisPaint,
                )
            }
            tickDay += step
        }

        // Curves, clipped to the plot and to the reveal front.
        clipRect(
            left = plotLeft,
            top = 0f,
            right = plotLeft + plotWidth * reveal.value,
            bottom = size.height,
        ) {
            // Draw indices: visible window plus one neighbour each
            // side so the smoothed line enters/exits cleanly.
            val firstVisible = visibleIndices.first()
            val lastVisible = visibleIndices.last()
            val drawFrom = max(firstVisible - 1, 0)
            val drawTo = min(lastVisible + 1, points.lastIndex)

            series.forEach { (color, values) ->
                val pts = (drawFrom..drawTo).map { index ->
                    Offset(
                        xFor(points[index].epochDay.toDouble()),
                        yFor(values[index]),
                    )
                }
                if (pts.size < 2) return@forEach

                val line = smoothPath(pts)
                val area = Path().apply {
                    addPath(line)
                    lineTo(pts.last().x, plotBottom)
                    lineTo(pts.first().x, plotBottom)
                    close()
                }
                drawPath(
                    path = area,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            color.copy(alpha = 0.30f),
                            color.copy(alpha = 0.0f),
                        ),
                        startY = plotTop,
                        endY = plotBottom,
                    ),
                )
                drawPath(
                    path = line,
                    color = color,
                    style = Stroke(
                        width = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )

                // End-point dot with a soft halo, when in view.
                val endPoint = Offset(
                    xFor(points.last().epochDay.toDouble()),
                    yFor(values.last()),
                )
                if (endPoint.x in plotLeft..plotRight) {
                    drawCircle(
                        color = color.copy(alpha = 0.18f),
                        radius = 10.dp.toPx(),
                        center = endPoint,
                    )
                    drawCircle(
                        color = color,
                        radius = 4.dp.toPx(),
                        center = endPoint,
                    )
                    drawCircle(
                        color = Color.White,
                        radius = 1.8.dp.toPx(),
                        center = endPoint,
                    )
                }
            }
        }

        // Crosshair on the selected day.
        val selected = points[selectedIndex.coerceIn(0, points.lastIndex)]
        val selectedX = xFor(selected.epochDay.toDouble())
        if (selectedX in plotLeft..plotRight) {
            drawLine(
                color = axisColor.copy(alpha = 0.6f),
                start = Offset(selectedX, plotTop),
                end = Offset(selectedX, plotBottom),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(5.dp.toPx(), 4.dp.toPx()),
                ),
            )
            series.forEach { (color, values) ->
                val center = Offset(
                    selectedX,
                    yFor(values[selectedIndex]),
                )
                drawCircle(
                    color = color.copy(alpha = 0.20f),
                    radius = 9.dp.toPx(),
                    center = center,
                )
                drawCircle(
                    color = color,
                    radius = 4.5.dp.toPx(),
                    center = center,
                )
                drawCircle(
                    color = Color.White,
                    radius = 2.dp.toPx(),
                    center = center,
                )
            }
        }
    }
}

/** Catmull-Rom spline through [pts], expressed as cubic Beziers. */
private fun smoothPath(pts: List<Offset>): Path {
    val path = Path()
    path.moveTo(pts.first().x, pts.first().y)
    for (i in 0 until pts.size - 1) {
        val p0 = pts[max(i - 1, 0)]
        val p1 = pts[i]
        val p2 = pts[i + 1]
        val p3 = pts[min(i + 2, pts.lastIndex)]
        val c1 = Offset(
            p1.x + (p2.x - p0.x) / 6f,
            p1.y + (p2.y - p0.y) / 6f,
        )
        val c2 = Offset(
            p2.x - (p3.x - p1.x) / 6f,
            p2.y - (p3.y - p1.y) / 6f,
        )
        path.cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
    }
    return path
}

/** 2x2 statistics: period increase, daily average, peak, days. */
@Composable
private fun StatsSection(state: SubscriptionTrafficUiState) {
    val points = state.points
    val gains = (1..points.lastIndex).map { dailyGain(points, it) }
    val periodGain = gains.sum()
    val spanDays = max(
        points.last().epochDay - points.first().epochDay,
        1L,
    )
    val dailyAverage = periodGain / spanDays
    val peakIndex = gains.indices.maxByOrNull { gains[it] }
        ?.plus(1) ?: points.lastIndex

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCard(
                labelRes = R.string.subscription_traffic_stat_period,
                value = periodGain.toBytesString(),
                modifier = Modifier.weight(1f),
            )
            StatCard(
                labelRes = R.string.subscription_traffic_stat_daily,
                value = dailyAverage.toBytesString(),
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCard(
                labelRes = R.string.subscription_traffic_stat_peak,
                value = dailyGain(points, peakIndex).toBytesString(),
                caption = formatDay(points[peakIndex].epochDay),
                modifier = Modifier.weight(1f),
            )
            StatCard(
                labelRes = R.string.subscription_traffic_stat_days,
                value = stringResource(
                    R.string.subscription_traffic_stat_days_value,
                    points.size,
                ),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun StatCard(
    labelRes: Int,
    value: String,
    caption: String? = null,
    modifier: Modifier = Modifier,
) {
    TuxunCard(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            if (caption != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = caption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Gradient medallion shared by the empty / disabled / intro art. */
@Composable
private fun GradientMedallion(
    iconRes: Int,
    size: androidx.compose.ui.unit.Dp,
    iconSize: androidx.compose.ui.unit.Dp,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(
                Brush.linearGradient(
                    listOf(
                        MaterialTheme.colorScheme.primary,
                        MaterialTheme.colorScheme.tertiary,
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Empty state (0 or 1 recorded points): medallion, a dashed
 * placeholder curve waiting for real data, and the current used
 * figure so the page still says something true today.
 */
@Composable
private fun EmptyCard(state: SubscriptionTrafficUiState) {
    val used = state.currentUpload + state.currentDownload
    val placeholderColor = MaterialTheme.colorScheme.primary
    val dotColor = MaterialTheme.colorScheme.tertiary

    TuxunCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GradientMedallion(
                iconRes = DesignR.drawable.ic_baseline_show_chart,
                size = 76.dp,
                iconSize = 38.dp,
            )
            Spacer(modifier = Modifier.height(16.dp))

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(84.dp),
            ) {
                val w = size.width
                val h = size.height
                val pts = listOf(
                    Offset(w * 0.04f, h * 0.82f),
                    Offset(w * 0.24f, h * 0.66f),
                    Offset(w * 0.42f, h * 0.72f),
                    Offset(w * 0.60f, h * 0.44f),
                    Offset(w * 0.78f, h * 0.34f),
                    Offset(w * 0.96f, h * 0.12f),
                )
                val area = Path().apply {
                    addPath(smoothPath(pts))
                    lineTo(pts.last().x, h)
                    lineTo(pts.first().x, h)
                    close()
                }
                drawPath(
                    path = area,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            placeholderColor.copy(alpha = 0.16f),
                            placeholderColor.copy(alpha = 0.0f),
                        ),
                        startY = 0f,
                        endY = h,
                    ),
                )
                drawPath(
                    path = smoothPath(pts),
                    color = placeholderColor.copy(alpha = 0.55f),
                    style = Stroke(
                        width = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(8.dp.toPx(), 7.dp.toPx()),
                        ),
                    ),
                )
                pts.forEach { point ->
                    drawCircle(
                        color = dotColor.copy(alpha = 0.75f),
                        radius = 3.5.dp.toPx(),
                        center = point,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(
                    R.string.subscription_traffic_empty_title,
                ),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(
                    if (state.points.size == 1) {
                        R.string.subscription_traffic_empty_one_point
                    } else {
                        R.string.subscription_traffic_empty_body
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        R.string.subscription_traffic_current_used,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = used.toBytesString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** "Don't record traffic history" is on: explain, offer the door. */
@Composable
private fun DisabledCard(onOpenMorePrivacy: () -> Unit) {
    TuxunCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GradientMedallion(
                iconRes = DesignR.drawable.ic_baseline_shield,
                size = 76.dp,
                iconSize = 38.dp,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(
                    R.string.subscription_traffic_disabled_title,
                ),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(
                    R.string.subscription_traffic_disabled_body,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(18.dp))
            val interaction = remember { MutableInteractionSource() }
            Button(
                onClick = onOpenMorePrivacy,
                interactionSource = interaction,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .tuxunPressScale(interaction, pressedScale = 0.97f),
            ) {
                Text(
                    text = stringResource(
                        R.string.subscription_traffic_disabled_button,
                    ),
                )
            }
        }
    }
}

/**
 * First-visit intro, shown exactly once: plain words, no scare
 * tactics. Only the "Got it" button marks it seen; the back key
 * (and the back arrow) just closes the page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionTrafficIntroScreen(
    onGotIt: () -> Unit,
    onBack: () -> Unit,
) {
    val points = listOf(
        Triple(
            DesignR.drawable.ic_baseline_extension,
            R.string.subscription_traffic_intro_point0_title,
            R.string.subscription_traffic_intro_point0_body,
        ),
        Triple(
            DesignR.drawable.ic_baseline_assignment,
            R.string.subscription_traffic_intro_point1_title,
            R.string.subscription_traffic_intro_point1_body,
        ),
        Triple(
            DesignR.drawable.ic_baseline_hide,
            R.string.subscription_traffic_intro_point2_title,
            R.string.subscription_traffic_intro_point2_body,
        ),
        Triple(
            DesignR.drawable.ic_baseline_shield,
            R.string.subscription_traffic_intro_point3_title,
            R.string.subscription_traffic_intro_point3_body,
        ),
        Triple(
            DesignR.drawable.ic_baseline_settings,
            R.string.subscription_traffic_intro_point4_title,
            R.string.subscription_traffic_intro_point4_body,
        ),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = "") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(
                                DesignR.drawable.ic_baseline_arrow_back,
                            ),
                            contentDescription = stringResource(
                                R.string.subscription_traffic_back,
                            ),
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .tuxunPageEnter(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "intro_head") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .tuxunStagger(0),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    GradientMedallion(
                        iconRes =
                            DesignR.drawable.ic_baseline_show_chart,
                        size = 96.dp,
                        iconSize = 48.dp,
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(
                        text = stringResource(
                            R.string.subscription_traffic_intro_title,
                        ),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.subscription_traffic_intro_subtitle,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item(key = "intro_points") {
                TuxunCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .tuxunStagger(1),
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        points.forEachIndexed { index, point ->
                            if (index > 0) {
                                Spacer(modifier = Modifier.height(18.dp))
                            }
                            Row {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            MaterialTheme.colorScheme
                                                .primaryContainer,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            point.first,
                                        ),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme
                                            .onPrimaryContainer,
                                        modifier = Modifier.size(21.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(point.second),
                                        style = MaterialTheme.typography
                                            .titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(
                                        modifier = Modifier.height(3.dp),
                                    )
                                    Text(
                                        text = stringResource(point.third),
                                        style = MaterialTheme.typography
                                            .bodyMedium,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "intro_button") {
                val interaction = remember { MutableInteractionSource() }
                Button(
                    onClick = onGotIt,
                    interactionSource = interaction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .tuxunStagger(2)
                        .tuxunPressScale(
                            interaction,
                            pressedScale = 0.97f,
                        ),
                ) {
                    Text(
                        text = stringResource(
                            R.string.subscription_traffic_intro_got_it,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}
