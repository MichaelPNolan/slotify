package com.slotify.app.state

import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.platform.nowEpochMs

/**
 * Album name policy (T2.4): reject + lock rules for curated album titles.
 * Search/artwork orchestration stays on AppCoordinator until a later slice; this
 * service owns only the durable user-intent transitions.
 */
class AlbumPolicyService(
    private val emit: (String) -> Unit,
    private val host: Host,
) {

    class Host(
        val getMeta: (ResolvedPlaylistTrack) -> TrackMetadata?,
        val putMeta: (ResolvedPlaylistTrack, TrackMetadata) -> TrackMetadata,
        /** Cancel any in-flight album/art search for this panel. */
        val cancelAlbumSearch: () -> Unit,
        val setSearchStatus: (String?) -> Unit,
    )

    /**
     * Reject the stored album name. Appends to [TrackMetadata.albumRejectedNames]
     * (multiple false positives) so later searches skip every banned title.
     * Clears the lock so Search album again can run.
     */
    fun rejectAlbumName(row: ResolvedPlaylistTrack) {
        host.cancelAlbumSearch()
        val meta = host.getMeta(row) ?: return
        val rejected = meta.album.trim().takeIf { it.isNotEmpty() }
            ?: meta.albumRejectedName
        val names = when {
            rejected.isNullOrBlank() -> meta.albumRejectedNames
            else -> (meta.albumRejectedNames + rejected).distinct()
        }
        val next = meta.copy(
            album = "",
            albumRejected = names.isNotEmpty(),
            albumRejectedName = rejected ?: names.lastOrNull(),
            albumRejectedNames = names,
            albumLocked = false,
            fetchedAtEpochMs = nowEpochMs(),
        )
        host.putMeta(row, next)
        host.setSearchStatus(null)
        emit(
            if (rejected != null) "Album rejected — “$rejected”" else "Album rejected",
        )
    }

    /**
     * Lock/unlock the stored album name. **Lock only prevents automated
     * overwrites** (backfill, enrich provider album, tag sync) — a manual
     * *edit* already steers every search immediately without locking.
     * Requires a non-blank album to lock.
     */
    fun toggleAlbumLock(row: ResolvedPlaylistTrack) {
        host.cancelAlbumSearch()
        val meta = host.getMeta(row) ?: return
        val name = meta.album.trim()
        if (!meta.albumLocked) {
            if (name.isEmpty() || name.equals("Unknown album", ignoreCase = true)) {
                emit("Set a real album name before locking")
                return
            }
        }
        val next = meta.copy(
            album = if (meta.albumLocked) meta.album else name,
            albumLocked = !meta.albumLocked,
            fetchedAtEpochMs = nowEpochMs(),
        )
        host.putMeta(row, next)
        host.setSearchStatus(null)
        if (!meta.albumLocked) {
            emit("Album locked — artist view uses “$name”")
        } else {
            emit("Album unlocked")
        }
    }
}
