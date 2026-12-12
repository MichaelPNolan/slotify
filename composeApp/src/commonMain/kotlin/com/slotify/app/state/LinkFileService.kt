package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.Quarantine
import com.slotify.app.library.AUDIO_EXTENSIONS
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RowMark
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manual pin / symlink staging / link-file operations (T2.6).
 * UI keeps calling AppCoordinator façades; effects arrive through [Host].
 */
class LinkFileService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val repository: AppRepository,
        val matchPlaylist: suspend (id: String) -> Unit,
        val emit: (String) -> Unit,
        val getScanStatus: () -> String?,
        val setScanStatus: (String?) -> Unit,
        val pickAudioFile: (initialDir: String?) -> String?,
        val libraryRoots: () -> List<String>,
        val readTrack: suspend (path: String) -> LocalTrack?,
        val quarantine: Quarantine,
        val clearManualHold: suspend (playlistId: String, trackKey: String) -> Unit,
        val linkFillStatus: () -> String?,
        val setLinkFillStatus: (String?) -> Unit,
        val linkFillRunning: () -> Boolean,
        val setLinkFillRunning: (Boolean) -> Unit,
    )

    // Mutable view over host state so extracted body can keep `.value` syntax.
    private inner class Box<T>(private val get: () -> T, private val set: (T) -> Unit) {
        var value: T
            get() = get()
            set(v) { set(v) }
    }

    private val _playlists = Box({ host.playlists() }, { host.updatePlaylists(it) })
    private val _library = Box({ host.library() }, { host.updateLibrary(it) })
    private val _manualLinks = Box({ host.manualLinks() }, { host.updateManualLinks(it) })
    private val _scanStatus = Box({ host.getScanStatus() }, { host.setScanStatus(it) })
    private val _linkFillStatus = Box({ host.linkFillStatus() }, { host.setLinkFillStatus(it) })
    private val _linkFillRunning = Box({ host.linkFillRunning() }, { host.setLinkFillRunning(it) })
    private val quarantine get() = host.quarantine
    private val repository get() = host.repository
    private val emit: (String) -> Unit get() = host.emit
    private suspend fun matchPlaylist(id: String) = host.matchPlaylist(id)
    private suspend fun clearManualHold(playlistId: String, trackKey: String) =
        host.clearManualHold(playlistId, trackKey)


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
            val path = host.pickAudioFile(host.libraryRoots().firstOrNull())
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
            val local = host.readTrack(path)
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

}
