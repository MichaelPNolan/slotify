package com.slotify.app.state

import com.slotify.app.model.LocalTrack
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PickUpNextTracksTest {

    private fun track(path: String, mark: com.slotify.app.model.RowMark? = null): LocalTrack =
        LocalTrack(filePath = path, title = path, artist = "A", mark = mark)

    @Test
    fun picksCountWithoutTouchingWholeShuffleSemantics() {
        val pool = (0 until 2600).map { track("/m/$it.mp3") }
        val picks = pickUpNextTracks(pool, count = 10, excludeKey = "lib:/m/0.mp3", random = Random(1))
        assertEquals(10, picks.size)
        assertTrue(picks.none { it.filePath == "/m/0.mp3" })
        assertEquals(picks.size, picks.distinctBy { it.filePath }.size)
    }

    @Test
    fun skipsMarkedAndExcludedKeys() {
        val pool = listOf(
            track("/m/a.mp3"),
            track("/m/b.mp3", mark = com.slotify.app.model.RowMark.SKIP),
            track("/m/c.mp3"),
            track("/m/d.mp3"),
        )
        val picks = pickUpNextTracks(
            pool,
            count = 10,
            excludeKey = "lib:/m/a.mp3",
            excludeKeys = setOf("lib:/m/d.mp3"),
            random = Random(2),
        )
        assertEquals(listOf("/m/c.mp3"), picks.map { it.filePath })
    }

    @Test
    fun emptyPoolOrZeroCount() {
        assertTrue(pickUpNextTracks(emptyList(), 5).isEmpty())
        assertTrue(pickUpNextTracks(listOf(track("/m/a.mp3")), 0).isEmpty())
    }
}
