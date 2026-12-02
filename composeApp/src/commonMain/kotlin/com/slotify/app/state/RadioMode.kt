package com.slotify.app.state

/** Synthetic LoudnessStore playlist id for the Radio (library) loudness mean. */
const val RADIO_LOUDNESS_ID = "__radio__"

/** How many upcoming queue tracks to pre-analyse while Radio is playing. */
const val RADIO_LOOKAHEAD = 10

/**
 * Minimum tracks Up Next should hold ahead of the playhead when the source
 * has enough (playlist length or artist-session pool may be smaller).
 */
const val UP_NEXT_MIN_TRACKS = 10

/** Idle poll while the window is already full (job stays alive for Radio). */
const val RADIO_LOOKAHEAD_IDLE_MS = 2_000L

/** Backoff after a failed analyse/store write — one bad file must not stop the rest. */
const val RADIO_LOOKAHEAD_RETRY_MS = 3_000L

/** Watchdog tick: restart a dead/stalled Radio prep job. */
const val RADIO_WATCHDOG_MS = 5_000L

/**
 * Hard-skip a path after this many analyse failures in one Radio session
 * (the file is broken/unreadable; the window must keep moving).
 */
const val RADIO_MAX_PATH_FAILS = 3

/** No putTrack/progress for this long while claiming to analyse → treat as stuck. */
const val RADIO_STALL_MS = 90_000L

/**
 * First Radio start of a local day clears every library played key; later
 * restarts the same day keep the set so a full-library sweep is once daily.
 */
fun shouldResetRadioPlayed(lastDayKey: Long, todayDayKey: Long): Boolean =
    todayDayKey != lastDayKey

/**
 * Paths in the next [window] slots after [currentIndex] that still need
 * loudness analysis (order preserved, no duplicates).
 * [skip] holds paths that already failed too hard this session.
 */
fun radioLookaheadTodo(
    upcomingPaths: List<String>,
    window: Int,
    skip: Set<String> = emptySet(),
    alreadyAnalysed: (String) -> Boolean,
): List<String> {
    if (window <= 0) return emptyList()
    val seen = LinkedHashSet<String>()
    for (path in upcomingPaths) {
        if (seen.size >= window) break
        if (path.isEmpty() || path in seen) continue
        if (path in skip) continue
        if (alreadyAnalysed(path)) continue
        seen += path
    }
    return seen.toList()
}

/** Paths in the window that already have a loudness chip (progress numerator). */
fun radioWindowAnalysedCount(
    windowPaths: List<String>,
    isAnalysed: (String) -> Boolean,
): Int = windowPaths.count { isAnalysed(it) }

/** “3/10 ready” — pure status fragment for Up Next / volume row. */
fun radioProgressLabel(analysed: Int, window: Int): String {
    val a = analysed.coerceIn(0, window)
    return if (window <= 0) "0/0 ready" else "$a/$window ready"
}

/**
 * Record one failure for [path]. Returns true when the path has hit
 * [maxFails] and must be hard-skipped for the rest of this Radio session.
 */
fun radioNotePathFailure(
    fails: MutableMap<String, Int>,
    path: String,
    maxFails: Int = RADIO_MAX_PATH_FAILS,
): Boolean {
    val n = (fails[path] ?: 0) + 1
    fails[path] = n
    return n >= maxFails
}

/** True when the prep job looks stuck (claiming progress but none landed). */
fun radioIsStalled(lastProgressAtMs: Long, nowMs: Long, stallMs: Long = RADIO_STALL_MS): Boolean =
    lastProgressAtMs > 0L && nowMs - lastProgressAtMs >= stallMs

/** Mean of analysed LUFS values, or null when none yet. */
fun radioMeanLufs(lufsValues: Collection<Double>): Double? =
    lufsValues.takeIf { it.isNotEmpty() }?.average()

/** How a Library track row click behaves (playlist-style select vs play). */
enum class LibraryRowClick {
    /** Change which track is viewed/highlighted — do not touch playback. */
    VIEW_ONLY,
    /** Pause/resume the current row (non-Radio). */
    TOGGLE_CURRENT,
    /** Start playback immediately (non-Radio, no pending double-tap). */
    PLAY_NOW,
    /** Second tap in the window — end Radio and play the album as a queue. */
    ALBUM_DOUBLE,
}

/**
 * Library row click policy.
 *
 * Radio mode: first tap only views; a second tap on the same row within the
 * window ends Radio and plays that album like a playlist. Non-Radio keeps the
 * existing single-tap play / current-row toggle behaviour.
 */
fun libraryRowClickAction(
    radioMode: Boolean,
    isCurrent: Boolean,
    pendingSameRow: Boolean,
    hasNowPlaying: Boolean,
): LibraryRowClick = when {
    radioMode && pendingSameRow -> LibraryRowClick.ALBUM_DOUBLE
    radioMode -> LibraryRowClick.VIEW_ONLY
    isCurrent -> LibraryRowClick.TOGGLE_CURRENT
    hasNowPlaying -> LibraryRowClick.VIEW_ONLY
    else -> LibraryRowClick.PLAY_NOW
}
