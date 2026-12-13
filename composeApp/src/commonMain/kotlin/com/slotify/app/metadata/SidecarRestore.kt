package com.slotify.app.metadata

import com.slotify.app.data.AppJson
import com.slotify.app.library.distinctLibraryRoots
import java.io.File

/** Result of one Settings → Restore from sidecar.json pass (T16). */
data class SidecarRestoreReport(
    val dirsScanned: Int = 0,
    val songsRestored: Int = 0,
    val songsUnchanged: Int = 0,
    val invalidSidecars: Int = 0,
    val missingAudio: Int = 0,
    val failed: Int = 0,
) {
    val totalSongs: Int get() = songsRestored + songsUnchanged + failed
}

/**
 * Overlay [song] onto [stored] with the **sidecar as source of truth**
 * (T16 restore — opposite of the normal fill-blank scan merge).
 *
 * - Non-blank / non-empty sidecar fields **overwrite** the stored value.
 * - Blank sidecar fields keep whatever the store already had.
 * - User flags (lock / reject / Thai) are **OR**’d so a restore never clears
 *   a flag the store already had if the sidecar is an older format.
 *
 * Null [stored] → full row from the sidecar ([sidecarSongToTrackMetadata]).
 */
fun restoreSidecarSongInto(
    stored: TrackMetadata?,
    trackKey: String,
    song: SidecarSong,
): TrackMetadata {
    if (stored == null) return sidecarSongToTrackMetadata(trackKey, song)
    val fromSong = sidecarSongToTrackMetadata(trackKey, song)
    return fromSong.copy(
        isrc = fromSong.isrc.ifBlank { stored.isrc },
        title = fromSong.title.ifBlank { stored.title },
        artist = fromSong.artist.ifBlank { stored.artist },
        artists = fromSong.artists.ifEmpty { stored.artists },
        multiArtist = fromSong.multiArtist || stored.multiArtist ||
            fromSong.artists.size > 1 || stored.artists.size > 1,
        album = fromSong.album.ifBlank { stored.album },
        artworkUrl = fromSong.artworkUrl ?: stored.artworkUrl,
        lyrics = fromSong.lyrics ?: stored.lyrics,
        genres = fromSong.genres.ifEmpty { stored.genres },
        year = fromSong.year ?: stored.year,
        isThai = fromSong.isThai || stored.isThai,
        thaiSourceUrl = fromSong.thaiSourceUrl ?: stored.thaiSourceUrl,
        albumLocked = fromSong.albumLocked || stored.albumLocked,
        albumRejected = fromSong.albumRejected || stored.albumRejected,
        albumRejectedName = fromSong.albumRejectedName ?: stored.albumRejectedName,
        albumRejectedNames = (fromSong.albumRejectedNames + stored.albumRejectedNames).distinct(),
        artworkRejected = fromSong.artworkRejected || stored.artworkRejected,
        artworkRejectedUrls = (fromSong.artworkRejectedUrls + stored.artworkRejectedUrls).distinct(),
        fetchedAtEpochMs = maxOf(fromSong.fetchedAtEpochMs, stored.fetchedAtEpochMs),
    )
}

/**
 * Walk [libraryRoots] for every `slotify-metadata.json` and write sidecar
 * content into `track_metadata` (sidecar wins — see [restoreSidecarSongInto]).
 *
 * Rule 44: this is the **only** production sidecar-read path (T16 recovery).
 * Playlist membership, pins, fingerprints, loudness, and settings are **not**
 * in sidecars — they stay untouched (spec §6.5).
 *
 * Idempotent: a second pass reports `songsUnchanged` for equal rows.
 */
fun restoreFromSidecars(
    store: MetadataStore,
    libraryRoots: List<String>,
): SidecarRestoreReport {
    var dirs = 0
    var restored = 0
    var unchanged = 0
    var invalid = 0
    var missingAudio = 0
    var failed = 0

    for (root in distinctLibraryRoots(libraryRoots)) {
        val rootDir = File(root)
        if (!rootDir.isDirectory) continue
        val sidecarFiles = runCatching {
            rootDir.walkTopDown()
                .onEnter { entry -> !entry.name.startsWith(".") }
                .filter { it.isFile && it.name == DIRECTORY_SIDECAR_FILE }
                .toList()
        }.getOrDefault(emptyList())

        for (file in sidecarFiles) {
            dirs++
            val dir = file.parentFile ?: continue
            val sidecar = try {
                AppJson.decodeFromString(DirectorySidecar.serializer(), file.readText())
            } catch (_: Exception) {
                invalid++
                continue
            }
            for ((name, song) in sidecar.songs) {
                try {
                    val path = File(dir, name).absolutePath
                    if (!File(path).isFile) missingAudio++
                    val key = canonicalTrackKey(path)
                    val stored = store.get(key)
                    val next = restoreSidecarSongInto(stored, key, song)
                    if (stored == next) {
                        unchanged++
                    } else {
                        store.put(next)
                        restored++
                    }
                } catch (_: Exception) {
                    failed++
                }
            }
        }
    }
    store.endBatch()
    return SidecarRestoreReport(
        dirsScanned = dirs,
        songsRestored = restored,
        songsUnchanged = unchanged,
        invalidSidecars = invalid,
        missingAudio = missingAudio,
        failed = failed,
    )
}
