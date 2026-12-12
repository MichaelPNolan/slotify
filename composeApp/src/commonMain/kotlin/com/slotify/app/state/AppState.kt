package com.slotify.app.state

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import com.slotify.app.data.Metaplaylist
import com.slotify.app.data.MetaplayMember
import com.slotify.app.data.MetaplayMemberKind
import com.slotify.app.data.MetaplayMode
import com.slotify.app.data.PlaylistBackup
import com.slotify.app.data.PlaylistTrackExtra
import com.slotify.app.data.TrackTags
import com.slotify.app.data.applyPlaylistTrackExtraArtwork
import com.slotify.app.data.applyPlaylistTrackExtraIdentity
import com.slotify.app.data.extractBackupFiles
import com.slotify.app.data.openExternalInputStream
import com.slotify.app.data.readPlaylistBackup
import com.slotify.app.data.sanitizeBackupName
import com.slotify.app.data.writePlaylistBackupZip
import com.slotify.app.data.appFingerprintsStore
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.metadata.putDirectorySidecarSong
import com.slotify.app.metadata.writeDirectorySidecar
import com.slotify.app.metadata.trackMetadataToSidecarSong
import com.slotify.app.metadata.sidecarSongToTrackMetadata
import com.slotify.app.metadata.DIRECTORY_SIDECAR_FILE
import com.slotify.app.metadata.readArtworkCache
import com.slotify.app.metadata.writeArtworkCache
import com.slotify.app.metadata.resolveSongArtwork
import com.slotify.app.metadata.appBrowseArtStore
import com.slotify.app.metadata.BrowseArtEntry
import com.slotify.app.metadata.isUsableArtistPhotoUrl
import com.slotify.app.metadata.isUsableAlbumArtUrl
import com.slotify.app.metadata.formatEmptyFields
import com.slotify.app.metadata.isMissingArtistName
import com.slotify.app.metadata.missingEmptyFields
import com.slotify.app.metadata.MusicMetaService
import com.slotify.app.metadata.artworkProviderOf
import com.slotify.app.metadata.isCompilationAlbumName
import com.slotify.app.metadata.looksThai
import com.slotify.app.metadata.shouldSkipThaiEnrichmentWithoutKey
import com.slotify.app.metadata.stripOfficialNoise
import com.slotify.app.net.createHttpClient
import com.slotify.app.ui.importLocalBrowseArt
import io.ktor.client.call.body
import io.ktor.client.request.get
import com.slotify.app.data.AppRepository
import com.slotify.app.data.AppSettings
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.PlaybackStore
import com.slotify.app.data.PlaylistProgress
import com.slotify.app.data.Quarantine
import com.slotify.app.library.AUDIO_EXTENSIONS
import com.slotify.app.library.CoverArtCache
import com.slotify.app.library.CoverArtReader
import com.slotify.app.library.createCoverArtReader
import com.slotify.app.library.fileIdentity
import com.slotify.app.library.isSongFileNameMisnamed
import com.slotify.app.library.proposeSongFileName
import com.slotify.app.library.LibraryScanner
import com.slotify.app.library.createLibraryScanner
import com.slotify.app.library.parseFilename
import com.slotify.app.library.writeAudioMetadata
import com.slotify.app.loudness.CorrectionMode
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.loudness.analyseFileLoudness
import com.slotify.app.loudness.appLoudnessStore
import com.slotify.app.loudness.loudnessKey
import com.slotify.app.loudness.recommendedBoostDb
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.waveform.analyseFileWaveform
import com.slotify.app.waveform.appWaveformStore
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.PlaylistSource
import com.slotify.app.model.RemoteArtist
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.RowMark
import com.slotify.app.model.TrackMatch
import com.slotify.app.model.cycleMark
import com.slotify.app.platform.localDayKey
import com.slotify.app.platform.nowEpochMs
import com.slotify.app.platform.pickAudioFile
import com.slotify.app.platform.pickDirectory
import com.slotify.app.platform.readBrowserSpDcCookie
import com.slotify.app.playback.ArtistSession
import com.slotify.app.playback.ArtistSourceItem
import com.slotify.app.playback.AudioPlayer
import com.slotify.app.playback.PlaybackMode
import com.slotify.app.playback.PlayerEvent
import com.slotify.app.playback.SystemMediaState
import com.slotify.app.playback.createAudioPlayer
import com.slotify.app.playback.createSystemMediaControls
import com.slotify.app.playback.cycle
import com.slotify.app.playback.initialMode
import com.slotify.app.playback.isArtistMode
import com.slotify.app.playback.primaryArtistName
import com.slotify.app.playback.splitArtistList
import com.slotify.app.spotify.PublicPlaylistHit
import com.slotify.app.youtube.YoutubeSearchResult
import com.slotify.app.youtube.YoutubeSource
import com.slotify.app.youtube.createYoutubeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.slotify.app.metadata.BrowseArtStore
import com.slotify.app.metadata.EmptyField
import com.slotify.app.metadata.SidecarSong
import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.metadata.TrackMetadataWriter
import com.slotify.app.metadata.appMetadataStore
import com.slotify.app.metadata.artistListOf
import com.slotify.app.metadata.buildSupersedePathIndex
import com.slotify.app.metadata.canSeedArtistFromTags
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.durableStorageKey
import com.slotify.app.metadata.importDirectorySidecar
import com.slotify.app.metadata.importSidecarSong
import com.slotify.app.metadata.isCanonicalTrackKey
import com.slotify.app.metadata.parsedForArtistList
import com.slotify.app.metadata.upgradeSupersededMetadataKeys
import com.slotify.app.metadata.withArtistField

// Pure value types (Tab, UiState, QueueEntry, FixNames*, pinNeedsIndex, …)
// live in AppModels.kt — same package.

/**
 * Central app controller: owns all state, performs IO/Spotify/matching work
 * on a background scope, and exposes StateFlows for the Compose UI.
 */
