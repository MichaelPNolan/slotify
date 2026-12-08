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
 * Per-song sidecar art for [audioPath] (`slotify-metadata.json` →
 * `artworkJpegBase64`). Explicit override for external collections —
 * wins over anything else when present.
 */
fun readSidecarSongArt(audioPath: String): ByteArray? = runCatching {
    val audio = File(audioPath)
    val dir = audio.parentFile ?: return null
    val b64 = readDirectorySidecar(dir)?.songs?.get(audio.name)?.artworkJpegBase64
        ?: return null
    if (b64.isEmpty()) return null
    Base64.getDecoder().decode(b64)
}.getOrNull()

/**
 * Display priority for one song: **per-song sidecar** (explicit) →
 * **fetched `.cover.jpg` cache** (curated/album-search art) → **embedded**.
 * Fetched art must beat an older embedded cover — otherwise Find art /
 * album search never shows on the backdrop when the file already has a picture.
 * Never falls back to other files in the directory.
 */
suspend fun resolveSongArtwork(
    audioPath: String,
    readEmbedded: suspend (String) -> ByteArray?,
): ByteArray? =
    readSidecarSongArt(audioPath)
        ?: readArtworkCache(audioPath)
        ?: readEmbedded(audioPath)

