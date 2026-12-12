package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.ManualLinks
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Playlist trash / soft-delete (T2.6). Navigation side-effects (closing a
 * detail view) and playback stop arrive through [Host].
 */
class PlaylistTrashService(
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
        val emit: (String) -> Unit,
        val detailPlaylistId: () -> String?,
        val closePlaylistDetail: () -> Unit,
        /** Stop playback if [playlistId] owns the queue; clear active id. */
        val stopPlaybackIfActive: (playlistId: String) -> Unit,
        /** Drop playback progress rows for removed playlist ids. */
        val scrubPlaybackStore: (removedIds: Set<String>) -> Unit,
    )

    fun deletePlaylist(id: String) {
        // Hard remove (used by empty-trash internals). List UI uses mark → trash.
        host.updatePlaylists(host.playlists().filterNot { it.id == id })
        host.repository.savePlaylists(host.playlists())
        if (host.detailPlaylistId() == id) host.closePlaylistDetail()
        host.stopPlaybackIfActive(id)
    }

    /** Toggle soft-delete flag on a playlist row in the list view. */
    fun togglePlaylistMarkForDelete(id: String) {
        host.updatePlaylists(host.playlists().map { pl ->
            if (pl.id == id) pl.copy(markedForDelete = !pl.markedForDelete) else pl
        })
        host.repository.savePlaylists(host.playlists())
    }

    /**
     * Move every playlist flagged [AppPlaylist.markedForDelete] into the trash
     * (soft delete — restore from Trash until emptied).
     */
    fun deleteMarkedPlaylists() {
        scope.launch {
            val marked = host.playlists().filter { it.markedForDelete && !it.trashed }
            if (marked.isEmpty()) {
                host.emit("No playlists marked for delete")
                return@launch
            }
            val ids = marked.map { it.id }.toSet()
            host.updatePlaylists(host.playlists().map { pl ->
                if (pl.id in ids) pl.copy(trashed = true, markedForDelete = false) else pl
            })
            withContext(Dispatchers.IO) { host.repository.savePlaylists(host.playlists()) }
            if (host.detailPlaylistId() in ids) host.closePlaylistDetail()
            host.emit("Moved ${marked.size} playlist(s) to trash")
        }
    }

    fun restorePlaylistFromTrash(id: String) {
        host.updatePlaylists(host.playlists().map { pl ->
            if (pl.id == id) pl.copy(trashed = false, markedForDelete = false) else pl
        })
        host.repository.savePlaylists(host.playlists())
        host.emit("Restored playlist from trash")
    }

    /**
     * File paths matched only by trashed playlists (still referenced by no
     * active playlist). Safe set to offer for deletion when emptying trash.
     */
    fun trashOnlyAudioPaths(): Set<String> {
        val activePaths = host.playlists()
            .filterNot { it.trashed }
            .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
            .toSet()
        val trashedPaths = host.playlists()
            .filter { it.trashed }
            .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
            .toSet()
        return trashedPaths - activePaths
    }

    /**
     * Permanently remove trashed playlists. When [deleteUniqueAudio] is true,
     * also delete audio files that are **not** referenced by any remaining
     * playlist (and drop them from the library index + manual links).
     */
    fun emptyTrash(deleteUniqueAudio: Boolean = false) {
        scope.launch {
            val trashed = host.playlists().filter { it.trashed }
            if (trashed.isEmpty()) {
                host.emit("Trash is empty")
                return@launch
            }
            val orphanPaths = if (deleteUniqueAudio) trashOnlyAudioPaths() else emptySet()
            val trashedIds = trashed.map { it.id }.toSet()
            host.updatePlaylists(host.playlists().filterNot { it.id in trashedIds })
            host.scrubPlaybackStore(trashedIds)
            withContext(Dispatchers.IO) {
                host.repository.savePlaylists(host.playlists())
            }
            if (host.detailPlaylistId() in trashedIds) host.closePlaylistDetail()

            var deletedFiles = 0
            if (deleteUniqueAudio && orphanPaths.isNotEmpty()) {
                val stillActive = host.playlists()
                    .flatMap { pl -> pl.resolvedTracks.mapNotNull { it.match?.local?.filePath } }
                    .toSet()
                for (path in orphanPaths) {
                    if (path in stillActive) continue
                    val removedFile = withContext(Dispatchers.IO) {
                        runCatching {
                            val f = File(path)
                            if (f.isFile) f.delete() else false
                        }.getOrDefault(false)
                    }
                    if (removedFile) deletedFiles++
                    host.updateLibrary(host.library().filterNot { it.filePath == path })
                    host.updateManualLinks(host.manualLinks().let { links ->
                        var next = links
                        for ((plId, pins) in links.byPlaylist) {
                            for ((key, p) in pins) {
                                if (p == path) next = next.remove(plId, key)
                            }
                        }
                        next
                    })
                }
                withContext(Dispatchers.IO) {
                    host.repository.saveLibrary(host.library())
                    host.repository.saveManualLinks(host.manualLinks())
                }
            }
            host.emit(
                buildString {
                    append("Emptied trash (${trashed.size} playlist(s))")
                    if (deleteUniqueAudio) append(" · deleted $deletedFiles unique file(s)")
                },
            )
        }
    }
}
