package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.ManualLinks
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.RowMark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playlist row membership ops (T14): mark, remove one row, remove marked.
 * Audio files are never deleted here — membership + pins only.
 * Lives beside PlaylistIoService / MatchService in `state/`.
 */
class PlaylistRowService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val repository: AppRepository,
        val emit: (String) -> Unit,
    )

    fun setPlaylistRowMark(playlistId: String, trackKey: String, mark: RowMark?) {
        host.updatePlaylists(host.playlists().map { pl ->
            if (pl.id != playlistId) pl else pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    if (Matcher.trackKey(row.remote) == trackKey) row.copy(mark = mark) else row
                },
            )
        })
        host.repository.savePlaylists(host.playlists())
    }

    /** Remove one track from a playlist (metadata only — never deletes audio). */
    fun deletePlaylistRow(playlistId: String, trackKey: String) {
        val playlist = host.playlists().firstOrNull { it.id == playlistId } ?: return
        val removed = playlist.remote.tracks.find { Matcher.trackKey(it) == trackKey }
            ?: return
        val newTracks = playlist.remote.tracks.filterNot { Matcher.trackKey(it) == trackKey }
        host.updatePlaylists(host.playlists().map { pl ->
            if (pl.id != playlistId) pl else pl.copy(
                remote = pl.remote.copy(tracks = newTracks, trackCount = newTracks.size),
                resolvedTracks = pl.resolvedTracks.filterNot {
                    Matcher.trackKey(it.remote) == trackKey
                },
            )
        })
        // Drop any pin for the removed row so it can't dangle.
        if (host.manualLinks().byPlaylist[playlistId]?.containsKey(trackKey) == true) {
            host.updateManualLinks(
                host.manualLinks().remove(playlistId, trackKey),
            )
            scope.launch {
                withContext(Dispatchers.IO) {
                    host.repository.saveManualLinks(host.manualLinks())
                }
            }
        }
        scope.launch {
            withContext(Dispatchers.IO) { host.repository.savePlaylists(host.playlists()) }
        }
        host.emit("Removed \"${removed.name}\" from \"${playlist.name}\"")
    }

    /**
     * Remove every row marked [RowMark.DELETE] from this playlist
     * (remote list + resolved rows so a later rematch won’t resurrect them).
     * Audio files are never deleted here — only playlist membership.
     */
    fun deleteMarkedTracks(playlistId: String) {
        scope.launch {
            val playlist = host.playlists().firstOrNull { it.id == playlistId } ?: return@launch
            val marked = playlist.resolvedTracks.filter { it.mark == RowMark.DELETE }
            if (marked.isEmpty()) {
                host.emit("No tracks marked for delete")
                return@launch
            }
            val keys = marked.map { Matcher.trackKey(it.remote) }.toSet()
            val newRemote = playlist.remote.copy(
                tracks = playlist.remote.tracks.filterNot { Matcher.trackKey(it) in keys },
            )
            val newResolved = playlist.resolvedTracks.filterNot {
                Matcher.trackKey(it.remote) in keys
            }
            host.updatePlaylists(host.playlists().map {
                if (it.id == playlistId) {
                    it.copy(remote = newRemote, resolvedTracks = newResolved)
                } else {
                    it
                }
            })
            withContext(Dispatchers.IO) { host.repository.savePlaylists(host.playlists()) }
            host.emit("Removed ${marked.size} marked track(s) from “${playlist.name}”")
        }
    }
}
