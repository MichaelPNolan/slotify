package com.slotify.app.metadata

import com.slotify.app.data.AppJson
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.metadata.trackMetadataToSidecarSong
import com.slotify.app.platform.nowEpochMs

/**
 * Canonical **SQL + sidecar** write path for track metadata (hard cutover
 * 2026-12-13) — the only path app code should use when changing [TrackMetadata]:
 *
 * 1. **SQL** — `track_metadata` via [MetadataStore] (rusqlite) — always.
 * 2. **Sidecar outbox (T14)** — when [audioPath] is a real file, the next
 *    `slotify-metadata.json` document is enqueued into `sidecar_outbox` in the
 *    **same transaction** as the metadata put. After commit the FS write runs
 *    inline and the outbox row is completed; a crash between commit and FS
 *    leaves the row for the T15 drain worker.
 * 3. **Sidecar file** — `slotify-metadata.json` beside the audio file in the
 *    **music directory** (portable backup). **Read only by T16 recovery**.
 *
 * Monolithic shard JSON writers are **commented out** (rule 41) — deleted
 * at T18 once all installed apps migrate.
 *
 * **Durable key** is [canonicalTrackKey] (`lib:<resolved path>`) once a file
 * is known; unmatched remote rows use the playlist bootstrap key only until
 * match (then [upgradeSupersededMetadataKeys] folds + deletes the old key).
 * Panel `title|artist` keys are never storage keys.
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
    /** Prepared sidecar document + outbox intent for one audio path. */
    private data class SidecarPlan(
        val dir: java.io.File,
        val next: DirectorySidecar,
        val enqueue: SidecarOutboxRequest,
    )

    /**
     * Read the single durable row for [storageKey] from **SQL only**.
     * Sidecars are never read here (T16 recovery only).
     */
    fun read(storageKey: String, audioPath: String?): TrackMetadata? {
        return store.get(storageKey)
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
     * [audioPath] points at a real file, the directory sidecar (T14: outbox
     * enqueue shares the metadata transaction).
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
        var stamped = meta.copy(trackKey = primary, fetchedAtEpochMs = ts)
        // Metadata title wins; blank → init from local_tracks before sidecar/project.
        stamped = store.withLibraryTitleInitialized(stamped)

        // Build the next sidecar document before put so enqueue can share the txn.
        val plan = if (!audioPath.isNullOrBlank()) {
            runCatching { buildSidecarPlan(audioPath, stamped) }.getOrNull()
        } else {
            null
        }

        val stored = if (plan != null) {
            val (s, outboxId) = store.putWithSidecarOutbox(stamped, plan.enqueue)
            if (outboxId >= 0) {
                // Inline drain until T15 owns the worker: write FS, then complete.
                // FS failure leaves the outbox row pending for crash recovery.
                runCatching {
                    writeDirectorySidecar(plan.dir, plan.next)
                    store.completeSidecarOutbox(outboxId)
                }
            }
            s
        } else {
            store.put(stamped)
        }

        // Same stamped body under every row key — identical timestamp everywhere.
        for (key in ordered.drop(1)) {
            store.put(stored.copy(trackKey = key))
        }
        return stored
    }

    /** Project [meta] into the full next directory sidecar + outbox request. */
    private fun buildSidecarPlan(audioPath: String, meta: TrackMetadata): SidecarPlan? {
        val resolved = resolveSymlinkTarget(audioPath)
        val file = java.io.File(resolved)
        val dir = file.parentFile ?: return null
        val previous = readDirectorySidecar(dir)?.cappedArt()?.songs?.get(file.name)
        // Precedence already applied in write() — project track_metadata only.
        val song = trackMetadataToSidecarSong(meta, previous)
            .copy(fetchedAtEpochMs = meta.fetchedAtEpochMs)
            .cappedArt()
        val next = nextDirectorySidecar(dir, file.name, song)
        val payload = AppJson.encodeToString(DirectorySidecar.serializer(), next)
        return SidecarPlan(
            dir = dir,
            next = next,
            enqueue = SidecarOutboxRequest(
                dirPath = dir.absolutePath,
                payloadJson = payload,
                contentHash = sidecarContentHash(payload),
            ),
        )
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
                albumRejectedNames = (existing.albumRejectedNames + source.albumRejectedNames).distinct(),
                artworkRejectedUrls = (existing.artworkRejectedUrls + source.artworkRejectedUrls).distinct(),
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
        albumRejected = newest.albumRejected || ordered.any { it.albumRejected },
        albumRejectedName = newest.albumRejectedName,
        albumRejectedNames = ordered.flatMap { it.albumRejectedNames }.distinct(),
        artworkRejected = newest.artworkRejected || ordered.any { it.artworkRejected },
        artworkRejectedUrls = ordered.flatMap { it.artworkRejectedUrls }.distinct(),
        isThai = newest.isThai || ordered.any { it.isThai },
        thaiSourceUrl = newest.thaiSourceUrl
            ?: ordered.firstNotNullOfOrNull { it.thaiSourceUrl },
        fetchedAtEpochMs = ordered.maxOf { it.fetchedAtEpochMs },
    )
}

/** Production writer bound to the app sharded store. */
fun appTrackMetadataWriter(store: MetadataStore = appMetadataStore()): TrackMetadataWriter =
    TrackMetadataWriter(store) { nowEpochMs() }
