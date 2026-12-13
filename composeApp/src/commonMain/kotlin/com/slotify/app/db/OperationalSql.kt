package com.slotify.app.db

import com.slotify.app.data.AppFiles
import com.slotify.app.data.AppJson
import com.slotify.app.data.PlaybackStore
import com.slotify.app.data.QuarantinedFile
import com.slotify.app.loudness.CorrectionMode
import com.slotify.app.loudness.LoudnessDocument
import com.slotify.app.loudness.PlaylistLoudnessProfile
import com.slotify.app.loudness.TrackLoudness
import kotlinx.serialization.encodeToString

/**
 * Operational store I/O — **SQL only** (hard cutover 2026-12-13).
 *
 * There is no JSON operational path. The one-shot migrate dialog imports
 * legacy JSON → SQL once; decline means empty stores (“migrate or get
 * nothing”). Only `settings.json` and music-dir sidecars remain JSON.
 *
 * Each `read*`/`write*` maps the store’s Kotlin document shape onto real
 * schema columns (not JSON blobs in `app_documents`).
 */
object OperationalSql {

    // ── Loudness (`loudness` + `playlist_loudness`) ──

    private data class LoudnessWire(
        val filePath: String,
        val integratedLufs: Double,
        val loudnessRange: Double,
        val truePeakDbtp: Double,
        val chip0_99: Int,
        val correction: String,
        val customGainDb: Double,
        val customLimitThresholdDb: Double,
        val analysedAt: Long,
    )

    private data class PlaylistLoudnessWire(
        val playlistId: String,
        val meanLufs: Double,
        val analysedCount: Int,
        val totalMembers: Int,
        val updatedAt: Long,
    )

    fun readLoudness(): String? = runCatching {
        val db = SlotifyDb.sharedDb()
        val tracks = AppJson.decodeFromString<List<LoudnessWire>>(db.listLoudnessTracksJson())
            .associate { w ->
                w.filePath to TrackLoudness(
                    integratedLufs = w.integratedLufs,
                    loudnessRange = w.loudnessRange,
                    truePeakDbtp = w.truePeakDbtp,
                    chip0_99 = w.chip0_99,
                    correction = runCatching { CorrectionMode.valueOf(w.correction) }
                        .getOrDefault(CorrectionMode.RECOMMENDED),
                    customGainDb = w.customGainDb,
                    customLimitThresholdDb = w.customLimitThresholdDb,
                    analysedAt = w.analysedAt,
                )
            }
        val playlists = AppJson.decodeFromString<List<PlaylistLoudnessWire>>(
            db.listPlaylistLoudnessJson(),
        ).associate { w ->
            w.playlistId to PlaylistLoudnessProfile(
                meanLufs = w.meanLufs,
                analysedCount = w.analysedCount,
                totalMembers = w.totalMembers,
                updatedAt = w.updatedAt,
            )
        }
        AppJson.encodeToString(LoudnessDocument(tracks = tracks, playlists = playlists))
    }.getOrNull()

    fun writeLoudness(content: String) {
        val result = runCatching {
            val doc = AppJson.decodeFromString<LoudnessDocument>(content)
            val trackRows = doc.tracks.map { (path, t) ->
                LoudnessWire(
                    filePath = path,
                    integratedLufs = t.integratedLufs,
                    loudnessRange = t.loudnessRange,
                    truePeakDbtp = t.truePeakDbtp,
                    chip0_99 = t.chip0_99,
                    correction = t.correction.name,
                    customGainDb = t.customGainDb,
                    customLimitThresholdDb = t.customLimitThresholdDb,
                    analysedAt = t.analysedAt,
                )
            }
            val plRows = doc.playlists.map { (id, p) ->
                PlaylistLoudnessWire(
                    playlistId = id,
                    meanLufs = p.meanLufs,
                    analysedCount = p.analysedCount,
                    totalMembers = p.totalMembers,
                    updatedAt = p.updatedAt,
                )
            }
            val db = SlotifyDb.sharedDb()
            db.replaceLoudnessTracks(AppJson.encodeToString(trackRows))
            for (pl in plRows) {
                db.putPlaylistLoudness(
                    pl.playlistId,
                    com.slotify.app.loudness.PlaylistLoudnessProfile(
                        meanLufs = pl.meanLufs,
                        analysedCount = pl.analysedCount,
                        totalMembers = pl.totalMembers,
                        updatedAt = pl.updatedAt,
                    ),
                )
            }
        }
        result.exceptionOrNull()?.let { e ->
            // Never silent — a failed persist looks like “chips vanish on restart”.
            println("Loudness persist FAILED: ${e.message ?: e}")
        }
        // JSON-PATH SUPERSEDED by rusqlite loudness — remove after stable cutover (T18)
    }

