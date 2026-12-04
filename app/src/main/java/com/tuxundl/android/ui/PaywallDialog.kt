package com.tuxundl.android.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.util.PAYWALL_DAY_MILLIS
import com.tuxundl.android.util.PAYWALL_RELEASES_URL
import com.tuxundl.android.util.PAYWALL_REPO_URL
import com.tuxundl.android.util.PAYWALL_TRIAL_DAYS
import com.tuxundl.android.util.paywallOrderClient
import com.tuxundl.android.util.paywallOrderHash8
import com.tuxundl.android.util.paywallQrBitmap
import com.tuxundl.android.util.paywallTrialDaysLeft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.tuxundl.android.design.R as DesignR

/**
 * Paywall fullscreen menu (1.7.5, redesigned in 1.7.6).
 *
 * 1.7.5 was a plain white panel of bare Text with a bottom Row that
 * only had .safeDrawingPadding() — on Flyme gesture navigation the
 * three buttons slid half under the gesture bar. 1.7.6 (design card
 * docs/design/paywall-redesign-1.7.6.md) keeps the same structure
 * (fullscreen Dialog + scrolling content + fixed bottom bar) but
 * gives it real M3 treatment: three surfaceContainerLow Cards with
 * icons, a Divider under the top bar, and a bottom Surface bar with
 * an explicit .navigationBarsPadding() so the buttons always sit
 * above the system navigation bar.
 *
 * Behaviour is untouched: the gate, the order client, the trial and
 * the degraded state are exactly the 1.7.5 ones. The payment area
 * lives in card C and shows a real order code + QR only when the
 * channel is live; while it is not, it says so plainly ("支付通道还
 * 没通，先领试用") and pushes the trial — no fake code is ever
 * invented here.
 *
 * [onUnlocked] runs when a pending order turns out to be paid (checked
 * when the menu opens and whenever the app comes back): the caller
 * closes this menu and opens the chart — the chart opening is itself
 * the success feedback. A return/deep link is never trusted; only the
 * server's answer unlocks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaywallDialog(
    onClose: () -> Unit,
    onUnlocked: () -> Unit,
) {
    val context = LocalContext.current
    val uiStore = remember { UiStore(context) }
    val clipboard = LocalClipboardManager.current

    var orderCode by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(true) }
    var showTrial by remember { mutableStateOf(false) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    // Read once at open time: a previous trial that already ran out.
    val trialExpired = remember {
        uiStore.trialUntilMillis != 0L &&
            uiStore.trialUntilMillis <= System.currentTimeMillis()
    }

    fun openUrl(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    fun claimTrial() {
        uiStore.trialUntilMillis =
            System.currentTimeMillis() + PAYWALL_TRIAL_DAYS * PAYWALL_DAY_MILLIS
        showTrial = true
    }

    fun copyCode(code: String) {
        clipboard.setText(AnnotatedString(code))
        Toast.makeText(
            context,
            context.getString(R.string.paywall_code_copied),
            Toast.LENGTH_SHORT,
        ).show()
    }

    // When the menu opens: if an earlier order is still pending, ask the
    // server whether it was paid (unlocks without a return jump); else
    // ask the server to create a fresh order. While the channel is not
    // live both calls return null and the menu stays degraded.
    LaunchedEffect(Unit) {
        val pending = uiStore.pendingOrderCode
        if (pending.isNotBlank()) {
            val paid = withContext(Dispatchers.Default) {
                paywallOrderClient().checkOrderPaid(pending)
            }
            if (paid == true) {
                uiStore.paidUnlocked = true
                uiStore.paidOrderHash = paywallOrderHash8(pending)
                uiStore.pendingOrderCode = ""
                onUnlocked()
                return@LaunchedEffect
            }
            orderCode = pending
        } else {
            val code = withContext(Dispatchers.Default) {
                paywallOrderClient().createOrder()
            }
            if (code != null) {
                uiStore.pendingOrderCode = code
                orderCode = code
            }
        }
        checking = false
    }

    // QR for the real order code only — never for a made-up one.
    LaunchedEffect(orderCode) {
        val code = orderCode
        qrBitmap = if (code != null) {
            withContext(Dispatchers.Default) { paywallQrBitmap(code) }
        } else {
            null
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                TopAppBar(
                    title = { Text(text = stringResource(R.string.paywall_title)) },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(
                                painter = painterResource(DesignR.drawable.ic_baseline_close),
                                contentDescription = null,
                            )
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(top = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        PaywallSectionCard(
                            title = stringResource(R.string.paywall_section_about),
                            iconRes = DesignR.drawable.ic_outline_info,
                        ) {
                            PaywallBulletRow(
                                iconRes = DesignR.drawable.ic_outline_check_circle,
                                text = stringResource(R.string.onboarding_paid_free),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            PaywallBulletRow(
                                iconRes = DesignR.drawable.ic_baseline_vpn_lock,
                                text = stringResource(R.string.onboarding_paid_buyout),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            PaywallBulletRow(
                                iconRes = DesignR.drawable.ic_baseline_schedule,
                                text = stringResource(R.string.onboarding_paid_trial),
                            )
                            if (trialExpired) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.paywall_trial_expired),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                    item {
                        PaywallSectionCard(
                            title = stringResource(R.string.paywall_section_download),
                            iconRes = DesignR.drawable.ic_baseline_cloud_download,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openUrl(PAYWALL_RELEASES_URL) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = PAYWALL_RELEASES_URL,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.paywall_download_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    item {
                        PaywallSectionCard(
                            title = stringResource(R.string.paywall_section_payment),
                            iconRes = DesignR.drawable.baseline_qr_code_scanner,
                        ) {
                            if (checking) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.paywall_checking),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            } else if (orderCode != null) {
                                val code = orderCode!!
                                val bitmap = qrBitmap
                                if (bitmap != null) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(16.dp),
                                        ) {
                                            Image(
                                                bitmap = bitmap.asImageBitmap(),
                                                contentDescription = null,
                                                modifier = Modifier.size(240.dp),
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                                Text(
                                    text = code,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                TextButton(onClick = { copyCode(code) }) {
                                    Text(text = stringResource(R.string.paywall_copy_code))
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.paywall_channel_not_ready),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                // Fixed bottom bar (1.7.6): its own Surface + Divider,
                // and an explicit navigationBarsPadding() — the
                // .safeDrawingPadding() of 1.7.5 is not a guarantee
                // under Flyme gesture navigation. Three buttons share
                // the width (weight 1f each), so even the largest font
                // only narrows them, never pushes one off-screen.
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = onClose,
                                enabled = !checking,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.paywall_close),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                onClick = { claimTrial() },
                                enabled = !checking,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.paywall_trial),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = { openUrl(PAYWALL_RELEASES_URL) },
                                enabled = !checking,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.paywall_open_releases),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Second box after claiming the trial (design card 第 7 节).
    if (showTrial) {
        TrialClaimedDialog(
            uiStore = uiStore,
            onDismiss = onClose,
            onStar = {
                openUrl(PAYWALL_REPO_URL)
                onClose()
            },
        )
    }
}

/** One paywall section: icon + title header, then the card body. */
@Composable
private fun PaywallSectionCard(
    title: String,
    @DrawableRes iconRes: Int,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

/** One icon + one line row inside a paywall section card. */
@Composable
private fun PaywallBulletRow(@DrawableRes iconRes: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = text, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * The "trial claimed" second box (1.7.5 design card 第 7 节). Shared
 * with the free-user bar sheet, which claims the trial with the same
 * line of code: only the dismiss/star destinations differ.
 */
@Composable
fun TrialClaimedDialog(
    uiStore: UiStore,
    onDismiss: () -> Unit,
    onStar: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.paywall_trial_title)) },
        text = {
            Column {
                Text(text = stringResource(R.string.paywall_trial_body))
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.paywall_trial_expire_soon,
                        paywallTrialDaysLeft(uiStore),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onStar) {
                Text(text = stringResource(R.string.paywall_trial_star))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.paywall_trial_got_it))
            }
        },
    )
}
