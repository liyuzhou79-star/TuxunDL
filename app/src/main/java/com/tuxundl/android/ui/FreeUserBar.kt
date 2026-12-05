package com.tuxundl.android.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.util.MonthlyTraffic
import com.tuxundl.android.util.PAYWALL_DAY_MILLIS
import com.tuxundl.android.util.PAYWALL_FREE_MONTHLY_BYTES
import com.tuxundl.android.util.PAYWALL_ORDER_CHANNEL_READY
import com.tuxundl.android.util.PAYWALL_RELEASES_URL
import com.tuxundl.android.util.PAYWALL_REPO_URL
import com.tuxundl.android.util.PAYWALL_TRIAL_DAYS
import com.tuxundl.android.util.TrafficSampler
import com.tuxundl.android.util.paywallTrialDaysLeft
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.tuxundl.android.design.R as DesignR

/**
 * Home free-user bar (1.7.6, design card
 * docs/design/free-user-bar-1.7.6.md).
 *
 * Sits at the very top of the home content column: "免费用户" on
 * the left, the trial countdown in the middle, and a circled "?"
 * on the right (the literal style the user asked for). Tapping
 * anywhere on the bar opens the detail sheet (a ModalBottomSheet):
 * this month's traffic, the trial, and the renew/pay channel.
 *
 * Only the paid flavour shows this, and only while not bought out.
 * The free flavour is the pure free build — no paywall, no trial,
 * no payment channel, no label at all. Bought-out users are not
 * free users any more, so the bar goes away for them too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FreeUserBar(
    uiStore: UiStore,
    entranceTick: Int,
    onOpenPaywall: () -> Unit,
) {
    if (!BuildConfig.PAYWALL_ENABLED || uiStore.paidUnlocked) return

    var showSheet by remember { mutableStateOf(false) }
    var trialRefresh by remember { mutableStateOf(0) }
    // Trial expiry is plain SharedPreferences, not Compose state:
    // re-read it on every resume (entranceTick) and after a claim
    // from the sheet (trialRefresh).
    val trialUntil = remember(entranceTick, trialRefresh) {
        uiStore.trialUntilMillis
    }
    val now = System.currentTimeMillis()
    val trialText = when {
        trialUntil == 0L -> stringResource(R.string.freebar_trial_not_claimed)
        trialUntil <= now -> stringResource(R.string.freebar_trial_expired)
        else -> stringResource(
            R.string.freebar_trial_days_left,
            paywallTrialDaysLeft(uiStore),
        )
    }

    Card(
        onClick = { showSheet = true },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.freebar_free_user),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = trialText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(modifier = Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .border(
                        width = 1.5.dp,
                        color = MaterialTheme.colorScheme.outline,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "?",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }

    if (showSheet) {
        ModalBottomSheet(onDismissRequest = { showSheet = false }) {
            FreeUserSheet(
                uiStore = uiStore,
                onClaimed = { trialRefresh++ },
                onOpenPaywall = {
                    showSheet = false
                    onOpenPaywall()
                },
                onClose = { showSheet = false },
            )
        }
    }
}

private fun formatGiB(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0 * 1024.0))

private fun formatDay(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(millis))

/** Fresh monthly totals from the shared file (UI process only reads). */
private fun readMonthly(): MonthlyTraffic? {
    return try {
        // 1.7.15: when the sampler never initialised, the monthly
        // store does not exist — null, not a zeroed record, so the
        // sheet can say the numbers are unknown instead of making
        // up a full 800 GiB remaining.
        if (!TrafficSampler.isMonthlyStoreReady()) {
            null
        } else {
            synchronized(TrafficSampler.monthlyStore) {
                TrafficSampler.monthlyStore.load()
                TrafficSampler.monthlyStore.current()
            }
        }
    } catch (e: Exception) {
        null
    }
}