    // ── Fingerprints (`fingerprints`) ──

    private data class FingerprintWire(
        val path: String,
        val sizeBytes: Long,
        val headHash: String,
        val tailHash: String,
        val tagsJson: String,
        val updatedAt: Long,
    )

    fun readFingerprints(): String? = runCatching {
        val rows = AppJson.decodeFromString<List<FingerprintWire>>(
            SlotifyDb.sharedDb().listFingerprintsJson(),
        )
        val entries = rows.associate { r ->
            val entry = com.slotify.app.data.FingerprintEntry(
                path = r.path,
                fingerprint = com.slotify.app.data.TrackFingerprint(
                    sizeBytes = r.sizeBytes,
                    headHash = r.headHash,
                    tailHash = r.tailHash,
                ),
                tags = AppJson.decodeFromString(r.tagsJson),
                updatedAt = r.updatedAt,
            )
            com.slotify.app.data.fingerprintKey(r.path) to entry
        }
        AppJson.encodeToString(com.slotify.app.data.FingerprintsDocument(tracks = entries))
    }.getOrNull()

    fun writeFingerprints(content: String) {
        runCatching {
            val doc = AppJson.decodeFromString<com.slotify.app.data.FingerprintsDocument>(content)
            val rows = doc.tracks.map { (_, e) ->
                FingerprintWire(
                    path = e.path,
                    sizeBytes = e.fingerprint.sizeBytes,
                    headHash = e.fingerprint.headHash,
                    tailHash = e.fingerprint.tailHash,
                    tagsJson = AppJson.encodeToString(e.tags),
                    updatedAt = e.updatedAt,
                )
            }
            SlotifyDb.sharedDb().replaceFingerprints(AppJson.encodeToString(rows))
        }
        // JSON-PATH SUPERSEDED by rusqlite fingerprints — remove after stable cutover (T18)
    }

    // ── Playback (`playback_state`) ──

    fun readPlayback(): String? = runCatching {
        SlotifyDb.sharedDb().getPlaybackStateJson()
    }.getOrNull()

    fun writePlayback(content: String) {
        runCatching {
            val store = AppJson.decodeFromString<PlaybackStore>(content)
            val byPlaylist = AppJson.encodeToString(store.byPlaylist)
            SlotifyDb.sharedDb().savePlaybackStateJson(
                AppJson.encodeToString(
                    PlaybackWire(
                        activePlaylistId = store.activePlaylistId,
                        shuffle = store.shuffle,
                        mode = store.mode,
                        byPlaylistJson = byPlaylist,
                    ),
                ),
            )
        }
        // JSON-PATH SUPERSEDED by rusqlite playback_state — remove after stable cutover (T18)
    }

    private data class PlaybackWire(
        val activePlaylistId: String? = null,
        val shuffle: Boolean = false,
        val mode: String = "",
        val byPlaylistJson: String = "{}",
    )

    // ── Quarantine (`quarantine`) ──

    private data class QuarantineWire(
        val filePath: String,
        val mtimeMs: Long,
        val sizeBytes: Long,
    )

    fun readQuarantine(): String? = runCatching {
        val rows = AppJson.decodeFromString<List<QuarantineWire>>(
            SlotifyDb.sharedDb().listQuarantineJson(),
        )
        AppJson.encodeToString(
            rows.map {
                QuarantinedFile(path = it.filePath, mtimeMs = it.mtimeMs, sizeBytes = it.sizeBytes)
            },
        )
    }.getOrNull()

    fun writeQuarantine(content: String) {
        runCatching {
            val list = AppJson.decodeFromString<List<QuarantinedFile>>(content)
            val rows = list.map { QuarantineWire(it.path, it.mtimeMs, it.sizeBytes) }
            SlotifyDb.sharedDb().replaceQuarantine(AppJson.encodeToString(rows))
        }
        // JSON-PATH SUPERSEDED by rusqlite quarantine — remove after stable cutover (T18)
    }

    // ── Metaplaylists — genuine document (`app_documents`) ──

    fun readDocument(name: String): String? = runCatching {
        SlotifyDb.sharedDb().getAppDocument(name)
    }.getOrNull()

    fun writeDocument(name: String, content: String) {
        runCatching { SlotifyDb.sharedDb().saveAppDocument(name, content) }
        // JSON-PATH SUPERSEDED by rusqlite app_documents(<name>) — remove after stable cutover (T18)
    }
}