class AppState(
    private val repository: AppRepository = AppRepository(),
    private val scanner: LibraryScanner = createLibraryScanner(),
    private val coverArtReader: CoverArtReader = createCoverArtReader(),
    val player: AudioPlayer = createAudioPlayer(),
    val youtube: YoutubeSource = createYoutubeSource(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    // ── Flows ──

    private val _settings = MutableStateFlow(repository.loadSettings().let {
        if (it.libraryRoots.isEmpty()) it.copy(libraryRoots = emptyList()) else it
    })
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    /**
     * App-private playlists, with fallback to `Music/Slotify/playlists.json`.
     * **Loaded off the main thread** after first frame (see bootstrapStores).
     */
    private var playlistsFromMusicDir = false
    private val _playlists = MutableStateFlow<List<AppPlaylist>>(emptyList())
    val playlists: StateFlow<List<AppPlaylist>> = _playlists.asStateFlow()

    /**
     * False until [bootstrapStores] finishes loading library/playlists/pins.
     * The shell shows a loading screen for this gap (first frame is instant).
     */
    private val _storesReady = MutableStateFlow(false)
    val storesReady: StateFlow<Boolean> = _storesReady.asStateFlow()

    /** Playback-failed files — filled in [bootstrapStores] on IO. */
    private var quarantine = Quarantine(emptyList())

    /** Open/play failures since the last time audio actually ran — cap so a fully-broken queue cannot thrash. */
    private var consecutivePlayFailures = 0

    /**
     * True when *we* paused (user toggle, end of queue, failure cap). The
     * playback watchdog only recovers from pauses we did not ask for.
     */

    /** Bumped on every deliberate start/advance so the watchdog grace period restarts. */
    /** Last time playAt/playLogAt started a file — ignores stale Completed. */
    /** Debounce for Linear/Shuffle/Artist mode button (queued multi-taps). */
    /** In-flight user Next/Previous — extra taps are dropped (ANR on multi-press). */

    private companion object {
        const val MAX_CONSECUTIVE_PLAY_FAILURES = 5
        /**
         * Stall grace before the watchdog acts (user 2026-12-09): wait ~5s so
         * a slow prepare / brief audio-focus blip is not mistaken for a dead file.
         */
        const val WATCHDOG_GRACE_MS = 5_000L
        /** Prepare can take longer than the stall grace on a cold file. */
        const val WATCHDOG_PREPARE_MS = 15_000L
        /** Ignore extra mode-button presses while a rebuild is in flight. */
        const val MODE_TAP_DEBOUNCE_MS = 250L
        /** Whole Find-album budget (credits × demote × sources) before we give up. */
        const val ALBUM_SEARCH_BUDGET_MS = 45_000L
        /** Art follow-up after an album hit — shorter; album is already stored. */
        const val ART_SEARCH_BUDGET_MS = 25_000L
    }

    // Empty until bootstrapStores fills them — keeps first composition off
    // multi-hundred-KB JSON parses (library.json / playlists.json / Music I/O).
    private val _library = MutableStateFlow<List<LocalTrack>>(emptyList())
    val library: StateFlow<List<LocalTrack>> = _library.asStateFlow()

    private val _manualLinks = MutableStateFlow(ManualLinks())
    /** User-pinned playlist track → file paths (survive rematch). */
    val manualLinks: StateFlow<ManualLinks> = _manualLinks.asStateFlow()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _scanStatus = MutableStateFlow<String?>(null)
    val scanStatus: StateFlow<String?> = _scanStatus.asStateFlow()
    private var scanStatusClearJob: Job? = null

    /**
     * One-shot status under the Library header (rename/tag/move/scan done).
     * Auto-clears after [ttlMs] unless a newer status replaces it first —
     * completion lines must not stick after the user navigates away.
     */
    private fun setTransientScanStatus(message: String, ttlMs: Long = 5_000L) {
        scanStatusClearJob?.cancel()
        _scanStatus.value = message
        scanStatusClearJob = scope.launch {
            delay(ttlMs)
            if (_scanStatus.value == message) {
                _scanStatus.value = null
            }
        }
    }

    // youtubeStatus re-exported from youtubeFetch (S7b)

    private val _linkFillStatus = MutableStateFlow<String?>(null)
    /**
     * Progress for Link-file cascade (same playlist only): blue line under the
     * batch bar on Playlist detail — same style as [youtubeStatus].
     * Prefix `Link fill failed` → error color.
     */
    val linkFillStatus: StateFlow<String?> = _linkFillStatus.asStateFlow()

    private val _linkFillRunning = MutableStateFlow(false)
    val linkFillRunning: StateFlow<Boolean> = _linkFillRunning.asStateFlow()

    /** App-private loudness analysis + playlist mean profiles. */
    val loudnessStore = appLoudnessStore()
    /** Content identity + tags per file — rebind (rename/move) and re-source. */
    val fingerprintsStore = appFingerprintsStore()
    /** Non-mandatory track metadata (shards + portable sidecar). */
    val metadataStore = appMetadataStore()

    /**
     * **Only** dual-store write path for [TrackMetadata] (shards + sidecar,
     * one timestamp). UI/façade call [putMetaForRow] / [putMetaWithSidecar];
     * do not call [MetadataStore.put] from feature code.
     */
    private val metaWriter = TrackMetadataWriter(metadataStore)

    /** Single-key write (no row context) — still dual-store when [path] is a file. */
    private fun putMetaWithSidecar(path: String?, meta: TrackMetadata): TrackMetadata =
        metaWriter.write(path, meta, listOf(meta.trackKey))

    /**
     * Durable key for this row — thin façade over [durableStorageKey]
     * (logic lives in `metadata/CanonicalTrackKey.kt`).
     */
    private fun storageKeyForRow(row: ResolvedPlaylistTrack): String =
        durableStorageKey(
            localPath = row.match?.local?.filePath,
            bootstrapRemoteKey = Matcher.trackKey(row.remote),
        )

    private fun getMetaForRow(row: ResolvedPlaylistTrack): TrackMetadata? =
        metaWriter.read(storageKeyForRow(row), row.match?.local?.filePath)

    /** Public durable read for UI (TrackInfoPanel) — canonical path key or bootstrap remote. */
    fun getMetaForTrack(row: ResolvedPlaylistTrack): TrackMetadata? = getMetaForRow(row)

    private fun putMetaForRow(row: ResolvedPlaylistTrack, meta: TrackMetadata): TrackMetadata =
        metaWriter.writeDurable(
            audioPath = row.match?.local?.filePath,
            storageKey = storageKeyForRow(row),
            meta = meta,
        )

    // ── Album reject/lock policy (T2.4 → AlbumPolicyService) ──

    private val albumPolicy = AlbumPolicyService(
        emit = { emit(it) },
        host = AlbumPolicyService.Host(
            getMeta = { row -> getMetaForRow(row) },
            putMeta = { row, meta -> putMetaForRow(row, meta) },
            cancelAlbumSearch = {
                albumSearchJob?.cancel()
                albumSearchJob = null
                pendingAlbumSearch = null
                albumSearchTrackKey = null
            },
            setSearchStatus = { line -> _albumSearchStatus.value = line },
        ),
    )

    fun rejectAlbumName(row: ResolvedPlaylistTrack) = albumPolicy.rejectAlbumName(row)

    fun toggleAlbumLock(row: ResolvedPlaylistTrack) = albumPolicy.toggleAlbumLock(row)

    /** Fold one bootstrap remote key into the path key (IO). */
    private fun supersedeBootstrapKey(filePath: String?, bootstrapKey: String) {
        if (filePath.isNullOrBlank() || isCanonicalTrackKey(bootstrapKey)) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                metadataStore.beginBatch()
                try {
                    upgradeSupersededMetadataKeys(metadataStore) { key ->
                        if (key == bootstrapKey) filePath else null
                    }
                } finally {
                    metadataStore.endBatch()
                }
            }
        }
    }

    /**
     * Build legacy-key → path index from app state, then fold into canonical
     * keys (logic in `metadata/`). Unmatched remotes keep bootstrap keys.
     */
    private fun upgradeMetadataKeysNow() {
        val pairs = sequence {
            for (t in _library.value) {
                yield(panelTrackKey(t) to t.filePath)
            }
            for (pl in _playlists.value) {
                for (row in pl.resolvedTracks) {
                    val path = row.match?.local?.filePath ?: continue
                    yield(Matcher.trackKey(row.remote) to path)
                }
            }
            for ((_, pins) in _manualLinks.value.byPlaylist) {
                for ((key, path) in pins) yield(key to path)
            }
        }
        val pathByKey = buildSupersedePathIndex(pairs)
        runCatching {
            metadataStore.beginBatch()
            try {
                upgradeSupersededMetadataKeys(metadataStore) { key -> pathByKey[key] }
            } finally {
                metadataStore.endBatch()
            }
        }
    }
    /** Peak + dominant-frequency bars for the seek waveform (waveform.json). */
    val waveformStore = appWaveformStore()
    private val _waveformData = MutableStateFlow<com.slotify.app.waveform.WaveformData?>(null)
    /** Current track’s seek-bar waveform; null until cache/analysis fills it. */
    val waveformData: StateFlow<com.slotify.app.waveform.WaveformData?> =
        _waveformData.asStateFlow()
    private var waveformJob: Job? = null
    // Token read live from settings — blank skips Discogs (isAvailable=false).
    val musicMeta = MusicMetaService(
        metadataStore,
        discogsToken = { _settings.value.discogsToken },
        lastfmApiKey = { _settings.value.lastfmApiKey },
        thaimusApiKey = { _settings.value.thaimusApiKey },
        sourceStates = {
            com.slotify.app.metadata.mergeMetadataSourceStates(_settings.value.metadataSources)
        },
    )

    // ── Album notes / credits (T63.2 → AlbumMetaCoordinator) ──

    private val albumMeta = AlbumMetaCoordinator(
        scope = scope,
        emit = { emit(it) },
        discogsToken = { _settings.value.discogsToken },
    )

    /** Bumped after a successful album-meta fetch (AlbumMetaDialog). */
    val albumMetaRevision: StateFlow<Int> = albumMeta.revision
    val albumMetaStatus: StateFlow<String?> = albumMeta.status

    /** Cached album notes/credits (lowercase artist|album key). */
    fun albumMetaFor(artist: String, album: String): com.slotify.app.data.AlbumMeta? =
        albumMeta.get(artist, album)

    fun fetchAlbumMeta(artist: String, album: String) = albumMeta.fetch(artist, album)

    /** Artist photos + album covers for Library Artist/Album browse views. */
    val browseArtStore = appBrowseArtStore()

    private val _metadataBatchStatus = MutableStateFlow<String?>(null)
    /** In-flight playlist metadata backfill (info panel progress). */
    val metadataBatchStatus: StateFlow<String?> = _metadataBatchStatus.asStateFlow()
    private var metadataBatchJob: Job? = null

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
            effectiveArtistName(local).takeIf {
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
        if (meta.albumRejected) return null
        meta.album.trim().takeIf { it.isNotEmpty() }?.let { return it }
        return listOf(albumContextFor(row), row.remote.albumName)
            .filterNotNull()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !isCompilationAlbumName(it) }
    }

    suspend fun enrichRow(row: ResolvedPlaylistTrack): TrackMetadata? {
        val storageKey = storageKeyForRow(row)
        val stored = metadataStore.get(storageKey)
        // Stored name (manual edit / fetch) is the preferred album for the
        // search — not file tags — so Edit album immediately changes queries.
        // Lock only stops later automated *writes* from replacing it.
        val preferredAlbum = stored?.album?.trim()?.takeIf {
            it.isNotEmpty() && stored.albumRejected != true
        } ?: albumContextFor(row)
        val rawTitle = row.remote.name
        val meta = musicMeta.enrichTrack(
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
        // Unified dual-store write for the fetch result (canonical key + sidecar).
        putMetaForRow(row, meta)
        // Fold any leftover bootstrap remote row into the path key.
        row.match?.local?.filePath?.let { path ->
            supersedeBootstrapKey(path, Matcher.trackKey(row.remote))
        }
        // After a successful search, rewrite the local row title if it still
        // carries (Audio)/(Official)/(Official Audio).
        rewriteLocalTitleIfNeeded(row)
        persistArtworkForRow(row, meta)
        return getMetaForRow(row) ?: meta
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
                writeAudioMetadata(
                    path = local.filePath,
                    title = cleaned,
                    artist = null,
                    album = null,
                    isrc = null,
                )
            }
            _library.value = _library.value.map { t ->
                if (t.filePath == local.filePath) t.copy(title = cleaned) else t
            }
            withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
        }
    }

    /**
     * Metadata already in the store (panel opened on a previously fetched
     * track): still make sure its artwork is persisted for the backdrop —
     * earlier sessions fetched metadata before the cache existed.
     */
    suspend fun ensureArtworkForRow(row: ResolvedPlaylistTrack) {
        val key = storageKeyForRow(row)
        var meta = getMetaForRow(row) ?: return
        // Album: a non-blank stored name is what the user (or a prior fetch)
        // chose — do **not** let file tags overwrite an Edit album. Tags only
        // fill a blank; then backfill. Reject suppresses both. Lock stops
        // automated overwrites (backfill already no-ops when locked).
        if (!meta.albumRejected && !meta.albumLocked) {
            val localAlbum = albumContextFor(row)
            if (meta.album.isBlank() && localAlbum != null) {
                putMetaForRow(row, meta.copy(album = localAlbum))
                meta = getMetaForRow(row) ?: meta
            } else if (meta.album.isBlank()) {
                val albumHit = musicMeta.backfillAlbum(
                    trackKey = key,
                    title = meta.title.ifBlank { row.remote.name },
                    artist = artistContextFor(row, meta),
                    isrc = isrcContextFor(row) ?: "",
                )
                meta = getMetaForRow(row) ?: meta
                // Mirror album to panel/lib/sidecar — Artist grouping reads those;
                // a remote-only put left the track under Unknown album.
                if (albumHit != null && meta.album.isNotBlank()) {
                    putMetaForRow(row, meta)
                    meta = getMetaForRow(row) ?: meta
                }
                // Album found → art search with the credit that hit (user 2026-12-06).
                if (albumHit != null && meta.artworkUrl.isNullOrBlank() && !meta.artworkRejected) {
                    val art = musicMeta.searchArtworkAnywhere(
                        title = meta.title.ifBlank { row.remote.name },
                        artist = albumHit.artist,
                        album = albumHit.album,
                        isrc = isrcContextFor(row) ?: meta.isrc,
                    )
                    if (art != null) {
                        // Re-read so Edit album during the art fetch is kept.
                        val beforeArt = getMetaForRow(row) ?: meta
                        val updated = beforeArt.copy(
                            artworkUrl = art.artworkUrl,
                            artworkProvider = art.provider,
                        )
                        putMetaForRow(row, updated)
                        persistArtworkForRow(row, updated)
                        meta = updated
                    }
                }
            }
        }
        persistArtworkForRow(row, meta)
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
            val meta = getMetaForRow(row) ?: return@launch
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
            val result = musicMeta.searchArtworkAnywhere(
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
            val fresh = getMetaForRow(row) ?: meta
            val updated = fresh.copy(
                artworkUrl = result.artworkUrl,
                artworkProvider = result.provider,
                // Locked / stored (manual or prior) album is never rewritten by an art pass.
                album = when {
                    fresh.albumLocked -> fresh.album
                    fresh.albumRejected -> ""
                    fresh.album.isNotBlank() -> fresh.album
                    else -> albumContextFor(row)
                        ?.takeIf { !isCompilationAlbumName(it) && !it.equals(fresh.albumRejectedName, ignoreCase = true) }
                        ?: result.albumTitle?.takeIf {
                            it.isNotBlank() &&
                                !isCompilationAlbumName(it) &&
                                !it.equals(fresh.albumRejectedName, ignoreCase = true)
                        }
                        ?: fresh.album
                },
            )
            putMetaForRow(row, updated)
            persistArtworkForRow(row, updated)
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
            val meta = getMetaForRow(row) ?: return@launch
            val tried = meta.artworkProvider
                ?: com.slotify.app.metadata.artworkProviderOf(meta.artworkUrl)
                ?: "coverartarchive"
            val result = musicMeta.refetchArtworkDifferentSource(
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
            val fresh = getMetaForRow(row) ?: meta
            val updated = fresh.copy(
                artworkUrl = result.artworkUrl,
                artworkProvider = result.provider,
                artworkRejected = false,
                album = when {
                    fresh.albumLocked -> fresh.album
                    fresh.albumRejected -> ""
                    fresh.album.isNotBlank() -> fresh.album
                    else -> albumContextFor(row)
                        ?.takeIf { !isCompilationAlbumName(it) && !it.equals(fresh.albumRejectedName, ignoreCase = true) }
                        ?: result.albumTitle?.takeIf {
                            it.isNotBlank() &&
                                !isCompilationAlbumName(it) &&
                                !it.equals(fresh.albumRejectedName, ignoreCase = true)
                        }
                        ?: fresh.album
                },
            )
            putMetaForRow(row, updated)
            persistArtworkForRow(row, updated)
            emit("Artwork from ${result.provider}")
        }
    }

    /**
     * Reject the fetched artwork for a track (T29): flag no-fetch, erase the
     * URL, delete the cached image file, clear sidecar art, refresh backdrop.
     * The audio file itself is never touched.
     */
    fun rejectArtwork(row: ResolvedPlaylistTrack) {
        val meta = getMetaForRow(row) ?: return
        val path = row.match?.local?.filePath
        putMetaForRow(row, meta.copy(artworkUrl = null, artworkRejected = true, fetchedAtEpochMs = meta.fetchedAtEpochMs))
        if (path == null) return
        val resolved = com.slotify.app.data.resolveSymlinkTarget(path)
        // Delete the cached image beside the file, if present.
        runCatching { com.slotify.app.metadata.artworkCacheFileFor(resolved).delete() }
        // Clear artwork from the directory sidecar (external collections).
        if (!isUnderSlotifyDir(path)) {
            val file = java.io.File(path)
            file.parentFile?.let { dir ->
                runCatching {
                    val existing = com.slotify.app.metadata.readDirectorySidecar(dir)
                        ?.songs?.get(file.name) ?: return@runCatching
                    putDirectorySidecarSong(
                        dir,
                        file.name,
                        existing.copy(artworkUrl = null, artworkJpegBase64 = null),
                    )
                }
            }
        }
        // Drop the decoded backdrop and re-read (embedded art still wins).
        coverArtCache.remove(resolved)
        refreshCoverArtIfCurrent(resolved)
    }

    /**
     * Apply the current metadata image to this song's file (Slotify folder)
     * or its **per-song sidecar** (external collection — audio never written).
     * Sidecar art is the explicit override and wins over embedded/cache on
     * every later read. Symlinks are refused inside [YoutubeSource.embedArt].
     */
    fun forceEmbedArtwork(row: ResolvedPlaylistTrack) {
        scope.launch {
            val path = row.match?.local?.filePath ?: return@launch
            val meta = getMetaForRow(row) ?: return@launch
            val resolved = com.slotify.app.data.resolveSymlinkTarget(path)
            // Prefer the metadata URL (art the user chose) over a possibly
            // stale sidecar cache left from an earlier image.
            val bytes = meta.artworkUrl?.let { url ->
                runCatching { artHttpClient.get(url).body<ByteArray>() }.getOrNull()
            } ?: runCatching { com.slotify.app.metadata.readArtworkCache(resolved) }.getOrNull()
                ?: runCatching { com.slotify.app.metadata.readSidecarSongArt(resolved) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                emit("No artwork available to write for this song")
                return@launch
            }

            if (!isUnderSlotifyDir(path)) {
                // External collection: store as this song's sidecar art only.
                val file = java.io.File(path)
                val dir = file.parentFile
                if (dir == null) {
                    emit("Couldn't locate folder for sidecar art")
                    return@launch
                }
                val existing = com.slotify.app.metadata.readDirectorySidecar(dir)?.songs?.get(file.name)
                com.slotify.app.metadata.putDirectorySidecarSong(
                    dir,
                    file.name,
                    (existing ?: com.slotify.app.metadata.SidecarSong()).copy(
                        artworkJpegBase64 = java.util.Base64.getEncoder().encodeToString(bytes),
                        artworkUrl = meta.artworkUrl ?: existing?.artworkUrl,
                        fetchedAtEpochMs = meta.fetchedAtEpochMs,
                    ),
                )
                runCatching { writeArtworkCache(resolved, bytes, overwrite = true) }
                coverArtCache.remove(resolved)
                refreshCoverArtIfCurrent(resolved)
                emit("Artwork saved for this song (sidecar — file untouched)")
                return@launch
            }

            val before = runCatching { createCoverArtReader().readArt(resolved) }.getOrNull()
            val ok = runCatching { youtube.embedArt(path, bytes, force = true) }.getOrDefault(false)
            val after = runCatching { createCoverArtReader().readArt(resolved) }.getOrNull()
            // Success only if the container now carries art (and, when there
            // was art before, it is no longer the old bytes).
            val changed = ok && after != null &&
                (before == null || !after.contentEquals(before))
            if (changed) {
                runCatching { writeArtworkCache(resolved, bytes, overwrite = true) }
                coverArtCache.remove(resolved)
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
     * Persist [meta]'s artwork for [row]'s file: sidecar entry for external
     * collections, mux for own artless files (symlink-safe), cache file beside
     * any file that still has no image — then refresh the backdrop when this
     * file is what's playing.
     */
    private suspend fun persistArtworkForRow(row: ResolvedPlaylistTrack, meta: TrackMetadata) {
        if (meta.artworkRejected) return
        val path = row.match?.local?.filePath ?: return
        // HTTP download + sidecar/cover writes — IO (Android LaunchedEffect is Main).
        withContext(Dispatchers.IO) {
            persistArtworkForRowIo(path, meta)
        }
    }

    private suspend fun persistArtworkForRowIo(path: String, meta: TrackMetadata) {
        val resolved = com.slotify.app.data.resolveSymlinkTarget(path)
        val hasEmbedded = runCatching {
            createCoverArtReader().readArt(resolved)
        }.getOrNull() != null

        // External collection: metadata sidecar beside the songs (audio untouched).
        // Always record artworkUrl; also pull bytes into the sidecar so this
        // song's explicit art wins over whatever is embedded in the file.
        if (!isUnderSlotifyDir(path)) {
            val file = java.io.File(path)
            val artUrl = meta.artworkUrl
            var artBytes: ByteArray? = null
            if (artUrl != null) {
                // Download the *current* URL first — preferring existing sidecar
                // bytes kept the old cover after a re-find/album-art search.
                artBytes = runCatching { artHttpClient.get(artUrl).body<ByteArray>() }.getOrNull()
                    ?: runCatching { com.slotify.app.metadata.readSidecarSongArt(resolved) }.getOrNull()
            }
            file.parentFile?.let { dir ->
                runCatching {
                    val existing = readDirectorySidecar(dir)?.songs?.get(file.name)
                    putDirectorySidecarSong(
                        dir,
                        file.name,
                        trackMetadataToSidecarSong(
                            meta.copy(artworkUrl = artUrl ?: meta.artworkUrl),
                            existing,
                        ).copy(
                            artworkJpegBase64 = artBytes?.let {
                                java.util.Base64.getEncoder().encodeToString(it)
                            } ?: existing?.artworkJpegBase64,
                        ),
                    )
                }
            }
            if (artBytes != null) {
                runCatching { writeArtworkCache(resolved, artBytes, overwrite = true) }
            }
            // Drop decoded backdrop bitmap so reload cannot serve the old cover.
            coverArtCache.remove(resolved)
            refreshCoverArtIfCurrent(resolved)
            return
        }

        // Own folder: always materialize the *current* metadata art into
        // `.cover.jpg` (and mux into artless files). Curated/fetched art must
        // beat an older embedded cover on the backdrop — skipping when
        // hasEmbedded left the previous picture as the only source.
        val artUrl = meta.artworkUrl
        if (artUrl != null) {
            val bytes = runCatching { artHttpClient.get(artUrl).body<ByteArray>() }.getOrNull()
                ?: readArtworkCache(resolved)
            if (bytes != null) {
                if (!hasEmbedded) {
                    // Artless file: try mux (skips symlinks, T27).
                    runCatching { youtube.embedArt(path, bytes, force = false) }
                }
                runCatching { writeArtworkCache(resolved, bytes, overwrite = true) }
            }
        }
        coverArtCache.remove(resolved)
        refreshCoverArtIfCurrent(resolved)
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
        val trackKey = storageKeyForRow(row)
        albumSearchTrackKey = Matcher.trackKey(row.remote)
        val meta = getMetaForRow(row)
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
        // Need a search when rejected, or when no album name yet.
        if (!meta.albumRejected && meta.album.isNotBlank()) {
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
                musicMeta.backfillAlbum(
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
            val fresh = getMetaForRow(row) ?: meta
            // found already excluded albumRejectedName / compilation titles.
            val acceptsFound = found.album.isNotBlank() &&
                !found.album.equals(fresh.albumRejectedName, ignoreCase = true) &&
                !isCompilationAlbumName(found.album)
            val next = when {
                fresh.albumLocked -> fresh
                // Non-rejected stored name wins (manual edit / prior fetch).
                !fresh.albumRejected && fresh.album.isNotBlank() -> fresh
                // Rejected or blank: take a *different* acceptable hit and clear
                // the reject flag (keep albumRejectedName so the old name stays banned).
                acceptsFound -> fresh.copy(
                    album = found.album,
                    albumRejected = false,
                    fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
                )
                else -> fresh
            }
            // Mirror onto the durable key + sidecar so panel + playlist agree.
            putMetaForRow(row, next)
            _albumSearchStatus.value = when {
                next.albumLocked -> "Album: ${next.album}"
                next.albumRejected -> "Album still rejected"
                next.album.isNotBlank() -> "Album: ${next.album}"
                else -> "Album: ${found.album}"
            }
            if (next.album.isNotBlank() && !next.albumRejected) {
                emit("Album: ${next.album}")
            } else if (next.albumRejected) {
                emit("Rejected name not reused — try Edit album")
            }
            // Art search with the artist credit that produced the album hit.
            if (next.artworkUrl.isNullOrBlank() && !next.artworkRejected) {
                var artSearchFinished = false
                val art = withTimeoutOrNull(ART_SEARCH_BUDGET_MS) {
                    val ref = runCatching {
                        musicMeta.searchArtworkAnywhere(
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
                    val afterArt = getMetaForRow(row) ?: next
                    val updated = afterArt.copy(
                        artworkUrl = art.artworkUrl,
                        artworkProvider = art.provider,
                    )
                    putMetaForRow(row, updated)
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
                    meta.albumRejected ->
                        "No usable album from Last.fm · Deezer · MusicBrainz · LRCLIB — still rejected"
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
        val meta = getMetaForRow(row) ?: TrackMetadata(trackKey = storageKeyForRow(row))
        if (cleaned == meta.title) return
        val next = meta.copy(title = cleaned, fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs())
        // Shard + sidecar rewrite can be large (base64 art) — never on the UI thread (Android ANR).
        scope.launch(Dispatchers.IO) { putMetaForRow(row, next) }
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
        val meta = getMetaForRow(row) ?: TrackMetadata(trackKey = storageKeyForRow(row))
        if (cleaned == meta.artist) return
        val next = meta.withArtistField(cleaned)
            .copy(fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs())
        scope.launch(Dispatchers.IO) {
            putMetaForRow(row, next)
            // Keep file tags in step with the curated name (desktop + Android).
            val path = row.match?.local?.filePath
            if (path != null && !path.startsWith("content://")) {
                runCatching {
                    writeAudioMetadata(
                        path = path,
                        title = null,
                        artist = cleaned,
                        album = null,
                        isrc = null,
                    )
                }
                // Refresh the in-memory library row so grouping/seed see the new tag.
                _library.value = _library.value.map { t ->
                    if (t.filePath == path) t.copy(artist = cleaned) else t
                }
                runCatching { repository.saveLibrary(_library.value) }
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
        val meta = getMetaForRow(row) ?: TrackMetadata(trackKey = storageKeyForRow(row))
        // Manual edit keeps an existing lock; a new name starts unlocked
        // until the user presses Lock album.
        val next = meta.copy(
            album = cleaned,
            albumRejected = false,
            fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
        )
        scope.launch(Dispatchers.IO) {
            putMetaForRow(row, next)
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
            val eff = effectiveArtistName(t)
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
            showMessage("No tracks for “$old”")
            return false
        }
        val newArtistByPath = targets.associate { t ->
            t.filePath to rewriteArtistString(
                effectiveArtistName(t).ifBlank { t.displayArtist },
            )
        }
        scope.launch {
            _scanStatus.value = "Renaming artist (${targets.size} file(s))…"
            var ok = 0
            withContext(Dispatchers.IO) {
                for (t in targets) {
                    if (t.filePath.startsWith("content://")) continue
                    val artistTag = newArtistByPath[t.filePath] ?: cleaned
                    val wrote = writeAudioMetadata(
                        path = t.filePath,
                        title = null,
                        artist = artistTag,
                        album = null,
                        isrc = null,
                    )
                    if (wrote) ok++
                }
                runCatching { browseArtStore.moveArtist(old, cleaned) }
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
                repository.saveLibrary(_library.value)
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
            showMessage("Artist renamed")
        }
        return true
    }

    /**
     * Manual Thai mark on a track’s metadata (info panel). Clears/sets
     * [TrackMetadata.isThai]; next enrich will prefer Thai Music Timeline
     * when a key is configured.
     */
    fun setTrackIsThai(row: ResolvedPlaylistTrack, thai: Boolean) {
        val existing = getMetaForRow(row) ?: TrackMetadata(trackKey = storageKeyForRow(row))
        if (existing.isThai == thai) return
        putMetaForRow(row, existing.copy(isThai = thai))
        showMessage(if (thai) "Marked as Thai" else "Thai mark cleared")
    }

    /** Re-read cover art for [path] when it is the current track (post-fetch). */
    private fun refreshCoverArtIfCurrent(path: String) {
        val current = _nowPlaying.value?.path ?: return
        if (!pathsReferToSameFile(current, path)) return
        scope.launch { reloadCoverArt(current) }
    }

    // ── Browse art (T63.3 → BrowseArtCoordinator) ──
    // Store stays here for rename (`browseArtStore.moveArtist`); lookup logic
    // and status/revision live on the coordinator.

    private val browseArt = BrowseArtCoordinator(
        scope = scope,
        store = browseArtStore,
        musicMeta = musicMeta,
        metadataStore = metadataStore,
        coverArtReader = coverArtReader,
        emit = { emit(it) },
        host = BrowseArtCoordinator.Host(
            showMessage = { showMessage(it) },
            libraryTracks = { _library.value },
            effectiveAlbumName = { t -> effectiveAlbumName(t) },
        ),
    )

    /** Bumped when a browse-art fetch lands so list rows can recompose. */
    val browseArtRevision: StateFlow<Int> = browseArt.revision
    val artistLookupStatus: StateFlow<String?> = browseArt.artistLookupStatus
    val artistLookupTarget: StateFlow<String?> = browseArt.artistLookupTarget

    fun artistPhotoUrl(artist: String): String? = browseArt.artistPhotoUrl(artist)

    fun artistBio(artist: String): String? = browseArt.artistBio(artist)

    fun albumArtUrl(artist: String, album: String): String? =
        browseArt.albumArtUrl(artist, album)

    suspend fun collectAlbumArtCandidates(track: LocalTrack): List<String> =
        browseArt.collectAlbumArtCandidates(track)

    fun setAlbumArt(artist: String, album: String, url: String) =
        browseArt.setAlbumArt(artist, album, url)

    fun ensureArtistLookup(
        artist: String,
        force: Boolean = false,
        cycleBio: Boolean = false,
    ) = browseArt.ensureArtistLookup(artist, force, cycleBio)

    fun ensureArtistPhoto(artist: String) = browseArt.ensureArtistPhoto(artist)

    fun rejectArtistBio(artist: String) = browseArt.rejectArtistBio(artist)

    fun setArtistPhoto(artist: String, url: String) = browseArt.setArtistPhoto(artist, url)

    suspend fun collectArtistArtCandidates(artist: String): List<String> =
        browseArt.collectArtistArtCandidates(artist)

    fun ensureAlbumArt(artist: String, album: String, sampleTracks: List<LocalTrack>) =
        browseArt.ensureAlbumArt(artist, album, sampleTracks)

    /**
     * After [player.load]: resolve this track’s sidecar metadata (one shard
     * read). If missing, enrich just this track — never the whole library file.
     */
    private fun kickPlaybackMetadata(entry: QueueEntry) {
        scope.launch {
            val canonical = canonicalTrackKey(entry.path)
            var hit = metadataStore.get(canonical)
            if (hit == null) {
                // Folder sidecar from another Slotify install — user flags first.
                val resolved = com.slotify.app.data.resolveSymlinkTarget(entry.path)
                java.io.File(resolved).parentFile?.let { dir ->
                    runCatching {
                        val song = readDirectorySidecar(dir)?.songs?.get(java.io.File(resolved).name)
                        if (song != null) {
                            metadataStore.importSidecarSong(canonical, song)
                            hit = metadataStore.get(canonical)
                        }
                    }
                }
            }
            if (hit != null) {
                // Already have sidecar — make sure browse art is persisted.
                val track = _library.value.find { t ->
                    t.filePath == entry.path ||
                        com.slotify.app.data.resolveSymlinkTarget(t.filePath) == entry.path
                }
                if (track != null) {
                    runCatching { ensureArtworkForRow(panelRow(track)) }
                }
                return@launch
            }
            val track = _library.value.find { t ->
                t.filePath == entry.path ||
                    com.slotify.app.data.resolveSymlinkTarget(t.filePath) == entry.path
            } ?: return@launch
            // Audio is already loading — fetch sidecar for this track only.
            ensureLibraryTracksMeta(listOf(track))
        }
    }

    /**
     * Fill TrackMetadata for library tracks that have none (info panel +
     * album-art sources). Durable key is [canonicalTrackKey] only.
     */
    fun ensureLibraryTracksMeta(tracks: List<LocalTrack>) {
        // Sidecar reads are disk I/O — never on the composition thread (ANR).
        scope.launch(Dispatchers.IO) {
            // Portable sidecar (another install) first — user locks/rejects win.
            for (t in tracks) {
                val key = canonicalTrackKey(t.filePath)
                val resolved = com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                val file = java.io.File(resolved)
                val song = readDirectorySidecar(file.parentFile)?.songs?.get(file.name) ?: continue
                if (metadataStore.get(key) == null) {
                    metadataStore.importSidecarSong(key, song)
                }
            }
            val missing = tracks.filter { t ->
                metadataStore.get(canonicalTrackKey(t.filePath)) == null
            }
            if (missing.isEmpty()) return@launch
            for (t in missing) {
                val cleanedTitle = stripOfficialNoise(t.displayTitle)
                if (cleanedTitle != t.displayTitle && !t.filePath.startsWith("content://")) {
                    withContext(Dispatchers.IO) {
                        writeAudioMetadata(
                            path = t.filePath,
                            title = cleanedTitle,
                            artist = null,
                            album = null,
                            isrc = null,
                        )
                    }
                    _library.value = _library.value.map { row ->
                        if (row.filePath == t.filePath) row.copy(title = cleanedTitle) else row
                    }
                }
                musicMeta.enrichTrack(
                    trackKey = canonicalTrackKey(t.filePath),
                    title = cleanedTitle,
                    artist = t.displayArtist.takeIf { it != "Unknown artist" } ?: "",
                    album = t.album,
                    isrc = t.isrc ?: "",
                )
            }
            withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
        }
    }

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
        match = TrackMatch(local = track, confidence = 1.0, isManual = true),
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
        metadataStore.get(canonicalTrackKey(filePath))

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
        val meta = metadataStore.get(canonicalTrackKey(track.filePath))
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
        val existing = metadataStore.get(key)
        if (!canSeedArtistFromTags(existing?.artist)) return
        val base = existing ?: TrackMetadata(trackKey = key)
        val updated = base.withArtistField(artist)
        metaWriter.write(path, updated, listOf(key))
    }

    /**
     * Info-panel open: parse display [TrackMetadata.artist] into
     * [TrackMetadata.artists] once and set [TrackMetadata.multiArtist] when
     * 2+ credits. No-op if already parsed. Writes go through
     * [putMetaWithSidecar] (shard + portable sidecar, same timestamp).
     */
    fun ensureArtistListParsed(row: ResolvedPlaylistTrack) {
        val meta = getMetaForRow(row) ?: return
        val updated = meta.parsedForArtistList() ?: return
        // Dual-store write (shard + sidecar) — IO, not the composition thread.
        scope.launch(Dispatchers.IO) { putMetaForRow(row, updated) }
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
        metadataStore.beginBatch()
        try {
            for (t in tracks) {
                if (!canSeedArtistFromTags(storedArtist(t))) continue
                val tags = usableArtist(t.artist)
                    ?: usableArtist(t.displayArtist.takeIf { it != "Unknown artist" })
                val remote = remoteByPath[t.filePath]
                    ?: remoteByPath[runCatching {
                        com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                    }.getOrDefault(t.filePath)]
                val seed = tags ?: remote ?: continue
                writeCanonicalArtist(t, seed)
                wrote++
            }
        } finally {
            metadataStore.endBatch()
        }
        return wrote
    }

    /**
     * Fill missing JSON artists (seed: remote → tags). Call from a launched
     * effect, not composition. Returns rows written. Writes hop to IO —
     * dual-store put is not safe on the Android main thread.
     */
    fun seedCanonicalArtistsAsync(tracks: List<LocalTrack>) {
        scope.launch(Dispatchers.IO) { seedCanonicalArtists(tracks) }
    }

    private fun remoteArtistForPath(filePath: String): String? =
        remoteArtistIndex()[filePath]
            ?: remoteArtistIndex()[com.slotify.app.data.resolveSymlinkTarget(filePath)]

    /**
     * path → playlist remote artist (first hit). Built once per call site batch
     * — the old nested loop was O(playlists × rows) **per track** and froze
     * Library open on Main.
     */
    private fun remoteArtistIndex(): Map<String, String> {
        val map = HashMap<String, String>()
        for (pl in _playlists.value) {
            for (row in pl.resolvedTracks) {
                val local = row.match?.local?.filePath ?: continue
                val name = usableArtist(row.remote.artistNames) ?: continue
                map.putIfAbsent(local, name)
                val resolved = runCatching {
                    com.slotify.app.data.resolveSymlinkTarget(local)
                }.getOrDefault(local)
                map.putIfAbsent(resolved, name)
            }
        }
        return map
    }

    /**
     * Browse rows with the canonical artist/album applied for grouping.
     * Read-only — pair with [seedCanonicalArtistsAsync] from a launched effect.
     * Reads **only** [canonicalTrackKey] (one durable row per file).
     */
    fun libraryTracksForBrowse(tracks: List<LocalTrack>): List<LocalTrack> {
        if (tracks.isEmpty()) return tracks
        val remoteByPath = remoteArtistIndex()
        return tracks.map { t ->
            val artist = storedArtist(t)
                ?: remoteByPath[t.filePath]
                ?: remoteByPath[com.slotify.app.data.resolveSymlinkTarget(t.filePath)]
                ?: usableArtist(t.artist)
                ?: usableArtist(t.displayArtist.takeIf { it != "Unknown artist" })
                ?: t.displayArtist
            val meta = metadataStore.get(canonicalTrackKey(t.filePath))
            val album = meta?.album?.takeIf {
                it.isNotBlank() && !it.equals("Unknown album", true)
            } ?: t.album?.takeIf { it.isNotBlank() && !it.equals("Unknown album", true) }
            t.copy(
                artist = artist,
                album = album,
            )
        }
    }

    /** Load art for the backdrop: per-song sidecar → embedded → cover.jpg. */
    private suspend fun reloadCoverArt(path: String?) {
        if (path == null) {
            _coverArt.value = null
            return
        }
        coverArtCache[path]?.let { cached ->
            _coverArt.value = cached
            return
        }
        val art: ImageBitmap? = withContext(Dispatchers.IO) {
            val bytes = resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
            bytes?.let { raw -> runCatching { raw.decodeToImageBitmap() }.getOrNull() }
        }
        if (art != null) coverArtCache.put(path, art)
        if (nowPlaying.value?.path == path) _coverArt.value = art
    }

    /**
     * Seek-bar waveform for [path]: cache hit → immediate; else ffmpeg decode
     * + peak/frequency build off the main thread (Amplituda-style, own code).
     */
    private fun ensureWaveform(path: String?) {
        waveformJob?.cancel()
        if (path == null) {
            _waveformData.value = null
            return
        }
        waveformStore.get(path)?.let { cached ->
            _waveformData.value = cached
            return
        }
        waveformJob = scope.launch(Dispatchers.Default) {
            val data = analyseFileWaveform(path) ?: return@launch
            withContext(Dispatchers.IO) {
                runCatching { waveformStore.put(path, data) }
            }
            if (nowPlaying.value?.path == path) {
                _waveformData.value = data
            }
        }
    }

    /** True when [path] sits inside the Slotify-managed folder (or a subdir). */
    private fun isUnderSlotifyDir(path: String): Boolean {
        val raw = com.slotify.app.data.defaultSlotifyMusicDir()
        val root = runCatching { java.io.File(raw).canonicalPath }.getOrDefault(raw)
        val canon = runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)
        return canon == root || canon.startsWith("$root/")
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
            val playlist = _playlists.value.find { it.id == playlistId } ?: return@launch
            val missing = playlist.resolvedTracks.filter { row ->
                getMetaForRow(row) == null
            }
            if (missing.isEmpty()) {
                emit("Metadata already fetched for every track")
                return@launch
            }
            missing.forEachIndexed { i, row ->
                _metadataBatchStatus.value = "Metadata ${i + 1}/${missing.size}…"
                enrichRow(row)
            }
            _metadataBatchStatus.value = null
            emit("Metadata: fetched ${missing.size} track(s)")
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
            emit("Find empty fields cancelled")
            return
        }
        metadataBatchJob = scope.launch {
            val summary = fillEmptyFieldsForTrack(track, statusPrefix = "Find empty")
            if (summary.isBlank()) {
                emit("Find empty: nothing to do — all fields present")
            } else {
                emit("Find empty: $summary")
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
            emit("Metadata fill-empty cancelled")
            return
        }
        metadataBatchJob = scope.launch {
            val targets = tracks.filter { t ->
                if (t.mark != null) return@filter false
                val meta = metadataStore.get(canonicalTrackKey(t.filePath))
                missingEmptyFields(t.artist, t.title, meta).isNotEmpty()
            }
            if (targets.isEmpty()) {
                emit("“$memberLabel”: no empty fields to fill")
                return@launch
            }
            targets.forEachIndexed { i, track ->
                _metadataBatchStatus.value =
                    "Fill empty ${i + 1}/${targets.size} · $memberLabel"
                fillEmptyFieldsForTrack(track, statusPrefix = "Fill empty")
            }
            _metadataBatchStatus.value = null
            emit("“$memberLabel”: filled empty fields on ${targets.size} track(s)")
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
        var meta = metadataStore.get(key)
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
                    _library.value = _library.value.map { t ->
                        if (t.filePath == track.filePath) t.copy(artist = artist) else t
                    }
                    withContext(Dispatchers.IO) {
                        repository.saveLibrary(_library.value)
                    }
                }
                val stored = meta ?: TrackMetadata(trackKey = key)
                if (isMissingArtistName(stored.artist)) {
                    metaWriter.writeDurable(
                        audioPath = track.filePath,
                        storageKey = key,
                        meta = stored.withArtistField(artist),
                    )
                }
                artistFilled = true
                meta = metadataStore.get(key)
                beforeFields = missingEmptyFields(track.artist, track.title, meta)
            }
        }

        // ── Remaining fields via enrich (fill-blank only inside writer) ──
        var enriched = false
        var thaiSkipped = false
        if (beforeFields.isNotEmpty()) {
            val tmtKey = _settings.value.thaimusApiKey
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
                musicMeta.enrichTrack(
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
                val afterEnrich = metadataStore.get(key)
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
                    _library.value = _library.value.map { t ->
                        if (t.filePath == track.filePath) t.copy(artist = foundArtist) else t
                    }
                    withContext(Dispatchers.IO) {
                        repository.saveLibrary(_library.value)
                    }
                    artistFilled = true
                }
            }
        }

        val after = metadataStore.get(key)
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

    private val _loudnessStatus = MutableStateFlow<String?>(null)
    /** Backfill progress (Playlist detail line). Terminal statuses start with “Loudness”. */
    val loudnessStatus: StateFlow<String?> = _loudnessStatus.asStateFlow()

    private var loudnessJob: Job? = null
    /** Debounced playback.json write after lock-screen / UI scrub seeks. */

    /** Fire-and-forget analysis for one new download (no status UI). */
    fun analyseLoudnessAsync(path: String) {
        if (!supportsLoudnessBalance()) return
        // FFmpeg decode + loudness.json write — never Main/Default (UI loop).
        scope.launch(Dispatchers.IO) {
            val r = analyseFileLoudness(path) ?: return@launch
            loudnessStore.putTrack(path, r)
            fingerprintsStore.ensure(path)
            // The playlist mean drives per-track boost — recompute every
            // playlist holding this path so a fresh analysis cannot leave a
            // fully-analysed list working against a stale mean.
            val key = loudnessKey(path)
            _playlists.value.forEach { p ->
                if (p.resolvedTracks.any { loudnessKey(it.match?.local?.filePath ?: "") == key }) {
                    recomputePlaylistProfile(p.id)
                }
            }
        }
    }

    // youtubeBatchRunning re-exported from youtubeFetch (S7b)

    private val _importStatus = MutableStateFlow<String?>(null)
    val importStatus: StateFlow<String?> = _importStatus.asStateFlow()

    private val _zipExportStatus = MutableStateFlow<String?>(null)
    /**
     * In-place line under the Settings “Export playlist zip” button:
     * “Compiling…” while writing, then the confirmation or failure.
     * Starts with `Compiling` while the export is running.
     */
    val zipExportStatus: StateFlow<String?> = _zipExportStatus.asStateFlow()

    private val _zipImportStatus = MutableStateFlow<String?>(null)
    /**
     * In-place line under Settings “Import playlist zip…”:
     * “Reading…” → “Accepted…” → stage progress → “Imported…” / error.
     * Progress bar shows while the status is an in-flight stage.
     */
    val zipImportStatus: StateFlow<String?> = _zipImportStatus.asStateFlow()

    // playlistSearch* re-exported from spotifyFetch (T63.1)

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    /** Embedded cover of the loaded track for the content backdrop; null = plain background. */
    private val _coverArt = MutableStateFlow<ImageBitmap?>(null)
    val coverArt: StateFlow<ImageBitmap?> = _coverArt.asStateFlow()

    /** Bounded path → decoded art so back/forward never re-reads a file. */
    private val coverArtCache = CoverArtCache()

    private val _volume = MutableStateFlow(_settings.value.volume.coerceIn(0f, 1f))
    /** App output volume 0..1 — exposed for the always-visible volume control. */
    val volume: StateFlow<Float> = _volume.asStateFlow()

    private val _loudnessBar = MutableStateFlow(LoudnessBar())
    /** Remedy applied to the current track — Neutral / Boost / Limiting (volume bar). */
    val loudnessBar: StateFlow<LoudnessBar> = _loudnessBar.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    // ── Playback queue (owned by [playbackQueue]; see T2.1 extraction) ──

    private val playbackQueue = PlaybackQueue()

    // Thin façades so advance/playAt/top-up keep working while call sites
    // migrate gradually — storage lives in PlaybackQueue, not here.
    private var queue: List<QueueEntry>
        get() = playbackQueue.items
        set(value) { playbackQueue.items = value }

    private var queueIndex: Int
        get() = playbackQueue.index
        set(value) { playbackQueue.index = value }

    private var playLog: List<QueueEntry>
        get() = playbackQueue.log
        set(value) { playbackQueue.log = value }

    private var logPos: Int?
        get() = playbackQueue.logPos
        set(value) { playbackQueue.logPos = value }

    private var removedFromQueue: Set<String>
        get() = playbackQueue.removedKeys
        set(value) { playbackQueue.removedKeys = value }

    /** Snapshot for the Up Next sheet (queue order + playing index). */
    val queueView: StateFlow<QueueView> = playbackQueue.view

    /** True at the oldest play-log entry — previous() has nowhere to go. */
    val previousDisabled: StateFlow<Boolean> = playbackQueue.previousDisabled

    private fun publishQueue() = playbackQueue.publish()

    /**
     * Full-library Radio session: shuffle the whole library, lookahead loudness,
     * and (once per local day) start from a clean played set. Cleared when a
     * playlist owns the queue or the user leaves for artist modes.
     */
    // ── Metaplay / MetaPlay (logic in MetaplaylistManager) ──
    val metaplaylists: StateFlow<List<Metaplaylist>>
        get() = metaplayManager.lists
    val activeMetaplayId: StateFlow<String?>
        get() = metaplayManager.activeId

    private val metaplayManager: MetaplaylistManager by lazy {
        MetaplaylistManager(
            resolvePlaylistTracks = { id -> playlistTracksForMetaplay(id) },
            resolveArtistTracks = { name -> libraryTracksForArtistMember(name) },
            resolveAlbumTracks = { album, artist -> libraryTracksForAlbumMember(album, artist) },
            libraryByPath = { _library.value.associateBy { it.filePath } },
            onSaved = { items ->
                scope.launch(Dispatchers.IO) { repository.saveMetaplaylists(items) }
            },
        )
    }

    /** Queue/player/store bridge for MetaPlay loudness (loop lives in the manager). */
    private val metaplayLoudnessHost = object : MetaplayLoudnessHost {
        override fun supportsBalance(): Boolean = supportsLoudnessBalance()

        override fun upcomingPaths(limit: Int): List<String> =
            queue.drop(queueIndex + 1).map { it.path }.take(limit)

        override fun livePath(): String? = _nowPlaying.value?.path

        override fun alreadyAnalysed(path: String): Boolean =
            loudnessStore.track(path) != null

        override suspend fun analyseAndStore(path: String): Boolean {
            val r = runCatching { analyseFileLoudness(path) }.getOrNull() ?: return false
            return runCatching {
                loudnessStore.putTrack(path, r)
                runCatching { fingerprintsStore.ensure(path) }
            }.isSuccess
        }

        override fun refreshMeanAndApplyLive() {
            runCatching { recomputeSessionLoudnessMean() }
            _nowPlaying.value?.path?.let { applyLoudnessToPlayer(it) }
        }
    }


        /** Auto-scroll the Library to the playing song; a user drag releases it. */
    private val _libraryFollow = MutableStateFlow(false)
    val libraryFollow: StateFlow<Boolean> = _libraryFollow.asStateFlow()

    /**
     * Bumped on every title-tap so a re-tap while already following still
     * re-runs the Library scroll (StateFlow true→true would not emit).
     */
    private val _libraryFollowTick = MutableStateFlow(0)
    val libraryFollowTick: StateFlow<Int> = _libraryFollowTick.asStateFlow()

    /** Bumped when title-tap should re-center the **playlist** detail list. */
    private val _playlistFollowTick = MutableStateFlow(0)
    val playlistFollowTick: StateFlow<Int> = _playlistFollowTick.asStateFlow()
    /** Bumped when the player title asks to re-reveal the MetaPlay track. */
    private val _metaplayFollowTick = MutableStateFlow(0)
    val metaplayFollowTick: StateFlow<Int> = _metaplayFollowTick.asStateFlow()

    /** True when the now-playing song is a matched row of [playlistId]. */
    fun nowPlayingIsInPlaylist(playlistId: String): Boolean {
        val np = _nowPlaying.value ?: return false
        val playlist = _playlists.value.find { it.id == playlistId } ?: return false
        return playlist.resolvedTracks.any { row ->
            val local = row.match?.local?.filePath
            val byPath = local != null && (
                local == np.path ||
                    com.slotify.app.data.resolveSymlinkTarget(local) == np.path
                )
            val byTitle = row.remote.name == np.title &&
                (np.artist.isBlank() || np.artist == row.remote.artistNames ||
                    row.remote.artistNames.contains(np.artist))
            byPath || byTitle
        }
    }

    /**
     * Player-bar title tap: highlight the song in the current playlist when
     * it belongs there; otherwise jump Library to the playing track’s
     * Artist/Album location (view only — playback never changes here).
     */
    fun engageCurrentFollow() {
        // MetaPlay session: reveal the playing track in its metaplaylist detail.
        val metaId = metaplayManager.activeId.value
        if (metaId != null && playback.activePlaylistIdValue == null) {
            _metaplayFollowTick.value++
            if (_ui.value.tab != Tab.PLAYLISTS || _ui.value.detailMetaplayId != metaId) {
                openMetaplayDetail(metaId)
            }
            return
        }
        val plId = playback.activePlaylistIdValue
        if (preferPlaylistFollow(
                hasNowPlaying = _nowPlaying.value != null,
                activePlaylistId = plId,
                nowPlayingInActivePlaylist = plId != null && nowPlayingIsInPlaylist(plId),
            )
        ) {
            _playlistFollowTick.value++
            if (_ui.value.tab != Tab.PLAYLISTS || _ui.value.detailPlaylistId != plId) {
                openPlaylist(plId!!)
            }
            return
        }
        engageLibraryFollow()
    }

    /**
     * Player-bar title tap (library path): lock follow and open Library.
     * LibraryScreen reacts by switching to ARTISTS → artist/album of the
     * now-playing track and scrolling to the row — navigation only.
     */
    fun engageLibraryFollow() {
        _libraryFollow.value = true
        _libraryFollowTick.value++
        if (_ui.value.tab != Tab.LIBRARY) {
            selectTab(Tab.LIBRARY)
        }
    }

    /** User dragged the library list — stop auto-following until re-engaged. */
    fun releaseLibraryFollow() {
        _libraryFollow.value = false
    }

    /**
     * End Radio and play [tracks] as a playlist-like queue (album order from
     * the caller) starting at [fromIndex]. Lookahead stops; stored chips stay.
     */
    fun playAlbumEndingRadio(tracks: List<LocalTrack>, fromIndex: Int) {
        if (tracks.isEmpty()) {
            emit("No tracks to queue for this album")
            return
        }
        playback.isRadioModeValue = false
        playback.radioLoudnessStatusValue = null
        playback.radioLookaheadPathsValue = emptySet()
        playback.radioLookaheadJobCancel()
        playback.radioLookaheadJobCancel()
        playback.setRadioPathFailsClear()
        
        playLibrary(tracks, fromIndex, enableRadio = false)
        emit("Album queue · radio off")
    }

    /**
     * Library rows for the same artist+album as [track], in album track order.
     * Matches on **effective** artist/album (JSON + tags), and treats multi-credit
     * rows as overlapping when either side shares a credit — browse rows are
     * often a single expanded credit (`"A"`) while the file still stores `"A; B"`.
     */
    fun albumTracksFor(track: LocalTrack): List<LocalTrack> {
        val album = effectiveAlbumName(track) ?: com.slotify.app.library.UNKNOWN_ALBUM
        val tapped = artistListOf(null, effectiveArtistName(track))
            .map { it.lowercase() }
            .filter { it.isNotBlank() && it != "unknown artist" }
            .toSet()
        val sameAlbum = _library.value.filter {
            (effectiveAlbumName(it) ?: com.slotify.app.library.UNKNOWN_ALBUM) == album
        }
        val albumRows = if (tapped.isEmpty()) {
            sameAlbum.filter { it.fileIdentity() == track.fileIdentity() }.ifEmpty { sameAlbum }
        } else {
            sameAlbum.filter { row ->
                row.fileIdentity() == track.fileIdentity() ||
                    artistListOf(null, effectiveArtistName(row))
                        .any { it.lowercase() in tapped }
            }.ifEmpty { sameAlbum.filter { it.fileIdentity() == track.fileIdentity() } }
        }
        return com.slotify.app.library.albumTracksInOrder(albumRows)
    }

    /** Artist-mode state; (re)built lazily, dropped on source/mode changes. */
    /** Library snapshot used for artist items + LINEAR/SHUFFLE reorders. */


    /** OS lock-screen / media-notification controls — additive; player untouched. */
    private val systemMediaControls = createSystemMediaControls(
        onPlayPause = { togglePlay() },
        onNext = { playback.scheduleAdvancePublic(1, fromUser = true) },
        onPrevious = { playback.scheduleAdvancePublic(-1, fromUser = true) },
        onSeekTo = { seekTo(it) },
        onStop = { if (player.snapshot.value.isPlaying) togglePlay() },
    )

    // ── Playback (owned by [playback]; T2.1b / T2.6) ──

    private val playback = PlaybackController(
        scope = scope,
        player = player,
        qs = playbackQueue,
        host = PlaybackController.Host(
            playlists = { _playlists.value },
            library = { _library.value },
            settings = { _settings.value },
            updateSettings = { transform -> updateSettings(transform) },
            nowPlaying = _nowPlaying.asStateFlow(),
            setNowPlaying = { np -> _nowPlaying.value = np },
            emit = { emit(it) },
            repository = repository,
            quarantine = quarantine,
            loudnessStore = loudnessStore,
            fingerprintsStore = fingerprintsStore,
            metadataStore = metadataStore,
            musicMeta = musicMeta,
            metaplayIsActive = { metaplayManager.isActive },
            metaplayMarkPlayed = { path, already ->
                metaplayManager.markListMemberPlayed(path, wasAlreadyPlayed = already)
            },
            clearMetaplaySession = { clearMetaplaySession() },
            topUpMetaplay = { topUpMetaplay() },
            kickMetaplayLoudness = { kickMetaplayLoudness() },
            kickPlaybackMetadata = { entry -> kickPlaybackMetadata(entry) },
            healMissingMatches = { id -> pathRebind.healMissingMatches(id) },
            applyLoudnessToPlayer = { path -> applyLoudnessToPlayer(path) },
            recomputeSessionLoudnessMean = { recomputeSessionLoudnessMean() },
            playlistMeanLufs = { id -> playlistMeanLufs(id) },
            onModeSaved = { /* mode persisted inside controller */ },
        ),
    )

    init {
        playback.loadPlaybackIntoFlows()
    }

    init {
        // First run: seed suggested library roots (persisted empty → platform defaults).
        if (_settings.value.libraryRoots.isEmpty()) {
            updateSettings { it.copy(libraryRoots = com.slotify.app.data.defaultLibraryRoots()) }
        }
        // Playback flows load in PlaybackController.loadPlaybackIntoFlows (second init).
        scope.launch {
            player.events.collect { event ->
                when (event) {
                    PlayerEvent.Completed -> {
                        consecutivePlayFailures = 0
                        val snap = player.snapshot.value
                        val np = _nowPlaying.value
                        // Stale completion: we already left this file (double-fire
                        // or late callback after the next load) — do not advance again.
                        val leftFile = np != null && snap.currentPath != null &&
                            !pathsReferToSameFile(snap.currentPath, np.path)
                        val justStarted = nowMs() - playback.lastPlayAtMs < 700L
                        if (leftFile || justStarted) return@collect
                        playback.scheduleAdvancePublic(1, fromUser = false, auto = true)
                    }
                    is PlayerEvent.Failed -> handlePlaybackFailure(event)
                }
            }
        }
        // Successful audio resets the failure streak (Completed alone is too
        // strict — manual skips never fire Completed, so old failures piled up).
        // A true→false edge also restarts the watchdog grace so natural track
        // ends are not mistaken for a stall before Completed is processed.
        scope.launch {
            var wasPlaying = false
            player.snapshot.collect { snap ->
                if (snap.isPlaying) {
                    consecutivePlayFailures = 0
                    playback.intentionalPause = false
                    wasPlaying = true
                } else if (wasPlaying) {
                    wasPlaying = false
                    playback.playIntentAtMs = nowMs()
                }
            }
        }
        // Watchdog: isPlaying fell without a user/end/cap pause — recover instead of
        // sitting dead. **Never** `play()` at EOS (Android restarts the same song).
        // After the grace window, **advance** (skip a bad/stalled file) rather
        // than reviving the current path. Also nudge Radio lookahead if that
        // background job died so Up Next / loudness keep moving.
        scope.launch {
            while (isActive) {
                delay(1_000)
                // Keep Radio prep alive even if the job completed/cancelled quietly.
                if (playback.isRadioModeValue && playback.radioLookaheadActive() != true) {
                    playback.kickRadioLookaheadPublic()
                }
                val snap = player.snapshot.value
                if (snap.isPlaying || playback.intentionalPause) continue
                val np = _nowPlaying.value ?: continue
                if (queue.isEmpty()) continue
                val pathMatchesNowPlaying = snap.currentPath == null ||
                    pathsReferToSameFile(snap.currentPath, np.path)
                val atEnd = snap.durationMs > 0 &&
                    snap.positionMs >= snap.durationMs - 250L &&
                    pathMatchesNowPlaying
                if (atEnd) {
                    // Completed should have advanced; give it a moment, then go next.
                    if (nowMs() - playback.playIntentAtMs < 1_200L) continue
                    playback.intentionalPause = false
                    playback.playIntentAtMs = nowMs()
                    playback.lastPlayAtMs = nowMs()
                    playback.scheduleAdvancePublic(1, fromUser = false, auto = true)
                    continue
                }
                if (!pathMatchesNowPlaying) continue
                val sinceIntent = nowMs() - playback.playIntentAtMs
                val sinceLoad = nowMs() - playback.lastPlayAtMs
                if (snap.durationMs <= 0) {
                    // Still preparing (or prepare hung). Wait longer than the
                    // stall grace before skipping — cold files can be slow.
                    if (sinceLoad < WATCHDOG_PREPARE_MS) continue
                    emit("Playback prepare stuck — skipping to next track")
                    playback.intentionalPause = false
                    playback.playIntentAtMs = nowMs()
                    playback.lastPlayAtMs = nowMs()
                    playback.scheduleAdvancePublic(1, fromUser = false, auto = true)
                    continue
                }
                // Prepared but not playing and not at EOS → stalled/bad file.
                if (sinceIntent < WATCHDOG_GRACE_MS) continue
                emit("Playback problem — skipping to next track")
                playback.intentionalPause = false
                playback.playIntentAtMs = nowMs()
                playback.lastPlayAtMs = nowMs()
                playback.scheduleAdvancePublic(1, fromUser = false, auto = true)
            }
        }
        // Radio prep watchdog: if the job died, start it again. If it claims to
        // analyse but made no progress for RADIO_STALL_MS, cancel + restart
        // (skip-set keeps broken paths from blocking the window).
        scope.launch {
            while (isActive) {
                delay(RADIO_WATCHDOG_MS)
                if (!playback.isRadioModeValue || !supportsLoudnessBalance()) continue
                val jobAlive = playback.radioLookaheadActive() == true
                val analysing = playback.radioLoudnessStatusValue?.startsWith("Analysing") == true
                val stalled = jobAlive && analysing &&
                    radioIsStalled(playback.radioLastProgressAtMsValue, nowMs())
                when {
                    !jobAlive -> playback.kickRadioLookaheadPublic()
                    stalled -> {
                        playback.radioLookaheadJobCancel()
                        playback.radioLookaheadJobCancel()
                        playback.kickRadioLookaheadPublic()
                    }
                }
            }
        }
        // Custom threshold / correction changes must hit the *current* track
        // without requiring a restart — playAt alone would leave a stale limiter.
        scope.launch {
            loudnessStore.revision.collect {
                val path = _nowPlaying.value?.path ?: return@collect
                applyLoudnessToPlayer(path)
            }
        }
        // Keep OS media controls (lock screen / notification) in step.
        scope.launch {
            combine(_nowPlaying, player.snapshot, playback.isRadioMode) { np, snap, radio ->
                SystemMediaState(
                    title = np?.title ?: "",
                    artist = np?.artist ?: "",
                    isPlaying = snap.isPlaying,
                    positionMs = snap.positionMs,
                    durationMs = snap.durationMs,
                    radioMode = radio && playback.activePlaylistIdValue == null,
                )
            }.distinctUntilChanged().collect { systemMediaControls.update(it) }
        }
        // Desktop MPRIS on/off from Settings (logic lives in SystemMediaControls/MprisService).
        scope.launch {
            settings.map { it.mprisEnabled }.distinctUntilChanged().collect { on ->
                systemMediaControls.setMprisActive(on)
            }
        }
        // Periodic resume snapshot while playing (position + index).
        scope.launch {
            while (true) {
                delay(4_000)
                if (player.snapshot.value.isPlaying) playback.persistPlaybackProgressPublic()
            }
        }
        // Cover backdrop + waveform for the loaded track (metadata is kicked from
        // playAt after player.load — shard lookup, not a full-file parse).
        scope.launch {
            nowPlaying
                .map { it?.path }
                .distinctUntilChanged()
                .collect { path ->
                    reloadCoverArt(path)
                    ensureWaveform(path)
                }
        }
        // Heavy JSON (library / playlists / pins) loads after the first frame
        // so cold start is not blocked on multi-hundred-KB parses.
        bootstrapStores()
        // Apply the persisted volume to the fresh player instance.
        player.setVolume(_volume.value)
    }

    /**
     * Load library, playlists, quarantine, and pins on [Dispatchers.IO], then
     * publish them. **Never uses Dispatchers.Main** (desktop has none — the
     * loading screen would hang forever). StateFlow writes are thread-safe.
     * First-run scan / Music-dir rematch run after the UI is marked ready.
     */
    private fun bootstrapStores() {
        scope.launch(Dispatchers.IO) {
            try {
                val hadIndex = repository.hasLibraryIndex()
                val quarantined: List<com.slotify.app.data.QuarantinedFile> =
                    repository.loadQuarantine()
                val loaded: List<LocalTrack> = repository.loadLibrary()
                val qPaths: Set<String> = quarantined.map { file -> file.path }.toSet()
                val library = loaded.filterNot { track -> track.filePath in qPaths }

                val fromApp: List<AppPlaylist> = repository.loadPlaylists()
                var fromMusicDir = false
                val playlists: List<AppPlaylist> = if (fromApp.isNotEmpty()) {
                    fromApp
                } else {
                    val fromMusic: List<AppPlaylist>? = repository.loadPlaylistsFromMusicDir()
                    fromMusicDir = fromMusic != null && fromMusic.isNotEmpty()
                    if (fromMusicDir && fromMusic != null) {
                        runCatching { repository.savePlaylists(fromMusic) }
                    }
                    fromMusic ?: emptyList()
                }

                val appPins = repository.loadManualLinks()
                val portablePins =
                    runCatching { repository.loadManualLinksFromMusicDir() }.getOrNull()
                val manual = if (portablePins == null || portablePins.byPlaylist.isEmpty()) {
                    appPins
                } else {
                    appPins.mergedWith(portablePins)
                }

                val store = repository.loadPlayback()
                val metaplays = repository.loadMetaplaylists()
                // Parse loudness.json once off Main — first row chip / applyLoudness
                // used to parse hundreds of KB on the UI thread (Library ANR).
                runCatching { loudnessStore.load() }

                quarantine = Quarantine(quarantined)
                _library.value = library
                _playlists.value = playlists
                metaplayManager.load(metaplays)
                playlistsFromMusicDir = fromMusicDir
                _manualLinks.value = manual
                playback.adoptPlaybackStore(store)
                // Unblock the loading screen BEFORE any scan/match work.
                _storesReady.value = true

                // Fold historical remote/panel keys into canonical path keys
                // (one durable row per matched file; old keys deleted).
                upgradeMetadataKeysNow()

                // First run with no index: scan. Music-dir playlists: rematch off the UI thread.
                if (!hadIndex && _settings.value.libraryRoots.isNotEmpty()) {
                    scanLibrary()
                } else if (fromMusicDir && library.isNotEmpty() && playlists.isNotEmpty()) {
                    rematchAll()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _storesReady.value = true
                throw e
            } catch (_: Exception) {
                // Never leave the shell stuck on the loading screen.
                _storesReady.value = true
            }
        }
    }

    // ── Navigation ──

    fun selectTab(tab: Tab) {
        val ui = _ui.value
        _ui.value = when {
            // Re-tapping Playlists while already in Playlists = go up to the list.
            // metaPlayOpen stays as-is (user: persist until app close or explicit toggle).
            tab == Tab.PLAYLISTS && ui.tab == Tab.PLAYLISTS ->
                ui.copy(detailPlaylistId = null, detailMetaplayId = null)
            // Keep the open playlist / MetaPlay body across Settings/Library.
            else -> ui.copy(tab = tab)
        }
    }

    fun openPlaylist(id: String) {
        _ui.value = _ui.value.copy(
            tab = Tab.PLAYLISTS,
            detailPlaylistId = id,
            detailMetaplayId = null,
        )
    }

    fun closePlaylistDetail() {
        _ui.value = _ui.value.copy(detailPlaylistId = null)
    }

    fun setMetaPlayOpen(open: Boolean) {
        _ui.value = _ui.value.copy(metaPlayOpen = open)
    }

    fun openMetaplayDetail(id: String) {
        _ui.value = _ui.value.copy(
            tab = Tab.PLAYLISTS,
            detailMetaplayId = id,
            detailPlaylistId = null,
            metaPlayOpen = true,
        )
    }

    fun closeMetaplayDetail() {
        _ui.value = _ui.value.copy(detailMetaplayId = null)
    }

    // ── Settings ──

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        // Base the transform on the CURRENT ON-DISK state, not this process's
        // (possibly stale) in-memory snapshot — otherwise an out-of-band file
        // edit (e.g. a client ID provisioned externally) is clobbered by the
        // next unrelated save such as a volume drag.
        val next = transform(repository.loadSettings())
        _settings.value = next
        scope.launch { repository.saveSettings(next) }
    }

    // ── YouTube cookies.txt (NOT Spotify browser sp_dc) ──
    // Slice ownership: YoutubeFetchCoordinator (S7a). AppState keeps the
    // public API and the same StateFlow instance.

    private val youtubeFetch = YoutubeFetchCoordinator(
        scope = scope,
        youtube = youtube,
        settings = { _settings.value },
        updateSettings = { transform -> updateSettings(transform) },
        emit = { emit(it) },
        host = YoutubeFetchCoordinator.Host(
            readTrack = { path ->
                withContext(Dispatchers.IO) { scanner.readTrack(path) }
            },
            indexIfNew = { track ->
                withContext(Dispatchers.IO) {
                    fingerprintsStore.ensure(track.filePath, TrackTags.from(track))
                }
                if (_library.value.none { it.filePath == track.filePath }) {
                    _library.value = _library.value + track
                    withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
                }
            },
            pinAndRematch = { playlistId, remote, filePath ->
                if (remote != null && filePath != null) {
                    // Pin this download to the requesting row — fuzzy match often
                    // fails on YouTube titles/artists.
                    _manualLinks.value = _manualLinks.value.put(
                        playlistId,
                        Matcher.trackKey(remote),
                        filePath,
                    )
                    withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
                    // A fresh download is the manual replacement — release the
                    // corrupt-reset hold and rehabilitate a quarantined path.
                    clearManualHold(playlistId, Matcher.trackKey(remote))
                    if (quarantine.contains(filePath)) {
                        quarantine.remove(filePath)
                        withContext(Dispatchers.IO) { repository.saveQuarantine(quarantine.all) }
                    }
                }
                matchPlaylist(playlistId)
            },
            afterDownload = { filePath, remote ->
                // After pin + rematch so the playlist's resolved rows include this
                // path when the analysis recomputes the playlist mean.
                if (supportsLoudnessBalance() && loudnessStore.track(filePath) == null) {
                    analyseLoudnessAsync(filePath)
                }
                // Replacement/heal download: fill the canonical path key + sidecar —
                // the info panel would otherwise be the only fetch path.
                if (remote != null) {
                    val bootstrap = Matcher.trackKey(remote)
                    val title = remote.name
                    val artist = remote.artistNames
                    val album = remote.albumName
                    val isrc = remote.isrc ?: ""
                    scope.launch {
                        val storageKey = canonicalTrackKey(filePath)
                        val meta = musicMeta.enrichTrack(
                            trackKey = storageKey,
                            title = title,
                            artist = artist,
                            album = album,
                            isrc = isrc,
                        )
                        // Fold any pre-match bootstrap row into the path key.
                        if (meta != null) {
                            supersedeBootstrapKey(filePath, bootstrap)
                        }
                    }
                }
            },
            isRowMatched = { playlistId, remote ->
                _playlists.value.firstOrNull { it.id == playlistId }?.resolvedTracks?.any { row ->
                    (remote == null || Matcher.trackKey(row.remote) == Matcher.trackKey(remote)) &&
                        row.isMatched
                } == true
            },
            unmatchedRemotes = { playlistId ->
                _playlists.value.firstOrNull { it.id == playlistId }
                    ?.resolvedTracks
                    ?.filter { !it.isMatched }
                    ?.map { it.remote }
            },
            getPlaylist = { id -> _playlists.value.find { it.id == id } },
            appendUnmatchedRow = { playlistId, rt -> appendPlaylistRow(playlistId, rt) },
        ),
    )

    /** YouTube fetch progress (download %, indexing…) for the Find dialog. */
    val youtubeStatus: StateFlow<String?> = youtubeFetch.status
    /** True while a YouTube batch / playlist import is walking. */
    val youtubeBatchRunning: StateFlow<Boolean> = youtubeFetch.batchRunning
    /** Search hits waiting to be added to the open playlist. */
    val youtubeAddResults: StateFlow<List<YoutubeSearchResult>> = youtubeFetch.addResults
    /** Settings status line — never cookie contents. */
    val youtubeCookiesStatus: StateFlow<String> = youtubeFetch.cookiesStatus

    /** SAF/desktop pick → private copy. Replaces any previous cookies file. */
    fun importYoutubeCookiesFromPicker() = youtubeFetch.importCookiesFromPicker()

    /** Delete the private cookies copy (yt-dlp then runs unauthenticated). */
    fun clearYoutubeCookiesFromSettings() = youtubeFetch.clearCookies()

    /** Absolute private path for yt-dlp `cookiefile` (null = unauthenticated). */
    fun youtubeCookiesPathForYtDlp(): String? = youtubeFetch.cookiesPathForYtDlp()

    // ── Spotify fetch slice (T63.1) ──
    // Slice ownership: SpotifyFetchCoordinator. AppState keeps the public
    // API, importStatus, and the same StateFlow instances.

    private val spotifyFetch = SpotifyFetchCoordinator(
        scope = scope,
        emit = { emit(it) },
        host = SpotifyFetchCoordinator.Host(
            setImportStatus = { line -> _importStatus.value = line },
            adoptUrlPlaylist = { playlist, progress ->
                _playlists.value = mergePlaylists(_playlists.value, listOf(playlist))
                // Pull portable pins for this id (if exported to Music/Slotify)
                // before rematch — search import alone is fuzzy-only.
                mergePortablePinsForPlaylist(playlist.id)
                repository.savePlaylists(_playlists.value)
                progress(
                    "Imported \"${playlist.name}\" " +
                        "(${playlist.remote.tracks.size} tracks); matching…",
                )
                matchPlaylist(playlist.id)
                val after = _playlists.value.firstOrNull { it.id == playlist.id } ?: playlist
                val matched = after.resolvedTracks.count { it.match != null }
                progress(
                    "Imported \"${after.name}\" " +
                        "($matched/${after.resolvedTracks.size} matched)",
                )
                emit("Imported \"${after.name}\"")
                openPlaylist(playlist.id)
            },
        ),
    )

    /** Public Spotify playlist hits for the current search query. */
    val playlistSearchResults: StateFlow<List<PublicPlaylistHit>> =
        spotifyFetch.playlistSearchResults
    val playlistSearchStatus: StateFlow<String?> = spotifyFetch.playlistSearchStatus
    val playlistSearchRunning: StateFlow<Boolean> = spotifyFetch.playlistSearchRunning

    // ── Library (scan slice owned by [libraryScan]; T2.2) ──

    private val libraryScan = LibraryScanService(
        scope = scope,
        host = LibraryScanService.Host(
            libraryRoots = { _settings.value.libraryRoots },
            currentLibrary = { _library.value },
            replaceLibrary = { list -> _library.value = list },
            shouldSkipPath = { path -> quarantine.shouldSkip(path) },
            quarantineChanged = {
                scope.launch {
                    withContext(Dispatchers.IO) { repository.saveQuarantine(quarantine.all) }
                }
            },
            scanFiles = { roots, progress -> scanner.scan(roots, progress) },
            saveLibrary = { list -> repository.saveLibrary(list) },
            importSidecars = { tracks, progress ->
                withContext(Dispatchers.IO) {
                    LibraryScanService.importSidecarsImpl(metadataStore, tracks, progress)
                }
            },
            fingerprintAll = { tracks, progress ->
                withContext(Dispatchers.IO) {
                    LibraryScanService.fingerprintAllImpl(fingerprintsStore, tracks, progress)
                }
            },
            rematchAll = { rematchAll() },
            playlistsNotEmpty = { _playlists.value.isNotEmpty() },
            setTransientStatus = { msg, ttl -> setTransientScanStatus(msg, ttl) },
            setStatus = { line -> _scanStatus.value = line },
        ),
    )

    fun scanLibrary(rootsOverride: List<String>? = null) =
        libraryScan.scanLibrary(rootsOverride)

    fun scanPickedFolder() = libraryScan.scanPickedFolder()

    // ── YouTube fetch (unmatched tracks → local file) ──
    // Directory/staging helpers live on [youtubeFetch] (S7a). Public
    // wrappers keep the existing AppState API for Settings / downloadIndexAndPin.

    /**
     * Music folder from Settings (`libraryRoots` first entry), e.g. `/sdcard/Music`
     * on the phone. Falls back to the platform default root.
     */
    fun musicRootFromSettings(): String = youtubeFetch.musicRootFromSettings()

    /**
     * Where finished Slotify downloads land: Settings → Download folder when
     * set, else the managed Slotify music dir. Blank settings path falls back.
     */
    fun downloadTargetDir(): String = youtubeFetch.downloadTargetDir()

    fun youtubeDownloadDir(): String = youtubeFetch.youtubeDownloadDir()

    fun fetchYoutube(
        result: YoutubeSearchResult,
        playlistId: String?,
        remoteTrack: RemoteTrack? = null,
    ) = youtubeFetch.fetchYoutube(result, playlistId, remoteTrack)

    fun batchFetchYoutube(
        playlistId: String,
        minScore: Double = _settings.value.youtubeBatchMinScore,
    ) = youtubeFetch.batchFetchYoutube(playlistId, minScore)

    fun stopBatchYoutube() = youtubeFetch.stopBatchYoutube()

    fun clearYoutubeStatusIfIdle() = youtubeFetch.clearStatusIfIdle()

    fun searchYoutubeForPlaylistAdd(query: String) = youtubeFetch.searchForPlaylistAdd(query)

    fun clearYoutubeAddResults() = youtubeFetch.clearAddResults()

    fun addYoutubeResultToPlaylist(playlistId: String, result: YoutubeSearchResult) =
        youtubeFetch.addResultToPlaylist(playlistId, result)

    fun importYoutubePlaylistInto(playlistId: String, url: String) =
        youtubeFetch.importPlaylistInto(playlistId, url)

    /** Append an unmatched row built from a YouTube result (no file yet). */
    private fun appendPlaylistRow(playlistId: String, rt: RemoteTrack) {
        _playlists.value = _playlists.value.map { p ->
            if (p.id != playlistId) p else p.copy(
                remote = p.remote.copy(
                    tracks = p.remote.tracks + rt,
                    trackCount = p.remote.tracks.size + 1,
                ),
                resolvedTracks = p.resolvedTracks + ResolvedPlaylistTrack(rt, null),
            )
        }
        scope.launch {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
        }
    }

    // ── Spotify (façades over SpotifyFetchCoordinator) ──
    // Public search + embed URL import only — Web API connect was removed.

    fun searchPublicPlaylists(query: String) = spotifyFetch.searchPublicPlaylists(query)

    fun clearPlaylistSearch() = spotifyFetch.clearPlaylistSearch()

    fun importFromSpotifyUrl(url: String) = spotifyFetch.importFromUrl(url)

    /**
     * Merge pins for [playlistId] from `Music/Slotify/manual_links.json`
     * (paths remapped for this device) into app pin storage.
     */
    private suspend fun mergePortablePinsForPlaylist(playlistId: String) {
        val portable = withContext(Dispatchers.IO) {
            runCatching { repository.loadManualLinksFromMusicDir() }.getOrNull()
        } ?: return
        val pins = portable.linksFor(playlistId)
        if (pins.isEmpty()) return
        var next = _manualLinks.value
        for ((key, path) in pins) {
            next = next.put(playlistId, key, path)
        }
        _manualLinks.value = next
        withContext(Dispatchers.IO) { repository.saveManualLinks(next) }
    }

    /**
     * Import playlist JSON from a file path or SAF `content://` URI.
     * Accepts full `List<AppPlaylist>` export and loose single-playlist JSON.
     */
    fun importFromJsonFile(path: String) {
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                com.slotify.app.data.readExternalTextOrNull(path)
            }
            if (content == null) {
                emit(
                    "Cannot read: $path — on Android, non-media files under " +
                        "/sdcard need the Pick file button (system picker), not a raw path.",
                )
                return@launch
            }
            runCatching { repository.parsePlaylistJsonFile(content) }
                .onSuccess { incoming ->
                    if (incoming.isEmpty()) {
                        emit("No playlists found in file")
                        return@onSuccess
                    }
                    _playlists.value = mergePlaylists(_playlists.value, incoming)
                    withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
                    incoming.forEach { matchPlaylist(it.id) }
                    emit(
                        if (incoming.size == 1) {
                            "Imported \"${incoming[0].name}\" " +
                                "(${incoming[0].remote.tracks.size} tracks)"
                        } else {
                            "Imported ${incoming.size} playlists from file"
                        },
                    )
                    if (incoming.size == 1) openPlaylist(incoming[0].id)
                }
                .onFailure { e ->
                    emit("Not a valid playlist JSON: ${e.message}")
                }
        }
    }

    /**
     * System file picker → import. Works on Android (SAF content URI) and
     * desktop (absolute path). Preferred over typing a /sdcard path.
     */
    fun pickAndImportPlaylistJson() {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { com.slotify.app.platform.pickPlaylistJsonFile() }.getOrNull()
            }
            if (picked.isNullOrBlank()) {
                emit("No file selected")
                return@launch
            }
            importFromJsonFile(picked)
        }
    }

    /**
     * Import a playlist JSON by filename (or absolute path / content URI).
     * Relative names resolve under the Music root first (e.g. `/sdcard/Music`).
     */
    fun importPlaylistJsonByName(fileName: String) {
        val name = fileName.trim()
        if (name.isEmpty()) {
            emit("Enter a JSON filename, full path, or use Pick file")
            return
        }
        if (name.startsWith("content://")) {
            importFromJsonFile(name)
            return
        }
        val candidates = buildList {
            if (name.startsWith("/") || name.contains(":\\")) {
                add(name)
                // Common Android alias if user typed /storage/emulated/0/…
                if (name.startsWith("/storage/emulated/0/")) {
                    add("/sdcard/" + name.removePrefix("/storage/emulated/0/"))
                }
                if (name.startsWith("/sdcard/")) {
                    add("/storage/emulated/0/" + name.removePrefix("/sdcard/"))
                }
            } else {
                com.slotify.app.data.portableJsonSearchDirs().forEach { dir ->
                    add(dir.trimEnd('/') + "/" + name)
                }
                val home = System.getProperty("user.home") ?: ""
                if (home.isNotBlank()) add(home.trimEnd('/') + "/" + name)
            }
        }
        val diagnostics = candidates.joinToString("\n") { p ->
            val f = java.io.File(p)
            val exists = runCatching { f.exists() }.getOrDefault(false)
            val isFile = runCatching { f.isFile }.getOrDefault(false)
            val canRead = runCatching { f.canRead() }.getOrDefault(false)
            "$p (exists=$exists file=$isFile read=$canRead)"
        }
        val resolved = candidates.firstOrNull { p ->
            runCatching { java.io.File(p).isFile && java.io.File(p).canRead() }.getOrDefault(false)
        }
        if (resolved == null) {
            emit(
                "Cannot open file. Android scoped storage often blocks raw /sdcard paths " +
                    "for .json — use Pick file instead.\n$diagnostics",
            )
            return
        }
        importFromJsonFile(resolved)
    }

    /**
     * Re-read portable `playlists.json` (Music root first, then Slotify) and
     * merge into the app — used after copying files to a phone.
     */
    /**
     * Import a single-playlist backup zip (T18.6): parse playlist.json,
     * restore track extras (metadata / fingerprints / loudness / sidecar art),
     * copy the zip's audio entries into the music root, then rematch — rows
     * rebind to the copied files by content fingerprint and extras re-apply
     * to the rebound paths.
     */
    fun importPlaylistZip(path: String) {
        scope.launch {
            _zipImportStatus.value = "Reading playlist zip…"
            val backup = withContext(Dispatchers.IO) { readPlaylistBackup(path) }
            if (backup == null) {
                // Android SAF returns content:// — ZipFile used to reject it.
                val kind = if (path.startsWith("content://")) "SAF document" else "file"
                val fail = "Not a Slotify playlist zip ($kind; could not read playlist.json)"
                _zipImportStatus.value = fail
                emit(fail)
                return@launch
            }
            val playlist = backup.playlist
            val trackCount = playlist.resolvedTracks.size
            // Confirmation as soon as playlist.json parses — then stage lines.
            _zipImportStatus.value =
                "Accepted Slotify playlist zip — “${playlist.name}” ($trackCount tracks) · restoring metadata…"
            withContext(Dispatchers.IO) {
                backup.trackExtras.values.forEach { extra ->
                    extra.metadata?.let { m ->
                        // Preserve backup timestamps; dual-store when path is known.
                        metaWriter.write(
                            audioPath = extra.sourcePath.ifBlank { null },
                            meta = m,
                            keys = listOf(m.trackKey),
                            preserveStamp = true,
                        )
                    }
                }
                // Seed fingerprint identity for files still at their export path.
                backup.trackExtras.values.forEach { extra ->
                    val fp = extra.fingerprint ?: return@forEach
                    if (extra.sourcePath.isEmpty()) return@forEach
                    if (!java.io.File(extra.sourcePath).isFile) return@forEach
                    runCatching {
                        fingerprintsStore.put(extra.sourcePath, fp, extra.tags ?: TrackTags())
                    }
                }
            }
            backup.playlistLoudness?.let { profile ->
                loudnessStore.putPlaylist(
                    playlist.id,
                    profile.meanLufs,
                    profile.analysedCount,
                    profile.totalMembers,
                )
            }
            var copied = 0
            val root = _settings.value.libraryRoots.firstOrNull()
            val hasAudioEntries = runCatching {
                java.util.zip.ZipInputStream(
                    openExternalInputStream(path) ?: return@runCatching false,
                ).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        if (!e.isDirectory && e.name.startsWith("files/")) return@use true
                        e = zip.nextEntry
                    }
                    false
                }
            }.getOrDefault(false)
            if (root != null && hasAudioEntries) {
                _zipImportStatus.value = "Copying audio files…"
                val extracted = withContext(Dispatchers.IO) {
                    runCatching { extractBackupFiles(path, java.io.File(root)) }
                        .getOrDefault(emptyList())
                }
                copied = extracted.size
                if (extracted.isNotEmpty()) {
                    _zipImportStatus.value = "Indexing $copied file(s)…"
                    withContext(Dispatchers.IO) {
                        extracted.forEach { p ->
                            val t = runCatching { scanner.readTrack(p) }.getOrNull()
                            fingerprintsStore.ensure(p, t?.let { TrackTags.from(it) })
                        }
                    }
                }
            }
            _zipImportStatus.value = "Matching tracks…"
            _playlists.value = mergePlaylists(_playlists.value, listOf(playlist))
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            matchPlaylist(playlist.id)
            _zipImportStatus.value = "Applying art and loudness…"
            // Rebind may have moved rows to new paths — re-apply identity + art.
            withContext(Dispatchers.IO) {
                val matched = _playlists.value.find { it.id == playlist.id } ?: return@withContext
                matched.resolvedTracks.forEach { row ->
                    val key = Matcher.trackKey(row.remote)
                    val extra = backup.trackExtras[key] ?: return@forEach
                    val audioPath = row.match?.local?.filePath ?: return@forEach
                    if (!java.io.File(audioPath).isFile) return@forEach
                    applyPlaylistTrackExtraIdentity(
                        audioPath,
                        extra,
                        fingerprintsStore,
                        loudnessStore,
                    )
                    applyPlaylistTrackExtraArtwork(audioPath, extra)
                }
            }
            val suffix = if (copied > 0) " · $copied file(s) copied" else ""
            val done = "Imported “${playlist.name}” ($trackCount tracks)$suffix"
            _zipImportStatus.value = done
            emit(done)
            openPlaylist(playlist.id)
        }
    }

    /** System picker → import a playlist backup zip. */
    fun pickAndImportPlaylistZip() {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { com.slotify.app.platform.pickPlaylistZipFile() }.getOrNull()
            }
            if (picked.isNullOrBlank()) {
                emit("No file selected")
                return@launch
            }
            importPlaylistZip(picked)
        }
    }

    fun importPlaylistsFromMusicDir() {
        scope.launch {
            val incoming = withContext(Dispatchers.IO) {
                repository.loadPlaylistsFromMusicDir()
            }
            if (incoming.isNullOrEmpty()) {
                emit(
                    "No playlists.json in " +
                        com.slotify.app.data.portableJsonSearchDirs().joinToString(),
                )
                return@launch
            }
            // Refresh all portable pins (remapped) before rematch.
            val portablePins = withContext(Dispatchers.IO) {
                runCatching { repository.loadManualLinksFromMusicDir() }.getOrNull()
            }
            if (portablePins != null && portablePins.byPlaylist.isNotEmpty()) {
                _manualLinks.value = _manualLinks.value.mergedWith(portablePins)
                withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
            }
            _playlists.value = mergePlaylists(_playlists.value, incoming)
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            _scanStatus.value = "Imported ${incoming.size} playlist(s); matching…"
            rematchAll()
            _scanStatus.value = "Imported ${incoming.size} playlist(s)"
            emit("Imported ${incoming.size} playlist(s)")
        }
    }

    /** Copy current playlists + pins to the chosen export folder (Music root by default). */
    fun exportPlaylistsToMusicDir() {
        scope.launch {
            val count = _playlists.value.size
            if (count == 0) {
                emit("No playlists to export")
                return@launch
            }
            val exportDir = playlistExportDir()
            withContext(Dispatchers.IO) {
                runCatching {
                    repository.savePlaylistsToMusicDir(_playlists.value, exportDir)
                    repository.saveManualLinksToMusicDir(_manualLinks.value, exportDir)
                }
            }.onSuccess {
                emit("Exported $count playlist(s) + match pins to $exportDir")
                _importStatus.value = "Exported $count playlist(s) + manual_links.json → $exportDir"
            }.onFailure { e ->
                emit("Export failed: ${e.message}")
            }
        }
    }

    /** Write a single-playlist backup zip into the export folder (T18.5). */
    fun exportPlaylistZip(playlistId: String, withFiles: Boolean) {
        scope.launch {
            val playlist = _playlists.value.find { it.id == playlistId }
            if (playlist == null) {
                _zipExportStatus.value = "Playlist not found"
                emit("Playlist not found")
                return@launch
            }
            val exportDir = playlistExportDir()
            val stamp = runCatching {
                java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                    .format(java.util.Date())
            }.getOrDefault("backup")
            val dest = java.io.File(
                exportDir,
                "Slotify-${sanitizeBackupName(playlist.name)}-$stamp.zip",
            )
            _zipExportStatus.value = "Compiling “${playlist.name}”…"
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    writePlaylistBackupZip(
                        buildPlaylistBackup(playlist),
                        dest,
                        withFiles,
                    )
                }
            }
            written.onSuccess { file ->
                val kb = file.length() / 1024
                val done = "Exported “${playlist.name}” → ${file.name} (${kb} KB)"
                _zipExportStatus.value = done
                emit(done)
            }.onFailure { e ->
                val fail = "Zip export failed: ${e.message}"
                _zipExportStatus.value = fail
                emit(fail)
            }
        }
    }

    /**
     * Snapshot a playlist for zip export: row fingerprints attached for rebind,
     * plus per-track metadata, sidecar/cover art, fingerprint entries, and
     * loudness (dynamic) analysis under [PlaylistBackup.trackExtras].
     */
    private fun buildPlaylistBackup(playlist: AppPlaylist): PlaylistBackup {
        val rows = withRowFingerprints(playlist.resolvedTracks)
        val extras = LinkedHashMap<String, PlaylistTrackExtra>()
        rows.forEach { row ->
            val key = Matcher.trackKey(row.remote)
            val path = row.match?.local?.filePath
            // Prefer the durable path row; fall back to bootstrap remote key.
            val meta = path?.let { metadataStore.get(canonicalTrackKey(it)) }
                ?: metadataStore.get(key)
            val fpEntry = path?.let { runCatching { fingerprintsStore.entry(it) }.getOrNull() }
            val fingerprint = row.fingerprint ?: fpEntry?.fingerprint
            val loudness = path?.let { runCatching { loudnessStore.track(it) }.getOrNull() }
            val sidecarSong = path?.let { p ->
                val file = java.io.File(p)
                file.parentFile?.let { dir ->
                    runCatching { readDirectorySidecar(dir)?.songs?.get(file.name) }.getOrNull()
                }
            }
            val coverB64 = path?.let { p ->
                runCatching { readArtworkCache(p) }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.let { bytes -> java.util.Base64.getEncoder().encodeToString(bytes) }
            }
            if (meta == null && fingerprint == null && loudness == null &&
                sidecarSong == null && coverB64 == null
            ) {
                return@forEach
            }
            extras[key] = PlaylistTrackExtra(
                trackKey = key,
                sourcePath = path ?: "",
                metadata = meta,
                fingerprint = fingerprint,
                tags = fpEntry?.tags,
                loudness = loudness,
                sidecarSong = sidecarSong,
                coverJpegBase64 = coverB64,
            )
        }
        return PlaylistBackup(
            exportedAtEpochMs = nowEpochMs(),
            playlist = playlist.copy(resolvedTracks = rows),
            trackExtras = extras,
            playlistLoudness = runCatching { loudnessStore.playlist(playlist.id) }.getOrNull(),
        )
    }

    /** Effective Export-playlists folder (settings override or portable default). */
    fun playlistExportDir(): String =
        _settings.value.playlistExportDir.trim().trimEnd('/')
            .ifBlank { com.slotify.app.data.portableJsonExportDir() }

    /** Open a folder picker and persist the chosen export directory. */
    fun choosePlaylistExportDir() {
        scope.launch {
            val initial = playlistExportDir()
            val path = withContext(Dispatchers.IO) {
                runCatching { pickDirectory(initial) }.getOrNull()
            }
            if (path.isNullOrBlank()) return@launch
            val cleaned = path.trim().trimEnd('/')
            if (cleaned.isEmpty()) return@launch
            updateSettings { it.copy(playlistExportDir = cleaned) }
            emit("Export folder: $cleaned")
        }
    }

    fun deletePlaylist(id: String) {
        // Hard remove (used by empty-trash internals). List UI uses mark → trash.
        _playlists.value = _playlists.value.filterNot { it.id == id }
        repository.savePlaylists(_playlists.value)
        if (_ui.value.detailPlaylistId == id) closePlaylistDetail()
        if (playback.activePlaylistIdValue == id) {
            playback.persistPlaybackProgressPublic()
            playback.intentionalPause = true
            player.pause()
            playback.activePlaylistIdValue = null
        }
    }

    /** Toggle soft-delete flag on a playlist row in the list view. */
    fun togglePlaylistMarkForDelete(id: String) {
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id == id) pl.copy(markedForDelete = !pl.markedForDelete) else pl
        }
        repository.savePlaylists(_playlists.value)
    }

    /**
     * Move every playlist flagged [AppPlaylist.markedForDelete] into the trash
     * (soft delete — restore from Trash until emptied).
     */
    fun deleteMarkedPlaylists() {
        scope.launch {
            val marked = _playlists.value.filter { it.markedForDelete && !it.trashed }
            if (marked.isEmpty()) {
                emit("No playlists marked for delete")
                return@launch
            }
            val ids = marked.map { it.id }.toSet()
            _playlists.value = _playlists.value.map { pl ->
                if (pl.id in ids) pl.copy(trashed = true, markedForDelete = false) else pl
            }
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            if (_ui.value.detailPlaylistId in ids) closePlaylistDetail()
            emit("Moved ${marked.size} playlist(s) to trash")
        }
    }

    fun restorePlaylistFromTrash(id: String) {
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id == id) pl.copy(trashed = false, markedForDelete = false) else pl
        }
        repository.savePlaylists(_playlists.value)
        emit("Restored playlist from trash")
    }

    /**
     * File paths matched only by trashed playlists (still referenced by no
     * active playlist). Safe set to offer for deletion when emptying trash.
     */
    fun trashOnlyAudioPaths(): Set<String> {
        val activePaths = _playlists.value
            .filterNot { it.trashed }
            .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
            .toSet()
        val trashedPaths = _playlists.value
            .filter { it.trashed }
            .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
            .toSet()
        return trashedPaths - activePaths
    }

    /**
     * Permanently remove trashed playlists. When [deleteUniqueAudio] is true,
     * also delete audio files that are **not** referenced by any remaining
     * playlist (and drop them from the library index + manual links).
     */
    fun emptyTrash(deleteUniqueAudio: Boolean = false) {
        scope.launch {
            val trashed = _playlists.value.filter { it.trashed }
            if (trashed.isEmpty()) {
                emit("Trash is empty")
                return@launch
            }
            val orphanPaths = if (deleteUniqueAudio) trashOnlyAudioPaths() else emptySet()
            val trashedIds = trashed.map { it.id }.toSet()
            _playlists.value = _playlists.value.filterNot { it.id in trashedIds }
            // Drop playback progress for removed playlists.
            playback.playbackStore = playback.playbackStore.copy(
                byPlaylist = playback.playbackStore.byPlaylist - trashedIds,
                activePlaylistId = playback.playbackStore.activePlaylistId
                    ?.takeIf { it !in trashedIds },
            )
            withContext(Dispatchers.IO) {
                repository.savePlaylists(_playlists.value)
                repository.savePlayback(playback.playbackStore)
            }
            if (_ui.value.detailPlaylistId in trashedIds) closePlaylistDetail()

            var deletedFiles = 0
            if (deleteUniqueAudio && orphanPaths.isNotEmpty()) {
                // Re-check: path must still be absent from every remaining playlist.
                val stillActive = _playlists.value
                    .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
                    .toSet()
                for (path in orphanPaths) {
                    if (path in stillActive) continue
                    val removedFile = withContext(Dispatchers.IO) {
                        runCatching {
                            val f = java.io.File(path)
                            if (f.isFile) f.delete() else false
                        }.getOrDefault(false)
                    }
                    if (removedFile) deletedFiles++
                    _library.value = _library.value.filterNot { it.filePath == path }
                    _manualLinks.value = _manualLinks.value.let { links ->
                        var next = links
                        for ((plId, pins) in links.byPlaylist) {
                            for ((key, p) in pins) {
                                if (p == path) next = next.remove(plId, key)
                            }
                        }
                        next
                    }
                }
                withContext(Dispatchers.IO) {
                    repository.saveLibrary(_library.value)
                    repository.saveManualLinks(_manualLinks.value)
                }
            }
            emit(
                buildString {
                    append("Emptied trash (${trashed.size} playlist(s))")
                    if (deleteUniqueAudio) append(" · deleted $deletedFiles unique file(s)")
                },
            )
        }
    }

    // ── Matching (owned by [matchService]; T2.3) ──

    private val matchService = MatchService(
        scope = scope,
        host = MatchService.Host(
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            matchThreshold = { _settings.value.matchThreshold },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            readTrack = { path -> scanner.readTrack(path) },
            fingerprints = fingerprintsStore,
            repository = repository,
            upgradeMetadataKeys = { upgradeMetadataKeysNow() },
        ),
    )

    fun rematchPlaylist(id: String) = matchService.rematchPlaylist(id)

    private suspend fun rematchAll() = matchService.rematchAll()

    private suspend fun matchPlaylist(id: String) = matchService.matchPlaylist(id)

    private fun withRowFingerprints(
        rows: List<ResolvedPlaylistTrack>,
        prior: Map<String, com.slotify.app.data.TrackFingerprint> = emptyMap(),
    ) = matchService.withRowFingerprints(rows, prior)

    // ── Path rebind + heal (T2.6 → PathRebindService) ──

    private val pathRebind = PathRebindService(
        scope = scope,
        host = PathRebindService.Host(
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            repository = repository,
            matchPlaylist = { id -> matchPlaylist(id) },
            emit = { emit(it) },
            moveFingerprintPath = { old, new ->
                runCatching { fingerprintsStore.movePath(old, new) }
            },
            rebindQueuePaths = { old, new ->
                val newResolved = com.slotify.app.data.resolveSymlinkTarget(new)
                queue = queue.map { e ->
                    if (pathsReferToSameFile(e.path, old)) e.copy(path = newResolved) else e
                }
                publishQueue()
                _nowPlaying.value = _nowPlaying.value?.let { np ->
                    if (pathsReferToSameFile(np.path, old)) np.copy(path = newResolved) else np
                }
            },
        ),
    )

    fun healMissingMatches(playlistId: String? = null) =
        pathRebind.healMissingMatches(playlistId)

    private suspend fun rebindAudioPath(oldPath: String, newPath: String) =
        pathRebind.rebindAudioPath(oldPath, newPath)

    /** Cycle a row’s mark: none → SKIP → DELETE → none. */
    fun cyclePlaylistRowMark(playlistId: String, trackKey: String) {
        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        val current = playlist.resolvedTracks
            .find { Matcher.trackKey(it.remote) == trackKey }
            ?.mark
        setPlaylistRowMark(playlistId, trackKey, current.cycleMark())
    }

    /** Cycle a library row's mark by file path; persists the index. */
    fun cycleLibraryRowMark(filePath: String) {
        _library.value = _library.value.map { t ->
            if (t.filePath == filePath) t.copy(mark = t.mark.cycleMark()) else t
        }
        scope.launch {
            withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
        }
    }

    /** Short UI message for controls without a status line (S9 Find current). */
    fun showMessage(text: String) = emit(text)

    /**
     * Write artist/album into the files’ own tags (blank fields left alone),
     * then re-index those paths so Artist/Directory views update immediately.
     * SAF `content://` URIs are skipped — jaudiotagger cannot write them.
     */
    fun applyFileTags(paths: List<String>, artist: String?, album: String?) {
        val cleanArtist = artist?.trim()?.takeIf { it.isNotEmpty() }
        val cleanAlbum = album?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanArtist == null && cleanAlbum == null) {
            showMessage("Enter an artist or album to write")
            return
        }
        val targets = paths.filter { it.isNotBlank() && !it.startsWith("content://") }.distinct()
        if (targets.isEmpty()) {
            showMessage("No writable files to tag")
            return
        }
        scope.launch {
            _scanStatus.value = "Writing tags (${targets.size} file(s))…"
            var ok = 0
            withContext(Dispatchers.IO) {
                for (path in targets) {
                    val wrote = writeAudioMetadata(
                        path = path,
                        title = null,
                        artist = cleanArtist,
                        album = cleanAlbum,
                        isrc = null,
                    )
                    if (wrote) ok++
                }
            }
            val refreshed = withContext(Dispatchers.IO) {
                targets.mapNotNull { p -> runCatching { scanner.readTrack(p) }.getOrNull() }
            }
            if (refreshed.isNotEmpty()) {
                val byPath = refreshed.associateBy { it.filePath }
                _library.value = _library.value.map { t ->
                    byPath[t.filePath]?.let { fresh -> fresh.copy(mark = t.mark) } ?: t
                }
                withContext(Dispatchers.IO) {
                    repository.saveLibrary(_library.value)
                    for (fresh in refreshed) {
                        val tags = TrackTags.from(fresh)
                        val existing = fingerprintsStore.entry(fresh.filePath)
                        if (existing != null) {
                            fingerprintsStore.put(fresh.filePath, existing.fingerprint, tags)
                        } else {
                            fingerprintsStore.ensure(fresh.filePath, tags)
                        }
                    }
                }
            }
            setTransientScanStatus(
                when {
                    ok == targets.size -> "Tagged $ok file(s)"
                    ok == 0 -> "Tag write failed for ${targets.size} file(s)"
                    else -> "Tagged $ok of ${targets.size} file(s)"
                },
            )
        }
    }

    /** Delete every library row marked DELETE: files off disk, rows out of
     *  the index, then rematch playlists against what remains. */
    fun deleteMarkedLibraryFiles() {
        val marked = _library.value.filter { it.mark == RowMark.DELETE }
        if (marked.isEmpty()) {
            showMessage("No library rows marked for deletion")
            return
        }
        scope.launch {
            _scanStatus.value = "Deleting ${marked.size} marked file(s)…"
            var deleted = 0
            var failed = 0
            withContext(Dispatchers.IO) {
                for (t in marked) {
                    if (t.filePath.startsWith("content://")) {
                        failed++ // SAF document URIs need a DocumentsContract delete.
                        continue
                    }
                    val ok = runCatching { java.io.File(t.filePath).delete() }.getOrDefault(false)
                    if (ok) deleted++ else failed++
                }
            }
            val gone = marked.map { it.filePath }.toSet()
            _library.value = _library.value.filterNot { it.filePath in gone }
            withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
            if (_playlists.value.isNotEmpty()) {
                rematchAll()
            }
            setTransientScanStatus(
                when {
                    failed == 0 -> "Deleted $deleted marked file(s)"
                    deleted == 0 -> "Delete failed for $failed file(s) — check storage access"
                    else -> "Deleted $deleted file(s); $failed failed — check storage access"
                },
                ttlMs = 8_000L,
            )
        }
    }

    // ── Fix song names (owned by [fixNamesService]; T2.6) ──

    private val fixNamesService = FixNamesService(
        scope = scope,
        host = FixNamesService.Host(
            library = { _library.value },
            repository = repository,
            librarySnapshot = { _library.value },
            playlistSnapshot = { _playlists.value },
            manualLinksSnapshot = { _manualLinks.value },
            healMissingMatches = { pathRebind.healMissingMatches() },
            rebindAudioPath = { old, new -> pathRebind.rebindAudioPath(old, new) },
            emit = { emit(it) },
        ),
    )

    /** Non-null → the fix-song-names dialog is open with a live walk. */
    val fixNames: StateFlow<FixNamesSession?> = fixNamesService.session

    fun beginFixSongNames() = fixNamesService.begin()

    fun fixNamesRename(editedName: String) = fixNamesService.rename(editedName)

    fun fixNamesSkip() = fixNamesService.skip()

    fun closeFixSongNames() = fixNamesService.close()

    // ── Playback failure / quarantine / file ops (restored T2.6 repair) ──

    private fun handlePlaybackFailure(event: PlayerEvent.Failed) {
        val currentPath = _nowPlaying.value?.path
            ?: queue.getOrNull(queueIndex)?.path
        val eventPath = event.path
        // Stale / mis-attributed error (Android error+load-fail for one file;
        // platform may report the *next* path after we already advanced).
        if (eventPath != null && currentPath != null && !pathsReferToSameFile(eventPath, currentPath)) {
            return
        }
        val healPath = eventPath
        val failedName = _nowPlaying.value?.title
            ?: healPath?.substringAfterLast('/')
            ?: "Track"

        consecutivePlayFailures++
        _messages.tryEmit(event.message)

        // Soft-skip first: drop from queue only (file stays on disk).
        var purgedCurrent = false
        if (healPath != null) {
            purgedCurrent = queueIndex in queue.indices &&
                pathsReferToSameFile(queue[queueIndex].path, healPath)
            dropQueuePaths(healPath)
        }

        // Full quarantine (index + playlist hold) only after a real failure streak.
        if (consecutivePlayFailures >= MAX_CONSECUTIVE_PLAY_FAILURES && healPath != null) {
            playback.intentionalPause = true
            player.pause()
            scope.launch { quarantineFailedPlayback(healPath, failedName) }
            emit("Too many files failed to play — stopped")
            return
        }

        when {
            purgedCurrent && queueIndex in queue.indices -> {
                playback.playAtPublic(queueIndex)
                playback.persistPlaybackProgressPublic()
            }
            purgedCurrent -> {
                playback.intentionalPause = true
                player.pause()
            }
            else -> playback.advancePublic(1, auto = true)
        }
    }

    /** Remove every queue entry for [path] and keep [queueIndex] on the same (or next) track. */
    private fun dropQueuePaths(path: String) {
        if (queue.isEmpty()) return
        val currentKey = queue.getOrNull(queueIndex)?.trackKey
        val removingCurrent = queueIndex in queue.indices &&
            pathsReferToSameFile(queue[queueIndex].path, path)
        val next = queue.filterNot { pathsReferToSameFile(it.path, path) }
        if (next.size == queue.size) return
        queue = next
        queueIndex = when {
            queue.isEmpty() -> -1
            removingCurrent -> queueIndex.coerceIn(0, queue.lastIndex)
            currentKey != null -> queue.indexOfFirst { it.trackKey == currentKey }
                .takeIf { it >= 0 } ?: queueIndex.coerceIn(0, queue.lastIndex)
            else -> queueIndex.coerceIn(0, queue.lastIndex)
        }
        publishQueue()
    }

    private fun nowMs(): Long = nowEpochMs()

    /**
     * Playback failed (corrupt/unreadable file): drop it from the library
     * index and HOLD playlist rows for manual sourcing — **never delete the
     * audio file** (false MediaPlayer errors used to destroy good tracks).
     * Content URIs skip FS work. Called only after the failure streak cap.
     */
    private suspend fun quarantineFailedPlayback(path: String, name: String) {
        val isContentUri = path.startsWith("content://")

        var quarantineChanged = false
        if (!isContentUri && !quarantine.contains(path)) {
            quarantine.add(path)
            quarantineChanged = true
        }
        withContext(Dispatchers.IO) {
            if (quarantineChanged) repository.saveQuarantine(quarantine.all)
            if (!isContentUri) {
                _library.value = _library.value.filterNot { pathsReferToSameFile(it.filePath, path) }
                repository.saveLibrary(_library.value)
                // File stays on disk so Link file / re-download can still see it.
            }
        }

        // Drop every pin that points at the failed file.
        val originalLinks = _manualLinks.value
        var links = originalLinks
        for ((plId, pins) in originalLinks.byPlaylist) {
            for ((key, p) in pins) {
                if (pathsReferToSameFile(p, path)) {
                    links = links.remove(plId, key)
                }
            }
        }

        // Rows matched to the file → unsourced + held for manual sourcing.
        var rowsChanged = false
        _playlists.value = _playlists.value.map { pl ->
            val affected = pl.resolvedTracks.mapNotNull { row ->
                val matched = row.match?.local?.filePath ?: return@mapNotNull null
                if (!pathsReferToSameFile(matched, path)) return@mapNotNull null
                Matcher.trackKey(row.remote)
            }
            if (affected.isEmpty()) pl else {
                rowsChanged = true
                pl.copy(
                    resolvedTracks = pl.resolvedTracks.map { row ->
                        if (Matcher.trackKey(row.remote) in affected) row.copy(match = null) else row
                    },
                    heldTrackKeys = pl.heldTrackKeys + affected,
                )
            }
        }

        if (links != originalLinks) {
            _manualLinks.value = links
            withContext(Dispatchers.IO) { repository.saveManualLinks(links) }
        }
        if (rowsChanged) {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            emit("“$name” couldn't play — reset to To be sourced (file kept)")
        } else if (!isContentUri) {
            emit("“$name” couldn't play — removed from the library index (file kept)")
        }
    }

    /**
     * Delete a damaged audio file; if delete fails (lock/permissions), rename
     * it to `*.corrupt` so the scanner's extension filter never picks it up
     * again. Content URIs are skipped (no direct FS access). Best-effort —
     * quarantine + index removal already ran either way.
     */
    private fun removeDamagedFile(path: String) {
        val f = java.io.File(path)
        if (!f.exists()) return
        runCatching {
            if (f.delete()) return
            val renamed = java.io.File(f.parentFile, f.name + ".corrupt")
            if (renamed.exists()) renamed.delete()
            f.renameTo(renamed)
        }
    }

    /** A pin is manual sourcing — release the corrupt-reset hold for this row. */
    private suspend fun clearManualHold(playlistId: String, trackKey: String) {
        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        if (trackKey !in playlist.heldTrackKeys) return
        _playlists.value = _playlists.value.map {
            if (it.id == playlistId) it.copy(heldTrackKeys = it.heldTrackKeys - trackKey) else it
        }
        withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
    }

    /**
     * Move audio files into [destDir] on disk, then rebind every path-keyed
     * record so playlist pins/matches follow (Folder view → Move).
     * Companion `.cover.jpg` and directory sidecar entries travel with each file.
     * SAF `content://` paths are skipped.
     */
    fun moveTracksToDirectory(filePaths: List<String>, destDir: String) {
        val dest = java.io.File(destDir.trim())
        if (destDir.isBlank()) {
            showMessage("Pick a destination folder")
            return
        }
        val sources = filePaths
            .filter { it.isNotBlank() && !it.startsWith("content://") }
            .distinct()
        if (sources.isEmpty()) {
            showMessage("No movable files")
            return
        }
        scope.launch {
            _scanStatus.value = "Moving ${sources.size} file(s)…"
            var moved = 0
            var skipped = 0
            var failed = 0
            val renames = mutableListOf<Pair<String, String>>()
            withContext(Dispatchers.IO) {
                runCatching {
                    dest.mkdirs()
                    val probe = java.io.File(dest, ".slotify-write-test")
                    probe.writeText("ok")
                    probe.delete()
                }.onFailure {
                    // StateFlow is thread-safe — do not hop to Dispatchers.Main
                    // (absent on desktop).
                    _scanStatus.value = "Move failed — destination not writable"
                    return@withContext
                }
                val destCanonical = runCatching { dest.canonicalPath }.getOrDefault(dest.absolutePath)
                for (oldPath in sources) {
                    val oldFile = java.io.File(oldPath)
                    if (!oldFile.isFile) {
                        failed++
                        continue
                    }
                    val src = runCatching { oldFile.canonicalFile }.getOrDefault(oldFile)
                    val srcParent = runCatching { src.parentFile?.canonicalPath }
                        .getOrNull()
                    if (srcParent == destCanonical) {
                        skipped++
                        continue
                    }
                    val target = java.io.File(dest, src.name)
                    if (target.exists()) {
                        failed++
                        continue
                    }
                    // Companions first so a failed audio rename leaves them behind
                    // rather than orphaned in the destination.
                    val cover = java.io.File(src.parentFile, src.name + ".cover.jpg")
                    if (cover.isFile) {
                        val destCover = java.io.File(dest, cover.name)
                        if (!destCover.exists()) runCatching { cover.renameTo(destCover) }
                    }
                    val songName = src.name
                    val srcDir = src.parentFile
                    if (srcDir != null) {
                        runCatching {
                            val song = readDirectorySidecar(srcDir)?.songs?.get(songName)
                            if (song != null) {
                                putDirectorySidecarSong(dest, songName, song)
                                val current = readDirectorySidecar(srcDir)
                                if (current != null) {
                                    val next = current.copy(songs = current.songs - songName)
                                    if (next.songs.isNotEmpty()) {
                                        writeDirectorySidecar(srcDir, next)
                                    } else {
                                        java.io.File(srcDir, DIRECTORY_SIDECAR_FILE).delete()
                                    }
                                }
                            }
                        }
                    }
                    val ok = runCatching {
                        if (src.renameTo(target)) {
                            true
                        } else {
                            src.copyTo(target, overwrite = false)
                            src.delete()
                            true
                        }
                    }.getOrDefault(false)
                    if (ok) {
                        renames += oldPath to target.absolutePath
                        // Canonical path may differ from the library’s stored path.
                        if (src.absolutePath != oldPath) {
                            renames += src.absolutePath to target.absolutePath
                        }
                        moved++
                    } else {
                        failed++
                    }
                }
            }
            for ((old, new) in renames) {
                rebindAudioPath(old, new)
            }
            setTransientScanStatus(
                when {
                    failed == 0 && skipped == sources.size -> "Files already in that folder"
                    failed == 0 -> "Moved $moved file(s) · playlist links kept"
                    moved == 0 -> "Move failed for $failed file(s)"
                    else -> "Moved $moved file(s); $failed failed"
                },
            )
        }
    }

    /** Create a new playlist containing [track] as an accepted match (S8). */
    fun createPlaylistWithTrack(name: String, track: LocalTrack) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val remoteTrack = localToRemote(track)
        val playlist = AppPlaylist(
            remote = RemotePlaylist(
                id = "local-${nowEpochMs()}",
                name = trimmed,
                trackCount = 1,
                tracks = listOf(remoteTrack),
            ),
            resolvedTracks = withRowFingerprints(
                listOf(
                    ResolvedPlaylistTrack(
                        remoteTrack,
                        TrackMatch(track, confidence = 1.0, isManual = true),
                    ),
                ),
            ),
            importedAtEpochMs = nowEpochMs(),
            source = PlaylistSource.JSON,
        )
        _playlists.value = _playlists.value + playlist
        updateSettings { it.copy(lastAddedPlaylistId = playlist.id) }
        scope.launch {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            emit("Created \"$trimmed\"")
        }
    }

    /** Append [track] to an existing playlist as an accepted match (S8). */
    fun addToPlaylist(playlistId: String, track: LocalTrack) {
        val playlist = _playlists.value.find { it.id == playlistId } ?: return
        if (playlist.resolvedTracks.any { it.match?.local?.filePath == track.filePath }) {
            emit("\"${playlist.name}\" already has this song")
            return
        }
        val remoteTrack = localToRemote(track)
        val newTracks = playlist.remote.tracks + remoteTrack
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id != playlistId) pl else pl.copy(
                remote = pl.remote.copy(tracks = newTracks, trackCount = newTracks.size),
                resolvedTracks = pl.resolvedTracks + withRowFingerprints(
                    listOf(
                        ResolvedPlaylistTrack(
                            remoteTrack,
                            TrackMatch(track, confidence = 1.0, isManual = true),
                        ),
                    ),
                ).single(),
            )
        }
        updateSettings { it.copy(lastAddedPlaylistId = playlistId) }
        scope.launch {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            emit("Added to \"${playlist.name}\"")
        }
    }

    private fun localToRemote(track: LocalTrack) = RemoteTrack(
        name = track.displayTitle,
        artists = listOf(RemoteArtist(name = track.displayArtist)),
        albumName = track.album,
        durationMs = track.durationMs,
    )

    // ── Metaplaylists (MetaPlay) — thin façade over MetaplaylistManager ──

    fun createMetaplay(name: String): String? {
        val id = metaplayManager.create(name, nowEpochMs()) ?: return null
        emit("Created MetaPlay \"${name.trim()}\"")
        return id
    }

    fun addTrackToMetaplay(metaplayId: String, track: LocalTrack) {
        val item = metaplayManager.find(metaplayId) ?: return
        if (!metaplayManager.addTrack(metaplayId, track, nowEpochMs())) {
            emit("\"${item.name}\" already has this track")
            return
        }
        emit("Added to MetaPlay \"${item.name}\"")
    }

    fun addMemberToMetaplay(
        metaplayId: String,
        kind: MetaplayMemberKind,
        ref: String,
        label: String,
        albumArtist: String? = null,
    ) {
        val item = metaplayManager.find(metaplayId) ?: return
        val ok = metaplayManager.addMember(
            metaplayId = metaplayId,
            kind = kind,
            ref = ref,
            label = label,
            albumArtist = albumArtist,
            nowEpochMs = nowEpochMs(),
        )
        if (!ok) {
            emit("\"${item.name}\" already has this member")
            return
        }
        emit("Added \"$label\" to MetaPlay \"${item.name}\"")
    }

    fun cycleMetaplayMode(metaplayId: String) {
        val next = metaplayManager.cycleMode(metaplayId) ?: return
        val active = metaplayManager.activeId.value == metaplayId
        emit(
            if (active) "MetaPlay mode · ${metaplayModeLabel(next)}"
            else "Mode · ${metaplayModeLabel(next)}",
        )
        // Drop Up Next built under the previous mode so fold/linear/shuffle
        // takes effect immediately (not after the old album block drains).
        if (active && queue.isNotEmpty() && queueIndex in 0..queue.lastIndex) {
            val keep = queue.take(queueIndex + 1)
            if (queue.size > keep.size) {
                queue = keep
                publishQueue()
            }
            topUpMetaplay()
        }
    }

    fun metaplayModeLabel(mode: MetaplayMode): String = com.slotify.app.state.metaplayModeLabel(mode)

    /** Thin façade — hierarchy resolve lives in [MetaplaylistManager]. */
    fun metaplayMembersForView(metaplayId: String): List<com.slotify.app.data.MetaplayMemberTracks> =
        metaplayManager.membersForView(metaplayId)

    /** YT hit → local file (if any) → manager track member; else explain. */
    fun addYoutubeResultToMetaplay(metaplayId: String, result: com.slotify.app.youtube.YoutubeSearchResult) {
        val q = result.title.trim().lowercase()
        val local = _library.value.firstOrNull { t ->
            t.mark == null && t.displayTitle.lowercase().let {
                it == q || it.contains(q) || q.contains(it)
            }
        }
        if (local != null) {
            addTrackToMetaplay(metaplayId, local)
        } else {
            emit("No local file for “${result.title.take(40)}” — download in Library first")
        }
    }

    /** YT playlist URL → new playlist → PLAYLIST member (playlist ops stay here). */
    fun importYoutubePlaylistAsMetaplayMember(metaplayId: String, url: String) {
        val name = "YT ${url.substringAfterLast('=').take(12).ifBlank { "playlist" }}"
        val playlistId = "local-${nowEpochMs()}"
        _playlists.value = _playlists.value + AppPlaylist(
            remote = RemotePlaylist(id = playlistId, name = name, trackCount = 0, tracks = emptyList()),
            importedAtEpochMs = nowEpochMs(),
            source = PlaylistSource.JSON,
        )
        scope.launch {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
        }
        importYoutubePlaylistInto(playlistId, url)
        addMemberToMetaplay(metaplayId, MetaplayMemberKind.PLAYLIST, playlistId, name)
    }

    private fun playlistTracksForMetaplay(playlistId: String): List<LocalTrack> {
        val pl = _playlists.value.find { it.id == playlistId } ?: return emptyList()
        return pl.resolvedTracks.mapNotNull { row ->
            if (row.mark == RowMark.SKIP || row.mark == RowMark.DELETE || row.match == null) null
            else row.match.local
        }.filter { it.mark == null }
    }

    private fun libraryTracksForArtistMember(artistName: String): List<LocalTrack> {
        val tapped = artistListOf(null, artistName)
            .map { it.lowercase() }
            .filter { it.isNotBlank() && it != "unknown artist" }
            .toSet()
        if (tapped.isEmpty()) return emptyList()
        return _library.value.filter { row ->
            row.mark == null && artistListOf(null, effectiveArtistName(row))
                .any { it.lowercase() in tapped }
        }
    }

    private fun libraryTracksForAlbumMember(albumName: String, artistName: String?): List<LocalTrack> {
        val album = albumName.trim()
        if (album.isEmpty()) return emptyList()
        val sameAlbum = _library.value.filter {
            it.mark == null &&
                (effectiveAlbumName(it) ?: com.slotify.app.library.UNKNOWN_ALBUM).equals(
                    album,
                    ignoreCase = true,
                )
        }
        if (sameAlbum.isEmpty()) return emptyList()
        val credit = artistName?.trim().orEmpty()
        val filtered = if (credit.isEmpty()) {
            sameAlbum
        } else {
            val tapped = artistListOf(null, credit)
                .map { it.lowercase() }
                .filter { it.isNotBlank() && it != "unknown artist" }
                .toSet()
            sameAlbum.filter { row ->
                tapped.isEmpty() ||
                    artistListOf(null, effectiveArtistName(row))
                        .any { it.lowercase() in tapped }
            }.ifEmpty { sameAlbum }
        }
        return com.slotify.app.library.albumTracksInOrder(filtered)
    }

    /** Start a metaplaylist session (optional starting track). */
    fun playMetaplay(metaplayId: String, startWith: LocalTrack? = null) {
        val item = metaplayManager.find(metaplayId) ?: return
        scope.launch { playMetaplayNow(item, startWith) }
    }

    /** Double-tap / explicit pick: begin MetaPlay at this track (same as playlist play). */
    fun playMetaplayTrack(metaplayId: String, track: LocalTrack) {
        playMetaplay(metaplayId, startWith = track)
    }

    private suspend fun playMetaplayNow(item: Metaplaylist, startWith: LocalTrack? = null) {
        playback.persistPlaybackProgressPublic()
        playback.isRadioModeValue = false
        playback.radioLoudnessStatusValue = null
        playback.radioLookaheadPathsValue = emptySet()
        playback.radioLookaheadJobCancel()
        playback.radioLookaheadJobCancel()
        playback.activePlaylistIdValue = null
        playback.resetLibrarySessionState()
        playback.rebuildLibrarySourceIndexPublic()
        playback.clearArtistSession()
        removedFromQueue = emptySet()

        if (metaplayManager.beginSession(item.id) == null) return
        val start = startWith ?: metaplayManager.firstTrack(item, playback.playedKeysValue)
        if (start == null) {
            metaplayManager.endSession()
            emit(
                if (metaplayManager.resolveMemberLists(item).isEmpty()) {
                    "MetaPlay \"${item.name}\" has no playable tracks"
                } else {
                    "MetaPlay \"${item.name}\" has no unplayed tracks"
                },
            )
            return
        }
        queue = listOf(playback.entryForLibraryTrackPublic(start))
        queueIndex = 0
        publishQueue()
        playback.playAtPublic(0)
    }

    /** Top up metaplay Up Next via [MetaplaylistManager.refill] after load. */
    private fun topUpMetaplay() {
        if (!metaplayManager.isActive) return
        if (playback.activePlaylistIdValue != null) return
        if (queue.isEmpty()) return
        val need = UP_NEXT_MIN_TRACKS - (queue.lastIndex - queueIndex)
        if (need <= 0) return
        val item = metaplayManager.find(metaplayManager.activeId.value ?: return) ?: return
        val queuedPaths = queue.mapTo(HashSet()) { it.path }
        var refill = metaplayManager.refill(
            item = item,
            count = need,
            playedPaths = playback.playedKeysValue,
            queuedPaths = queuedPaths,
        )
        if (refill.clearPlayedPaths.isNotEmpty()) {
            playback.playedKeysValue = playback.playedKeysValue - refill.clearPlayedPaths
            refill = metaplayManager.refill(
                item = item,
                count = need,
                playedPaths = playback.playedKeysValue,
                queuedPaths = queuedPaths,
            )
        }
        if (refill.tracks.isEmpty()) return
        queue = queue + refill.tracks.map { playback.entryForLibraryTrackPublic(it) }
        publishQueue()
        runCatching { recomputeSessionLoudnessMean() }
        kickMetaplayLoudness()
    }

    /** Delegate MetaPlay loudness loop to [MetaplaylistManager] (not Radio’s job). */
    private fun kickMetaplayLoudness() {
        metaplayManager.kickLoudness(scope, metaplayLoudnessHost)
    }

    private fun clearMetaplaySession() {
        metaplayManager.endSession() // also stops the manager’s loudness job
    }

    fun setPlaylistRowMark(playlistId: String, trackKey: String, mark: RowMark?) {
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id != playlistId) pl else pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    if (Matcher.trackKey(row.remote) == trackKey) row.copy(mark = mark) else row
                },
            )
        }
        repository.savePlaylists(_playlists.value)
    }

    /** Remove one track from a playlist (metadata only — never deletes audio). */
    fun deletePlaylistRow(playlistId: String, trackKey: String) {
        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        val removed = playlist.remote.tracks.find { Matcher.trackKey(it) == trackKey }
            ?: return
        val newTracks = playlist.remote.tracks.filterNot { Matcher.trackKey(it) == trackKey }
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id != playlistId) pl else pl.copy(
                remote = pl.remote.copy(tracks = newTracks, trackCount = newTracks.size),
                resolvedTracks = pl.resolvedTracks.filterNot { Matcher.trackKey(it.remote) == trackKey },
            )
        }
        // Drop any pin for the removed row so it can't dangle.
        if (_manualLinks.value.byPlaylist[playlistId]?.containsKey(trackKey) == true) {
            _manualLinks.value = _manualLinks.value.remove(playlistId, trackKey)
            scope.launch {
                withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
            }
        }
        scope.launch {
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
        }
        emit("Removed \"${removed.name}\" from \"${playlist.name}\"")
    }

    /**
     * Remove every row marked [RowMark.DELETE] from this playlist
     * (remote list + resolved rows so a later rematch won’t resurrect them).
     * Audio files are never deleted here — only playlist membership.
     */
    fun deleteMarkedTracks(playlistId: String) {
        scope.launch {
            val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return@launch
            val marked = playlist.resolvedTracks.filter { it.mark == RowMark.DELETE }
            if (marked.isEmpty()) {
                emit("No tracks marked for delete")
                return@launch
            }
            val keys = marked.map { Matcher.trackKey(it.remote) }.toSet()
            val newRemote = playlist.remote.copy(
                tracks = playlist.remote.tracks.filterNot { Matcher.trackKey(it) in keys },
            )
            val newResolved = playlist.resolvedTracks.filterNot { Matcher.trackKey(it.remote) in keys }
            _playlists.value = _playlists.value.map {
                if (it.id == playlistId) {
                    it.copy(remote = newRemote, resolvedTracks = newResolved)
                } else {
                    it
                }
            }
            withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) }
            emit("Removed ${marked.size} marked track(s) from “${playlist.name}”")
        }
    }

    // ── Manual file links (unmatched rows) ──

    /**
     * For every matched playlist row (optionally one [playlistId]), ensure a
     * **symlink** exists under the managed Slotify root pointing at the source
     * file in `~/Music/…` (or elsewhere). Copying Slotify then carries only
     * playlist tracks — use a copy mode that follows links (`cp -L`, rsync `-L`,
     * or “follow symbolic links”) so the phone gets real files.
     *
     * Already-real files in Slotify and existing correct links are left alone.
     * Rows marked [RowMark.DELETE] are skipped. Progress → [scanStatus].
     */
    fun stagePlaylistFilesAsSymlinks(playlistId: String? = null) {
        if (_scanStatus.value?.startsWith("Staging") == true) return
        scope.launch {
            val managed = com.slotify.app.data.defaultSlotifyMusicDir()
            val root = java.io.File(managed)
            withContext(Dispatchers.IO) {
                root.mkdirs()
                com.slotify.app.data.SLOTIFY_STAGING_DIRS.forEach { name ->
                    java.io.File(root, name).mkdirs()
                }
            }

            val playlists = if (playlistId != null) {
                _playlists.value.filter { it.id == playlistId }
            } else {
                _playlists.value
            }
            // Unique source paths → preferred basename (first wins).
            val wanted = LinkedHashMap<String, String>()
            for (pl in playlists) {
                for (row in pl.resolvedTracks) {
                    if (row.mark == RowMark.DELETE) continue
                    val path = row.match?.local?.filePath ?: continue
                    if (path in wanted) continue
                    val base = com.slotify.app.data.sanitizeSlotifyBaseName(
                        listOf(
                            row.remote.artistNames.ifBlank { null },
                            row.remote.name,
                        ).filterNotNull().joinToString(" - "),
                    )
                    wanted[path] = base
                }
            }
            if (wanted.isEmpty()) {
                _scanStatus.value = "No matched playlist files to stage"
                return@launch
            }

            var created = 0
            var already = 0
            var failed = 0
            var skippedSlotify = 0
            var n = 0
            withContext(Dispatchers.IO) {
                for ((srcPath, base) in wanted) {
                    n++
                    if (n % 10 == 0 || n == wanted.size) {
                        _scanStatus.value = "Staging links $n/${wanted.size}…"
                    }
                    val src = java.io.File(srcPath)
                    if (!src.isFile) {
                        failed++
                        continue
                    }
                    if (com.slotify.app.data.isUnderSlotifyRoot(srcPath, managed)) {
                        // Already a real (or linked) file in Slotify.
                        skippedSlotify++
                        already++
                        continue
                    }
                    val ext = src.extension.ifBlank { "bin" }
                    val dest = uniqueLinkDestination(root, base, ext, src)
                    when (linkStatus(dest, src)) {
                        LinkStatus.SAME -> {
                            already++
                        }
                        LinkStatus.BUSY -> {
                            // Real file occupies the name — leave it; try numbered name.
                            val alt = uniqueLinkDestination(root, base, ext, src, forceNumberFrom = 2)
                            if (linkStatus(alt, src) == LinkStatus.SAME) {
                                already++
                            } else if (createLink(alt, src)) {
                                created++
                            } else {
                                failed++
                            }
                        }
                        LinkStatus.OTHER -> {
                            // Different target already linked under this name — number it.
                            val alt = numberedDest(root, base, ext, src)
                            if (createLink(alt, src)) created++ else failed++
                        }
                        LinkStatus.MISSING -> {
                            if (createLink(dest, src)) created++ else failed++
                        }
                    }
                }
            }
            _scanStatus.value =
                "Staged $created symlink(s) into Slotify · $already already there · $failed failed"
            emit(
                "Slotify: +$created links · $already already present" +
                    if (failed > 0) " · $failed failed" else "",
            )
        }
    }

    private enum class LinkStatus { SAME, OTHER, BUSY, MISSING }

    private fun linkStatus(dest: java.io.File, src: java.io.File): LinkStatus {
        if (!dest.exists() && !java.nio.file.Files.isSymbolicLink(dest.toPath())) {
            return LinkStatus.MISSING
        }
        return try {
            if (java.nio.file.Files.isSymbolicLink(dest.toPath())) {
                val target = java.nio.file.Files.readSymbolicLink(dest.toPath()).toFile()
                if (target.canonicalFile == src.canonicalFile) LinkStatus.SAME else LinkStatus.OTHER
            } else if (dest.isFile) {
                if (dest.canonicalFile == src.canonicalFile) LinkStatus.SAME else LinkStatus.BUSY
            } else {
                LinkStatus.BUSY
            }
        } catch (_: Exception) {
            LinkStatus.BUSY
        }
    }

    private fun uniqueLinkDestination(
        root: java.io.File,
        base: String,
        ext: String,
        src: java.io.File,
        forceNumberFrom: Int? = null,
    ): java.io.File {
        if (forceNumberFrom == null) {
            val primary = java.io.File(root, "$base.$ext")
            if (!primary.exists() && !java.nio.file.Files.isSymbolicLink(primary.toPath())) {
                return primary
            }
        }
        return numberedDest(root, base, ext, src, start = forceNumberFrom ?: 2)
    }

    private fun numberedDest(
        root: java.io.File,
        base: String,
        ext: String,
        src: java.io.File,
        start: Int = 2,
    ): java.io.File {
        var i = start
        while (i < 1000) {
            val cand = java.io.File(root, "$base ($i).$ext")
            val st = linkStatus(cand, src)
            if (st == LinkStatus.SAME || st == LinkStatus.MISSING) return cand
            i++
        }
        return java.io.File(root, "$base (${src.nameWithoutExtension.takeLast(6)}).$ext")
    }

    private fun createLink(dest: java.io.File, src: java.io.File): Boolean = runCatching {
        if (dest.exists()) dest.delete()
        val link = dest.toPath()
        val target = src.toPath().toAbsolutePath().normalize()
        java.nio.file.Files.createSymbolicLink(link, target)
        true
    }.getOrDefault(false)

    /**
     * Open a native file picker and pin the chosen audio file to
     * [trackKey] in [playlistId]. Indexes the file into the library if it
     * isn't already there, then rematches the playlist.
     *
     * Call from a UI thread is fine — the picker hops to the EDT itself.
     */
    fun linkTrackToFileFromPicker(playlistId: String, trackKey: String) {
        scope.launch {
            val path = pickAudioFile(settings.value.libraryRoots.firstOrNull())
            if (path == null) {
                emit("No file selected")
                return@launch
            }
            linkTrackToFile(playlistId, trackKey, path)
        }
    }

    /** Pin [path] to [trackKey] in [playlistId] (no picker — used by tests / paste). */
    fun linkTrackToFile(playlistId: String, trackKey: String, path: String) {
        scope.launch {
            val local = scanner.readTrack(path)
            if (local == null) {
                emit("Not an audio file: $path")
                return@launch
            }
            if (_library.value.none { it.filePath == local.filePath }) {
                _library.value = _library.value + local
                withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
            }
            _manualLinks.value = _manualLinks.value.put(playlistId, trackKey, local.filePath)
            withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
            // Explicit user pick = manual sourcing — release the hold and
            // rehabilitate a quarantined path (the user chose it deliberately).
            clearManualHold(playlistId, trackKey)
            if (quarantine.contains(local.filePath)) {
                quarantine.remove(local.filePath)
                withContext(Dispatchers.IO) { repository.saveQuarantine(quarantine.all) }
            }
            // Immediate feedback — do not wait on folder tag reads / rematch.
            emit("Linked to ${local.displayTitle}")
            _linkFillRunning.value = true
            try {
                _linkFillStatus.value = "Matching other rows in this playlist…"
                val siblingPins = autoLinkSiblingsFromDirectory(playlistId, local.filePath)
                _linkFillStatus.value = "Refreshing matches…"
                matchPlaylist(playlistId)
                _linkFillStatus.value = when {
                    siblingPins > 0 ->
                        "Linked · +$siblingPins nearby track(s) in this playlist"
                    else -> "Linked · no extra matches in that folder"
                }
            } catch (e: Throwable) {
                _linkFillStatus.value = "Link fill failed: ${e.message ?: e::class.simpleName}"
            } finally {
                _linkFillRunning.value = false
            }
        }
    }

    /**
     * After a successful Link file, pin sibling audio files in the **same
     * directory** to still-unmatched rows of **this playlist only**.
     *
     * Safety rails (user: only unmatched in same playlist — be careful):
     * - never touches a row that already has a match
     * - never touches held rows (corrupt-file quarantine holds)
     * - never writes another playlist's `manual_links`
     * - exclusive: one file → one track, one track → one file
     * - dual-axis gate in [Matcher.siblingMatchConfidence] (title words + artist)
     *
     * Progress → [linkFillStatus] (playlist detail, blue/error line).
     * Returns how many extra pins were added (0 when the path has no usable
     * directory, e.g. Android `content://` URIs).
     */
    private suspend fun autoLinkSiblingsFromDirectory(playlistId: String, linkedPath: String): Int {
        if (linkedPath.startsWith("content://")) {
            _linkFillStatus.value = "Linked · SAF path has no sibling folder"
            return 0
        }
        val dir = java.io.File(linkedPath).parentFile ?: return 0
        if (!dir.isDirectory) return 0

        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return 0
        val held = playlist.heldTrackKeys
        val existingPins = _manualLinks.value.linksFor(playlistId)

        // Unmatched + not held + not already pinned in THIS playlist.
        val openRemotes = playlist.resolvedTracks
            .filter { row ->
                val key = Matcher.trackKey(row.remote)
                row.match == null && key !in held && key !in existingPins
            }
            .map { it.remote }
        if (openRemotes.isEmpty()) {
            _linkFillStatus.value = "Linked · no open rows left in this playlist"
            return 0
        }

        val alreadyUsedPaths = buildSet {
            add(linkedPath)
            addAll(existingPins.values)
            playlist.resolvedTracks.forEach { row -> row.match?.local?.filePath?.let { add(it) } }
        }

        // Path → track for O(1) membership. Do **not** call canonicalPath while
        // walking the directory: on Android FUSE each canonicalize is a syscall
        // and /sdcard/Music has hundreds of entries (that was the “Listing…” stall).
        val libraryByPath = HashMap<String, LocalTrack>(_library.value.size)
        for (t in _library.value) {
            libraryByPath[t.filePath] = t
        }
        runCatching { java.io.File(linkedPath).canonicalPath }.getOrNull()?.let { canon ->
            libraryByPath[canon]?.let { libraryByPath[linkedPath] = it }
        }

        _linkFillStatus.value = "Listing files next to the link…"
        val siblingFiles = withContext(Dispatchers.IO) {
            val out = ArrayList<java.io.File>()
            val entries = dir.listFiles() ?: return@withContext emptyList()
            var n = 0
            for (f in entries) {
                n++
                if (n % 100 == 0) {
                    _linkFillStatus.value = "Listing files… $n (${f.name.take(30)})"
                }
                if (!f.isFile) continue
                val name = f.name
                if (name.startsWith(".")) continue
                if (name.substringAfterLast('.', "").lowercase() !in AUDIO_EXTENSIONS) continue
                if (f.absolutePath in alreadyUsedPaths) continue
                if (quarantine.contains(f.absolutePath)) continue
                out.add(f)
            }
            out
        }
        if (siblingFiles.isEmpty()) {
            _linkFillStatus.value = "Linked · no other audio files in that folder"
            return 0
        }

        // Filename-only match: use the indexed row when we have it, otherwise a
        // path-only LocalTrack (basename axes). No tag reads / no library write —
        // simple name matching does not need to demux the file.
        val siblingLocals = ArrayList<LocalTrack>(siblingFiles.size)
        for (f in siblingFiles) {
            val path = f.absolutePath
            siblingLocals.add(libraryByPath[path] ?: LocalTrack(filePath = path))
        }

        _linkFillStatus.value =
            "Matching ${openRemotes.size} open row(s) against ${siblingLocals.size} file(s)…"
        val pins = Matcher.assignSiblingLinks(openRemotes, siblingLocals)
        if (pins.isEmpty()) {
            _linkFillStatus.value = "Linked · no confident sibling matches"
            return 0
        }

        var links = _manualLinks.value
        var added = 0
        for ((key, path) in pins) {
            // Re-check: only this playlist, only still-open rows.
            val row = playlist.resolvedTracks.find { Matcher.trackKey(it.remote) == key }
            if (row == null || row.match != null || key in held) continue
            if (links.linksFor(playlistId).containsKey(key)) continue
            links = links.put(playlistId, key, path)
            added++
        }
        if (added == 0) return 0
        _manualLinks.value = links
        withContext(Dispatchers.IO) { repository.saveManualLinks(links) }
        return added
    }

    /** Drop a manual pin so the row falls back to fuzzy matching. */
    fun unlinkTrackFile(playlistId: String, trackKey: String) {
        _manualLinks.value = _manualLinks.value.remove(playlistId, trackKey)
        scope.launch {
            withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
            matchPlaylist(playlistId)
        }
    }

    /**
     * Prep a single matched row for a YouTube re-fetch:
     * 1. Unlink the pin for this row only.
     * 2. Drop the current file from the index when no other row/pin needs it.
     * 3. Delete the file from disk **only** when it lives under the managed
     *    Slotify directory and nothing else references it (never touch shared
     *    or external library files).
     * 4. Rematch this playlist so the row lands back in “To be sourced”.
     *
     * Call from a coroutine; opens nothing — UI then shows the search dialog.
     */
    suspend fun prepareRedoYoutubeMatch(playlistId: String, trackKey: String) {
        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        val row = playlist.resolvedTracks.find { Matcher.trackKey(it.remote) == trackKey }
        val path = row?.match?.local?.filePath

        _manualLinks.value = _manualLinks.value.remove(playlistId, trackKey)
        withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }

        if (path.isNullOrBlank()) {
            matchPlaylist(playlistId)
            return
        }

        val stillNeeded = pathReferencedElsewhere(
            path = path,
            exceptPlaylistId = playlistId,
            exceptTrackKey = trackKey,
        )
        if (!stillNeeded) {
            _library.value = _library.value.filterNot { it.filePath == path }
            withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }

            val managed = com.slotify.app.data.defaultSlotifyMusicDir().trimEnd('/')
            val underManaged = path == managed || path.startsWith("$managed/")
            if (underManaged) {
                val deleted = withContext(Dispatchers.IO) {
                    runCatching { java.io.File(path).delete() }.getOrDefault(false)
                }
                if (deleted) {
                    emit("Removed wrong file and re-opened for re-fetch")
                } else {
                    emit("Unlinked — file still on disk (could not delete)")
                }
            } else {
                emit("Unlinked external file (left on disk)")
            }
        } else {
            emit("Unlinked — file is still used by another entry")
        }
        matchPlaylist(playlistId)
    }

    /** True when [path] is still required by another pin or another playlist row. */
    private fun pathReferencedElsewhere(
        path: String,
        exceptPlaylistId: String,
        exceptTrackKey: String,
    ): Boolean {
        for ((plId, pins) in _manualLinks.value.byPlaylist) {
            for ((key, pinnedPath) in pins) {
                if (pinnedPath == path && !(plId == exceptPlaylistId && key == exceptTrackKey)) {
                    return true
                }
            }
        }
        for (pl in _playlists.value) {
            for (row in pl.resolvedTracks) {
                val rowPath = row.match?.local?.filePath ?: continue
                if (rowPath != path) continue
                val sameRow = pl.id == exceptPlaylistId &&
                    Matcher.trackKey(row.remote) == exceptTrackKey
                if (!sameRow) return true
            }
        }
        return false
    }

    val activePlaylistId: StateFlow<String?> = playback.activePlaylistId
    val shuffleEnabled: StateFlow<Boolean> = playback.shuffleEnabled
    val playbackMode: StateFlow<PlaybackMode> = playback.playbackMode
    val playedKeys: StateFlow<Set<String>> = playback.playedKeys
    val isRadioMode: StateFlow<Boolean> = playback.isRadioMode
    val pendingResetPick: StateFlow<PickAction?> = playback.pendingResetPick
    val radioLoudnessStatus: StateFlow<String?> = playback.radioLoudnessStatus
    val radioLookaheadPaths: StateFlow<Set<String>> = playback.radioLookaheadPaths

    fun playPlaylist(playlistId: String, fromRowIndex: Int = 0) =
        playback.playPlaylist(playlistId, fromRowIndex)

    fun togglePlaylistPlay(playlistId: String, fromRowIndex: Int = 0) =
        playback.togglePlaylistPlay(playlistId, fromRowIndex)

    fun setShuffle(enabled: Boolean) = playback.setShuffle(enabled)

    fun cyclePlaybackMode() = playback.cyclePlaybackMode()

    fun requestPlaylistPick(playlistId: String, fromRowIndex: Int) =
        playback.requestPlaylistPick(playlistId, fromRowIndex)

    fun requestLibraryPick(tracks: List<LocalTrack>, index: Int) =
        playback.requestLibraryPick(tracks, index)

    fun resolvePendingResetPick(reset: Boolean) = playback.resolvePendingResetPick(reset)

    fun cancelPendingResetPick() = playback.cancelPendingResetPick()

    fun startRadioMode() = playback.startRadioMode()

    fun playLibrary(tracks: List<LocalTrack>, fromIndex: Int = 0, enableRadio: Boolean = true) =
        playback.playLibrary(tracks, fromIndex, enableRadio)

    fun next() = playback.next()

    fun previous() = playback.previous()

    fun togglePlay() = playback.togglePlay()

    fun seekTo(positionMs: Long) = playback.seekTo(positionMs)

    fun playQueueItem(index: Int) = playback.playQueueItem(index)

    fun playLogItem(index: Int) = playback.playLogItem(index)

    fun removeQueueItem(index: Int) = playback.removeQueueItem(index)

    fun moveQueueItem(from: Int, to: Int) = playback.moveQueueItem(from, to)

    fun loudnessChipForPath(path: String): Int? = playback.loudnessChipForPath(path)

    fun ensureLoudnessForTracks(tracks: List<LocalTrack>) =
        playback.ensureLoudnessForTracks(tracks)

    // ── Volume ──

    /**
     * S6: balance toward playlist mean when enabled.
     * Recommended → boost-only clamp; Bypass → no correction; Custom → user dB.
     * Limiter when loud vs mean **or** when boosting (makeup needs a ceiling).
     * Updates [loudnessBar] for the volume-row status.
     */
    private fun applyLoudnessToPlayer(path: String) {
        // Library-window sessions (Radio or MetaPlay) share SESSION_LOUDNESS_ID mean;
        // a playlist owns its own mean. Without a mean, Recommended boost is 0.
        val radioActive = playback.isRadioModeValue && playback.activePlaylistIdValue == null
        val metaActive = metaplayManager.isActive && playback.activePlaylistIdValue == null
        val sessionMean = radioActive || metaActive
        fun chipOrNull(track: TrackLoudness?): Int? =
            if (_settings.value.showLoudnessChips) track?.chip0_99 else null

        fun neutral(balanceOff: Boolean = false) {
            player.setLoudnessCorrection(0f, enableLimiter = false)
            _loudnessBar.value = LoudnessBar(
                balanceOff = balanceOff,
                chip0_99 = chipOrNull(loudnessStore.track(path)),
                radioMode = sessionMean,
            )
        }
        if (!supportsLoudnessBalance()) {
            neutral()
            return
        }
        val s = _settings.value
        if (!s.loudnessBalance) {
            // Still playing a song — make it obvious why Custom did nothing.
            neutral(balanceOff = true)
            return
        }
        val track = loudnessStore.track(path)
        if (track == null) {
            // No chip stored → neutral (no boost, no limiter). Up Next
            // lookahead fills the window so this is only a brief gap.
            neutral()
            return
        }
        if (track.correction == CorrectionMode.BYPASS) {
            neutral()
            return
        }
        // Playlist mean when a playlist owns the queue; Radio/MetaPlay use the
        // library-window mean under SESSION_LOUDNESS_ID (no active playlist id).
        val mean = when {
            sessionMean -> playlistMeanLufs(SESSION_LOUDNESS_ID)
            else -> playback.activePlaylistIdValue?.let { playlistMeanLufs(it) }
        }
        val boost = when (track.correction) {
            CorrectionMode.RECOMMENDED ->
                recommendedBoostDb(
                    track.integratedLufs,
                    mean,
                    s.loudnessMaxBoostDb.toDouble(),
                ).toFloat()
            CorrectionMode.BYPASS -> 0f
            CorrectionMode.CUSTOM -> track.customGainDb.toFloat()
        }
        // Loud side: integrated above the playlist mean → arm the limiter (no cut).
        // Custom always arms it so the user’s threshold (below full scale) applies.
        // Boost also arms it (user, 2026-11-30): quiet-track makeup toward 0 dBFS
        // needs a ceiling so single peaks do not clip after gain.
        val loud = mean != null && track.integratedLufs > mean
        val limiting = when (track.correction) {
            CorrectionMode.CUSTOM -> true
            CorrectionMode.BYPASS -> false
            CorrectionMode.RECOMMENDED -> loud || boost > 0.01f
        }
        // Boost path defaults to −1 dBFS ceiling when the Settings default is
        // still full-scale (0): one dB of peak headroom under makeup gain.
        val threshold = when (track.correction) {
            CorrectionMode.CUSTOM -> track.customLimitThresholdDb.toFloat()
            else -> {
                val configured = s.loudnessDefaultThresholdDb.coerceIn(-24f, 0f)
                if (boost > 0.01f && configured >= -0.01f) -1f else configured
            }
        }
        player.setLoudnessCorrection(
            boost,
            enableLimiter = limiting,
            limiterThresholdDb = threshold,
        )
        _loudnessBar.value = LoudnessBar(
            boostDb = boost,
            limiting = limiting,
            thresholdDb = threshold,
            chip0_99 = chipOrNull(track),
            radioMode = sessionMean,
        )
    }

    /** Last dynamics attach line from the player (Settings diagnostics). */
    val dynamicsStatus: StateFlow<String>
        get() = player.dynamicsStatus

    /** Re-read store + push correction to the player for the current path (live sliders). */
    fun refreshLoudnessForCurrentTrack() {
        val path = _nowPlaying.value?.path ?: return
        applyLoudnessToPlayer(path)
        player.reapplyPendingCorrection()
    }

    /**
     * Update app volume 0..1. Set [persist] only when a gesture finishes
     * (slider drag) so we don't write settings.json on every frame.
     */
    fun setVolume(value: Float, persist: Boolean = true) {
        val v = value.coerceIn(0f, 1f)
        _volume.value = v
        player.setVolume(v)
        if (persist) {
            updateSettings { it.copy(volume = v) }
        }
    }

    fun startLoudnessBackfill(playlistId: String) {
        if (!supportsLoudnessBalance()) return
        val playlist = _playlists.value.find { it.id == playlistId } ?: return
        if (loudnessJob?.isActive == true) return
        val plName = playlist.name.take(24)
        _loudnessStatus.value = "Preparing loudness analysis · $plName…"
        loudnessJob = scope.launch(Dispatchers.IO) {
            var failed = 0
            var done = 0
            try {
                val paths = playlist.resolvedTracks
                    .mapNotNull { it.match?.local?.filePath }
                    .distinct()
                val todo = paths.filter { loudnessStore.track(it) == null }
                val total = todo.size
                if (total == 0) {
                    _loudnessStatus.value = "All tracks already analysed · $plName"
                    recomputePlaylistProfile(playlistId)
                    return@launch
                }
                for (p in todo) {
                    ensureActive()
                    val name = p.substringAfterLast('/')
                    _loudnessStatus.value =
                        "Analysing $plName · ${done + 1}/$total (${name.take(32)})"
                    val r = analyseFileLoudness(p)
                    if (r != null) {
                        loudnessStore.putTrack(p, r)
                    } else {
                        failed++
                    }
                    done++
                    delay(LOUDNESS_ANALYSE_GAP_MS)
                }
                recomputePlaylistProfile(playlistId)
                _loudnessStatus.value = if (failed > 0) {
                    "Loudness done · $plName · $done analysed · $failed failed"
                } else {
                    "Loudness done · $plName · $done analysed"
                }
            } catch (e: CancellationException) {
                recomputePlaylistProfile(playlistId)
                _loudnessStatus.value = "Loudness cancelled · $plName"
                throw e
            } catch (e: Exception) {
                _loudnessStatus.value =
                    "Loudness failed: ${e.message ?: e::class.simpleName}"
            }
        }
    }

    fun cancelLoudnessBackfill() {
        val job = loudnessJob ?: return
        if (!job.isActive) return
        // Current file may still be decoding — surface that we’re winding down
        // instead of leaving “Analysing…” until the next ensureActive().
        _loudnessStatus.value = "Stopping analysis…"
        job.cancel()
    }

    fun playlistMeanLufs(playlistId: String): Double? =
        loudnessStore.playlist(playlistId)?.meanLufs

    /** True when [playlistId] still has playable rows without a stored analysis. */
    fun playlistNeedsLoudnessAnalysis(playlistId: String?): Boolean {
        if (playlistId == null || !supportsLoudnessBalance()) return false
        val playlist = _playlists.value.find { it.id == playlistId } ?: return false
        val paths = playlist.resolvedTracks
            .mapNotNull { it.match?.local?.filePath }
            .distinct()
        if (paths.isEmpty()) return false
        return paths.any { loudnessStore.track(it) == null }
    }

    private fun recomputePlaylistProfile(playlistId: String) {
        val playlist = _playlists.value.find { it.id == playlistId } ?: return
        val paths = playlist.resolvedTracks
            .mapNotNull { it.match?.local?.filePath }
            .distinct()
        val lufs = paths.mapNotNull { loudnessStore.track(it)?.integratedLufs }
        if (lufs.isEmpty()) return
        runCatching {
            loudnessStore.putPlaylist(
                id = playlistId,
                meanLufs = lufs.average(),
                analysedCount = lufs.size,
                totalMembers = paths.size,
            )
        }
    }

    /**
     * Mean over the active library-window session (Radio or MetaPlay) or
     * fallback full library. Drives Recommended boost under [SESSION_LOUDNESS_ID].
     */
    private fun recomputeSessionLoudnessMean() {
        val meta = metaplayManager.isActive
        if (!playback.isRadioModeValue && !meta) return
        val paths: List<String> = if (meta) {
            // MetaPlay: mean of the live queue (current + upcoming members).
            queue.map { it.path }.distinct()
        } else {
            playback.librarySourceSnapshot().ifEmpty { _library.value.filter { it.mark == null } }
                .map { it.filePath }
                .distinct()
        }
        if (paths.isEmpty()) return
        val lufs = paths.mapNotNull { loudnessStore.track(it)?.integratedLufs }
        val mean = radioMeanLufs(lufs) ?: return
        runCatching {
            loudnessStore.putPlaylist(
                id = SESSION_LOUDNESS_ID,
                meanLufs = mean,
                analysedCount = lufs.size,
                totalMembers = paths.size,
            )
        }
    }

    // ── Teardown ──

    fun release() {
        playback.persistPlaybackProgressPublic()
        runCatching { repository.savePlayback(playback.playbackStore) }
        player.release()
        systemMediaControls.release()
        scope.cancel()
    }

    private fun emit(message: String) {
        _messages.tryEmit(message)
    }
}
