package com.slotify.app.metadata

import com.slotify.app.data.AppJson

import com.slotify.app.data.writeTextAtomicUnique

import java.io.File
import kotlinx.serialization.Serializable

const val DIRECTORY_SIDECAR_FILE = "slotify-metadata.json"

/** Sidecar format that added user-intent fields on [SidecarSong]. */
const val DIRECTORY_SIDECAR_FORMAT_USER_FLAGS = 2

/**
 * Max base64 characters kept per song in a sidecar (~192KB binary).
 * Larger covers live in `.cover.jpg` / cache only — embedding them made
 * folder sidecars 20MB+ and OOM'd Android’s 256MB heap on encode/decode.
 */
const val MAX_SIDECAR_ART_BASE64_CHARS = 262_144

/** Drop oversized embedded art; keep [SidecarSong.artworkUrl] for re-download. */
fun SidecarSong.cappedArt(): SidecarSong {
    val b64 = artworkJpegBase64 ?: return this
    if (b64.length <= MAX_SIDECAR_ART_BASE64_CHARS) return this
    return copy(artworkJpegBase64 = null)
}

/** Cap every song’s embedded art (used before encoding a full directory doc). */
fun DirectorySidecar.cappedArt(): DirectorySidecar {
    val needsCap = songs.values.any {
        (it.artworkJpegBase64?.length ?: 0) > MAX_SIDECAR_ART_BASE64_CHARS
    }
    if (!needsCap) return this
    return copy(songs = songs.mapValues { it.value.cappedArt() })
}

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
    /** Parsed multi-artist credits (portable with the folder sidecar). */
    val artists: List<String> = emptyList(),
    /** True when [artists] holds 2+ credits (set after panel-open parse). */
    val multiArtist: Boolean = false,
    /** User forced [artist] as one credit — never split into [artists]. */
    val artistLocked: Boolean = false,
    val album: String = "",
    val isrc: String = "",
    val genres: List<String> = emptyList(),
    val lyrics: String? = null,
    val artworkUrl: String? = null,
    /** Fetched cover bytes, base64 (java.util.Base64) — lives beside the songs. */
    val artworkJpegBase64: String? = null,
    val fetchedAtEpochMs: Long = 0L,
    // ── User intent (format 2) — portable across installs ──
    /** User locked the album name — automated fetches must leave it alone. */
    val albumLocked: Boolean = false,
    /** User rejected the album name — never display or query with it again. */
    val albumRejected: Boolean = false,
    /** Title the user rejected so a later search cannot accept it twice. */
    val albumRejectedName: String? = null,
    /** Every album title rejected (false positives) — search skips all of these. */
    val albumRejectedNames: List<String> = emptyList(),
    /** User rejected fetched artwork — never fetch or cache art again. */
    val artworkRejected: Boolean = false,
    /** Every artwork URL rejected (false positives). */
    val artworkRejectedUrls: List<String> = emptyList(),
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

private val sidecarJson = AppJson

/** Read the sidecar in [dir] (null when absent/unreadable). */
fun readDirectorySidecar(dir: File): DirectorySidecar? {
    val file = File(dir, DIRECTORY_SIDECAR_FILE)
    if (!file.isFile) return null
    return runCatching {
        sidecarJson.decodeFromString(DirectorySidecar.serializer(), file.readText())
    }.getOrNull()
}

/** Write the sidecar in [dir] (unique tmp + rename — concurrent-safe). */
fun writeDirectorySidecar(dir: File, sidecar: DirectorySidecar) {
    dir.mkdirs()
    writeTextAtomicUnique(
        File(dir, DIRECTORY_SIDECAR_FILE),
        sidecarJson.encodeToString(DirectorySidecar.serializer(), sidecar),
    )
}

/** Insert or replace one song entry in [dir]'s sidecar. */
fun putDirectorySidecarSong(dir: File, fileName: String, song: SidecarSong): DirectorySidecar {
    val next = nextDirectorySidecar(dir, fileName, song)
    writeDirectorySidecar(dir, next)
    return next
}

/**
 * Merge [song] into the sidecar currently on disk under [dir] — **no write**.
 * Used to build the full next document for the T14 outbox payload.
 */
