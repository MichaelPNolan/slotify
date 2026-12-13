package com.slotify.app.metadata

import com.slotify.app.data.AppJson
import com.slotify.app.data.writeTextAtomicUnique
import com.slotify.app.db.OperationalDb
import com.slotify.app.platform.nowEpochMs
import java.io.File

/** Result of one [SidecarOutboxDrain.drainOnce] pass. */
data class SidecarDrainStats(
    val written: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val remaining: Long = 0L,
)

/** Result of a full sidecar backup pass from the operational DB. */
data class SidecarRefreshStats(
    val dirsScanned: Int = 0,
    val dirsRewritten: Int = 0,
    val dirsUpToDate: Int = 0,
    val songsProjected: Int = 0,
    val missingAudio: Int = 0,
)

/**
 * T15 outbox drain: claim due `sidecar_outbox` rows, write
 * `slotify-metadata.json` with a unique tmp + rename, skip no-op hashes,
 * retry with Rust-side backoff / park.
 *
 * Crash after metadata commit (before FS write) leaves a pending row —
 * the next `drainOnce()` (startup / graceful close) finishes the write.
 */
class SidecarOutboxDrain(
    private val db: () -> OperationalDb,
    private val nowSec: () -> Long = { nowEpochMs() / 1000 },
    private val batchLimit: Long = 64L,
) {
    /**
     * Process up to [batchLimit] due rows once. Returns counts; call again
     * while [SidecarDrainStats.remaining] > 0 (or use [drainUntilIdle]).
     */
    fun drainOnce(): SidecarDrainStats {
        val handle = db()
        val due = runCatching { handle.listDueSidecarOutbox(nowSec(), batchLimit) }
            .getOrDefault(emptyList())
        var written = 0
        var skipped = 0
        var failed = 0
        for (row in due) {
            try {
                val target = File(row.dirPath, row.fileName)
                if (target.isFile) {
                    val currentHash = runCatching {
                        sidecarContentHash(target.readText())
                    }.getOrNull()
                    if (currentHash != null && currentHash == row.contentHash) {
                        // Already on disk with the desired bytes — complete only.
                        handle.completeSidecarOutbox(row.id)
                        skipped++
                        continue
                    }
                }
                // Unique tmp + rename lives inside the payload write path.
                target.parentFile?.mkdirs()
                writeTextAtomicUnique(target, row.payloadJson)
                handle.completeSidecarOutbox(row.id)
                written++
            } catch (e: Exception) {
                runCatching {
                    handle.failSidecarOutbox(row.id, e.message ?: e.toString())
                }
                failed++
            }
        }
        val remaining = runCatching { handle.countSidecarOutbox() }.getOrDefault(0L)
        return SidecarDrainStats(written, skipped, failed, remaining)
    }

    /**
     * Drain until no due rows remain (bounded passes). Parked / backoff rows
     * are left for a later pass. Safe to call from IO at startup and shutdown.
     */
    fun drainUntilIdle(maxPasses: Int = 32): SidecarDrainStats {
        var total = SidecarDrainStats()
        var pass = 0
        while (pass < maxPasses) {
            pass++
            val stats = drainOnce()
            total = SidecarDrainStats(
                written = total.written + stats.written,
                skipped = total.skipped + stats.skipped,
                failed = total.failed + stats.failed,
                remaining = stats.remaining,
            )
            if (stats.written == 0 && stats.skipped == 0) break
            if (stats.remaining == 0L) break
        }
        return total
    }
}

/**
 * Full sidecar backup from the operational DB (T15).
 *
 * Walks every `lib:` metadata row with a real audio file, projects the
 * **current** [TrackMetadata] into a [SidecarSong] (same shape T16 recovery
 * reads back), and rewrites any directory sidecar whose on-disk hash differs.
 * Artwork bytes already in the sidecar are preserved ([trackMetadataToSidecarSong]
 * keeps `previous.artworkJpegBase64`).
 *
 * Idempotent: a second pass finds only up-to-date dirs.
 */
fun refreshOutdatedSidecars(store: MetadataStore): SidecarRefreshStats {
    val byDir = LinkedHashMap<String, MutableList<Pair<String, TrackMetadata>>>()
    var missingAudio = 0
    for (meta in store.allEntries()) {
        if (!isCanonicalTrackKey(meta.trackKey)) continue
        val path = meta.trackKey.removePrefix("lib:")
        val file = File(path)
        if (!file.isFile) {
            missingAudio++
            continue
        }
        val dir = file.parentFile ?: continue
        // Precedence: track_metadata.title wins; blank → init from local_tracks
        // (persisted), then project that row into the sidecar.
        val ready = store.withLibraryTitleInitialized(meta)
        byDir.getOrPut(dir.absolutePath) { mutableListOf() }.add(file.name to ready)
    }

    var rewritten = 0
    var upToDate = 0
    var songs = 0
    for ((dirPath, list) in byDir) {
        val dir = File(dirPath)
        // Cap oversized embedded art before holding/encoding the full doc
        // (a 20MB sidecar used to allocate ~64MB and OOM Android’s heap).
        val existing = readDirectorySidecar(dir)?.cappedArt()
        var next = existing ?: DirectorySidecar()
        for ((fileName, meta) in list) {
            val previous = existing?.songs?.get(fileName)
            val song = trackMetadataToSidecarSong(meta, previous)
                .copy(
                    fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) {
                        meta.fetchedAtEpochMs
                    } else {
                        previous?.fetchedAtEpochMs ?: 0L
                    },
                )
                .cappedArt()
            next = next.copy(
                formatVersion = maxOf(next.formatVersion, DIRECTORY_SIDECAR_FORMAT_USER_FLAGS),
                songs = next.songs + (fileName to song),
                updatedAtEpochMs = maxOf(next.updatedAtEpochMs, song.fetchedAtEpochMs),
            )
            songs++
        }
        next = next.cappedArt()
        val payload = AppJson.encodeToString(DirectorySidecar.serializer(), next)
        val hash = sidecarContentHash(payload)
        val onDisk = File(dir, DIRECTORY_SIDECAR_FILE)
        if (onDisk.isFile) {
            // Hash only when the on-disk file is small enough to read safely.
            val diskHash = if (onDisk.length() <= 4_000_000L) {
                runCatching { sidecarContentHash(onDisk.readText()) }.getOrNull()
            } else {
                null // oversized legacy sidecar — rewrite to capped form
            }
            if (diskHash == hash) {
                upToDate++
                continue
            }
        }
        writeDirectorySidecar(dir, next)
        rewritten++
    }
    return SidecarRefreshStats(
        dirsScanned = byDir.size,
        dirsRewritten = rewritten,
        dirsUpToDate = upToDate,
        songsProjected = songs,
        missingAudio = missingAudio,
    )
}

/**
 * Drain pending outbox, then full sidecar backup from DB — one call for
 * startup / tests. Order matters: drain first (finish crash leftovers), then
 * refresh so **SQL is the source of truth** (stale outbox payloads cannot
 * clobber a newer DB row).
 */
fun backupAndDrainSidecars(
    store: MetadataStore,
    drain: SidecarOutboxDrain,
): Pair<SidecarRefreshStats, SidecarDrainStats> {
    val drained = runCatching { drain.drainUntilIdle() }
        .getOrDefault(SidecarDrainStats())
    val refresh = runCatching { refreshOutdatedSidecars(store) }
        .getOrDefault(SidecarRefreshStats())
    return refresh to drained
}
