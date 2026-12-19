package com.slotify.app.state

import com.slotify.app.data.PlaybackStore
import com.slotify.app.data.PlaylistProgress
import com.slotify.app.data.Quarantine
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.loudness.CorrectionMode
import com.slotify.app.loudness.LoudnessStore
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.loudness.analyseFileLoudness
import com.slotify.app.loudness.loudnessKey
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.match.Matcher
import com.slotify.app.metadata.MusicMetaService
import com.slotify.app.metadata.MetadataStore
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.stripOfficialNoise
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RowMark
import com.slotify.app.playback.ArtistSession
import com.slotify.app.playback.ArtistSourceItem
import com.slotify.app.playback.AudioPlayer
import com.slotify.app.playback.PlaybackMode
import com.slotify.app.playback.cycle
import com.slotify.app.playback.initialMode
import com.slotify.app.playback.isArtistMode
import com.slotify.app.playback.primaryArtistName
import com.slotify.app.playback.splitArtistList
import com.slotify.app.platform.localDayKey
import com.slotify.app.platform.nowEpochMs
import com.slotify.app.data.FingerprintsStore
import com.slotify.app.data.AppRepository
import com.slotify.app.data.AppSettings
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playback orchestration (T2.1b / T2.6): playlist/library start, advance,
 * playAt, modes, radio lookahead, reset-pick gate. Queue storage lives in
 * [PlaybackQueue]; shared app data arrives through [Host].
 */
private const val MODE_TAP_DEBOUNCE_MS = 250L

