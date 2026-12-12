package com.slotify.app.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackQueueTest {

    private fun entry(key: String) = QueueEntry(
        path = "/m/$key.opus",
        title = key,
        artist = "a",
        trackKey = key,
    )

    private fun filled(): PlaybackQueue = PlaybackQueue().apply {
        items = listOf(entry("t0"), entry("t1"), entry("t2"))
        index = 1
        publish()
    }

    @Test
    fun removeAtDropsNonPlayingAndShiftsIndex() {
        val q = filled()
        assertTrue(q.removeAt(0))
        assertEquals(listOf("t1", "t2"), q.items.map { it.trackKey })
        assertEquals(0, q.index)
        assertTrue("t0" in q.removedKeys)
        // Playing track t1 shifted with the list — now at index 0.
        assertEquals(0, q.view.value.currentIndex)
    }

    @Test
    fun removeAtRefusesPlayingIndex() {
        val q = filled()
        assertFalse(q.removeAt(1))
        assertEquals(3, q.items.size)
    }

    @Test
    fun moveKeepsPlayingSlotOnSameKey() {
        val q = filled()
        assertTrue(q.move(0, 2))
        assertEquals(listOf("t1", "t2", "t0"), q.items.map { it.trackKey })
        // t1 was playing (index 1) — after move it should still be t1
        assertEquals("t1", q.items[q.index].trackKey)
    }

    @Test
    fun moveNoOpOntoPlayingIndex() {
        val q = filled()
        assertFalse(q.move(1, 0))
        assertFalse(q.move(2, 1))
    }

    @Test
    fun publishReflectsLogCursor() {
        val q = filled()
        q.log = listOf(entry("old0"), entry("old1"), entry("old2"))
        q.logPos = 1
        q.publish()
        assertEquals("old1", q.view.value.playing?.trackKey)
        assertEquals(listOf(2), q.view.value.logAhead.map { it.index })
        assertFalse(q.previousDisabled.value)
        q.logPos = 0
        q.publish()
        assertTrue(q.previousDisabled.value)
    }

    @Test
    fun removeAllMatchingClearsCurrentAndRepublishes() {
        val q = filled()
        val changed = q.removeAllMatching("/m/t1.opus") { a, b -> a == b }
        assertTrue(changed)
        assertEquals(listOf("t0", "t2"), q.items.map { it.trackKey })
        assertEquals(1, q.index) // coerced into range
        assertEquals("t2", q.items[q.index].trackKey)
    }

    @Test
    fun removeAllMatchingNoOpWhenAbsent() {
        val q = filled()
        assertFalse(q.removeAllMatching("/m/nope.opus") { a, b -> a == b })
        assertEquals(3, q.items.size)
    }

    @Test
    fun resetSessionClearsRemovalsAndPublishesEmpty() {
        val q = filled()
        q.removeAt(0)
        q.resetSession()
        assertTrue(q.items.isEmpty())
        assertEquals(-1, q.index)
        assertTrue(q.removedKeys.isEmpty())
        assertNull(q.view.value.playing)
    }
}
