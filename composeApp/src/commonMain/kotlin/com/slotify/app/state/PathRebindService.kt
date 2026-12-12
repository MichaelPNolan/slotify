package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.library.isSongFileNameMisnamed
import com.slotify.app.library.proposeSongFileName
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.playback.primaryArtistName
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Same file despite symlink aliases or /sdcard vs /storage spellings. */
fun pathsReferToSameFile(a: String, b: String): Boolean {
    if (a.isEmpty() || b.isEmpty()) return a == b
    if (a == b) return true
    val ca = runCatching { File(a).canonicalPath }.getOrNull() ?: return false
    val cb = runCatching { File(b).canonicalPath }.getOrNull() ?: return false
    return ca == cb
}

/**
 * Path-keyed rebind + broken-link heal (T2.6). Shared by rename, move,
 * and quarantine flows so AppCoordinator does not own filesystem identity rules.
 */
class PathRebindService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val repository: AppRepository,
        val matchPlaylist: suspend (playlistId: String) -> Unit,
        val emit: (String) -> Unit,
        /** Fingerprint reverse-lookup re-key after move. */
        val moveFingerprintPath: (oldPath: String, newPath: String) -> Unit,
        /** Optional live-queue path rewrite (AppCoordinator supplies via PlaybackQueue). */
        val rebindQueuePaths: ((oldPath: String, newPath: String) -> Unit)? = null,
    )

    /**
     * Rewrite every path-keyed record from [oldPath] to [newPath] (rename or
     * move): library rows, playlist matches, manual pins, live queue /
     * now-playing, and fingerprint keys. Persists, then heals anything still
     * pointing at a missing file. Callers must have already moved the file
     * on disk.
     */
    suspend fun rebindAudioPath(oldPath: String, newPath: String) {
        host.updateLibrary(host.library().map { t ->
            if (!pathsReferToSameFile(t.filePath, oldPath)) t else t.copy(
                filePath = newPath,
                displayPath = if (t.displayPath != null &&
                    pathsReferToSameFile(t.displayPath, oldPath)
                ) {
                    newPath
                } else {
                    t.displayPath
                },
            )
        })

        host.updatePlaylists(host.playlists().map { pl ->
            pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    val m = row.match ?: return@map row
                    if (!pathsReferToSameFile(m.local.filePath, oldPath)) return@map row
                    row.copy(
                        match = m.copy(
                            local = m.local.copy(
                                filePath = newPath,
                                displayPath = if (m.local.displayPath != null &&
                                    pathsReferToSameFile(m.local.displayPath, oldPath)
                                ) {
                                    newPath
                                } else {
                                    m.local.displayPath
                                },
                            ),
                        ),
                    )
                },
            )
        })

        val links = host.manualLinks()
        val updatedLinks = links.copy(
            byPlaylist = links.byPlaylist.mapValues { (_, tracks) ->
                tracks.mapValues { (_, p) ->
                    if (pathsReferToSameFile(p, oldPath)) newPath else p
                }
            },
        )
        if (updatedLinks != links) host.updateManualLinks(updatedLinks)

        host.rebindQueuePaths?.invoke(oldPath, newPath)
        host.moveFingerprintPath(oldPath, newPath)

        withContext(Dispatchers.IO) {
            host.repository.saveLibrary(host.library())
            host.repository.savePlaylists(host.playlists())
            host.repository.saveManualLinks(host.manualLinks())
        }

        healMissingMatches()
    }

    /**
     * Revert playlist rows whose audio file no longer exists to unsourced
     * (match = null) and drop their pins — broken links never linger.
     * [playlistId] limits the walk (play-time check); null = every playlist.
     */
    fun healMissingMatches(playlistId: String? = null) {
        val targets = host.playlists()
            .filter { playlistId == null || it.id == playlistId }
            .flatMap { pl ->
                pl.resolvedTracks.mapNotNull { row ->
                    val p = row.match?.local?.filePath ?: return@mapNotNull null
                    if (p.startsWith("content://")) return@mapNotNull null
                    if (File(p).isFile) return@mapNotNull null
                    pl.id to Matcher.trackKey(row.remote)
                }
            }
        if (targets.isEmpty()) return
        val keysByPlaylist = targets.groupBy({ it.first }, { it.second })
        host.updatePlaylists(host.playlists().map { pl ->
            val keys = keysByPlaylist[pl.id] ?: return@map pl
            pl.copy(
                resolvedTracks = pl.resolvedTracks.map { row ->
                    if (Matcher.trackKey(row.remote) in keys) row.copy(match = null) else row
                },
            )
        })
        var linksChanged = false
        var links = host.manualLinks()
        for ((plId, keys) in keysByPlaylist) {
            for (key in keys) {
                val pinPath = links.byPlaylist[plId]?.get(key) ?: continue
                if (pinPath.startsWith("content://")) continue
                if (!File(pinPath).isFile) {
                    links = links.remove(plId, key)
                    linksChanged = true
                }
            }
        }
        if (linksChanged) {
            host.updateManualLinks(links)
            scope.launch {
                withContext(Dispatchers.IO) { host.repository.saveManualLinks(links) }
            }
        }
        scope.launch {
            withContext(Dispatchers.IO) { host.repository.savePlaylists(host.playlists()) }
        }
        scope.launch {
            keysByPlaylist.keys.forEach { id -> host.matchPlaylist(id) }
        }
        host.emit("Broken file link cleared — re-matching affected playlists")
    }

    companion object {
        /** Build rename cases for misnamed files under the Slotify-managed folder. */
        fun collectRenameCases(library: List<LocalTrack>): List<FixNamesCase> {
            val slotifyRoot = runCatching {
                File(com.slotify.app.data.defaultSlotifyMusicDir()).canonicalPath
            }.getOrDefault(com.slotify.app.data.defaultSlotifyMusicDir())
            return library.mapNotNull { t ->
                val artist = t.artist?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = t.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (t.filePath.startsWith("content://")) return@mapNotNull null
                val file = File(t.filePath)
                if (!file.isFile) return@mapNotNull null
                val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                if (canon != slotifyRoot && !canon.startsWith("$slotifyRoot/")) {
                    return@mapNotNull null
                }
                if (!isSongFileNameMisnamed(file.nameWithoutExtension, artist)) {
                    return@mapNotNull null
                }
                val proposed = proposeSongFileName(artist, title, file.extension)
                if (proposed == file.name) return@mapNotNull null
                val parent = file.parentFile ?: return@mapNotNull null
                FixNamesCase(
                    oldPath = t.filePath,
                    newPath = File(parent, proposed).path,
                    currentName = file.name,
                    proposedName = proposed,
                    primaryArtist = primaryArtistName(artist),
                )
            }
        }
    }
}
