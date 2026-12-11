package com.slotify.app.state

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import com.slotify.app.data.AppFiles
import com.slotify.app.data.AlbumMetaStore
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
import com.slotify.app.metadata.AlbumCreditsFetcher
import com.slotify.app.metadata.MetadataHttpClient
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
import com.slotify.app.spotify.parseSpotifyPlaylistId
import com.slotify.app.spotify.PublicPlaylistHit
import com.slotify.app.spotify.SpotifyPublicSearch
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

enum class Tab { PLAYLISTS, LIBRARY, SETTINGS }

data class UiState(
    val tab: Tab = Tab.PLAYLISTS,
    val detailPlaylistId: String? = null,
    val detailMetaplayId: String? = null,
    /** Playlists body: false = normal list, true = MetaPlay list (survives tab switches). */
    val metaPlayOpen: Boolean = false,
)

/** What the player bar shows. */
data class NowPlaying(
    val title: String,
    val artist: String,
    val path: String,
)

data class QueueEntry(
    val path: String,
    val title: String,
    val artist: String,
    val trackKey: String,
)

/** A row pick paused for the "Reset all played already?" answer (S6). */
sealed interface PickAction {
    data class Playlist(val playlistId: String, val fromRowIndex: Int) : PickAction
    data class Library(val tracks: List<LocalTrack>, val index: Int) : PickAction
}

/** One fix-song-names case: original file + editable proposed name. */
data class FixNamesCase(
    val oldPath: String,
    val newPath: String,
    val currentName: String,
    val proposedName: String,
    /** Primary (first) tag artist — drives re-offer warnings for edits. */
    val primaryArtist: String = "",
)

/** Walk state for the fix-song-names mode (one case at a time). */
data class FixNamesSession(
    val cases: List<FixNamesCase>,
    val index: Int = 0,
    val renamedCount: Int = 0,
    val error: String? = null,
) {
    val current: FixNamesCase? get() = cases.getOrNull(index)
    val done: Boolean get() = index >= cases.size
}

/**
 * True when [pinPath] is not indexed yet under [have] (the index's file paths).
 * Pins are often stored in a different spelling than the index — e.g.
 * `/sdcard/Music/x` while the index holds the canonical
 * `/storage/emulated/0/Music/x` — so a raw-string check alone re-appended the
 * pin on every rematch and duplicated the library row (which crashed the
 * Library list's key uniqueness check).
 */
internal fun pinNeedsIndex(pinPath: String, have: Set<String>): Boolean {
    if (pinPath in have) return false
    val canonical = runCatching { java.io.File(pinPath).canonicalPath }.getOrDefault(pinPath)
    return canonical !in have
}

/**
 * True when [startPlaylist] should resume persisted progress instead of
 * starting the requested row. Only the playlist header's start passes
 * [fromRowTap] = false; an explicit row tap (even row 0) must always start
 * that exact row at position 0 — resuming saved progress silently loaded a
 * different track, paused, so tapping the first row looked like a dead tap
 * and playback-failure detection never fired.
 */
internal fun useSavedProgress(fromRowTap: Boolean, fromRowIndex: Int, hasSaved: Boolean): Boolean =
    !fromRowTap && fromRowIndex == 0 && hasSaved

/**
 * Central app controller: owns all state, performs IO/Spotify/matching work
 * on a background scope, and exposes StateFlows for the Compose UI.
 */
