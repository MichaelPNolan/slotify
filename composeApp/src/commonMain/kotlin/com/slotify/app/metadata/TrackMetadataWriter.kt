package com.slotify.app.metadata

import com.slotify.app.metadata.putDirectorySidecarSong
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.metadata.trackMetadataToSidecarSong
import com.slotify.app.platform.nowEpochMs

/**
 * Canonical **dual-store** read/write for track metadata — the only path app
 * code should use when changing [TrackMetadata]:
 *
 * 1. **Shards** — [MetadataStore] under the metadata directory (app-private).
 * 2. **Sidecar** — `slotify-metadata.json` beside the audio file (portable),
 *    when a real filesystem path is known.
 *
 * **Durable key** is [canonicalTrackKey] (`lib:<resolved path>`) once a file
 * is known; unmatched remote rows use the playlist bootstrap key only until
 * match (then [upgradeSupersededMetadataKeys] folds + deletes the old key).
 * Panel `title|artist` keys are never storage keys.
 *
 * One [TrackMetadata.fetchedAtEpochMs] stamp is applied to every replica so
 * sidecar reconcile (newer-wins) never flip-flops.
 *
 * File tags are a separate concern (writeAudioMetadata / scan).
 *
 * Sits beside [MetadataManager] (fetch) so the whole metadata stack lives in
 * `metadata/` — not in `data/` and not in AppCoordinator.
 */
class TrackMetadataWriter(
    private val store: MetadataStore,
    private val now: () -> Long = { nowEpochMs() },
) {
    /**
     * Read the single durable row for [storageKey]. Sidecar is fallback when
     * the shard has no entry (fresh install / other device); a sidecar hit is
     * imported under [storageKey] with its original timestamp.
     */
    fun read(storageKey: String, audioPath: String?): TrackMetadata? {
        store.get(storageKey)?.let { return it }
        if (audioPath.isNullOrBlank()) return null
        return runCatching {
            val resolved = resolveSymlinkTarget(audioPath)
            val file = java.io.File(resolved)
            val dir = file.parentFile ?: return@runCatching null
            val song = readDirectorySidecar(dir)?.songs?.get(file.name)
                ?: return@runCatching null
            val imported = sidecarSongToTrackMetadata(storageKey, song)
            write(
                audioPath = audioPath,
                meta = imported,
                keys = listOf(storageKey),
                preserveStamp = true,
            )
            imported
        }.getOrNull()
    }

    /**
     * Write [meta] under [storageKey] only (plus sidecar when [audioPath] is a
     * real file). Forces [TrackMetadata.trackKey] to [storageKey].
     */
    fun writeDurable(
        audioPath: String?,
        storageKey: String,
        meta: TrackMetadata,
        preserveStamp: Boolean = false,
    ): TrackMetadata = write(
        audioPath = audioPath,
        meta = meta.copy(trackKey = storageKey),
        keys = listOf(storageKey),
        preserveStamp = preserveStamp,
    )

    /**
     * Write [meta] under every id in [keys] (first key is primary) and, when
     * [audioPath] points at a real file, the directory sidecar.
     * Prefer [writeDurable] for normal app writes (single canonical key).
     *
     * [preserveStamp] keeps [TrackMetadata.fetchedAtEpochMs] when positive
     * (sidecar import); default restamps with [now] so both stores match.
     */
    fun write(
        audioPath: String?,
        meta: TrackMetadata,
        keys: List<String>,
        preserveStamp: Boolean = false,
    ): TrackMetadata {
        val ordered = keys.filter { it.isNotBlank() }.distinct()
        require(ordered.isNotEmpty()) { "TrackMetadataWriter.write needs at least one key" }
        val primary = ordered.first()
        val ts = if (preserveStamp && meta.fetchedAtEpochMs > 0) {
            meta.fetchedAtEpochMs
        } else {
            now()
        }
        val stamped = meta.copy(trackKey = primary, fetchedAtEpochMs = ts)
        val stored = store.put(stamped)

        if (!audioPath.isNullOrBlank()) {
            runCatching {
                val resolved = resolveSymlinkTarget(audioPath)
                val file = java.io.File(resolved)
                val dir = file.parentFile ?: return@runCatching
                val previous = readDirectorySidecar(dir)?.songs?.get(file.name)
                val song = trackMetadataToSidecarSong(stored, previous)
                    .copy(fetchedAtEpochMs = ts)
                putDirectorySidecarSong(dir, file.name, song)
            }
        }

        // Same stamped body under every row key — identical timestamp everywhere.
        for (key in ordered.drop(1)) {
            store.put(stored.copy(trackKey = key))
        }
        return stored
    }

    /**
     * Fill **blank** album/title/artist on [keys] from [source] (fetch mirror).
     * Never overwrites a non-blank stored field. Same stamp on every write.
     * Creates a missing key from [source] so a remote-only fetch still leaves
     * a panel/`lib:` row for grouping (blank-first reads used to shadow it).
     */
    fun fillBlankFields(
        audioPath: String?,
        source: TrackMetadata,
        keys: List<String>,
    ) {
        val ts = now()
        for (key in keys.filter { it.isNotBlank() && it != source.trackKey }.distinct()) {
            val existing = store.get(key)
            if (existing == null) {
                if (source.album.isBlank() && source.title.isBlank() && source.artist.isBlank()) {
                    continue
                }
                store.put(source.copy(trackKey = key, fetchedAtEpochMs = ts))
                continue
            }
            val album = existing.album.ifBlank { source.album }
            val title = existing.title.ifBlank { source.title }
            val artist = existing.artist.ifBlank { source.artist }
            if (album == existing.album && title == existing.title && artist == existing.artist) {
                continue
            }
            var next = existing.copy(
                trackKey = key,
                album = album,
                title = title,
                albumLocked = existing.albumLocked || source.albumLocked,
                albumRejected = existing.albumRejected || source.albumRejected,
                albumRejectedName = existing.albumRejectedName ?: source.albumRejectedName,
                fetchedAtEpochMs = ts,
            )
            if (artist != existing.artist) next = next.withArtistField(artist)
            store.put(next)
            // Keep sidecar aligned when this key is the file-backed identity.
            if (audioPath != null && key == "lib:$audioPath") {
                write(audioPath, next, listOf(key))
            }
        }
    }
}

