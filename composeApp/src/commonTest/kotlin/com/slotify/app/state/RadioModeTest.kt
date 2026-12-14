package com.slotify.app.state

import com.slotify.app.loudness.LoudnessBar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadioModeTest {

    @Test
    fun firstStartOfDayClearsPlayed() {
        assertTrue(shouldResetRadioPlayed(lastDayKey = 0L, todayDayKey = 20261202L))
        assertTrue(shouldResetRadioPlayed(lastDayKey = 20261201L, todayDayKey = 20261202L))
    }

    @Test
    fun sameDayRestartDoesNotClearPlayed() {
        assertFalse(shouldResetRadioPlayed(lastDayKey = 20261202L, todayDayKey = 20261202L))
    }

    @Test
    fun lookaheadTakesNextUnanalysedInOrder() {
        val upcoming = listOf("a", "b", "c", "d")
        val analysed = setOf("b")
        val todo = radioLookaheadTodo(upcoming, window = 10) { it in analysed }
        assertEquals(listOf("a", "c", "d"), todo)
    }

    @Test
    fun lookaheadRespectsWindowAndSkipsAnalysed() {
        val upcoming = listOf("a", "b", "c", "d", "e")
        val todo = radioLookaheadTodo(upcoming, window = 2) { it == "a" }
        assertEquals(listOf("b", "c"), todo)
    }

    @Test
    fun lookaheadDropsDuplicatesAndEmpty() {
        val todo = radioLookaheadTodo(listOf("", "x", "x", "y"), window = 5) { false }
        assertEquals(listOf("x", "y"), todo)
    }

    @Test
    fun meanIsNullWhenNothingAnalysed() {
        assertNull(radioMeanLufs(emptyList()))
        assertEquals(-14.0, radioMeanLufs(listOf(-16.0, -12.0))!!, 1e-9)
    }

    @Test
    fun loudnessBarLabelIncludesRadioAndChip() {
        assertEquals(
            "Radio · Neutral",
            LoudnessBar(chip0_99 = 42, sessionLabel = "Radio").label,
        )
        assertEquals(
            "Boost +2.0 dB",
            LoudnessBar(boostDb = 2f, chip0_99 = 7).label,
        )
        assertEquals("Neutral", LoudnessBar().label)
    }

    @Test
    fun skipPathsLeaveTodoSoWindowKeepsMoving() {
        val upcoming = listOf("bad", "good", "worse")
        val skip = setOf("bad")
        val todo = radioLookaheadTodo(upcoming, window = 10, skip = skip) { false }
        assertEquals(listOf("good", "worse"), todo)
    }

    @Test
    fun progressLabelCountsAnalysedOverWindow() {
        assertEquals("3/10 ready", radioProgressLabel(3, 10))
        // Empty window = queue not built yet — not a “0/0 ready” dead end.
        assertEquals("preparing Up Next…", radioProgressLabel(0, 0))
        assertEquals("10/10 ready", radioProgressLabel(12, 10))
    }

    @Test
    fun pathFailureHardSkipsAfterMax() {
        val fails = mutableMapOf<String, Int>()
        assertFalse(radioNotePathFailure(fails, "a.mp3", maxFails = 3))
        assertFalse(radioNotePathFailure(fails, "a.mp3", maxFails = 3))
        assertTrue(radioNotePathFailure(fails, "a.mp3", maxFails = 3))
        assertEquals(3, fails["a.mp3"])
    }

    @Test
    fun stallOnlyWhenProgressIsOld() {
        assertFalse(radioIsStalled(lastProgressAtMs = 0L, nowMs = 100_000L, stallMs = 90_000L))
        assertFalse(radioIsStalled(lastProgressAtMs = 95_000L, nowMs = 100_000L, stallMs = 90_000L))
        assertTrue(radioIsStalled(lastProgressAtMs = 1_000L, nowMs = 100_000L, stallMs = 90_000L))
    }

    @Test
    fun upNextMinimumIsTenTracks() {
        assertEquals(10, UP_NEXT_MIN_TRACKS)
    }
}
