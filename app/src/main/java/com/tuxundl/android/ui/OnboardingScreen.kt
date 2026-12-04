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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tuxundl.android.design.R as DesignR

/**
 * First-run onboarding (1.3.0, simplified in 1.7.6), shown by
 * MainActivity only for genuinely fresh installs: users who already
 * accepted the disclaimer on an older version count as completed
 * and never see this.
 *
 * Steps (1.7.6): 1 language, 2 disclaimer & terms, 3 add a
 * subscription URL, 4 free-vs-paid explainer. Pages slide
 * horizontally with a spring and fade, the progress dots morph (the
 * active one stretches into a pill), and each step's elements
 * stagger in. The theme step and the done page were cut in 1.7.6
 * (theme lives in Settings now; "Start using" sits on the paid
 * page instead).
 *
 * Every choice persists to [UiStore] the moment it is made: the
 * language pick is applied by the host when the flow finishes (it
 * recreates into the main screen in the new language). The two
 * completion flags, though, are written only once, together, by
 * [UiStore.finishOnboarding] — a single synchronous commit — so
 * killing the app the instant after "Start using" / "Skip" can no
 * longer lose them (the 1.7.5 bug: two async apply() writes).
 */
@Composable
fun OnboardingScreen(
    store: UiStore,
    onAddSubscription: suspend (url: String, name: String) -> Boolean,
    onFinish: () -> Unit,
) {
    val style = animStyle()
    var page by remember { mutableStateOf(0) }
    var disclaimerRead by remember { mutableStateOf(false) }
    var showPaywall by remember { mutableStateOf(false) }
    var finishing by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val saveFailedText = stringResource(R.string.onboarding_save_failed)
    val pageCount = 4

    // Every road into the main screen runs through here (design card
    // §4): walk-through, top skip, and "skip for now" all write the
    // same two flags in one synchronous commit. Only when commit()
    // reports success does the host move on; on failure we retry
    // once, then stay on the page with a prompt — never enter the
    // main screen with unwritten flags.
    fun finish() {
        if (finishing) return
        finishing = true
        scope.launch {
            var ok = withContext(Dispatchers.IO) { store.finishOnboarding() }
            if (!ok) ok = withContext(Dispatchers.IO) { store.finishOnboarding() }
            finishing = false
            if (ok) {
                onFinish()
            } else {
                snackbarHostState.showSnackbar(saveFailedText)
            }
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
                        onAdded = { page = 3 },
                    )
                    else -> PaidStep(onLearnMore = { showPaywall = true })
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

    // "Learn more" opens the full paywall (1.7.5); coming back from
    // it stays on this page, ready for "Start using".
    if (showPaywall) {
        PaywallDialog(
            onClose = { showPaywall = false },
            onUnlocked = { showPaywall = false },
        )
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
            .verticalScroll(rememberScrollState()),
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
                    .verticalScroll(scrollState),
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
    onAddSubscription: suspend (url: String, name: String) -> Boolean,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var addState by remember { mutableStateOf(AddState.Idle) }
    val defaultName = stringResource(DesignR.string.new_profile)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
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
                    if (addState == AddState.Failed) addState = AddState.Idle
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
                    scope.launch {
                        val ok = onAddSubscription(
                            url.trim(),
                            name.ifBlank { defaultName },
                        )
                        addState = if (ok) AddState.Added else AddState.Failed
                        if (ok) onAdded()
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
                }
                else -> Unit
            }
        }
    }
}

/**
 * Step 4: free-vs-paid explainer (1.7.6, design card §3). Only a
 * one-line summary and a "Learn more" door into the full paywall —
 * no QR code, no order code, no redeem box lives on this page.
 */
@Composable
private fun PaidStep(onLearnMore: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        StepTitle(
            title = stringResource(R.string.onboarding_paid_title),
            subtitle = stringResource(R.string.onboarding_paid_subtitle),
            staggerIndex = 0,
        )
        Spacer(modifier = Modifier.height(20.dp))

        Column(modifier = Modifier.tuxunStagger(1)) {
            PaidRow(
                icon = DesignR.drawable.ic_outline_check_circle,
                text = stringResource(R.string.onboarding_paid_free),
            )
            Spacer(modifier = Modifier.height(12.dp))
            PaidRow(
                icon = DesignR.drawable.ic_baseline_vpn_lock,
                text = stringResource(R.string.onboarding_paid_buyout),
            )
            Spacer(modifier = Modifier.height(12.dp))
            PaidRow(
                icon = DesignR.drawable.ic_baseline_schedule,
                text = stringResource(R.string.onboarding_paid_trial),
            )
            Spacer(modifier = Modifier.height(20.dp))
            OutlinedButton(
                onClick = onLearnMore,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.onboarding_paid_learn_more))
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.onboarding_paid_footnote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PaidRow(icon: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = text, style = MaterialTheme.typography.bodyLarge)
    }
}
