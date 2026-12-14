package com.slotify.app.db

import com.slotify.app.data.AppFiles
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RowMark
import uniffi.slotify_engine.LocalTrackSnapshot
import uniffi.slotify_engine.SettingsSnapshot
import uniffi.slotify_engine.SlotifyDatabase

/**
 * Façade over the Rust operational DB (rusqlite) — **only** place app code
 * should touch UniFFI types (swap rustine/JNI later without touching stores).
 *
 * Hard cutover: operational reads/writes go through here (SQL only). Settings
 * stay in `settings.json` (rule 43); sidecars stay beside audio in music dirs.
 * Legacy JSON is imported once via the migrate dialog, then ignored (T18 deletes).
 *
 * Native library: `libslotify_engine.so` (slotify-ffi cdylib). Load path:
 * - Desktop tests: `-Djna.library.path=engine/target/debug` (set by Gradle).
 * - Android: packaged `jniLibs/<abi>/libslotify_engine.so` (T8).
 */
object SlotifyDb {
    const val LIBRARY_NAME = "slotify_engine"

    /** System property JNA uses to find the cdylib (tests / desktop). */
    const val libraryOverrideProperty = "uniffi.component.$LIBRARY_NAME.libraryOverride"

    private var shared: OperationalDb? = null
    private var loadAttempted = false

    /**
     * If Gradle/run.sh did not set `jna.library.path`, point JNA at the
     * usual cargo output dirs so `sharedDb()` works outside desktopTest.
     * No-op when the property is already set or the file is absent.
     */
    private fun ensureNativeLibraryPath() {
        if (loadAttempted) return
        loadAttempted = true
        if (System.getProperty("jna.library.path") != null) return
        val candidates = listOf(
            "engine/target/debug",
            "target/debug",
            "../engine/target/debug",
        )
        for (rel in candidates) {
            val dir = java.io.File(rel)
            val so = java.io.File(dir, "lib$LIBRARY_NAME.so")
            if (so.isFile) {
                System.setProperty("jna.library.path", dir.absolutePath)
                System.setProperty(libraryOverrideProperty, so.absolutePath)
                return
            }
        }
    }

    /**
     * Process-wide operational DB under the app data dir (`slotify.db`).
     * Opens lazily on first use — always SQL after hard cutover.
     */
    @Synchronized
    fun sharedDb(): OperationalDb {
        shared?.let { return it }
        ensureNativeLibraryPath()
        val path = java.io.File(AppFiles.dataDirPath(), "slotify.db").absolutePath
        return openDatabase(path).also { shared = it }
    }

    /**
     * Close the process-wide handle (null so the next [sharedDb] reopens).
     * Required after JSON→SQL migrate **deletes** `slotify.db` — an open
     * rusqlite connection keeps the old inode and would serve empty reads
     * until process restart.
     */
    @Synchronized
    fun closeShared() {
        val handle = shared
        shared = null
        runCatching { handle?.close() }
    }

    /** Open (or create) the operational database at [path] (schema v1). */
    fun openDatabase(path: String): OperationalDb {
        ensureNativeLibraryPath()
        return OperationalDb(SlotifyDatabase.open(path))
    }
}

