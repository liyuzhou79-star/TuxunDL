package com.tuxundl.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import kotlinx.coroutines.launch

/**
 * First-run onboarding (1.3.0, simplified in 1.7.6), shown by
 * MainActivity only for genuinely fresh installs: users who already
 * accepted the disclaimer on an older version count as completed
 * and never see this.
 *
 * Steps (1.7.6; paid page cut in 1.7.18): 1 language,
 * 2 disclaimer & terms, 3 add a subscription URL. Pages slide
 * horizontally with a spring and fade, the progress dots morph (the
 * active one stretches into a pill), and each step's elements
 * stagger in. The theme step and the done page were cut in 1.7.6
 * (theme lives in Settings now; the paid page was cut in 1.7.18,
 * so the subscription page's skip finishes the flow).
 *
 * Every choice persists to [UiStore] the moment it is made: the
 * language pick is applied by the host when the flow finishes (it
 * recreates into the main screen in the new language). The two
 * completion flags, though, are written only once, together, by
 * [UiStore.finishOnboarding] — a single synchronous commit, done
 * right on the tap thread inside [finish] — so killing the app the
 * instant after "Start using" / "Skip" can no longer lose them
 * (the 1.7.5 bug: two async apply() writes; the 1.7.18 bug: the
 * commit was dispatched to Dispatchers.IO, and a kill inside that
 * dispatch window lost the flags before the commit ever ran).
 */
