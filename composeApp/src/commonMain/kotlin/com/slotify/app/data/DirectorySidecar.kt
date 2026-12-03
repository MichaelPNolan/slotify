package com.slotify.app.data

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val DIRECTORY_SIDECAR_FILE = "slotify-metadata.json"

/** Sidecar format that added user-intent fields on [SidecarSong]. */
const val DIRECTORY_SIDECAR_FORMAT_USER_FLAGS = 2

/**
 * Per-song entry in a directory sidecar — metadata + fetched artwork for
 * songs in collections Slotify does not own (non-destructive: their audio
 * files are never written to).
 *
 * User intent (lock / reject / Thai) is stored here so it travels with the
 * folder when the same music is copied to another Slotify install.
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
    // ── User intent (format 2) — portable across installs ──────────────
    /** User locked the album name — automated fetches must leave it alone. */
    val albumLocked: Boolean = false,
    /** User rejected the album name — never display or query with it again. */
    val albumRejected: Boolean = false,
    /** Title the user rejected so a later search cannot accept it twice. */
    val albumRejectedName: String? = null,
    /** User rejected fetched artwork — never fetch or cache art again. */
    val artworkRejected: Boolean = false,
    val year: Int? = null,
    /** Thai music piece (manual or script-detected) — routes metadata search. */
    val isThai: Boolean = false,
    val thaiSourceUrl: String? = null,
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
        formatVersion = maxOf(current.formatVersion, DIRECTORY_SIDECAR_FORMAT_USER_FLAGS),
        songs = current.songs + (fileName to song),
        updatedAtEpochMs = song.fetchedAtEpochMs.takeIf { it > 0 }
            ?: current.updatedAtEpochMs,
    )
    writeDirectorySidecar(dir, next)
    return next
}

/** Build app-private identity from a portable folder sidecar entry. */
fun sidecarSongToTrackMetadata(trackKey: String, song: SidecarSong): TrackMetadata =
    TrackMetadata(
        trackKey = trackKey,
        isrc = song.isrc,
        title = song.title,
        artist = song.artist,
        album = song.album,
        artworkUrl = song.artworkUrl,
        albumLocked = song.albumLocked,
        albumRejected = song.albumRejected,
        albumRejectedName = song.albumRejectedName,
        artworkRejected = song.artworkRejected,
        lyrics = song.lyrics,
        genres = song.genres,
        year = song.year,
        isThai = song.isThai,
        thaiSourceUrl = song.thaiSourceUrl,
        fetchedAtEpochMs = song.fetchedAtEpochMs,
    )

/**
 * Overlay [song] from a portable folder sidecar onto existing [stored].
 * **User flags always win** so a copy from another install is never undone.
 * Fetched fields only fill blanks when the store has no user lock/reject.
 */
fun mergeSidecarSongInto(
    stored: TrackMetadata?,
    trackKey: String,
    song: SidecarSong,
): TrackMetadata {
    if (stored == null) return sidecarSongToTrackMetadata(trackKey, song)
    return stored.copy(
        isrc = song.isrc.ifBlank { stored.isrc },
        title = song.title.ifBlank { stored.title },
        artist = song.artist.ifBlank { stored.artist },
        album = if (stored.albumLocked) {
            stored.album
        } else {
            song.album.ifBlank { stored.album }
        },
        artworkUrl = when {
            stored.artworkRejected -> null
            else -> song.artworkUrl ?: stored.artworkUrl
        },
        albumLocked = stored.albumLocked || song.albumLocked,
        albumRejected = stored.albumRejected || song.albumRejected,
        albumRejectedName = song.albumRejectedName ?: stored.albumRejectedName,
        artworkRejected = stored.artworkRejected || song.artworkRejected,
        lyrics = song.lyrics ?: stored.lyrics,
        genres = song.genres.ifEmpty { stored.genres },
        year = song.year ?: stored.year,
        isThai = stored.isThai || song.isThai,
        thaiSourceUrl = song.thaiSourceUrl ?: stored.thaiSourceUrl,
        fetchedAtEpochMs = maxOf(stored.fetchedAtEpochMs, song.fetchedAtEpochMs),
    )
}

/** Project app-private identity + user flags into a portable [SidecarSong]. */
fun trackMetadataToSidecarSong(meta: TrackMetadata, previous: SidecarSong? = null): SidecarSong =
    SidecarSong(
        title = meta.title.ifBlank { previous?.title ?: "" },
        artist = meta.artist.ifBlank { previous?.artist ?: "" },
        album = meta.album.ifBlank { previous?.album ?: "" },
        isrc = meta.isrc.ifBlank { previous?.isrc ?: "" },
        genres = meta.genres.ifEmpty { previous?.genres ?: emptyList() },
        lyrics = meta.lyrics ?: previous?.lyrics,
        artworkUrl = meta.artworkUrl ?: previous?.artworkUrl,
        artworkJpegBase64 = previous?.artworkJpegBase64,
        fetchedAtEpochMs = meta.fetchedAtEpochMs.takeIf { it > 0 }
            ?: (previous?.fetchedAtEpochMs ?: 0L),
        albumLocked = meta.albumLocked,
        albumRejected = meta.albumRejected,
        albumRejectedName = meta.albumRejectedName,
        artworkRejected = meta.artworkRejected,
        year = meta.year ?: previous?.year,
        isThai = meta.isThai,
        thaiSourceUrl = meta.thaiSourceUrl ?: previous?.thaiSourceUrl,
    )
