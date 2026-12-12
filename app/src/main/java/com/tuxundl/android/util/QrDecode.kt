package com.tuxundl.android.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decode the first QR code found in an image picked from the album,
 * using the same ML Kit barcode scanner as the camera flow (quickie
 * bundles it). Returns the QR payload, or null when the image cannot
 * be read or holds no QR code. Extracted from NewProfileActivity in
 * 1.4.0 so the onboarding import shares the exact same code path.
 */
suspend fun decodeQrFromImage(context: Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            val bitmap = loadDownscaledBitmap(context, uri)
                ?: return@runCatching null

            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            val client = BarcodeScanning.getClient(options)

            // #212: the scanner client and the bitmap are native
            // resources; close/recycle them on every path instead
            // of leaking one client per picked image. On timeout
            // (#217) the scan may still be reading the bitmap in
            // the background, so that one bitmap is left for GC
            // rather than recycled under the running task.
            var timedOut = false
            try {
                val barcodes = try {
                    Tasks.await(
                        client.process(InputImage.fromBitmap(bitmap, 0)),
                        10,
                        TimeUnit.SECONDS,
                    )
                } catch (e: TimeoutException) {
                    timedOut = true
                    return@runCatching null
                }

                // #212: first non-empty payload, not just the
                // first barcode (its rawValue can be null while a
                // later code in the same image is readable).
                barcodes.firstNotNullOfOrNull { barcode ->
                    barcode.rawValue?.takeIf { it.isNotEmpty() }
                }
            } finally {
                runCatching { client.close() }
                if (!timedOut && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }.getOrNull()
    }

/**
 * Load the picked image downscaled to at most 2048px on the long
 * side so ML Kit stays fast on huge photos. #216: sampling happens
 * during decode (ImageDecoder target size / BitmapFactory
 * inSampleSize), never by decoding the full photo first — a
 * tens-of-megapixels image decoded whole can OOM before any
 * downscale gets a chance to run.
 */
private fun loadDownscaledBitmap(context: Context, uri: Uri): Bitmap? {
    val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(context.contentResolver, uri),
        ) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            val maxSide = maxOf(width, height)
            if (maxSide > 2048) {
                val scale = 2048f / maxSide
                decoder.setTargetSize(
                    (width * scale).toInt().coerceAtLeast(1),
                    (height * scale).toInt().coerceAtLeast(1),
                )
            }
            // Software bitmap: ML Kit reads the pixels, and a
            // hardware bitmap cannot be recycled reliably.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        decodeSampledBitmap(context, uri) ?: return null
    }

    val maxSide = maxOf(bitmap.width, bitmap.height)
    if (maxSide <= 2048) return bitmap

    // Only reachable on the pre-P sampled path, whose power-of-two
    // sampling can land above 2048; scale exactly and recycle the
    // intermediate (#212).
    val scale = 2048f / maxSide
    val scaled = Bitmap.createScaledBitmap(
        bitmap,
        (bitmap.width * scale).toInt().coerceAtLeast(1),
        (bitmap.height * scale).toInt().coerceAtLeast(1),
        true,
    )
    if (scaled !== bitmap) {
        bitmap.recycle()
    }
    return scaled
}

/** Pre-P decode with inSampleSize pre-sampling (#216). */
private fun decodeSampledBitmap(context: Context, uri: Uri): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { input ->
        BitmapFactory.decodeStream(input, null, bounds)
    } ?: return null
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    // Largest power of two that keeps the long side at or above
    // 2048 (so the exact scale afterwards loses nothing); the
    // sampled bitmap is therefore under 4096px on the long side
    // no matter how large the picked photo is.
    var sampleSize = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= 2048) {
        sampleSize *= 2
    }

    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    return context.contentResolver.openInputStream(uri)?.use { input ->
        BitmapFactory.decodeStream(input, null, options)
    }
}
