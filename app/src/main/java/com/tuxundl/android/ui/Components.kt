package com.tuxundl.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tuxundl.android.R
import com.tuxundl.android.design.model.AnimationStyle
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.util.Haptics
import com.tuxundl.android.design.R as DesignR
import kotlin.math.roundToInt

/** Back-arrow top bar shared by all sub screens. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubTopBar(
    title: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
) {
    TopAppBar(
        title = { Text(text = title) },
        navigationIcon = {
            IconButton(
                onClick = onBack,
                modifier = Modifier.tvFocusBorder(CircleShape),
            ) {
                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_arrow_back),
                    contentDescription = stringResource(R.string.a11y_back),
                )
            }
        },
        actions = { actions() },
    )
}

@Composable
fun CategoryHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    )
}

/**
 * Text for the legacy string resources that carry light HTML markup
 * (they are CDATA strings with <strong>/<b>/<i>/<u>/<br> inside, written
 * for the old Html.fromHtml designs). <strong>/<b> become bold spans,
 * <i> italic, <u> underlined and <br> a newline; every other tag is
 * dropped, so raw markup never leaks onto a Compose screen.
 */
@Composable
fun HtmlText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Text(
        text = remember(text) { parseSimpleHtml(text) },
        style = style,
        color = color,
        modifier = modifier,
    )
}

private val HTML_TAG = Regex("<[^>]*>")

private fun parseSimpleHtml(source: String): AnnotatedString {
    val unescaped = source
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")

    return buildAnnotatedString {
        var bold = 0
        var italic = 0
        var underline = 0
        var index = 0

        fun appendText(chunk: String) {
            if (chunk.isEmpty()) return

            val style = SpanStyle(
                fontWeight = if (bold > 0) FontWeight.Bold else null,
                fontStyle = if (italic > 0) FontStyle.Italic else null,
                textDecoration = if (underline > 0) TextDecoration.Underline else null,
            )

            if (bold > 0 || italic > 0 || underline > 0) {
                withStyle(style) { append(chunk) }
            } else {
                append(chunk)
            }
        }

        for (match in HTML_TAG.findAll(unescaped)) {
            appendText(unescaped.substring(index, match.range.first))
            index = match.range.last + 1

            when (match.value.lowercase().replace(" ", "")) {
                "<strong>", "<b>" -> bold++
                "</strong>", "</b>" -> if (bold > 0) bold--
                "<i>", "<em>" -> italic++
                "</i>", "</em>" -> if (italic > 0) italic--
                "<u>" -> underline++
                "</u>" -> if (underline > 0) underline--
                "<br>", "<br/>", "</p>" -> append("\n")
                else -> Unit // drop every other tag
            }
        }

        appendText(unescaped.substring(index))
    }
}

/**
 * A settings section: the category header plus its rows grouped into
 * one outlined [TuxunCard], so every settings page shares the same
 * contour language as the home and proxy screens.
 */
@Composable
fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    CategoryHeader(text = title)
    Box(modifier = Modifier.padding(horizontal = 16.dp)) {
        TuxunCard(modifier = Modifier.fillMaxWidth()) {
            Column(content = content)
        }
    }
}

@Composable
fun SwitchRow(
    title: String,
    summary: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Remote focus ring (TV): ripple alone is too faint to
            // follow from across the room; focus never happens
            // under touch input, so phones see no change.
            .tvFocusBorder(RoundedCornerShape(12.dp))
            // Whole row is the switch for TalkBack (Role.Switch +
            // on/off state); ripple kept so touch feedback is unchanged.
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                indication = ripple(),
                interactionSource = null,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(16.dp))
        // Null handler: decorative only, the row above owns the
        // toggle, so TalkBack stops once instead of twice.
        TuxunSwitch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

