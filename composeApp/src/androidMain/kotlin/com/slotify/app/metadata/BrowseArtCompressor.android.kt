package com.slotify.app.metadata

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max

/**
 * BitmapFactory path: inJustDecodeBounds → power-of-two inSampleSize →
 * createScaledBitmap (one **uniform** scale factor on width *and* height)
 * → Bitmap.compress JPEG, stepping quality / scale until ≤ [maxBytes].
 *
 * Width > 1080 → scale 0.5 (same factor on both axes) until width fits.
 */
actual fun compressBrowseArtImage(file: File, maxBytes: Long): Boolean {
    if (!file.isFile || maxBytes <= 0L) return false
    if (file.length() <= maxBytes) return false
    val path = file.absolutePath

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val origW = bounds.outWidth
    val origH = bounds.outHeight
    if (origW <= 0 || origH <= 0) return false

    // One scale factor for both axes — never stretch/squash.
    var scale = 1.0
    while ((origW * scale).toInt() > BROWSE_ART_MAX_WIDTH) {
        scale *= 0.5
    }
    var targetW = max(1, (origW * scale).toInt())
    var targetH = max(1, (origH * scale).toInt())

    // Power-of-two downsample so multi-MP sources never fully decode into RAM.
    var sampleSize = 1
    while (origW / (sampleSize * 2) >= targetW && origH / (sampleSize * 2) >= targetH) {
        sampleSize *= 2
    }
    val decoded = BitmapFactory.decodeFile(
        path,
        BitmapFactory.Options().apply { inSampleSize = sampleSize },
    ) ?: return false

    val scaled = if (decoded.width != targetW || decoded.height != targetH) {
        val s = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        if (s !== decoded) decoded.recycle()
        s
    } else {
        decoded
    }

    var current = scaled
    try {
        var quality = 85
        while (true) {
            val bytes = jpegBytes(current, quality)
            if (bytes != null && bytes.size <= maxBytes) {
                return writeAtomic(file, bytes)
            }
            if (quality > 35) {
                quality -= 15
                continue
            }
            // Still too big → another uniform 0.5× on both axes (min 32px).
            val nw = max(1, (current.width * 0.5).toInt())
            val nh = max(1, (current.height * 0.5).toInt())
            if (nw < 32 || nh < 32) {
                val last = jpegBytes(current, 10)
                return last != null && last.size <= maxBytes && writeAtomic(file, last)
            }
            val next = Bitmap.createScaledBitmap(current, nw, nh, true)
            if (current !== scaled) current.recycle()
            current = next
            quality = 75
        }
    } finally {
        if (current !== scaled) current.recycle()
        scaled.recycle()
    }
}

private fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray? = runCatching {
    ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(5, 100), out)
        out.toByteArray()
    }
}.getOrNull()

private fun writeAtomic(file: File, bytes: ByteArray): Boolean = runCatching {
    val tmp = File(file.parentFile, file.name + ".compress.tmp")
    tmp.writeBytes(bytes)
    if (!tmp.renameTo(file)) {
        file.writeBytes(bytes)
        tmp.delete()
    }
    true
}.getOrDefault(false)