@Composable
private fun FreeUserSheet(
    uiStore: UiStore,
    onClaimed: () -> Unit,
    onOpenPaywall: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var showTrial by remember { mutableStateOf(false) }
    var trialTick by remember { mutableStateOf(0) }
    val trialUntil = remember(trialTick) { uiStore.trialUntilMillis }
    // 1.7.15: null = the monthly store could not be read (the
    // sampler never initialised). The sheet then shows "unknown"
    // for this month's numbers instead of a made-up zero.
    var monthly by remember { mutableStateOf<MonthlyTraffic?>(null) }
    var monthlyKnown by remember { mutableStateOf(false) }

    // Read the numbers when the sheet opens, and again after a
    // trial claim (the trial rows refresh in place).
    LaunchedEffect(trialTick) {
        val fresh = readMonthly()
        monthly = fresh
        monthlyKnown = fresh != null
    }

    fun openUrl(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    fun claimTrial() {
        // The exact same line as the paywall's "Try free" button.
        uiStore.trialUntilMillis =
            System.currentTimeMillis() + PAYWALL_TRIAL_DAYS * PAYWALL_DAY_MILLIS
        trialTick++
        onClaimed()
        showTrial = true
    }

    val used = (monthly?.up ?: 0L) + (monthly?.down ?: 0L)
    val quota = PAYWALL_FREE_MONTHLY_BYTES
    val fraction = (used.toFloat() / quota.toFloat()).coerceIn(0f, 1f)
    val progress by animateFloatAsState(
        targetValue = fraction,
        label = "freebarProgress",
    )
    val over = monthlyKnown && used > quota
    val nearlyOut = monthlyKnown && !over && used * 5 >= quota * 4
    val unknown = stringResource(R.string.freebar_monthly_unknown)
    val barColor = when {
        over -> MaterialTheme.colorScheme.error
        nearlyOut -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val now = System.currentTimeMillis()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.freebar_free_user),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onClose) {
                Icon(
                    painter = painterResource(DesignR.drawable.ic_baseline_close),
                    contentDescription = null,
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))

        // This month's traffic.
        Text(
            text = stringResource(R.string.freebar_monthly_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        SheetRow(
            iconRes = DesignR.drawable.ic_baseline_cloud_download,
            label = stringResource(
                R.string.freebar_monthly_used,
                // 1.7.15: unknown when the monthly store could not be
                // read — never show a made-up 0.0 GiB used.
                if (monthlyKnown) formatGiB(used) else unknown,
            ),
        )
        Spacer(modifier = Modifier.height(8.dp))
        if (monthlyKnown) {
            LinearProgressIndicator(
                progress = progress,
                color = barColor,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        if (!monthlyKnown) {
            Text(
                text = stringResource(
                    R.string.freebar_monthly_left,
                    unknown,
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
        } else if (over) {
            Text(
                text = stringResource(
                    R.string.freebar_monthly_over,
                    formatGiB(used - quota),
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            Text(
                text = stringResource(
                    R.string.freebar_monthly_left,
                    formatGiB(quota - used),
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.freebar_monthly_reset),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(20.dp))

        // Trial.
        Text(
            text = stringResource(R.string.freebar_trial_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        if (trialUntil == 0L) {
            Text(
                text = stringResource(R.string.freebar_trial_not_claimed),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(8.dp))
            FilledTonalButton(onClick = { claimTrial() }) {
                Text(text = stringResource(R.string.freebar_trial_claim))
            }
        } else {
            SheetRow(
                iconRes = DesignR.drawable.ic_baseline_schedule,
                label = stringResource(
                    R.string.freebar_trial_started,
                    formatDay(trialUntil - PAYWALL_TRIAL_DAYS * PAYWALL_DAY_MILLIS),
                ),
            )
            Spacer(modifier = Modifier.height(4.dp))
            SheetRow(
                iconRes = DesignR.drawable.ic_baseline_schedule,
                label = stringResource(
                    R.string.freebar_trial_ends,
                    formatDay(trialUntil),
                ),
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (trialUntil <= now) {
                Text(
                    text = stringResource(R.string.freebar_trial_expired),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(modifier = Modifier.height(8.dp))
                FilledTonalButton(onClick = { claimTrial() }) {
                    Text(text = stringResource(R.string.freebar_trial_claim))
                }
            } else {
                SheetRow(
                    iconRes = DesignR.drawable.ic_baseline_schedule,
                    label = stringResource(
                        R.string.freebar_trial_days_left,
                        paywallTrialDaysLeft(uiStore),
                    ),
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Renew / pay.
        Text(
            text = stringResource(R.string.freebar_renew_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.freebar_buyout),
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onOpenPaywall) {
                Text(text = stringResource(R.string.freebar_go_pay))
            }
            OutlinedButton(onClick = { openUrl(PAYWALL_RELEASES_URL) }) {
                Text(text = stringResource(R.string.freebar_go_tuxunchat))
            }
        }
        if (!PAYWALL_ORDER_CHANNEL_READY) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.paywall_channel_not_ready),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.freebar_footnote),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    // Second box after claiming the trial — the same public-welfare
    // wording as the paywall's trial dialog.
    if (showTrial) {
        TrialClaimedDialog(
            uiStore = uiStore,
            onDismiss = { showTrial = false },
            onStar = {
                openUrl(PAYWALL_REPO_URL)
                showTrial = false
            },
        )
    }
}

/** One icon + one line row inside a sheet group. */
@Composable
private fun SheetRow(iconRes: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}
