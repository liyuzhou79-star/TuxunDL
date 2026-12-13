package com.tuxundl.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Shared input widgets for the app lock (1.5.0): the 3×3 pattern pad
 * and the numeric keypad, used by both the unlock screen and the
 * setup flow in settings so the two feel identical.
 */

/**
 * Nine-dot pattern pad. Reports the visited dot indices when the
 * finger lifts; jumping over an unvisited middle dot adds it first,
 * like the system pattern lock. Bump [resetSignal] to clear the
 * drawing (e.g. after a failed attempt has been shown).
 */
@Composable
fun PatternPad(
    onPatternComplete: (List<Int>) -> Unit,
    onDotAdded: () -> Unit,
    error: Boolean,
    resetSignal: Int,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val selected = remember { mutableStateListOf<Int>() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    var sizePx by remember { mutableStateOf(0) }

    LaunchedEffect(resetSignal) {
        selected.clear()
        finger = null
    }

    val lineColor = if (error) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val ringColor = MaterialTheme.colorScheme.outlineVariant
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant

    fun centerOf(index: Int, size: Int): Offset {
        val cell = size / 3f
        return Offset(
            x = (index % 3 + 0.5f) * cell,
            y = (index / 3 + 0.5f) * cell,
        )
    }

    fun tryAdd(position: Offset) {
        if (sizePx == 0) return

        val cell = sizePx / 3f
        val hitRadius = cell * 0.42f
        var best = -1
        var bestDist = Float.MAX_VALUE

        for (index in 0 until 9) {
            if (index in selected) continue
            val dist = (centerOf(index, sizePx) - position).getDistance()
            if (dist < bestDist) {
                bestDist = dist
                best = index
            }
        }
        if (best < 0 || bestDist > hitRadius) return

        // Leaping over the middle dot of a straight two-step move
        // selects it first (rows, columns and diagonals alike).
        val last = selected.lastOrNull()
        if (last != null) {
            val dRow = abs(best / 3 - last / 3)
            val dCol = abs(best % 3 - last % 3)
            if ((dRow == 2 && dCol == 0) || (dRow == 0 && dCol == 2) ||
                (dRow == 2 && dCol == 2)
            ) {
                val middle = ((best / 3 + last / 3) / 2) * 3 +
                    (best % 3 + last % 3) / 2
                if (middle !in selected) {
                    selected += middle
                    onDotAdded()
                }
            }
        }

        selected += best
        onDotAdded()
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .alpha(if (enabled) 1f else 0.4f)
            .onSizeChanged { sizePx = it.width }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    selected.clear()
                    finger = down.position
                    tryAdd(down.position)

                    do {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull {
                            it.id == down.id
                        } ?: break
                        if (change.pressed) {
                            finger = change.position
                            tryAdd(change.position)
                        }
                    } while (event.changes.any { it.pressed })

                    finger = null
                    if (selected.isNotEmpty()) {
                        onPatternComplete(selected.toList())
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (sizePx == 0) return@Canvas

            // Trail through the visited dots, then out to the finger.
            if (selected.isNotEmpty()) {
                val points = selected.map { centerOf(it, sizePx) }
                for (i in 0 until points.size - 1) {
                    drawLine(
                        color = lineColor.copy(alpha = 0.75f),
                        start = points[i],
                        end = points[i + 1],
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
                val tip = finger
                if (tip != null) {
                    drawLine(
                        color = lineColor.copy(alpha = 0.75f),
                        start = points.last(),
                        end = tip,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }

            for (index in 0 until 9) {
                val center = centerOf(index, sizePx)
                val active = index in selected
                drawCircle(
                    color = if (active) lineColor else ringColor,
                    radius = if (active) 13.dp.toPx() else 11.dp.toPx(),
                    center = center,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = 2.dp.toPx(),
                    ),
                )
                drawCircle(
                    color = if (active) lineColor else dotColor,
                    radius = if (active) 6.dp.toPx() else 4.dp.toPx(),
                    center = center,
                )
            }
        }
    }
}

/** PIN progress dots: one slot per digit of a 4–6 digit code. */
@Composable
fun PinDots(
    count: Int,
    error: Boolean,
    modifier: Modifier = Modifier,
    maxDots: Int = 6,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (index in 0 until maxDots) {
            val filled = index < count
            Box(
                modifier = Modifier
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            !filled -> MaterialTheme.colorScheme.outlineVariant
                            error -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
                        },
                    ),
            )
        }
    }
}

/** Round-key numeric pad: 1–9, then a blank, 0 and backspace. */
@Composable
fun PinPad(
    onDigit: (Int) -> Unit,
    onBackspace: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    // TV initial focus: when given, the "1" key carries this
    // requester so the lock screen can land the D-pad on the pad.
    firstKeyFocusRequester: FocusRequester? = null,
) {
    Column(
        modifier = modifier.alpha(if (enabled) 1f else 0.4f),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        listOf(
            listOf(1, 2, 3),
            listOf(4, 5, 6),
            listOf(7, 8, 9),
        ).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                row.forEach { digit ->
                    PinKey(
                        label = digit.toString(),
                        enabled = enabled,
                        modifier = if (digit == 1 &&
                            firstKeyFocusRequester != null
                        ) {
                            Modifier.focusRequester(firstKeyFocusRequester)
                        } else {
                            Modifier
                        },
                    ) {
                        onDigit(digit)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Box(modifier = Modifier.size(62.dp))
            PinKey(label = "0", enabled = enabled) { onDigit(0) }
            PinKey(label = "⌫", enabled = enabled) { onBackspace() }
        }
    }
}

@Composable
private fun PinKey(
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(62.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            // Remote focus ring (TV): the D-pad position on the
            // PIN pad must be unmistakable from the sofa; focus
            // never happens under touch input.
            .tvFocusBorder(CircleShape, width = 3.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

/**
 * Adds [dot] to a pattern selection with the same leap rule as
 * [PatternPad]: jumping straight over an unvisited middle dot
 * (row, column or diagonal) selects it first. Already-selected
 * dots are ignored — a pattern never revisits a dot.
 */
fun patternSelectionWithLeap(selected: List<Int>, dot: Int): List<Int> {
    if (dot in selected) return selected
    val last = selected.lastOrNull() ?: return listOf(dot)
    val dRow = abs(dot / 3 - last / 3)
    val dCol = abs(dot % 3 - last % 3)
    if ((dRow == 2 && dCol == 0) || (dRow == 0 && dCol == 2) ||
        (dRow == 2 && dCol == 2)
    ) {
        val middle = ((dot / 3 + last / 3) / 2) * 3 +
            (dot % 3 + last % 3) / 2
        if (middle !in selected) {
            return selected + middle + dot
        }
    }
    return selected + dot
}

/**
 * Remote-operable pattern pad (TV): the same 3x3 dots as
 * [PatternPad], but each dot is a focusable click target, so a
 * D-pad user walks the pattern dot by dot and confirms with OK
 * instead of dragging. The chosen order is shown as a number in
 * each selected dot. The caller owns the selection and the
 * submit/clear buttons; the secret encoding is unchanged
 * (dot indices in order), so a pattern set by dragging on a
 * phone opens here dot by dot, and vice versa.
 */
@Composable
fun RemotePatternPad(
    selected: List<Int>,
    onDot: (Int) -> Unit,
    error: Boolean,
    enabled: Boolean = true,
    firstDotFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.alpha(if (enabled) 1f else 0.4f),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for (row in 0 until 3) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (col in 0 until 3) {
                    val index = row * 3 + col
                    val order = selected.indexOf(index)
                    val isSelected = order >= 0
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .then(
                                if (index == 0 &&
                                    firstDotFocusRequester != null
                                ) {
                                    Modifier.focusRequester(
                                        firstDotFocusRequester,
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .clip(CircleShape)
                            .background(
                                when {
                                    isSelected && error ->
                                        MaterialTheme.colorScheme.errorContainer
                                    isSelected ->
                                        MaterialTheme.colorScheme.primaryContainer
                                    else ->
                                        MaterialTheme.colorScheme.surfaceVariant
                                },
                            )
                            .tvFocusBorder(CircleShape, width = 3.dp)
                            .clickable(enabled = enabled) { onDot(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSelected) {
                            Text(
                                text = (order + 1).toString(),
                                style = MaterialTheme.typography.titleLarge,
                                color = if (error) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                },
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(
                                        MaterialTheme.colorScheme
                                            .onSurfaceVariant,
                                    ),
                            )
                        }
                    }
                }
            }
        }
    }
}
