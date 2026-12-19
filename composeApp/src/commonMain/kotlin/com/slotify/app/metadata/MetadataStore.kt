package com.slotify.app.metadata

import com.slotify.app.data.AppFiles
import com.slotify.app.data.AppJson
import com.slotify.app.db.toLocalTrack
import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Non-mandatory sidecar metadata for a track — fetched from MusicMeta
 * providers (keyless: MusicBrainz, Cover Art Archive, LRCLIB, iTunes).
 * Keyed by trackKey (not path) so it survives file swaps and re-downloads.
 *
 * Storage is **SQL only** (`track_metadata`). Portable copy = directory
 * `slotify-metadata.json` sidecars (T14 write / T16 restore). Old sharded
 * metadata-dir JSON runtime API removed at T18.
 */
@Serializable
data class TrackMetadata(
    val trackKey: String,
    val isrc: String = "",
    val title: String = "",
    /**
     * Display artist — multi-credit joined with `"; "` (rule: 1:1 track→artist
     * JSON string). Prefer [artists] for queries / Artists-view fan-out.
     */
    val artist: String = "",
    /**
     * Parsed individual artists (no friends/feat tokens). Empty on legacy rows
     * until the next write re-parses [artist]. Display still uses [artist].
     */
    val artists: List<String> = emptyList(),
    /**
     * True once [artist] has been parsed into [artists] with 2+ credits.
     * Set on info-panel open (and on artist edits) — never inferred at read
     * time without a write so JSON stays the single source of truth.
     */
    val multiArtist: Boolean = false,
    /**
     * User forced [artist] as one credit (e.g. “Sly and the Family Stone”).
     * Parse/write paths must **not** split it into [artists]; queries and
     * Artists-view fan-out treat it as a single name.
     */
    val artistLocked: Boolean = false,
    val album: String = "",
    val artworkUrl: String? = null,
    /** Provider that supplied [artworkUrl] (e.g. "coverartarchive", "itunes"). */
    val artworkProvider: String? = null,
    /**
     * User rejected the album name — never display or query with it again.
     * **Legacy derived flag only** (sidecar format 2). SQL has no boolean —
     * rejects live in `track_album_rejects`. Search must use [isAlbumBanned]
     * / [allAlbumBans], never this flag as a stop signal.
     */
    val albumRejected: Boolean = false,
    /**
     * The title the user rejected (kept after the display name clears)
     * so a later search cannot accept the same name twice.
     * Prefer [albumRejectedNames] when checking bans — multiple FPs are stored there.
     */
    val albumRejectedName: String? = null,
    /**
     * Every album title the user has rejected for this track (false positives).
     * Search must skip **all** of these, not only [albumRejectedName].
     */
    val albumRejectedNames: List<String> = emptyList(),
    /**
     * User locked the album name — every automated write (enrich, backfill,
     * discography, tag sync, artwork-refetch album fill) leaves [album] alone.
     * Manual edit and reject still work; reject clears the lock.
     */
    val albumLocked: Boolean = false,
    /** User rejected the fetched artwork — never fetch or cache art again. */
    val artworkRejected: Boolean = false,
    /**
     * Every artwork URL the user has rejected (false positives). Fetch must
     * skip **all** of these, not only the cleared [artworkUrl].
     */
    val artworkRejectedUrls: List<String> = emptyList(),
    val lyrics: String? = null,
    val genres: List<String> = emptyList(),
    /** Release year (YYYY) when a provider supplied a release date. */
    val year: Int? = null,
    /**
     * Thai music piece — set when filename/title/artist contains Thai script,
     * or marked manually. Routes metadata search toward Thai Music Timeline.
     */
    val isThai: Boolean = false,
    /** Credit/link for Thai Music Timeline when that source answered. */
    val thaiSourceUrl: String? = null,
    val fetchedAtEpochMs: Long = 0L,
)

/** `sidecar_outbox.kind` for a directory `slotify-metadata.json` write. */
const val SIDECAR_OUTBOX_KIND_DIRECTORY = "directory_sidecar"

/**
 * Intent to write one directory sidecar after the metadata txn commits (T14).
 * Enqueued in the **same** SQLite transaction as the `track_metadata` put;
 * completed after the FS write, or left pending for the T15 drain worker.
 */
data class SidecarOutboxRequest(
    val dirPath: String,
    val payloadJson: String,
    val contentHash: String,
    val kind: String = SIDECAR_OUTBOX_KIND_DIRECTORY,
    val fileName: String = DIRECTORY_SIDECAR_FILE,
)

