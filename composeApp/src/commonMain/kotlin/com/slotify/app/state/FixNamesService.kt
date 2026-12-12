package com.slotify.app.state

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.slotify.app.data.AppRepository
import com.slotify.app.model.LocalTrack

/**
 * Fix-song-names wizard (T2.6): snapshot misnamed Slotify-managed files,
 * walk one case at a time, rename + rebind path-keyed records.
 */
class FixNamesService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val library: () -> List<LocalTrack>,
        val repository: AppRepository,
        val librarySnapshot: () -> List<LocalTrack>,
        val playlistSnapshot: () -> List<com.slotify.app.model.AppPlaylist>,
        val manualLinksSnapshot: () -> com.slotify.app.data.ManualLinks,
        val healMissingMatches: () -> Unit,
        val rebindAudioPath: suspend (oldPath: String, newPath: String) -> Unit,
        val emit: (String) -> Unit,
    )

    private val _session = MutableStateFlow<FixNamesSession?>(null)
    /** Non-null → the fix-song-names dialog is open with a live walk. */
    val session: StateFlow<FixNamesSession?> = _session.asStateFlow()

    /** Snapshot every misnamed library file (artist known, prefix missing). */
    fun begin() {
        // Clear broken links first so they're never proposed as renames.
        host.healMissingMatches()
        val cases = PathRebindService.collectRenameCases(host.library())
        if (cases.isEmpty()) {
            host.emit("No misnamed song files found")
            return
        }
        _session.value = FixNamesSession(cases)
    }

    /**
     * Rename the current case to [editedName] (user may tweak the proposal).
     * Playlists/pins/library are scanned BEFORE the rename; matches are
     * compared by canonical path (symlink/alias-safe); saves complete BEFORE
     * the walk advances; a final heal reverts anything still broken to
     * unsourced.
     */
    fun rename(editedName: String) {
        val sess = _session.value ?: return
        val case = sess.current ?: return
        fun fail(msg: String) {
            val cur = _session.value ?: return
            if (cur.current != case) return
            _session.value = cur.copy(error = msg)
        }
        val name = editedName.trim()
        if (name.isEmpty() || name == "." || name == "..") return fail("Enter a file name")
        if (name.contains('/') || name.contains('\\')) {
            return fail("File name cannot contain path separators")
        }
        val oldFile = File(case.oldPath)
        if (!oldFile.exists()) return fail("Original file no longer exists")
        val parent = oldFile.parentFile ?: return fail("Cannot resolve this file's folder")
        val target = File(parent, name)
        if (pathsReferToSameFile(target.path, case.oldPath)) {
            return fail("Name unchanged — edit it first")
        }
        if (target.exists()) return fail("“$name” already exists in this folder")

        scope.launch {
            if (_session.value?.current != case) return@launch
            val renamed = withContext(Dispatchers.IO) {
                runCatching { oldFile.renameTo(target) }.getOrDefault(false)
            }
            if (!renamed) {
                fail("Rename failed — check storage access")
                return@launch
            }
            host.rebindAudioPath(case.oldPath, target.path)

            val cur = _session.value ?: return@launch
            if (cur.current != case) return@launch
            _session.value = cur.copy(
                index = cur.index + 1,
                renamedCount = cur.renamedCount + 1,
                error = null,
            )
        }
    }

    /** Advance without changing this file (session-only skip). */
    fun skip() {
        val sess = _session.value ?: return
        _session.value = sess.copy(index = sess.index + 1, error = null)
    }

    fun close() {
        _session.value = null
        // Flush any pending state — a lost save must never strand links.
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { host.repository.saveLibrary(host.librarySnapshot()) }
                runCatching { host.repository.savePlaylists(host.playlistSnapshot()) }
                runCatching { host.repository.saveManualLinks(host.manualLinksSnapshot()) }
            }
        }
    }
}
