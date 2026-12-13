package com.slotify.app.state

import com.slotify.app.data.Metaplaylist
import com.slotify.app.data.MetaplayMember
import com.slotify.app.data.MetaplayMemberKind
import com.slotify.app.data.MetaplayMemberTracks
import com.slotify.app.data.MetaplayMode
import com.slotify.app.model.LocalTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Queue / player / store hooks for MetaPlay loudness so the analyse loop
 * lives in [MetaplaylistManager], not AppCoordinator.
 */
interface MetaplayLoudnessHost {
    fun supportsBalance(): Boolean
    fun upcomingPaths(limit: Int): List<String>
    fun livePath(): String?
    fun alreadyAnalysed(path: String): Boolean
    /** Analyse + persist one path. Returns true when a new chip was stored. */
    suspend fun analyseAndStore(path: String): Boolean
    /** Recompute session mean and re-push correction on the live track. */
    fun refreshMeanAndApplyLive()
}

/**
 * Visit cursor for list-of-lists metaplay picks. Survives across top-ups so
 * fold/linear continue the walk instead of restarting at member 0.
 *
 * All four modes live here — **never** flatten a metaplay into one pool.
 * Basic [MetaplayMode.SHUFFLE] only — not artist Shuffle-2 / Shuffle-*.
 */
class MetaplayPickCursor(
    var nextVisitIndex: Int = 0,
)

data class MetaplayPickResult(
    val tracks: List<LocalTrack>,
    val cursor: MetaplayPickCursor,
    /** True when no unplayed remain in any member (caller should subset-reset and retry). */
    val exhausted: Boolean = false,
)

/** Output of one MetaPlay refill: tracks to append + played paths to clear first. */
data class MetaplayRefill(
    val tracks: List<LocalTrack>,
    /** Non-empty → caller removes these from the global played set, then may retry. */
    val clearPlayedPaths: Set<String> = emptySet(),
)

/**
 * Pick up to [count] tracks **one list-of-lists step at a time**.
 * Does **not** write played marks (AppCoordinator marks only in playAt/playLogAt).
 * @param memberLists meta order; list-of-tracks member must be **last**.
 */
fun pickMetaplayUpNext(
    mode: MetaplayMode,
    memberLists: List<List<LocalTrack>>,
    count: Int,
    playedPaths: Set<String> = emptySet(),
    queuedPaths: Set<String> = emptySet(),
    cursor: MetaplayPickCursor = MetaplayPickCursor(),
    random: Random = Random.Default,
): MetaplayPickResult {
    if (count <= 0 || memberLists.isEmpty()) {
        return MetaplayPickResult(emptyList(), cursor)
    }
    val usable = memberLists.filter { it.isNotEmpty() }
    if (usable.isEmpty()) {
        return MetaplayPickResult(emptyList(), cursor, exhausted = true)
    }

    val takenInBatch = HashSet<String>()
    var visit = cursor.nextVisitIndex.coerceAtLeast(0)
    var guard = 0
    val maxGuard = count * (memberLists.size + 2) * 4 + 16

    fun isPlayable(t: LocalTrack): Boolean {
        if (t.mark != null) return false
        if (t.filePath in playedPaths) return false
        if (t.filePath in queuedPaths) return false
        if (t.filePath in takenInBatch) return false
        return true
    }

    fun unplayedIn(member: List<LocalTrack>): List<LocalTrack> = member.filter { isPlayable(it) }

    val out = ArrayList<LocalTrack>(minOf(count, 64))

    fun take(t: LocalTrack) {
        out += t
        takenInBatch += t.filePath
    }

    while (out.size < count && guard < maxGuard) {
        guard++
        when (mode) {
            MetaplayMode.FOLD_LINEAR, MetaplayMode.FOLD_SHUFFLE -> {
                var picked = false
                val n = memberLists.size
                var steps = 0
                while (!picked && steps < n) {
                    val idx = ((visit % n) + n) % n
                    val free = unplayedIn(memberLists[idx])
                    if (free.isNotEmpty()) {
                        val t = when (mode) {
                            MetaplayMode.FOLD_SHUFFLE -> free[random.nextInt(free.size)]
                            else -> free.first()
                        }
                        take(t)
                        picked = true
                    }
                    visit = idx + 1
                    steps++
                }
                if (!picked) {
                    return MetaplayPickResult(out, MetaplayPickCursor(visit), exhausted = out.isEmpty())
                }
            }

            MetaplayMode.LINEAR -> {
                val n = memberLists.size
                var picked = false
                var steps = 0
                var idx = ((visit % n) + n) % n
                while (!picked && steps < n) {
                    val free = unplayedIn(memberLists[idx])
                    if (free.isNotEmpty()) {
                        take(free.first())
                        visit = idx
                        picked = true
                    } else {
                        idx = (idx + 1) % n
                        visit = idx
                    }
                    steps++
                }
                if (!picked) {
                    return MetaplayPickResult(out, MetaplayPickCursor(visit), exhausted = out.isEmpty())
                }
            }

            MetaplayMode.SHUFFLE -> {
                val freeMembers = memberLists.indices.filter { unplayedIn(memberLists[it]).isNotEmpty() }
                if (freeMembers.isEmpty()) {
                    return MetaplayPickResult(out, MetaplayPickCursor(visit), exhausted = out.isEmpty())
                }
                val memberIdx = freeMembers[random.nextInt(freeMembers.size)]
                val free = unplayedIn(memberLists[memberIdx])
                take(free[random.nextInt(free.size)])
                visit = memberIdx
            }
        }
    }

    val anyLeft = memberLists.any { m -> m.any { isPlayable(it) } }
    return MetaplayPickResult(
        tracks = out,
        cursor = MetaplayPickCursor(visit),
        exhausted = out.isEmpty() && !anyLeft,
    )
}