/** True when [name] is on this track’s album false-positive reject list. */
fun TrackMetadata.isAlbumBanned(name: String?): Boolean {
    val t = name?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return albumRejectedNames.any { t.equals(it, ignoreCase = true) } ||
        albumRejectedName?.let { t.equals(it, ignoreCase = true) } == true
}

/** Every distinct banned album title (legacy single name + full list). */
fun TrackMetadata.allAlbumBans(): List<String> =
    (albumRejectedNames + listOfNotNull(albumRejectedName))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/**
 * Write display [TrackMetadata.artist] and keep [TrackMetadata.artists] in
 * sync (parsed list, friends stripped). [TrackMetadata.multiArtist] is true
 * when 2+ credits remain after parse. Use on every artist write.
 *
 * When [TrackMetadata.artistLocked] is set (or [lock] is true), the raw
 * string is stored as a **single** credit — no multi-artist split.
 */
fun TrackMetadata.withArtistField(raw: String, lock: Boolean = artistLocked): TrackMetadata {
    val cleaned = raw.trim()
    if (lock) {
        return copy(
            artist = cleaned,
            artists = if (cleaned.isEmpty()) emptyList() else listOf(cleaned),
            multiArtist = false,
            artistLocked = true,
        )
    }
    val names = artistListOf(null, cleaned)
    return copy(
        artist = names.joinToString("; ").ifEmpty { cleaned },
        artists = names,
        multiArtist = names.size > 1,
    )
}

/**
 * One-shot parse for info-panel open: fill [TrackMetadata.artists] from
 * [TrackMetadata.artist] when empty, set [TrackMetadata.multiArtist], and
 * leave display [TrackMetadata.artist] as the `"; "` join.
 * Returns null when nothing needs writing (already parsed / blank artist).
 *
 * [TrackMetadata.artistLocked] rows are never split — at most fill
 * `artists = [artist]` when the list is still empty.
 */
fun TrackMetadata.parsedForArtistList(): TrackMetadata? {
    if (artistLocked) {
        val single = artist.trim()
        if (single.isEmpty()) return null
        if (artists == listOf(single) && !multiArtist) return null
        return copy(
            artist = single,
            artists = listOf(single),
            multiArtist = false,
        )
    }
    val names = artistListOf(artists, artist)
    if (names.isEmpty()) return null
    val already = artists.isNotEmpty() && multiArtist == (names.size > 1)
    if (already && artists == names) return null
    return copy(
        artist = names.joinToString("; "),
        artists = names,
        multiArtist = names.size > 1,
    )
}

/**
 * Track metadata store — **SQL only** (`track_metadata` via rusqlite).
 * No shard/JSON runtime path (hard cutover + T18 shard API removal).
 *
 * [db] defaults to the process-wide [com.slotify.app.db.SlotifyDb.sharedDb];
 * tests pass a temp-file handle via [com.slotify.app.db.SlotifyDb.openDatabase].
 */
