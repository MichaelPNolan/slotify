package com.slotify.app.state

import com.slotify.app.model.LocalTrack
import kotlin.random.Random

/**
 * Mean-profile id for **any non-playlist session** with dynamic balance
 * (Radio, MetaPlay, bare library window). Not Radio-specific — the on-disk
 * key stays `__radio__` so existing `loudness.json` profiles keep working.
 */
const val SESSION_LOUDNESS_ID = "__radio__"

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

/**
 * Pause after each loudness file so FFmpeg does not back-to-back hog CPU/disk
 * while playback prepare, UI, and lock-screen need the machine (user 2026-12-09).
 */
const val LOUDNESS_ANALYSE_GAP_MS = 200L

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
 * Pick up to [count] tracks for Radio Up Next in **O(count)** — partial
 * Fisher-Yates on indices, never `filter`+`shuffled()` the whole library
 * (2600 tracks made mode switches / Radio re-entry feel stuck).
 *
 * Skips [excludeKey] (`lib:…`), rows with a non-null mark, and any key in
 * [excludeKeys] (already queued / removed). Marks are **not** written here —
 * [AppCoordinator] marks played only when a track actually starts.
 */
fun pickUpNextTracks(
    pool: List<LocalTrack>,
    count: Int,
    excludeKey: String? = null,
    excludeKeys: Set<String> = emptySet(),
    random: Random = Random.Default,
): List<LocalTrack> {
    if (count <= 0 || pool.isEmpty()) return emptyList()
    val n = pool.size
    val idx = IntArray(n) { it }
    var size = n
    val out = ArrayList<LocalTrack>(minOf(count, n))
    var attempts = 0
    val maxAttempts = n * 3
    while (size > 0 && out.size < count && attempts < maxAttempts) {
        attempts++
        val i = random.nextInt(size)
        val t = pool[idx[i]]
        idx[i] = idx[size - 1]
        size--
        if (t.mark != null) continue
        val key = "lib:${t.filePath}"
        if (key == excludeKey || key in excludeKeys) continue
        out.add(t)
    }
    return out
}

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

/**
 * “3/10 ready” — pure status fragment for Up Next / volume row.
 * Empty window → “preparing Up Next…” (not “0/0 ready” — queue not built yet).
 */
fun radioProgressLabel(analysed: Int, window: Int): String {
    if (window <= 0) return "preparing Up Next…"
    val a = analysed.coerceIn(0, window)
    return "$a/$window ready"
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
