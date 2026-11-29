package com.slotify.app.data

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val DIRECTORY_SIDECAR_FILE = "slotify-metadata.json"

/**
 * Per-song entry in a directory sidecar — metadata + fetched artwork for
 * songs in collections Slotify does not own (non-destructive: their audio
 * files are never written to).
 */
@Serializable
data class SidecarSong(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val isrc: String = "",
    val genres: List<String> = emptyList(),
    val lyrics: String? = null,
    val artworkUrl: String? = null,
    /** Fetched cover bytes, base64 (java.util.Base64) — lives beside the songs. */
    val artworkJpegBase64: String? = null,
    val fetchedAtEpochMs: Long = 0L,
)

/**
 * `slotify-metadata.json` beside a directory's songs: keyed by file name
 * (with extension). Travels with the collection; app-private stores stay
 * authoritative for cross-directory identity (trackKey).
 */
@Serializable
data class DirectorySidecar(
    val formatVersion: Int = 1,
    val updatedAtEpochMs: Long = 0L,
    val songs: Map<String, SidecarSong> = emptyMap(),
)

private val sidecarJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Read the sidecar in [dir] (null when absent/unreadable). */
fun readDirectorySidecar(dir: File): DirectorySidecar? {
    val file = File(dir, DIRECTORY_SIDECAR_FILE)
    if (!file.isFile) return null
    return runCatching {
        sidecarJson.decodeFromString(DirectorySidecar.serializer(), file.readText())
    }.getOrNull()
}

/** Write the sidecar in [dir] (atomic-ish tmp+rename). */
fun writeDirectorySidecar(dir: File, sidecar: DirectorySidecar) {
    dir.mkdirs()
    val file = File(dir, DIRECTORY_SIDECAR_FILE)
    val tmp = File(dir, "$DIRECTORY_SIDECAR_FILE.tmp")
    tmp.writeText(sidecarJson.encodeToString(DirectorySidecar.serializer(), sidecar))
    if (!tmp.renameTo(file)) {
        file.writeText(tmp.readText())
        tmp.delete()
    }
}

/** Insert or replace one song entry in [dir]'s sidecar. */
fun putDirectorySidecarSong(dir: File, fileName: String, song: SidecarSong): DirectorySidecar {
    val current = readDirectorySidecar(dir) ?: DirectorySidecar()
    val next = current.copy(
        songs = current.songs + (fileName to song),
        updatedAtEpochMs = song.fetchedAtEpochMs.takeIf { it > 0 }
            ?: current.updatedAtEpochMs,
    )
    writeDirectorySidecar(dir, next)
    return next
}