class MetadataStore(
    private val db: () -> com.slotify.app.db.OperationalDb = {
        com.slotify.app.db.SlotifyDb.sharedDb()
    },
    private val now: () -> Long,
) {
    private val json = AppJson
    private val cacheLock = Any()
    private val cache = HashMap<String, TrackMetadata?>()

    private val _revision = MutableStateFlow(0)
    /** Bumped on every write so UI can re-read after analysis/import. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** Batch hooks kept for call-site stability; SQL upserts are per-row (cheap). */
    fun beginBatch() = Unit
    fun endBatch() {
        _revision.value = _revision.value + 1
    }

    fun get(trackKey: String): TrackMetadata? {
        synchronized(cacheLock) {
            if (cache.containsKey(trackKey)) return cache[trackKey]
        }
        val loaded = runCatching {
            val payload = db().getTrackMetadataJson(trackKey) ?: return@runCatching null
            json.decodeFromString<TrackMetadata>(payload)
        }.getOrNull()
        synchronized(cacheLock) {
            cache[trackKey] = loaded
        }
        return loaded
    }

    /**
     * Library index row for an absolute audio path (`local_tracks`).
     * UI titles often live only here when `track_metadata.title` is still blank —
     * sidecar projection must fall back to this so recovery keeps real titles.
     */
    fun localTrackFor(filePath: String): com.slotify.app.model.LocalTrack? = runCatching {
        db().getLocalTrack(filePath)?.toLocalTrack()
    }.getOrNull()

    /**
     * Title/album precedence (user 2026-12-13): **`track_metadata` wins**.
     * When a field is blank, copy the `local_tracks` scan value into this row
     * (initialize / fill-blank only — never overwrite non-blank metadata, never
     * write `local_tracks`) and persist. Returns the row for display / sidecar.
     *
     * No-op for non-`lib:` keys when both sides lack the field.
     */
    fun withLibraryTitleInitialized(meta: TrackMetadata): TrackMetadata {
        if (!isCanonicalTrackKey(meta.trackKey)) return meta
        val path = meta.trackKey.removePrefix("lib:")
        val local = localTrackFor(path) ?: return meta
        val title = if (meta.title.isBlank()) {
            local.title?.trim().orEmpty()
        } else {
            meta.title
        }
        val album = if (meta.album.isBlank()) {
            local.album?.trim().orEmpty()
        } else {
            meta.album
        }
        if (title == meta.title && album == meta.album) return meta
        val next = meta.copy(title = title, album = album)
        put(next)
        return next
    }

    /** Remove one key; true if it existed. */
    fun delete(trackKey: String): Boolean {
        synchronized(cacheLock) { cache.remove(trackKey) }
        val removed = runCatching { db().deleteTrackMetadata(trackKey) }.getOrDefault(false)
        if (removed) _revision.value = _revision.value + 1
        return removed
    }

    /** Every metadata row (key-upgrade pass / diagnostics — not UI hot path). */
    fun allEntries(): List<TrackMetadata> = runCatching {
        val payload = db().listTrackMetadataJson()
        json.decodeFromString<List<TrackMetadata>>(payload)
    }.getOrDefault(emptyList())

    /** Upsert one row (SQL only — no sidecar outbox). */
    fun put(meta: TrackMetadata): TrackMetadata = putInternal(meta, sidecarOutbox = null).first

    /**
     * Upsert one row **and** enqueue its sidecar write in one transaction (T14).
     * Returns the stored row and the outbox id (`-1` when the put failed).
     * Complete with [completeSidecarOutbox] after the FS write, or leave the
     * row pending for the T15 drain worker.
     */
    fun putWithSidecarOutbox(
        meta: TrackMetadata,
        sidecarOutbox: SidecarOutboxRequest,
    ): Pair<TrackMetadata, Long> = putInternal(meta, sidecarOutbox)

    /** Remove one outbox row after a successful sidecar FS write. */
    fun completeSidecarOutbox(outboxId: Long): Boolean {
        if (outboxId < 0) return false
        return runCatching { db().completeSidecarOutbox(outboxId) }.getOrDefault(false)
    }

    /** Pending `sidecar_outbox` rows (tests / drain diagnostics). */
    fun pendingSidecarOutboxCount(): Long =
        runCatching { db().countSidecarOutbox() }.getOrDefault(-1L)

    private fun putInternal(
        meta: TrackMetadata,
        sidecarOutbox: SidecarOutboxRequest?,
    ): Pair<TrackMetadata, Long> {
        val stored = meta.copy(
            fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) meta.fetchedAtEpochMs else now(),
        )
        val payload = json.encodeToString(stored)
        val outboxId = runCatching {
            if (sidecarOutbox != null) {
                db().putTrackMetadataWithSidecarOutbox(payload, sidecarOutbox)
            } else {
                db().putTrackMetadataJson(payload)
                -1L
            }
        }.getOrDefault(-1L)
        synchronized(cacheLock) {
            if (outboxId >= 0) {
                cache[stored.trackKey] = stored
            } else {
                cache.remove(stored.trackKey)
            }
        }
        _revision.value = _revision.value + 1
        return stored to outboxId
    }

    /** FTS5 over title/artist/album/lyrics — matching track keys. */
    fun search(query: String, limit: Int = 50): List<String> = runCatching {
        db().searchTrackMetadata(query, limit.toLong())
    }.getOrDefault(emptyList())

    fun clear() {
        synchronized(cacheLock) { cache.clear() }
        runCatching {
            val handle = db()
            for (m in allEntries()) {
                handle.deleteTrackMetadata(m.trackKey)
            }
        }
        _revision.value = _revision.value + 1
    }

    fun cachedTrackCount(): Int = allEntries().size
}

/** Production store: process-wide SQL via [com.slotify.app.db.SlotifyDb]. */
fun appMetadataStore(): MetadataStore = MetadataStore(now = { nowEpochMs() })
