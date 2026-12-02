package com.slotify.app.ui.screens

import com.slotify.app.match.Matcher
import com.slotify.app.model.ResolvedPlaylistTrack

/**
 * Whether [row] is the now-playing playlist row.
 *
 * When [playlistId] owns the queue, identity is the current queue **trackKey**
 * only — path/title must never light a second row (same matched file, or a
 * title collision across tracks). Title/artist is a last resort only when no
 * path is known on either side.
 */
internal fun isPlaylistRowCurrent(
    row: ResolvedPlaylistTrack,
    playlistId: String,
    activePlaylistId: String?,
    queueTrackKey: String?,
    nowPlayingPath: String?,
    nowPlayingTitle: String,
    nowPlayingArtist: String,
): Boolean {
    if (activePlaylistId == playlistId && !queueTrackKey.isNullOrBlank()) {
        return Matcher.trackKey(row.remote) == queueTrackKey
    }
    if (nowPlayingPath == null) return false
    return rowMatchesNowPlaying(row, nowPlayingPath, nowPlayingTitle, nowPlayingArtist)
}

/**
 * Path-first now-playing match. If both the row’s local file and the playing
 * path are known, **only** path identity counts (symlink-aware) — never fall
 * through to title, or two different songs can both look current.
 */
internal fun rowMatchesNowPlaying(
    row: ResolvedPlaylistTrack,
    path: String?,
    title: String,
    artist: String,
): Boolean {
    val local = row.match?.local?.filePath
    if (local != null && path != null) {
        if (sameAudioPath(local, path)) return true
        // Both paths known and different → not this row.
        return false
    }
    return row.remote.name == title &&
        (artist.isBlank() || artist == row.remote.artistNames ||
            row.remote.artistNames.contains(artist))
}

internal fun sameAudioPath(a: String, b: String): Boolean {
    val na = normalizePath(a)
    val nb = normalizePath(b)
    if (na == nb) return true
    val ra = normalizePath(com.slotify.app.data.resolveSymlinkTarget(a))
    val rb = normalizePath(com.slotify.app.data.resolveSymlinkTarget(b))
    return ra == nb || na == rb || ra == rb
}

private fun normalizePath(path: String): String =
    path.replace('\\', '/').trimEnd('/')
