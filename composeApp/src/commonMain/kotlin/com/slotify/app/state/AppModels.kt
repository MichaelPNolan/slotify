package com.slotify.app.state

import com.slotify.app.model.LocalTrack

/**
 * Pure UI / session value types previously declared at the top of AppCoordinator.
 * Kept in `state` so existing imports (`com.slotify.app.state.Tab`, …) hold.
 * T2 extraction — no behaviour lives here.
 */

enum class Tab { PLAYLISTS, LIBRARY, SETTINGS }

data class UiState(
    val tab: Tab = Tab.PLAYLISTS,
    val detailPlaylistId: String? = null,
    val detailMetaplayId: String? = null,
    /** Playlists body: false = normal list, true = MetaPlay list (survives tab switches). */
    val metaPlayOpen: Boolean = false,
)

/** What the player bar shows. */
data class NowPlaying(
    val title: String,
    val artist: String,
    val path: String,
)

data class QueueEntry(
    val path: String,
    val title: String,
    val artist: String,
    val trackKey: String,
)

/** A row pick paused for the "Reset all played already?" answer (S6). */
sealed interface PickAction {
    data class Playlist(val playlistId: String, val fromRowIndex: Int) : PickAction
    data class Library(val tracks: List<LocalTrack>, val index: Int) : PickAction
}

/** One fix-song-names case: original file + editable proposed name. */
data class FixNamesCase(
    val oldPath: String,
    val newPath: String,
    val currentName: String,
    val proposedName: String,
    /** Primary (first) tag artist — drives re-offer warnings for edits. */
    val primaryArtist: String = "",
)

/** Walk state for the fix-song-names mode (one case at a time). */
data class FixNamesSession(
    val cases: List<FixNamesCase>,
    val index: Int = 0,
    val renamedCount: Int = 0,
    val error: String? = null,
) {
    val current: FixNamesCase? get() = cases.getOrNull(index)
    val done: Boolean get() = index >= cases.size
}

/**
 * True when [pinPath] is not indexed yet under [have] (the index's file paths).
 * Pins are often stored in a different spelling than the index — e.g.
 * `/sdcard/Music/x` while the index holds the canonical
 * `/storage/emulated/0/Music/x` — so a raw-string check alone re-appended the
 * pin on every rematch and duplicated the library row (which crashed the
 * Library list's key uniqueness check).
 */
internal fun pinNeedsIndex(pinPath: String, have: Set<String>): Boolean {
    if (pinPath in have) return false
    val canonical = runCatching { java.io.File(pinPath).canonicalPath }.getOrDefault(pinPath)
    return canonical !in have
}

/**
 * True when [startPlaylist] should resume persisted progress instead of
 * starting the requested row. Only the playlist header's start passes
 * [fromRowTap] = false; an explicit row tap (even row 0) must always start
 * that exact row at position 0 — resuming saved progress silently loaded a
 * different track, paused, so tapping the first row looked like a dead tap
 * and playback-failure detection never fired.
 */
internal fun useSavedProgress(fromRowTap: Boolean, fromRowIndex: Int, hasSaved: Boolean): Boolean =
    !fromRowTap && fromRowIndex == 0 && hasSaved