@Composable
fun ValueRow(
    title: String,
    value: String?,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusBorder(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (value != null) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ClickRow(
    title: String,
    summary: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    ValueRow(
        title = title,
        value = summary,
        enabled = enabled,
        onClick = onClick,
    )
}

/**
 * A row that opens a single-choice dialog. Mirrors the old selectableList
 * preference: the current value is shown under the title, tapping opens the
 * option list and picking one applies it immediately.
 */
@Composable
fun SelectRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    var show by remember { mutableStateOf(false) }

    ValueRow(
        title = title,
        value = options.getOrNull(selectedIndex),
        enabled = enabled,
        onClick = { show = true },
    )

    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text(text = title) },
            text = {
                Column {
                    options.forEachIndexed { index, text ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .tvFocusBorder(RoundedCornerShape(12.dp))
                                .clickable {
                                    show = false
                                    onSelect(index)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Null handler: the row owns the click,
                            // so a remote stops once per option
                            // instead of twice (row + radio).
                            RadioButton(
                                selected = index == selectedIndex,
                                onClick = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = text, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { show = false }) {
                    Text(text = stringResource(DesignR.string.cancel))
                }
            },
        )
    }
}

/**
 * Text input dialog mirroring the old requestModelTextInput: OK is disabled
 * while [validator] rejects the text, and when [onReset] is given a Reset
 * button is shown (the old dialogs used it for "don't modify").
 */
@Composable
fun TextInputDialog(
    title: String,
    initial: String,
    hint: String? = null,
    errorText: String? = null,
    validator: (String) -> Boolean = { true },
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onReset: (() -> Unit)? = null,
) {
    var text by remember { mutableStateOf(initial) }
    val valid = validator(text)

    Dialog(onDismissRequest = onDismiss) {
        Card {
            // Scrollable so long multi-line text / landscape + keyboard
            // cannot push the buttons off-screen (#163).
            Column(
                modifier = Modifier
                    .overscrollVerticalScroll()
                    .padding(20.dp),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = hint?.let { { Text(text = it) } },
                    isError = !valid && errorText != null,
                    supportingText = if (!valid && errorText != null) {
                        { Text(text = errorText) }
                    } else {
                        null
                    },
                    singleLine = false,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onReset != null) {
                        TextButton(onClick = onReset) {
                            Text(text = stringResource(DesignR.string.reset))
                        }
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    TextButton(onClick = onDismiss) {
                        Text(text = stringResource(DesignR.string.cancel))
                    }
                    TextButton(
                        onClick = { onConfirm(text) },
                        enabled = valid,
                    ) {
                        Text(text = stringResource(DesignR.string.ok))
                    }
                }
            }
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title) },
        text = message?.let { { Text(text = it) } },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(DesignR.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/**
 * Full-screen list editor mirroring the old editableTextList overlay:
 * Apply returns the edited list, Reset returns null, Cancel keeps the old
 * value (signalled by simply dismissing without calling [onApply]).
 */
@Composable
fun ListEditDialog(
    title: String,
    initial: List<String>,
    onDismiss: () -> Unit,
    onApply: (List<String>?) -> Unit,
) {
    // Rows carry a stable id: duplicate values still get distinct
    // LazyColumn keys, and delete/edit act on the id, so a rapid
    // second tap on a gone row is a no-op instead of deleting the
    // next row or running past the end (#149/#164).
    var nextId by remember { mutableStateOf(initial.size.toLong()) }
    var items by remember {
        mutableStateOf(initial.mapIndexed { index, value -> index.toLong() to value })
    }
    var editId by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                @OptIn(ExperimentalMaterial3Api::class)
                TopAppBar(
                    title = { Text(text = title) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_close),
                                contentDescription = stringResource(DesignR.string.close),
                            )
                        }
                    },
                    actions = {
                        TextButton(onClick = { adding = true }) {
                            Text(text = stringResource(R.string.add))
                        }
                    },
                )
                OverscrollLazyColumn(modifier = Modifier.weight(1f)) {
                    itemsIndexed(items, key = { _, row -> row.first }) { _, row ->
                        val (rowId, item) = row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { editId = rowId }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { items = items.filterNot { it.first == rowId } },
                            ) {
                                Icon(
                                    painter = painterResource(DesignR.drawable.ic_baseline_delete),
                                    contentDescription = stringResource(DesignR.string.delete),
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { onApply(null) }) {
                        Text(text = stringResource(DesignR.string.reset))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = onDismiss) {
                        Text(text = stringResource(DesignR.string.cancel))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { onApply(items.map { it.second }) }) {
                        Text(text = stringResource(DesignR.string.ok))
                    }
                }
            }
        }
    }

    val editingRow = items.firstOrNull { it.first == editId }
    if (editingRow != null) {
        TextInputDialog(
            title = title,
            initial = editingRow.second,
            onDismiss = { editId = null },
            onConfirm = { text ->
                items = items.map { row ->
                    if (row.first == editingRow.first) row.first to text else row
                }
                editId = null
            },
        )
    }

    if (adding) {
        TextInputDialog(
            title = title,
            initial = "",
            onDismiss = { adding = false },
            onConfirm = { text ->
                if (text.isNotBlank()) {
                    items = items + (nextId to text)
                    nextId += 1
                }
                adding = false
            },
        )
    }
}