fun nextDirectorySidecar(dir: File, fileName: String, song: SidecarSong): DirectorySidecar {
    val current = readDirectorySidecar(dir)?.cappedArt() ?: DirectorySidecar()
    val next = current.copy(
        formatVersion = maxOf(current.formatVersion, DIRECTORY_SIDECAR_FORMAT_USER_FLAGS),
        songs = current.songs + (fileName to song.cappedArt()),
        updatedAtEpochMs = song.fetchedAtEpochMs.takeIf { it > 0 }
            ?: current.updatedAtEpochMs,
    )
    return next.cappedArt()
}

/** SHA-256 hex of [payload] — outbox `content_hash` (T15 no-op skip). */
fun sidecarContentHash(payload: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** Build app-private identity from a portable folder sidecar entry. */
fun sidecarSongToTrackMetadata(trackKey: String, song: SidecarSong): TrackMetadata =
    TrackMetadata(
        trackKey = trackKey,
        isrc = song.isrc,
        title = song.title,
        artist = song.artist,
        artists = song.artists,
        multiArtist = song.multiArtist || song.artists.size > 1,
        artistLocked = song.artistLocked,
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
 * Title / artist / isrc: **stored JSON wins when non-blank** — a sidecar
 * must not clobber a local curated edit during Scan.
 */
fun mergeSidecarSongInto(
    stored: TrackMetadata?,
    trackKey: String,
    song: SidecarSong,
): TrackMetadata {
    if (stored == null) return sidecarSongToTrackMetadata(trackKey, song)
    return stored.copy(
        isrc = stored.isrc.ifBlank { song.isrc },
        title = stored.title.ifBlank { song.title },
        artist = stored.artist.ifBlank { song.artist },
        artists = when {
            stored.artistLocked -> listOf(stored.artist).filter { it.isNotBlank() }
                .ifEmpty { stored.artists }
            else -> stored.artists.ifEmpty { song.artists }
        },
        multiArtist = if (stored.artistLocked) {
            false
        } else {
            stored.multiArtist || song.multiArtist || stored.artists.size > 1
        },
        artistLocked = stored.artistLocked || song.artistLocked,
        album = if (stored.albumLocked) {
            stored.album
        } else {
            stored.album.ifBlank { song.album }
        },
        artworkUrl = when {
            stored.artworkRejected -> null
            else -> stored.artworkUrl ?: song.artworkUrl
        },
        albumLocked = stored.albumLocked || song.albumLocked,
        albumRejected = stored.albumRejected || song.albumRejected,
        albumRejectedName = stored.albumRejectedName ?: song.albumRejectedName,
        albumRejectedNames = (stored.albumRejectedNames + song.albumRejectedNames).distinct(),
        artworkRejected = stored.artworkRejected || song.artworkRejected,
        artworkRejectedUrls = (stored.artworkRejectedUrls + song.artworkRejectedUrls).distinct(),
        lyrics = stored.lyrics ?: song.lyrics,
        genres = stored.genres.ifEmpty { song.genres },
        year = stored.year ?: song.year,
        isThai = stored.isThai || song.isThai,
        thaiSourceUrl = stored.thaiSourceUrl ?: song.thaiSourceUrl,
        fetchedAtEpochMs = maxOf(stored.fetchedAtEpochMs, song.fetchedAtEpochMs),
    )
}

/** Project app-private identity + user flags into a portable [SidecarSong]. */
fun trackMetadataToSidecarSong(meta: TrackMetadata, previous: SidecarSong? = null): SidecarSong =
    SidecarSong(
        title = meta.title.ifBlank { previous?.title ?: "" },
        artist = meta.artist.ifBlank { previous?.artist ?: "" },
        artists = if (meta.artistLocked) {
            listOf(meta.artist.trim()).filter { it.isNotEmpty() }
                .ifEmpty { previous?.artists ?: emptyList() }
        } else {
            meta.artists.ifEmpty { previous?.artists ?: emptyList() }
        },
        multiArtist = if (meta.artistLocked) {
            false
        } else {
            meta.multiArtist || meta.artists.size > 1 || (previous?.multiArtist == true)
        },
        artistLocked = meta.artistLocked,
        album = meta.album.ifBlank { previous?.album ?: "" },
        isrc = meta.isrc.ifBlank { previous?.isrc ?: "" },
        genres = meta.genres.ifEmpty { previous?.genres ?: emptyList() },
        lyrics = meta.lyrics ?: previous?.lyrics,
        artworkUrl = meta.artworkUrl ?: previous?.artworkUrl,
        artworkJpegBase64 = previous?.artworkJpegBase64?.takeIf {
            it.length <= MAX_SIDECAR_ART_BASE64_CHARS
        },
        fetchedAtEpochMs = meta.fetchedAtEpochMs.takeIf { it > 0 }
            ?: (previous?.fetchedAtEpochMs ?: 0L),
        albumLocked = meta.albumLocked,
        albumRejected = meta.albumRejected,
        albumRejectedName = meta.albumRejectedName,
        albumRejectedNames = meta.albumRejectedNames,
        artworkRejected = meta.artworkRejected,
        artworkRejectedUrls = meta.artworkRejectedUrls,
        year = meta.year ?: previous?.year,
        isThai = meta.isThai,
        thaiSourceUrl = meta.thaiSourceUrl ?: previous?.thaiSourceUrl,
    )

/**
 * Last-writer-wins between a shard row and a directory sidecar entry.
 *
 * - Content comes from whichever side has the **newer** [TrackMetadata.fetchedAtEpochMs]
 *   (blank fields still fill from the other side so portable data is not lost).
 * - User flags (lock / reject / Thai) are **OR**’d from both.
 * - Both results are stamped with the **same** equalized timestamp (`max` of the two)
 *   so the next read sees matching versions and does not flip-flop.
 *
 * [stored] must already carry a non-blank [TrackMetadata.trackKey].
 */
fun reconcileTrackAndSidecar(
    stored: TrackMetadata,
    song: SidecarSong,
): Pair<TrackMetadata, SidecarSong> {
    val ts = maxOf(stored.fetchedAtEpochMs, song.fetchedAtEpochMs)
    val storeWins = stored.fetchedAtEpochMs >= song.fetchedAtEpochMs
    val base = if (storeWins) {
        stored.copy(
            isrc = stored.isrc.ifBlank { song.isrc },
            title = stored.title.ifBlank { song.title },
            artist = stored.artist.ifBlank { song.artist },
            artists = stored.artists.ifEmpty { song.artists },
            multiArtist = stored.multiArtist || song.multiArtist || stored.artists.size > 1,
            album = if (stored.albumLocked) stored.album else stored.album.ifBlank { song.album },
            artworkUrl = when {
                stored.artworkRejected -> null
                else -> stored.artworkUrl ?: song.artworkUrl
            },
            lyrics = stored.lyrics ?: song.lyrics,
            genres = stored.genres.ifEmpty { song.genres },
            year = stored.year ?: song.year,
            isThai = stored.isThai || song.isThai,
            thaiSourceUrl = stored.thaiSourceUrl ?: song.thaiSourceUrl,
        )
    } else {
        val fromSong = sidecarSongToTrackMetadata(stored.trackKey, song)
        fromSong.copy(
            isrc = fromSong.isrc.ifBlank { stored.isrc },
            title = fromSong.title.ifBlank { stored.title },
            artist = fromSong.artist.ifBlank { stored.artist },
            artists = fromSong.artists.ifEmpty { stored.artists },
            multiArtist = fromSong.multiArtist || stored.multiArtist || fromSong.artists.size > 1,
            album = if (fromSong.albumLocked) fromSong.album else fromSong.album.ifBlank { stored.album },
            artworkUrl = when {
                fromSong.artworkRejected -> null
                else -> fromSong.artworkUrl ?: stored.artworkUrl
            },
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
        )
    }
    val meta = base.copy(
        albumLocked = base.albumLocked || stored.albumLocked || song.albumLocked,
        albumRejected = base.albumRejected || stored.albumRejected || song.albumRejected,
        albumRejectedName = base.albumRejectedName ?: stored.albumRejectedName ?: song.albumRejectedName,
        albumRejectedNames = (base.albumRejectedNames + stored.albumRejectedNames + song.albumRejectedNames).distinct(),
        artworkRejectedUrls = (base.artworkRejectedUrls + stored.artworkRejectedUrls + song.artworkRejectedUrls).distinct(),
        artworkRejected = base.artworkRejected || stored.artworkRejected || song.artworkRejected,
        fetchedAtEpochMs = ts,
    )
    val syncedSong = trackMetadataToSidecarSong(meta, previous = song).copy(fetchedAtEpochMs = ts)
    return meta to syncedSong
}