@Composable
fun OnboardingScreen(
    store: UiStore,
    // Null when the subscription was added; otherwise the failure
    // reason (already scrubbed of the subscription address) to show
    // under the failure line (1.7.50).
    onAddSubscription: suspend (url: String, name: String) -> String?,
    onFinish: () -> Unit,
) {
    val style = animStyle()
    // #146: survive rotation / process recreation mid-flow.
    var page by rememberSaveable { mutableStateOf(0) }
    var disclaimerRead by remember { mutableStateOf(false) }
    var finishing by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val saveFailedText = stringResource(R.string.onboarding_save_failed)
    val pageCount = 3

    // Every road into the main screen runs through here (design card
    // §4): walk-through, top skip, and "skip for now" all write the
    // same two flags in one synchronous commit. Only when commit()
    // reports success does the host move on; on failure we retry
    // once, then stay on the page with a prompt — never enter the
    // main screen with unwritten flags.
    fun finish() {
        if (finishing) return
        finishing = true
        // Synchronous commit on this thread (the tap thread): the two
        // flags must be on disk before this function returns. The old
        // code only launched a coroutine and committed on
        // Dispatchers.IO — a kill in the dispatch window (tap "Skip",
        // then swipe the app from recents at once) lost the flags, so
        // onboarding came back on the next launch while everything
        // else persisted (1.7.18). commit() on this small file is a
        // few ms and runs once in the app's lifetime; retry once on
        // failure, and only enter the main screen on success.
        var ok = store.finishOnboarding()
        if (!ok) ok = store.finishOnboarding()
        finishing = false
        if (ok) {
            onFinish()
        } else {
            scope.launch { snackbarHostState.showSnackbar(saveFailedText) }
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            // Morphing progress dots, with a top "Skip" text entry on
            // every page except the disclaimer (a legal gate: it has
            // no skip road). The spacer keeps the dots centred on the
            // disclaimer page where the button is hidden.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(horizontalArrangement = Arrangement.Center) {
                        repeat(pageCount) { index ->
                            val dotWidth by animateDpAsState(
                                targetValue = if (index == page) 24.dp else 8.dp,
                                animationSpec = tuxunSizeSpec(style),
                                label = "onboardingDot",
                            )
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .height(8.dp)
                                    .width(dotWidth)
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(
                                        if (index == page) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                    ),
                            )
                        }
                    }
                }
                if (page != 1) {
                    TextButton(
                        onClick = { finish() },
                        enabled = !finishing,
                    ) {
                        Text(text = stringResource(R.string.onboarding_skip_top))
                    }
                } else {
                    Spacer(modifier = Modifier.width(64.dp))
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    val forward = targetState > initialState
                    (slideInHorizontally(
                        animationSpec = tuxunSnapSpec(style),
                    ) { width -> if (forward) width else -width } +
                        fadeIn(tuxunFadeSpec(style, entering = true))) togetherWith
                        (slideOutHorizontally(
                            animationSpec = tuxunSnapSpec(style),
                        ) { width -> if (forward) -width else width } +
                            fadeOut(tuxunFadeSpec(style, entering = false)))
                },
                label = "onboardingPage",
                modifier = Modifier.weight(1f),
            ) { current ->
                when (current) {
                    0 -> LanguageStep(store = store)
                    1 -> DisclaimerStep(
                        onReadChange = { disclaimerRead = it },
                    )
                    2 -> SubscriptionStep(
                        onAddSubscription = onAddSubscription,
                        onAdded = { finish() },
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Bottom navigation: Back on the middle steps, the
            // primary action on the right.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (page in 1..3) {
                    TextButton(
                        onClick = { page-- },
                        enabled = !finishing,
                    ) {
                        Text(text = stringResource(R.string.onboarding_back))
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                when (page) {
                    0 -> Button(onClick = { page = 1 }) {
                        Text(text = stringResource(R.string.onboarding_next))
                    }
                    1 -> Button(
                        onClick = { page = 2 },
                        enabled = disclaimerRead,
                    ) {
                        Text(text = stringResource(R.string.onboarding_agree_continue))
                    }
                    2 -> OutlinedButton(
                        onClick = { finish() },
                        enabled = !finishing,
                    ) {
                        if (finishing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(text = stringResource(R.string.onboarding_skip))
                    }
                    else -> Button(
                        onClick = { finish() },
                        enabled = !finishing,
                    ) {
                        if (finishing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(text = stringResource(R.string.onboarding_start))
                    }
                }
            }
        }
    }

}

/** A step's headline block: title plus an optional subtitle. */
@Composable
private fun StepTitle(title: String, subtitle: String?, staggerIndex: Int) {
    Column(modifier = Modifier.tuxunStagger(staggerIndex)) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
        )
        if (subtitle != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Step 1: language — the same options as the Settings picker. */
@Composable
private fun LanguageStep(store: UiStore) {
    var selected by remember { mutableStateOf(store.appLanguage) }

    fun pick(tag: String) {
        selected = tag
        store.appLanguage = tag
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .overscrollVerticalScroll(),
    ) {
        StepTitle(
            title = stringResource(R.string.onboarding_language_title),
            subtitle = stringResource(R.string.onboarding_language_subtitle),
            staggerIndex = 0,
        )
        Spacer(modifier = Modifier.height(16.dp))

        Column(modifier = Modifier.tuxunStagger(1)) {
            LanguageRow(
                name = stringResource(R.string.language_follow_system),
                selected = selected.isEmpty(),
                onClick = { pick("") },
            )
            LANGUAGE_OPTIONS.forEach { (tag, name) ->
                LanguageRow(
                    name = name,
                    selected = selected == tag,
                    onClick = { pick(tag) },
                )
            }
        }
    }
}

@Composable
private fun LanguageRow(name: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = name, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * Step 2: the disclaimer & terms. The Agree button unlocks once the
 * text has been scrolled to the end (or fits on screen outright).
 */
@Composable
private fun DisclaimerStep(onReadChange: (Boolean) -> Unit) {
    val scrollState = rememberScrollState()
    val read by remember {
        derivedStateOf { !scrollState.canScrollForward }
    }
    LaunchedEffect(read) { onReadChange(read) }

    Column(modifier = Modifier.fillMaxSize()) {
        StepTitle(
            title = stringResource(R.string.disclaimer_title),
            subtitle = null,
            staggerIndex = 0,
        )
        Spacer(modifier = Modifier.height(16.dp))

        TuxunCard(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .tuxunStagger(1),
        ) {
            Text(
                text = stringResource(R.string.disclaimer_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(16.dp)
                    .overscrollVerticalScroll(scrollState),
            )
        }

        if (!read) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.onboarding_read_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private enum class AddState { Idle, Adding, Added, Failed }

/** Step 3: add a subscription URL now, or skip from the bottom bar. */
@Composable
private fun SubscriptionStep(
    onAddSubscription: suspend (url: String, name: String) -> String?,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var addState by remember { mutableStateOf(AddState.Idle) }
    // 1.7.50: why the last add failed (scrubbed by the host), shown
    // under the generic failure line instead of swallowing it.
    var failureReason by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .overscrollVerticalScroll(),
    ) {
        StepTitle(
            title = stringResource(R.string.onboarding_sub_title),
            subtitle = stringResource(R.string.onboarding_sub_subtitle),
            staggerIndex = 0,
        )
        Spacer(modifier = Modifier.height(20.dp))

        Column(modifier = Modifier.tuxunStagger(1)) {
            PasteUrlField(
                value = url,
                onValueChange = {
                    url = it
                    if (addState == AddState.Failed) {
                        addState = AddState.Idle
                        failureReason = null
                    }
                },
                label = stringResource(R.string.onboarding_sub_url),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(text = stringResource(R.string.onboarding_sub_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = {
                    addState = AddState.Adding
                    failureReason = null
                    scope.launch {
                        // Blank name stays blank: the host falls
                        // back to the link's own name (deep-link
                        // name / node name) before the default.
                        val reason = onAddSubscription(
                            url.trim(),
                            name.trim(),
                        )
                        failureReason = reason
                        addState = if (reason == null) {
                            AddState.Added
                        } else {
                            AddState.Failed
                        }
                        if (reason == null) onAdded()
                    }
                },
                enabled = url.isNotBlank() &&
                    addState != AddState.Adding &&
                    addState != AddState.Added,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (addState == AddState.Adding) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.onboarding_sub_adding))
                } else {
                    Text(text = stringResource(R.string.onboarding_sub_add))
                }
            }

            when (addState) {
                AddState.Added -> {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.onboarding_sub_added),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                AddState.Failed -> {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.onboarding_sub_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    // The real reason under the generic line, so
                    // the user can tell a dead link from a format
                    // the core rejected (1.7.50).
                    failureReason?.takeIf { it.isNotBlank() }?.let { reason ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                else -> Unit
            }
        }
    }
}