/** Full-screen key/value editor mirroring the old editableTextMap overlay. */
@Composable
fun MapEditDialog(
    title: String,
    initial: Map<String, String>,
    onDismiss: () -> Unit,
    onApply: (Map<String, String>?) -> Unit,
) {
    // Same stable-id rows as ListEditDialog (#149/#164): duplicate
    // keys/values keep distinct LazyColumn keys, delete/edit by id.
    var nextId by remember { mutableStateOf(initial.size.toLong()) }
    var entries by remember {
        mutableStateOf(
            initial.entries.mapIndexed { index, entry ->
                index.toLong() to (entry.key to entry.value)
            },
        )
    }
    var editId by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                @OptIn(ExperimentalMaterial3Api::class)
                TopAppBar(
                    title = { Text(text = title) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_close),
                                contentDescription = stringResource(DesignR.string.close),
                            )
                        }
                    },
                    actions = {
                        TextButton(onClick = { adding = true }) {
                            Text(text = stringResource(R.string.add))
                        }
                    },
                )
                OverscrollLazyColumn(modifier = Modifier.weight(1f)) {
                    itemsIndexed(entries, key = { _, row -> row.first }) { _, row ->
                        val rowId = row.first
                        val entry = row.second
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { editId = rowId }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = entry.first, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = entry.second,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = {
                                    entries = entries.filterNot { it.first == rowId }
                                },
                            ) {
                                Icon(
                                    painter = painterResource(DesignR.drawable.ic_baseline_delete),
                                    contentDescription = stringResource(DesignR.string.delete),
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { onApply(null) }) {
                        Text(text = stringResource(DesignR.string.reset))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = onDismiss) {
                        Text(text = stringResource(DesignR.string.cancel))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { onApply(entries.map { it.second }.toMap()) }) {
                        Text(text = stringResource(DesignR.string.ok))
                    }
                }
            }
        }
    }

    val editingRow = entries.firstOrNull { it.first == editId }
    if (editingRow != null) {
        PairInputDialog(
            title = title,
            initialKey = editingRow.second.first,
            initialValue = editingRow.second.second,
            onDismiss = { editId = null },
            onConfirm = { k, v ->
                entries = entries.map { row ->
                    if (row.first == editingRow.first) row.first to (k to v) else row
                }
                editId = null
            },
        )
    }

    if (adding) {
        PairInputDialog(
            title = title,
            initialKey = "",
            initialValue = "",
            onDismiss = { adding = false },
            onConfirm = { k, v ->
                entries = entries + (nextId to (k to v))
                nextId += 1
                adding = false
            },
        )
    }
}

@Composable
fun PairInputDialog(
    title: String,
    initialKey: String,
    initialValue: String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var key by remember { mutableStateOf(initialKey) }
    var value by remember { mutableStateOf(initialValue) }

    Dialog(onDismissRequest = onDismiss) {
        Card {
            // Scrollable like TextInputDialog (#163): small screens /
            // landscape + keyboard must not push the buttons off-screen.
            Column(
                modifier = Modifier
                    .overscrollVerticalScroll()
                    .padding(20.dp),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = stringResource(DesignR.string.key)) },
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = stringResource(DesignR.string.value)) },
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(text = stringResource(DesignR.string.cancel))
                    }
                    TextButton(
                        onClick = { onConfirm(key.trim(), value.trim()) },
                        enabled = key.isNotBlank() && value.isNotBlank(),
                    ) {
                        Text(text = stringResource(DesignR.string.ok))
                    }
                }
            }
        }
    }
}

/** Small coloured dot previewing a colour, drawn with the theme colour itself. */
@Composable
fun ColorDot(color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    androidx.compose.foundation.Canvas(modifier = modifier.size(28.dp)) {
        drawCircle(color = color)
    }
}

/**
 * The app-wide switch: the Material switch plus a subtle horizontal
 * stretch-and-settle when it flips, so toggling feels physical. Spring
 * stretches to 1.16x and bounces back, Soft only to 1.08x, Reduced
 * leaves the stock switch untouched.
 */
@Composable
fun TuxunSwitch(
    checked: Boolean,
    // Null = decorative switch inside a toggleable row: not separately
    // clickable/focusable, the row owns the toggle semantics.
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val style = LocalAnimStyle.current
    val stretch = remember { Animatable(1f) }
    var first by remember { mutableStateOf(true) }

    LaunchedEffect(checked) {
        if (first) {
            first = false
            return@LaunchedEffect
        }
        when (style) {
            AnimationStyle.Spring -> {
                stretch.snapTo(1f)
                stretch.animateTo(1.16f, tween(durationMillis = 80, easing = LinearEasing))
                stretch.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 520f))
            }
            AnimationStyle.Soft -> {
                stretch.snapTo(1f)
                stretch.animateTo(1.08f, tween(durationMillis = 70, easing = LinearEasing))
                stretch.animateTo(1f, spring(dampingRatio = 0.85f, stiffness = 560f))
            }
            AnimationStyle.Reduced -> Unit
        }
    }

    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier.scale(stretch.value, 1f),
    )
}

