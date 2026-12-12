package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.Quarantine
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.playback.PlayerEvent
import com.slotify.app.metadata.DIRECTORY_SIDECAR_FILE
import com.slotify.app.metadata.putDirectorySidecarSong
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.metadata.writeDirectorySidecar
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playback-failure streak, quarantine/heal, damaged-file cleanup, and
 * Folder-view move (HANDOFF redesign T4). Keeps [AppCoordinator] free of the
 * failure/file-ops block; queue storage stays on [PlaybackQueue].
 */
class PlaybackFailureService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val queue: PlaybackQueue,
        val nowPlayingPath: () -> String?,
        val nowPlayingTitle: () -> String?,
        val playerPause: () -> Unit,
        val setIntentionalPause: (Boolean) -> Unit,
        val playAtPublic: (index: Int) -> Unit,
        val advancePublic: (steps: Int, auto: Boolean) -> Unit,
        val persistPlaybackProgressPublic: () -> Unit,
        val emit: (String) -> Unit,
        val tryEmitMessage: (String) -> Unit,
        val quarantine: Quarantine,
        val repository: AppRepository,
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val setScanStatus: (String) -> Unit,
        val setTransientStatus: (message: String, ttlMs: Long) -> Unit,
        val showMessage: (String) -> Unit,
        val rebindAudioPath: suspend (oldPath: String, newPath: String) -> Unit,
    )

    /** Open/play failures since audio last ran — cap so a broken queue cannot thrash. */
    var consecutivePlayFailures: Int = 0
        private set

    fun resetFailureStreak() {
        consecutivePlayFailures = 0
    }

    fun handlePlaybackFailure(event: PlayerEvent.Failed) {
        val currentPath = host.nowPlayingPath()
            ?: host.queue.current()?.path
        val eventPath = event.path
        // Stale / mis-attributed error (Android error+load-fail for one file;
        // platform may report the *next* path after we already advanced).
        if (eventPath != null && currentPath != null &&
            !pathsReferToSameFile(eventPath, currentPath)
        ) {
            return
        }
        val healPath = eventPath
        val failedName = host.nowPlayingTitle()
            ?: healPath?.substringAfterLast('/')
            ?: "Track"

        consecutivePlayFailures++
        host.tryEmitMessage(event.message)

        // Soft-skip first: drop from queue only (file stays on disk).
        var purgedCurrent = false
        if (healPath != null) {
            val q = host.queue
            purgedCurrent = q.index in q.items.indices &&
                pathsReferToSameFile(q.items[q.index].path, healPath)
            dropQueuePaths(healPath)
        }

        // Full quarantine (index + playlist hold) only after a real failure streak.
        if (consecutivePlayFailures >= MAX_CONSECUTIVE_PLAY_FAILURES && healPath != null) {
            host.setIntentionalPause(true)
            host.playerPause()
            scope.launch { quarantineFailedPlayback(healPath, failedName) }
            host.emit("Too many files failed to play — stopped")
            return
        }

        val q = host.queue
        when {
            purgedCurrent && q.index in q.items.indices -> {
                host.playAtPublic(q.index)
                host.persistPlaybackProgressPublic()
            }
            purgedCurrent -> {
                host.setIntentionalPause(true)
                host.playerPause()
            }
            else -> host.advancePublic(1, true)
        }
    }

    /** Remove every queue entry for [path] and keep index on the same (or next) track. */
    private fun dropQueuePaths(path: String) {
        val q = host.queue
        if (q.items.isEmpty()) return
        val currentKey = q.items.getOrNull(q.index)?.trackKey
        val removingCurrent = q.index in q.items.indices &&
            pathsReferToSameFile(q.items[q.index].path, path)
        val next = q.items.filterNot { pathsReferToSameFile(it.path, path) }
        if (next.size == q.items.size) return
        q.items = next
        q.index = when {
            q.items.isEmpty() -> -1
            removingCurrent -> q.index.coerceIn(0, q.items.lastIndex)
            currentKey != null -> q.items.indexOfFirst { it.trackKey == currentKey }
                .takeIf { it >= 0 } ?: q.index.coerceIn(0, q.items.lastIndex)
            else -> q.index.coerceIn(0, q.items.lastIndex)
        }
        q.publish()
    }

    /**
     * Playback failed (corrupt/unreadable file): drop it from the library
     * index and HOLD playlist rows for manual sourcing — **never delete the
     * audio file** (false MediaPlayer errors used to destroy good tracks).
     * Content URIs skip FS work. Called only after the failure streak cap.
     */
    private suspend fun quarantineFailedPlayback(path: String, name: String) {
        val isContentUri = path.startsWith("content://")

        var quarantineChanged = false
        if (!isContentUri && !host.quarantine.contains(path)) {
            host.quarantine.add(path)
            quarantineChanged = true
        }
        withContext(Dispatchers.IO) {
            if (quarantineChanged) {
                host.repository.saveQuarantine(host.quarantine.all)
            }
            if (!isContentUri) {
                host.updateLibrary(
                    host.library().filterNot { pathsReferToSameFile(it.filePath, path) },
                )
                host.repository.saveLibrary(host.library())
                // File stays on disk so Link file / re-download can still see it.
            }
        }

        // Drop every pin that points at the failed file.
        val originalLinks = host.manualLinks()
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
        host.updatePlaylists(host.playlists().map { pl ->
            val affected = pl.resolvedTracks.mapNotNull { row ->
                val matched = row.match?.local?.filePath ?: return@mapNotNull null
                if (!pathsReferToSameFile(matched, path)) return@mapNotNull null
                Matcher.trackKey(row.remote)
            }
            if (affected.isEmpty()) pl else {
                rowsChanged = true
                pl.copy(
                    resolvedTracks = pl.resolvedTracks.map { row ->
                        if (Matcher.trackKey(row.remote) in affected) {
                            row.copy(match = null)
                        } else {
                            row
                        }
                    },
                    heldTrackKeys = pl.heldTrackKeys + affected,
                )
            }
        })

        if (links != originalLinks) {
            host.updateManualLinks(links)
            withContext(Dispatchers.IO) { host.repository.saveManualLinks(links) }
        }
        if (rowsChanged) {
            withContext(Dispatchers.IO) {
                host.repository.savePlaylists(host.playlists())
            }
            host.emit("“$name” couldn't play — reset to To be sourced (file kept)")
        } else if (!isContentUri) {
            host.emit("“$name” couldn't play — removed from the library index (file kept)")
        }
    }

    /**
     * Delete a damaged audio file; if delete fails (lock/permissions), rename
     * it to `*.corrupt` so the scanner's extension filter never picks it up
     * again. Content URIs are skipped (no direct FS access). Best-effort —
     * quarantine + index removal already ran either way.
     */
    private fun removeDamagedFile(path: String) {
        val f = File(path)
        if (!f.exists()) return
        runCatching {
            if (f.delete()) return
            val renamed = File(f.parentFile, f.name + ".corrupt")
            if (renamed.exists()) renamed.delete()
            f.renameTo(renamed)
        }
    }

    /** A pin is manual sourcing — release the corrupt-reset hold for this row. */
    suspend fun clearManualHold(playlistId: String, trackKey: String) {
        val playlist = host.playlists().firstOrNull { it.id == playlistId } ?: return
        if (trackKey !in playlist.heldTrackKeys) return
        host.updatePlaylists(host.playlists().map {
            if (it.id == playlistId) it.copy(heldTrackKeys = it.heldTrackKeys - trackKey) else it
        })
        withContext(Dispatchers.IO) {
            host.repository.savePlaylists(host.playlists())
        }
    }

    /**
     * Move audio files into [destDir] on disk, then rebind every path-keyed
     * record so playlist pins/matches follow (Folder view → Move).
     * Companion `.cover.jpg` and directory sidecar entries travel with each file.
     * SAF `content://` paths are skipped.
     */
    fun moveTracksToDirectory(filePaths: List<String>, destDir: String) {
        val dest = File(destDir.trim())
        if (destDir.isBlank()) {
            host.showMessage("Pick a destination folder")
            return
        }
        val sources = filePaths
            .filter { it.isNotBlank() && !it.startsWith("content://") }
            .distinct()
        if (sources.isEmpty()) {
            host.showMessage("No movable files")
            return
        }
        scope.launch {
            host.setScanStatus("Moving ${sources.size} file(s)…")
            var moved = 0
            var skipped = 0
            var failed = 0
            val renames = mutableListOf<Pair<String, String>>()
            withContext(Dispatchers.IO) {
                runCatching {
                    dest.mkdirs()
                    val probe = File(dest, ".slotify-write-test")
                    probe.writeText("ok")
                    probe.delete()
                }.onFailure {
                    // StateFlow is thread-safe — do not hop to Dispatchers.Main
                    // (absent on desktop).
                    host.setScanStatus("Move failed — destination not writable")
                    return@withContext
                }
                val destCanonical = runCatching { dest.canonicalPath }
                    .getOrDefault(dest.absolutePath)
                for (oldPath in sources) {
                    val oldFile = File(oldPath)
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
                    val target = File(dest, src.name)
                    if (target.exists()) {
                        failed++
                        continue
                    }
                    // Companions first so a failed audio rename leaves them behind
                    // rather than orphaned in the destination.
                    val cover = File(src.parentFile, src.name + ".cover.jpg")
                    if (cover.isFile) {
                        val destCover = File(dest, cover.name)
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
                                        File(srcDir, DIRECTORY_SIDECAR_FILE).delete()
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
                host.rebindAudioPath(old, new)
            }
            host.setTransientStatus(
                when {
                    failed == 0 && skipped == sources.size -> "Files already in that folder"
                    failed == 0 -> "Moved $moved file(s) · playlist links kept"
                    moved == 0 -> "Move failed for $failed file(s)"
                    else -> "Moved $moved file(s); $failed failed"
                },
                5_000L,
            )
        }
    }

    private companion object {
        const val MAX_CONSECUTIVE_PLAY_FAILURES = 5
    }
}