/** Narrow Kotlin-facing handle — hide generated types from call sites. */
class OperationalDb internal constructor(
    private val db: SlotifyDatabase,
) : AutoCloseable {
    fun getSettings(): SettingsSnapshot = db.getSettings()
    fun saveSettings(s: SettingsSnapshot) = db.saveSettings(s)
    fun upsertLocalTrack(t: LocalTrackSnapshot) = db.upsertLocalTrack(t)
    fun getLocalTrack(filePath: String): LocalTrackSnapshot? = db.getLocalTrack(filePath)
    fun listLocalTracks(): List<LocalTrackSnapshot> = db.listLocalTracks()
    fun countLocalTracks(): Long = db.countLocalTracks()
    fun deleteLocalTrack(filePath: String): Boolean = db.deleteLocalTrack(filePath)

    // ── LocalTrack (domain) ↔ snapshot mappers ──

    fun loadLibrary(): List<LocalTrack> = listLocalTracks().map { it.toLocalTrack() }

    fun saveLibrary(tracks: List<LocalTrack>) {
        tracks.forEach { upsertLocalTrack(it.toSnapshot()) }
    }

    // ── T10: full-fidelity documents + pins ──

    /** Raw JSON payload for a named document (`"playlists"`), or null. */
    fun getAppDocument(name: String): String? = db.getAppDocument(name)

    fun saveAppDocument(name: String, payload: String) = db.saveAppDocument(name, payload)

    /** Pin rows as JSON `[{playlistId, trackKey, filePath}, …]`. */
    fun listManualLinksJson(): String = db.listManualLinks()

    fun replaceManualLinksJson(linksJson: String) = db.replaceManualLinks(linksJson)

    // ── T11: track_metadata + FTS ──

    /** One `TrackMetadata` as JSON, or null. */
    fun getTrackMetadataJson(trackKey: String): String? = db.getTrackMetadata(trackKey)

    fun putTrackMetadataJson(payload: String) = db.putTrackMetadata(payload)

    /**
     * Upsert metadata **and** enqueue its sidecar write in one transaction (T14).
     * Returns the `sidecar_outbox` row id; complete after the FS write succeeds.
     */
    fun putTrackMetadataWithSidecarOutbox(
        payload: String,
        sidecar: com.slotify.app.metadata.SidecarOutboxRequest,
    ): Long = db.putTrackMetadataWithSidecar(
        payload,
        uniffi.slotify_engine.SidecarOutboxEnqueue(
            kind = sidecar.kind,
            dirPath = sidecar.dirPath,
            fileName = sidecar.fileName,
            payloadJson = sidecar.payloadJson,
            contentHash = sidecar.contentHash,
        ),
    )

    /** Remove one outbox row after a successful sidecar FS write. */
    fun completeSidecarOutbox(id: Long): Boolean = db.completeSidecarOutbox(id)

    /** Pending outbox rows (drain progress / tests). */
    fun countSidecarOutbox(): Long = db.countSidecarOutbox()

    /** Due outbox rows for the T15 drain worker. */
    fun listDueSidecarOutbox(nowSec: Long, limit: Long = 64): List<uniffi.slotify_engine.SidecarOutboxRecord> =
        db.listDueSidecarOutbox(nowSec, limit)

    /** Record a failed drain attempt (backoff / park after max attempts). */
    fun failSidecarOutbox(id: Long, error: String): Boolean = db.failSidecarOutbox(id, error)

    fun deleteTrackMetadata(trackKey: String): Boolean = db.deleteTrackMetadata(trackKey)

    /** All rows as a JSON array of `TrackMetadata`. */
    fun listTrackMetadataJson(): String = db.listTrackMetadata()

    /** FTS5 over title/artist/album/lyrics — matching track keys. */
    fun searchTrackMetadata(query: String, limit: Long = 50): List<String> =
        db.searchTrackMetadata(query, limit)

    // ── T11 hard cutover: relational analysis / playback stores ──

    /** Typed point I/O for loudness — no JSON text on the hot path. */
    fun getLoudness(filePath: String): com.slotify.app.loudness.TrackLoudness? =
        db.getLoudness(filePath)?.toTrackLoudness()

    fun putLoudness(filePath: String, entry: com.slotify.app.loudness.TrackLoudness) {
        db.putLoudness(entry.toLoudnessRecord(filePath))
    }

    fun listLoudness(): List<Pair<String, com.slotify.app.loudness.TrackLoudness>> =
        db.listLoudness().map { it.filePath to it.toTrackLoudness() }

    fun getPlaylistLoudness(playlistId: String): com.slotify.app.loudness.PlaylistLoudnessProfile? =
        db.getPlaylistLoudnessProfile(playlistId)?.toProfile()

    fun putPlaylistLoudness(
        playlistId: String,
        profile: com.slotify.app.loudness.PlaylistLoudnessProfile,
    ) {
        db.putPlaylistLoudnessProfile(profile.toPlaylistRecord(playlistId))
    }

    fun listPlaylistLoudness(): List<Pair<String, com.slotify.app.loudness.PlaylistLoudnessProfile>> =
        db.listPlaylistLoudnessProfiles().map { it.playlistId to it.toProfile() }

    // Legacy JSON-array APIs (migrator / bulk replace only — not the store hot path).
    fun replaceLoudnessTracks(rowsJson: String) = db.replaceLoudnessTracks(rowsJson)
    fun listLoudnessTracksJson(): String = db.listLoudnessTracks()
    fun listPlaylistLoudnessJson(): String = db.listPlaylistLoudness()
    fun replaceFingerprints(rowsJson: String) = db.replaceFingerprints(rowsJson)
    fun listFingerprintsJson(): String = db.listFingerprints()
    fun getPlaybackStateJson(): String = db.getPlaybackState()
    fun savePlaybackStateJson(payload: String) = db.savePlaybackState(payload)
    fun replaceQuarantine(rowsJson: String) = db.replaceQuarantine(rowsJson)
    fun listQuarantineJson(): String = db.listQuarantine()
    fun replaceWaveforms(rowsJson: String) = db.replaceWaveforms(rowsJson)
    fun listWaveformsJson(): String = db.listWaveforms()

    // ── Metaplaylists (relational v3 — JSON is FFI wire only) ──

    fun replaceMetaplaylistsJson(listsJson: String) = db.replaceMetaplaylists(listsJson)
    fun listMetaplaylistsJson(): String = db.listMetaplaylists()

    /** WAL checkpoint into the main DB file (shutdown flush). */
    fun flush() = db.flush()

    override fun close() = db.close()
}

