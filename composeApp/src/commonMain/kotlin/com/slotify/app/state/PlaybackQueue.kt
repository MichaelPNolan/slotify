package com.slotify.app.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the live Up Next queue, play-log cursor, and the published [QueueView].
 *
 * Extracted from AppCoordinator so queue mutations are concentrated in one place
 * (T2.1 progressive extraction). Orchestration (advance / playAt / top-up)
 * stays on AppCoordinator and reads/writes these fields; this type does not know
 * about the player, library, or playlists.
 *
 * Threading: plain vars are mutated only from AppCoordinator’s playback coroutines
 * (same confinement as before the split); [view] is the thread-safe snapshot.
 */
class PlaybackQueue {

    var items: List<QueueEntry> = emptyList()
    var index: Int = -1

    /** Played-track history (live plays only) — backs previous() as playFromLog. */
    var log: List<QueueEntry> = emptyList()

    /** Non-null while browsing/playing the log; the live queue stays frozen. */
    var logPos: Int? = null

    /** TrackKeys the user removed from Up Next — top-ups must not re-add them. */
    var removedKeys: Set<String> = emptySet()

    private val _view = MutableStateFlow(QueueView())
    /** Snapshot for the Up Next sheet (queue order + playing index). */
    val view: StateFlow<QueueView> = _view.asStateFlow()

    private val _previousDisabled = MutableStateFlow(false)
    /** True at the oldest play-log entry — previous() has nowhere to go. */
    val previousDisabled: StateFlow<Boolean> = _previousDisabled.asStateFlow()

    fun current(): QueueEntry? =
        if (logPos != null) log.getOrNull(logPos ?: -1) else items.getOrNull(index)

    fun liveCurrent(): QueueEntry? = items.getOrNull(index)

    fun isEmpty(): Boolean = items.isEmpty()

    fun inLiveRange(i: Int): Boolean = i in items.indices

    /** Publish [view] / [previousDisabled] from the current vars. */
    fun publish() {
        val pos = logPos
        _previousDisabled.value = pos == 0
        _view.value = QueueView(
            items = items,
            currentIndex = index,
            playing = if (pos != null) log.getOrNull(pos) else items.getOrNull(index),
            logAhead = if (pos != null) {
                log.withIndex().filter { it.index > pos }
            } else {
                emptyList()
            },
        )
    }

    /**
     * Drop an upcoming queue entry — never the one currently playing.
     * Returns true when the queue changed (caller kicks top-up / lookahead).
     */
    fun removeAt(i: Int): Boolean {
        if (i !in items.indices || i == index) return false
        removedKeys = removedKeys + items[i].trackKey
        items = items.toMutableList().also { it.removeAt(i) }
        if (i < index) index--
        publish()
        return true
    }

    /** Reorder; the playing item keeps its slot. Returns true when changed. */
    fun move(from: Int, to: Int): Boolean {
        if (from !in items.indices || to !in items.indices) return false
        if (from == index || to == index) return false
        val currentKey = items.getOrNull(index)?.trackKey
        val moved = moveEntry(items, from, to)
        if (moved === items) return false
        items = moved
        index = currentKey?.let { k -> moved.indexOfFirst { it.trackKey == k } } ?: index
        publish()
        return true
    }

    /** Fresh session: clear queue + removals (playlist / library restart). */
    fun resetSession() {
        removedKeys = emptySet()
        items = emptyList()
        index = -1
        logPos = null
        publish()
    }

    /** Append entries at the end (top-up / artist session). */
    fun append(entries: List<QueueEntry>) {
        if (entries.isEmpty()) return
        items = items + entries
        publish()
    }

    fun replace(entries: List<QueueEntry>, newIndex: Int) {
        items = entries
        index = newIndex.coerceIn(0, entries.lastIndex.coerceAtLeast(-1))
        if (entries.isEmpty()) index = -1
        publish()
    }

    /** Remove every entry for [path] (file healed / quarantined). Keeps current key stable. */
    fun removeAllMatching(path: String, samePath: (String, String) -> Boolean): Boolean {
        if (items.isEmpty()) return false
        val currentKey = items.getOrNull(index)?.trackKey
        val removingCurrent = index in items.indices && samePath(items[index].path, path)
        val next = items.filterNot { samePath(it.path, path) }
        if (next.size == items.size) return false
        items = next
        index = when {
            items.isEmpty() -> -1
            removingCurrent -> index.coerceIn(0, items.lastIndex)
            currentKey != null -> items.indexOfFirst { it.trackKey == currentKey }
                .takeIf { it >= 0 } ?: index.coerceIn(0, items.lastIndex)
            else -> index.coerceIn(0, items.lastIndex)
        }
        publish()
        return true
    }
}
