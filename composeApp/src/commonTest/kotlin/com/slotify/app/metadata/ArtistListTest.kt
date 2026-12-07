package com.slotify.app.metadata

import com.slotify.app.data.TrackMetadata
import com.slotify.app.data.parsedForArtistList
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
        assertEquals(listOf("Alice", "Bob"), parseArtistList("Alice & Bob"))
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
    }

    @Test
    fun joinUsesSemicolonSeparator() {
        assertEquals("Alice; Bob", joinArtistList(listOf("Alice", "Bob")))
        assertEquals("", joinArtistList(emptyList()))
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
    fun panelOpenParseSingleArtistClearsMultiFlag() {
        val single = TrackMetadata(trackKey = "k", artist = "Solo", multiArtist = true, artists = listOf("Solo"))
        val fixed = assertNotNull(single.parsedForArtistList())
        assertFalse(fixed.multiArtist)
        assertEquals(listOf("Solo"), fixed.artists)
    }
}