private fun uniffi.slotify_engine.LoudnessRecord.toTrackLoudness() =
    com.slotify.app.loudness.TrackLoudness(
        integratedLufs = integratedLufs,
        loudnessRange = loudnessRange,
        truePeakDbtp = truePeakDbtp,
        chip0_99 = chip099.toInt(),
        correction = runCatching {
            com.slotify.app.loudness.CorrectionMode.valueOf(correction)
        }.getOrDefault(com.slotify.app.loudness.CorrectionMode.RECOMMENDED),
        customGainDb = customGainDb,
        customLimitThresholdDb = customLimitThresholdDb,
        analysedAt = analysedAt,
    )

private fun com.slotify.app.loudness.TrackLoudness.toLoudnessRecord(filePath: String) =
    uniffi.slotify_engine.LoudnessRecord(
        filePath = filePath,
        integratedLufs = integratedLufs,
        loudnessRange = loudnessRange,
        truePeakDbtp = truePeakDbtp,
        chip099 = chip0_99.toLong(),
        correction = correction.name,
        customGainDb = customGainDb,
        customLimitThresholdDb = customLimitThresholdDb,
        analysedAt = analysedAt,
    )

private fun uniffi.slotify_engine.PlaylistLoudnessRecord.toProfile() =
    com.slotify.app.loudness.PlaylistLoudnessProfile(
        meanLufs = meanLufs,
        analysedCount = analysedCount.toInt(),
        totalMembers = totalMembers.toInt(),
        updatedAt = updatedAt,
    )

private fun com.slotify.app.loudness.PlaylistLoudnessProfile.toPlaylistRecord(
    playlistId: String,
) = uniffi.slotify_engine.PlaylistLoudnessRecord(
    playlistId = playlistId,
    meanLufs = meanLufs,
    analysedCount = analysedCount.toLong(),
    totalMembers = totalMembers.toLong(),
    updatedAt = updatedAt,
)

internal fun LocalTrackSnapshot.toLocalTrack(): LocalTrack = LocalTrack(
    filePath = filePath,
    title = title,
    artist = artist,
    album = album,
    durationMs = durationMs,
    trackNumber = trackNumber?.toInt(),
    isrc = isrc,
    fileFormat = fileFormat,
    fileSizeBytes = fileSizeBytes,
    displayPath = displayPath,
    mark = mark?.let { runCatching { RowMark.valueOf(it) }.getOrNull() },
)

internal fun LocalTrack.toSnapshot(): LocalTrackSnapshot = LocalTrackSnapshot(
    filePath = filePath,
    displayPath = displayPath,
    title = title,
    artist = artist,
    album = album,
    durationMs = durationMs,
    trackNumber = trackNumber?.toLong(),
    isrc = isrc,
    fileFormat = fileFormat,
    fileSizeBytes = fileSizeBytes,
    mark = mark?.name,
)
