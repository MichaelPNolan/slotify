package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NormalizeTest {

    @Test
    fun titleStripsOfficialNoiseOnly() {
        assertEquals("Song Title", normalizeTitle("Song Title (Official Audio)"))
        assertEquals("Song Title", normalizeTitle("  Song Title  "))
        assertEquals("", normalizeTitle(null))
        // Remaster wording kept on the display/store path.
        assertEquals(
            "Black Night (1995 Remaster)",
            normalizeTitle("Black Night (1995 Remaster)"),
        )
    }

    @Test
    fun artistJoinsMultiWithSemicolon() {
        assertEquals("A; B", normalizeArtist("A", "B"))
        assertEquals("Queen", normalizeArtist("Queen"))
        assertEquals("A; B", normalizeArtistList(listOf("A", "", "B", null)))
        assertEquals("", normalizeArtist("Unknown artist", null, "  "))
    }

    @Test
    fun artistDropsUnknownPlaceholders() {
        assertEquals("Bird", normalizeArtist("Unknown artist", "Bird"))
        assertEquals("Bird", normalizeArtistList(listOf("Unknown", "Bird")))
    }

    @Test
    fun yearPrefersReleaseDateThenHintThenDisambiguation() {
        assertEquals(1997, normalizeYear(releaseDate = "1997-05-12"))
        assertEquals(1995, normalizeYear(yearHint = 1995))
        assertEquals(1995, normalizeYear(disambiguation = "เพลงเก่า (1995) [Bird]"))
        assertEquals(1990, normalizeYear(suggestionYears = listOf(1988, 1990)))
        assertNull(normalizeYear())
    }

    @Test
    fun yearOriginOverReissueWhenReleaseDatePresent() {
        // Provider release date (origin) wins over a later suggestion year.
        assertEquals(1972, normalizeYear(releaseDate = "1972", suggestionYears = listOf(2004)))
    }

    @Test
    fun genresNormalizeCaseAliasesAndSort() {
        assertEquals(
            listOf("hip hop", "rock"),
            normalizeGenres(listOf("Rock", "Hip-Hop", "rock", "", "unknown", null)),
        )
        assertEquals(listOf("electronic"), normalizeGenres(listOf("Electronica")))
        assertTrue(normalizeGenres(emptyList()).isEmpty())
    }

    @Test
    fun albumTrimsIsrcUppercases() {
        assertEquals("  Album  ".trim(), normalizeAlbum("  Album  "))
        assertEquals("GBUM71505078", normalizeIsrc("gbum71505078"))
        assertEquals("", normalizeIsrc(null))
    }

    @Test
    fun fieldsBundleAppliesAllRules() {
        val f = normalizeFields(
            title = "Song (Official)",
            artists = listOf("A", "B"),
            album = " Album ",
            isrc = "abc-123",
            genres = listOf("Pop"),
            releaseDate = "2001-01-01",
        )
        assertEquals("Song", f.title)
        assertEquals("A; B", f.artist)
        assertEquals("Album", f.album)
        assertEquals("ABC-123", f.isrc)
        assertEquals(listOf("pop"), f.genres)
        assertEquals(2001, f.year)
    }
}