fun metaplayModeLabel(mode: MetaplayMode): String = when (mode) {
    MetaplayMode.FOLD_LINEAR -> "Fold linear"
    MetaplayMode.FOLD_SHUFFLE -> "Fold shuffle"
    MetaplayMode.LINEAR -> "Linear"
    MetaplayMode.SHUFFLE -> "Shuffle"
}

fun nextMetaplayMode(mode: MetaplayMode): MetaplayMode = when (mode) {
    MetaplayMode.FOLD_LINEAR -> MetaplayMode.FOLD_SHUFFLE
    MetaplayMode.FOLD_SHUFFLE -> MetaplayMode.LINEAR
    MetaplayMode.LINEAR -> MetaplayMode.SHUFFLE
    MetaplayMode.SHUFFLE -> MetaplayMode.FOLD_LINEAR
}

/**
 * Owns MetaPlay list CRUD, session cursor, member resolve, and O(k) refill.
 * AppCoordinator only wires queue/play/played/loudness — no fold/linear/shuffle logic.
 */
class MetaplaylistManager(
    private val resolvePlaylistTracks: (playlistId: String) -> List<LocalTrack>,
    private val resolveArtistTracks: (artistName: String) -> List<LocalTrack>,
    private val resolveAlbumTracks: (album: String, artist: String?) -> List<LocalTrack>,
    private val libraryByPath: () -> Map<String, LocalTrack>,
    private val onSaved: (List<Metaplaylist>) -> Unit = {},
) {
    private val _lists = MutableStateFlow<List<Metaplaylist>>(emptyList())
    val lists: StateFlow<List<Metaplaylist>> = _lists.asStateFlow()

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId.asStateFlow()

    private var cursor = MetaplayPickCursor()
    private var markedPaths: Set<String> = emptySet()
    private var loudnessJob: Job? = null

    val isActive: Boolean get() = _activeId.value != null

    fun load(items: List<Metaplaylist>) {
        _lists.value = items
    }

    fun current(): List<Metaplaylist> = _lists.value

    fun find(id: String): Metaplaylist? = _lists.value.find { it.id == id }

    private fun persist() {
        onSaved(_lists.value)
    }

    private fun replaceAt(id: String, update: (Metaplaylist) -> Metaplaylist): Metaplaylist? {
        val idx = _lists.value.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val next = update(_lists.value[idx])
        _lists.value = _lists.value.toMutableList().also { it[idx] = next }
        persist()
        return next
    }

    /** @return new id or null if [name] blank. */
    fun create(name: String, nowEpochMs: Long): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val id = "meta-$nowEpochMs"
        _lists.value = _lists.value + Metaplaylist(
            id = id,
            name = trimmed,
            createdAtEpochMs = nowEpochMs,
            lastAddedAtEpochMs = nowEpochMs,
        )
        persist()
        return id
    }

    /** @return false when already present or unknown id. */
    fun addTrack(metaplayId: String, track: LocalTrack, nowEpochMs: Long): Boolean {
        val current = find(metaplayId) ?: return false
        if (track.filePath in current.trackPaths) return false
        replaceAt(metaplayId) {
            it.copy(
                trackPaths = it.trackPaths + track.filePath,
                lastAddedAtEpochMs = nowEpochMs,
            )
        }
        return true
    }

    fun addMember(
        metaplayId: String,
        kind: MetaplayMemberKind,
        ref: String,
        label: String,
        albumArtist: String? = null,
        nowEpochMs: Long,
    ): Boolean {
        if (kind == MetaplayMemberKind.TRACKS) return false
        val current = find(metaplayId) ?: return false
        val duplicate = current.members.any {
            it.kind == kind && it.ref == ref && it.albumArtist == albumArtist
        }
        if (duplicate) return false
        replaceAt(metaplayId) {
            it.copy(
                members = it.members + MetaplayMember(kind, ref, label, albumArtist),
                lastAddedAtEpochMs = nowEpochMs,
            )
        }
        return true
    }

    /** @return new mode or null if unknown id. */
    fun cycleMode(metaplayId: String): MetaplayMode? {
        val nextMode = replaceAt(metaplayId) { it.copy(mode = nextMetaplayMode(it.mode)) }?.mode
        if (nextMode != null && _activeId.value == metaplayId) {
            // New algorithm → restart the walk (fold/linear cursors are mode-specific).
            cursor = MetaplayPickCursor()
        }
        return nextMode
    }

    /** Named members in order, then list-of-tracks member last. */
    fun resolveMemberLists(item: Metaplaylist): List<List<LocalTrack>> =
        membersForView(item).map { it.tracks }

    /** Full hierarchy for the detail screen (labels + tracks; TRACKS last). */
    fun membersForView(item: Metaplaylist): List<MetaplayMemberTracks> {
        val out = ArrayList<MetaplayMemberTracks>(item.members.size + 1)
        for (m in item.members) {
            if (m.kind == MetaplayMemberKind.TRACKS) continue
            val tracks = when (m.kind) {
                MetaplayMemberKind.PLAYLIST -> resolvePlaylistTracks(m.ref)
                MetaplayMemberKind.ARTIST -> resolveArtistTracks(m.ref)
                MetaplayMemberKind.ALBUM -> resolveAlbumTracks(m.ref, m.albumArtist)
                MetaplayMemberKind.TRACKS -> emptyList()
            }
            out += MetaplayMemberTracks(
                kind = m.kind,
                label = m.label.ifBlank { m.ref },
                ref = m.ref,
                albumArtist = m.albumArtist,
                tracks = tracks,
            )
        }
        if (item.trackPaths.isNotEmpty()) {
            val byPath = libraryByPath()
            val tracks = item.trackPaths.mapNotNull { byPath[it] }.filter { it.mark == null }
            if (tracks.isNotEmpty() || item.trackPaths.isNotEmpty()) {
                out += MetaplayMemberTracks(
                    kind = MetaplayMemberKind.TRACKS,
                    label = "Tracks",
                    ref = "",
                    albumArtist = null,
                    tracks = tracks,
                )
            }
        }
        return out
    }

    fun membersForView(metaplayId: String): List<MetaplayMemberTracks> {
        val item = find(metaplayId) ?: return emptyList()
        return membersForView(item)
    }

    /** Begin exclusive session; resets fold cursor + subset-reset bookkeeping. */
    fun beginSession(metaplayId: String): Metaplaylist? {
        val item = find(metaplayId) ?: return null
        _activeId.value = metaplayId
        cursor = MetaplayPickCursor()
        markedPaths = emptySet()
        return item
    }

    fun endSession() {
        _activeId.value = null
        cursor = MetaplayPickCursor()
        markedPaths = emptySet()
        stopLoudness()
    }

    /** Record a path newly marked played while this session owns the queue. */
    fun markListMemberPlayed(path: String, wasAlreadyPlayed: Boolean) {
        if (_activeId.value == null || wasAlreadyPlayed) return
        markedPaths = markedPaths + path
    }

    /**
     * Analyse loudness for MetaPlay Up Next via [host] (IO + gap between files).
     * Never analyses the currently playing track first — same policy as Radio.
     */
    fun kickLoudness(scope: CoroutineScope, host: MetaplayLoudnessHost) {
        if (!isActive || !host.supportsBalance()) return
        if (loudnessJob?.isActive == true) return
        loudnessJob = scope.launch(Dispatchers.IO) {
            while (isActive && this@MetaplaylistManager.isActive) {
                try {
                    runCatching { host.refreshMeanAndApplyLive() }
                    val window = host.upcomingPaths(RADIO_LOOKAHEAD)
                    if (window.isEmpty()) {
                        delay(250L)
                        continue
                    }
                    var progressed = false
                    for (path in window) {
                        if (!this@MetaplaylistManager.isActive || !isActive) break
                        if (host.alreadyAnalysed(path)) continue
                        if (!host.analyseAndStore(path)) continue
                        progressed = true
                        runCatching { host.refreshMeanAndApplyLive() }
                        delay(LOUDNESS_ANALYSE_GAP_MS)
                    }
                    if (!this@MetaplaylistManager.isActive) break
                    host.livePath()?.let { host.refreshMeanAndApplyLive() }
                    if (!progressed) delay(RADIO_LOOKAHEAD_IDLE_MS)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(RADIO_LOOKAHEAD_RETRY_MS)
                }
            }
        }
    }

    fun stopLoudness() {
        loudnessJob?.cancel()
        // Keep the Job reference until `isCompleted` so graceful shutdown can
        // wait for the current FFmpeg decode (do not null here).
    }

    /** True while the MetaPlay loudness job is running or still cancelling. */
    fun loudnessDraining(): Boolean = loudnessJob?.let { !it.isCompleted } == true

    /** First track for audio-first seed; null when nothing playable. */
    fun firstTrack(
        item: Metaplaylist,
        playedPaths: Set<String>,
        random: Random = Random.Default,
    ): LocalTrack? {
        val memberLists = resolveMemberLists(item)
        if (memberLists.isEmpty()) return null
        val result = pickMetaplayUpNext(
            mode = item.mode,
            memberLists = memberLists,
            count = 1,
            playedPaths = playedPaths,
            queuedPaths = emptySet(),
            cursor = cursor,
            random = random,
        )
        cursor = result.cursor
        return result.tracks.firstOrNull()
    }

    /**
     * O(k) refill. If everything is exhausted, returns [MetaplayRefill.clearPlayedPaths]
     * (subset reset) without tracks — caller clears those from played, then calls again.
     */
    fun refill(
        item: Metaplaylist,
        count: Int,
        playedPaths: Set<String>,
        queuedPaths: Set<String>,
        random: Random = Random.Default,
    ): MetaplayRefill {
        if (count <= 0 || _activeId.value != item.id) return MetaplayRefill(emptyList())
        val memberLists = resolveMemberLists(item)
        if (memberLists.isEmpty()) return MetaplayRefill(emptyList())

        var result = pickMetaplayUpNext(
            mode = item.mode,
            memberLists = memberLists,
            count = count,
            playedPaths = playedPaths,
            queuedPaths = queuedPaths,
            cursor = cursor,
            random = random,
        )
        if (result.exhausted && result.tracks.isEmpty()) {
            if (markedPaths.isNotEmpty()) {
                val clear = markedPaths
                markedPaths = emptySet()
                cursor = MetaplayPickCursor()
                return MetaplayRefill(emptyList(), clearPlayedPaths = clear)
            }
            return MetaplayRefill(emptyList())
        }
        cursor = result.cursor
        return MetaplayRefill(result.tracks)
    }

    /** Paths this session newly marked — for tests / diagnostics. */
    fun markedPathsSnapshot(): Set<String> = markedPaths
}
