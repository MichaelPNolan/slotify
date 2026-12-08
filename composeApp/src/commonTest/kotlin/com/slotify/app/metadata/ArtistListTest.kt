package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtistListTest {

    @Test
    fun splitsSemicolonAndComma() {
        assertEquals(listOf("Alice", "Bob"), parseArtistList("Alice; Bob"))
        assertEquals(listOf("Alice", "Bob"), parseArtistList("Alice, Bob"))
    }

    @Test
    fun slashAndBackslashSplitArtists() {
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main / Guest"))
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main \\ Guest"))
        assertEquals(listOf("Alice", "Bob", "Cara"), parseArtistList("Alice/Bob; Cara"))
        // Short–short slash act stays one credit (filename sanitize → AC_DC).
        assertEquals(listOf("AC/DC"), parseArtistList("AC/DC"))
        assertEquals("AC/DC", primaryArtistNameForTest("AC/DC"))
    }

    private fun primaryArtistNameForTest(raw: String): String =
        parseArtistList(raw).firstOrNull() ?: raw.trim()

    @Test
    fun generationalSuffixStaysWithPreviousNameNotItsOwnArtist() {
        // “Jr.” must not become a list entry — fold in, drop the comma.
        assertEquals(listOf("Harry Connick Jr."), parseArtistList("Harry Connick, Jr."))
        assertEquals(listOf("Harry Connick Jr."), parseArtistList("Harry Connick Jr."))
        assertEquals(listOf("John Smith Sr."), parseArtistList("John Smith, Sr."))
        // Real 3-letter names still split (Bob is not a suffix).
        assertEquals(listOf("Alice", "Bob"), parseArtistList("Alice, Bob"))
        // Leading suffix with nothing to attach to is dropped, not “Jr.” alone.
        assertTrue(parseArtistList("Jr.").isEmpty())
        // Suffix fold applies to an already-split list too.
        assertEquals(listOf("Harry Connick Jr."), artistListOf(listOf("Harry Connick", "Jr."), null))
    }

    @Test
    fun ampersandIsPartOfDuoNameNotASeparator() {
        // Surname duo acts — & is the act name (user case: Essential Brooks & Dunn).
        assertEquals(listOf("Brooks & Dunn"), parseArtistList("Brooks & Dunn"))
        assertEquals(listOf("Simon & Garfunkel"), parseArtistList("Simon & Garfunkel"))
        assertEquals(listOf("Hall & Oates"), parseArtistList("Hall & Oates"))
        // Separate artists still use ; or ,
        assertEquals(listOf("Buddy Guy", "Bonnie Raitt"), parseArtistList("Buddy Guy; Bonnie Raitt"))
        assertEquals(listOf("Buddy Guy", "Bonnie Raitt"), parseArtistList("Buddy Guy, Bonnie Raitt"))
    }

    @Test
    fun splitsFeatAndBracketedCredits() {
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main feat. Guest"))
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main (feat. Guest)"))
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main [Featuring Guest]"))
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main Feat: Guest"))
        assertEquals(listOf("Main", "Guest"), parseArtistList("Main featuring Guest"))
    }

    @Test
    fun dropsFriendsTokensAndSuffixes() {
        assertEquals(listOf("John"), parseArtistList("John and Friends"))
        assertEquals(listOf("John", "Paul"), parseArtistList("John; friends; Paul"))
        assertEquals(listOf("John"), parseArtistList("John, friends"))
        assertTrue(parseArtistList("Friends").isEmpty())
        assertTrue(parseArtistList("friends").isEmpty())
        assertTrue(parseArtistList("and friends").isEmpty())
    }

    @Test
    fun artistListOfPrefersParsedListOverDisplayString() {
        assertEquals(listOf("A", "B"), artistListOf(listOf("A", "B"), "ignored; string"))
        assertEquals(listOf("A", "B"), artistListOf(emptyList(), "A; B"))
        assertEquals(listOf("John"), artistListOf(null, "John and Friends"))
        assertEquals(listOf("Brooks & Dunn"), artistListOf(null, "Brooks & Dunn"))
    }

    @Test
    fun joinUsesSemicolonSeparator() {
        assertEquals("Alice; Bob", joinArtistList(listOf("Alice", "Bob")))
        assertEquals("", joinArtistList(emptyList()))
        assertEquals("Brooks & Dunn", joinArtistList(listOf("Brooks & Dunn")))
    }

    @Test
    fun panelOpenParseMarksMultiArtistOnce() {
        val legacy = TrackMetadata(trackKey = "k", artist = "Alice; Bob")
        val parsed = assertNotNull(legacy.parsedForArtistList())
        assertEquals(listOf("Alice", "Bob"), parsed.artists)
        assertTrue(parsed.multiArtist)
        assertEquals("Alice; Bob", parsed.artist)
        // Second open: already parsed → no write.
        assertNull(parsed.parsedForArtistList())
    }

    @Test
    fun panelOpenParseDuoAmpersandStaysSingleCredit() {
        val duo = TrackMetadata(trackKey = "k", artist = "Brooks & Dunn")
        val parsed = assertNotNull(duo.parsedForArtistList())
        assertEquals(listOf("Brooks & Dunn"), parsed.artists)
        assertFalse(parsed.multiArtist)
        assertEquals("Brooks & Dunn", parsed.artist)
    }

    @Test
    fun panelOpenParseSingleArtistClearsMultiFlag() {
        val single = TrackMetadata(trackKey = "k", artist = "Solo", multiArtist = true, artists = listOf("Solo"))
        val fixed = assertNotNull(single.parsedForArtistList())
        assertFalse(fixed.multiArtist)
        assertEquals(listOf("Solo"), fixed.artists)
    }

    @Test
    fun alreadySplitDuoSurnamesRequireManualEditNotAutoMerge() {
        // Prior bad split stays until the user edits the display artist.
        val broken = TrackMetadata(
            trackKey = "k",
            artist = "Brooks; Dunn",
            artists = listOf("Brooks", "Dunn"),
            multiArtist = true,
        )
        assertNull(broken.parsedForArtistList(), "list already present — no silent re-merge")
        val fixed = broken.withArtistField("Brooks & Dunn")
        assertEquals(listOf("Brooks & Dunn"), fixed.artists)
        assertFalse(fixed.multiArtist)
    }
}
