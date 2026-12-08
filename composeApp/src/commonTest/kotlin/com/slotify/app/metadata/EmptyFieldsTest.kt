package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmptyFieldsTest {

    @Test
    fun missingArtistDetectsPlaceholders() {
        assertTrue(isMissingArtistName(null))
        assertTrue(isMissingArtistName(""))
        assertTrue(isMissingArtistName("  "))
        assertTrue(isMissingArtistName("Unknown artist"))
        assertTrue(isMissingArtistName("unknown artist"))
        assertFalse(isMissingArtistName("Queen"))
    }

    @Test
    fun parseReleaseYearFromPartialDates() {
        assertEquals(1997, parseReleaseYear("1997"))
        assertEquals(1997, parseReleaseYear("1997-05-12"))
        assertEquals(2004, parseReleaseYear("2004-01"))
        assertNull(parseReleaseYear(null))
        assertNull(parseReleaseYear(""))
        assertNull(parseReleaseYear("abcd"))
        assertNull(parseReleaseYear("0999"))
    }

    @Test
    fun emptyMetaListsArtistFirstThenYearGenre() {
        val fields = missingEmptyFields(
            fileArtist = "Unknown artist",
            fileTitle = "Song",
            meta = null,
        )
        assertEquals(EmptyField.ARTIST, fields.first())
        assertTrue(EmptyField.YEAR in fields)
        assertTrue(EmptyField.GENRE in fields)
        // Title exists on the file — not listed as empty.
        assertFalse(EmptyField.TITLE in fields)
    }

    @Test
    fun realFileArtistSkipsArtistField() {
        val fields = missingEmptyFields(
            fileArtist = "Talking Heads",
            fileTitle = "Once in a Lifetime",
            meta = TrackMetadata(trackKey = "k", title = "Once in a Lifetime"),
        )
        assertFalse(EmptyField.ARTIST in fields)
        assertTrue(EmptyField.YEAR in fields)
        assertTrue(EmptyField.GENRE in fields)
    }

    @Test
    fun completeMetaHasNoEmptyFields() {
        val meta = TrackMetadata(
            trackKey = "k",
            title = "T",
            artist = "A",
            album = "Al",
            year = 1981,
            genres = listOf("rock"),
            lyrics = "la",
            artworkUrl = "http://x/a.jpg",
        )
        assertEquals(
            emptyList(),
            missingEmptyFields(fileArtist = "A", fileTitle = "T", meta = meta),
        )
    }

    @Test
    fun formatEmptyFieldsLowercasesNames() {
        assertEquals(
            "artist, year, genre",
            formatEmptyFields(listOf(EmptyField.ARTIST, EmptyField.YEAR, EmptyField.GENRE)),
        )
    }
}