class AppState(
    private val repository: AppRepository = AppRepository(),
    private val scanner: LibraryScanner = createLibraryScanner(),
    private val coverArtReader: CoverArtReader = createCoverArtReader(),
    val player: AudioPlayer = createAudioPlayer(),
    val spotify: SpotifyPort? = null,
    val youtube: YoutubeSource = createYoutubeSource(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    // ── Flows ────────────────────────────────────────────────────────

    /** Convenience views over the (optional) Spotify port — never null for the UI. */
    val spotifyStatus: StateFlow<SpotifyStatus> =
        spotify?.status ?: MutableStateFlow(SpotifyStatus.DISCONNECTED)
    val spotifyDisplayName: StateFlow<String?> =
        spotify?.displayName ?: MutableStateFlow(null)
    /** Last Spotify connection/import failure — shown persistently in Settings. */
    val spotifyError: StateFlow<String?> =
        spotify?.lastError ?: MutableStateFlow(null)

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
    private var intentionalPause = false

    /** Bumped on every deliberate start/advance so the watchdog grace period restarts. */
    private var playIntentAtMs = 0L
    /** Last time playAt/playLogAt started a file — ignores stale Completed. */
    private var lastPlayAtMs = 0L
    /** Debounce for Linear/Shuffle/Artist mode button (queued multi-taps). */
    private var lastModeChangeAtMs = 0L
    /** In-flight user Next/Previous — extra taps are dropped (ANR on multi-press). */
    private var advanceJob: Job? = null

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

    // ── Album notes / credits (own store: album_meta.json) ─────────
    private val albumMetaStore = AlbumMetaStore(
        read = { AppFiles.readTextOrNull(AppRepository.ALBUM_META_FILE) },
        write = { s -> AppFiles.writeText(AppRepository.ALBUM_META_FILE, s) },
        now = { nowEpochMs() },
    )
    private val albumCreditsFetcher = AlbumCreditsFetcher(
        http = MetadataHttpClient(
            userAgent = "Slotify/0.4.2 (local music player; album credits)",
            timeoutMs = 8_000,
            maxRetries = 1,
        ),
        discogsToken = { _settings.value.discogsToken },
    )
    private val _albumMetaRevision = MutableStateFlow(0)
    val albumMetaRevision: StateFlow<Int> = _albumMetaRevision.asStateFlow()
    private val _albumMetaStatus = MutableStateFlow<String?>(null)
    val albumMetaStatus: StateFlow<String?> = _albumMetaStatus.asStateFlow()
    private var albumMetaJob: Job? = null

    /** Cached album notes/credits (lowercase artist|album key). */
    fun albumMetaFor(artist: String, album: String): com.slotify.app.data.AlbumMeta? =
        albumMetaStore.get(artist, album)

    /**
     * Fetch album date/notes/credits from MusicBrainz + Discogs into
     * [album_meta.json]. Second press cancels. Never overwrites track shards.
     */
    fun fetchAlbumMeta(artist: String, album: String) {
        val running = albumMetaJob
        if (running?.isActive == true) {
            running.cancel()
            _albumMetaStatus.value = null
            emit("Album fetch cancelled")
            return
        }
        albumMetaJob = scope.launch {
            _albumMetaStatus.value = "Fetching album notes & credits…"
            try {
                val existing = albumMetaStore.get(artist, album)
                // Reuse source ids when already known (skip search).
                val result = albumCreditsFetcher.fetch(artist, album)
                if (result == null) {
                    _albumMetaStatus.value = null
                    emit("No album credits found for “$album”")
                    return@launch
                }
                val merged = result.copy(
                    musicbrainzReleaseId = result.musicbrainzReleaseId.ifBlank {
                        existing?.musicbrainzReleaseId.orEmpty()
                    },
                    discogsReleaseId = result.discogsReleaseId.ifBlank {
                        existing?.discogsReleaseId.orEmpty()
                    },
                )
                albumMetaStore.put(merged)
                _albumMetaRevision.value++
                _albumMetaStatus.value = null
                val n = merged.credits.size
                emit(
                    buildString {
                        append("Album meta · ")
                        if (merged.released.isNotBlank()) append(merged.released).append(" · ")
                        append("$n credit(s)")
                        if (merged.notes.isNotBlank()) append(" · notes")
                    },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _albumMetaStatus.value = null
                emit("Album fetch failed: ${e.message ?: "network error"}")
            }
        }
    }

    /** Artist photos + album covers for Library Artist/Album browse views. */
    val browseArtStore = appBrowseArtStore()
    private val _browseArtRevision = MutableStateFlow(0)
    /** Bumped when a browse-art fetch lands so list rows can recompose. */
    val browseArtRevision: StateFlow<Int> = _browseArtRevision.asStateFlow()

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
     * then seed) → multi-key stored meta → playlist remote → file tags.
     * Reading only the primary remote key here (old path) used a stale/wrong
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
            // Same multi-key read as TrackInfoPanel — not primary key only.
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
     * Reject the stored album name (T31): cleared and flagged — never shown
     * in rows/panel again and never used to anchor a metadata search. The
     * rejected title is kept in [TrackMetadata.albumRejectedName] so a
     * refresh cannot accept the same name twice.
     */
    fun rejectAlbumName(row: ResolvedPlaylistTrack) {
        albumSearchJob?.cancel()
        albumSearchJob = null
        pendingAlbumSearch = null
        albumSearchTrackKey = null
        // Durable key (canonical path / bootstrap remote) — remote-only read
        // returned null after key upgrade and left the album in place.
        val meta = getMetaForRow(row) ?: return
        val rejected = meta.album.trim().takeIf { it.isNotEmpty() }
            ?: meta.albumRejectedName
        val next = meta.copy(
            album = "",
            albumRejected = true,
            albumRejectedName = rejected,
            // Reject clears the lock so Search album again can run.
            albumLocked = false,
            fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
        )
        putMetaForRow(row, next)
        _albumSearchStatus.value = null
        emit(if (rejected != null) "Album rejected — “$rejected”" else "Album rejected")
    }

    /**
     * Lock/unlock the stored album name. **Lock only prevents automated
     * overwrites** (backfill, enrich provider album, tag sync) — a manual
     * *edit* already steers every search immediately without locking.
     * Prevents a later “Greatest Hits” guess from replacing a good name.
     * Requires a non-blank album to lock.
     */
    fun toggleAlbumLock(row: ResolvedPlaylistTrack) {
        albumSearchJob?.cancel()
        albumSearchJob = null
        pendingAlbumSearch = null
        albumSearchTrackKey = null
        val meta = getMetaForRow(row) ?: return
        val name = meta.album.trim()
        if (!meta.albumLocked) {
            if (name.isEmpty() || name.equals("Unknown album", ignoreCase = true)) {
                emit("Set a real album name before locking")
                return
            }
        }
        val next = meta.copy(
            album = if (meta.albumLocked) meta.album else name,
            albumLocked = !meta.albumLocked,
            fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
        )
        putMetaForRow(row, next)
        // Drop any stale “Album: …” line from an earlier search — the lock
        // (or unlock) is what the panel should show now, not a old result.
        _albumSearchStatus.value = null
        if (!meta.albumLocked) {
            emit("Album locked — artist view uses “$name”")
        } else {
            emit("Album unlocked")
        }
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

    // ── Library Artist view: browse art (artist photo / album cover) ──

    /** Cached URL for [artist], or null. Ignores notFound when a real URL is stored. */
    fun artistPhotoUrl(artist: String): String? {
        val entry = browseArtStore.artist(artist) ?: return null
        return entry.url?.takeIf { isUsableArtistPhotoUrl(it) }
    }

    /** Cached artist bio / summary, or null. */
    fun artistBio(artist: String): String? =
        browseArtStore.artist(artist)?.bio?.takeIf { it.isNotBlank() }

    /** Live status line for artist photo/bio lookup (null = idle). */
    private val _artistLookupStatus = MutableStateFlow<String?>(null)
    val artistLookupStatus: StateFlow<String?> = _artistLookupStatus.asStateFlow()
    /** Artist name with an in-flight lookup — UI greys only *this* artist’s button. */
    private val _artistLookupTarget = MutableStateFlow<String?>(null)
    val artistLookupTarget: StateFlow<String?> = _artistLookupTarget.asStateFlow()
    private var artistLookupInFlight = false
    private var artistLookupJob: kotlinx.coroutines.Job? = null
    /** Bumped when a new explicit lookup replaces an in-flight one. */
    private var artistLookupGen = 0

    /** Cached album cover URL, or null. Accepts http(s) and local `file://`. */
    fun albumArtUrl(artist: String, album: String): String? =
        browseArtStore.album(artist, album)?.takeIf { !it.notFound }?.url
            ?.takeIf { isUsableAlbumArtUrl(it) }

    /**
     * Image sources attached to [track] for the album-view **Set Album**
     * picker: directory-sidecar remote URL, TrackMetadata artwork URL(s),
     * the on-disk `.cover.jpg`, and imported embedded/sidecar bytes
     * (`file://` via [importLocalBrowseArt]). Deduped, stable order.
     */
    suspend fun collectAlbumArtCandidates(track: LocalTrack): List<String> {
        val out = LinkedHashSet<String>()
        val path = runCatching {
            com.slotify.app.data.resolveSymlinkTarget(track.filePath)
        }.getOrDefault(track.filePath).ifBlank { track.filePath }

        // Explicit per-song sidecar remote URL (external collections).
        runCatching {
            val f = java.io.File(path)
            val dir = f.parentFile ?: return@runCatching null
            readDirectorySidecar(dir)?.songs?.get(f.name)?.artworkUrl
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out.add(it) }

        // Provider URLs already stored for this file (canonical path key).
        metadataStore.get(canonicalTrackKey(track.filePath))?.artworkUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { out.add(it) }

        // On-disk cover cache next to the audio file.
        runCatching {
            val cover = com.slotify.app.metadata.artworkCacheFileFor(path)
            if (cover.isFile && cover.length() > 0L) "file://${cover.absolutePath}" else null
        }.getOrNull()?.let { out.add(it) }

        // Sidecar / embedded / cover bytes → browse-cache file:// (may equal cover).
        val bytes = withContext(Dispatchers.IO) {
            runCatching {
                resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
            }.getOrNull()
        }
        if (bytes != null && bytes.isNotEmpty()) {
            importLocalBrowseArt("set-album:$path", bytes)?.let { out.add(it) }
        }

        return out.filter { isUsableAlbumArtUrl(it) }
    }

    /**
     * Pin a user-chosen image as the browse album cover. `ensureAlbumArt`
     * will not overwrite a stored URL on later visits.
     */
    fun setAlbumArt(artist: String, album: String, url: String) {
        if (artist.isBlank() || album.isBlank() || url.isBlank()) return
        if (!isUsableAlbumArtUrl(url)) {
            showMessage("That image can’t be used as album art")
            return
        }
        browseArtStore.putAlbum(
            artist = artist,
            album = album,
            entry = BrowseArtEntry(url = url, provider = "manual", notFound = false),
            trackKeys = libraryTrackKeysForAlbum(artist, album),
        )
        _browseArtRevision.value++
        showMessage("Album art updated")
    }

    /** Song keys under this artist (library index) for artists.json. */
    private fun libraryTrackKeysForArtist(artist: String): List<String> {
        val name = artist.trim()
        if (name.isEmpty()) return emptyList()
        return _library.value
            .filter { it.displayArtist.equals(name, ignoreCase = true) }
            .map { "lib:${it.filePath}" }
            .distinct()
    }

    /** Song keys for this artist+album (library index) for albums.json. */
    private fun libraryTrackKeysForAlbum(artist: String, album: String): List<String> {
        val a = artist.trim()
        val al = album.trim()
        if (a.isEmpty() || al.isEmpty()) return emptyList()
        return _library.value.filter { t ->
            t.displayArtist.equals(a, ignoreCase = true) &&
                (effectiveAlbumName(t) ?: t.album ?: "").equals(al, ignoreCase = true)
        }.map { "lib:${it.filePath}" }.distinct()
    }

    /**
     * Fetch artist photo + bio once (Last.fm → Wikipedia → Deezer — **no MusicBrainz**).
     * Negative results are cached; status line reports start / source / outcome.
     *
     * [cycleBio] — when a bio already exists, skip the source that produced it
     * (and any already tried this cycle) so **Find other bio** gets a different
     * provider. Full cycle spent → still avoid the current source on restart.
     * Photo-only passes pass [cycleBio]=false and leave the stored bio alone.
     *
     * **Never replaces a good photo with a blank/placeholder URL** (Last.fm
     * default avatars, empty `#text`). [force] retries network but still keeps
     * a previously stored usable image if the new fetch has none.
     */
    fun ensureArtistLookup(
        artist: String,
        force: Boolean = false,
        cycleBio: Boolean = false,
    ) {
        val name = artist.trim()
        if (name.isEmpty() || name.equals("Unknown artist", ignoreCase = true)) return
        val cached = browseArtStore.artist(name)
        val prevPhoto = cached?.url?.takeIf { isUsableArtistPhotoUrl(it) }
        val needPhoto = force || prevPhoto == null && cached?.notFound != true
        val needBio = cycleBio || cached == null ||
            (cached.bio.isNullOrBlank() && !cached.bioNotFound)
        if (!needPhoto && !needBio) {
            // Keep the last outcome line — do not wipe a success/failure report.
            return
        }
        val explicit = cycleBio || force
        // Soft auto-fetch: skip if already running. Explicit Find other bio /
        // Find photo: cancel the in-flight job and start fresh (was a silent no-op).
        if (artistLookupInFlight && !explicit) return
        if (explicit) {
            artistLookupJob?.cancel()
        }
        artistLookupInFlight = true
        val gen = ++artistLookupGen
        _artistLookupTarget.value = name

        val allBio = musicMeta.bioSourceOrder().toSet()
        val currentBioSource = cached?.bioSource?.takeIf { it in allBio }
        val triedBefore = cached?.bioTriedSources?.toSet().orEmpty().intersect(allBio)
        // First cycle pass: prefer a *different* provider than the one that
        // wrote the current bio (and any already tried this cycle).
        val skipBioFirstPass = when {
            // Photo-only: never touch the stored bio.
            !needBio -> allBio
            cycleBio -> {
                val skip = triedBefore + setOfNotNull(currentBioSource)
                if (skip.size >= allBio.size) setOfNotNull(currentBioSource) else skip
            }
            else -> emptySet()
        }
        val cycleLabel = if (cycleBio && needBio) " · other bio source" else ""
        _artistLookupStatus.value =
            "Looking up “$name” · Last.fm · Wikipedia · Wikidata · Deezer$cycleLabel…"

        artistLookupJob = scope.launch {
            try {
                var lookup = musicMeta.fetchArtistLookup(
                    name,
                    forceRefresh = force,
                    skipBioSources = skipBioFirstPass,
                    onProgress = { step ->
                        if (gen == artistLookupGen) {
                            _artistLookupStatus.value = "Looking up “$name” · $step…"
                        }
                    },
                )
                // Cycle with no alternate bio (e.g. only Wikipedia had text, we
                // skipped it, Last.fm empty) → re-run the **full** bio chain so
                // Wikipedia can return a music-scored page (Cake band, not dessert).
                if (cycleBio && needBio && lookup.bio.isNullOrBlank()) {
                    if (gen == artistLookupGen) {
                        _artistLookupStatus.value =
                            "Looking up “$name” · bio: retry all sources…"
                    }
                    val retry = musicMeta.fetchArtistLookup(
                        name,
                        forceRefresh = true,
                        skipBioSources = emptySet(),
                        skipPhotoSources = emptySet(), // photo already handled on pass 1 if any
                        onProgress = { step ->
                            if (gen == artistLookupGen) {
                                _artistLookupStatus.value = "Looking up “$name” · $step…"
                            }
                        },
                    )
                    // Merge: prefer retry bio; keep pass-1 photo if retry has none.
                    lookup = retry.copy(
                        bio = retry.bio ?: lookup.bio,
                        bioSource = retry.bioSource ?: lookup.bioSource,
                        photoUrl = retry.photoUrl ?: lookup.photoUrl,
                        photoSource = retry.photoSource ?: lookup.photoSource,
                        bioSourcesTried = (lookup.bioSourcesTried + retry.bioSourcesTried).toSet(),
                        photoSourcesTried = (lookup.photoSourcesTried + retry.photoSourcesTried).toSet(),
                    )
                }
                if (gen != artistLookupGen) return@launch // superseded by a newer click
                val prev = cached ?: BrowseArtEntry()
                val newPhoto = lookup.photoUrl?.takeIf { isUsableArtistPhotoUrl(it) }
                // Keep prev photo unless the new one is a real usable image.
                val mergedUrl = newPhoto ?: prevPhoto
                val hasPhoto = mergedUrl != null
                val mergedTriedBio = (prev.bioTriedSources + lookup.bioSourcesTried)
                    .distinct()
                    .let { list ->
                        // Full pass done (hit or every source spent) → reset cycle.
                        if (list.toSet().containsAll(musicMeta.bioSourceOrder())) {
                            emptyList()
                        } else {
                            list
                        }
                    }
                // On a bio cycle, a non-null hit **replaces** the old text.
                // Miss keeps the previous bio only after the retry pass too.
                // After Reject (bioNotFound), never resurrect the old wrong bio
                // unless this pass actually fetched a new one.
                val rejected = prev.bioNotFound && prev.bio.isNullOrBlank()
                val nextBioText = when {
                    cycleBio && lookup.bio != null -> lookup.bio
                    rejected && lookup.bio != null -> lookup.bio
                    rejected -> null
                    else -> lookup.bio ?: prev.bio
                }
                val nextBioSource = when {
                    cycleBio && lookup.bio != null -> lookup.bioSource
                    rejected && lookup.bio != null -> lookup.bioSource
                    rejected -> null
                    else -> lookup.bioSource ?: prev.bioSource
                }
                val stored = browseArtStore.putArtist(
                    name,
                    prev.copy(
                        url = mergedUrl,
                        provider = when {
                            newPhoto != null ->
                                lookup.photoSource
                                    ?: artworkProviderOf(newPhoto)
                                    ?: hostProvider(newPhoto)
                            else -> prev.provider.takeIf { hasPhoto } ?: prev.provider
                        },
                        notFound = !hasPhoto,
                        bio = nextBioText,
                        bioSource = nextBioSource,
                        bioNotFound = when {
                            lookup.bio != null || nextBioText != null -> false
                            rejected -> true // keep reject sticky until a real hit
                            else -> prev.bio.isNullOrBlank()
                        },
                        bioTriedSources = mergedTriedBio,
                    ).copy(fetchedAtEpochMs = 0L),
                    trackKeys = libraryTrackKeysForArtist(name),
                )
                _browseArtRevision.value++
                val photoVia = stored.provider ?: "provider"
                val bioVia = stored.bioSource ?: "Wikipedia"
                val nextBio = musicMeta.bioSourceOrder()
                    .firstOrNull { it !in stored.bioTriedSources.toSet() }
                val outcome = when {
                    cycleBio && lookup.bio != null && prev.bio != lookup.bio ->
                        "Bio via $bioVia (replaced previous)"
                    cycleBio && lookup.bio != null ->
                        "Bio via $bioVia (same source — try Reject bio then Find other)"
                    hasPhoto && !stored.bio.isNullOrBlank() ->
                        "Photo via $photoVia · bio via $bioVia"
                    hasPhoto && stored.bioTriedSources.isNotEmpty() && nextBio != null ->
                        "Photo via $photoVia · no other bio — Find other bio tries $nextBio"
                    hasPhoto ->
                        "Photo via $photoVia · no bio (Last.fm key may need Pro · Wikipedia miss)"
                    !stored.bio.isNullOrBlank() ->
                        "Bio via $bioVia · no photo"
                    stored.bioTriedSources.isNotEmpty() && nextBio != null ->
                        "No bio yet — Find other bio tries $nextBio next · photo sources left: " +
                            musicMeta.photoSourceOrder()
                                .filterNot { it in lookup.photoSourcesTried }
                                .joinToString(" · ")
                                .ifEmpty { "none" }
                    else ->
                        "No artist info — Last.fm key may need Pro · Wikipedia/Wikidata/Deezer had nothing"
                }
                if (gen == artistLookupGen) {
                    _artistLookupStatus.value = outcome
                    emit(outcome)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (gen == artistLookupGen) {
                    _artistLookupStatus.value = null
                }
                throw e
            } catch (e: Exception) {
                if (gen == artistLookupGen) {
                    _artistLookupStatus.value = "Artist lookup failed — try again"
                    emit("Artist lookup failed — try again")
                }
            } finally {
                if (gen == artistLookupGen) {
                    artistLookupInFlight = false
                    _artistLookupTarget.value = null
                }
            }
        }
    }

    /** List-row auto-fetch: soft cache only (no force). */
    fun ensureArtistPhoto(artist: String) = ensureArtistLookup(artist, force = false)

    /**
     * Dismiss a **wrong** bio (false match — wrong person/object) without
     * touching the photo. Sets [BrowseArtEntry.bioNotFound] so the next
     * auto-fetch does **not** immediately reload the same bad page; only an
     * explicit **Find other bio** (`cycleBio`) searches again.
     * Lives in the full-bio dialog (tap bio → Reject bio).
     */
    fun rejectArtistBio(artist: String) {
        val name = artist.trim()
        if (name.isEmpty()) return
        val cached = browseArtStore.artist(name) ?: return
        if (cached.bio.isNullOrBlank()) return
        browseArtStore.putArtist(
            name,
            cached.copy(
                bio = null,
                bioSource = null,
                // Block soft auto-repull of the same wrong page.
                bioNotFound = true,
                bioTriedSources = emptyList(),
                fetchedAtEpochMs = 0L,
            ),
            trackKeys = cached.trackKeys.ifEmpty { libraryTrackKeysForArtist(name) },
        )
        _browseArtRevision.value++
        _artistLookupStatus.value =
            "Bio rejected — auto-fetch will skip it · Find other bio for another match"
        showMessage("Bio rejected — use Find other bio")
    }

    /**
     * Pin a user-chosen image as the Library artist photo (bio area).
     * Survives later lookups — provider force-refresh keeps a usable stored photo.
     */
    fun setArtistPhoto(artist: String, url: String) {
        if (artist.isBlank() || url.isBlank()) return
        if (!isUsableArtistPhotoUrl(url)) {
            showMessage("That image can’t be used as an artist photo")
            return
        }
        val name = artist.trim()
        val prev = browseArtStore.artist(name) ?: BrowseArtEntry()
        browseArtStore.putArtist(
            name,
            prev.copy(url = url, provider = "manual", notFound = false),
            trackKeys = libraryTrackKeysForArtist(name),
        )
        _browseArtRevision.value++
        _artistLookupStatus.value = "Photo set from library art"
        showMessage("Artist photo updated")
    }

    /**
     * Images under this artist that can fill the bio photo: album browse
     * covers, track metadata art, and sidecar/embedded/cover bytes (via
     * [collectAlbumArtCandidates] on a sample of tracks).
     */
    suspend fun collectArtistArtCandidates(artist: String): List<String> {
        val name = artist.trim()
        if (name.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        val tracks = _library.value.filter {
            it.displayArtist.equals(name, ignoreCase = true)
        }
        for (t in tracks) {
            val album = effectiveAlbumName(t) ?: t.album
            if (!album.isNullOrBlank() && !album.equals("Unknown album", ignoreCase = true)) {
                albumArtUrl(name, album)?.let { out.add(it) }
            }
            metadataStore.get(canonicalTrackKey(t.filePath))?.artworkUrl
                ?.takeIf { it.isNotBlank() }
                ?.let { out.add(it) }
        }
        // Local bytes (embedded / sidecar / .cover.jpg) for a bounded sample.
        for (t in tracks.take(12)) {
            collectAlbumArtCandidates(t).forEach { out.add(it) }
        }
        return out.filter { isUsableAlbumArtUrl(it) || isUsableArtistPhotoUrl(it) }
    }

    /**
     * Album cover for a browse row:
     * 1. art already on any track’s TrackMetadata (no I/O)
     * 2. embedded / sidecar / `.cover.jpg` next to a track file (local bytes)
     * 3. provider query once (CAA / iTunes / Deezer)
     */
    fun ensureAlbumArt(artist: String, album: String, sampleTracks: List<LocalTrack>) {
        val title = album.trim()
        if (title.isEmpty() || title.equals("Unknown album", ignoreCase = true)) return
        val fromTracks = sampleTracks.firstNotNullOfOrNull { t ->
            metadataStore.get(canonicalTrackKey(t.filePath))?.artworkUrl
        }
        if (fromTracks != null) {
            val existing = browseArtStore.album(artist, title)
            if (existing?.url == fromTracks) return
            browseArtStore.putAlbum(
                artist,
                title,
                BrowseArtEntry(url = fromTracks, provider = "track"),
                trackKeys = libraryTrackKeysForAlbum(artist, title),
            )
            _browseArtRevision.value++
            return
        }
        val cached = browseArtStore.album(artist, title)
        if (cached != null && (cached.url != null || cached.notFound)) return
        scope.launch {
            // Local embedded / sidecar / cover.jpg before any network.
            val localBytes = withContext(Dispatchers.IO) {
                sampleTracks.firstNotNullOfOrNull { t ->
                    val path = com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                    runCatching {
                        com.slotify.app.metadata.resolveSongArtwork(path) { p ->
                            coverArtReader.readArt(p)
                        }
                    }.getOrNull()
                }
            }
            if (localBytes != null) {
                val localUrl = importLocalBrowseArt(
                    "album:${BrowseArtStore.normalizeArtist(artist)}:${title.lowercase()}",
                    localBytes,
                )
                if (localUrl != null) {
                    browseArtStore.putAlbum(
                        artist,
                        title,
                        BrowseArtEntry(url = localUrl, provider = "local"),
                        trackKeys = libraryTrackKeysForAlbum(artist, title),
                    )
                    _browseArtRevision.value++
                    return@launch
                }
            }
            val url = musicMeta.fetchAlbumArt(title, artist)
            browseArtStore.putAlbum(
                artist,
                title,
                BrowseArtEntry(
                    url = url,
                    provider = artworkProviderOf(url) ?: url?.let { hostProvider(it) },
                    notFound = url == null,
                ),
                trackKeys = libraryTrackKeysForAlbum(artist, title),
            )
            _browseArtRevision.value++
        }
    }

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

    private fun hostProvider(url: String): String? {
        val host = url.substringAfter("://", "").substringBefore('/').lowercase()
        return when {
            "last.fm" in host || "lastfm" in host -> "lastfm"
            "wikipedia.org" in host -> "wikipedia"
            "wikimedia.org" in host -> "wikimedia"
            "wikidata.org" in host -> "wikidata"
            "deezer" in host -> "deezer"
            else -> null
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
    private var seekPersistJob: Job? = null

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

    private val _playlistSearchResults = MutableStateFlow<List<PublicPlaylistHit>>(emptyList())
    /** Public Spotify playlist hits for the current search query. */
    val playlistSearchResults: StateFlow<List<PublicPlaylistHit>> =
        _playlistSearchResults.asStateFlow()

    private val _playlistSearchStatus = MutableStateFlow<String?>(null)
    val playlistSearchStatus: StateFlow<String?> = _playlistSearchStatus.asStateFlow()

    private val _playlistSearchRunning = MutableStateFlow(false)
    val playlistSearchRunning: StateFlow<Boolean> = _playlistSearchRunning.asStateFlow()

    /** In-flight public search — cancelled when the user presses Search again. */
    private var playlistSearchJob: Job? = null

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

    // ── Playback queue ───────────────────────────────────────────────

    private var queue: List<QueueEntry> = emptyList()
    private var queueIndex: Int = -1

    /** Played-track history (live plays only) — backs previous() as playFromLog. */
    private var playLog: List<QueueEntry> = emptyList()
    /** Non-null while browsing/playing the log; the live queue stays frozen. */
    private var logPos: Int? = null
    /** TrackKeys the user removed from Up Next — top-ups must not re-add them. */
    private var removedFromQueue: Set<String> = emptySet()

    private val _queueView = MutableStateFlow(QueueView())
    /** Snapshot for the Up Next sheet (queue order + playing index). */
    val queueView: StateFlow<QueueView> = _queueView.asStateFlow()

    private val _previousDisabled = MutableStateFlow(false)
    /** True at the oldest play-log entry — previous() has nowhere to go. */
    val previousDisabled: StateFlow<Boolean> = _previousDisabled.asStateFlow()

    private fun publishQueue() {
        val pos = logPos
        _previousDisabled.value = pos == 0
        _queueView.value = QueueView(
            items = queue,
            currentIndex = queueIndex,
            playing = if (pos != null) playLog.getOrNull(pos) else queue.getOrNull(queueIndex),
            logAhead = if (pos != null) {
                playLog.withIndex().filter { it.index > pos }
            } else {
                emptyList()
            },
        )
    }

    private val _activePlaylistId = MutableStateFlow<String?>(null)
    /** Playlist currently owning the queue (for play/stop toggle + resume). */
    val activePlaylistId: StateFlow<String?> = _activePlaylistId.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    /** Kept in sync with [playbackMode] (true when mode != LINEAR) for existing UI. */
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _playbackMode = MutableStateFlow(PlaybackMode.LINEAR)
    /** Linear / Shuffle / Artist (2) / Artist (all) — drives queue order (S3). */
    val playbackMode: StateFlow<PlaybackMode> = _playbackMode.asStateFlow()

    /** Library paths played since launch / last confirmed reset — grey-out (S6). */
    private val _playedKeys = MutableStateFlow<Set<String>>(emptySet())
    val playedKeys: StateFlow<Set<String>> = _playedKeys.asStateFlow()

    /**
     * Full-library Radio session: shuffle the whole library, lookahead loudness,
     * and (once per local day) start from a clean played set. Cleared when a
     * playlist owns the queue or the user leaves for artist modes.
     */
    private val _isRadioMode = MutableStateFlow(false)
    val isRadioMode: StateFlow<Boolean> = _isRadioMode.asStateFlow()

    // ── Metaplay / MetaPlay (logic in MetaplaylistManager) ───────────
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

    private var radioLookaheadJob: Job? = null

    /** Per-path analyse failure counts for the current Radio session. */
    private val radioPathFails = mutableMapOf<String, Int>()

    /** Paths that hit [RADIO_MAX_PATH_FAILS] — skipped until Radio restarts. */
    private val radioSkipPaths = mutableSetOf<String>()

    /** Epoch ms of the last successful putTrack (stall watchdog). */
    private var radioLastProgressAtMs = 0L

    /**
     * Live Radio lookahead line for Up Next / volume row:
     * “Analysing · song.mp3 · 3/10 ready”, “Radio loudness ready”, or null.
     */
    private val _radioLoudnessStatus = MutableStateFlow<String?>(null)
    val radioLoudnessStatus: StateFlow<String?> = _radioLoudnessStatus.asStateFlow()

    /** Paths currently inside the Radio lookahead window (for “…” placeholders). */
    private val _radioLookaheadPaths = MutableStateFlow<Set<String>>(emptySet())
    val radioLookaheadPaths: StateFlow<Set<String>> = _radioLookaheadPaths.asStateFlow()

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
        if (metaId != null && _activePlaylistId.value == null) {
            _metaplayFollowTick.value++
            if (_ui.value.tab != Tab.PLAYLISTS || _ui.value.detailMetaplayId != metaId) {
                openMetaplayDetail(metaId)
            }
            return
        }
        val plId = _activePlaylistId.value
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
        _isRadioMode.value = false
        _radioLoudnessStatus.value = null
        _radioLookaheadPaths.value = emptySet()
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
        radioPathFails.clear()
        radioSkipPaths.clear()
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
    private var artistSession: ArtistSession? = null
    /** Library snapshot used for artist items + LINEAR/SHUFFLE reorders. */
    private var librarySource: List<LocalTrack> = emptyList()

    private var playbackStore: PlaybackStore = repository.loadPlayback()

    /** OS lock-screen / media-notification controls — additive; player untouched. */
    private val systemMediaControls = createSystemMediaControls(
        onPlayPause = { togglePlay() },
        onNext = { scheduleAdvance(1, fromUser = true) },
        onPrevious = { scheduleAdvance(-1, fromUser = true) },
        onSeekTo = { seekTo(it) },
        onStop = { if (player.snapshot.value.isPlaying) togglePlay() },
    )

    init {
        // First run: seed suggested library roots (persisted empty → platform defaults).
        if (_settings.value.libraryRoots.isEmpty()) {
            updateSettings { it.copy(libraryRoots = com.slotify.app.data.defaultLibraryRoots()) }
        }
        _playbackMode.value = playbackStore.initialMode()
        _shuffleEnabled.value = _playbackMode.value != PlaybackMode.LINEAR
        _activePlaylistId.value = playbackStore.activePlaylistId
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
                        val justStarted = nowMs() - lastPlayAtMs < 700L
                        if (leftFile || justStarted) return@collect
                        scheduleAdvance(1, fromUser = false, auto = true)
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
                    intentionalPause = false
                    wasPlaying = true
                } else if (wasPlaying) {
                    wasPlaying = false
                    playIntentAtMs = nowMs()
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
                if (_isRadioMode.value && radioLookaheadJob?.isActive != true) {
                    kickRadioLookahead()
                }
                val snap = player.snapshot.value
                if (snap.isPlaying || intentionalPause) continue
                val np = _nowPlaying.value ?: continue
                if (queue.isEmpty()) continue
                val pathMatchesNowPlaying = snap.currentPath == null ||
                    pathsReferToSameFile(snap.currentPath, np.path)
                val atEnd = snap.durationMs > 0 &&
                    snap.positionMs >= snap.durationMs - 250L &&
                    pathMatchesNowPlaying
                if (atEnd) {
                    // Completed should have advanced; give it a moment, then go next.
                    if (nowMs() - playIntentAtMs < 1_200L) continue
                    intentionalPause = false
                    playIntentAtMs = nowMs()
                    lastPlayAtMs = nowMs()
                    scheduleAdvance(1, fromUser = false, auto = true)
                    continue
                }
                if (!pathMatchesNowPlaying) continue
                val sinceIntent = nowMs() - playIntentAtMs
                val sinceLoad = nowMs() - lastPlayAtMs
                if (snap.durationMs <= 0) {
                    // Still preparing (or prepare hung). Wait longer than the
                    // stall grace before skipping — cold files can be slow.
                    if (sinceLoad < WATCHDOG_PREPARE_MS) continue
                    emit("Playback prepare stuck — skipping to next track")
                    intentionalPause = false
                    playIntentAtMs = nowMs()
                    lastPlayAtMs = nowMs()
                    scheduleAdvance(1, fromUser = false, auto = true)
                    continue
                }
                // Prepared but not playing and not at EOS → stalled/bad file.
                if (sinceIntent < WATCHDOG_GRACE_MS) continue
                emit("Playback problem — skipping to next track")
                intentionalPause = false
                playIntentAtMs = nowMs()
                lastPlayAtMs = nowMs()
                scheduleAdvance(1, fromUser = false, auto = true)
            }
        }
        // Radio prep watchdog: if the job died, start it again. If it claims to
        // analyse but made no progress for RADIO_STALL_MS, cancel + restart
        // (skip-set keeps broken paths from blocking the window).
        scope.launch {
            while (isActive) {
                delay(RADIO_WATCHDOG_MS)
                if (!_isRadioMode.value || !supportsLoudnessBalance()) continue
                val jobAlive = radioLookaheadJob?.isActive == true
                val analysing = _radioLoudnessStatus.value?.startsWith("Analysing") == true
                val stalled = jobAlive && analysing &&
                    radioIsStalled(radioLastProgressAtMs, nowMs())
                when {
                    !jobAlive -> kickRadioLookahead()
                    stalled -> {
                        radioLookaheadJob?.cancel()
                        radioLookaheadJob = null
                        kickRadioLookahead()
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
            combine(_nowPlaying, player.snapshot, _isRadioMode) { np, snap, radio ->
                SystemMediaState(
                    title = np?.title ?: "",
                    artist = np?.artist ?: "",
                    isPlaying = snap.isPlaying,
                    positionMs = snap.positionMs,
                    durationMs = snap.durationMs,
                    radioMode = radio && _activePlaylistId.value == null,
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
                if (player.snapshot.value.isPlaying) persistPlaybackProgress()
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

                val playback = repository.loadPlayback()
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
                playbackStore = playback
                _playbackMode.value = playback.initialMode()
                _shuffleEnabled.value = _playbackMode.value != PlaybackMode.LINEAR
                _activePlaylistId.value = playback.activePlaylistId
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

    // ── Navigation ───────────────────────────────────────────────────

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

    // ── Settings ─────────────────────────────────────────────────────

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        // Base the transform on the CURRENT ON-DISK state, not this process's
        // (possibly stale) in-memory snapshot — otherwise an out-of-band file
        // edit (e.g. a client ID provisioned externally) is clobbered by the
        // next unrelated save such as a volume drag.
        val next = transform(repository.loadSettings())
        _settings.value = next
        scope.launch { repository.saveSettings(next) }
    }

    // ── YouTube cookies.txt (NOT Spotify browser sp_dc) ──────────────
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

    // ── Library ──────────────────────────────────────────────────────

    /**
     * Scan library roots and rematch playlists.
     * [rootsOverride] = scan only those folders (sub-directory pick); null =
     * every configured root. A partial scan **merges** — tracks outside the
     * picked folders are never dropped (sidecars/fingerprints are keyed by
     * path and are not rewritten by scan).
     */
    private var scanRunning = false

    fun scanLibrary(rootsOverride: List<String>? = null) {
        // Guard on a real flag — progress text changes (“Reading tags…”) so
        // startsWith("Scanning") let a second scan start and leave the status stuck.
        if (scanRunning) return
        scope.launch {
            scanRunning = true
            try {
                runScanAndMatch(rootsOverride)
            } finally {
                scanRunning = false
            }
        }
    }

    /** Scan configured roots (or [rootsOverride]), persist the index, rematch. */
    private suspend fun runScanAndMatch(rootsOverride: List<String>? = null) {
        val allRoots = _settings.value.libraryRoots
        val roots = if (rootsOverride.isNullOrEmpty()) allRoots else rootsOverride
        if (roots.isEmpty()) {
            _scanStatus.value = "Add a music folder in Settings first"
            return
        }
        val partial = rootsOverride != null && rootsOverride.isNotEmpty()
        _scanStatus.value = "Scanning ${roots.size} folder(s)…"
        // Throttle per-file progress: each StateFlow emit recomposes Settings +
        // Library on Main. Unthrottled (2×/file) → ANR while tapping tabs (2026-07).
        var lastProgressAt = 0L
        fun progress(line: String, force: Boolean = false) {
            val now = nowEpochMs()
            if (force || now - lastProgressAt >= 150L) {
                lastProgressAt = now
                _scanStatus.value = line
            }
        }
        val result = runCatching {
            scanner.scan(roots) { line ->
                progress(line, force = line.startsWith("Reading file tags (1/"))
            }
        }
        result.onFailure { e ->
            setTransientScanStatus("Scan failed: ${e.message}", ttlMs = 8_000L)
            return
        }
        val tracks = result.getOrNull().orEmpty()
        try {
            progress("Indexing 0/${tracks.size}…", force = true)
            val quarantineSizeBefore = quarantine.all.size
            val scannable = tracks.filterNot { quarantine.shouldSkip(it.filePath) }
            if (quarantine.all.size != quarantineSizeBefore) {
                scope.launch { withContext(Dispatchers.IO) { repository.saveQuarantine(quarantine.all) } }
            }
            val priorByIdentity = _library.value.associateBy { it.fileIdentity() }
            val marked = scannable.map { t ->
                priorByIdentity[t.fileIdentity()]?.mark?.let { m -> t.copy(mark = m) } ?: t
            }
            val library = if (partial) {
                val scannedRoots = roots.mapNotNull { raw ->
                    runCatching { java.io.File(raw).canonicalPath }.getOrNull()
                }
                fun underScanned(path: String): Boolean {
                    val c = runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)
                    return scannedRoots.any { r ->
                        c == r || c.startsWith(r + java.io.File.separator)
                    }
                }
                val outside = _library.value.filterNot { underScanned(it.filePath) }
                (outside + marked).distinctBy { it.fileIdentity() }
            } else {
                marked.distinctBy { it.fileIdentity() }
            }
            val cleaned = library.filterNot { com.slotify.app.library.isAppleDoublePath(it.filePath) }
            _library.value = cleaned
            progress("Saving library (${cleaned.size})…", force = true)
            withContext(Dispatchers.IO) { repository.saveLibrary(cleaned) }

            progress("Importing metadata 0/${cleaned.size}…", force = true)
            runCatching {
                withContext(Dispatchers.IO) {
                    metadataStore.beginBatch()
                    try {
                        cleaned.map { t ->
                            com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                        }.map { java.io.File(it).parentFile }
                            .filterNotNull()
                            .distinctBy { it.absolutePath }
                            .forEach { dir -> metadataStore.importDirectorySidecar(dir) }
                        cleaned.forEachIndexed { i, t ->
                            if (i % 25 == 0 || i == cleaned.lastIndex) {
                                progress("Importing metadata ${i + 1}/${cleaned.size}…")
                            }
                            val key = canonicalTrackKey(t.filePath)
                            val resolved = com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                            val song = readDirectorySidecar(java.io.File(resolved).parentFile)
                                ?.songs?.get(java.io.File(resolved).name) ?: return@forEachIndexed
                            if (metadataStore.get(key) == null) {
                                metadataStore.importSidecarSong(key, song)
                            }
                        }
                    } finally {
                        metadataStore.endBatch()
                    }
                }
            }.onFailure { e ->
                progress("Metadata import skipped: ${e.message ?: "error"}", force = true)
            }

            progress("Fingerprinting 0/${cleaned.size}…", force = true)
            runCatching {
                withContext(Dispatchers.IO) {
                    fingerprintsStore.beginBatch()
                    try {
                        cleaned.forEachIndexed { i, t ->
                            if (i % 25 == 0 || i == cleaned.lastIndex) {
                                progress("Fingerprinting ${i + 1}/${cleaned.size}…")
                            }
                            fingerprintsStore.ensure(t.filePath, TrackTags.from(t))
                        }
                    } finally {
                        fingerprintsStore.endBatch()
                    }
                }
            }.onFailure { e ->
                progress("Fingerprint pass skipped: ${e.message ?: "error"}", force = true)
            }

            if (_playlists.value.isNotEmpty()) {
                progress("Matching ${_playlists.value.size} playlist(s)…", force = true)
                rematchAll()
                setTransientScanStatus(
                    if (partial) {
                        "Folder scan done · ${cleaned.size} file(s) · matches refreshed"
                    } else {
                        "Indexed ${cleaned.size} file(s) · matches refreshed"
                    },
                    ttlMs = 8_000L,
                )
            } else {
                setTransientScanStatus(
                    if (partial) {
                        "Indexed ${cleaned.size} file(s) · folder scan kept the rest"
                    } else {
                        "Indexed ${cleaned.size} file(s)"
                    },
                    ttlMs = 8_000L,
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            _scanStatus.value = null
            throw e
        } catch (e: Exception) {
            // Never leave a frozen “Indexing N…” line after a post-scan failure.
            setTransientScanStatus(
                "Scan finished with errors: ${e.message ?: e::class.simpleName}",
                ttlMs = 10_000L,
            )
        }
    }

    /**
     * Open a folder picker and scan only that subtree (merge into library).
     * The SAF picker uses runBlocking on Android — must not run on the main
     * thread or the permission dialog result deadlocks/crashes the Activity.
     */
    fun scanPickedFolder() {
        if (scanRunning) return
        val initial = _settings.value.libraryRoots.firstOrNull()
        scope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching { pickDirectory(initial) }.getOrNull()
            }
            if (path.isNullOrBlank()) return@launch
            if (path.isBlank()) return@launch
            scanLibrary(listOf(path))
        }
    }

    // ── YouTube fetch (unmatched tracks → local file) ────────────────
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

    /** Staging dir for raw YouTube downloads (see [YoutubeFetchCoordinator]). */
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

    // ── Spotify ──────────────────────────────────────────────────────

    fun connectOAuth(clientId: String, awaitCode: suspend (String) -> String) {
        val sp = spotify ?: run {
            emit("Spotify is not available in this build")
            return
        }
        if (clientId.isBlank()) {
            emit("Enter your Spotify client ID first (see Settings help)")
            return
        }
        updateSettings { it.copy(spotifyClientId = clientId) }
        scope.launch {
            sp.connectWithOAuth(clientId, awaitCode)
                .onSuccess { emit("Connected to Spotify") }
                .onFailure { emit("Spotify login failed: ${it.message}") }
        }
    }

    fun connectCookie(spDc: String) {
        val sp = spotify ?: run {
            emit("Spotify is not available in this build")
            return
        }
        if (spDc.isBlank()) {
            emit("Paste the sp_dc cookie value first")
            return
        }
        scope.launch {
            sp.connectWithCookie(spDc)
                .onSuccess { emit("Connected to Spotify via session cookie") }
                .onFailure { emit("Cookie login failed: ${it.message}") }
        }
    }

    /**
     * Probe the local Floorp/Firefox `sp_dc` cookie and surface whether it
     * can be used for private-playlist embed imports. Full OAuth-style
     * connect is secondary: Spotify's web token exchange is CDN-blocked from
     * this network, so URL paste does not require a "connected" state.
     */
    fun connectWithBrowserSession() {
        scope.launch {
            val cookie = readBrowserSpDcCookie()
            if (cookie.isNullOrBlank()) {
                emit("No Spotify session cookie found in Floorp/Firefox — public playlist URLs still work")
                return@launch
            }
            // Verify the cookie is still valid for embed (private playlists).
            val probe = runCatching {
                com.slotify.app.spotify.SpotifyEmbedSource().importPlaylist(
                    playlistId = "37i9dQZF1DXcBWIGoYBM5M",
                    spDcCookie = cookie,
                )
            }
            probe.onSuccess { p ->
                emit("Browser session cookie ready (${cookie.take(4)}…${cookie.takeLast(2)}) — ${p.name} embed OK")
            }.onFailure { e ->
                emit("Browser session cookie found but embed probe failed: ${e.message}")
            }
        }
    }

    fun disconnectSpotify() {
        scope.launch {
            spotify?.disconnect()
            emit("Disconnected from Spotify")
        }
    }

    /**
     * Import all Spotify playlists, then match them against the local library.
     * [replaceExisting] = true replaces the whole list (Refresh); false merges
     * imported playlists into any already present (used after a URL import so
     * a full Refresh doesn't wipe pasted playlists).
     */
    fun importFromSpotify(replaceExisting: Boolean = false) {
        val sp = spotify ?: run {
            emit("Spotify is not available in this build")
            return
        }
        scope.launch {
            _importStatus.value = "Starting import…"
            val result = runCatching {
                sp.importAllPlaylists { line -> _importStatus.value = line }
            }
            result.onSuccess { imported ->
                if (imported.isEmpty()) {
                    _importStatus.value = "No playlists found"
                    return@launch
                }
                // Merge by default so playlists pulled in via a pasted URL
                // (which may not appear in /v1/me/playlists) survive a Refresh.
                _playlists.value = if (replaceExisting) {
                    imported
                } else {
                    mergePlaylists(_playlists.value, imported)
                }
                repository.savePlaylists(_playlists.value)
                _importStatus.value = "Imported ${imported.size} playlist(s); matching…"
                rematchAll()
                _importStatus.value = "Imported ${imported.size} playlist(s)"
                emit("Imported ${imported.size} playlist(s)")
            }.onFailure { e ->
                _importStatus.value = "Import failed: ${e.message}"
            }
        }
    }

    /**
     * Search public Spotify playlists by free-text (artist, genre, …).
     * Results are metadata only; pick one to import via the embed path.
     *
     * Pressing Search while a run is in progress **cancels** the old job and
     * starts over with the current field text (button never greys out).
     */
    fun searchPublicPlaylists(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            playlistSearchJob?.cancel()
            playlistSearchJob = null
            _playlistSearchResults.value = emptyList()
            _playlistSearchStatus.value = null
            _playlistSearchRunning.value = false
            return
        }
        // Supersede any in-flight search with the new query.
        playlistSearchJob?.cancel()
        val job = scope.launch {
            _playlistSearchRunning.value = true
            _playlistSearchStatus.value = "Searching public playlists for “$q”…"
            try {
                val outcome = SpotifyPublicSearch().searchPlaylists(q, limit = 20)
                if (!isActive) return@launch
                val notes = outcome.engineNotes.joinToString(" · ")
                _playlistSearchResults.value = outcome.hits
                _playlistSearchStatus.value = when {
                    outcome.hits.isNotEmpty() ->
                        "${outcome.hits.size} public playlist(s) — tap Import"
                    outcome.allFailed ->
                        "Search failed — $notes"
                    outcome.enginesFailed > 0 && outcome.hits.isEmpty() ->
                        "No results — $notes"
                    else ->
                        "No public playlists for “$q” — $notes"
                }
            } catch (e: CancellationException) {
                // Replaced by a newer Search press — leave UI to the new job.
                throw e
            } catch (e: Throwable) {
                if (!isActive) return@launch
                val msg = e.message ?: e::class.simpleName ?: "unknown error"
                _playlistSearchResults.value = emptyList()
                _playlistSearchStatus.value = when {
                    msg.contains("timeout", ignoreCase = true) ||
                        msg.contains("timed out", ignoreCase = true) ->
                        "Search timed out — press Search to retry “$q”"
                    else -> "Search failed: $msg"
                }
            } finally {
                if (isActive) {
                    _playlistSearchRunning.value = false
                }
            }
        }
        playlistSearchJob = job
    }

    fun clearPlaylistSearch() {
        playlistSearchJob?.cancel()
        playlistSearchJob = null
        _playlistSearchResults.value = emptyList()
        _playlistSearchStatus.value = null
        _playlistSearchRunning.value = false
    }

    /**
     * Import one playlist from a pasted open.spotify.com URL (or
     * `spotify:playlist:…` URI). Metadata only — never audio.
     *
     * Uses the public embed page (works for public playlists with no login).
     * When a Floorp/Firefox `sp_dc` cookie is present it is attached so
     * private playlists resolve too. Does not require OAuth / Web API connect.
     */
    fun importFromSpotifyUrl(url: String) {
        val playlistId = parseSpotifyPlaylistId(url)
        if (playlistId == null) {
            emit("Not a Spotify playlist — paste open.spotify.com/playlist/… or spotify:playlist:…")
            return
        }
        scope.launch {
            _importStatus.value = "Fetching playlist $playlistId…"
            val cookie = readBrowserSpDcCookie()
            val result = runCatching {
                com.slotify.app.spotify.SpotifyEmbedSource().importPlaylist(
                    playlistId = playlistId,
                    spDcCookie = cookie,
                ) { line -> _importStatus.value = line }
            }
            result.onSuccess { playlist ->
                _playlists.value = mergePlaylists(_playlists.value, listOf(playlist))
                // Pull portable pins for this id (if exported to Music/Slotify)
                // before rematch — search import alone is fuzzy-only.
                mergePortablePinsForPlaylist(playlist.id)
                repository.savePlaylists(_playlists.value)
                _importStatus.value =
                    "Imported \"${playlist.name}\" (${playlist.remote.tracks.size} tracks); matching…"
                matchPlaylist(playlist.id)
                val after = _playlists.value.firstOrNull { it.id == playlist.id } ?: playlist
                val matched = after.resolvedTracks.count { it.match != null }
                _importStatus.value =
                    "Imported \"${after.name}\" ($matched/${after.resolvedTracks.size} matched)"
                emit("Imported \"${after.name}\"")
                // Drop search hits so the list doesn’t stay stale after import.
                clearPlaylistSearch()
                openPlaylist(playlist.id)
            }.onFailure { e ->
                _importStatus.value = "Import failed: ${e.message}"
                emit("Playlist import failed: ${e.message}")
            }
        }
    }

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
        if (_activePlaylistId.value == id) {
            persistPlaybackProgress()
            intentionalPause = true
            player.pause()
            _activePlaylistId.value = null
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
            playbackStore = playbackStore.copy(
                byPlaylist = playbackStore.byPlaylist - trashedIds,
                activePlaylistId = playbackStore.activePlaylistId
                    ?.takeIf { it !in trashedIds },
            )
            withContext(Dispatchers.IO) {
                repository.savePlaylists(_playlists.value)
                repository.savePlayback(playbackStore)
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

    // ── Matching ─────────────────────────────────────────────────────

    fun rematchPlaylist(id: String) {
        scope.launch { matchPlaylist(id) }
    }

    private suspend fun rematchAll() {
        _playlists.value.forEach { matchPlaylist(it.id) }
    }

    /** Overlay [incoming] onto [existing] by playlist id (incoming wins). */
    private fun mergePlaylists(
        existing: List<AppPlaylist>,
        incoming: List<AppPlaylist>,
    ): List<AppPlaylist> {
        val incomingIds = incoming.map { it.id }.toSet()
        return existing.filterNot { it.id in incomingIds } + incoming
    }

    /**
     * Attach the matched file's content fingerprint to each row (export
     * rebind). [prior] carries fingerprints imported with the playlist JSON —
     * they survive the Matcher rebuild and anchor rebind.
     */
    private fun withRowFingerprints(
        rows: List<ResolvedPlaylistTrack>,
        prior: Map<String, com.slotify.app.data.TrackFingerprint> = emptyMap(),
    ): List<ResolvedPlaylistTrack> = rows.map { row ->
        val key = Matcher.trackKey(row.remote)
        val inherited = row.fingerprint ?: prior[key]
        if (inherited != null) return@map row.copy(fingerprint = inherited)
        val path = row.match?.local?.filePath ?: return@map row
        val fp = runCatching { fingerprintsStore.ensure(path) }
            .getOrNull()?.fingerprint ?: return@map row
        row.copy(fingerprint = fp)
    }

    /**
     * Rebind rows whose recorded content lives at a different path — renames,
     * moves, or an import on another machine (T18.4). Exact content match wins
     * over fuzzy metadata matching.
     */
    private suspend fun rebindFingerprints(
        rows: List<ResolvedPlaylistTrack>,
    ): List<ResolvedPlaylistTrack> = rows.map { row ->
        val fp = row.fingerprint ?: return@map row
        val current = row.match?.local?.filePath
        val currentHasContent = current != null && runCatching {
            fingerprintsStore.ensure(current)
        }.getOrNull()?.fingerprint?.sameContent(fp) == true
        if (currentHasContent) return@map row
        val found = runCatching { fingerprintsStore.findByFingerprint(fp) }
            .getOrNull() ?: return@map row
        if (found.path == current) return@map row
        if (!java.io.File(found.path).isFile) return@map row
        val local = runCatching { scanner.readTrack(found.path) }.getOrNull()
            ?: return@map row
        row.copy(
            match = TrackMatch(local, confidence = 1.0, isManual = false),
            fingerprint = fp,
        )
    }

    private suspend fun matchPlaylist(id: String) {
        val playlist = _playlists.value.firstOrNull { it.id == id } ?: return
        var locals = _library.value
        val threshold = _settings.value.matchThreshold
        val links = _manualLinks.value.linksFor(id)

        // Pinned files can fall out of the index (scan outside roots, file
        // moved). Re-read existing ones so pins never silently degrade;
        // drop pins whose file is gone so the row can re-match honestly.
        if (links.isNotEmpty()) {
            val have = locals.mapTo(HashSet()) { it.filePath }
            var added = false
            var dropped = false
            for (path in links.values.distinct()) {
                if (!pinNeedsIndex(path, have)) continue
                if (!java.io.File(path).isFile) {
                    _manualLinks.value = _manualLinks.value.let { l ->
                        var next = l
                        for ((plId, pins) in l.byPlaylist) {
                            for ((key, p) in pins) {
                                if (p == path) next = next.remove(plId, key)
                            }
                        }
                        next
                    }
                    dropped = true
                    continue
                }
                val t = runCatching { scanner.readTrack(path) }.getOrNull() ?: continue
                have.add(t.filePath)
                locals = locals + t
                added = true
            }
            if (added) {
                _library.value = locals
                withContext(Dispatchers.IO) { repository.saveLibrary(locals) }
            }
            if (dropped) {
                withContext(Dispatchers.IO) { repository.saveManualLinks(_manualLinks.value) }
            }
        }

        // Marks (skip / delete) are user intent — keep them across rematch.
        val priorMarks = playlist.resolvedTracks
            .mapNotNull { row -> row.mark?.let { Matcher.trackKey(row.remote) to it } }
            .toMap()
        fun applyMarks(rows: List<ResolvedPlaylistTrack>): List<ResolvedPlaylistTrack> =
            rows.map { row ->
                val key = Matcher.trackKey(row.remote)
                val m = priorMarks[key] ?: row.mark
                if (m == row.mark) row else row.copy(mark = m)
            }

        if (locals.isEmpty() && links.isEmpty()) {
            _playlists.value = _playlists.value.map {
                if (it.id == id) it.copy(
                    resolvedTracks = applyMarks(
                        playlist.remote.tracks.map { t -> ResolvedPlaylistTrack(t, null) },
                    ),
                ) else it
            }
        } else {
            // Imported rows carry fingerprints — keep them across the Matcher
            // rebuild, rebind by content, then fill any remaining gaps.
            val priorFingerprints = playlist.resolvedTracks
                .mapNotNull { row -> row.fingerprint?.let { Matcher.trackKey(row.remote) to it } }
                .toMap()
            // Existing matches whose file still exists are not re-fuzzed —
            // only unmatched rows (or dead paths) go through bestMatch.
            val priorRows = playlist.resolvedTracks
                .filter { it.match?.local != null }
                .associate { Matcher.trackKey(it.remote) to it }
            val resolved = withRowFingerprints(
                rebindFingerprints(
                    Matcher.applyHolds(
                        applyMarks(
                            Matcher.matchPlaylist(
                                playlist.remote,
                                locals,
                                threshold,
                                links,
                                prior = priorRows,
                            ),
                        ),
                        playlist.heldTrackKeys,
                    ),
                ),
                priorFingerprints,
            )
            // Rebound files may live outside the scan roots — index them.
            val rebound = resolved.mapNotNull { it.match?.local }
                .filter { t -> locals.none { it.filePath == t.filePath } }
            if (rebound.isNotEmpty()) {
                locals = locals + rebound
                _library.value = locals
                withContext(Dispatchers.IO) { repository.saveLibrary(locals) }
            }
            _playlists.value = _playlists.value.map {
                if (it.id == id) it.copy(resolvedTracks = resolved) else it
            }
        }
        withContext(Dispatchers.IO) {
            repository.savePlaylists(_playlists.value)
            // Newly matched rows: fold bootstrap remote metadata into path keys.
            upgradeMetadataKeysNow()
        }
    }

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

    // ── Fix song names (one case at a time) ─────────────────────────

    private val _fixNames = MutableStateFlow<FixNamesSession?>(null)
    /** Non-null → the fix-song-names dialog is open with a live walk. */
    val fixNames: StateFlow<FixNamesSession?> = _fixNames.asStateFlow()

    /** Snapshot every misnamed library file (artist known, prefix missing). */
    fun beginFixSongNames() {
        // Clear broken links first so they're never proposed as renames.
        healMissingMatches()
        // Only the Slotify-managed folder (and subdirs) — pre-existing music
        // collections are never renamed (non-destructive, user rule).
        val slotifyRoot = runCatching {
            java.io.File(com.slotify.app.data.defaultSlotifyMusicDir()).canonicalPath
        }.getOrDefault(com.slotify.app.data.defaultSlotifyMusicDir())
        val cases = _library.value.mapNotNull { t ->
            val artist = t.artist?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = t.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (t.filePath.startsWith("content://")) return@mapNotNull null
            val file = java.io.File(t.filePath)
            if (!file.isFile) return@mapNotNull null
            val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (canon != slotifyRoot && !canon.startsWith("$slotifyRoot/")) {
                return@mapNotNull null
            }
            if (!isSongFileNameMisnamed(file.nameWithoutExtension, artist)) return@mapNotNull null
            val proposed = proposeSongFileName(artist, title, file.extension)
            if (proposed == file.name) return@mapNotNull null
            val parent = file.parentFile ?: return@mapNotNull null
            FixNamesCase(
                oldPath = t.filePath,
                newPath = java.io.File(parent, proposed).path,
                currentName = file.name,
                proposedName = proposed,
                primaryArtist = primaryArtistName(artist),
            )
        }
        if (cases.isEmpty()) {
            showMessage("No misnamed song files found")
            return
        }
        _fixNames.value = FixNamesSession(cases)
    }

    /** Same file despite symlink aliases or /sdcard vs /storage spellings. */
    private fun pathsReferToSameFile(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return a == b
        if (a == b) return true
        val ca = runCatching { java.io.File(a).canonicalPath }.getOrNull() ?: return false
        val cb = runCatching { java.io.File(b).canonicalPath }.getOrNull() ?: return false
        return ca == cb
    }

    /**
     * Revert playlist rows whose audio file no longer exists to unsourced
     * (match = null) and drop their pins — broken links never linger.
     * [playlistId] limits the walk (play-time check); null = every playlist.
     */
    fun healMissingMatches(playlistId: String? = null) {
        val targets = _playlists.value
            .filter { playlistId == null || it.id == playlistId }
            .flatMap { pl ->
                pl.resolvedTracks.mapNotNull { row ->
                    val p = row.match?.local?.filePath ?: return@mapNotNull null
                    if (p.startsWith("content://")) return@mapNotNull null
                    if (java.io.File(p).isFile) return@mapNotNull null
                    pl.id to Matcher.trackKey(row.remote)
                }
            }
        if (targets.isEmpty()) return
        val keysByPlaylist = targets.groupBy({ it.first }, { it.second })
        _playlists.value = _playlists.value.map { pl ->
            val keys = keysByPlaylist[pl.id] ?: return@map pl
            pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    if (Matcher.trackKey(row.remote) in keys) row.copy(match = null) else row
                },
            )
        }
        var linksChanged = false
        var links = _manualLinks.value
        for ((plId, keys) in keysByPlaylist) {
            for (key in keys) {
                // Only drop the pin if the PINNED path is dead too — a pin that
                // already points at a live file (e.g. updated by a rename)
                // should re-source the row on the rematch below.
                val pinPath = links.byPlaylist[plId]?.get(key) ?: continue
                if (pinPath.startsWith("content://")) continue
                if (!java.io.File(pinPath).isFile) {
                    links = links.remove(plId, key)
                    linksChanged = true
                }
            }
        }
        if (linksChanged) {
            _manualLinks.value = links
            scope.launch { withContext(Dispatchers.IO) { repository.saveManualLinks(links) } }
        }
        scope.launch { withContext(Dispatchers.IO) { repository.savePlaylists(_playlists.value) } }
        // Re-match affected playlists right away: rows whose pin already points
        // at a live file re-source; rows with nothing left become unsourced.
        scope.launch {
            keysByPlaylist.keys.forEach { id -> matchPlaylist(id) }
        }
        emit("Broken file link cleared — re-matching affected playlists")
    }

    /**
     * Playback failed (corrupt/unreadable file): skip ahead. Quarantine +
     * reset rows only after [MAX_CONSECUTIVE_PLAY_FAILURES] so a transient
     * MediaPlayer error (rapid taps, pause glitch) never deletes a good file.
     * The audio file is **never** auto-deleted — only dropped from the index
     * and held for re-link (removeDamagedFile is not used here).
     */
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
            intentionalPause = true
            player.pause()
            scope.launch { quarantineFailedPlayback(healPath, failedName) }
            emit("Too many files failed to play — stopped")
            return
        }

        when {
            purgedCurrent && queueIndex in queue.indices -> {
                playAt(queueIndex)
                persistPlaybackProgress()
            }
            purgedCurrent -> {
                intentionalPause = true
                player.pause()
            }
            else -> advance(1, auto = true)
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
     * Rename the current case to [editedName] (user may tweak the proposal).
     * Playlists/pins/library are scanned BEFORE the rename; matches are
     * compared by canonical path (symlink/alias-safe); saves complete BEFORE
     * the walk advances; a final heal reverts anything still broken to
     * unsourced.
     */
    fun fixNamesRename(editedName: String) {
        val session = _fixNames.value ?: return
        val case = session.current ?: return
        fun fail(msg: String) {
            val cur = _fixNames.value ?: return
            if (cur.current != case) return
            _fixNames.value = cur.copy(error = msg)
        }
        val name = editedName.trim()
        if (name.isEmpty() || name == "." || name == "..") return fail("Enter a file name")
        if (name.contains('/') || name.contains('\\')) {
            return fail("File name cannot contain path separators")
        }
        val oldFile = java.io.File(case.oldPath)
        if (!oldFile.exists()) return fail("Original file no longer exists")
        val parent = oldFile.parentFile ?: return fail("Cannot resolve this file's folder")
        val target = java.io.File(parent, name)
        if (pathsReferToSameFile(target.path, case.oldPath)) return fail("Name unchanged — edit it first")
        if (target.exists()) return fail("“$name” already exists in this folder")

        scope.launch {
            if (_fixNames.value?.current != case) return@launch
            // Rename on disk, then rebind every path-keyed record (IO + saves).
            val renamed = withContext(Dispatchers.IO) {
                runCatching { oldFile.renameTo(target) }.getOrDefault(false)
            }
            if (!renamed) {
                fail("Rename failed — check storage access")
                return@launch
            }
            rebindAudioPath(case.oldPath, target.path)

            val cur = _fixNames.value ?: return@launch
            if (cur.current != case) return@launch
            _fixNames.value = cur.copy(
                index = cur.index + 1,
                renamedCount = cur.renamedCount + 1,
                error = null,
            )
        }
    }

    /**
     * Rewrite every path-keyed record from [oldPath] to [newPath] (rename or
     * move): library rows, playlist matches, manual pins, live queue /
     * now-playing, and fingerprint keys. Persists, then heals anything still
     * pointing at a missing file. Callers must have already moved the file
     * on disk.
     */
    private suspend fun rebindAudioPath(oldPath: String, newPath: String) {
        // Library index row (alias-safe).
        _library.value = _library.value.map { t ->
            if (!pathsReferToSameFile(t.filePath, oldPath)) t else t.copy(
                filePath = newPath,
                displayPath = if (t.displayPath != null &&
                    pathsReferToSameFile(t.displayPath, oldPath)
                ) {
                    newPath
                } else {
                    t.displayPath
                },
            )
        }

        // Playlist matches.
        _playlists.value = _playlists.value.map { pl ->
            pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    val m = row.match ?: return@map row
                    if (!pathsReferToSameFile(m.local.filePath, oldPath)) return@map row
                    row.copy(
                        match = m.copy(
                            local = m.local.copy(
                                filePath = newPath,
                                displayPath = if (m.local.displayPath != null &&
                                    pathsReferToSameFile(m.local.displayPath, oldPath)
                                ) {
                                    newPath
                                } else {
                                    m.local.displayPath
                                },
                            ),
                        ),
                    )
                },
            )
        }

        // Manual pins.
        val links = _manualLinks.value
        val updatedLinks = links.copy(
            byPlaylist = links.byPlaylist.mapValues { (_, tracks) ->
                tracks.mapValues { (_, p) ->
                    if (pathsReferToSameFile(p, oldPath)) newPath else p
                }
            },
        )
        if (updatedLinks != links) _manualLinks.value = updatedLinks

        // Live queue + now-playing.
        val newResolved = com.slotify.app.data.resolveSymlinkTarget(newPath)
        queue = queue.map { e ->
            if (pathsReferToSameFile(e.path, oldPath)) e.copy(path = newResolved) else e
        }
        publishQueue()
        _nowPlaying.value = _nowPlaying.value?.let { np ->
            if (pathsReferToSameFile(np.path, oldPath)) np.copy(path = newResolved) else np
        }

        // Fingerprint reverse-lookup keys off path — re-key so findByFingerprint
        // returns the live file after a move.
        runCatching { fingerprintsStore.movePath(oldPath, newPath) }

        withContext(Dispatchers.IO) {
            repository.saveLibrary(_library.value)
            repository.savePlaylists(_playlists.value)
            repository.saveManualLinks(_manualLinks.value)
        }

        healMissingMatches()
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

    /** Advance without changing this file (session-only skip). */
    fun fixNamesSkip() {
        val session = _fixNames.value ?: return
        _fixNames.value = session.copy(index = session.index + 1, error = null)
    }

    fun closeFixSongNames() {
        _fixNames.value = null
        // Flush any pending state — a lost save must never strand links.
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { repository.saveLibrary(_library.value) }
                runCatching { repository.savePlaylists(_playlists.value) }
                runCatching { repository.saveManualLinks(_manualLinks.value) }
            }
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

    /** Start a metaplaylist session: exclusive queue, audio-first, O(k) top-up. */
    fun playMetaplay(metaplayId: String, startWith: LocalTrack? = null) {
        val item = metaplayManager.find(metaplayId) ?: return
        scope.launch { playMetaplayNow(item, startWith) }
    }

    /** Double-tap / explicit pick: begin MetaPlay at this track (same as playlist play). */
    fun playMetaplayTrack(metaplayId: String, track: LocalTrack) {
        playMetaplay(metaplayId, startWith = track)
    }

    private suspend fun playMetaplayNow(item: Metaplaylist, startWith: LocalTrack? = null) {
        persistPlaybackProgress()
        _isRadioMode.value = false
        _radioLoudnessStatus.value = null
        _radioLookaheadPaths.value = emptySet()
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
        _activePlaylistId.value = null
        librarySource = emptyList()
        rebuildLibrarySourceIndex()
        artistSession = null
        removedFromQueue = emptySet()

        if (metaplayManager.beginSession(item.id) == null) return
        val start = startWith ?: metaplayManager.firstTrack(item, _playedKeys.value)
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
        queue = listOf(entryForLibraryTrack(start))
        queueIndex = 0
        publishQueue()
        playAt(0)
    }

    /** O(k) refill after player.load — all walk logic lives in MetaplaylistManager. */
    private fun topUpMetaplay() {
        if (!metaplayManager.isActive) return
        if (_activePlaylistId.value != null) return
        if (queue.isEmpty()) return
        val need = UP_NEXT_MIN_TRACKS - (queue.lastIndex - queueIndex)
        if (need <= 0) return
        val item = metaplayManager.find(metaplayManager.activeId.value ?: return) ?: return
        val queuedPaths = queue.mapTo(HashSet()) { it.path }
        var refill = metaplayManager.refill(
            item = item,
            count = need,
            playedPaths = _playedKeys.value,
            queuedPaths = queuedPaths,
        )
        if (refill.clearPlayedPaths.isNotEmpty()) {
            _playedKeys.value = _playedKeys.value - refill.clearPlayedPaths
            refill = metaplayManager.refill(
                item = item,
                count = need,
                playedPaths = _playedKeys.value,
                queuedPaths = queuedPaths,
            )
        }
        if (refill.tracks.isEmpty()) return
        queue = queue + refill.tracks.map { entryForLibraryTrack(it) }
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

    // ── Manual file links (unmatched rows) ──────────────────────────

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

    // ── Playback ─────────────────────────────────────────────────────

    /**
     * Play a specific playlist row ([fromRowIndex] = original playlist index).
     * - Same row already loaded → toggle pause/resume.
     * - Any other row (including while another track is playing/paused) →
     *   start **that** row, never blindly resume a different track.
     */
    fun playPlaylist(playlistId: String, fromRowIndex: Int = 0) {
        val sameRowLoaded = _activePlaylistId.value == playlistId &&
            _nowPlaying.value != null &&
            queue.isNotEmpty() &&
            currentOriginalRowIndex(playlistId) == fromRowIndex
        if (sameRowLoaded) {
            if (player.snapshot.value.isPlaying) {
                persistPlaybackProgress()
                intentionalPause = true
                player.pause()
                emit("Paused — press play to resume")
            } else {
                intentionalPause = false
                playIntentAtMs = nowMs()
                player.play()
            }
            return
        }
        startPlaylist(playlistId, fromRowIndex, fromRowTap = true)
    }

    /**
     * Play / stop toggle for a playlist card or detail header button.
     * - Playing this playlist → pause (persist for resume).
     * - Paused on this playlist → resume the **current** track.
     * - Otherwise start (or resume from persisted track index + position).
     */
    fun togglePlaylistPlay(playlistId: String, fromRowIndex: Int = 0) {
        val playingThis = _activePlaylistId.value == playlistId &&
            _nowPlaying.value != null &&
            player.snapshot.value.isPlaying
        if (playingThis) {
            persistPlaybackProgress()
            intentionalPause = true
            player.pause()
            emit("Paused — press play to resume")
            return
        }
        // Same playlist, paused with a queue → resume in place (playlist button).
        if (fromRowIndex == 0 &&
            _activePlaylistId.value == playlistId &&
            _nowPlaying.value != null &&
            queue.isNotEmpty() &&
            queueIndex in queue.indices
        ) {
            intentionalPause = false
            playIntentAtMs = nowMs()
            player.play()
            return
        }
        startPlaylist(playlistId, fromRowIndex)
    }

    /** Original playlist row index of the track currently in the queue, or null. */
    private fun currentOriginalRowIndex(playlistId: String): Int? {
        val key = queue.getOrNull(queueIndex)?.trackKey ?: return null
        val pl = _playlists.value.find { it.id == playlistId } ?: return null
        return pl.resolvedTracks
            .indexOfFirst { Matcher.trackKey(it.remote) == key }
            .takeIf { it >= 0 }
    }

    private fun startPlaylist(playlistId: String, fromRowIndex: Int = 0, fromRowTap: Boolean = false) {
        val initial = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        if (initial.trashed) {
            emit("Playlist is in the trash — restore it first")
            return
        }
        // Revert rows whose file vanished so a tap never lands on a dead link.
        healMissingMatches(playlistId)
        val playlist = _playlists.value.firstOrNull { it.id == playlistId } ?: return
        // Snapshot whatever was playing before we rebuild the queue.
        if (queue.isNotEmpty() && queueIndex in queue.indices && _activePlaylistId.value != null) {
            persistPlaybackProgress()
        }

        val playable = playlist.resolvedTracks.withIndex().mapNotNull { (index, row) ->
            if (row.mark == RowMark.SKIP || row.mark == RowMark.DELETE) return@mapNotNull null
            val match = row.match ?: return@mapNotNull null
            Triple(index, row, match)
        }
        if (playable.isEmpty()) {
            emit("No local matches in \"${playlist.name}\" yet — scan your library first")
            return
        }

        val saved = playbackStore.byPlaylist[playlistId]
        val hasSavedProgress = saved != null &&
            saved.orderKeys.isNotEmpty() &&
            saved.orderIndex in saved.orderKeys.indices
        val useSavedOrder = useSavedProgress(fromRowTap, fromRowIndex, hasSavedProgress)
        val savedProgress = if (useSavedOrder) saved else null

        val keysToEntries = playable.associate { (_, row, match) ->
            Matcher.trackKey(row.remote) to QueueEntry(
                path = com.slotify.app.data.resolveSymlinkTarget(match.local.filePath),
                title = row.remote.name,
                artist = row.remote.artistNames.ifBlank { match.local.displayArtist },
                trackKey = Matcher.trackKey(row.remote),
            )
        }

        val mode = _playbackMode.value
        val orderedKeys: List<String> = when {
            savedProgress != null -> {
                val existing = savedProgress.orderKeys.filter { it in keysToEntries }
                val missing = keysToEntries.keys.filterNot { it in existing.toSet() }
                if (mode == PlaybackMode.SHUFFLE && missing.isNotEmpty()) {
                    (existing + missing.shuffled())
                } else {
                    existing + missing
                }
            }
            else -> {
                val all = playable.map { (_, row, _) -> Matcher.trackKey(row.remote) }
                if (mode == PlaybackMode.SHUFFLE) all.shuffled() else all
            }
        }
        if (orderedKeys.isEmpty()) {
            emit("No playable tracks in \"${playlist.name}\"")
            return
        }

        val fullQueue = orderedKeys.mapNotNull { keysToEntries[it] }
        val resolvedIndex = if (savedProgress != null) {
            val key = savedProgress.orderKeys[savedProgress.orderIndex]
            fullQueue.indexOfFirst { it.trackKey == key }.takeIf { it >= 0 } ?: 0
        } else {
            val orig = playable.indexOfFirst { it.first >= fromRowIndex }
            val origKey = playable.getOrNull(orig)?.let { Matcher.trackKey(it.second.remote) }
            (origKey?.let { k -> fullQueue.indexOfFirst { it.trackKey == k } } ?: 0)
                .takeIf { it >= 0 } ?: 0
        }
        artistSession = null
        removedFromQueue = emptySet() // fresh queue session — removals no longer apply
        clearMetaplaySession()
        // Playlists always get a full materialized queue so Up Next shows every
        // remaining track (at least UP_NEXT_MIN_TRACKS when the playlist is long enough).
        // Artist-mode history-only applies to artist/library sessions, not
        // playlist detail (a stuck ARTIST_* mode used to leave 1 track = empty Next).
        queue = fullQueue
        publishQueue()
        val startPos = savedProgress?.positionMs?.coerceAtLeast(0L) ?: 0L
        // Playlist owns the queue — Radio is library-only (user, 0.3.0).
        _isRadioMode.value = false
        _radioLoudnessStatus.value = null
        _radioLookaheadPaths.value = emptySet()
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
        _activePlaylistId.value = playlistId
        queueIndex = resolvedIndex.coerceIn(0, queue.lastIndex)
        playAt(queueIndex, seekToMs = startPos)
        persistPlaybackProgress()
    }

    fun setShuffle(enabled: Boolean) =
        applyMode(if (enabled) PlaybackMode.SHUFFLE else PlaybackMode.LINEAR)

    /** Cycle Linear → Shuffle → Artist (2) → Artist (all); keeps the current song (S3). */
    fun cyclePlaybackMode() = applyMode(_playbackMode.value.cycle())

    private val _pendingResetPick = MutableStateFlow<PickAction?>(null)
    /** Non-null → show the reset-played dialog before starting this pick. */
    val pendingResetPick: StateFlow<PickAction?> = _pendingResetPick.asStateFlow()

    /**
     * Set by “Just play this” — stop asking for the rest of the session.
     * Cleared only by an explicit “Reset all played” (or a pass that clears the set).
     */
    private var resetAskSuppressed = false

    /** Playlist row pick — asks only when this row's file already played (S6). */
    fun requestPlaylistPick(playlistId: String, fromRowIndex: Int) {
        val sameRow = _nowPlaying.value != null &&
            _activePlaylistId.value == playlistId &&
            currentOriginalRowIndex(playlistId) == fromRowIndex
        if (sameRow) {
            playPlaylist(playlistId, fromRowIndex)
            return
        }
        val file = _playlists.value.find { it.id == playlistId }
            ?.resolvedTracks?.getOrNull(fromRowIndex)?.match?.local?.filePath
        if (!shouldAskResetPlayed(file, _playedKeys.value, resetAskSuppressed)) {
            playPlaylist(playlistId, fromRowIndex)
            return
        }
        _pendingResetPick.value = PickAction.Playlist(playlistId, fromRowIndex)
    }

    /** Library row pick — asks only when this row is already greyed (S6). */
    fun requestLibraryPick(tracks: List<LocalTrack>, index: Int) {
        val track = tracks.getOrNull(index) ?: return
        val queueKey = "lib:${track.filePath}"
        val sameRow = _activePlaylistId.value == null &&
            _nowPlaying.value != null &&
            queue.getOrNull(queueIndex)?.trackKey == queueKey
        // playedKeys holds plain file paths — compare the path, not the queue key.
        if (sameRow || !shouldAskResetPlayed(track.filePath, _playedKeys.value, resetAskSuppressed)) {
            playLibrary(tracks, index)
            return
        }
        _pendingResetPick.value = PickAction.Library(tracks, index)
    }

    /** Dialog answer: [reset] clears played keys, then the pick plays. */
    fun resolvePendingResetPick(reset: Boolean) {
        val action = _pendingResetPick.value ?: return
        _pendingResetPick.value = null
        if (reset) {
            _playedKeys.value = emptySet()
            resetAskSuppressed = false
        } else {
            // “Just play this” — do not nag again this session.
            resetAskSuppressed = true
        }
        when (action) {
            is PickAction.Playlist -> playPlaylist(action.playlistId, action.fromRowIndex)
            is PickAction.Library -> playLibrary(action.tracks, action.index)
        }
    }

    fun cancelPendingResetPick() {
        _pendingResetPick.value = null
    }

    private fun applyMode(next: PlaybackMode) {
        // Ignore rapid multi-taps (user waiting on a slow response queues presses).
        val now = nowMs()
        if (now - lastModeChangeAtMs < MODE_TAP_DEBOUNCE_MS) return
        lastModeChangeAtMs = now

        // Artist modes abandon the full-library Radio window (lazy future picks).
        if (next.isArtistMode()) {
            _isRadioMode.value = false
            _radioLoudnessStatus.value = null
            _radioLookaheadPaths.value = emptySet()
            radioLookaheadJob?.cancel()
            radioLookaheadJob = null
        }
        // Update mode **immediately** so the button icon is not stuck behind
        // a full-library queue rebuild (that used to take seconds on Android).
        _playbackMode.value = next
        _shuffleEnabled.value = next != PlaybackMode.LINEAR
        playbackStore = playbackStore.copy(shuffle = next != PlaybackMode.LINEAR, mode = next.name)
        scope.launch(Dispatchers.IO) { repository.savePlayback(playbackStore) }
        if (queue.isEmpty()) return
        if (next.isArtistMode()) {
            artistSession = null
            restartArtistSessionAroundCurrent()
            return
        }
        // LINEAR / SHUFFLE: rebuild around the current song.
        scope.launch(Dispatchers.Default) {
            val currentKey = queue.getOrNull(queueIndex)?.trackKey
            if (_isRadioMode.value && next == PlaybackMode.SHUFFLE && librarySourceByKey.isNotEmpty()) {
                // Radio floor only — O(k) sample, not a full-library rebuild.
                val picks = pickUpNextTracks(
                    pool = librarySource,
                    count = UP_NEXT_MIN_TRACKS,
                    excludeKeys = removedFromQueue + librarySkipKeys,
                )
                val entries = ArrayList<QueueEntry>(picks.size + 1)
                val cur = currentKey?.let { queue.find { q -> q.trackKey == it } }
                if (cur != null) entries.add(cur)
                for (p in picks) {
                    val e = entryForLibraryTrack(p)
                    if (entries.none { it.trackKey == e.trackKey }) entries.add(e)
                }
                if (entries.isEmpty()) return@launch
                queue = entries
                queueIndex = currentKey?.let { k ->
                    entries.indexOfFirst { it.trackKey == k }.takeIf { i -> i >= 0 }
                } ?: 0
                publishQueue()
                persistPlaybackProgress()
                return@launch
            }
            val sourceKeys = currentSourceKeys()
            if (sourceKeys.isEmpty()) return@launch
            val byKey = HashMap<String, QueueEntry>(queue.size + sourceKeys.size)
            for (e in queue) byKey[e.trackKey] = e
            val libByKey = HashMap<String, LocalTrack>(librarySource.size)
            for (t in librarySource) libByKey["lib:${t.filePath}"] = t
            val reordered = if (next == PlaybackMode.SHUFFLE) {
                val rest = sourceKeys.filter { it != currentKey }.shuffled()
                val head = if (currentKey != null) listOf(currentKey) + rest else rest
                if (_isRadioMode.value) head.take(UP_NEXT_MIN_TRACKS) else head
            } else {
                sourceKeys
            }
            val newQueue = ArrayList<QueueEntry>(reordered.size)
            for (k in reordered) {
                byKey[k]?.let {
                    newQueue.add(it)
                    continue
                }
                val local = libByKey[k] ?: continue
                // Library rows: no symlink probe (open follows links).
                newQueue.add(entryForLibraryTrack(local))
            }
            if (newQueue.isEmpty()) return@launch
            queue = newQueue
            queueIndex = currentKey?.let { k ->
                newQueue.indexOfFirst { it.trackKey == k }.takeIf { i -> i >= 0 }
            } ?: 0
            publishQueue()
            persistPlaybackProgress()
        }
    }

    /** Full playable source keys for the active playlist, or the library snapshot. */
    private fun currentSourceKeys(): List<String> = _activePlaylistId.value
        ?.let { id -> _playlists.value.find { it.id == id } }
        ?.resolvedTracks
        ?.filter { it.mark != RowMark.SKIP && it.mark != RowMark.DELETE && it.match != null }
        ?.map { Matcher.trackKey(it.remote) }
        ?: if (librarySourceByKey.isNotEmpty()) {
            librarySourceByKey.keys.toList()
        } else {
            librarySource.map { "lib:${it.filePath}" }
        }

    /** Build a queue entry for a source key that is not in the current queue. */
    private fun queueEntryForKey(key: String): QueueEntry? {
        val plId = _activePlaylistId.value
        if (plId != null) {
            val row = _playlists.value.find { it.id == plId }
                ?.resolvedTracks?.find { Matcher.trackKey(it.remote) == key } ?: return null
            val match = row.match ?: return null
            return QueueEntry(
                path = com.slotify.app.data.resolveSymlinkTarget(match.local.filePath),
                title = row.remote.name,
                artist = row.remote.artistNames.ifBlank { match.local.displayArtist },
                trackKey = key,
            )
        }
        // O(1) lookup — librarySource.find was O(n) per top-up pick.
        // Path: raw filePath (no symlink probe) — open() follows links; the
        // extra Files.isSymbolicLink per pick made Up Next builds crawl on FUSE.
        val local = librarySourceByKey[key] ?: return null
        return entryForLibraryTrack(local)
    }

    /** Queue row for a library track without a filesystem symlink probe. */
    private fun entryForLibraryTrack(t: LocalTrack): QueueEntry = QueueEntry(
        path = t.filePath,
        title = t.displayTitle,
        artist = t.displayArtist,
        trackKey = "lib:${t.filePath}",
    )

    /** Lazily rebuilt when [librarySource] is replaced — key → row for top-ups. */
    private var librarySourceByKey: Map<String, LocalTrack> = emptyMap()
    /** Skip/delete keys for the current [librarySource] — rebuilt with the index. */
    private var librarySkipKeys: Set<String> = emptySet()

    private fun rebuildLibrarySourceIndex() {
        val map = HashMap<String, LocalTrack>(librarySource.size)
        val skips = HashSet<String>()
        for (t in librarySource) {
            val key = "lib:${t.filePath}"
            map[key] = t
            if (t.mark == RowMark.SKIP || t.mark == RowMark.DELETE) skips.add(key)
        }
        librarySourceByKey = map
        librarySkipKeys = skips
    }

    private fun artistItems(): List<ArtistSourceItem> {
        val plId = _activePlaylistId.value
        if (plId != null) {
            val rows = _playlists.value.find { it.id == plId }?.resolvedTracks ?: return emptyList()
            return rows.mapNotNull { row ->
                if (row.mark == RowMark.SKIP || row.mark == RowMark.DELETE || row.match == null) {
                    return@mapNotNull null
                }
                val raw = row.remote.artistNames.ifBlank { row.match.local.displayArtist }
                val primary = row.remote.primaryArtist.ifBlank { primaryArtistName(raw) }
                ArtistSourceItem(
                    key = Matcher.trackKey(row.remote),
                    artist = primary.ifBlank { "Unknown artist" },
                    allArtists = row.remote.artists.map { it.name }
                        .ifEmpty { splitArtistList(raw) }
                        .ifEmpty { listOf(primary) },
                )
            }
        }
        return librarySource.map { t ->
            val raw = t.displayArtist
            ArtistSourceItem(
                key = "lib:${t.filePath}",
                artist = primaryArtistName(raw),
                allArtists = splitArtistList(raw),
            )
        }
    }

    private fun ensureArtistSession(): ArtistSession? {
        artistSession?.let { return it }
        val items = artistItems().takeIf { it.isNotEmpty() } ?: return null
        val per = if (_playbackMode.value == PlaybackMode.ARTIST_2) 2 else Int.MAX_VALUE
        return ArtistSession(items, per).also { artistSession = it }
    }

    /**
     * Materialize at least [minAhead] artist-session picks into the queue so
     * Up Next shows the rest of this artist’s block **and** the next artists
     * (ARTIST_2 → two per artist until the window is full). Stops early only
     * when the source has fewer than [minAhead] playable tracks left.
     *
     * Library/artist sessions only — playlists already hold the full list
     * (Up Next = every remaining track, capped by playlist length).
     */
    private fun prefillArtistUpcoming(minAhead: Int = UP_NEXT_MIN_TRACKS) {
        if (!_playbackMode.value.isArtistMode()) return
        if (_activePlaylistId.value != null) return
        val session = ensureArtistSession() ?: return
        val skipped = markedSkipKeys()
        // Total playable in this session — never invent more than the library has.
        val sourceSize = artistItems().size
        val targetUpcoming = minOf(minAhead, (sourceSize - 1).coerceAtLeast(0))
        var guard = 0
        val maxAdds = targetUpcoming * 3 + 8
        while (queue.size - (queueIndex + 1) < targetUpcoming && guard++ < maxAdds) {
            val already = queue.drop(queueIndex).map { it.trackKey }.toSet()
            // Include the playing track so restartAround’s current song is not re-queued.
            var excluded = playedSessionKeys() + already
            var key = session.next(excluded)
            if (key == null) {
                session.reshuffle()
                _playedKeys.value = emptySet()
                excluded = already + setOfNotNull(queue.getOrNull(queueIndex)?.trackKey)
                key = session.next(excluded)
            }
            if (key == null) break
            if (key in skipped || key in already) continue
            val entry = queue.find { it.trackKey == key } ?: queueEntryForKey(key) ?: break
            queue = queue + entry
        }
        publishQueue()
    }

    private fun restartArtistSessionAroundCurrent() {
        anchorArtistSessionToCurrent()
    }

    /**
     * Build the artist session around the song being started: the current
     * artist's block plays first (current song counts toward the quota), with
     * collab partners as fallback when the primary block runs dry (S5).
     */
    private fun anchorArtistSessionToCurrent() {
        val session = ensureArtistSession() ?: return
        val currentKey = queue.getOrNull(queueIndex)?.trackKey ?: return
        val item = artistItems().find { it.key == currentKey } ?: return
        session.restartAround(item.artist, item.allArtists)
    }

    /**
     * playedKeys holds file paths (grey-out space); ArtistSession keys are
     * track keys — map the active source's played rows into key space so the
     * session never repeats a song.
     */
    private fun playedSessionKeys(): Set<String> {
        val paths = _playedKeys.value
        if (paths.isEmpty()) return emptySet()
        val plId = _activePlaylistId.value
        if (plId != null) {
            val rows = _playlists.value.find { it.id == plId }?.resolvedTracks ?: return emptySet()
            return rows.filter { it.match?.local?.filePath in paths }
                .map { Matcher.trackKey(it.remote) }
                .toSet()
        }
        return paths.map { "lib:$it" }.toSet()
    }

    /** Keys marked skip/delete in the active source right now (advance-time guard). */
    private fun markedSkipKeys(): Set<String> {
        val plId = _activePlaylistId.value
        if (plId != null) {
            return _playlists.value.find { it.id == plId }
                ?.resolvedTracks
                ?.filter { it.mark == RowMark.SKIP || it.mark == RowMark.DELETE }
                ?.map { Matcher.trackKey(it.remote) }
                ?.toSet()
                ?: emptySet()
        }
        return _library.value
            .filter { it.mark == RowMark.SKIP || it.mark == RowMark.DELETE }
            .map { "lib:${it.filePath}" }
            .toSet()
    }

    /** Snapshot index + position into [playbackStore] and write playback.json. */
    private fun persistPlaybackProgress() {
        if (logPos != null) return // position on screen belongs to a log track, not the live queue
        val plId = _activePlaylistId.value ?: return
        val idx = queueIndex
        if (idx !in queue.indices) return
        val position = player.snapshot.value.positionMs.coerceAtLeast(0L)
        val progress = PlaylistProgress(
            orderKeys = queue.map { it.trackKey },
            orderIndex = idx,
            positionMs = position,
        )
        playbackStore = playbackStore.copy(
            activePlaylistId = plId,
            shuffle = _playbackMode.value != PlaybackMode.LINEAR,
            mode = _playbackMode.value.name,
            byPlaylist = playbackStore.byPlaylist + (plId to progress),
        )
        scope.launch { repository.savePlayback(playbackStore) }
    }

    /**
     * Full-library Radio: shuffle every playable track, enable Radio session
     * (lookahead loudness + lock-screen label), and on the first start of each
     * local day clear all library played marks so greyed rows open up again.
     * Same-day restarts keep the current played set.
     */
    fun startRadioMode() {
        val playable = _library.value.filter { it.mark == null }
        if (playable.isEmpty()) {
            emit("Library is empty — nothing to radio")
            return
        }
        // Settings/queue work can hit disk — never on the click thread.
        scope.launch {
            val today = localDayKey()
            val s = _settings.value
            val resetPlayed = shouldResetRadioPlayed(s.radioPlayedResetDayKey, today)
            if (resetPlayed) {
                _playedKeys.value = emptySet()
                resetAskSuppressed = false
                updateSettings { it.copy(radioPlayedResetDayKey = today) }
            }
            _isRadioMode.value = true
            _radioLoudnessStatus.value = null
            _radioLookaheadPaths.value = emptySet()
            radioPathFails.clear()
            radioSkipPaths.clear()
            radioLastProgressAtMs = 0L
            // Force shuffle so the mode button / cycle stay consistent with Radio.
            if (_playbackMode.value != PlaybackMode.SHUFFLE) {
                _playbackMode.value = PlaybackMode.SHUFFLE
                _shuffleEnabled.value = true
                playbackStore = playbackStore.copy(shuffle = true, mode = PlaybackMode.SHUFFLE.name)
                scope.launch(Dispatchers.IO) { repository.savePlayback(playbackStore) }
            }
            // **Audio first** — do not await radio-mean persist (loudness.json
            // rewrite) before the first track. Profile catches up in parallel.
            // Do **not** kickRadioLookahead here: the queue is still empty/stale
            // until playLibraryNow fills it — that showed “0/0 ready” and the
            // later kick was a no-op while the job idled on an empty window.
            val startIndex = playable.indices.random()
            playLibrary(playable, startIndex)
            scope.launch(Dispatchers.Default) {
                runCatching { recomputeSessionLoudnessMean() }
            }
            emit(
                if (resetPlayed) "Radio mode · played reset for today"
                else "Radio mode",
            )
        }
    }

    /**
     * Radio prep worker: keep filling the next [RADIO_LOOKAHEAD] tracks with
     * loudness (then light metadata). Stays alive for the whole Radio session.
     *
     * Policy: one bad file → count and **move to the next file immediately**;
     * after [RADIO_MAX_PATH_FAILS] hard-skip that path only. Never abort the
     * window; the watchdog restarts this job if it dies or stalls.
     */
    private fun kickRadioLookahead() {
        if (!_isRadioMode.value || !supportsLoudnessBalance()) return
        if (radioLookaheadJob?.isActive == true) return
        // IO: FFmpeg decode + loudness.json persist must never share Main
        // (or starve Default while the player/UI need CPU).
        radioLookaheadJob = scope.launch(Dispatchers.IO) {
            while (isActive && _isRadioMode.value) {
                try {
                    // Upcoming only — never analyse the playing track first
                    // (play must not wait on ffmpeg). Each next song has a full
                    // track length to finish before the playhead reaches it.
                    val windowPaths = queue
                        .drop(queueIndex + 1)
                        .map { it.path }
                        .take(RADIO_LOOKAHEAD)
                    val todo = radioLookaheadTodo(
                        windowPaths,
                        RADIO_LOOKAHEAD,
                        skip = radioSkipPaths,
                        alreadyAnalysed = { p -> loudnessStore.track(p) != null },
                    )
                    _radioLookaheadPaths.value = windowPaths.toSet()

                    fun progress(): String {
                        val n = radioWindowAnalysedCount(windowPaths) { p ->
                            loudnessStore.track(p) != null || p in radioSkipPaths
                        }
                        return radioProgressLabel(n, windowPaths.size)
                    }

                    if (todo.isEmpty()) {
                        // Empty window = queue not filled yet — not “0/0 ready”.
                        if (windowPaths.isEmpty()) {
                            _radioLoudnessStatus.value = "Radio · preparing Up Next…"
                            delay(250L)
                            continue
                        }
                        _radioLoudnessStatus.value = "Radio loudness ready · ${progress()}"
                        delay(RADIO_LOOKAHEAD_IDLE_MS)
                        continue
                    }

                    var progressed = false
                    for (path in todo) {
                        if (!_isRadioMode.value || !isActive) break
                        if (path in radioSkipPaths) continue
                        if (loudnessStore.track(path) != null) continue

                        val name = path.substringAfterLast('/')
                        _radioLoudnessStatus.value =
                            "Analysing loudness · $name · ${progress()}"

                        // Direct call (same path that produced chips before).
                        val r = runCatching { analyseFileLoudness(path) }.getOrNull()
                        if (r == null) {
                            // Fail → next track now; hard-skip only after N tries.
                            if (radioNotePathFailure(radioPathFails, path)) {
                                radioSkipPaths += path
                                _radioLoudnessStatus.value =
                                    "Skipped $name · ${progress()}"
                            }
                            continue
                        }

                        val stored = runCatching {
                            loudnessStore.putTrack(path, r)
                            runCatching { fingerprintsStore.ensure(path) }
                            recomputeSessionLoudnessMean()
                        }.isSuccess
                        if (stored) {
                            progressed = true
                            radioLastProgressAtMs = nowMs()
                            radioPathFails.remove(path)
                            // Live track just got a chip — push correction now
                            // (revision collector also runs; this closes the gap).
                            val np = _nowPlaying.value?.path
                            if (np != null && loudnessKey(np) == loudnessKey(path)) {
                                applyLoudnessToPlayer(np)
                            }
                        } else if (radioNotePathFailure(radioPathFails, path)) {
                            radioSkipPaths += path
                        }
                        // Yield between files — let prepare/UI/player breathe.
                        delay(LOUDNESS_ANALYSE_GAP_MS)
                    }

                    if (!_isRadioMode.value) break

                    // Loudness window full → fill one missing metadata row per idle tick.
                    if (!progressed && todo.all { loudnessStore.track(it) != null || it in radioSkipPaths }) {
                        val metaTarget = windowPaths.firstOrNull { p -> pathNeedsRadioMeta(p) }
                        if (metaTarget != null) {
                            _radioLoudnessStatus.value =
                                "Radio metadata · ${metaTarget.substringAfterLast('/')} · ${progress()}"
                            fetchRadioMeta(metaTarget)
                        }
                    }

                    if (!progressed) delay(RADIO_LOOKAHEAD_RETRY_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(RADIO_LOOKAHEAD_RETRY_MS)
                }
            }
            if (!_isRadioMode.value) {
                _radioLoudnessStatus.value = null
                _radioLookaheadPaths.value = emptySet()
            }
        }
    }

    private fun pathNeedsRadioMeta(path: String): Boolean {
        val track = _library.value.find { t ->
            t.filePath == path ||
                com.slotify.app.data.resolveSymlinkTarget(t.filePath) == path
        } ?: return false
        return metadataStore.get(canonicalTrackKey(track.filePath)) == null
    }

    /**
     * One metadata enrich for a library path — failures never kill Radio.
     * Writes under [canonicalTrackKey] (the only durable key once a file exists).
     */
    private suspend fun fetchRadioMeta(path: String) {
        val track = _library.value.find { t ->
            t.filePath == path ||
                com.slotify.app.data.resolveSymlinkTarget(t.filePath) == path
        } ?: return
        runCatching {
            musicMeta.enrichTrack(
                trackKey = canonicalTrackKey(track.filePath),
                title = stripOfficialNoise(track.displayTitle),
                artist = track.displayArtist.takeIf { it != "Unknown artist" } ?: "",
                album = track.album,
                isrc = track.isrc ?: "",
            )
        }
    }

    /** 0–99 chip for a queue path when chips are enabled and the track is analysed. */
    fun loudnessChipForPath(path: String): Int? {
        if (!_settings.value.showLoudnessChips) return null
        if (!supportsLoudnessBalance()) return null
        loudnessStore.track(path)?.let { return it.chip0_99 }
        // Queue paths are symlink-resolved; library rows may still hold the raw path.
        return loudnessStore.track(com.slotify.app.data.resolveSymlinkTarget(path))?.chip0_99
    }

    private var ensureLoudnessJob: Job? = null

    /**
     * Background-fill loudness for a visible list (album / folder) without a
     * full-library batch. Skip-if-analysed; one file at a time; never blocks UI.
     * Entire body runs on IO — the caller is often a Main LaunchedEffect.
     */
    fun ensureLoudnessForTracks(tracks: List<LocalTrack>) {
        if (!supportsLoudnessBalance()) return
        if (ensureLoudnessJob?.isActive == true) return
        ensureLoudnessJob = scope.launch(Dispatchers.IO) {
            val todo = tracks
                .map { it.filePath }
                .distinct()
                .filter { loudnessStore.track(it) == null }
            if (todo.isEmpty()) return@launch
            for (path in todo) {
                if (!isActive) break
                if (loudnessStore.track(path) != null) continue
                val r = runCatching { analyseFileLoudness(path) }.getOrNull() ?: continue
                runCatching {
                    loudnessStore.putTrack(path, r)
                    runCatching { fingerprintsStore.ensure(path) }
                }
                // Gap between files so album open / playback is not starved.
                delay(LOUDNESS_ANALYSE_GAP_MS)
            }
        }
    }

    /** Play the local library starting at [fromIndex] (search-filtered view passes its own index).
     *  [enableRadio=false] plays a non-Radio queue (album-as-playlist) without lookahead. */
    fun playLibrary(tracks: List<LocalTrack>, fromIndex: Int = 0, enableRadio: Boolean = true) {
        if (tracks.isEmpty()) return
        // Queue build resolves every path (symlinks) — off the click/Main thread.
        scope.launch {
            playLibraryNow(tracks, fromIndex, enableRadio)
        }
    }

    private suspend fun playLibraryNow(tracks: List<LocalTrack>, fromIndex: Int, enableRadio: Boolean) {
        persistPlaybackProgress()
        _activePlaylistId.value = null
        clearMetaplaySession()
        val mode = _playbackMode.value
        // Tracks view (and any full library queue) IS Radio mode — lookahead
        // loudness must start even when the user never presses the Radio button.
        // Artist modes stay out (lazy future picks; no materialized window).
        if (enableRadio && !mode.isArtistMode()) {
            _isRadioMode.value = true
        } else {
            _isRadioMode.value = false
            _radioLoudnessStatus.value = null
            _radioLookaheadPaths.value = emptySet()
        }
        val playable = tracks.filter { it.mark == null }
        if (playable.isEmpty()) {
            emit("Every row here is marked skip or delete")
            return
        }
        librarySource = playable
        rebuildLibrarySourceIndex()
        artistSession = null
        removedFromQueue = emptySet() // fresh queue session — removals no longer apply

        // **Audio first:** resolve only the start row and load it. Mapping the
        // whole library (symlink resolve per file) used to delay the first note.
        val startIndex = fromIndex.coerceIn(0, playable.lastIndex)
        val startTrack = playable[startIndex]
        val startEntry = entryForLibraryTrack(startTrack)
        queue = listOf(startEntry)
        queueIndex = 0
        publishQueue()
        if (mode.isArtistMode()) {
            anchorArtistSessionToCurrent()
        }
        playAt(0)
        if (_isRadioMode.value && _radioLoudnessStatus.value == null) {
            _radioLoudnessStatus.value = "Radio · preparing loudness…"
            kickRadioLookahead()
        }

        // Fill the rest of the queue off the critical path (loudness analysis
        // and Up Next never block the first track).
        if (mode.isArtistMode()) {
            prefillArtistUpcoming()
            return
        }
        scope.launch(Dispatchers.Default) {
            val startKey = startEntry.trackKey
            val radioShuffle = _isRadioMode.value && mode == PlaybackMode.SHUFFLE
            val shortOfFloor = if (radioShuffle) {
                queue.size < UP_NEXT_MIN_TRACKS
            } else {
                queue.size == 1 && queue.first().trackKey == startKey
            }
            if (shortOfFloor) {
                if (radioShuffle) {
                    // O(k) sample — do not filter/shuffle the whole library.
                    val picks = pickUpNextTracks(
                        pool = playable,
                        count = (UP_NEXT_MIN_TRACKS - queue.size).coerceAtLeast(0),
                        excludeKey = startKey,
                        excludeKeys = queue.mapTo(HashSet()) { it.trackKey } + removedFromQueue,
                    )
                    if (queue.firstOrNull()?.trackKey == startKey) {
                        queue = queue + picks.map { entryForLibraryTrack(it) }
                        publishQueue()
                    }
                } else {
                    val rest = playable
                        .filter { "lib:${it.filePath}" != startKey }
                        .map { entryForLibraryTrack(it) }
                    val existing = queue.filter { it.trackKey != startKey }
                    val filled = if (mode == PlaybackMode.SHUFFLE) {
                        listOf(startEntry) + (existing + rest).shuffled()
                    } else {
                        listOf(startEntry) + existing + rest
                    }
                    if (queue.firstOrNull()?.trackKey == startKey) {
                        queue = filled
                        queueIndex = queue.indexOfFirst { it.trackKey == startKey }.coerceAtLeast(0)
                        publishQueue()
                    }
                }
            }
            if (_isRadioMode.value) {
                kickRadioLookahead()
                if (_radioLoudnessStatus.value == null) {
                    _radioLoudnessStatus.value = "Radio · preparing loudness…"
                }
            }
        }
    }

    /**
     * Next / Previous / lock-screen skip. Always runs [advance] off the UI
     * thread; extra user taps while one is in flight are dropped (multi-press
     * used to stack full-library top-ups on Main → ANR).
     */
    fun next() = scheduleAdvance(1, fromUser = true)

    fun previous() {
        if (player.snapshot.value.positionMs > 3_000) {
            player.seekTo(0)
        } else {
            scheduleAdvance(-1, fromUser = true)
        }
    }

    private fun scheduleAdvance(delta: Int, fromUser: Boolean, auto: Boolean = false) {
        if (fromUser && advanceJob?.isActive == true) return
        val job = scope.launch(Dispatchers.Default) {
            advance(delta, auto)
        }
        if (fromUser) advanceJob = job
    }

    fun togglePlay() {
        if (_nowPlaying.value == null) return
        if (player.snapshot.value.isPlaying) {
            persistPlaybackProgress()
            intentionalPause = true
            player.pause()
        } else {
            intentionalPause = false
            playIntentAtMs = nowMs()
            player.play()
        }
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
        // Debounced — lock-screen scrub fires seekTo many times per second and
        // each one used to rewrite playback.json immediately.
        seekPersistJob?.cancel()
        seekPersistJob = scope.launch {
            delay(500)
            persistPlaybackProgress()
        }
    }

    /** Jump to a queue slot from the Up Next sheet. */
    fun playQueueItem(index: Int) {
        if (index !in queue.indices) return
        playAt(index)
        persistPlaybackProgress()
    }

    /** Jump to a slot in the played log (Up Next sheet, history browsing). */
    fun playLogItem(index: Int) {
        if (index !in playLog.indices) return
        playLogAt(index)
    }

    /** Drop an upcoming queue entry — never the one currently playing. */
    fun removeQueueItem(index: Int) {
        if (index !in queue.indices || index == queueIndex) return
        removedFromQueue = removedFromQueue + queue[index].trackKey
        queue = queue.toMutableList().also { it.removeAt(index) }
        if (index < queueIndex) queueIndex--
        publishQueue()
        kickRadioLookahead()
        topUpShufflePlaylist(currentSourceKeys())
    }

    /** Reorder the queue from the Up Next sheet; the playing item keeps its slot. */
    fun moveQueueItem(from: Int, to: Int) {
        if (from !in queue.indices || to !in queue.indices) return
        if (from == queueIndex || to == queueIndex) return
        val currentKey = queue.getOrNull(queueIndex)?.trackKey
        val moved = moveEntry(queue, from, to)
        if (moved === queue) return
        queue = moved
        queueIndex = currentKey?.let { k -> moved.indexOfFirst { it.trackKey == k } }
            ?: queueIndex
        publishQueue()
    }

    /**
     * Keep at least [UP_NEXT_MIN_TRACKS] tracks ahead of the playhead.
     * Library/Radio: O(k) random picks via [pickUpNextTracks] — no full-pool
     * filter/shuffle/symlink probe. Playlist source still walks [pool].
     * Marks are applied in [playAt] only (not while building the list).
     */
    private fun topUpShufflePlaylist(pool: List<String>) {
        if (metaplayManager.isActive) return // metaplay owns list-of-lists top-up
        if (_playbackMode.value != PlaybackMode.SHUFFLE) return
        if (queue.isEmpty()) return
        val need = UP_NEXT_MIN_TRACKS - (queue.lastIndex - queueIndex)
        if (need <= 0) return

        // Fast path: library Radio / shuffle — sample from the already-built index.
        if (_activePlaylistId.value == null && librarySourceByKey.isNotEmpty()) {
            val queued = queue.mapTo(HashSet()) { it.trackKey }
            val picks = pickUpNextTracks(
                pool = librarySource,
                count = need,
                excludeKeys = queued + removedFromQueue + librarySkipKeys,
            )
            if (picks.isNotEmpty()) {
                queue = queue + picks.map { entryForLibraryTrack(it) }
                publishQueue()
                return
            }
        }

        if (pool.isEmpty()) return
        val queued = queue.mapTo(HashSet()) { it.trackKey }
        val skipped = markedSkipKeys()
        val fresh = pool.filter {
            it !in queued && it !in removedFromQueue && it !in skipped &&
                !quarantine.contains(it.removePrefix("lib:"))
        }
        if (fresh.isNotEmpty()) {
            val played = _playedKeys.value
            val picks = fresh.shuffled()
                .sortedBy { k -> k.removePrefix("lib:") in played }
                .take(need)
                .mapNotNull { queueEntryForKey(it) }
            if (picks.isNotEmpty()) {
                queue = queue + picks
                publishQueue()
                return
            }
        }
        // Pool fully queued (playlist/album) — recycle played history to the back.
        if (queueIndex <= 0) return
        val recycle = queue.take(queueIndex).take(need)
        queue = queue.drop(recycle.size) + recycle
        queueIndex -= recycle.size
        publishQueue()
    }

    private fun advance(delta: Int, auto: Boolean) {
        // playFromLog: step through history before touching the live queue.
        if (delta > 0 && logPos != null) {
            val next = logPos!! + 1
            if (next <= playLog.lastIndex) {
                playLogAt(next)
                return
            }
            logPos = null // caught up with live → continue into the queue
        }
        if (delta < 0) {
            val log = playLog
            val cur = logPos
            when {
                cur != null && cur > 0 -> {
                    playLogAt(cur - 1)
                    return
                }
                cur != null -> return // oldest log entry — nowhere further back
                log.size >= 2 -> { // enter history one step behind the live track
                    playLogAt(log.lastIndex - 1)
                    return
                }
                else -> { /* no history → old queue step-back below */ }
            }
        }
        if (queue.isEmpty()) return
        // Top-up runs inside playAt **after** player.load — not before, and not
        // on the UI thread (Next used to scan the whole library pool here).
        val mode = _playbackMode.value
        // Artist session only owns the **library/artist** queue. Playlists
        // always walk the materialized list so Up Next / next() keep working.
        val useArtistSession = mode.isArtistMode() && _activePlaylistId.value == null
        val skipped = if (delta > 0) markedSkipKeys() else emptySet()
        if (useArtistSession && delta > 0) {
            // Top Up Next back up to [UP_NEXT_MIN_TRACKS] before walking —
            // ARTIST_2 already knows the next artist’s two tracks, etc.
            prefillArtistUpcoming()
            // Walk history past rows marked skip/delete (possibly marked mid-session).
            var target = queueIndex + 1
            while (target in queue.indices && queue[target].trackKey in skipped) target++
            if (target in queue.indices) {
                playAt(target)
                persistPlaybackProgress()
                return
            }
            // End of history — ask the artist session for the next pick (S5).
            val session = ensureArtistSession()
            var key: String? = null
            if (session != null) {
                var excluded = playedSessionKeys()
                while (true) {
                    val k = session.next(excluded) ?: break
                    if (k !in skipped) {
                        key = k
                        break
                    }
                    excluded = excluded + k
                }
                if (key == null) {
                    // Pass complete → new pass + clear played, then retry once.
                    session.reshuffle()
                    _playedKeys.value = emptySet()
                    emit("Artist pass complete — starting a new pass")
                    excluded = setOfNotNull(queue.getOrNull(queueIndex)?.trackKey)
                    while (true) {
                        val k = session.next(excluded) ?: break
                        if (k !in skipped) {
                            key = k
                            break
                        }
                        excluded = excluded + k
                    }
                }
            }
            if (key == null) {
                persistPlaybackProgress()
                intentionalPause = true
                player.pause()
                if (!auto) emit("No more songs to play")
                return
            }
            val entry = queue.find { it.trackKey == key } ?: queueEntryForKey(key)
            if (entry == null) {
                persistPlaybackProgress()
                intentionalPause = true
                player.pause()
                if (!auto) emit("Cannot load the next song")
                return
            }
            queue = queue + entry
            publishQueue()
            prefillArtistUpcoming()
            playAt(queue.lastIndex)
            persistPlaybackProgress()
            return
        }
        var target = queueIndex + delta
        if (delta > 0) {
            // Skip rows the user marked s/d — next must jump over them (S7).
            while (target in queue.indices && queue[target].trackKey in skipped) target++
        }
        if (auto && target > queue.lastIndex && mode == PlaybackMode.SHUFFLE) {
            // Exhausted this shuffle cycle — reshuffle all tracks for a new pass.
            val byKey = queue.associateBy { it.trackKey }
            val newQueue = queue.map { it.trackKey }.shuffled().mapNotNull { byKey[it] }
            if (newQueue.isNotEmpty()) {
                queue = newQueue
                publishQueue()
                persistPlaybackProgress()
                var start = 0
                while (start in queue.indices && queue[start].trackKey in skipped) start++
                if (start in queue.indices) {
                    playAt(start)
                    emit("Shuffle cycle complete — starting a new pass")
                    return
                }
            }
        }
        // Linear playlist: loop to the first playable track at the end.
        if (auto && target > queue.lastIndex &&
            mode == PlaybackMode.LINEAR &&
            _activePlaylistId.value != null
        ) {
            var wrap = 0
            while (wrap in queue.indices && queue[wrap].trackKey in skipped) wrap++
            if (wrap in queue.indices) {
                playAt(wrap)
                persistPlaybackProgress()
                emit("Playlist loop — starting from the beginning")
                return
            }
        }
        if (target !in queue.indices) {
            if (auto) {
                persistPlaybackProgress()
                intentionalPause = true
                player.pause()
                // Keep queue + index so the user can resume from here.
            } else {
                emit("End of queue")
            }
            return
        }
        playAt(target)
        persistPlaybackProgress()
    }

    /** Record the played library path (playlist rows map via their match) — S6. */
    private fun markPlayed(entry: QueueEntry) {
        val path = when {
            entry.trackKey.startsWith("lib:") -> entry.trackKey.removePrefix("lib:")
            else -> _playlists.value.find { it.id == _activePlaylistId.value }
                ?.resolvedTracks
                ?.find { Matcher.trackKey(it.remote) == entry.trackKey }
                ?.match?.local?.filePath
        }
        if (path != null) {
            val already = path in _playedKeys.value
            _playedKeys.value = _playedKeys.value + path
            metaplayManager.markListMemberPlayed(path, wasAlreadyPlayed = already)
        }
    }

    private fun playAt(index: Int, seekToMs: Long = 0L) {
        val entry = queue.getOrNull(index) ?: return
        logPos = null // a live play leaves log-browsing mode
        if (playLog.lastOrNull()?.trackKey != entry.trackKey) playLog = playLog + entry
        queueIndex = index
        publishQueue()
        markPlayed(entry)
        _nowPlaying.value = NowPlaying(entry.title, entry.artist, entry.path)
        intentionalPause = false
        playIntentAtMs = nowMs()
        lastPlayAtMs = nowMs()
        // Correction before load so VLC can attach media filters on start;
        // Android stores pending* and applies on prepare (unchanged).
        applyLoudnessToPlayer(entry.path)
        // **Start audio before any queue top-up.** topUp used to scan the full
        // library pool (filter/shuffle/find/resolve) while the play click spun.
        player.load(entry.path, startPaused = seekToMs > 0)
        // Audio is loading — look up sidecar metadata for this track only
        // (sharded store; never parse the whole library file here).
        kickPlaybackMetadata(entry)
        topUpShufflePlaylist(currentSourceKeys())
        topUpMetaplay()
        kickRadioLookahead()
        // MetaPlay: analyse queued ~10 for loudness after the first track loads.
        if (metaplayManager.isActive) kickMetaplayLoudness()
        // Keep artist-mode Up Next stocked as the playhead moves.
        if (_playbackMode.value.isArtistMode() && _activePlaylistId.value == null) {
            prefillArtistUpcoming()
        }
        if (seekToMs > 0) {
            // Loaded paused for resume — user must press Play; watchdog stands down.
            intentionalPause = true
            scope.launch {
                repeat(40) {
                    delay(100)
                    val snap = player.snapshot.value
                    if (snap.durationMs > 0) {
                        player.seekTo(seekToMs.coerceAtMost(snap.durationMs))
                        if (seekToMs > 0 && !snap.isPlaying) {
                            // Loaded paused for resume — stay paused until Play.
                        }
                        return@launch
                    }
                }
                player.seekTo(seekToMs)
            }
        }
    }

    /**
     * Play a track from the played log (previous-button history) without
     * touching the live queue: queue/index stay frozen, nothing is appended
     * to the log (a log replay must not extend the log), and progress is not
     * persisted (saved position belongs to the live queue, not this track).
     */
    private fun playLogAt(index: Int) {
        val entry = playLog.getOrNull(index) ?: return
        logPos = index
        markPlayed(entry)
        _nowPlaying.value = NowPlaying(entry.title, entry.artist, entry.path)
        intentionalPause = false
        playIntentAtMs = nowMs()
        lastPlayAtMs = nowMs()
        applyLoudnessToPlayer(entry.path)
        player.load(entry.path, startPaused = false)
        kickPlaybackMetadata(entry)
        publishQueue()
    }

    // ── Volume ───────────────────────────────────────────────────────

    /**
     * S6: balance toward playlist mean when enabled.
     * Recommended → boost-only clamp; Bypass → no correction; Custom → user dB.
     * Limiter when loud vs mean **or** when boosting (makeup needs a ceiling).
     * Updates [loudnessBar] for the volume-row status.
     */
    private fun applyLoudnessToPlayer(path: String) {
        // Library-window sessions (Radio or MetaPlay) share SESSION_LOUDNESS_ID mean;
        // a playlist owns its own mean. Without a mean, Recommended boost is 0.
        val radioActive = _isRadioMode.value && _activePlaylistId.value == null
        val metaActive = metaplayManager.isActive && _activePlaylistId.value == null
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
            else -> _activePlaylistId.value?.let { playlistMeanLufs(it) }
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

    // ── Loudness backfill ────────────────────────────────────────────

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
        if (!_isRadioMode.value && !meta) return
        val paths: List<String> = if (meta) {
            // MetaPlay: mean of the live queue (current + upcoming members).
            queue.map { it.path }.distinct()
        } else {
            librarySource.ifEmpty { _library.value.filter { it.mark == null } }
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

    // ── Teardown ─────────────────────────────────────────────────────

    fun release() {
        persistPlaybackProgress()
        runCatching { repository.savePlayback(playbackStore) }
        player.release()
        systemMediaControls.release()
        scope.cancel()
    }

    private fun emit(message: String) {
        _messages.tryEmit(message)
    }
}