/**
 * Field-level merge used **only** while folding superseded keys in
 * [upgradeSupersededMetadataKeys] (one-shot), not as a permanent read path.
 *
 * Newest [TrackMetadata.fetchedAtEpochMs] wins for lock/reject/structure;
 * **non-blank strings win over blank** so a blank panel row cannot erase an
 * album that only existed under the remote key.
 */
fun mergeTrackMetadataHits(hits: List<TrackMetadata>): TrackMetadata? {
    if (hits.isEmpty()) return null
    if (hits.size == 1) return hits.first()
    val ordered = hits.sortedByDescending { it.fetchedAtEpochMs }
    val newest = ordered.first()
    fun pickString(sel: (TrackMetadata) -> String?): String? =
        ordered.firstNotNullOfOrNull { m -> sel(m)?.trim()?.takeIf { it.isNotEmpty() } }
    val album = ordered.firstNotNullOfOrNull { m ->
        m.album.trim().takeIf {
            it.isNotEmpty() && !it.equals("Unknown album", ignoreCase = true)
        }
    } ?: newest.album
    return newest.copy(
        title = pickString { it.title } ?: newest.title,
        artist = pickString { it.artist } ?: newest.artist,
        album = album,
        artists = ordered.firstNotNullOfOrNull { m -> m.artists.takeIf { it.isNotEmpty() } }
            ?: newest.artists,
        multiArtist = ordered.any { it.multiArtist },
        isrc = pickString { it.isrc } ?: newest.isrc,
        artworkUrl = ordered.firstNotNullOfOrNull { it.artworkUrl?.trim()?.takeIf { s -> s.isNotEmpty() } },
        artworkProvider = ordered.firstNotNullOfOrNull { it.artworkProvider },
        lyrics = ordered.firstNotNullOfOrNull { it.lyrics?.trim()?.takeIf { s -> s.isNotEmpty() } },
        genres = ordered.firstNotNullOfOrNull { m -> m.genres.takeIf { it.isNotEmpty() } }
            ?: newest.genres,
        year = ordered.firstNotNullOfOrNull { it.year },
        albumLocked = newest.albumLocked,
        albumRejected = newest.albumRejected,
        albumRejectedName = newest.albumRejectedName,
        artworkRejected = newest.artworkRejected,
        isThai = newest.isThai || ordered.any { it.isThai },
        thaiSourceUrl = newest.thaiSourceUrl
            ?: ordered.firstNotNullOfOrNull { it.thaiSourceUrl },
        fetchedAtEpochMs = ordered.maxOf { it.fetchedAtEpochMs },
    )
}

/** Production writer bound to the app sharded store. */
fun appTrackMetadataWriter(store: MetadataStore = appMetadataStore()): TrackMetadataWriter =
    TrackMetadataWriter(store) { nowEpochMs() }
