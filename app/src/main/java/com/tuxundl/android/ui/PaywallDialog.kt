package com.tuxundl.android.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
 * Paywall fullscreen menu (1.7.5, design card "页面设计" 第 6 节).
 *
 * Shown instead of the fullscreen traffic chart when the user is neither
 * unlocked nor inside a trial. Skeleton copied from ListEditDialog
 * (Components.kt): fullscreen Dialog + TopAppBar + LazyColumn(weight(1f))
 * + bottom Row of three buttons with .safeDrawingPadding().
 *
 * Degraded state (design card "优雅降级"): the TuxunChat order channel
 * is not live yet, so there is no real order code to show — the code
 * area says so plainly ("支付通道还没通，先领试用") and the trial
 * button is the way through. No fake code is ever invented here.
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
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    item {
                        Text(
                            text = stringResource(R.string.paywall_desc),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.paywall_download_label),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = PAYWALL_RELEASES_URL,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { openUrl(PAYWALL_RELEASES_URL) },
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.paywall_download_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.paywall_order_code_label),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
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
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(240.dp),
                                )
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
                            if (trialExpired) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.paywall_trial_expired),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .safeDrawingPadding()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onClose) {
                        Text(text = stringResource(R.string.paywall_close))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { claimTrial() }) {
                        Text(text = stringResource(R.string.paywall_trial))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { openUrl(PAYWALL_RELEASES_URL) }) {
                        Text(text = stringResource(R.string.paywall_open_releases))
                    }
                }
            }
        }
    }

    // Second box after claiming the trial (design card 第 7 节).
    if (showTrial) {
        AlertDialog(
            onDismissRequest = onClose,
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
                TextButton(
                    onClick = {
                        openUrl(PAYWALL_REPO_URL)
                        onClose()
                    },
                ) {
                    Text(text = stringResource(R.string.paywall_trial_star))
                }
            },
            dismissButton = {
                TextButton(onClick = onClose) {
                    Text(text = stringResource(R.string.paywall_trial_got_it))
                }
            },
        )
    }
}
