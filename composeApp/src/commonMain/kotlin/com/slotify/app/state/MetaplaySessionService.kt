package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.MetaplayMemberKind
import com.slotify.app.data.Metaplaylist
import com.slotify.app.data.MetaplayMode
import com.slotify.app.library.albumTracksInOrder
import com.slotify.app.metadata.artistListOf
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.PlaylistSource
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RowMark
import com.slotify.app.platform.nowEpochMs
import com.slotify.app.youtube.YoutubeSource
import com.slotify.app.youtube.YoutubeSearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MetaPlay UI façade + session playback helpers (T14).
 * Hierarchy/walk algorithms stay in [MetaplaylistManager].
 * Sits beside PlaylistIoService / MatchService / PlaylistRowService in `state/`.
 */
class MetaplaySessionService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val manager: MetaplaylistManager,
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val library: () -> List<LocalTrack>,
        val repository: AppRepository,
        val emit: (String) -> Unit,
        val playback: PlaybackController,
        val queue: PlaybackQueue,
        val effectiveArtistName: (LocalTrack) -> String,
        val effectiveAlbumName: (LocalTrack) -> String?,
        val importYoutubePlaylistInto: (playlistId: String, url: String) -> Unit,
        val recomputeSessionLoudnessMean: suspend () -> Unit,
        val upNextMinTracks: Int,
        val metaplayLoudnessHost: MetaplayLoudnessHost,
    )

    private val manager get() = host.manager
    private val playback get() = host.playback
    private val qs get() = host.queue

    // Queue façades (shared PlaybackQueue)
    private var queue: List<QueueEntry>
        get() = qs.items
        set(v) { qs.items = v }
    private var queueIndex: Int
        get() = qs.index
        set(v) { qs.index = v }
    private fun publishQueue() = qs.publish()

    fun createMetaplay(name: String): String? {
        val id = manager.create(name, nowEpochMs()) ?: return null
        host.emit("Created MetaPlay \"${name.trim()}\"")
        return id
    }

    fun addTrackToMetaplay(metaplayId: String, track: LocalTrack) {
        val item = manager.find(metaplayId) ?: return
        if (!manager.addTrack(metaplayId, track, nowEpochMs())) {
            host.emit("\"${item.name}\" already has this track")
            return
        }
        host.emit("Added to MetaPlay \"${item.name}\"")
    }

    fun addMemberToMetaplay(
        metaplayId: String,
        kind: MetaplayMemberKind,
        ref: String,
        label: String,
        albumArtist: String? = null,
    ) {
        val item = manager.find(metaplayId) ?: return
        val ok = manager.addMember(
            metaplayId = metaplayId,
            kind = kind,
            ref = ref,
            label = label,
            albumArtist = albumArtist,
            nowEpochMs = nowEpochMs(),
        )
        if (!ok) {
            host.emit("\"${item.name}\" already has this member")
            return
        }
        host.emit("Added \"$label\" to MetaPlay \"${item.name}\"")
    }

    private val topUpLock = Any()
    private var topUpRunning = false
    private var topUpAgain = false

    fun cycleMetaplayMode(metaplayId: String) {
        val next = manager.cycleMode(metaplayId) ?: return
        val active = manager.activeId.value == metaplayId
        host.emit(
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

    fun metaplayModeLabel(mode: MetaplayMode): String =
        com.slotify.app.state.metaplayModeLabel(mode)

    /** Thin façade — hierarchy resolve lives in [MetaplaylistManager]. */
    fun metaplayMembersForView(metaplayId: String): List<com.slotify.app.data.MetaplayMemberTracks> =
        manager.membersForView(metaplayId)

    /** YT hit → local file (if any) → manager track member; else explain. */
    fun addYoutubeResultToMetaplay(metaplayId: String, result: YoutubeSearchResult) {
        val q = result.title.trim().lowercase()
        val local = host.library().firstOrNull { t ->
            t.mark == null && t.displayTitle.lowercase().let {
                it == q || it.contains(q) || q.contains(it)
            }
        }
        if (local != null) {
            addTrackToMetaplay(metaplayId, local)
        } else {
            host.emit("No local file for “${result.title.take(40)}” — download in Library first")
        }
    }

    /** YT playlist URL → new playlist → PLAYLIST member (playlist ops stay here). */
    fun importYoutubePlaylistAsMetaplayMember(metaplayId: String, url: String) {
        val name = "YT ${url.substringAfterLast('=').take(12).ifBlank { "playlist" }}"
        val playlistId = "local-${nowEpochMs()}"
        host.updatePlaylists(
            host.playlists() + AppPlaylist(
                remote = RemotePlaylist(
                    id = playlistId,
                    name = name,
                    trackCount = 0,
                    tracks = emptyList(),
                ),
                importedAtEpochMs = nowEpochMs(),
                source = PlaylistSource.JSON,
            ),
        )
        scope.launch {
            withContext(Dispatchers.IO) {
                host.repository.savePlaylists(host.playlists())
            }
        }
        host.importYoutubePlaylistInto(playlistId, url)
        addMemberToMetaplay(metaplayId, MetaplayMemberKind.PLAYLIST, playlistId, name)
    }

    // ── Member resolve (wired into MetaplaylistManager Host) ──

    fun playlistTracksForMetaplay(playlistId: String): List<LocalTrack> {
        val pl = host.playlists().find { it.id == playlistId } ?: return emptyList()
        return pl.resolvedTracks.mapNotNull { row ->
            if (row.mark == RowMark.SKIP || row.mark == RowMark.DELETE || row.match == null) {
                null
            } else {
                row.match.local
            }
        }.filter { it.mark == null }
    }

    fun libraryTracksForArtistMember(artistName: String): List<LocalTrack> {
        val tapped = artistListOf(null, artistName)
            .map { it.lowercase() }
            .filter { it.isNotBlank() && it != "unknown artist" }
            .toSet()
        if (tapped.isEmpty()) return emptyList()
        return host.library().filter { row ->
            row.mark == null && artistListOf(null, host.effectiveArtistName(row))
                .any { it.lowercase() in tapped }
        }
    }

    fun libraryTracksForAlbumMember(albumName: String, artistName: String?): List<LocalTrack> {
        val album = albumName.trim()
        if (album.isEmpty()) return emptyList()
        val sameAlbum = host.library().filter {
            it.mark == null &&
                (host.effectiveAlbumName(it) ?: com.slotify.app.library.UNKNOWN_ALBUM).equals(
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
                    artistListOf(null, host.effectiveArtistName(row))
                        .any { it.lowercase() in tapped }
            }.ifEmpty { sameAlbum }
        }
        return albumTracksInOrder(filtered)
    }

    // ── Session playback ──

    /** Start a metaplaylist session (optional starting track). */
    fun playMetaplay(metaplayId: String, startWith: LocalTrack? = null) {
        val item = manager.find(metaplayId) ?: return
        scope.launch { playMetaplayNow(item, startWith) }
    }

    /** Play / stop toggle for a metaplaylist card button (mirrors [PlaybackController.togglePlaylistPlay]). */
    fun toggleMetaplayPlay(metaplayId: String) {
        val isActive = manager.activeId.value == metaplayId
        if (isActive && playback.hasActiveNowPlaying() && playback.isPlayerPlaying()) {
            playback.pausePlayback()
            host.emit("Paused — press play to resume")
            return
        }
        // Same metaplaylist, paused with a queue → resume in place.
        if (isActive && playback.hasActiveNowPlaying() && queue.isNotEmpty() && queueIndex in queue.indices) {
            playback.resumePlayback()
            return
        }
        playMetaplay(metaplayId)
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
        playback.activePlaylistIdValue = null
        playback.resetLibrarySessionState()
        playback.rebuildLibrarySourceIndexPublic()
        playback.clearArtistSession()
        qs.removedKeys = emptySet()

        if (manager.beginSession(item.id) == null) return
        val start = startWith ?: manager.firstTrack(item, playback.playedKeysValue)
        if (start == null) {
            manager.endSession()
            host.emit(
                if (manager.resolveMemberLists(item).isEmpty()) {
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

    /**
     * Top up metaplay Up Next via [MetaplaylistManager.refill] off the caller's thread.
     * Coalesces concurrent requests so UI clicks (e.g. mode cycle) and track changes
     * never block Main or race on queue updates.
     */
    fun topUpMetaplay() {
        val launchWorker = synchronized(topUpLock) {
            topUpAgain = true
            if (topUpRunning) {
                false
            } else {
                topUpRunning = true
                true
            }
        }
        if (!launchWorker) return
        scope.launch {
            while (true) {
                synchronized(topUpLock) {
                    if (!topUpAgain) {
                        topUpRunning = false
                        return@launch
                    }
                    topUpAgain = false
                }
                runCatching { topUpMetaplayNow() }
            }
        }
    }

    private fun topUpMetaplayNow() {
        if (!manager.isActive) return
        if (playback.activePlaylistIdValue != null) return
        if (queue.isEmpty()) return
        val need = host.upNextMinTracks - (queue.lastIndex - queueIndex)
        if (need <= 0) return
        val item = manager.find(manager.activeId.value ?: return) ?: return
        // Seed track is already live — mark it off **before** any refill pick so
        // Up Next #2 can never be the song that already started (user 2026-12-15).
        val livePath = queue.getOrNull(queueIndex)?.path.orEmpty()
        if (livePath.isNotEmpty()) {
            playback.playedKeysValue = playback.playedKeysValue + livePath
        }
        val queuedPaths = queue.mapTo(HashSet()) { it.path }
        if (livePath.isNotEmpty()) queuedPaths += livePath
        var refill = manager.refill(
            item = item,
            count = need,
            playedPaths = playback.playedKeysValue,
            queuedPaths = queuedPaths,
        )
        if (refill.clearPlayedPaths.isNotEmpty()) {
            // Wrap may recycle finished paths — never unmark the live seed.
            val clear = if (livePath.isNotEmpty()) {
                refill.clearPlayedPaths - livePath
            } else {
                refill.clearPlayedPaths
            }
            playback.playedKeysValue = playback.playedKeysValue - clear
            refill = manager.refill(
                item = item,
                count = need,
                playedPaths = playback.playedKeysValue,
                queuedPaths = queuedPaths,
            )
        }
        if (refill.tracks.isEmpty()) return
        val picks = refill.tracks.filter { it.filePath != livePath }
        if (picks.isEmpty()) return
        queue = queue + picks.map { playback.entryForLibraryTrackPublic(it) }
        publishQueue()
        runCatching { scope.launch { host.recomputeSessionLoudnessMean() } }
        manager.kickLoudness(scope, host.metaplayLoudnessHost)
    }

    /** Delegate MetaPlay loudness loop to [MetaplaylistManager] (not Radio’s job). */
    fun kickMetaplayLoudness() {
        manager.kickLoudness(scope, host.metaplayLoudnessHost)
    }

    fun clearMetaplaySession() {
        manager.endSession() // also stops the manager’s loudness job
    }
}
