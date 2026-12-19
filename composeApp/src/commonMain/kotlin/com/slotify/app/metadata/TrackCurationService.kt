package com.slotify.app.metadata

import com.slotify.app.data.AppRepository
import com.slotify.app.data.FingerprintsStore
import com.slotify.app.data.TrackTags
import com.slotify.app.library.CoverArtReader
import com.slotify.app.library.writeAudioMetadata
import com.slotify.app.match.Matcher
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.net.createHttpClient
import com.slotify.app.state.pathsReferToSameFile
import com.slotify.app.youtube.YoutubeSource
import io.ktor.client.call.body
import io.ktor.client.request.get
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Track metadata curation (T14): enrich, artwork persist, album search,
 * manual field edits, Thai flag. Lives under `metadata/` per package map
 * (art / album / sidecars / TrackMetadataWriter are metadata concerns).
 * Browse-art (artist photo/bio) stays on BrowseArtCoordinator in `state/`.
 */
private const val ALBUM_SEARCH_BUDGET_MS = 90_000L
private const val ART_SEARCH_BUDGET_MS = 30_000L

class TrackCurationService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    private inner class Box<T>(private val get: () -> T, private val set: (T) -> Unit) {
        var value: T
            get() = get()
            set(v) { set(v) }
    }

    private val _library = Box({ host.library() }, { host.updateLibrary(it) })
    private val metadataStore get() = host.metadataStore
    private val emit: (String) -> Unit get() = host.emit
    private val metaWriter get() = host.metaWriter
    private val fingerprintsStore get() = host.fingerprintsStore
    private val _settings = Box({ host.settings() }, { _ -> })
    private val _scanStatus = Box({ host.getScanStatus() }, { host.setScanStatus(it) })
    private fun setTransientScanStatus(msg: String, ttlMs: Long = 5_000L) =
        host.setTransientStatus(msg, ttlMs)


    class Host(
        val musicMeta: MusicMetaService,
        val metadataStore: MetadataStore,
        val repository: AppRepository,
        val getMeta: (ResolvedPlaylistTrack) -> TrackMetadata?,
        val putMeta: (ResolvedPlaylistTrack, TrackMetadata) -> TrackMetadata,
        val storageKey: (ResolvedPlaylistTrack) -> String,
        val supersedeBootstrapKey: (filePath: String?, bootstrapKey: String) -> Unit,
        val effectiveArtistName: (LocalTrack) -> String,
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val writeAudioMetadata: (
            path: String,
            title: String?,
            artist: String?,
            album: String?,
            isrc: String?,
        ) -> Boolean,
        val coverArtReader: () -> CoverArtReader,
        val dropCoverArtCache: (path: String) -> Unit,
        val reloadCoverArt: suspend (path: String?) -> Unit,
        val embedArt: suspend (path: String, bytes: ByteArray, force: Boolean) -> Boolean,
        val storeAlbumArt: (
            artist: String,
            album: String,
            url: String,
            provider: String?,
            bytes: ByteArray?,
            track: LocalTrack,
            onlyIfMissing: Boolean,
        ) -> Unit,
        val albumArtBytesForTrack: suspend (track: LocalTrack) -> ByteArray?,
        val albumArtUrlForTrack: (track: LocalTrack) -> String? = { null },
        val nowPlayingPath: () -> String?,
        val showMessage: (String) -> Unit,
        val emit: (String) -> Unit,
        val youtube: YoutubeSource,
        val isUnderSlotify: (path: String) -> Boolean,
        val refreshCoverArtIfCurrent: (path: String) -> Unit,
        val moveBrowseArtist: (oldName: String, newName: String) -> Unit,
        val getScanStatus: () -> String?,
        val setScanStatus: (String?) -> Unit,
        val setTransientStatus: (message: String, ttlMs: Long) -> Unit,
        val settings: () -> com.slotify.app.data.AppSettings,
        val metaWriter: TrackMetadataWriter,
        val fingerprintsStore: FingerprintsStore,
    )

    private val _albumSearchStatus = MutableStateFlow<String?>(null)
    /** Phase line for “Search album again” (source names while the search runs). */
    val albumSearchStatus: StateFlow<String?> = _albumSearchStatus.asStateFlow()
    private var albumSearchJob: Job? = null
    /** Track key the live [albumSearchJob] is running for (panel ignores other rows’ status). */
    private var albumSearchTrackKey: String? = null
    /**
     * Latest Find-album request waiting for [albumSearchJob] to finish.
     * Single slot, latest wins — a second Find while busy must not silently no-op.
     */
    private var pendingAlbumSearch: ResolvedPlaylistTrack? = null
    private val artHttpClient by lazy { createHttpClient() }
    /** Tracks already auto-checked for missing art this session — avoids re-hitting providers on every open/play. */
    private val attemptedAutoArtKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Fetch metadata for one row and persist it (T22). Files inside the
     * Slotify-managed folder may receive artwork (only-if-empty, T24);
     * everything else is a pre-existing collection — its audio is never
     * written, so metadata + artwork go to a per-directory sidecar instead
     * (T26, non-destructive). Returns stored meta.
     */
    /**
     * Album context for lookups: the matched file's own tags are ground
     * truth — Spotify rows often carry none, and a stored provider guess
     * may itself be a compilation ("Best of …") that must not anchor a
     * re-search. Compilation-looking names from *any* source are skipped
     * here (query only); the raw name is still what we store.
     */
    private fun albumContextFor(row: ResolvedPlaylistTrack): String? =
        row.match?.local?.album?.takeIf { it.isNotBlank() }
            ?: row.remote.albumName?.takeIf { it.isNotBlank() }

    private fun isrcContextFor(row: ResolvedPlaylistTrack): String? =
        row.match?.local?.isrc?.takeIf { it.isNotBlank() }
            ?: row.remote.isrc?.takeIf { it.isNotBlank() }

    /**
     * Artist for provider queries — **same order the info panel displays**:
     * local file’s canonical artist ([effectiveArtistName]: panel/`lib:` JSON,
     * then seed) → durable stored meta → playlist remote → file tags.
     * Reading only the bootstrap remote key here (old path) used a stale/wrong
     * artist when panel JSON under `lib:` already had the right one — so art /
     * album search ran as the *playing* track while the viewer showed another.
     */
    private fun artistContextFor(row: ResolvedPlaylistTrack, meta: TrackMetadata?): String {
        val local = row.match?.local
        if (local != null) {
            host.effectiveArtistName(local).takeIf {
                it.isNotBlank() && !isMissingArtistName(it)
            }?.let { return it }
        }
        return com.slotify.app.metadata.resolveArtistContext(
            storedArtist = meta?.artist,
            remoteArtistNames = row.remote.artistNames,
            fileArtist = local?.artist,
        )
    }

    /**
     * Query album for provider lookups (artwork, alternate art, backfill).
     * A **stored album name** (manual edit or previous fetch) is the query
     * hint — editing album must steer searches immediately. File/Spotify tags
     * only fill a blank store. Rejected → null. Compilation-looking names are
     * skipped only on the tag fallback (the user may deliberately set one).
     * [TrackMetadata.albumLocked] is about *writes*, not this hint.
     */
    private fun queryAlbumContext(row: ResolvedPlaylistTrack, meta: TrackMetadata): String? {
        // Banned names are wrong matches — never use them as the query hint.
        // Still allow tag/remote fallbacks so search can find a *different* name.
        meta.album.trim().takeIf { it.isNotEmpty() && !meta.isAlbumBanned(it) }?.let { return it }
        return listOf(albumContextFor(row), row.remote.albumName)
            .filterNotNull()
            .map { it.trim() }
            .firstOrNull {
                it.isNotEmpty() && !isCompilationAlbumName(it) && !meta.isAlbumBanned(it)
            }
    }

    private fun validStoredAlbum(meta: TrackMetadata?): String? {
        val stored = meta?.album?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (meta.isAlbumBanned(stored)) return null
        if (stored.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)) return null
        return stored
    }

    private fun validTrackAlbum(track: LocalTrack, meta: TrackMetadata?): String? {
        validStoredAlbum(meta)?.let { return it }
        val local = track.album?.trim().orEmpty()
        if (local.isEmpty() || local.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)) {
            return null
        }
        if (meta != null && meta.isAlbumBanned(local)) return null
        return local
    }

    private suspend fun hasLocalArtOnDisk(track: LocalTrack): Boolean {
        val path = runCatching {
            com.slotify.app.data.resolveSymlinkTarget(track.filePath)
        }.getOrDefault(track.filePath).ifBlank { track.filePath }
        return runCatching {
            com.slotify.app.metadata.resolveSongArtwork(path) { p ->
                host.coverArtReader().readArt(p)
            }?.isNotEmpty() == true
        }.getOrDefault(false)
    }

    private suspend fun hasArtOnDiskOrStore(track: LocalTrack): Boolean {
        if (host.albumArtUrlForTrack(track) != null) return true
        if (hasLocalArtOnDisk(track)) return true
        return runCatching { host.albumArtBytesForTrack(track)?.isNotEmpty() == true }.getOrDefault(false)
    }

    private fun hasUsableMetaArt(meta: TrackMetadata?): Boolean =
        meta?.artworkRejected == true || !meta?.artworkUrl.isNullOrBlank()

    /**
     * Seed a local-only [TrackMetadata] row from file tags (zero network) when a
     * track already carries a valid album and art so [TrackInfoPanel] can render
     * immediately without triggering an automatic provider lookup.
     */
    private fun seedLocalMetaFromTags(
        row: ResolvedPlaylistTrack,
        album: String,
        existing: TrackMetadata?,
    ): TrackMetadata? {
        if (existing != null) return existing
        val local = row.match?.local ?: return null
        val artist = host.effectiveArtistName(local).trim()
            .takeIf { it.isNotEmpty() && !isMissingArtistName(it) }
            ?: local.displayArtist.takeIf { it.isNotBlank() && !it.equals(com.slotify.app.library.UNKNOWN_ARTIST, ignoreCase = true) }
            ?: ""
        val title = stripOfficialNoise(local.displayTitle).ifBlank { row.remote.name }
        val localMeta = TrackMetadata(
            trackKey = host.storageKey(row),
            title = title,
            artist = artist,
            album = album,
            isrc = local.isrc ?: "",
        )
        return host.putMeta(row, localMeta)
    }

    suspend fun enrichRow(row: ResolvedPlaylistTrack, automatic: Boolean = false): TrackMetadata? {
        val storageKey = host.storageKey(row)
        val stored = metadataStore.get(storageKey)
        val local = row.match?.local
        if (automatic && local != null) {
            val existingAlbum = validTrackAlbum(local, stored)
            val hasArt = hasUsableMetaArt(stored) || hasArtOnDiskOrStore(local)
            if (existingAlbum != null && hasArt) {
                return if (stored == null) {
                    seedLocalMetaFromTags(row, existingAlbum, null)
                } else {
                    stored
                }
            }
        }
        // Stored name (manual edit / fetch) is the preferred album for the
        // search — not file tags — so Edit album immediately changes queries.
        // Banned names are skipped; lock only stops later automated *writes*.
        val preferredAlbum = stored?.album?.trim()?.takeIf {
            it.isNotEmpty() && !stored.isAlbumBanned(it)
        } ?: albumContextFor(row)?.takeIf { stored == null || !stored.isAlbumBanned(it) }
        val rawTitle = row.remote.name
        val meta = host.musicMeta.enrichTrack(
            trackKey = storageKey,
            title = rawTitle,
            artist = artistContextFor(row, stored),
            album = preferredAlbum,
            isrc = isrcContextFor(row) ?: "",
            onSource = { name -> _albumSearchStatus.value = "Fetching: $name…" },
        ) ?: run {
            _albumSearchStatus.value = null
            return null
        }
        _albumSearchStatus.value = null
        // SQL + sidecar write for the fetch result (canonical key).
        host.putMeta(row, meta)
        // Fold any leftover bootstrap remote row into the path key.
        row.match?.local?.filePath?.let { path ->
            host.supersedeBootstrapKey(path, Matcher.trackKey(row.remote))
        }
        // After a successful search, rewrite the local row title if it still
        // carries (Audio)/(Official)/(Official Audio).
        rewriteLocalTitleIfNeeded(row)
        persistArtworkForRow(row, meta, automatic = automatic)
        return host.getMeta(row) ?: meta
    }

    /**
     * Drop official/audio noise from the library row’s title tag and index
     * (playlist rows / file tags). No-op when the title is already clean.
     */
    private fun rewriteLocalTitleIfNeeded(row: ResolvedPlaylistTrack) {
        val local = row.match?.local ?: return
        val current = local.title ?: return
        val cleaned = stripOfficialNoise(current)
        if (cleaned == current || cleaned.isBlank()) return
        if (local.filePath.startsWith("content://")) return
        scope.launch {
            withContext(Dispatchers.IO) {
                host.writeAudioMetadata(local.filePath, cleaned, null, null, null)
            }
            _library.value = _library.value.map { t ->
                if (t.filePath == local.filePath) t.copy(title = cleaned) else t
            }
            withContext(Dispatchers.IO) { host.repository.saveLibrary(_library.value) }
        }
    }

    /**
     * Metadata already in the store (panel opened on a track with a row):
     * - Never searches for album or art when the track already has it.
     * - Targets album only when missing (unlocked, blank, no local tag);
     *   targets art only when missing (not rejected, no meta URL, no local
     *   or album art on disk/store) and never retried endlessly in-session.
     * - Persists artwork automatically ONLY when missing — never triggers an
     *   overwrite prompt or overwrites existing album art.
     */
    suspend fun ensureArtworkForRow(row: ResolvedPlaylistTrack) {
        withContext(Dispatchers.IO) {
            ensureArtworkForRowIo(row)
        }
    }

    private suspend fun ensureArtworkForRowIo(row: ResolvedPlaylistTrack) {
        val key = host.storageKey(row)
        var meta = host.getMeta(row) ?: return
        val track = row.match?.local

        val albumMissing = meta.album.isBlank() ||
            meta.album.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)
        if (!meta.albumLocked && (albumMissing || meta.isAlbumBanned(meta.album))) {
            val localAlbum = albumContextFor(row)
            if (albumMissing && localAlbum != null) {
                host.putMeta(row, meta.copy(album = localAlbum))
                meta = host.getMeta(row) ?: meta
            } else if (albumMissing) {
                val albumHit = host.musicMeta.backfillAlbum(
                    trackKey = key,
                    title = meta.title.ifBlank { row.remote.name },
                    artist = artistContextFor(row, meta),
                    isrc = isrcContextFor(row) ?: "",
                )
                meta = host.getMeta(row) ?: meta
                // Mirror album to panel/lib/sidecar — Artist grouping reads those;
                // a remote-only put left the track under Unknown album.
                if (albumHit != null && meta.album.isNotBlank()) {
                    host.putMeta(row, meta)
                    meta = host.getMeta(row) ?: meta
                }
                // Album found → search art ONLY if art is genuinely missing.
                val lacksArt = !meta.artworkRejected && meta.artworkUrl.isNullOrBlank() &&
                    (track == null || !hasArtOnDiskOrStore(track))
                if (albumHit != null && lacksArt) {
                    attemptedAutoArtKeys.add(key)
                    val art = host.musicMeta.searchArtworkAnywhere(
                        title = meta.title.ifBlank { row.remote.name },
                        artist = albumHit.artist,
                        album = albumHit.album,
                        isrc = isrcContextFor(row) ?: meta.isrc,
                    )
                    if (art != null) {
                        val beforeArt = host.getMeta(row) ?: meta
                        val updated = beforeArt.copy(
                            artworkUrl = art.artworkUrl,
                            artworkProvider = art.provider,
                        )
                        host.putMeta(row, updated)
                        persistArtworkForRow(row, updated, automatic = true)
                        meta = updated
                    }
                }
            }
        }

        // Album already known, art missing: target art once when neither
        // metadata nor disk/store carries art.
        val hasKnownAlbum = validStoredAlbum(meta) != null
        if (hasKnownAlbum && !meta.artworkRejected && meta.artworkUrl.isNullOrBlank() &&
            key !in attemptedAutoArtKeys &&
            track != null && !hasArtOnDiskOrStore(track)
        ) {
            attemptedAutoArtKeys.add(key)
            val art = host.musicMeta.searchArtworkAnywhere(
                title = meta.title.ifBlank { row.remote.name },
                artist = artistContextFor(row, meta),
                album = meta.album,
                isrc = isrcContextFor(row) ?: meta.isrc,
            )
            if (art != null) {
                val fresh = host.getMeta(row) ?: meta
                if (!fresh.artworkRejected && fresh.artworkUrl.isNullOrBlank()) {
                    val updated = fresh.copy(
                        artworkUrl = art.artworkUrl,
                        artworkProvider = art.provider,
                        fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
                    )
                    host.putMeta(row, updated)
                    meta = updated
                }
            }
        }

        if (!meta.artworkRejected && !meta.artworkUrl.isNullOrBlank()) {
            persistArtworkForRow(row, meta, automatic = true)
        }
    }

    /**
     * forceRefresh across every art provider (Cover Art Archive, iTunes,
     * Deezer). When no artwork URL yet — or the album is locked (so the
     * user can re-pull art against the pinned name after a wrong guess).
     * [album] is always [queryAlbumContext]: locked album wins.
     */
    fun searchArtworkAnywhere(row: ResolvedPlaylistTrack) {
        scope.launch {
            // Durable row read (getMetaForRow) — not the bootstrap remote key only.
            val meta = host.getMeta(row) ?: return@launch
            if (meta.artworkRejected) return@launch
            // Unlocked + already has art → only Reject then Other art source.
            // Locked → always re-search so the pinned album name drives the query.
            if (meta.artworkUrl != null && !meta.albumLocked) return@launch
            val titleHint = meta.title.ifBlank { row.remote.name }
            val albumHint = queryAlbumContext(row, meta)
            val artistHint = artistContextFor(row, meta)
            _albumSearchStatus.value = buildString {
                append("Art search: ")
                if (albumHint != null) append("“$albumHint”")
                if (albumHint != null && artistHint.isNotBlank()) append(" · ")
                if (artistHint.isNotBlank()) append(artistHint)
                if (albumHint == null && artistHint.isBlank()) append("title…")
                append("…")
            }
            val result = host.musicMeta.searchArtworkAnywhere(
                title = titleHint,
                artist = artistHint,
                album = albumHint,
                isrc = isrcContextFor(row) ?: meta.isrc,
                onSource = { name -> _albumSearchStatus.value = "Art search: $name…" },
            ) ?: run {
                _albumSearchStatus.value = null
                emit("No artwork found on any source")
                return@launch
            }
            // Re-read: an Edit album during the art fetch must win over this snapshot.
            val fresh = host.getMeta(row) ?: meta
            val updated = fresh.copy(
                artworkUrl = result.artworkUrl,
                artworkProvider = result.provider,
                // Locked / stored (manual or prior) album is never rewritten by an art pass.
                album = when {
                    fresh.albumLocked -> fresh.album
                    fresh.isAlbumBanned(fresh.album) -> ""
                    fresh.album.isNotBlank() -> fresh.album
                    else -> albumContextFor(row)
                        ?.takeIf { !isCompilationAlbumName(it) && !fresh.isAlbumBanned(it) }
                        ?: result.albumTitle?.takeIf {
                            it.isNotBlank() &&
                                !isCompilationAlbumName(it) &&
                                !fresh.isAlbumBanned(it)
                        }
                        ?: fresh.album
                },
            )
            host.putMeta(row, updated)
            persistArtworkForRow(row, updated, automatic = false)
            _albumSearchStatus.value = if (updated.albumLocked) {
                "Art from ${result.provider} · album “${updated.album}”"
            } else {
                null
            }
            emit("Artwork from ${result.provider}")
        }
    }

    /**
     * After a rejection: fetch artwork from the provider that did NOT supply
     * the rejected image (T29 follow-up). Keeps the new art only when the
     * URL actually differs; album backfills when the alternate pass finds it.
     */
    fun refetchArtworkFromOtherSource(row: ResolvedPlaylistTrack) {
        scope.launch {
            val meta = host.getMeta(row) ?: return@launch
            val tried = meta.artworkProvider
                ?: com.slotify.app.metadata.artworkProviderOf(meta.artworkUrl)
                ?: "coverartarchive"
            val result = host.musicMeta.refetchArtworkDifferentSource(
                title = meta.title.ifBlank { row.remote.name },
                artist = artistContextFor(row, meta),
                album = queryAlbumContext(row, meta),
                isrc = isrcContextFor(row) ?: meta.isrc,
                triedProvider = tried,
            )
            if (result == null) {
                emit("Alternate artwork source had nothing")
                return@launch
            }
            if (result.artworkUrl == meta.artworkUrl) {
                emit("Alternate source returned the same image")
                return@launch
            }
            // Re-read so a concurrent Edit album is not clobbered by this snapshot.
            val fresh = host.getMeta(row) ?: meta
            val updated = fresh.copy(
                artworkUrl = result.artworkUrl,
                artworkProvider = result.provider,
                artworkRejected = false,
                album = when {
                    fresh.albumLocked -> fresh.album
                    fresh.isAlbumBanned(fresh.album) -> ""
                    fresh.album.isNotBlank() -> fresh.album
                    else -> albumContextFor(row)
                        ?.takeIf { !isCompilationAlbumName(it) && !fresh.isAlbumBanned(it) }
                        ?: result.albumTitle?.takeIf {
                            it.isNotBlank() &&
                                !isCompilationAlbumName(it) &&
                                !fresh.isAlbumBanned(it)
                        }
                        ?: fresh.album
                },
            )
            host.putMeta(row, updated)
            persistArtworkForRow(row, updated, automatic = false)
            emit("Artwork from ${result.provider}")
        }
    }

    /**
     * Reject the fetched artwork for a track (T29): flag no-fetch, erase the
     * URL, delete the cached image file, refresh backdrop.
     * Appends the URL to [TrackMetadata.artworkRejectedUrls] (multiple FPs).
     * Sidecar is not read/written here (recovery only).
     */
    fun rejectArtwork(row: ResolvedPlaylistTrack) {
        scope.launch(Dispatchers.IO) {
            val meta = host.getMeta(row) ?: return@launch
            val path = row.match?.local?.filePath
            val rejectedUrl = meta.artworkUrl?.trim()?.takeIf { it.isNotEmpty() }
            val urls = when {
                rejectedUrl == null -> meta.artworkRejectedUrls
                else -> (meta.artworkRejectedUrls + rejectedUrl).distinct()
            }
            host.putMeta(
                row,
                meta.copy(
                    artworkUrl = null,
                    artworkRejected = urls.isNotEmpty(),
                    artworkRejectedUrls = urls,
                    fetchedAtEpochMs = meta.fetchedAtEpochMs,
                ),
            )
            if (path == null) return@launch
            val resolved = com.slotify.app.data.resolveSymlinkTarget(path)
            runCatching { com.slotify.app.metadata.artworkCacheFileFor(resolved).delete() }
            host.dropCoverArtCache(resolved)
            refreshCoverArtIfCurrent(resolved)
        }
    }

    /**
     * Apply the current metadata image to this song: embed into the file when
     * under Slotify, otherwise write **`.cover.jpg` only** (audio never written;
     * sidecar not used for art — recovery only).
     */
    fun forceEmbedArtwork(row: ResolvedPlaylistTrack) {
        scope.launch {
            val track = row.match?.local
            val path = track?.filePath ?: return@launch
            val meta = host.getMeta(row) ?: return@launch
            val resolved = com.slotify.app.data.resolveSymlinkTarget(path)
            val bytes = meta.artworkUrl?.let { url ->
                runCatching { artHttpClient.get(url).body<ByteArray>() }.getOrNull()
            } ?: host.albumArtBytesForTrack(track)
                ?: runCatching { com.slotify.app.metadata.readArtworkCache(resolved) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                emit("No artwork available to write for this song")
                return@launch
            }

            if (!host.isUnderSlotify(path)) {
                // External collection: `.cover.jpg` beside the song only.
                runCatching { writeArtworkCache(resolved, bytes, overwrite = true) }
                host.dropCoverArtCache(resolved)
                refreshCoverArtIfCurrent(resolved)
                emit("Artwork saved for this song (.cover.jpg — file untouched)")
                return@launch
            }

            val before = runCatching { host.coverArtReader().readArt(resolved) }.getOrNull()
            val ok = runCatching { host.embedArt(path, bytes, true) }.getOrDefault(false)
            val after = runCatching { host.coverArtReader().readArt(resolved) }.getOrNull()
            // Success only if the container now carries art (and, when there
            // was art before, it is no longer the old bytes).
            val changed = ok && after != null &&
                (before == null || !after.contentEquals(before))
            if (changed) {
                host.dropCoverArtCache(resolved)
                refreshCoverArtIfCurrent(resolved)
                emit("Album art written into the file")
            } else if (ok) {
                emit("Write reported OK but embedded art did not change")
            } else {
                emit("Couldn't write art into this file")
            }
        }
    }

    /**
     * Store [meta]'s artwork ONCE on the track's album (single canonical album
     * cover in BrowseArtStore — no per-track `.cover.jpg` duplicates and no
     * automatic audio-file rewrite).
     *
     * When [automatic] is true (background enrichment, panel open, playback):
     * skips if the album already has stored or local art and uses
     * `onlyIfMissing = true` so automatic work NEVER triggers an overwrite
     * prompt. Manual user art searches pass `automatic = false` so they still
     * confirm before replacing existing album art.
     */
    private suspend fun persistArtworkForRow(
        row: ResolvedPlaylistTrack,
        meta: TrackMetadata,
        automatic: Boolean = false,
    ) {
        if (meta.artworkRejected) return
        val track = row.match?.local ?: return
        withContext(Dispatchers.IO) {
            persistArtworkForRowIo(track, meta, automatic = automatic)
        }
    }

    private suspend fun persistArtworkForRowIo(
        track: LocalTrack,
        meta: TrackMetadata,
        automatic: Boolean = false,
    ) {
        val resolved = com.slotify.app.data.resolveSymlinkTarget(track.filePath)
            .ifBlank { track.filePath }
        val artist = host.effectiveArtistName(track).trim()
        val album = meta.album.ifBlank { track.album.orEmpty() }.trim()
        val artUrl = meta.artworkUrl?.takeIf { it.isNotBlank() }
        if (artUrl != null &&
            artist.isNotEmpty() && !artist.equals(com.slotify.app.library.UNKNOWN_ARTIST, ignoreCase = true) &&
            album.isNotEmpty() && !album.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)
        ) {
            if (automatic) {
                if (host.albumArtUrlForTrack(track) != null) return
                if (host.albumArtBytesForTrack(track)?.isNotEmpty() == true) return
            }
            val artBytes = runCatching { artHttpClient.get(artUrl).body<ByteArray>() }.getOrNull()
            host.storeAlbumArt(
                artist,
                album,
                artUrl,
                meta.artworkProvider,
                artBytes,
                track,
                automatic,
            )
        }
        host.dropCoverArtCache(resolved)
        host.refreshCoverArtIfCurrent(resolved)
    }

    /** True when this track was already automatically checked for missing art this session. */
    fun autoArtAlreadyAttempted(filePath: String): Boolean =
        canonicalTrackKey(filePath) in attemptedAutoArtKeys

    /** Record that an automatic missing-art lookup already ran for [filePath]. */
    fun markAutoArtAttempted(filePath: String) {
        attemptedAutoArtKeys.add(canonicalTrackKey(filePath))
    }

    /**
     * True when a track already carries a valid album AND art (SQL, BrowseArtStore,
     * or local `.cover.jpg`/embedded art) — automatic background scans skip it.
     */
    suspend fun hasAlbumAndArt(track: LocalTrack, meta: TrackMetadata?): Boolean =
        withContext(Dispatchers.IO) {
            val hasAlbum = validTrackAlbum(track, meta) != null
            val hasArt = hasUsableMetaArt(meta) || hasArtOnDiskOrStore(track)
            hasAlbum && hasArt
        }

    /**
     * Search providers for an album name with **no album hint** (a rejected
     * name must not re-anchor). Runs after Reject, or whenever album is still
     * blank. Clears reject only when a name sticks. Progress phases land on
     * [albumSearchStatus] so the panel can show which sources are running.
     *
     * One search at a time: a second Find while busy is **queued** (latest
     * wins) with a visible acknowledgement — never a silent no-op. Art search
     * after a hit still holds the job, which used to swallow Find on the next track.
     */
    fun refreshAlbumName(row: ResolvedPlaylistTrack) {
        if (albumSearchJob?.isActive == true) {
            pendingAlbumSearch = row
            val cur = _albumSearchStatus.value
            val live = cur != null && (
                cur.startsWith("Album search") ||
                    cur.startsWith("Art search") ||
                    cur.startsWith("Fetching")
                )
            if (!live) {
                _albumSearchStatus.value = "Album search: busy — queued…"
            }
            emit("Metadata search busy — Find album queued")
            return
        }
        startAlbumSearch(row)
    }

    /** Drop a stale idle status line when the info panel opens another track. */
    fun setAlbumSearchStatus(line: String?) { _albumSearchStatus.value = line }

    fun cancelAlbumSearch() {
        albumSearchJob?.cancel()
        albumSearchJob = null
        pendingAlbumSearch = null
        albumSearchTrackKey = null
    }

    fun albumSearchActive(): Boolean = albumSearchJob?.let { !it.isCompleted } == true

    fun clearIdleAlbumSearchStatus() {
        if (albumSearchJob?.isActive != true) {
            _albumSearchStatus.value = null
            albumSearchTrackKey = null
        }
    }

    private fun startAlbumSearch(row: ResolvedPlaylistTrack) {
        albumSearchJob = scope.launch {
            var next: ResolvedPlaylistTrack? = row
            while (next != null) {
                val current = next
                try {
                    runAlbumSearchOnce(current)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    pendingAlbumSearch = null
                    albumSearchTrackKey = null
                    throw e
                }
                next = pendingAlbumSearch
                pendingAlbumSearch = null
                if (next != null) {
                    _albumSearchStatus.value = "Album search: starting next…"
                }
            }
            albumSearchTrackKey = null
        }
    }

    private suspend fun runAlbumSearchOnce(row: ResolvedPlaylistTrack) {
        val trackKey = host.storageKey(row)
        albumSearchTrackKey = Matcher.trackKey(row.remote)
        val meta = host.getMeta(row)
        if (meta == null) {
            _albumSearchStatus.value = null
            emit("No metadata for Find album")
            return
        }
        if (meta.albumLocked) {
            _albumSearchStatus.value = null
            emit("Album locked — “${meta.album}”")
            return
        }
        // Need a search when there is no *acceptable* display name yet
        // (blank, or the current text is on the reject ban list).
        val current = meta.album.trim()
        if (current.isNotEmpty() && !meta.isAlbumBanned(current)) {
            _albumSearchStatus.value = null
            emit("Album already set: ${meta.album}")
            return
        }
        val title = meta.title.ifBlank { row.remote.name }
        val artist = artistContextFor(row, meta)
        val isThai = meta.isThai || looksThai(title = title, artist = artist, album = meta.album)
        _albumSearchStatus.value = if (isThai) {
            "Album search: Thai Music Timeline…"
        } else {
            "Album search: starting…"
        }
        // Overall budget: providers have 5s socket timeouts, but credits × demote
        // passes × every source can run for minutes and looked like a hung search.
        var albumSearchFinished = false
        val found = withTimeoutOrNull(ALBUM_SEARCH_BUDGET_MS) {
            val hit = runCatching {
                host.musicMeta.backfillAlbum(
                    trackKey = trackKey,
                    title = title,
                    artist = artist,
                    isrc = isrcContextFor(row) ?: meta.isrc,
                    onProgress = { _albumSearchStatus.value = it },
                )
            }.getOrNull()
            albumSearchFinished = true
            hit
        }
        if (!albumSearchFinished) {
            _albumSearchStatus.value = null
            emit("Album search timed out — try Edit album")
            return
        }
        if (found != null) {
            // Re-read: Edit album during the search wins over this snapshot.
            val fresh = host.getMeta(row) ?: meta
            // found already excluded albumRejectedName / compilation titles.
            val acceptsFound = found.album.isNotBlank() &&
                !fresh.isAlbumBanned(found.album) &&
                !isCompilationAlbumName(found.album)
            val next = when {
                fresh.albumLocked -> fresh
                // Non-banned stored name wins (manual edit / prior fetch).
                fresh.album.isNotBlank() && !fresh.isAlbumBanned(fresh.album) -> fresh
                // Blank or banned: take a *different* acceptable hit.
                // Reject **names** stay in albumRejectedNames — only the
                // display flag clears so search is not treated as “give up”.
                acceptsFound -> fresh.copy(
                    album = found.album,
                    albumRejected = false,
                    fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
                )
                else -> fresh
            }
            // Mirror onto the durable key + sidecar so panel + playlist agree.
            host.putMeta(row, next)
            val bannedLeft = next.isAlbumBanned(next.album)
            _albumSearchStatus.value = when {
                next.albumLocked -> "Album: ${next.album}"
                next.album.isNotBlank() && !bannedLeft -> "Album: ${next.album}"
                acceptsFound && next.album.isNotBlank() -> "Album: ${next.album}"
                else -> "No acceptable album yet — try Search again"
            }
            if (next.album.isNotBlank() && !bannedLeft) {
                emit("Album: ${next.album}")
            } else if (!acceptsFound) {
                emit("No non-banned album found — try Search again")
            }
            // Art search with the artist credit that produced the album hit.
            if (next.artworkUrl.isNullOrBlank() && !next.artworkRejected) {
                var artSearchFinished = false
                val art = withTimeoutOrNull(ART_SEARCH_BUDGET_MS) {
                    val ref = runCatching {
                        host.musicMeta.searchArtworkAnywhere(
                            title = title,
                            artist = found.artist,
                            album = found.album,
                            isrc = isrcContextFor(row) ?: next.isrc,
                            onSource = { name -> _albumSearchStatus.value = "Art search: $name…" },
                        )
                    }.getOrNull()
                    artSearchFinished = true
                    ref
                }
                if (art != null) {
                    val afterArt = host.getMeta(row) ?: next
                    val updated = afterArt.copy(
                        artworkUrl = art.artworkUrl,
                        artworkProvider = art.provider,
                    )
                    host.putMeta(row, updated)
                    persistArtworkForRow(row, updated)
                    _albumSearchStatus.value = "Album: ${updated.album} · art from ${art.provider}"
                    emit("Album: ${updated.album} · art from ${art.provider}")
                } else if (!artSearchFinished) {
                    _albumSearchStatus.value = "Album: ${next.album.ifBlank { found.album }} · art timed out"
                    emit("Album found — art search timed out")
                }
            }
        } else {
            _albumSearchStatus.value = null
            emit(
                when {
                    isThai && _settings.value.thaimusApiKey.isBlank() ->
                        "Thai track — set a Thai Music Timeline API key in Settings to find the album"
                    isThai ->
                        "No album from Thai Music Timeline — try Edit album"
                    meta.allAlbumBans().isNotEmpty() ->
                        "No usable album from Last.fm · Deezer · MusicBrainz · LRCLIB — rejected names skipped"
                    else ->
                        "No album from Last.fm · Deezer · MusicBrainz · LRCLIB — try Edit album"
                },
            )
        }
    }

    /** Save an edited title — future metadata searches use it. */
    fun setMetadataTitle(row: ResolvedPlaylistTrack, title: String) {
        val cleaned = title.trim()
        if (cleaned.isEmpty()) return
        // Read + sidecar write off Main (Android ANR).
        scope.launch(Dispatchers.IO) {
            val meta = host.getMeta(row) ?: TrackMetadata(trackKey = host.storageKey(row))
            if (cleaned == meta.title) return@launch
            val next = meta.copy(
                title = cleaned,
                fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
            )
            host.putMeta(row, next)
        }
    }

    /**
     * Manual artist override — stored artist wins over Spotify/import and
     * file tags for every later metadata/art query ([artistContextFor]).
     * Also groups Library Artists via [effectiveArtistName].
     *
     * Writes JSON (canonical + sidecar) **and** the file’s ARTIST tag so a
     * later scan/seed cannot resurrect a stale tag name (rule 26: tags only
     * ever fill empty JSON — they never overwrite this).
     */
    fun setMetadataArtist(row: ResolvedPlaylistTrack, artist: String) {
        val cleaned = artist.trim()
        if (cleaned.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val meta = host.getMeta(row) ?: TrackMetadata(trackKey = host.storageKey(row))
            if (cleaned == meta.artist) return@launch
            val next = meta.withArtistField(cleaned)
                .copy(fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs())
            host.putMeta(row, next)
            // Keep file tags in step with the curated name (desktop + Android).
            val path = row.match?.local?.filePath
            if (path != null && !path.startsWith("content://")) {
                runCatching {
                    host.writeAudioMetadata(path, null, cleaned, null, null)
                }
                // Refresh the in-memory library row so grouping/seed see the new tag.
                _library.value = _library.value.map { t ->
                    if (t.filePath == path) t.copy(artist = cleaned) else t
                }
                runCatching { host.repository.saveLibrary(_library.value) }
            }
        }
    }

    /**
     * Manual album override — immediately used as the query hint for art /
     * enrich (no lock required) and wins over provider guesses. Clears
     * reject so the name shows again. [toggleAlbumLock] is only needed to
     * stop a *later* fetch from replacing this name.
     */
    fun setMetadataAlbum(row: ResolvedPlaylistTrack, album: String) {
        val cleaned = album.trim()
        if (cleaned.isEmpty()) return
        // A running Find/Search album would put a stale snapshot after this save.
        albumSearchJob?.cancel()
        albumSearchJob = null
        pendingAlbumSearch = null
        albumSearchTrackKey = null
        scope.launch(Dispatchers.IO) {
            val meta = host.getMeta(row) ?: TrackMetadata(trackKey = host.storageKey(row))
            // Manual edit keeps an existing lock; a new name starts unlocked
            // until the user presses Lock album. Reject stays a ban list —
            // only unban the name being set; other rejected names remain.
            val remainingNames = meta.albumRejectedNames.filterNot {
                it.equals(cleaned, ignoreCase = true)
            }
            val remainingSingle = if (meta.albumRejectedName.equals(cleaned, ignoreCase = true)) {
                null
            } else {
                meta.albumRejectedName
            }
            val next = meta.copy(
                album = cleaned,
                albumRejectedName = remainingSingle,
                albumRejectedNames = remainingNames,
                // Derived sidecar flag only — never a search stop signal.
                albumRejected = (remainingNames + listOfNotNull(remainingSingle)).isNotEmpty(),
                fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
            )
            host.putMeta(row, next)
            _albumSearchStatus.value = null
        }
    }

    /**
     * Rename the artist **category** shown in Artists view (the effective
     * name from JSON/tags, including one credit of a multi-artist row).
     * Rewrites file tags + canonical JSON for every matching library file and
     * moves browse photo/bio. Async — status on [scanStatus].
     * Returns false when nothing matched (nothing started).
     */
    fun renameArtist(oldName: String, newName: String): Boolean {
        val old = oldName.trim()
        val cleaned = newName.trim()
        if (old.isEmpty() || cleaned.isEmpty() || cleaned == old) return false

        fun creditsOf(raw: String): List<String> =
            artistListOf(null, raw).filter {
                it.isNotBlank() && !it.equals("Unknown artist", ignoreCase = true)
            }

        fun isOldCredit(name: String): Boolean =
            name.equals(old, ignoreCase = true)

        /** True when this library row belongs under the artist category [old]. */
        fun matchesCategory(t: LocalTrack): Boolean {
            if (isOldCredit(t.displayArtist)) return true
            if (creditsOf(t.displayArtist).any(::isOldCredit)) return true
            val eff = host.effectiveArtistName(t)
            if (isOldCredit(eff)) return true
            return creditsOf(eff).any(::isOldCredit)
        }

        /** Replace the old credit inside a multi-artist string, or set whole name. */
        fun rewriteArtistString(current: String): String {
            if (current.isBlank()) return cleaned
            if (isOldCredit(current.trim())) return cleaned
            val parts = creditsOf(current)
            if (parts.isEmpty()) return cleaned
            if (parts.any(::isOldCredit)) {
                return parts
                    .map { if (isOldCredit(it)) cleaned else it }
                    .joinToString("; ")
            }
            return cleaned
        }

        val targets = _library.value.filter(::matchesCategory)
        if (targets.isEmpty()) {
            host.showMessage("No tracks for “$old”")
            return false
        }
        val newArtistByPath = targets.associate { t ->
            t.filePath to rewriteArtistString(
                host.effectiveArtistName(t).ifBlank { t.displayArtist },
            )
        }
        scope.launch {
            _scanStatus.value = "Renaming artist (${targets.size} file(s))…"
            var ok = 0
            withContext(Dispatchers.IO) {
                for (t in targets) {
                    if (t.filePath.startsWith("content://")) continue
                    val artistTag = newArtistByPath[t.filePath] ?: cleaned
                    val wrote = host.writeAudioMetadata(t.filePath, null, artistTag, null, null)
                    if (wrote) ok++
                }
                runCatching { host.moveBrowseArtist(old, cleaned) }
            }
            _library.value = _library.value.map { t ->
                val next = newArtistByPath[t.filePath] ?: return@map t
                if (targets.any { it.filePath == t.filePath }) t.copy(artist = next) else t
            }
            // Always rewrite canonical JSON for these files so grouping
            // (effectiveArtistName) cannot keep the old category name.
            for (t in targets) {
                val key = canonicalTrackKey(t.filePath)
                val meta = metadataStore.get(key) ?: TrackMetadata(trackKey = key)
                val nextArtist = newArtistByPath[t.filePath] ?: cleaned
                metaWriter.writeDurable(
                    audioPath = t.filePath,
                    storageKey = key,
                    meta = meta.withArtistField(nextArtist),
                )
            }
            withContext(Dispatchers.IO) {
                host.repository.saveLibrary(_library.value)
                for (t in targets) {
                    val fresh = _library.value.find { it.filePath == t.filePath } ?: t
                    val tags = TrackTags.from(fresh)
                    val existing = fingerprintsStore.entry(fresh.filePath)
                    if (existing != null) {
                        fingerprintsStore.put(fresh.filePath, existing.fingerprint, tags)
                    } else {
                        fingerprintsStore.ensure(fresh.filePath, tags)
                    }
                }
            }
            setTransientScanStatus(
                "Renamed “$old” → “$cleaned” (${ok}/${targets.size} tag write(s))",
            )
            host.showMessage("Artist renamed")
        }
        return true
    }

    /**
     * Manual Thai mark on a track’s metadata (info panel). Clears/sets
     * [TrackMetadata.isThai]; next enrich will prefer Thai Music Timeline
     * when a key is configured.
     */
    fun setTrackIsThai(row: ResolvedPlaylistTrack, thai: Boolean) {
        scope.launch(Dispatchers.IO) {
            val existing = host.getMeta(row) ?: TrackMetadata(trackKey = host.storageKey(row))
            if (existing.isThai == thai) return@launch
            host.putMeta(row, existing.copy(isThai = thai))
            host.showMessage(if (thai) "Marked as Thai" else "Thai mark cleared")
        }
    }

    /** Re-read cover art for [path] when it is the current track (post-fetch). */
    private fun refreshCoverArtIfCurrent(path: String) {
        host.refreshCoverArtIfCurrent(path)
    }

}
