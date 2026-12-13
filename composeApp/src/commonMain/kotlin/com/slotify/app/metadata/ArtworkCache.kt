package com.slotify.app.metadata

import java.io.File
import java.util.Base64

/**
 * Fetched cover art cached beside its audio file — `<name.ext>.cover.jpg`
 * in the same directory. The backdrop source for tracks with no embedded
 * image (any directory: Slotify's own or a pre-existing collection).
 * The audio file itself is never written by this cache.
 */
fun artworkCacheFileFor(audioPath: String): File {
    val audio = File(audioPath)
    val dir = audio.parentFile ?: return File(audio.name + ".cover.jpg")
    return File(dir, audio.name + ".cover.jpg")
}

/** Cached artwork bytes for [audioPath], or null when absent/unreadable. */
fun readArtworkCache(audioPath: String): ByteArray? = runCatching {
    val f = artworkCacheFileFor(audioPath)
    if (f.isFile && f.length() > 0L) f.readBytes() else null
}.getOrNull()

/** Persist fetched artwork beside the audio file. [overwrite] replaces an existing cache. */
fun writeArtworkCache(audioPath: String, bytes: ByteArray, overwrite: Boolean = false): Boolean = runCatching {
    if (bytes.isEmpty()) return false
    val f = artworkCacheFileFor(audioPath)
    if (f.isFile && !overwrite) return false
    f.parentFile?.mkdirs()
    f.writeBytes(bytes)
    true
}.getOrDefault(false)

/**
 * Per-song art for [audioPath] from the **fetched `.cover.jpg` cache only**.
 * Directory sidecars are recovery copies — never read for display (SQL-only
 * runtime + file cache). Kept name for call sites; sidecar path removed.
 */
fun readSidecarSongArt(audioPath: String): ByteArray? = readArtworkCache(audioPath)

/**
 * Display priority for one song: **fetched `.cover.jpg` cache** → **embedded**.
 * Sidecar JSON is not read here (recovery only). Fetched art must beat an
 * older embedded cover — Find art / album search shows on the backdrop even
 * when the file already has a picture. Never falls back to other files.
 */
suspend fun resolveSongArtwork(
    audioPath: String,
    readEmbedded: suspend (String) -> ByteArray?,
): ByteArray? =
    readArtworkCache(audioPath)
        ?: readEmbedded(audioPath)

