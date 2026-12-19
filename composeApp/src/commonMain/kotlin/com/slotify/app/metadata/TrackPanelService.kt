package com.slotify.app.metadata

import com.slotify.app.data.AppRepository
import com.slotify.app.data.AppSettings
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.library.parseFilename
import com.slotify.app.library.writeAudioMetadata
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RemoteArtist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Info-panel row shaping, canonical artist/album reads + seed, browse
 * projection, and fill-empty enrichment (HANDOFF redesign T1).
 * Package map rule 33: metadata concerns live under `metadata/`.
 *
 * Batch status/job for playlist backfill + find-empty share one in-flight
 * slot (second press cancels) — owned here, re-exported by AppCoordinator.
 */
class TrackPanelService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val metadataStore: MetadataStore,
        val metaWriter: TrackMetadataWriter,
        val musicMeta: MusicMetaService,
        val repository: AppRepository,
        val playlists: () -> List<AppPlaylist>,
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val settings: () -> AppSettings,
        val getMetaForRow: (ResolvedPlaylistTrack) -> TrackMetadata?,
        val putMetaForRow: (ResolvedPlaylistTrack, TrackMetadata) -> TrackMetadata,
        val emit: (String) -> Unit,
        val enrichRow: suspend (ResolvedPlaylistTrack, Boolean) -> TrackMetadata?,
    )

    private val _metadataBatchStatus = MutableStateFlow<String?>(null)
    /** In-flight metadata backfill / find-empty (info panel progress). */
    val metadataBatchStatus: StateFlow<String?> = _metadataBatchStatus.asStateFlow()
    private var metadataBatchJob: Job? = null

    /** True while a metadata batch is running or still cancelling (`!isCompleted`). */
    fun metadataBatchActive(): Boolean = metadataBatchJob?.let { !it.isCompleted } == true

    /** Cooperative stop for graceful shutdown (cancels after current item). */
    fun stopMetadataBatch() {
        metadataBatchJob?.cancel()
        _metadataBatchStatus.value = null
    }

    /** Job still winding down after cancel — shutdown waits on this. */
    fun metadataBatchJobOrNull(): Job? = metadataBatchJob?.takeIf { !it.isCompleted }

    /** Same key TrackInfoPanel uses for a library file (file tags → synthetic remote). */
    fun panelTrackKey(track: LocalTrack): String = Matcher.trackKey(panelRow(track).remote)

    /** Synthetic playlist-shaped row so TrackInfoPanel can run on a library file. */
    fun panelRow(track: LocalTrack): ResolvedPlaylistTrack = ResolvedPlaylistTrack(
        remote = RemoteTrack(
            name = track.displayTitle,
            artists = listOf(RemoteArtist(name = track.artist ?: "")),
            albumName = track.album,
            durationMs = track.durationMs,
            trackNumber = track.trackNumber,
            isrc = track.isrc,
        ),
        match = com.slotify.app.model.TrackMatch(local = track, confidence = 1.0, isManual = true),
    )

    /**
     * Stored album for grouping: metadata (incl. locked) wins over file tags.
     * Reads **only** [canonicalTrackKey] for the path — one durable row.
     */
    fun effectiveAlbumName(track: LocalTrack): String? {
        val meta = albumMetaForPath(track.filePath)
        val fromMeta = meta?.album?.takeIf { it.isNotBlank() && !it.equals("Unknown album", true) }
        return fromMeta ?: track.album?.takeIf { it.isNotBlank() && !it.equals("Unknown album", true) }
    }

    /** Durable metadata row for [filePath] under the canonical path key. */
    private fun albumMetaForPath(filePath: String): TrackMetadata? =
        host.metadataStore.get(canonicalTrackKey(filePath))

    /**
     * Canonical artist for this track — **one JSON field** (`TrackMetadata.artist`,
     * mirrored to `lib:` + sidecar). An artist may own many tracks; a track has
     * a single artist entry (multi-artist = one string, e.g. `"A; B"`).
     *
     * Read path is side-effect free: JSON if present, else the same seed order
     * [seedCanonicalArtists] would write (remote → tags). Call
     * [seedCanonicalArtists] from a LaunchedEffect so JSON becomes the single
     * source of truth; after that, tags/remotes are ignored.
     */
    fun effectiveArtistName(track: LocalTrack): String =
        storedArtist(track) ?: seedArtist(track) ?: track.displayArtist

    /** Non-blank artist already in metadata JSON under the canonical path key. */
    private fun storedArtist(track: LocalTrack): String? {
        val meta = host.metadataStore.get(canonicalTrackKey(track.filePath))
        return usableArtist(meta?.artist)
    }

    private fun usableArtist(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        if (isMissingArtistName(t)) return null
        if (t.equals("Unknown artist", ignoreCase = true)) return null
        return t
    }

    /**
     * Seed only: **file tags first** (real artist on a YT download), then
     * playlist remote (channel names like “7clouds Rock”). Never overrides JSON.
     */
    private fun seedArtist(track: LocalTrack): String? =
        usableArtist(track.artist)
            ?: usableArtist(track.displayArtist.takeIf { it != "Unknown artist" })
            ?: remoteArtistForPath(track.filePath)

    /**
     * Write the single canonical artist into metadata JSON for this file
     * under [canonicalTrackKey] + portable sidecar.
     * No-op unless [canSeedArtistFromTags] (JSON has no usable artist yet).
     */
    private fun writeCanonicalArtist(track: LocalTrack, artist: String) {
        val path = track.filePath
        val key = canonicalTrackKey(path)
        val existing = host.metadataStore.get(key)
        if (!canSeedArtistFromTags(existing?.artist)) return
        val base = existing ?: TrackMetadata(trackKey = key)
        val updated = base.withArtistField(artist)
        host.metaWriter.write(path, updated, listOf(key))
    }

    /**
     * Info-panel open: parse display [TrackMetadata.artist] into
     * [TrackMetadata.artists] once and set [TrackMetadata.multiArtist] when
     * 2+ credits. No-op if already parsed. Writes go through
     * [putMetaForRow] (shard + portable sidecar, same timestamp).
     */
    fun ensureArtistListParsed(row: ResolvedPlaylistTrack) {
        // SQL read off Main — Android panel open used to hitch here.
        scope.launch(Dispatchers.IO) {
            val meta = host.getMetaForRow(row) ?: return@launch
            val updated = meta.parsedForArtistList() ?: return@launch
            host.putMetaForRow(row, updated)
        }
    }

    /**
     * Fill missing JSON artists only (tags → remote). Call from a launched
     * effect, not composition. Returns rows written.
     *
     * **Rule 26:** tags/remote seed **only when** [canSeedArtistFromTags]
     * (no usable JSON artist). Never overwrite a stored/manual artist —
     * a later tag change is not a reason to revert JSON (LMLY / 9821huihui).
     */
    fun seedCanonicalArtists(tracks: List<LocalTrack>): Int {
        if (tracks.isEmpty()) return 0
        val remoteByPath = remoteArtistIndex()
        var wrote = 0
        // One revision bump at the end — per-put bumps cancelled the Artists
        // group effect mid-run and left the list empty (“Nothing matches”).
        host.metadataStore.beginBatch()
        try {
            for (t in tracks) {
                if (!canSeedArtistFromTags(storedArtist(t))) continue
                val tags = usableArtist(t.artist)
                    ?: usableArtist(t.displayArtist.takeIf { it != "Unknown artist" })
                val remote = remoteByPath[t.filePath]
                    ?: remoteByPath[runCatching { resolveSymlinkTarget(t.filePath) }
                        .getOrDefault(t.filePath)]
                val seed = tags ?: remote ?: continue
                writeCanonicalArtist(t, seed)
                wrote++
            }
        } finally {
            host.metadataStore.endBatch()
        }
        return wrote
    }

    /**
     * Fill missing artists (seed: remote → tags). Call from a launched
     * effect, not composition. Returns rows written. Writes hop to IO —
     * SQL put is not safe on the Android main thread.
     */
    fun seedCanonicalArtistsAsync(tracks: List<LocalTrack>) {
        scope.launch(Dispatchers.IO) { seedCanonicalArtists(tracks) }
    }

    private fun remoteArtistForPath(filePath: String): String? =
        remoteArtistIndex()[filePath]
            ?: remoteArtistIndex()[resolveSymlinkTarget(filePath)]

    /**
     * path → playlist remote artist (first hit). Built once per call site batch
     * — the old nested loop was O(playlists × rows) **per track** and froze
     * Library open on Main.
     */
    private fun remoteArtistIndex(): Map<String, String> {
        val map = HashMap<String, String>()
        for (pl in host.playlists()) {
            for (row in pl.resolvedTracks) {
                val local = row.match?.local?.filePath ?: continue
                val name = usableArtist(row.remote.artistNames) ?: continue
                map.putIfAbsent(local, name)
                val resolved = runCatching { resolveSymlinkTarget(local) }.getOrDefault(local)
                map.putIfAbsent(resolved, name)
            }
        }
        return map
    }

    /**
     * Browse rows with the canonical artist/album applied for grouping.
     * Reads **only** [canonicalTrackKey] (one durable row per file).
     *
     * Bulk-loads album names once instead of N× `get()` — album-found
     * refresh used to issue thousands of FFI round-trips on the phone.
     */
    fun libraryTracksForBrowse(tracks: List<LocalTrack>): List<LocalTrack> {
        if (tracks.isEmpty()) return tracks
        val remoteByPath = remoteArtistIndex()
        val albumByKey = HashMap<String, String>(tracks.size)
        for (m in host.metadataStore.allEntries()) {
            if (!m.trackKey.startsWith("lib:")) continue
            if (m.album.isBlank() || m.album.equals("Unknown album", true)) continue
            albumByKey[m.trackKey] = m.album
        }
        return tracks.map { t ->
            val artist = storedArtist(t)
                ?: remoteByPath[t.filePath]
                ?: remoteByPath[resolveSymlinkTarget(t.filePath)]
                ?: usableArtist(t.artist)
                ?: usableArtist(t.displayArtist.takeIf { it != "Unknown artist" })
                ?: t.displayArtist
            val album = albumByKey[canonicalTrackKey(t.filePath)]
                ?: t.album?.takeIf { it.isNotBlank() && !it.equals("Unknown album", true) }
            t.copy(
                artist = artist,
                album = album,
            )
        }
    }

    /** Toggle a playlist-wide metadata backfill (info panel button, T23). */
    fun togglePlaylistMetadataBackfill(playlistId: String) {
        val running = metadataBatchJob
        if (running?.isActive == true) {
            running.cancel()
            _metadataBatchStatus.value = null
            return
        }
        metadataBatchJob = scope.launch {
            val playlist = host.playlists().find { it.id == playlistId } ?: return@launch
            val missing = playlist.resolvedTracks.filter { row ->
                host.getMetaForRow(row) == null
            }
            if (missing.isEmpty()) {
                host.emit("Metadata already fetched for every track")
                return@launch
            }
            missing.forEachIndexed { i, row ->
                _metadataBatchStatus.value = "Metadata ${i + 1}/${missing.size}…"
                host.enrichRow(row, true)
            }
            _metadataBatchStatus.value = null
            host.emit("Metadata: fetched ${missing.size} track(s)")
        }
    }

    /**
     * “Find empty fields” for **one** track (info panel) — not a library batch.
     * Fills Artist first, then enriches remaining gaps. Second press cancels.
     */
    fun findEmptyFieldsForTrack(track: LocalTrack) {
        val running = metadataBatchJob
        if (running?.isActive == true) {
            running.cancel()
            _metadataBatchStatus.value = null
            host.emit("Find empty fields cancelled")
            return
        }
        metadataBatchJob = scope.launch {
            val summary = fillEmptyFieldsForTrack(track, statusPrefix = "Find empty")
            if (summary.isBlank()) {
                host.emit("Find empty: nothing to do — all fields present")
            } else {
                host.emit("Find empty: $summary")
            }
        }
    }

    /**
     * Fill-empty-only batch for a fixed track list (e.g. one MetaPlay member:
     * album / artist / playlist). Uses [fillEmptyFieldsForTrack] so non-blank
     * fields (title, album, lyrics already set…) are never overwritten.
     * Second press cancels.
     */
    fun toggleMemberMetadataFillEmpty(tracks: List<LocalTrack>, memberLabel: String) {
        val running = metadataBatchJob
        if (running?.isActive == true) {
            running.cancel()
            _metadataBatchStatus.value = null
            host.emit("Metadata fill-empty cancelled")
            return
        }
        metadataBatchJob = scope.launch {
            val targets = tracks.filter { t ->
                if (t.mark != null) return@filter false
                val meta = host.metadataStore.get(canonicalTrackKey(t.filePath))
                missingEmptyFields(t.artist, t.title, meta).isNotEmpty()
            }
            if (targets.isEmpty()) {
                host.emit("“$memberLabel”: no empty fields to fill")
                return@launch
            }
            targets.forEachIndexed { i, track ->
                _metadataBatchStatus.value =
                    "Fill empty ${i + 1}/${targets.size} · $memberLabel"
                fillEmptyFieldsForTrack(track, statusPrefix = "Fill empty")
            }
            _metadataBatchStatus.value = null
            host.emit("“$memberLabel”: filled empty fields on ${targets.size} track(s)")
        }
    }

    /**
     * Fill only blank fields for one track (artist → enrich remaining).
     * Never overwrites non-blank stored metadata ([TrackMetadataWriter.fillBlankFields]
     * inside enrich). Returns a short summary for the caller to emit.
     */
    private suspend fun fillEmptyFieldsForTrack(
        track: LocalTrack,
        statusPrefix: String,
    ): String {
        val title = track.displayTitle
        _metadataBatchStatus.value = "$statusPrefix · $title"

        val key = canonicalTrackKey(track.filePath)
        var meta = host.metadataStore.get(key)
        var beforeFields = missingEmptyFields(track.artist, track.title, meta)

        // ── Artist first ──
        var artistFilled = false
        if (EmptyField.ARTIST in beforeFields) {
            val fromMeta = meta?.artist?.takeIf { !isMissingArtistName(it) }
            val fromFile = track.artist?.takeIf { !isMissingArtistName(it) }
            val fromName = parseFilename(track.nameForFilenameParse).artist
                ?.takeIf { !isMissingArtistName(it) }
            val artist = fromMeta ?: fromFile ?: fromName
            if (artist != null) {
                if (isMissingArtistName(track.artist) &&
                    !track.filePath.startsWith("content://")
                ) {
                    withContext(Dispatchers.IO) {
                        writeAudioMetadata(
                            path = track.filePath,
                            title = null,
                            artist = artist,
                            album = null,
                            isrc = null,
                        )
                    }
                    host.updateLibrary(host.library().map { t ->
                        if (t.filePath == track.filePath) t.copy(artist = artist) else t
                    })
                    withContext(Dispatchers.IO) {
                        host.repository.saveLibrary(host.library())
                    }
                }
                val stored = meta ?: TrackMetadata(trackKey = key)
                if (isMissingArtistName(stored.artist)) {
                    host.metaWriter.writeDurable(
                        audioPath = track.filePath,
                        storageKey = key,
                        meta = stored.withArtistField(artist),
                    )
                }
                artistFilled = true
                meta = host.metadataStore.get(key)
                beforeFields = missingEmptyFields(track.artist, track.title, meta)
            }
        }

        // ── Remaining fields via enrich (fill-blank only inside writer) ──
        var enriched = false
        var thaiSkipped = false
        if (beforeFields.isNotEmpty()) {
            val tmtKey = host.settings().thaimusApiKey
            val isThai = meta?.isThai == true ||
                looksThai(
                    title = track.title ?: track.displayTitle,
                    artist = track.artist,
                    album = track.album,
                    pathHint = track.nameForFilenameParse,
                )
            if (isThai && shouldSkipThaiEnrichmentWithoutKey(true, tmtKey)) {
                thaiSkipped = true
            } else {
                _metadataBatchStatus.value =
                    "$statusPrefix · ${if (isThai) "Thai·" else ""}$title"
                val artistQuery = (meta?.artist?.takeIf { !isMissingArtistName(it) })
                    ?: track.artist?.takeIf { !isMissingArtistName(it) }
                    ?: parseFilename(track.nameForFilenameParse).artist
                    ?: ""
                host.musicMeta.enrichTrack(
                    trackKey = key,
                    title = meta?.title?.takeIf { it.isNotBlank() } ?: track.displayTitle,
                    artist = artistQuery,
                    album = meta?.album?.takeIf { it.isNotBlank() } ?: track.album,
                    isrc = meta?.isrc ?: track.isrc ?: "",
                    onSource = { name ->
                        _metadataBatchStatus.value =
                            "$statusPrefix · ${if (isThai) "Thai·" else ""}$title · $name"
                    },
                )
                enriched = true
                val afterEnrich = host.metadataStore.get(key)
                val foundArtist = afterEnrich?.artist?.takeIf { !isMissingArtistName(it) }
                if (foundArtist != null && isMissingArtistName(track.artist) &&
                    !track.filePath.startsWith("content://")
                ) {
                    withContext(Dispatchers.IO) {
                        writeAudioMetadata(
                            path = track.filePath,
                            title = null,
                            artist = foundArtist,
                            album = null,
                            isrc = null,
                        )
                    }
                    host.updateLibrary(host.library().map { t ->
                        if (t.filePath == track.filePath) t.copy(artist = foundArtist) else t
                    })
                    withContext(Dispatchers.IO) {
                        host.repository.saveLibrary(host.library())
                    }
                    artistFilled = true
                }
            }
        }

        val after = host.metadataStore.get(key)
        val left = missingEmptyFields(track.artist, track.title, after)
        return buildString {
            if (artistFilled) append("artist filled")
            if (enriched) {
                if (isNotEmpty()) append(" · ")
                append("enriched")
            }
            if (thaiSkipped) {
                if (isNotEmpty()) append(" · ")
                append(
                    "Thai track — provider search needs a Thai Music Timeline key " +
                        "(or filename “Artist - Title”)",
                )
            }
            if (left.isEmpty()) {
                if (isNotEmpty()) append(" · ")
                append("no empty fields left")
            } else {
                if (isNotEmpty()) append(" · ")
                append("still empty: ").append(formatEmptyFields(left))
            }
        }
    }
}