class PlaybackController(
    private val scope: CoroutineScope,
    private val player: AudioPlayer,
    private val qs: PlaybackQueue,
    private val host: Host,
) {

    class Host(
        val playlists: () -> List<AppPlaylist>,
        val library: () -> List<LocalTrack>,
        val settings: () -> AppSettings,
        val updateSettings: (transform: (AppSettings) -> AppSettings) -> Unit,
        val nowPlaying: StateFlow<NowPlaying?>,
        val setNowPlaying: (NowPlaying?) -> Unit,
        val emit: (String) -> Unit,
        val repository: AppRepository,
        val quarantine: Quarantine,
        val loudnessStore: LoudnessStore,
        val fingerprintsStore: FingerprintsStore,
        val metadataStore: MetadataStore,
        val musicMeta: MusicMetaService,
        val metaplayIsActive: () -> Boolean,
        val metaplayMarkPlayed: (path: String, wasAlreadyPlayed: Boolean) -> Unit,
        val clearMetaplaySession: () -> Unit,
        val topUpMetaplay: () -> Unit,
        val kickMetaplayLoudness: () -> Unit,
        val kickPlaybackMetadata: (QueueEntry) -> Unit,
        val healMissingMatches: (playlistId: String?) -> Unit,
        val applyLoudnessToPlayer: (path: String) -> Unit,
        val recomputeSessionLoudnessMean: suspend () -> Unit,
        val recomputeActivePlaylistMean: () -> Unit,
        val playlistMeanLufs: (id: String) -> Double?,
        val onModeSaved: () -> Unit,
    )

    // ── Playback-owned mutable state ──
    var intentionalPause = false
    var playIntentAtMs = 0L
    var lastPlayAtMs = 0L
    private var lastModeChangeAtMs = 0L
    private var advanceJob: Job? = null
    private var seekPersistJob: Job? = null
    private var resetAskSuppressed = false
    private var artistSession: ArtistSession? = null
    private var librarySource: List<LocalTrack> = emptyList()
    private var librarySourceByKey: Map<String, LocalTrack> = emptyMap()
    private var librarySkipKeys: Set<String> = emptySet()
    var playbackStore: PlaybackStore = host.repository.loadPlayback()
    private var radioLookaheadJob: Job? = null
    private val radioPathFails = mutableMapOf<String, Int>()
    private var radioSkipPaths = mutableSetOf<String>()
    private var radioLastProgressAtMs = 0L
    private var ensureLoudnessJob: Job? = null

    // ── Playback-owned flows ──
    private val _activePlaylistId = MutableStateFlow(playbackStore.activePlaylistId)
    val activePlaylistId: StateFlow<String?> = _activePlaylistId.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _playbackMode = MutableStateFlow(playbackStore.initialMode())
    val playbackMode: StateFlow<PlaybackMode> = _playbackMode.asStateFlow()

    private val _playedKeys = MutableStateFlow<Set<String>>(emptySet())
    val playedKeys: StateFlow<Set<String>> = _playedKeys.asStateFlow()

    private val _isRadioMode = MutableStateFlow(false)
    val isRadioMode: StateFlow<Boolean> = _isRadioMode.asStateFlow()

    private val _pendingResetPick = MutableStateFlow<PickAction?>(null)
    val pendingResetPick: StateFlow<PickAction?> = _pendingResetPick.asStateFlow()

    private val _radioLoudnessStatus = MutableStateFlow<String?>(null)
    val radioLoudnessStatus: StateFlow<String?> = _radioLoudnessStatus.asStateFlow()

    private val _radioLookaheadPaths = MutableStateFlow<Set<String>>(emptySet())
    val radioLookaheadPaths: StateFlow<Set<String>> = _radioLookaheadPaths.asStateFlow()

    // Queue façades onto shared PlaybackQueue
    private var queue: List<QueueEntry>
        get() = qs.items
        set(v) { qs.items = v }
    private var queueIndex: Int
        get() = qs.index
        set(v) { qs.index = v }
    /**
     * Full ordered track keys for the active playlist (not materialized into
     * [queue]). Prefill takes a sliding window of UP_NEXT_MIN_TRACKS ahead;
     * when every key is played, [prefillUpNext] resets played and wraps.
     */
    private var playlistOrderKeys: List<String> = emptyList()
    private var playLog: List<QueueEntry>
        get() = qs.log
        set(v) { qs.log = v }
    private var logPos: Int?
        get() = qs.logPos
        set(v) { qs.logPos = v }
    private var removedFromQueue: Set<String>
        get() = qs.removedKeys
        set(v) { qs.removedKeys = v }
    private fun publishQueue() = qs.publish()

    // Short aliases for host
    private val repository get() = host.repository
    // Body uses _playlists.value — provide a tiny shim object
    private val _playlists = object {
        val value: List<AppPlaylist> get() = host.playlists()
    }
    private val _library = object {
        val value: List<LocalTrack> get() = host.library()
    }
    private val _settings = object {
        val value: AppSettings get() = host.settings()
    }
    private val _nowPlaying = object {
        val value: NowPlaying? get() = host.nowPlaying.value
        // assignment handled via host.setNowPlaying in body rewrites
    }

    private fun nowMs(): Long = nowEpochMs()

    fun loadPlaybackIntoFlows() {
        _playbackMode.value = playbackStore.initialMode()
        _shuffleEnabled.value = playbackStore.shuffle || playbackStore.mode == PlaybackMode.SHUFFLE.name
        _activePlaylistId.value = playbackStore.activePlaylistId
    }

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
                host.emit("Paused — press play to resume")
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
            host.emit("Paused — press play to resume")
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
            host.emit("Playlist is in the trash — restore it first")
            return
        }
        // Revert rows whose file vanished so a tap never lands on a dead link.
        host.healMissingMatches(playlistId)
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
            host.emit("No local matches in \"${playlist.name}\" yet — scan your library first")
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
            host.emit("No playable tracks in \"${playlist.name}\"")
            return
        }

        // Ordered keys are the playlist source of truth — only a 10-ahead
        // window lives in [queue] (same floor as Radio; never the full list).
        playlistOrderKeys = orderedKeys
        val keyIndex = { key: String -> orderedKeys.indexOf(key) }
        val resolvedIndex = if (savedProgress != null) {
            val key = savedProgress.orderKeys[savedProgress.orderIndex]
            keyIndex(key).takeIf { it >= 0 } ?: 0
        } else {
            val orig = playable.indexOfFirst { it.first >= fromRowIndex }
            val origKey = playable.getOrNull(orig)?.let { Matcher.trackKey(it.second.remote) }
            (origKey?.let { keyIndex(it) } ?: 0).takeIf { it >= 0 } ?: 0
        }
        artistSession = null
        removedFromQueue = emptySet()
        host.clearMetaplaySession()
        // Window: current + UP_NEXT_MIN_TRACKS ahead (max 11 rows).
        val window = orderedKeys
            .drop(resolvedIndex)
            .take(UP_NEXT_MIN_TRACKS + 1)
            .mapNotNull { keysToEntries[it] }
        queue = window.ifEmpty {
            listOfNotNull(orderedKeys.getOrNull(resolvedIndex)?.let { keysToEntries[it] })
        }
        qs.publish()
        val startPos = savedProgress?.positionMs?.coerceAtLeast(0L) ?: 0L
        _isRadioMode.value = false
        _radioLoudnessStatus.value = null
        _radioLookaheadPaths.value = emptySet()
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
        _activePlaylistId.value = playlistId
        queueIndex = queue.indexOfFirst {
            it.trackKey == orderedKeys.getOrNull(resolvedIndex)
        }.takeIf { it >= 0 } ?: 0
        playAt(queueIndex, seekToMs = startPos)
        persistPlaybackProgress()
    }

    fun setShuffle(enabled: Boolean) =
        applyMode(if (enabled) PlaybackMode.SHUFFLE else PlaybackMode.LINEAR)

    /** Cycle Linear → Shuffle → Artist (2) → Artist (all); keeps the current song (S3). */
    fun cyclePlaybackMode() = applyMode(_playbackMode.value.cycle())


    /**
     * Set by “Just play this” — stop asking for the rest of the session.
     * Cleared only by an explicit “Reset all played” (or a pass that clears the set).
     */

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
        scope.launch(Dispatchers.IO) { host.repository.savePlayback(playbackStore) }
        host.emit(
            when (next) {
                PlaybackMode.LINEAR -> "Mode: linear"
                PlaybackMode.SHUFFLE -> "Mode: shuffle"
                PlaybackMode.ARTIST_2 -> "Mode: artist shuffle, 2 per artist"
                PlaybackMode.ARTIST_ALL -> "Mode: artist shuffle, all per artist"
            },
        )
        if (queue.isEmpty()) return
        if (next.isArtistMode()) {
            artistSession = null
            restartArtistSessionAroundCurrent()
            return
        }
        // Mode switch: keep current song + refill to the same 10-ahead floor.
        // Never rebuild/materialize the full playlist or library into [queue].
        scope.launch(Dispatchers.Default) {
            val currentKey = queue.getOrNull(queueIndex)?.trackKey
            val cur = currentKey?.let { k -> queue.find { it.trackKey == k } }
            val head = ArrayList<QueueEntry>(UP_NEXT_MIN_TRACKS + 1)
            if (cur != null) head.add(cur)
            queue = head
            queueIndex = if (cur != null) 0 else 0
            qs.publish()
            prefillUpNext(currentSourceKeys())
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
    /** Skip/delete keys for the current [librarySource] — rebuilt with the index. */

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
        if (host.metaplayIsActive()) return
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
        qs.publish()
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
        scope.launch { host.repository.savePlayback(playbackStore) }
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
            host.emit("Library is empty — nothing to radio")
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
                host.updateSettings { it.copy(radioPlayedResetDayKey = today) }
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
                scope.launch(Dispatchers.IO) { host.repository.savePlayback(playbackStore) }
            }
            // **Audio first** — do not await radio-mean persist (loudness.json
            // rewrite) before the first track. Profile catches up in parallel.
            // Do **not** kickRadioLookahead here: the queue is still empty/stale
            // until playLibraryNow fills it — that showed “0/0 ready” and the
            // later kick was a no-op while the job idled on an empty window.
            val startIndex = playable.indices.random()
            playLibrary(playable, startIndex)
            scope.launch(Dispatchers.Default) {
                runCatching { host.recomputeSessionLoudnessMean() }
            }
            host.emit(
                if (resetPlayed) "Radio mode · played reset for today"
                else "Radio mode",
            )
        }
    }

    /**
     * Queue loudness prep worker: keep filling the next [RADIO_LOOKAHEAD] tracks
     * with loudness (then light metadata). Runs for **Radio**, an **active
     * playlist**, and any **live queue session** (album / artist / library
     * window) so Up Next chips + corrections work outside Radio too.
     *
     * Policy: one bad file → count and **move to the next file immediately**;
     * after [RADIO_MAX_PATH_FAILS] hard-skip that path only. Never abort the
     * window; the watchdog restarts this job if it dies or stalls.
     */
    private fun kickRadioLookahead() {
        if (host.metaplayIsActive()) return
        if (!supportsLoudnessBalance()) return
        if (radioLookaheadJob?.isActive == true) return
        // IO: FFmpeg decode + loudness persist must never share Main
        // (or starve Default while the player/UI need CPU).
        radioLookaheadJob = scope.launch(Dispatchers.IO) {
            while (isActive && loudnessLookaheadSessionActive()) {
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
                        alreadyAnalysed = { p -> host.loudnessStore.track(p) != null },
                    )
                    _radioLookaheadPaths.value = windowPaths.toSet()

                    fun progress(): String {
                        val n = radioWindowAnalysedCount(windowPaths) { p ->
                            host.loudnessStore.track(p) != null || p in radioSkipPaths
                        }
                        return radioProgressLabel(n, windowPaths.size)
                    }

                    // Status line only for Radio (VolumeControl gates on isRadio);
                    // playlist / album / artist play analyses silently — chips via revision.
                    fun setStatus(s: String?) {
                        if (_isRadioMode.value) _radioLoudnessStatus.value = s
                    }

                    if (todo.isEmpty()) {
                        // Empty window = queue not filled yet — not “0/0 ready”.
                        if (windowPaths.isEmpty()) {
                            setStatus("Radio · preparing Up Next…")
                            delay(250L)
                            continue
                        }
                        setStatus("Radio loudness ready · ${progress()}")
                        delay(RADIO_LOOKAHEAD_IDLE_MS)
                        continue
                    }

                    var progressed = false
                    for (path in todo) {
                        if (!loudnessLookaheadSessionActive() || !isActive) break
                        if (path in radioSkipPaths) continue
                        if (host.loudnessStore.track(path) != null) continue

                        val name = path.substringAfterLast('/')
                        setStatus("Analysing loudness · $name · ${progress()}")

                        // Direct call (same path that produced chips before).
                        val r = runCatching { analyseFileLoudness(path) }.getOrNull()
                        if (r == null) {
                            // Fail → next track now; hard-skip only after N tries.
                            if (radioNotePathFailure(radioPathFails, path)) {
                                radioSkipPaths += path
                                setStatus("Skipped $name · ${progress()}")
                            }
                            continue
                        }

                        val stored = runCatching {
                            host.loudnessStore.putTrack(path, r)
                            runCatching { host.fingerprintsStore.ensure(path) }
                            // Partial means: incomplete playlist / session profile
                            // must pick up each new chip (like Radio).
                            host.recomputeActivePlaylistMean()
                            host.recomputeSessionLoudnessMean()
                        }.isSuccess
                        if (stored) {
                            progressed = true
                            radioLastProgressAtMs = nowMs()
                            radioPathFails.remove(path)
                            // Live track just got a chip — push correction now
                            // (revision collector also runs; this closes the gap).
                            val np = _nowPlaying.value?.path
                            if (np != null && loudnessKey(np) == loudnessKey(path)) {
                                host.applyLoudnessToPlayer(np)
                            }
                        } else if (radioNotePathFailure(radioPathFails, path)) {
                            radioSkipPaths += path
                        }
                        // Yield between files — let prepare/UI/player breathe.
                        delay(LOUDNESS_ANALYSE_GAP_MS)
                    }

                    if (!loudnessLookaheadSessionActive()) break

                    // Loudness window full → fill one missing metadata row per idle tick.
                    if (!progressed && todo.all { host.loudnessStore.track(it) != null || it in radioSkipPaths }) {
                        val metaTarget = windowPaths.firstOrNull { p -> pathNeedsRadioMeta(p) }
                        if (metaTarget != null && _isRadioMode.value) {
                            setStatus("Radio metadata · ${metaTarget.substringAfterLast('/')} · ${progress()}")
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
            if (!loudnessLookaheadSessionActive()) {
                _radioLoudnessStatus.value = null
                _radioLookaheadPaths.value = emptySet()
            }
        }
    }

    /**
     * True while a loudness-lookahead session is live: Radio, active playlist,
     * or any materialized queue with now-playing (album / artist / library).
     */
    fun loudnessLookaheadSessionActive(): Boolean =
        _isRadioMode.value ||
            _activePlaylistId.value != null ||
            (_nowPlaying.value != null && queue.isNotEmpty())

    private fun pathNeedsRadioMeta(path: String): Boolean {
        val track = _library.value.find { t ->
            t.filePath == path ||
                com.slotify.app.data.resolveSymlinkTarget(t.filePath) == path
        } ?: return false
        return host.metadataStore.get(canonicalTrackKey(track.filePath)) == null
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
            host.musicMeta.enrichTrack(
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
        host.loudnessStore.track(path)?.let { return it.chip0_99 }
        // Queue paths are symlink-resolved; library rows may still hold the raw path.
        return host.loudnessStore.track(com.slotify.app.data.resolveSymlinkTarget(path))?.chip0_99
    }


    /**
     * Background-fill loudness for a visible list or current source (album /
     * artist / library) without a full-library batch. Skip-if-analysed; one
     * file at a time; never blocks UI. Entire body runs on IO — callers are
     * often Main (volume-row Analyse, explicit triggers). **Not** called on
     * album/artist *open* (that ANR’d — rule: no ensure on view open).
     */
    fun ensureLoudnessForTracks(tracks: List<LocalTrack>) {
        if (!supportsLoudnessBalance()) return
        if (ensureLoudnessJob?.isActive == true) return
        ensureLoudnessJob = scope.launch(Dispatchers.IO) {
            val todo = tracks
                .map { it.filePath }
                .distinct()
                .filter { host.loudnessStore.track(it) == null }
            if (todo.isEmpty()) {
                // Still refresh means — stored profile may lag analysed members.
                runCatching { host.recomputeSessionLoudnessMean() }
                runCatching { host.recomputeActivePlaylistMean() }
                return@launch
            }
            for (path in todo) {
                if (!isActive) break
                if (host.loudnessStore.track(path) != null) continue
                val r = runCatching { analyseFileLoudness(path) }.getOrNull() ?: continue
                runCatching {
                    host.loudnessStore.putTrack(path, r)
                    runCatching { host.fingerprintsStore.ensure(path) }
                    host.recomputeActivePlaylistMean()
                    host.recomputeSessionLoudnessMean()
                }
                // Gap between files so album open / playback is not starved.
                delay(LOUDNESS_ANALYSE_GAP_MS)
            }
            runCatching { host.recomputeSessionLoudnessMean() }
            runCatching { host.recomputeActivePlaylistMean() }
            val np = _nowPlaying.value?.path
            if (np != null) runCatching { host.applyLoudnessToPlayer(np) }
        }
    }

    /**
     * True while list loudness backfill or queue lookahead is running **or
     * cancelling** — after `cancel()`, `isActive` is false immediately but the
     * job may still be finishing the current FFmpeg decode (`!isCompleted`).
     */
    fun backgroundAnalysisActive(): Boolean =
        ensureLoudnessJob?.let { !it.isCompleted } == true ||
            radioLookaheadJob?.let { !it.isCompleted } == true

    /** Cooperative stop for graceful shutdown. */
    fun stopBackgroundAnalysis() {
        ensureLoudnessJob?.cancel()
        radioLookaheadJob?.cancel()
    }

    /** Jobs that may still be winding down after cancel (for shutdown wait). */
    fun backgroundAnalysisJobs(): List<Job> =
        listOfNotNull(ensureLoudnessJob, radioLookaheadJob).filter { !it.isCompleted }

    /** Play the local library starting at [fromIndex] (search-filtered view passes its own index).
     *  [enableRadio=false] plays a non-Radio queue (album-as-playlist); loudness
     *  lookahead still runs on the materialized queue (Up Next chips). */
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
        host.clearMetaplaySession()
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
            host.emit("Every row here is marked skip or delete")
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
        qs.publish()
        if (mode.isArtistMode()) {
            anchorArtistSessionToCurrent()
        }
        playAt(0)
        if (_isRadioMode.value && _radioLoudnessStatus.value == null) {
            _radioLoudnessStatus.value = "Radio · preparing loudness…"
        }
        // Kick for Radio **and** non-Radio materialized queues (album/artist).
        kickRadioLookahead()

        // Fill the rest of the queue off the critical path (loudness analysis
        // and Up Next never block the first track).
        if (mode.isArtistMode()) {
            prefillArtistUpcoming()
            // Artist session just filled Up Next — start loudness window too.
            kickRadioLookahead()
            return
        }
        scope.launch(Dispatchers.Default) {
            // Same 10-ahead floor as Radio — never materialize the whole library.
            if (queue.firstOrNull()?.trackKey == startEntry.trackKey) {
                prefillUpNext(currentSourceKeys())
            }
            kickRadioLookahead()
            if (_isRadioMode.value && _radioLoudnessStatus.value == null) {
                _radioLoudnessStatus.value = "Radio · preparing loudness…"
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
        if (!qs.removeAt(index)) return
        kickRadioLookahead()
        prefillUpNext(currentSourceKeys())
    }

    /** Reorder the queue from the Up Next sheet; the playing item keeps its slot. */
    fun moveQueueItem(from: Int, to: Int) {
        qs.move(from, to)
    }

    /**
     * Keep at least [UP_NEXT_MIN_TRACKS] tracks ahead of the playhead in
     * **every** mode (linear / shuffle / artist / radio). One new row per
     * finished track. Metaplay owns its own refill. Marks apply in [playAt].
     */
    /**
     * Uniform 10-ahead refill for **every** mode (selection order differs;
     * the floor does not). Called after each [playAt]. Metaplay owns its own
     * list-of-lists refill and is skipped here.
     */
    private fun prefillUpNext(pool: List<String>) {
        if (host.metaplayIsActive()) return
        if (_playbackMode.value.isArtistMode() && _activePlaylistId.value == null) {
            prefillArtistUpcoming()
            return
        }
        if (queue.isEmpty()) return
        val need = UP_NEXT_MIN_TRACKS - (queue.lastIndex - queueIndex)
        if (need <= 0) return

        // The live row is already selected to play — mark it off **before** any
        // pick consults played/queued sets (Up Next #2 must not repeat it).
        val live = queue.getOrNull(queueIndex)
        val liveKey = live?.trackKey
        val livePath = live?.path.orEmpty()
        if (livePath.isNotEmpty()) {
            _playedKeys.value = _playedKeys.value + livePath
        }
        val playedNow = _playedKeys.value

        // ── Active playlist: sliding window over playlistOrderKeys ──
        val plId = _activePlaylistId.value
        if (plId != null) {
            val order = playlistOrderKeys
            if (order.isEmpty()) return
            val queued = queue.mapTo(HashSet()) { it.trackKey }
            if (liveKey != null) queued += liveKey
            val skipped = markedSkipKeys()
            var picks = order
                .asSequence()
                .filter { it !in queued && it !in skipped }
                .filter { k -> k.removePrefix("lib:") !in playedNow }
                .filter { k -> !host.quarantine.contains(k.removePrefix("lib:")) }
                .take(need)
                .mapNotNull { queueEntryForKey(it) }
                .toList()
            if (picks.isEmpty()) {
                // Every ordered key is played — refresh as unplayed and wrap.
                // Keep the live seed marked so the new pass never re-picks it.
                _playedKeys.value = if (livePath.isNotEmpty()) setOf(livePath) else emptySet()
                picks = order
                    .asSequence()
                    .filter { it !in queued && it !in skipped }
                    .take(need)
                    .mapNotNull { queueEntryForKey(it) }
                    .toList()
                if (picks.isNotEmpty()) {
                    host.emit("Playlist cycle — starting a new pass")
                }
            }
            if (picks.isNotEmpty()) {
                queue = queue + picks
                qs.publish()
            }
            return
        }

        // ── Library (Radio / Tracks / no playlist): mode-specific selection, same 10 floor ──
        if (librarySourceByKey.isNotEmpty()) {
            val queued = queue.mapTo(HashSet()) { it.trackKey }
            if (liveKey != null) queued += liveKey
            if (livePath.isNotEmpty()) queued += "lib:$livePath"
            val picks: List<QueueEntry> =
                if (_playbackMode.value == PlaybackMode.SHUFFLE) {
                    pickUpNextTracks(
                        pool = librarySource,
                        count = need,
                        excludeKeys = queued + removedFromQueue + librarySkipKeys,
                    ).map { entryForLibraryTrack(it) }
                } else {
                    // LINEAR: next library rows in order (not HashMap key order).
                    librarySource.asSequence()
                        .map { "lib:${it.filePath}" }
                        .filter { it !in queued && it !in removedFromQueue && it !in librarySkipKeys }
                        .filter { k -> k.removePrefix("lib:") !in playedNow }
                        .take(need)
                        .mapNotNull { queueEntryForKey(it) }
                        .toList()
                }
            // Never append a second copy of the live seed.
            val distinctPicks = picks.filter {
                it.trackKey != liveKey && (livePath.isEmpty() || it.path != livePath)
            }
            if (distinctPicks.isNotEmpty()) {
                queue = queue + distinctPicks
                qs.publish()
                return
            }
        }

        // Generic pool fallback (album window / other sources).
        if (pool.isEmpty()) return
        val queued = queue.mapTo(HashSet()) { it.trackKey }
        if (liveKey != null) queued += liveKey
        val skipped = markedSkipKeys()
        val fresh = pool.filter {
            it !in queued && it !in removedFromQueue && it !in skipped &&
                !host.quarantine.contains(it.removePrefix("lib:")) &&
                (livePath.isEmpty() || it != livePath)
        }
        if (fresh.isNotEmpty()) {
            val picks = fresh.shuffled()
                .sortedBy { k -> k.removePrefix("lib:") in playedNow }
                .take(need)
                .mapNotNull { queueEntryForKey(it) }
            if (picks.isNotEmpty()) {
                queue = queue + picks
                qs.publish()
                return
            }
        }
        // Exhausted pool — recycle played history to the back (same as wrap).
        // Never recycle the live seed over the playhead.
        if (queueIndex <= 0) return
        val recycle = queue.take(queueIndex)
            .filter { it.trackKey != liveKey && (livePath.isEmpty() || it.path != livePath) }
            .take(need)
        if (recycle.isEmpty()) return
        queue = queue.drop(recycle.size) + recycle
        queueIndex -= recycle.size
        qs.publish()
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
        // MetaPlay owns its own list-of-lists queue — never hand it to ArtistSession.
        val metaplay = host.metaplayIsActive()
        val useArtistSession = mode.isArtistMode() && _activePlaylistId.value == null && !metaplay
        val skipped = if (delta > 0) markedSkipKeys() else emptySet()
        if (delta > 0 && metaplay) {
            // Fill the window first so Next has a real row to land on.
            host.topUpMetaplay()
        }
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
                    host.emit("Artist pass complete — starting a new pass")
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
                if (!auto) host.emit("No more songs to play")
                return
            }
            val entry = queue.find { it.trackKey == key } ?: queueEntryForKey(key)
            if (entry == null) {
                persistPlaybackProgress()
                intentionalPause = true
                player.pause()
                if (!auto) host.emit("Cannot load the next song")
                return
            }
            queue = queue + entry
            qs.publish()
            prefillArtistUpcoming()
            playAt(queue.lastIndex)
            persistPlaybackProgress()
            return
        }
        var target = queueIndex + delta
        if (delta > 0) {
            // Skip rows the user marked s/d — next must jump over them (S7).
            // Also step past a duplicated live seed so Next never "replays"
            // the track that is already playing (metaplay prefill bug).
            val livePath = queue.getOrNull(queueIndex)?.path
            while (target in queue.indices &&
                (queue[target].trackKey in skipped ||
                    (livePath != null && livePath.isNotEmpty() && queue[target].path == livePath))
            ) {
                target++
            }
        }
        if (auto && target > queue.lastIndex && mode == PlaybackMode.SHUFFLE) {
            // Exhausted this shuffle cycle — reshuffle all tracks for a new pass.
            val byKey = queue.associateBy { it.trackKey }
            val newQueue = queue.map { it.trackKey }.shuffled().mapNotNull { byKey[it] }
            if (newQueue.isNotEmpty()) {
                queue = newQueue
                qs.publish()
                persistPlaybackProgress()
                var start = 0
                while (start in queue.indices && queue[start].trackKey in skipped) start++
                if (start in queue.indices) {
                    playAt(start)
                    host.emit("Shuffle cycle complete — starting a new pass")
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
                host.emit("Playlist loop — starting from the beginning")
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
                host.emit("End of queue")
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
            host.metaplayMarkPlayed(path, already)
        }
    }

    private fun playAt(index: Int, seekToMs: Long = 0L) {
        val entry = queue.getOrNull(index) ?: return
        logPos = null // a live play leaves log-browsing mode
        if (playLog.lastOrNull()?.trackKey != entry.trackKey) playLog = playLog + entry
        queueIndex = index
        qs.publish()
        markPlayed(entry)
        host.setNowPlaying(NowPlaying(entry.title, entry.artist, entry.path))
        intentionalPause = false
        playIntentAtMs = nowMs()
        lastPlayAtMs = nowMs()
        // Correction before load so VLC can attach media filters on start;
        // Android stores pending* and applies on prepare (unchanged).
        host.applyLoudnessToPlayer(entry.path)
        // **Start audio before any queue top-up.** topUp used to scan the full
        // library pool (filter/shuffle/find/resolve) while the play click spun.
        player.load(entry.path, startPaused = seekToMs > 0)
        // Audio is loading — look up sidecar metadata for this track only
        // (sharded store; never parse the whole library file here).
        host.kickPlaybackMetadata(entry)
        // markPlayed already ran above; top-ups must see this seed as taken.
        prefillUpNext(currentSourceKeys())
        host.topUpMetaplay()
        if (host.metaplayIsActive()) {
            // MetaPlay owns its own loudness loop; don't run Radio's concurrently.
            host.kickMetaplayLoudness()
        } else {
            kickRadioLookahead()
        }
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
        host.setNowPlaying(NowPlaying(entry.title, entry.artist, entry.path))
        intentionalPause = false
        playIntentAtMs = nowMs()
        lastPlayAtMs = nowMs()
        host.applyLoudnessToPlayer(entry.path)
        player.load(entry.path, startPaused = false)
        host.kickPlaybackMetadata(entry)
        qs.publish()
    }


    // ── Internal helpers used by façades ──

    fun markPlayedPublic(entry: QueueEntry) = markPlayed(entry)

    fun prefillArtist() = prefillArtistUpcoming()

    fun kickRadio() = kickRadioLookahead()

    fun prefillUpNextFrom(pool: List<String>) = prefillUpNext(pool)

    fun currentSourceKeysPublic(): List<String> = currentSourceKeys()



    fun playIntentMs(): Long = playIntentAtMs

    fun setPlayIntentMs(v: Long) { playIntentAtMs = v }

    fun lastPlayMs(): Long = lastPlayAtMs

    fun setLastPlayMs(v: Long) { lastPlayAtMs = v }

    // ── AppCoordinator integration accessors (init / failure / metaplay / trash) ──

    var activePlaylistIdValue: String?
        get() = _activePlaylistId.value
        set(v) { _activePlaylistId.value = v }

    var playbackModeValue: PlaybackMode
        get() = _playbackMode.value
        set(v) {
            _playbackMode.value = v
            _shuffleEnabled.value = v != PlaybackMode.LINEAR
        }

    var shuffleEnabledValue: Boolean
        get() = _shuffleEnabled.value
        set(v) { _shuffleEnabled.value = v }

    var playedKeysValue: Set<String>
        get() = _playedKeys.value
        set(v) { _playedKeys.value = v }

    var isRadioModeValue: Boolean
        get() = _isRadioMode.value
        set(v) { _isRadioMode.value = v }

    var radioLoudnessStatusValue: String?
        get() = _radioLoudnessStatus.value
        set(v) { _radioLoudnessStatus.value = v }

    var radioLookaheadPathsValue: Set<String>
        get() = _radioLookaheadPaths.value
        set(v) { _radioLookaheadPaths.value = v }

    fun radioLookaheadActive(): Boolean = radioLookaheadJob?.isActive == true

    fun cancelRadioLookahead() {
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
    }

    fun clearRadioWindow() {
        _radioLoudnessStatus.value = null
        _radioLookaheadPaths.value = emptySet()
        cancelRadioLookahead()
    }

    fun resetLibrarySessionState() {
        clearRadioWindow()
        _isRadioMode.value = false
        librarySource = emptyList()
        rebuildLibrarySourceIndex()
        artistSession = null
    }

    fun adoptPlaybackStore(store: PlaybackStore) {
        playbackStore = store
        playbackModeValue = store.initialMode()
        activePlaylistIdValue = store.activePlaylistId
    }

    fun librarySourceSnapshot(): List<LocalTrack> = librarySource

    fun persistStoreNow() {
        scope.launch { host.repository.savePlayback(playbackStore) }
    }

    fun scheduleAdvancePublic(delta: Int, fromUser: Boolean, auto: Boolean = false) =
        scheduleAdvance(delta, fromUser, auto)

    fun playAtPublic(index: Int, seekToMs: Long = 0L) = playAt(index, seekToMs)

    fun advancePublic(delta: Int, auto: Boolean) = advance(delta, auto)

    fun persistPlaybackProgressPublic() = persistPlaybackProgress()

    fun isPlayerPlaying(): Boolean = player.snapshot.value.isPlaying

    fun hasActiveNowPlaying(): Boolean = _nowPlaying.value != null

    fun pausePlayback() {
        persistPlaybackProgress()
        intentionalPause = true
        player.pause()
    }

    fun resumePlayback() {
        intentionalPause = false
        playIntentAtMs = nowMs()
        player.play()
    }

    fun kickRadioLookaheadPublic() = kickRadioLookahead()

    /** Next [limit] live-queue paths after the playhead (Up Next for waveform prep). */
    fun upcomingPaths(limit: Int = 10): List<String> =
        queue.drop(queueIndex + 1).take(limit).map { it.path }

    fun rebuildLibrarySourceIndexPublic() = rebuildLibrarySourceIndex()

    fun entryForLibraryTrackPublic(t: LocalTrack): QueueEntry = entryForLibraryTrack(t)

    fun clearArtistSession() { artistSession = null }

    fun radioLookaheadJobCancel() {
        radioLookaheadJob?.cancel()
        radioLookaheadJob = null
    }

    fun setRadioPathFailsClear() {
        radioPathFails.clear()
        radioSkipPaths.clear()
        radioLastProgressAtMs = 0L
    }

    var radioLastProgressAtMsValue: Long
        get() = radioLastProgressAtMs
        set(v) { radioLastProgressAtMs = v }
}
