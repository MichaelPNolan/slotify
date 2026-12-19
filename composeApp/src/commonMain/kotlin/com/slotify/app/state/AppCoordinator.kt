package com.slotify.app.state

import java.io.File

import com.slotify.app.youtube.searchWithFallbacks
import com.slotify.app.youtube.SearchAttempt
import com.slotify.app.youtube.youtubeStatusBlocksDownload
import com.slotify.app.playback.PlayerSnapshot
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
import com.slotify.app.metadata.writeDirectorySidecar
import com.slotify.app.metadata.trackMetadataToSidecarSong
import com.slotify.app.metadata.sidecarSongToTrackMetadata
import com.slotify.app.metadata.readArtworkCache
import com.slotify.app.metadata.writeArtworkCache
import com.slotify.app.metadata.resolveSongArtwork
import com.slotify.app.metadata.appBrowseArtStore
import com.slotify.app.metadata.BrowseArtEntry
import com.slotify.app.metadata.isUsableArtistPhotoUrl
import com.slotify.app.metadata.isUsableAlbumArtUrl
import com.slotify.app.metadata.formatEmptyFields
import com.slotify.app.metadata.isAlbumBanned
import com.slotify.app.metadata.isMissingArtistName
import com.slotify.app.metadata.missingEmptyFields
import com.slotify.app.metadata.MusicMetaService
import com.slotify.app.metadata.TrackCurationService
import com.slotify.app.metadata.TrackPanelService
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
import com.slotify.app.data.WindowGeom
import com.slotify.app.data.AppFiles
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.PlaybackStore
import com.slotify.app.data.PlaylistProgress
import com.slotify.app.data.Quarantine
import com.slotify.app.library.AUDIO_EXTENSIONS
import com.slotify.app.library.ArtistGroup
import com.slotify.app.library.CoverArtCache
import com.slotify.app.library.CoverArtReader
import com.slotify.app.library.createCoverArtReader
import com.slotify.app.library.fileIdentity
import com.slotify.app.library.groupLibraryByArtist
import com.slotify.app.library.isSongFileNameMisnamed
import com.slotify.app.library.proposeSongFileName
import com.slotify.app.library.LibraryScanner
import com.slotify.app.library.createLibraryScanner
import com.slotify.app.library.parseFilename
import com.slotify.app.library.writeAudioMetadata
import com.slotify.app.loudness.CorrectionMode
import com.slotify.app.loudness.LoudnessBar
import com.slotify.app.loudness.computeCorrectionPlan
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.loudness.analyseFileLoudness
import com.slotify.app.loudness.appLoudnessStore
import com.slotify.app.loudness.loudnessKey
import com.slotify.app.loudness.recommendedBoostDb
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.loudness.notifyDynamicsEngine
import com.slotify.app.waveform.analyseFileWaveform
import com.slotify.app.waveform.usesRustWaveform
import com.slotify.app.waveform.WaveformRamCache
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
import com.slotify.app.metadata.SidecarOutboxDrain
import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.metadata.TrackMetadataWriter
import com.slotify.app.metadata.appMetadataStore
import com.slotify.app.metadata.artistListOf
import com.slotify.app.metadata.backupAndDrainSidecars
import com.slotify.app.metadata.restoreFromSidecars
import com.slotify.app.metadata.buildSupersedePathIndex
import com.slotify.app.metadata.canSeedArtistFromTags
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.durableStorageKey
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
class AppCoordinator(
    private val repository: AppRepository = AppRepository(),
    private val scanner: LibraryScanner = createLibraryScanner(),
    private val coverArtReader: CoverArtReader = createCoverArtReader(),
    private val player: AudioPlayer = createAudioPlayer(),
    private val youtube: YoutubeSource = createYoutubeSource(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    // ── Flows ──

    private val _settings = MutableStateFlow(repository.loadSettings().let {
        if (it.libraryRoots.isEmpty()) it.copy(libraryRoots = emptyList()) else it
    })
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    init {
        // Apply persisted dynamics engine **before** the first player.load(),
        // otherwise the first track always attaches PLATFORM filters even when
        // settings say RUST (useRustEngine defaults to false).
        notifyDynamicsEngine(_settings.value.dynamicsEngine)
    }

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

    /**
     * Platform exit hook (desktop `exitApplication` / Android `finish`).
     * Wired once from the entry point; null = no hard exit available.
     */
    var onQuitRequest: (() -> Unit)? = null

    /** True while the “Quit Slotify?” confirm dialog is open (header ✕). */
    private val _quitConfirmOpen = MutableStateFlow(false)
    val quitConfirmOpen: StateFlow<Boolean> = _quitConfirmOpen.asStateFlow()

    fun openQuitConfirm() {
        if (_shutdownMessage.value != null) return
        _quitConfirmOpen.value = true
    }

    fun closeQuitConfirm() {
        _quitConfirmOpen.value = false
    }

    /**
     * In-app quit (header ✕ → confirm). Prefers [onQuitRequest] (wired by
     * the entry point to graceful shutdown + hard exit); falls back to
     * [beginGracefulShutdown] with no hard exit so the drain still runs.
     */
    fun requestQuit() {
        _quitConfirmOpen.value = false
        val hook = onQuitRequest
        if (hook != null) {
            hook()
        } else {
            beginGracefulShutdown(onExit = {})
        }
    }

    /** Status line for Settings → full sidecar backup (null = never run this session). */
    private val _sidecarBackupStatus = MutableStateFlow<String?>(null)
    val sidecarBackupStatus: StateFlow<String?> = _sidecarBackupStatus.asStateFlow()

    /** True while a manual full sidecar backup is running. */
    private val _sidecarBackupRunning = MutableStateFlow(false)
    val sidecarBackupRunning: StateFlow<Boolean> = _sidecarBackupRunning.asStateFlow()

    /** Status line for Settings → restore from sidecars (T16; null = never run). */
    private val _sidecarRestoreStatus = MutableStateFlow<String?>(null)
    val sidecarRestoreStatus: StateFlow<String?> = _sidecarRestoreStatus.asStateFlow()

    /** True while a manual restore-from-sidecars pass is running. */
    private val _sidecarRestoreRunning = MutableStateFlow(false)
    val sidecarRestoreRunning: StateFlow<Boolean> = _sidecarRestoreRunning.asStateFlow()

    /**
     * Settings → Restore from sidecar.json (T16, user-gated one-shot).
     * Walks library roots and writes sidecar-backed fields into SQL
     * (sidecar wins). Never runs at startup — UI countdown confirms first.
     */
    fun runRestoreFromSidecars() {
        if (_sidecarRestoreRunning.value) return
        _sidecarRestoreRunning.value = true
        _sidecarRestoreStatus.value = "Restoring from sidecars…"
        scope.launch(Dispatchers.IO) {
            try {
                val report = restoreFromSidecars(metadataStore, _settings.value.libraryRoots)
                val msg = buildString {
                    append("Sidecar restore: ")
                    append("${report.songsRestored} restored")
                    if (report.songsUnchanged > 0) {
                        append(" · ${report.songsUnchanged} unchanged")
                    }
                    append(" · ${report.dirsScanned} sidecar file(s)")
                    if (report.invalidSidecars > 0) {
                        append(" · ${report.invalidSidecars} invalid")
                    }
                    if (report.missingAudio > 0) {
                        append(" · ${report.missingAudio} missing audio")
                    }
                    if (report.failed > 0) append(" · ${report.failed} failed")
                }
                _sidecarRestoreStatus.value = msg
                emit(msg)
            } catch (e: Exception) {
                val err = "Sidecar restore failed: ${e.message ?: e::class.simpleName}"
                _sidecarRestoreStatus.value = err
                emit(err)
            } finally {
                _sidecarRestoreRunning.value = false
            }
        }
    }

    /**
     * Settings → rewrite every outdated `slotify-metadata.json` from SQL
     * (T15 full sidecar backup) and drain any pending outbox rows.
     */
    fun runFullSidecarBackup() {
        if (_sidecarBackupRunning.value) return
        _sidecarBackupRunning.value = true
        _sidecarBackupStatus.value = "Rewriting sidecars…"
        scope.launch(Dispatchers.IO) {
            try {
                val (refresh, drained) = backupAndDrainSidecars(metadataStore, sidecarDrain)
                val msg = buildString {
                    append("Sidecar backup: ")
                    append("${refresh.dirsRewritten} rewritten")
                    append(" · ${refresh.dirsUpToDate} up to date")
                    if (drained.written > 0 || drained.skipped > 0) {
                        append(" · drained ${drained.written + drained.skipped}")
                    }
                    if (drained.failed > 0) append(" · ${drained.failed} failed")
                    if (refresh.missingAudio > 0) {
                        append(" · ${refresh.missingAudio} missing audio")
                    }
                }
                _sidecarBackupStatus.value = msg
                emit(msg)
            } catch (e: Exception) {
                val err = "Sidecar backup failed: ${e.message ?: e::class.simpleName}"
                _sidecarBackupStatus.value = err
                emit(err)
            } finally {
                _sidecarBackupRunning.value = false
            }
        }
    }

    /** Playback-failed files — filled in [bootstrapStores] on IO. */
    private var quarantine = Quarantine(emptyList())

    /**
     * True when *we* paused (user toggle, end of queue, failure cap). The
     * playback watchdog only recovers from pauses we did not ask for.
     */

    /** Bumped on every deliberate start/advance so the watchdog grace period restarts. */
    /** Last time playAt/playLogAt started a file — ignores stale Completed. */
    /** Debounce for Linear/Shuffle/Artist mode button (queued multi-taps). */
    /** In-flight user Next/Previous — extra taps are dropped (ANR on multi-press). */

    private companion object {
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
    private val loudnessStore = appLoudnessStore()
    /** Content identity + tags per file — rebind (rename/move) and re-source. */
    val fingerprintsStore = appFingerprintsStore()
    /** Non-mandatory track metadata — SQL `track_metadata` + portable sidecars. */
    private val metadataStore = appMetadataStore()

    /**
     * Canonical write path for [TrackMetadata] (SQL + sidecar outbox, one
     * timestamp). UI/façade call [putMetaForRow] / [putMetaWithSidecar];
     * do not call [MetadataStore.put] from feature code.
     */
    private val metaWriter = TrackMetadataWriter(metadataStore)

    /** T15 outbox drain — pending sidecar writes after commit / crash. */
    private val sidecarDrain = SidecarOutboxDrain(db = { com.slotify.app.db.SlotifyDb.sharedDb() })

    /** Single-key write (no row context) — SQL + sidecar when [path] is a file. */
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
            cancelAlbumSearch = { trackCuration.cancelAlbumSearch() },
            setSearchStatus = { line -> trackCuration.setAlbumSearchStatus(line) },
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

    // ── Track curation (owned by [trackCuration]; T14 · metadata/) ──

    private val trackCuration = TrackCurationService(
        scope = scope,
        host = TrackCurationService.Host(
            musicMeta = musicMeta,
            metadataStore = metadataStore,
            repository = repository,
            getMeta = { row -> getMetaForRow(row) },
            putMeta = { row, meta -> putMetaForRow(row, meta) },
            storageKey = { row -> storageKeyForRow(row) },
            supersedeBootstrapKey = { path, key -> supersedeBootstrapKey(path, key) },
            effectiveArtistName = { t -> effectiveArtistName(t) },
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            writeAudioMetadata = { path, title, artist, album, isrc ->
                writeAudioMetadata(
                    path = path,
                    title = title,
                    artist = artist,
                    album = album,
                    isrc = isrc,
                )
            },
            coverArtReader = { coverArtReader },
            dropCoverArtCache = { path -> coverArtCache.remove(path) },
            reloadCoverArt = { path -> reloadCoverArt(path) },
            embedArt = { path, bytes, force ->
                youtube.embedArt(path, bytes, force = force)
            },
            storeAlbumArt = { artist, album, url, provider, bytes, track, onlyIfMissing ->
                if (onlyIfMissing) {
                    browseArt.storeRemoteAlbumArtIfMissing(
                        artist = artist,
                        album = album,
                        newUrl = url,
                        provider = provider,
                        newBytes = bytes,
                        track = track,
                    )
                } else {
                    browseArt.storeRemoteAlbumArt(
                        artist = artist,
                        album = album,
                        newUrl = url,
                        provider = provider,
                        newBytes = bytes,
                        track = track,
                    )
                }
            },
            albumArtBytesForTrack = { track -> browseArt.albumArtBytesForTrack(track) },
            albumArtUrlForTrack = { track -> browseArt.albumArtUrlForTrack(track) },
            nowPlayingPath = { _nowPlaying.value?.path },
            showMessage = { msg -> showMessage(msg) },
            emit = { emit(it) },
            youtube = youtube,
            isUnderSlotify = { path -> isUnderSlotifyDir(path) },
            refreshCoverArtIfCurrent = { path ->
                val current = _nowPlaying.value?.path
                if (current != null && pathsReferToSameFile(current, path)) {
                    scope.launch { reloadCoverArt(current) }
                }
            },
            moveBrowseArtist = { old, new ->
                runCatching { browseArtStore.moveArtist(old, new) }
            },
            getScanStatus = { _scanStatus.value },
            setScanStatus = { line -> _scanStatus.value = line },
            setTransientStatus = { msg, ttl -> setTransientScanStatus(msg, ttl) },
            settings = { _settings.value },
            metaWriter = metaWriter,
            fingerprintsStore = fingerprintsStore,
        ),
    )

    val albumSearchStatus: StateFlow<String?> = trackCuration.albumSearchStatus

    suspend fun enrichRow(row: ResolvedPlaylistTrack, automatic: Boolean = false): TrackMetadata? =
        trackCuration.enrichRow(row, automatic = automatic)

    suspend fun ensureArtworkForRow(row: ResolvedPlaylistTrack) =
        trackCuration.ensureArtworkForRow(row)

    fun searchArtworkAnywhere(row: ResolvedPlaylistTrack) =
        trackCuration.searchArtworkAnywhere(row)

    fun refetchArtworkFromOtherSource(row: ResolvedPlaylistTrack) =
        trackCuration.refetchArtworkFromOtherSource(row)

    fun rejectArtwork(row: ResolvedPlaylistTrack) = trackCuration.rejectArtwork(row)

    fun forceEmbedArtwork(row: ResolvedPlaylistTrack) =
        trackCuration.forceEmbedArtwork(row)

    fun refreshAlbumName(row: ResolvedPlaylistTrack) =
        trackCuration.refreshAlbumName(row)

    fun clearIdleAlbumSearchStatus() = trackCuration.clearIdleAlbumSearchStatus()

    fun setMetadataTitle(row: ResolvedPlaylistTrack, title: String) =
        trackCuration.setMetadataTitle(row, title)

    fun setMetadataArtist(row: ResolvedPlaylistTrack, artist: String) =
        trackCuration.setMetadataArtist(row, artist)

    fun setMetadataAlbum(row: ResolvedPlaylistTrack, album: String) =
        trackCuration.setMetadataAlbum(row, album)

    fun renameArtist(oldName: String, newName: String): Boolean =
        trackCuration.renameArtist(oldName, newName)

    fun setTrackIsThai(row: ResolvedPlaylistTrack, thai: Boolean) =
        trackCuration.setTrackIsThai(row, thai)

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
            onAlbumArtUpdated = { _, _, tracks ->
                val current = _nowPlaying.value?.path
                for (t in tracks) {
                    coverArtCache.remove(t.filePath)
                    runCatching {
                        coverArtCache.remove(com.slotify.app.data.resolveSymlinkTarget(t.filePath))
                    }
                }
                if (current != null) {
                    coverArtCache.remove(current)
                    scope.launch { reloadCoverArt(current) }
                }
            },
        ),
    )

    /** Bumped when a browse-art fetch lands so list rows can recompose. */
    val browseArtRevision: StateFlow<Int> = browseArt.revision
    val artistLookupStatus: StateFlow<String?> = browseArt.artistLookupStatus
    val artistLookupTarget: StateFlow<String?> = browseArt.artistLookupTarget
    val pendingAlbumArtOverwrite: StateFlow<PendingAlbumArtOverwrite?> =
        browseArt.pendingAlbumArtOverwrite

    fun artistPhotoUrl(artist: String): String? = browseArt.artistPhotoUrl(artist)

    fun artistBio(artist: String): String? = browseArt.artistBio(artist)

    fun albumArtUrl(artist: String, album: String): String? =
        browseArt.albumArtUrl(artist, album)

    suspend fun albumArtBytesForTrack(track: LocalTrack): ByteArray? =
        browseArt.albumArtBytesForTrack(track)

    suspend fun collectAlbumArtCandidates(track: LocalTrack): List<String> =
        browseArt.collectAlbumArtCandidates(track)

    fun setAlbumArt(artist: String, album: String, url: String, track: LocalTrack? = null) =
        browseArt.setAlbumArt(artist, album, url, track = track)

    fun resolveAlbumArtOverwrite(overwrite: Boolean) =
        browseArt.resolveAlbumArtOverwrite(overwrite)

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

    /** Cooperative stop for graceful shutdown. */
    private val inFlightLibraryMetaKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun trackHasValidAlbum(track: LocalTrack, meta: com.slotify.app.metadata.TrackMetadata?): Boolean {
        val stored = meta?.album?.trim().orEmpty()
        if (stored.isNotEmpty() && meta != null && !meta.isAlbumBanned(stored) &&
            !stored.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)
        ) {
            return true
        }
        val effective = trackPanel.effectiveAlbumName(track)
            ?.takeIf { !it.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true) }
        return effective != null
    }

    /**
     * After [player.load]: ensure browse art for this track. Metadata comes
     * from SQL only — never import directory sidecars on the play path.
     */
    private fun kickPlaybackMetadata(entry: QueueEntry) {
        scope.launch(Dispatchers.IO) {
            val canonical = canonicalTrackKey(entry.path)
            val track = _library.value.find { t ->
                t.filePath == entry.path ||
                    com.slotify.app.data.resolveSymlinkTarget(t.filePath) == entry.path
            } ?: return@launch
            val hit = metadataStore.get(canonical)
            if (hit != null) {
                if (trackCuration.hasAlbumAndArt(track, hit)) return@launch
                runCatching { ensureArtworkForRow(panelRow(track)) }
                return@launch
            }
            // SQL miss → target only if track lacks album or art.
            ensureLibraryTracksMeta(listOf(track))
        }
    }

    /**
     * Fill [TrackMetadata] for library tracks that actually lack album or art.
     * Tracks that already carry both a valid album and art (SQL, BrowseArtStore,
     * or local `.cover.jpg`/embedded) are skipped completely so opening an album
     * or playing a track never triggers unnecessary provider searches.
     * **SQL + network only** — no directory sidecar import.
     */
    fun ensureLibraryTracksMeta(tracks: List<LocalTrack>) {
        scope.launch(Dispatchers.IO) {
            val missing = tracks.filter { t ->
                val key = canonicalTrackKey(t.filePath)
                if (key in inFlightLibraryMetaKeys) return@filter false
                val meta = metadataStore.get(key)
                if (trackCuration.hasAlbumAndArt(t, meta)) return@filter false
                val hasAlbum = trackHasValidAlbum(t, meta)
                // Already has album and metadata art rejected → user opted out of art.
                if (hasAlbum && meta?.artworkRejected == true) return@filter false
                // If a SQL row already exists (e.g. prior enrich found nothing) and art was
                // already attempted this session, don't re-hit providers on every view/play.
                if (meta != null && hasAlbum && trackCuration.autoArtAlreadyAttempted(t.filePath)) {
                    return@filter false
                }
                true
            }
            if (missing.isEmpty()) return@launch
            val claimed = missing.filter { inFlightLibraryMetaKeys.add(canonicalTrackKey(it.filePath)) }
            if (claimed.isEmpty()) return@launch
            try {
                for (t in claimed) {
                    val key = canonicalTrackKey(t.filePath)
                    val meta = metadataStore.get(key)
                    if (trackCuration.hasAlbumAndArt(t, meta)) continue
                    val hasAlbum = trackHasValidAlbum(t, meta)
                    if (hasAlbum && meta?.artworkRejected == true) continue
                    if (hasAlbum) trackCuration.markAutoArtAttempted(t.filePath)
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
                        trackKey = key,
                        title = cleanedTitle,
                        artist = t.displayArtist.takeIf { it != "Unknown artist" } ?: "",
                        album = trackPanel.effectiveAlbumName(t) ?: t.album,
                        isrc = t.isrc ?: "",
                    )
                }
                withContext(Dispatchers.IO) { repository.saveLibrary(_library.value) }
            } finally {
                for (t in claimed) {
                    inFlightLibraryMetaKeys.remove(canonicalTrackKey(t.filePath))
                }
            }
        }
    }

    // ── Panel / seed artists / fill-empty (owned by [trackPanel]; T1 · metadata/) ──

    private val trackPanel = TrackPanelService(
        scope = scope,
        host = TrackPanelService.Host(
            metadataStore = metadataStore,
            metaWriter = metaWriter,
            musicMeta = musicMeta,
            repository = repository,
            playlists = { _playlists.value },
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            settings = { _settings.value },
            getMetaForRow = { row -> getMetaForRow(row) },
            putMetaForRow = { row, meta -> putMetaForRow(row, meta) },
            emit = { emit(it) },
            enrichRow = { row, automatic -> trackCuration.enrichRow(row, automatic = automatic) },
        ),
    )

    /** In-flight playlist metadata backfill / find-empty (info panel progress). */
    val metadataBatchStatus: StateFlow<String?> get() = trackPanel.metadataBatchStatus

    fun panelTrackKey(track: LocalTrack): String = trackPanel.panelTrackKey(track)

    fun panelRow(track: LocalTrack): ResolvedPlaylistTrack = trackPanel.panelRow(track)

    fun effectiveAlbumName(track: LocalTrack): String? = trackPanel.effectiveAlbumName(track)

    fun effectiveArtistName(track: LocalTrack): String = trackPanel.effectiveArtistName(track)

    fun ensureArtistListParsed(row: ResolvedPlaylistTrack) =
        trackPanel.ensureArtistListParsed(row)

    fun seedCanonicalArtists(tracks: List<LocalTrack>): Int =
        trackPanel.seedCanonicalArtists(tracks)

    fun seedCanonicalArtistsAsync(tracks: List<LocalTrack>) =
        trackPanel.seedCanonicalArtistsAsync(tracks)

    fun libraryTracksForBrowse(tracks: List<LocalTrack>): List<LocalTrack> =
        trackPanel.libraryTracksForBrowse(tracks)

    // ── Artists browse cache (survives Library tab disposal) ──
    // LibraryScreen is torn down on tab switch; plain remember lost the
    // groups every visit → “Loading artists…” pause. Cache lives here.

    private data class BrowseCacheKey(
        val basePaths: List<String>,
        val metaRev: Int,
        val browseArtRev: Int,
    )

    private data class BrowseCacheValue(
        val tracks: List<LocalTrack>,
        val groups: List<ArtistGroup>,
    )

    private var browseCacheKey: BrowseCacheKey? = null
    private var browseCacheValue: BrowseCacheValue? = null
    private val _browseReady = MutableStateFlow(false)
    /** True once the first (or cached) artists/tracks browse pass has landed. */
    val browseReady: StateFlow<Boolean> = _browseReady.asStateFlow()
    private val _browseTracks = MutableStateFlow<List<LocalTrack>>(emptyList())
    val browseTracks: StateFlow<List<LocalTrack>> = _browseTracks.asStateFlow()
    private val _artistGroups = MutableStateFlow<List<ArtistGroup>>(emptyList())
    val artistGroups: StateFlow<List<ArtistGroup>> = _artistGroups.asStateFlow()

    /**
     * Rebuild Tracks/Artists browse rows. Returns immediately when [base],
     * [metaRev], and [browseArtRev] match the cache (tab re-entry is free).
     * Runs grouping off the main thread.
     */
    suspend fun rebuildBrowse(
        base: List<LocalTrack>,
        metaRev: Int,
        browseArtRev: Int,
    ) {
        val key = BrowseCacheKey(
            basePaths = base.map { it.filePath },
            metaRev = metaRev,
            browseArtRev = browseArtRev,
        )
        val cached = browseCacheValue
        if (cached != null && browseCacheKey == key) {
            _browseTracks.value = cached.tracks
            _artistGroups.value = cached.groups
            _browseReady.value = true
            return
        }
        val browsed = withContext(Dispatchers.Default) {
            trackPanel.libraryTracksForBrowse(base)
        }
        val groups = withContext(Dispatchers.Default) {
            groupLibraryByArtist(browsed)
        }
        browseCacheKey = key
        browseCacheValue = BrowseCacheValue(browsed, groups)
        _browseTracks.value = browsed
        _artistGroups.value = groups
        _browseReady.value = true
    }

    fun togglePlaylistMetadataBackfill(playlistId: String) =
        trackPanel.togglePlaylistMetadataBackfill(playlistId)

    fun findEmptyFieldsForTrack(track: LocalTrack) =
        trackPanel.findEmptyFieldsForTrack(track)

    fun toggleMemberMetadataFillEmpty(tracks: List<LocalTrack>, memberLabel: String) =
        trackPanel.toggleMemberMetadataFillEmpty(tracks, memberLabel)

    /**
     * Load art for the backdrop: track `.cover.jpg` → track embedded art →
     * known album's single artwork (BrowseArtStore / sibling track fallback).
     */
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
            val ownBytes = resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
            val bytes = ownBytes?.takeIf { it.isNotEmpty() } ?: resolveAlbumFallbackBytes(path)
            bytes?.let { raw -> runCatching { raw.decodeToImageBitmap() }.getOrNull() }
        }
        if (art != null) coverArtCache.put(path, art)
        if (nowPlaying.value?.path == path) _coverArt.value = art
    }

    /** Resolve the single album artwork for a track whose own file has no art. */
    private suspend fun resolveAlbumFallbackBytes(path: String): ByteArray? {
        val track = _library.value.find { t ->
            pathsReferToSameFile(t.filePath, path)
        }
        if (track != null) {
            return browseArt.albumArtBytesForTrack(track)
        }
        val np = _nowPlaying.value?.takeIf { pathsReferToSameFile(it.path, path) } ?: return null
        val artist = np.artist.trim()
        val album = metadataStore.get(canonicalTrackKey(path))?.album?.trim().orEmpty()
        if (artist.isEmpty() || artist.equals(com.slotify.app.library.UNKNOWN_ARTIST, ignoreCase = true)) {
            return null
        }
        if (album.isEmpty() || album.equals(com.slotify.app.library.UNKNOWN_ALBUM, ignoreCase = true)) {
            return null
        }
        return browseArt.albumArtBytes(artist, album)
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
        val useRust = usesRustWaveform(_settings.value.waveformEngine)
        waveformJob = scope.launch(Dispatchers.Default) {
            val data = analyseFileWaveform(path, useRust = useRust) ?: return@launch
            withContext(Dispatchers.IO) {
                runCatching { waveformStore.put(path, data) }
            }
            if (nowPlaying.value?.path == path) {
                _waveformData.value = data
            }
        }
    }

    /**
     * Pre-build seek-bar graphs for the next [limit] Up Next tracks so the
     * next track draws immediately. Android: [WaveformRamCache] holds PCM
     * (byte-capped LRU) for analysis; purge on track end. Linux: OS page cache.
     */
    private var waveLookaheadJob: Job? = null

    fun kickWaveformLookahead(limit: Int = 10) {
        if (waveLookaheadJob?.isActive == true) return
        waveLookaheadJob = scope.launch(Dispatchers.Default) {
            val paths = playback.upcomingPaths(limit)
            val useRust = usesRustWaveform(_settings.value.waveformEngine)
            for (p in paths) {
                if (waveformStore.get(p) != null) continue
                val data = analyseFileWaveform(p, useRust = useRust) ?: continue
                withContext(Dispatchers.IO) {
                    runCatching { waveformStore.put(p, data) }
                }
            }
        }
    }

    /** Drop pinned PCM for [path] after playback ends (Android RAM). */
    fun purgeWaveformRam(path: String?) {
        if (path.isNullOrBlank()) return
        WaveformRamCache.remove(path)
    }

    /** True when [path] sits inside the Slotify-managed folder (or a subdir). */
    private fun isUnderSlotifyDir(path: String): Boolean {
        val raw = com.slotify.app.data.defaultSlotifyMusicDir()
        val root = runCatching { java.io.File(raw).canonicalPath }.getOrDefault(raw)
        val canon = runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)
        return canon == root || canon.startsWith("$root/")
    }

    /** Debounced playback.json write after lock-screen / UI scrub seeks. */

    /** Fire-and-forget analysis for one new download (no status UI). */
    private val _loudnessStatus = MutableStateFlow<String?>(null)
    /** Backfill progress (Playlist detail line). Terminal statuses start with “Loudness”. */
    val loudnessStatus: StateFlow<String?> = _loudnessStatus.asStateFlow()

    private var loudnessJob: Job? = null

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

    // zipImportStatus / zipExportStatus re-exported from playlistIo (T14)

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
     * the caller) starting at [fromIndex]. Radio status clears; loudness
     * lookahead still runs on the materialized album queue (Up Next chips).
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

    private val playback: PlaybackController = PlaybackController(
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
            clearMetaplaySession = { metaplaySession.clearMetaplaySession() },
            topUpMetaplay = { metaplaySession.topUpMetaplay() },
            kickMetaplayLoudness = { metaplaySession.kickMetaplayLoudness() },
            kickPlaybackMetadata = { entry -> kickPlaybackMetadata(entry) },
            healMissingMatches = { id -> pathRebind.healMissingMatches(id) },
            applyLoudnessToPlayer = { path -> applyLoudnessToPlayer(path) },
            recomputeSessionLoudnessMean = { recomputeSessionLoudnessMean() },
            recomputeActivePlaylistMean = { recomputeActivePlaylistProfileIfActive() },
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
        // Crash recovery only: finish any pending outbox rows (metadata commit
        // without FS write). Full sidecar backup is Settings → user-initiated.
        scope.launch(Dispatchers.IO) {
            runCatching { sidecarDrain.drainUntilIdle() }
        }
        // Playback flows load in PlaybackController.loadPlaybackIntoFlows (second init).
        scope.launch {
            player.events.collect { event ->
                when (event) {
                    PlayerEvent.Completed -> {
                        failureService.resetFailureStreak()
                        val snap = player.snapshot.value
                        val np = _nowPlaying.value
                        // PCM for this track is done — free Android RAM (page cache
                        // handles Linux). Graph stays in WaveformStore.
                        purgeWaveformRam(snap.currentPath ?: np?.path)
                        // Stale completion: we already left this file (double-fire
                        // or late callback after the next load) — do not advance again.
                        val leftFile = np != null && snap.currentPath != null &&
                            !pathsReferToSameFile(snap.currentPath, np.path)
                        val justStarted = nowMs() - playback.lastPlayAtMs < 700L
                        if (leftFile || justStarted) return@collect
                        playback.scheduleAdvancePublic(1, fromUser = false, auto = true)
                    }
                    is PlayerEvent.Failed -> failureService.handlePlaybackFailure(event)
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
                    failureService.resetFailureStreak()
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
                // Keep queue loudness prep alive even if the job completed/cancelled
                // quietly — Radio, playlist, **or** album/artist/library queue.
                if (supportsLoudnessBalance() && playback.loudnessLookaheadSessionActive()) {
                    if (metaplayManager.isActive) {
                        if (!metaplayManager.loudnessDraining()) {
                            metaplaySession.kickMetaplayLoudness()
                        }
                    } else if (playback.radioLookaheadActive() != true) {
                        playback.kickRadioLookaheadPublic()
                    }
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
                if (!supportsLoudnessBalance()) continue
                if (!playback.loudnessLookaheadSessionActive()) continue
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
                    kickWaveformLookahead()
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
                // T18: drop leftover JSON→SQL migration sources (not settings.json,
                // not music-dir sidecars). All installs are on SQL already.
                purgeObsoleteMigrationJson()

                val hadIndex = repository.hasLibraryIndex()
                val fromMusicDir = publishStoresFromSql()

                // Unblock the loading screen BEFORE any scan/match work.
                _storesReady.value = true

                // Fold historical remote/panel keys into canonical path keys
                // (one durable row per matched file; old keys deleted).
                upgradeMetadataKeysNow()

                // P1 pre-warm: first paint stays free; group/browse + path memo
                // fill off Main/Default so Library tab opens warm.
                scope.launch {
                    delay(150)
                    val lib = _library.value
                    if (lib.isNotEmpty()) {
                        val base = lib.distinctBy { it.filePath }
                        // Canonical artist seed + browse groups off the UI thread.
                        runCatching { seedCanonicalArtistsAsync(base) }
                        runCatching {
                            rebuildBrowse(base, metadataRevision.value, browseArtRevision.value)
                        }
                    }
                }

                // First run with no index: scan. Music-dir playlists: rematch off the UI thread.
                if (!hadIndex && _settings.value.libraryRoots.isNotEmpty()) {
                    scanLibrary()
                } else if (fromMusicDir && _library.value.isNotEmpty() && _playlists.value.isNotEmpty()) {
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

    /**
     * Load operational stores from SQL (hard cutover). Returns true when
     * playlists were imported from the portable Music-root file this pass.
     * Off Main — call from IO.
     */
    private suspend fun publishStoresFromSql(): Boolean {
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
        // Parse loudness off Main — first row chip / applyLoudness used to
        // parse hundreds of KB on the UI thread (Library ANR).
        runCatching { loudnessStore.load() }

        quarantine = Quarantine(quarantined)
        com.slotify.app.library.PathMemo.clear()
        _library.value = library
        _playlists.value = playlists
        metaplayManager.load(metaplays)
        playlistsFromMusicDir = fromMusicDir
        _manualLinks.value = manual
        playback.adoptPlaybackStore(store)
        return fromMusicDir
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
        val prev = repository.loadSettings()
        val next = transform(prev)
        _settings.value = next
        if (next.dynamicsEngine != prev.dynamicsEngine) {
            notifyDynamicsEngine(next.dynamicsEngine)
        }
        scope.launch { repository.saveSettings(next) }
    }

    // ── Desktop window geometry (settings.json; Android ignores) ──

    private var pendingWindowGeom: WindowGeom? = null
    private var windowGeomJob: kotlinx.coroutines.Job? = null

    /**
     * Coalesce AWT resize/move bursts into one settings write (~500ms quiet).
     * Not a geometry poll — only runs in response to real window events.
     */
    fun noteDesktopWindowGeometry(x: Int, y: Int, w: Int, h: Int) {
        if (w < 200 || h < 200) return
        val cur = _settings.value
        if (cur.windowWidth == w && cur.windowHeight == h &&
            cur.windowX == x && cur.windowY == y
        ) {
            pendingWindowGeom = null
            windowGeomJob?.cancel()
            windowGeomJob = null
            return
        }
        pendingWindowGeom = WindowGeom(x, y, w, h)
        windowGeomJob?.cancel()
        windowGeomJob = scope.launch {
            kotlinx.coroutines.delay(500)
            val g = pendingWindowGeom
            pendingWindowGeom = null
            if (g != null) persistWindowGeom(g)
        }
    }

    /**
     * Synchronous settings write for pending window geometry — called on the
     * close path so a quit cannot race the debounced save and lose the box.
     */
    fun flushDesktopWindowGeometry() {
        windowGeomJob?.cancel()
        windowGeomJob = null
        val g = pendingWindowGeom ?: return
        pendingWindowGeom = null
        val cur = repository.loadSettings()
        if (cur.windowWidth == g.w && cur.windowHeight == g.h &&
            cur.windowX == g.x && cur.windowY == g.y
        ) {
            return
        }
        val next = cur.copy(
            windowX = g.x,
            windowY = g.y,
            windowWidth = g.w,
            windowHeight = g.h,
        )
        _settings.value = next
        runCatching { repository.saveSettings(next) }
    }

    private fun persistWindowGeom(g: WindowGeom) {
        val cur = repository.loadSettings()
        if (cur.windowWidth == g.w && cur.windowHeight == g.h &&
            cur.windowX == g.x && cur.windowY == g.y
        ) {
            return
        }
        val next = cur.copy(
            windowX = g.x,
            windowY = g.y,
            windowWidth = g.w,
            windowHeight = g.h,
        )
        _settings.value = next
        scope.launch(Dispatchers.IO) { repository.saveSettings(next) }
    }

    // ── YouTube cookies.txt (NOT Spotify browser sp_dc) ──
    // Slice ownership: YoutubeFetchCoordinator (S7a). AppCoordinator keeps the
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

    /** SAF/desktop pick → private copy. Replaces any previous cookies source. */
    fun importYoutubeCookiesFromPicker() = youtubeFetch.importCookiesFromPicker()

    /** Paste Netscape cookies.txt text → private copy. Replaces any previous cookies source. */
    fun importYoutubeCookiesFromText(body: String) = youtubeFetch.importCookiesFromText(body)

    /** Save in-app browser popup cookies + matching User-Agent. Replaces any imported file. */
    fun saveYoutubeCookiesFromBrowser(netscapeBody: String, userAgent: String) =
        youtubeFetch.saveCookiesFromBrowser(netscapeBody, userAgent)

    /** Delete the private cookies copy (yt-dlp then runs unauthenticated). */
    fun clearYoutubeCookiesFromSettings() = youtubeFetch.clearCookies()

    /** Absolute private path for yt-dlp `cookiefile` (null = unauthenticated). */
    fun youtubeCookiesPathForYtDlp(): String? = youtubeFetch.cookiesPathForYtDlp()

    /** Matching browser User-Agent when in-app browser cookies are active; else null. */
    fun youtubeCookiesUserAgentForYtDlp(): String? = youtubeFetch.cookiesUserAgentForYtDlp()

    /** Active mutually exclusive cookies source mode. */
    fun youtubeCookiesMode() = youtubeFetch.cookiesMode()

    /** True when this platform supports the in-app browser cookies popup. */
    fun youtubeCookiesBrowserSupported(): Boolean = youtubeFetch.cookiesBrowserSupported()

    // ── Spotify fetch slice (T63.1) ──
    // Slice ownership: SpotifyFetchCoordinator. AppCoordinator keeps the public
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
                playlistIo.mergePortablePinsForPlaylist(playlist.id)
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
    // wrappers keep the existing AppCoordinator API for Settings / downloadIndexAndPin.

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

    // ── Playlist JSON/zip IO (owned by [playlistIo]; T14) ──

    private val playlistIo = PlaylistIoService(
        scope = scope,
        host = PlaylistIoService.Host(
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            settings = { _settings.value },
            updateSettings = { transform -> updateSettings(transform) },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            repository = repository,
            emit = { emit(it) },
            matchPlaylist = { id -> matchPlaylist(id) },
            openPlaylist = { id -> openPlaylist(id) },
            withRowFingerprints = { rows -> withRowFingerprints(rows) },
            metaWriter = metaWriter,
            metadataStore = metadataStore,
            fingerprintsStore = fingerprintsStore,
            loudnessStore = loudnessStore,
            readTrack = { path -> scanner.readTrack(path) },
            readExternalText = { path ->
                com.slotify.app.data.readExternalTextOrNull(path)
            },
            openExternalStream = { path ->
                com.slotify.app.data.openExternalInputStream(path)
            },
            portableSearchDirs = { com.slotify.app.data.portableJsonSearchDirs() },
            pickPlaylistJsonFile = {
                runCatching { com.slotify.app.platform.pickPlaylistJsonFile() }.getOrNull()
            },
            pickPlaylistZipFile = {
                runCatching { com.slotify.app.platform.pickPlaylistZipFile() }.getOrNull()
            },
            pickDirectory = { dir ->
                runCatching { com.slotify.app.platform.pickDirectory(dir) }.getOrNull()
            },
            loadPortableManualLinks = {
                runCatching { repository.loadManualLinksFromMusicDir() }.getOrNull()
            },
            savePortableManualLinks = { links ->
                runCatching { repository.saveManualLinksToMusicDir(links) }
            },
            savePlaylistsPortable = { list ->
                runCatching { repository.savePlaylistsToMusicDir(list) }
            },
            chooseExportDir = {
                _settings.value.playlistExportDir.ifBlank {
                    com.slotify.app.data.portableJsonExportDir()
                }
            },
            getScanStatus = { _scanStatus.value },
            setScanStatus = { line -> _scanStatus.value = line },
            getImportStatus = { _importStatus.value },
            setImportStatus = { line -> _importStatus.value = line },
            rematchAll = { rematchAll() },
        ),
    )

    val zipImportStatus: StateFlow<String?> = playlistIo.zipImportStatus
    val zipExportStatus: StateFlow<String?> = playlistIo.zipExportStatus

    fun importFromJsonFile(path: String) = playlistIo.importFromJsonFile(path)

    fun pickAndImportPlaylistJson() = playlistIo.pickAndImportPlaylistJson()

    fun importPlaylistJsonByName(fileName: String) =
        playlistIo.importPlaylistJsonByName(fileName)

    fun importPlaylistZip(path: String) = playlistIo.importPlaylistZip(path)

    fun pickAndImportPlaylistZip() = playlistIo.pickAndImportPlaylistZip()

    fun importPlaylistsFromMusicDir() = playlistIo.importPlaylistsFromMusicDir()

    fun exportPlaylistsToMusicDir() = playlistIo.exportPlaylistsToMusicDir()

    fun exportPlaylistZip(playlistId: String, withFiles: Boolean) =
        playlistIo.exportPlaylistZip(playlistId, withFiles)

    fun playlistExportDir(): String = playlistIo.playlistExportDir()

    fun choosePlaylistExportDir() = playlistIo.choosePlaylistExportDir()


    // ── Playlist trash (owned by [playlistTrash]; T2.6) ──

    private val playlistTrash = PlaylistTrashService(
        scope = scope,
        host = PlaylistTrashService.Host(
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            repository = repository,
            emit = { emit(it) },
            detailPlaylistId = { _ui.value.detailPlaylistId },
            closePlaylistDetail = { closePlaylistDetail() },
            stopPlaybackIfActive = { id ->
                if (playback.activePlaylistIdValue == id) {
                    playback.persistPlaybackProgressPublic()
                    playback.intentionalPause = true
                    player.pause()
                    playback.activePlaylistIdValue = null
                }
            },
            scrubPlaybackStore = { ids ->
                playback.playbackStore = playback.playbackStore.copy(
                    byPlaylist = playback.playbackStore.byPlaylist - ids,
                    activePlaylistId = playback.playbackStore.activePlaylistId
                        ?.takeIf { it !in ids },
                )
                scope.launch {
                    withContext(Dispatchers.IO) {
                        repository.savePlayback(playback.playbackStore)
                    }
                }
            },
        ),
    )

    fun deletePlaylist(id: String) = playlistTrash.deletePlaylist(id)

    fun togglePlaylistMarkForDelete(id: String) =
        playlistTrash.togglePlaylistMarkForDelete(id)

    fun deleteMarkedPlaylists() = playlistTrash.deleteMarkedPlaylists()

    fun restorePlaylistFromTrash(id: String) =
        playlistTrash.restorePlaylistFromTrash(id)

    fun trashOnlyAudioPaths(): Set<String> = playlistTrash.trashOnlyAudioPaths()

    fun emptyTrash(deleteUniqueAudio: Boolean = false) =
        playlistTrash.emptyTrash(deleteUniqueAudio)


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
            // Drop every marked path from memory + SQL (saveLibrary only upserts —
            // without an explicit delete the mark=DELETE rows survived restart).
            val gone = marked.map { it.filePath }.toSet()
            _library.value = _library.value.filterNot { it.filePath in gone }
            withContext(Dispatchers.IO) {
                val db = com.slotify.app.db.SlotifyDb.sharedDb()
                for (path in gone) {
                    runCatching { db.deleteLocalTrack(path) }
                }
                repository.saveLibrary(_library.value)
            }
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

    // ── Playback failure / quarantine / file ops (owned by [failureService]; T4) ──

    private val failureService = PlaybackFailureService(
        scope = scope,
        host = PlaybackFailureService.Host(
            queue = playbackQueue,
            nowPlayingPath = { _nowPlaying.value?.path },
            nowPlayingTitle = { _nowPlaying.value?.title },
            playerPause = { player.pause() },
            setIntentionalPause = { v -> playback.intentionalPause = v },
            playAtPublic = { i -> playback.playAtPublic(i) },
            advancePublic = { steps, auto -> playback.advancePublic(steps, auto = auto) },
            persistPlaybackProgressPublic = { playback.persistPlaybackProgressPublic() },
            emit = { emit(it) },
            tryEmitMessage = { msg -> _messages.tryEmit(msg) },
            quarantine = quarantine,
            repository = repository,
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            setScanStatus = { line -> _scanStatus.value = line },
            setTransientStatus = { msg, ttl -> setTransientScanStatus(msg, ttl) },
            showMessage = { msg -> showMessage(msg) },
            rebindAudioPath = { old, new -> pathRebind.rebindAudioPath(old, new) },
        ),
    )

    fun moveTracksToDirectory(filePaths: List<String>, destDir: String) =
        failureService.moveTracksToDirectory(filePaths, destDir)

    private suspend fun clearManualHold(playlistId: String, trackKey: String) =
        failureService.clearManualHold(playlistId, trackKey)

    private fun nowMs(): Long = nowEpochMs()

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

    // ── MetaPlay session + playlist rows (T14) ──

    private val metaplaySession: MetaplaySessionService = MetaplaySessionService(
        scope = scope,
        host = MetaplaySessionService.Host(
            manager = metaplayManager,
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            library = { _library.value },
            repository = repository,
            emit = { emit(it) },
            playback = playback,
            queue = playbackQueue,
            effectiveArtistName = { t -> effectiveArtistName(t) },
            effectiveAlbumName = { t -> effectiveAlbumName(t) },
            importYoutubePlaylistInto = { id, url ->
                importYoutubePlaylistInto(id, url)
            },
            recomputeSessionLoudnessMean = { recomputeSessionLoudnessMean() },
            upNextMinTracks = UP_NEXT_MIN_TRACKS,
            metaplayLoudnessHost = metaplayLoudnessHost,
        ),
    )

    private val playlistRows = PlaylistRowService(
        scope = scope,
        host = PlaylistRowService.Host(
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            repository = repository,
            emit = { emit(it) },
        ),
    )

    fun createMetaplay(name: String): String? = metaplaySession.createMetaplay(name)

    fun addTrackToMetaplay(metaplayId: String, track: LocalTrack) =
        metaplaySession.addTrackToMetaplay(metaplayId, track)

    fun addMemberToMetaplay(
        metaplayId: String,
        kind: MetaplayMemberKind,
        ref: String,
        label: String,
        albumArtist: String? = null,
    ) = metaplaySession.addMemberToMetaplay(metaplayId, kind, ref, label, albumArtist)

    fun cycleMetaplayMode(metaplayId: String) = metaplaySession.cycleMetaplayMode(metaplayId)

    fun metaplayModeLabel(mode: MetaplayMode): String = metaplaySession.metaplayModeLabel(mode)

    fun metaplayMembersForView(metaplayId: String): List<com.slotify.app.data.MetaplayMemberTracks> =
        metaplaySession.metaplayMembersForView(metaplayId)

    fun addYoutubeResultToMetaplay(
        metaplayId: String,
        result: com.slotify.app.youtube.YoutubeSearchResult,
    ) = metaplaySession.addYoutubeResultToMetaplay(metaplayId, result)

    fun importYoutubePlaylistAsMetaplayMember(metaplayId: String, url: String) =
        metaplaySession.importYoutubePlaylistAsMetaplayMember(metaplayId, url)

    fun playMetaplay(metaplayId: String, startWith: LocalTrack? = null) =
        metaplaySession.playMetaplay(metaplayId, startWith)

    fun toggleMetaplayPlay(metaplayId: String) =
        metaplaySession.toggleMetaplayPlay(metaplayId)

    fun playMetaplayTrack(metaplayId: String, track: LocalTrack) =
        metaplaySession.playMetaplayTrack(metaplayId, track)

    fun setPlaylistRowMark(playlistId: String, trackKey: String, mark: RowMark?) =
        playlistRows.setPlaylistRowMark(playlistId, trackKey, mark)

    fun deletePlaylistRow(playlistId: String, trackKey: String) =
        playlistRows.deletePlaylistRow(playlistId, trackKey)

    fun deleteMarkedTracks(playlistId: String) = playlistRows.deleteMarkedTracks(playlistId)

    // ── Manual file links (owned by [linkFiles]; T2.6) ──

    private val linkFiles = LinkFileService(
        scope = scope,
        host = LinkFileService.Host(
            playlists = { _playlists.value },
            updatePlaylists = { list -> _playlists.value = list },
            library = { _library.value },
            updateLibrary = { list -> _library.value = list },
            manualLinks = { _manualLinks.value },
            updateManualLinks = { links -> _manualLinks.value = links },
            repository = repository,
            matchPlaylist = { id -> matchPlaylist(id) },
            emit = { emit(it) },
            getScanStatus = { _scanStatus.value },
            setScanStatus = { line -> _scanStatus.value = line },
            pickAudioFile = { dir -> pickAudioFile(dir) },
            libraryRoots = { _settings.value.libraryRoots },
            readTrack = { path -> scanner.readTrack(path) },
            quarantine = quarantine,
            clearManualHold = { id, key -> clearManualHold(id, key) },
            linkFillStatus = { _linkFillStatus.value },
            setLinkFillStatus = { line -> _linkFillStatus.value = line },
            linkFillRunning = { _linkFillRunning.value },
            setLinkFillRunning = { v -> _linkFillRunning.value = v },
        ),
    )

    fun stagePlaylistFilesAsSymlinks(playlistId: String? = null) =
        linkFiles.stagePlaylistFilesAsSymlinks(playlistId)

    fun linkTrackToFileFromPicker(playlistId: String, trackKey: String) =
        linkFiles.linkTrackToFileFromPicker(playlistId, trackKey)

    fun linkTrackToFile(playlistId: String, trackKey: String, path: String) =
        linkFiles.linkTrackToFile(playlistId, trackKey, path)

    fun unlinkTrackFile(playlistId: String, trackKey: String) =
        linkFiles.unlinkTrackFile(playlistId, trackKey)

    suspend fun prepareRedoYoutubeMatch(playlistId: String, trackKey: String) =
        linkFiles.prepareRedoYoutubeMatch(playlistId, trackKey)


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

    /** Start the currently opened MetaPlay or playlist from an idle player bar. */
    fun playIdleContext() {
        val metaId = _ui.value.detailMetaplayId
        if (metaId != null) {
            playMetaplay(metaId)
            return
        }
        val plId = _ui.value.detailPlaylistId
        if (plId != null) {
            playPlaylist(plId, 0)
        }
    }

    fun seekTo(positionMs: Long) = playback.seekTo(positionMs)

    fun playQueueItem(index: Int) = playback.playQueueItem(index)

    fun playLogItem(index: Int) = playback.playLogItem(index)

    fun removeQueueItem(index: Int) = playback.removeQueueItem(index)

    fun moveQueueItem(from: Int, to: Int) = playback.moveQueueItem(from, to)

    fun loudnessChipForPath(path: String): Int? = playback.loudnessChipForPath(path)

    fun ensureLoudnessForTracks(tracks: List<LocalTrack>) =
        playback.ensureLoudnessForTracks(tracks)

    /**
     * T18: delete operational JSON that only existed for the JSON→SQL
     * migrator (and its `legacy_json/` archive). Keeps `settings.json`,
     * `slotify.db*`, and music-dir sidecars / portable playlist mirrors.
     */
    private fun purgeObsoleteMigrationJson() {
        val dir = File(AppFiles.dataDirPath())
        if (!dir.isDirectory) return
        val operationalFiles = listOf(
            AppRepository.LIBRARY_FILE,
            AppRepository.PLAYLISTS_FILE,
            AppRepository.MANUAL_LINKS_FILE,
            AppRepository.QUARANTINE_FILE,
            AppRepository.PLAYBACK_FILE,
            AppRepository.META_PLAY_FILE,
            AppRepository.ALBUM_META_FILE,
            "fingerprints.json",
            "loudness.json",
            "waveform.json",
            "artists.json",
            "albums.json",
        )
        var removed = 0
        for (name in operationalFiles) {
            val f = File(dir, name)
            if (f.isFile && f.delete()) removed++
        }
        // Legacy shard dir (name only — never a sidecar path).
        val shards = File(dir, "metadata")
        if (shards.isDirectory && shards.deleteRecursively()) removed++
        val legacy = File(dir, "legacy_json")
        if (legacy.isDirectory && legacy.deleteRecursively()) removed++
    }

    // ── UI façades (T6): no direct store/player/youtube access from ui/ ──

    /** Player transport snapshot (play/pause/position) for bars and dialogs. */
    val playerSnapshot: StateFlow<PlayerSnapshot> get() = player.snapshot

    /** Android limiter gain-reduction meter 0..1 (desktop 0). */
    val reductionMeter: StateFlow<Float> get() = player.reductionMeter

    /** Bumped when SQL metadata / sidecars change — UI recomposes rows. */
    val metadataRevision: StateFlow<Int> get() = metadataStore.revision

    /** Stored metadata for a trackKey (null = never fetched). */
    fun metadataFor(trackKey: String): TrackMetadata? = metadataStore.get(trackKey)

    /** Timed/plain lyrics for the player-bar title row. */
    fun lyricsFor(trackKey: String): String? = metadataStore.get(trackKey)?.lyrics

    /** Bumped when loudness.json analysis/correction changes. */
    val loudnessRevision: StateFlow<Int> get() = loudnessStore.revision

    /** Per-track loudness analysis + correction mode (chip / detail sheet). */
    fun loudnessFor(path: String): TrackLoudness? = loudnessStore.track(path)

    /** Persist per-track correction mode from the loudness detail dialog. */
    fun setLoudnessCorrectionForPath(
        path: String,
        mode: CorrectionMode,
        customGainDb: Double,
        customLimitThresholdDb: Double = 0.0,
    ) = loudnessStore.setCorrection(
        path,
        mode,
        customGainDb,
        customLimitThresholdDb,
    )

    /** Platform YouTube available (Find/batch buttons). */
    val youtubeSupported: Boolean get() = youtube.isSupported

    /** Search with phrasing fallbacks — UI never holds a YoutubeSource. */
    suspend fun searchYoutubeWithFallbacks(
        query: String,
        track: RemoteTrack,
    ): SearchAttempt = searchWithFallbacks(youtube, query, track)

    // ── Volume ──


    /**
     * S6: balance toward playlist mean when enabled.
     * Recommended → boost-only clamp; Bypass → no correction; Custom → user dB.
     * Limiter when loud vs mean **or** when boosting (makeup needs a ceiling).
     * Updates [loudnessBar] for the volume-row status.
     */
    private fun applyLoudnessToPlayer(path: String) {
        // Playlist owns its mean; Radio/MetaPlay/album/artist/library share
        // SESSION_LOUDNESS_ID. Without a mean, Recommended boost is 0.
        val radioActive = playback.isRadioModeValue && playback.activePlaylistIdValue == null
        val metaActive = metaplayManager.isActive && playback.activePlaylistIdValue == null
        val activePl = playback.activePlaylistIdValue
        val sessionLabel = when {
            metaActive -> "MetaPlay"
            radioActive -> "Radio"
            else -> null
        }
        val mean = when {
            activePl != null -> playlistMeanLufs(activePl)
            else -> playlistMeanLufs(SESSION_LOUDNESS_ID)
        }
        val plan = computeCorrectionPlan(
            path = path,
            track = loudnessStore.track(path),
            meanLufs = mean,
            sessionLabel = sessionLabel,
            supported = supportsLoudnessBalance(),
            settings = _settings.value,
        )
        // Desktop: select PLATFORM vs Rust VLC filter before pushing the plan.
        notifyDynamicsEngine(_settings.value.dynamicsEngine)
        player.setLoudnessCorrection(
            plan.boostDb,
            enableLimiter = plan.enableLimiter,
            limiterThresholdDb = plan.limiterThresholdDb,
        )
        _loudnessBar.value = plan.bar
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

    fun playlistMeanLufs(playlistId: String): Double? {
        loudnessStore.playlist(playlistId)?.meanLufs?.let { return it }
        // Incomplete playlist (lookahead / partial Analyse): mean of analysed
        // members only — same policy as Radio’s session profile.
        if (!supportsLoudnessBalance()) return null
        val playlist = _playlists.value.find { it.id == playlistId } ?: return null
        val lufs = playlist.resolvedTracks
            .mapNotNull { it.match?.local?.filePath }
            .distinct()
            .mapNotNull { loudnessStore.track(it)?.integratedLufs }
        return radioMeanLufs(lufs)
    }

    /** Refresh stored playlist mean from currently analysed members (no-op if none). */
    private fun recomputeActivePlaylistProfileIfActive() {
        val id = playback.activePlaylistIdValue ?: return
        recomputePlaylistProfile(id)
    }

    /** Analyse the live non-playlist source (album / artist / library window). */
    fun startCurrentSourceLoudnessAnalysis() {
        if (!supportsLoudnessBalance()) return
        val tracks = playback.librarySourceSnapshot()
        if (tracks.isEmpty()) {
            emit("No tracks to analyse — play an album or artist first")
            return
        }
        ensureLoudnessForTracks(tracks)
    }

    /** True when the volume-row Analyse action has a non-playlist source. */
    fun currentSourceHasLoudnessTracks(): Boolean =
        supportsLoudnessBalance() && playback.librarySourceSnapshot().isNotEmpty()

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
     * Mean over the active **non-playlist** session (Radio, MetaPlay, album,
     * artist, bare library window). Playlist means use [recomputePlaylistProfile].
     * Drives Recommended boost under [SESSION_LOUDNESS_ID].
     */
    private fun recomputeSessionLoudnessMean() {
        val meta = metaplayManager.isActive
        // Playlist owns its mean — do not overwrite with session profile.
        if (playback.activePlaylistIdValue != null && !meta) return
        // Need a live non-playlist session (playing or Radio/MetaPlay).
        if (!meta && !playback.isRadioModeValue && _nowPlaying.value == null) return
        val paths: List<String> = if (meta) {
            // MetaPlay: mean of the live queue (current + upcoming members).
            queue.map { it.path }.distinct()
        } else {
            // Radio / album / artist / library: source window first (album tracks
            // or artist session), not always the full library.
            val source = playback.librarySourceSnapshot()
                .map { it.filePath }
                .distinct()
            if (source.isNotEmpty()) {
                source
            } else {
                _library.value.filter { it.mark == null }
                    .map { it.filePath }
                    .distinct()
            }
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

    /**
     * Non-null while a window/OS close is draining background work
     * (metadata batch, loudness, art lookup, YouTube batch…). UI shows
     * a “Closing…” overlay with this status line.
     */
    private val _shutdownMessage = MutableStateFlow<String?>(null)
    val shutdownMessage: StateFlow<String?> = _shutdownMessage.asStateFlow()

    /** Separate from [scope] so [release] can cancel app work without killing this drain. */
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Graceful close: signal batch processors to stop, wait briefly for the
     * current item to finish (or 4s timeout), persist, then [onExit].
     * Idempotent — second close request is ignored while draining.
     *
     * Status is set **synchronously** first so the overlay appears immediately.
     * The overlay always stays up at least **1.5s** (even when idle) so the
     * user can confirm shutdown messaging ran — idle path shows
     * “Graceful shutdown confirmed”. [onExit] is invoked on the caller’s
     * chosen thread hop (desktop: Swing EDT).
     */
    fun beginGracefulShutdown(onExit: () -> Unit) {
        if (_shutdownMessage.value != null) return
        // Persist window size/position before any async work can race exit.
        runCatching { flushDesktopWindowGeometry() }
        val startedAt = System.currentTimeMillis()
        // Sync: paint before any job can update layout-affecting state.
        _shutdownMessage.value = "Stopping background work…"
        shutdownScope.launch {
            try {
                trackPanel.stopMetadataBatch()
                youtubeFetch.stopBatchYoutube()
                trackCuration.cancelAlbumSearch()
                browseArt.stopArtistLookup()
                metaplayManager.stopLoudness()
                loudnessJob?.cancel()
                waveformJob?.cancel()
                playback.stopBackgroundAnalysis()

                val drainDeadline = startedAt + 4_000
                var lastLabel = ""
                var labels = activeBackgroundLabels()
                while (System.currentTimeMillis() < drainDeadline && labels.isNotEmpty()) {
                    // Only touch the StateFlow when the set changes — rapid
                    // updates mid-layout trigger “layout state is not idle”.
                    val line = "Finishing: " + labels.joinToString(" · ")
                    if (line != lastLabel) {
                        lastLabel = line
                        _shutdownMessage.value = line
                    }
                    delay(200)
                    labels = activeBackgroundLabels()
                }

                _shutdownMessage.value = if (labels.isEmpty()) {
                    "Graceful shutdown confirmed"
                } else {
                    "Saving… (" + labels.joinToString(" · ") + " still finishing)"
                }
                // T15: finish any pending sidecar outbox writes before exit, then
                // verify the queue is empty (parked rows stay for next launch).
                _shutdownMessage.value = "Flushing sidecars…"
                val outbox = withContext(Dispatchers.IO) {
                    val stats = runCatching { sidecarDrain.drainUntilIdle() }
                        .getOrDefault(com.slotify.app.metadata.SidecarDrainStats())
                    val pending = runCatching {
                        com.slotify.app.db.SlotifyDb.sharedDb().countSidecarOutbox()
                    }.getOrDefault(-1L)
                    stats to pending
                }
                val (drainStats, pendingOutbox) = outbox
                if (pendingOutbox > 0L) {
                    _shutdownMessage.value =
                        "Sidecar outbox: $pendingOutbox left (will finish next launch)"
                    delay(600)
                } else if (drainStats.written + drainStats.skipped > 0) {
                    _shutdownMessage.value =
                        "Sidecars flushed (${drainStats.written} written)"
                    delay(400)
                }

                // Push SQLite WAL into slotify.db so nothing waits only in -wal.
                _shutdownMessage.value = "Saving database…"
                withContext(Dispatchers.IO) {
                    runCatching { com.slotify.app.db.SlotifyDb.sharedDb().flush() }
                }

                // Shrink oversized browse_art thumbs (Android pass; desktop no-op).
                _shutdownMessage.value = "Compressing browse art…"
                withContext(Dispatchers.IO) {
                    runCatching {
                        com.slotify.app.metadata.compressBrowseArtDirectory(
                            timeBudgetMs = 4_000L,
                        )
                    }
                }

                // Graphs stay for the whole session (instant Up Next seek bars);
                // purge from SQL only at shutdown so the next launch starts clean.
                _shutdownMessage.value = "Clearing waveform cache…"
                withContext(Dispatchers.IO) {
                    runCatching { waveformStore.clearAll() }
                    runCatching { WaveformRamCache.clear() }
                }

                withContext(Dispatchers.Default) {
                    runCatching { release() }
                }

                // Always show the confirm line for ≥1.5s so it is visible
                // even when there was nothing left to drain.
                val minVisibleMs = 1_500L
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed < minVisibleMs) {
                    delay(minVisibleMs - elapsed)
                }
                _shutdownMessage.value = "Closing…"
            } catch (e: Exception) {
                _shutdownMessage.value = "Closing (cleanup error: ${e.message})"
                delay(1_500)
            } finally {
                // Caller owns the thread hop (desktop: Swing EDT / exitApplication).
                onExit()
            }
        }
    }

    /**
     * Named background work still draining after cancel (`!isCompleted`).
     * Prefer the live status line when we have one (yt-dlp path, loudness file…)
     * so the overlay says *what* is finishing, not just a count.
     */
    private fun activeBackgroundLabels(): List<String> {
        val out = mutableListOf<String>()
        // !isCompleted: after cancel() isActive flips false while FFmpeg/enrich
        // may still be finishing the current item.
        if (trackPanel.metadataBatchActive()) {
            out += trackPanel.metadataBatchStatus.value
                ?.takeIf { it.isNotBlank() }
                ?.let { "metadata ($it)" }
                ?: "metadata backfill"
        }
        val yt = youtubeFetch.status.value
        if (youtubeFetch.batchRunning.value) {
            out += yt?.takeIf { it.isNotBlank() }?.let { "YouTube batch ($it)" }
                ?: "YouTube batch"
        } else if (yt != null && youtubeStatusBlocksDownload(yt)) {
            // Single Find download — untracked job, but status shows progress.
            out += "yt-dlp ($yt)"
        }
        if (trackCuration.albumSearchActive()) {
            out += trackCuration.albumSearchStatus.value
                ?.takeIf { it.isNotBlank() }
                ?.let { "album search ($it)" }
                ?: "album search"
        }
        if (browseArt.artistLookupActive()) {
            out += browseArt.artistLookupStatus.value
                ?.takeIf { it.isNotBlank() }
                ?.let { "artist lookup ($it)" }
                ?: "artist photo/bio lookup"
        }
        if (loudnessJob?.let { !it.isCompleted } == true) {
            out += _loudnessStatus.value
                ?.takeIf { it.isNotBlank() }
                ?.let { "loudness backfill ($it)" }
                ?: "loudness backfill"
        }
        if (waveformJob?.let { !it.isCompleted } == true) out += "waveform analysis"
        if (playback.backgroundAnalysisActive()) {
            out += playback.radioLoudnessStatus.value
                ?.takeIf { it.isNotBlank() }
                ?.let { "queue loudness ($it)" }
                ?: "queue loudness lookahead"
        }
        if (metaplayManager.loudnessDraining()) out += "MetaPlay loudness"
        return out
    }

    fun release() {
        // Last-chance sidecar outbox drain + WAL checkpoint (graceful path
        // usually already did both; belt-and-suspenders before close).
        runCatching { sidecarDrain.drainUntilIdle() }
        runCatching { com.slotify.app.db.SlotifyDb.sharedDb().flush() }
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
