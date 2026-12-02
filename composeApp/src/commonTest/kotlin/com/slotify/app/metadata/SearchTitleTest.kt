package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

class SearchTitleTest {

    @Test
    fun stripsRemasterSuffixes() {
        assertEquals("Smoke On The Water", searchTitle("Smoke On The Water - 2024 Remaster"))
        assertEquals("Child in Time", searchTitle("Child in Time - 1995 Remaster"))
        assertEquals("Highway Star", searchTitle("Highway Star - Remastered 2012"))
        assertEquals("Hush", searchTitle("Hush - 1998 Remaster"))
        assertEquals("Black Night", searchTitle("Black Night (1995 Remaster)"))
    }

    @Test
    fun stripsVersionSuffixes() {
        assertEquals(
            "Soldier Of Fortune",
            searchTitle("Soldier Of Fortune - Quadrophonic version"),
        )
        assertEquals("Lazy", searchTitle("Lazy - Album version"))
    }

    @Test
    fun keepsCleanTitles() {
        assertEquals("Wasted Sunsets", searchTitle("Wasted Sunsets"))
        assertEquals("Perfect Strangers", searchTitle("Perfect Strangers"))
        assertEquals("Throw My Bones", searchTitle("  Throw My Bones  "))
    }

    @Test
    fun stripsOfficialAudioNoise() {
        assertEquals("Song Title", searchTitle("Song Title (Official Audio)"))
        assertEquals("Song Title", searchTitle("Song Title (Official)"))
        assertEquals("Song Title", searchTitle("Song Title (Audio)"))
        assertEquals("Song Title", searchTitle("Song Title [Official Audio]"))
        assertEquals("Song Title", searchTitle("Song Title [Official]"))
    }

    @Test
    fun doesNotStripUnbracketedOfficialWords() {
        // Legitimate title words — no ()/[] → leave alone.
        assertEquals("Official Audio", searchTitle("Official Audio"))
        assertEquals("Song Title - Official Audio", searchTitle("Song Title - Official Audio"))
        assertEquals(
            "The Official Story",
            stripOfficialNoise("The Official Story"),
        )
        assertEquals(
            "Audio Test",
            stripOfficialNoise("Audio Test"),
        )
    }

    @Test
    fun stripOfficialNoiseKeepsRemasterWording() {
        assertEquals(
            "Black Night (1995 Remaster)",
            stripOfficialNoise("Black Night (1995 Remaster) (Official Audio)"),
        )
        assertEquals("Song Title", stripOfficialNoise("Song Title (Official)"))
        assertEquals("Song Title", stripOfficialNoise("Song Title (Audio)"))
        assertEquals("Wasted Sunsets", stripOfficialNoise("Wasted Sunsets"))
    }

    @Test
    fun searchTitleStripsOfficialThenRemaster() {
        assertEquals(
            "Smoke On The Water",
            searchTitle("Smoke On The Water (Official Audio) - 2024 Remaster"),
        )
    }

    @Test
    fun selfTitledAlbumUsesArtistForArtQuery() {
        // Detection
        kotlin.test.assertTrue(isSelfTitledAlbumName("Self Titled"))
        kotlin.test.assertTrue(isSelfTitledAlbumName("Self-Titled"))
        kotlin.test.assertTrue(isSelfTitledAlbumName("  self titled  "))
        kotlin.test.assertTrue(isSelfTitledAlbumName("(Self Titled)"))
        kotlin.test.assertFalse(isSelfTitledAlbumName("Greatest Hits"))
        kotlin.test.assertFalse(isSelfTitledAlbumName(null))

        // Query title
        assertEquals("Queen", albumArtQueryTitle("Self Titled", "Queen"))
        assertEquals("Queen", albumArtQueryTitle("Self-Titled", "  Queen  "))
        assertEquals("A Night at the Opera", albumArtQueryTitle("A Night at the Opera", "Queen"))
        // Empty artist falls back to cleaning the album string
        assertEquals("Self Titled", albumArtQueryTitle("Self Titled", ""))
    }
}