/**
 * Segmented single-choice row whose selected pill physically slides
 * between options (the Material SegmentedButton only cross-fades its
 * colours). Same contract as the old rows: labels, a selected index
 * (-1 = nothing selected) and a click callback.
 */
@Composable
fun TuxunSegmentedRow(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    // TV initial focus: when given, the selected segment (or the
    // first, while nothing is selected yet) carries this requester
    // so the page can land the D-pad focus on it at entry.
    initialFocusRequester: FocusRequester? = null,
) {
    val style = LocalAnimStyle.current
    val context = LocalContext.current
    val uiStore = remember { UiStore(context) }
    var rowWidth by remember { mutableStateOf(0) }

    val count = options.size
    val segmentWidth = if (count > 0) rowWidth / count else 0
    val indicatorTarget = selectedIndex
        .coerceIn(0, (count - 1).coerceAtLeast(0))
        .toFloat()
    val indicatorFraction by animateFloatAsState(
        targetValue = indicatorTarget,
        animationSpec = tuxunSegmentedSpec(style),
        label = "segmentedIndicator",
    )

    // Long labels (Russian / Vietnamese / Japanese mode names in
    // four or five segments) wrap to two lines; shrink the font a
    // little when the longest word would still not fit one segment
    // so nothing is truncated. Short labels keep the full size.
    val density = LocalDensity.current
    val segmentDp = if (segmentWidth > 0) {
        with(density) { segmentWidth.toDp().value }
    } else {
        0f
    }
    val longestWordDp = options.maxOfOrNull { label ->
        label.split(' ').maxOfOrNull { word ->
            word.fold(0) { acc, ch -> acc + if (ch.code > 0x2E7F) 14 else 8 }
        } ?: 0
    } ?: 0
    val labelFontSize = if (segmentDp > 0f && longestWordDp > segmentDp - 8f) {
        (14f * (segmentDp - 8f) / longestWordDp).coerceAtLeast(11f).sp
    } else {
        14.sp
    }

    // #158: the touch target is 48dp tall while the visible track
    // stays the 40dp pill it has always been — the extra 4dp above
    // and below is invisible tap area, so the look does not move.
    Box(
        modifier = modifier
            .height(48.dp)
            .onSizeChanged { rowWidth = it.width },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(20.dp),
                ),
        )

        if (selectedIndex >= 0 && segmentWidth > 0) {
            // The selected pill is a solid theme-colour chip with a
            // soft shadow (1.5.0): the old secondaryContainer fill
            // sat too close to the track colour in the custom
            // palettes, so the current choice was easy to miss.
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset((indicatorFraction * segmentWidth).roundToInt(), 0) }
                    .width(with(LocalDensity.current) { segmentWidth.toDp() })
                    .height(40.dp)
                    .padding(3.dp)
                    .shadow(
                        elevation = 3.dp,
                        shape = RoundedCornerShape(17.dp),
                        clip = false,
                    )
                    .clip(RoundedCornerShape(17.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxSize()
                .selectableGroup(),
        ) {
            options.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val segmentInteraction = remember {
                    MutableInteractionSource()
                }
                val textColor by animateColorAsState(
                    targetValue = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tuxunColorSpec(style),
                    label = "segmentedLabel",
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(
                            if (initialFocusRequester != null &&
                                index == selectedIndex.coerceAtLeast(0)
                            ) {
                                Modifier.focusRequester(
                                    initialFocusRequester,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clip(RoundedCornerShape(20.dp))
                        // Visible outline while a remote / D-pad
                        // focus sits on this segment (TV Beta);
                        // never appears under touch input.
                        .tvFocusBorder(RoundedCornerShape(20.dp))
                        // #158: real tab semantics — TalkBack reads
                        // the label (merged from the Text below) and
                        // whether this segment is the selected one.
                        // No ripple indication: the sliding pill is
                        // the press feedback, as before, and a ripple
                        // would paint outside the 40dp track.
                        .semantics(mergeDescendants = true) {}
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            indication = null,
                            interactionSource = segmentInteraction,
                            onClick = {
                                if (index != selectedIndex) {
                                    Haptics.buzz(
                                        context,
                                        uiStore,
                                        Haptics.Kind.Tap,
                                    )
                                }
                                onSelect(index)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = if (selected) {
                            MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = labelFontSize,
                                lineHeight = labelFontSize * 1.15f,
                            )
                        } else {
                            MaterialTheme.typography.labelLarge.copy(
                                fontSize = labelFontSize,
                                lineHeight = labelFontSize * 1.15f,
                            )
                        },
                        color = textColor,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}
