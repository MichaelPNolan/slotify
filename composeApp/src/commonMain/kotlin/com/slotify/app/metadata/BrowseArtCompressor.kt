package com.slotify.app.metadata

import com.slotify.app.data.AppFiles
import java.io.File

/** Browse cache images larger than this are rewritten at shutdown / after download. */
const val BROWSE_ART_MAX_BYTES = 50_000L

/** Images wider than this are halved (0.5×) while compressing. */
const val BROWSE_ART_MAX_WIDTH = 1080

/**
 * Platform rewrite of [file] so it is ≤ [maxBytes] (JPEG).
 * Android: BitmapFactory inSampleSize → createScaledBitmap → Bitmap.compress.
 * Desktop: no-op for now (android-only pass).
 *
 * Returns true when the file was replaced.
 */
expect fun compressBrowseArtImage(file: File, maxBytes: Long = BROWSE_ART_MAX_BYTES): Boolean

/**
 * Sweep `browse_art/` and compress every file over [maxBytes].
 * Largest first; stops early when [timeBudgetMs] elapses (shutdown safety).
 * Returns how many files were rewritten.
 */
fun compressBrowseArtDirectory(
    maxBytes: Long = BROWSE_ART_MAX_BYTES,
    timeBudgetMs: Long = 5_000L,
): Int {
    val dir = File(AppFiles.dataDirPath(), "browse_art")
    if (!dir.isDirectory) return 0
    val oversized = dir.listFiles { f ->
        f.isFile && !f.name.endsWith(".tmp", ignoreCase = true) && f.length() > maxBytes
    } ?: return 0
    oversized.sortByDescending { it.length() }
    val deadline = System.currentTimeMillis() + timeBudgetMs.coerceAtLeast(0L)
    var rewritten = 0
    for (file in oversized) {
        if (System.currentTimeMillis() > deadline) break
        val ok = runCatching { compressBrowseArtImage(file, maxBytes) }.getOrDefault(false)
        if (ok) rewritten++
    }
    return rewritten
}
