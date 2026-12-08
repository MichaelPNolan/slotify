package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncedLyricsTest {

    @Test
    fun parsesCentisecondStamps() {
        val lines = parseSyncedLyrics(
            """
            [00:12.34] First line
            [00:15.60] Second line
            """.trimIndent(),
        )
        assertEquals(2, lines.size)
        assertEquals(12_340L, lines[0].startMs)
        assertEquals("First line", lines[0].text)
        assertEquals(15_600L, lines[1].startMs)
    }

    @Test
    fun parsesSecondOnlyAndColonFraction() {
        val lines = parseSyncedLyrics("[00:05] plain\n[01:02:50] colon")
        assertEquals(2, lines.size)
        assertEquals(5_000L, lines[0].startMs)
        assertEquals(62_500L, lines[1].startMs)
        assertEquals("colon", lines[1].text)
    }

    @Test
    fun plainLyricsProduceNoDisplayLines() {
        assertTrue(parseSyncedLyrics("Just words\non lines").isEmpty())
        assertTrue(parseSyncedLyrics(null).isEmpty())
        assertTrue(parseSyncedLyrics("").isEmpty())
    }

    @Test
    fun currentLineTracksPosition() {
        val lines = parseSyncedLyrics(
            """
            [00:10.00] A
            [00:20.00] B
            [00:30.00] C
            """.trimIndent(),
        )
        assertNull(currentLyricLine(lines, 0L))
        assertNull(currentLyricLine(lines, 9_999L))
        assertEquals("A", currentLyricLine(lines, 10_000L))
        assertEquals("A", currentLyricLine(lines, 19_999L))
        assertEquals("B", currentLyricLine(lines, 20_000L))
        assertEquals("C", currentLyricLine(lines, 99_000L))
    }

    @Test
    fun blankStampErasesPreviousLyric() {
        val lines = parseSyncedLyrics(
            """
            [00:10.00] A
            [00:20.00]
            [00:40.00] B
            """.trimIndent(),
        )
        assertEquals(3, lines.size)
        assertEquals("", lines[1].text)
        assertEquals("A", currentLyricLine(lines, 15_000L))
        // Seek into the instrumental gap — previous lyric must not stick.
        assertNull(currentLyricLine(lines, 25_000L))
        assertNull(currentLyricLine(lines, 39_999L))
        assertEquals("B", currentLyricLine(lines, 40_000L))
    }

    @Test
    fun stampWithOnlySpacesTreatedAsBlank() {
        val lines = parseSyncedLyrics("[00:01.00] hi\n[00:02.00]   ")
        assertEquals(2, lines.size)
        assertEquals("", lines[1].text)
        assertNull(currentLyricLine(lines, 3_000L))
    }
}
