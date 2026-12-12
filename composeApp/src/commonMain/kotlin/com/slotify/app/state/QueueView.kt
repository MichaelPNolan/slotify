package com.slotify.app.state

/**
 * Read-only snapshot for the Up Next sheet.
 *
 * [playing] is what is actually playing — the queue row when live, or the
 * log row while browsing history. [logAhead] holds play-log entries after the
 * playing one (in play order; the last is the end-of-log marker, drawn red).
 * [items]/[currentIndex] keep describing the live queue, frozen while the log
 * is browsed.
 */
data class QueueView(
    val items: List<QueueEntry> = emptyList(),
    val currentIndex: Int = -1,
    val playing: QueueEntry? = null,
    val logAhead: List<IndexedValue<QueueEntry>> = emptyList(),
) {
    val upcoming: List<IndexedValue<QueueEntry>>
        get() = items.withIndex().filter { it.index > currentIndex }
}

/** Pure reorder used by [AppCoordinator.moveQueueItem] — [from] and [to] are indices. */
fun <T> moveEntry(items: List<T>, from: Int, to: Int): List<T> {
    if (from !in items.indices || to !in items.indices || from == to) return items
    return items.toMutableList().apply { add(to, removeAt(from)) }
}
