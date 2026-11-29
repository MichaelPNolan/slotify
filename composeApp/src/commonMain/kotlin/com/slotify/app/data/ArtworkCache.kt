package com.slotify.app.data

import java.io.File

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

/** Persist fetched artwork beside the audio file — keeps an existing cache. */
fun writeArtworkCache(audioPath: String, bytes: ByteArray): Boolean = runCatching {
    if (bytes.isEmpty()) return false
    val f = artworkCacheFileFor(audioPath)
    if (f.isFile) return false
    f.parentFile?.mkdirs()
    f.writeBytes(bytes)
    true
}.getOrDefault(false)
