package com.tuxundl.android.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import com.tuxundl.android.design.store.UiStore
import java.security.MessageDigest

/**
 * TCPay paywall (1.7.5): order-code payment + 365-day trial.
 * Spec: docs/design/tcpay-free-paid.md ("定案三" 现行订单码方案,
 * "定案五" 解锁状态键, "页面设计" 第 6/7 节).
 */

/** TuxunChat releases page — no version in the URL, versions keep rolling. */
const val PAYWALL_RELEASES_URL = "https://github.com/liyuzhou79-star/TuxunChat/releases"

/** TuxunChat repo (trial dialog "star" button). */
const val PAYWALL_REPO_URL = "https://github.com/liyuzhou79-star/TuxunChat"

/** Buyout price, locked at order time on the server. */
const val PAYWALL_AMOUNT_COINS = 120

/** Free monthly traffic quota: 800 GiB, resets on the 1st of the month. */
const val PAYWALL_FREE_MONTHLY_BYTES = 800L * 1024L * 1024L * 1024L

/** Trial length in days: claim once, usable for 365 days, re-claimable. */
const val PAYWALL_TRIAL_DAYS = 365L

/** One day in millis, for trial expiry math. */
const val PAYWALL_DAY_MILLIS = 24L * 60L * 60L * 1000L

/** Order code: 32 chars, Arabic digits + lowercase letters. */
const val PAYWALL_ORDER_CODE_LENGTH = 32

/**
 * Order-channel switch (design card "优雅降级").
 *
 * false = TuxunChat has not shipped the order side yet (schema-v30 does
 * not exist; only the design note hidden/TCPAY-DESIGN.md:276-305). While
 * this is false the app must NOT invent a fake order code: the paywall
 * shows "支付通道还没通，先领试用" and pushes the trial button, and no
 * QR code is shown because there is no real order to pay for.
 *
 * When TuxunChat ships v30, flip this to true and wire
 * [PaywallOrderClient] to the real RPCs (tcpay_create_order /
 * tcpay_order_status). No dialog code needs to change.
 */
const val PAYWALL_ORDER_CHANNEL_READY = false

/**
 * Gate for the fullscreen traffic chart (design card "定案二补"):
 * unlocked, or inside a valid trial, may enter; otherwise the paywall
 * menu opens. [nowMillis] is injectable so the rule can be unit-tested.
 */
fun isPaywallUnlocked(store: UiStore, nowMillis: Long = System.currentTimeMillis()): Boolean {
    if (store.paidUnlocked) return true
    return store.trialUntilMillis > nowMillis
}

/** Whole days of trial left; 0 when there is no active trial. */
fun paywallTrialDaysLeft(store: UiStore, nowMillis: Long = System.currentTimeMillis()): Long {
    val remaining = store.trialUntilMillis - nowMillis
    if (remaining <= 0L) return 0L
    return remaining / PAYWALL_DAY_MILLIS
}

/** First 8 hex chars of the SHA-256 of [code], for paidOrderHash. */
fun paywallOrderHash8(code: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(code.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(8)
}

/**
 * Order client, following the拟定 RPC contract in the design card
 * (tcpay_create_order / tcpay_order_detail / tcpay_pay_order /
 * tcpay_order_status; code carries only the order number, never the
 * amount; the amount is locked to 120 coins server-side at order time).
 *
 * The real implementation cannot exist yet: TuxunDL has no Supabase
 * client at all (no supabase/okhttp/retrofit dependency anywhere), and
 * the TuxunChat side has no schema-v30. So the only implementation
 * today is [DegradedPaywallOrderClient], which returns null everywhere
 * and drives the degraded state. Do not "fill in" a local random code
 * here and pretend it is an order — a code the server never created
 * can never be paid.
 */
interface PaywallOrderClient {
    /**
     * Ask the server to create an order and return its 32-char code.
     * Null = the channel is not live (degraded state).
     */
    suspend fun createOrder(): String?

    /**
     * Ask the server whether [orderCode] has been paid. True = paid,
     * false = still unpaid/expired, null = unknown (channel not live
     * or network failed — do not unlock, do not clear the pending code).
     * A deep link or return URL is never trusted; only this answer
     * unlocks.
     */
    suspend fun checkOrderPaid(orderCode: String): Boolean?
}

/** Degraded client used while [PAYWALL_ORDER_CHANNEL_READY] is false. */
object DegradedPaywallOrderClient : PaywallOrderClient {
    override suspend fun createOrder(): String? = null
    override suspend fun checkOrderPaid(orderCode: String): Boolean? = null
}

/** The client in use: the real one once the channel ships. */
fun paywallOrderClient(): PaywallOrderClient = DegradedPaywallOrderClient

/**
 * Render [content] as a black-on-white QR bitmap, same shape as the
 * profile QR in ProfilesActivity (QRCodeWriter, UTF-8 hint, 768 px).
 * Null when encoding fails.
 */
fun paywallQrBitmap(content: String, sizePx: Int = 768): Bitmap? {
    if (content.isBlank()) return null
    return try {
        val matrix = QRCodeWriter().encode(
            content, BarcodeFormat.QR_CODE, sizePx, sizePx,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"),
        )
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
        }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    } catch (_: WriterException) {
        null
    }
}
