package com.slotify.app.loudness

import com.slotify.app.data.AppJson
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

const val LOUDNESS_FILE = "loudness.json"

/**
 * One key for write (backfill/download) and read (chip UI / play):
 * resolve symlinks the same way the playlist row does, so a match that points
 * at a Slotify link and the library file it targets share one entry.
 */
fun loudnessKey(path: String): String = resolveSymlinkTarget(path).replace('\\', '/')

@Serializable
enum class CorrectionMode { RECOMMENDED, BYPASS, CUSTOM }

@Serializable
data class TrackLoudness(
    val integratedLufs: Double,
    val loudnessRange: Double,
    val truePeakDbtp: Double,
    val chip0_99: Int,
    val correction: CorrectionMode = CorrectionMode.RECOMMENDED,
    val customGainDb: Double = 0.0,
    /**
     * Custom mode only: limiter threshold in dBFS (0 = full scale).
     * Negative = start cutting earlier, below max volume (e.g. −6 dB).
     */
    val customLimitThresholdDb: Double = 0.0,
    val analysedAt: Long = 0L,
)

@Serializable
data class PlaylistLoudnessProfile(
    val meanLufs: Double,
    val analysedCount: Int,
    val totalMembers: Int,
    val updatedAt: Long = 0L,
)

@Serializable
data class LoudnessDocument(
    val tracks: Map<String, TrackLoudness> = emptyMap(),
    val playlists: Map<String, PlaylistLoudnessProfile> = emptyMap(),
)

/**
 * Loudness store — in-memory map for chips/UI, pluggable persistence.
 *
 * - **Production** ([appLoudnessStore]): typed SQL point get/put — no JSON
 *   document encode/decode, one UPSERT per chip (not a full-table rewrite).
 * - **Tests:** string [read]/[write] over an in-memory document.
 *
 * [read]/[write] also serve [clear] (full wipe). When [loadTyped] is set it
 * replaces [read] for the initial cache fill.
 */
class LoudnessStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
    private val loadTyped: (() -> Pair<List<Pair<String, TrackLoudness>>, List<Pair<String, PlaylistLoudnessProfile>>>)? = null,
    private val saveTrackRow: ((String, TrackLoudness) -> Unit)? = null,
    private val savePlaylistRow: ((String, PlaylistLoudnessProfile) -> Unit)? = null,
) {
    private val json = AppJson
    private var doc: LoudnessDocument? = null
    /** Guards load/persist — analysis writes while UI reads chips on Main. */
    private val lock = Any()

    private val _revision = MutableStateFlow(0)
    /** Bumped on every track write so Compose rows re-read chips after analysis. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
    }

    fun load(): LoudnessDocument = synchronized(lock) {
        doc?.let { return it }
        val migrated = if (loadTyped != null) {
            val (tracks, playlists) = loadTyped()
            LoudnessDocument(
                tracks = tracks.associate { (k, v) -> loudnessKey(k) to v },
                playlists = playlists.toMap(),
            )
        } else {
            val parsed = read()?.let { text ->
                runCatching { json.decodeFromString<LoudnessDocument>(text) }.getOrNull()
            } ?: LoudnessDocument()
            parsed.copy(
                tracks = parsed.tracks.entries.associate { (k, v) -> loudnessKey(k) to v },
            )
        }
        doc = migrated
        migrated
    }

    fun track(path: String): TrackLoudness? = load().tracks[loudnessKey(path)]

    fun putTrack(path: String, result: LoudnessResult) {
        synchronized(lock) {
            val d = load()
            val entry = TrackLoudness(
                integratedLufs = result.integratedLufs,
                loudnessRange = result.loudnessRange,
                truePeakDbtp = result.truePeakDbtp,
                chip0_99 = loudnessChip(result.integratedLufs),
                analysedAt = now(),
            )
            val key = loudnessKey(path)
            doc = d.copy(tracks = d.tracks + (key to entry))
            persistTrackLocked(key, entry)
        }
        bumpRevision()
    }

    /** Import path: restore a stored entry (correction mode + chip included). */
    fun putStored(path: String, entry: TrackLoudness) {
        synchronized(lock) {
            val d = load()
            val key = loudnessKey(path)
            doc = d.copy(tracks = d.tracks + (key to entry))
            persistTrackLocked(key, entry)
        }
        bumpRevision()
    }

    fun setCorrection(
        path: String,
        mode: CorrectionMode,
        customGainDb: Double,
        customLimitThresholdDb: Double = 0.0,
    ) {
        synchronized(lock) {
            val d = load()
            val key = loudnessKey(path)
            val cur = d.tracks[key] ?: return
            val next = cur.copy(
                correction = mode,
                customGainDb = customGainDb,
                customLimitThresholdDb = customLimitThresholdDb.coerceIn(-24.0, 0.0),
            )
            doc = d.copy(tracks = d.tracks + (key to next))
            persistTrackLocked(key, next)
        }
        bumpRevision()
    }

    fun playlist(id: String): PlaylistLoudnessProfile? = load().playlists[id]

    fun putPlaylist(id: String, meanLufs: Double, analysedCount: Int, totalMembers: Int) {
        synchronized(lock) {
            val d = load()
            val profile = PlaylistLoudnessProfile(
                meanLufs = meanLufs,
                analysedCount = analysedCount,
                totalMembers = totalMembers,
                updatedAt = now(),
            )
            doc = d.copy(playlists = d.playlists + (id to profile))
            if (savePlaylistRow != null) {
                runCatching { savePlaylistRow(id, profile) }
                    .exceptionOrNull()
                    ?.let { println("Loudness persist FAILED: ${it.message ?: it}") }
            } else {
                persistLocked()
            }
        }
        bumpRevision()
    }

    fun clear() {
        synchronized(lock) {
            doc = LoudnessDocument()
            persistLocked()
        }
        bumpRevision()
    }

    /** Point UPSERT when available; full document otherwise (tests). */
    private fun persistTrackLocked(key: String, entry: TrackLoudness) {
        if (saveTrackRow != null) {
            runCatching { saveTrackRow(key, entry) }
                .exceptionOrNull()
                ?.let { println("Loudness persist FAILED: ${it.message ?: it}") }
        } else {
            persistLocked()
        }
    }

    /** Call only while holding [lock]. Full-document write (tests / clear). */
    private fun persistLocked() {
        val d = doc ?: return
        runCatching { write(json.encodeToString(LoudnessDocument.serializer(), d)) }
            .exceptionOrNull()
            ?.let { println("Loudness persist FAILED: ${it.message ?: it}") }
    }
}

/**
 * Production store: typed SQL point get/put via [com.slotify.app.db.SlotifyDb].
 * No JSON text on the track/playlist write path — one UPSERT per chip.
 */
fun appLoudnessStore(): LoudnessStore = LoudnessStore(
    read = { null },
    write = { /* clear() only — SQL wipe; per-row path uses saveTrackRow */ },
    now = { nowEpochMs() },
    loadTyped = {
        val db = com.slotify.app.db.SlotifyDb.sharedDb()
        db.listLoudness() to db.listPlaylistLoudness()
    },
    saveTrackRow = { path, entry ->
        com.slotify.app.db.SlotifyDb.sharedDb().putLoudness(path, entry)
    },
    savePlaylistRow = { id, profile ->
        com.slotify.app.db.SlotifyDb.sharedDb().putPlaylistLoudness(id, profile)
    },
)
