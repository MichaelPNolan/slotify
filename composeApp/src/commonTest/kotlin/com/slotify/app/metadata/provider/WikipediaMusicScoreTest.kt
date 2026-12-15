package com.slotify.app.metadata.provider

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WikipediaMusicScoreTest {

    @Test
    fun cakeBandOutranksDessert() {
        val dessert = musicRelevanceScore(
            title = "Cake",
            text = "Cake is a baker's confectionery made by combining flour with a liquid…",
            query = "Cake",
        )
        val band = musicRelevanceScore(
            title = "Cake (band)",
            text = "Cake is an American rock band from Sacramento, California…",
            query = "Cake",
        )
        assertTrue(band > dessert, "band=$band dessert=$dessert")
        assertTrue(isMusicPageScoreAcceptable(band))
        assertFalse(isMusicPageScoreAcceptable(dessert))
    }

    @Test
    fun jillScottSingerOutranksFootballer() {
        val footballer = musicRelevanceScore(
            title = "Jill Scott (footballer)",
            text = "Jill Louise Scott is an English former professional footballer who played as a midfielder…",
            query = "Jill Scott",
        )
        val singer = musicRelevanceScore(
            title = "Jill Scott (singer)",
            text = "Jill Heather Scott is an American singer-songwriter, poet and actress…",
            query = "Jill Scott",
        )
        assertTrue(singer > footballer, "singer=$singer footballer=$footballer")
        assertTrue(isMusicPageScoreAcceptable(singer))
        assertFalse(isMusicPageScoreAcceptable(footballer))
    }

    @Test
    fun plainMusicianTitleWithoutParentheticalStillScores() {
        val score = musicRelevanceScore(
            title = "Daft Punk",
            text = "Daft Punk are a French electronic music duo…",
            query = "Daft Punk",
        )
        assertTrue(isMusicPageScoreAcceptable(score), "score=$score")
    }

    @Test
    fun shortExactNameBeatsLongerNameContainingQuery() {
        // Query “Bush”: the band article (primary name Bush) must outrank Kate Bush.
        val kate = musicRelevanceScore(
            title = "Kate Bush",
            text = "Kate Bush is an English singer, songwriter and musician…",
            query = "Bush",
        )
        val band = musicRelevanceScore(
            title = "Bush (British band)",
            text = "Bush are a British rock band formed in London…",
            query = "Bush",
        )
        assertTrue(band > kate, "band=$band kate=$kate")
        assertTrue(wikiTitleMatchesQueryPrimary("Bush (British band)", "Bush"))
        assertTrue(wikiTitleMatchesQueryPrimary("Bush", "Bush"))
        assertFalse(wikiTitleMatchesQueryPrimary("Kate Bush", "Bush"))
        assertFalse(wikiTitleMatchesQueryPrimary("Catherine Bush", "Bush"))
    }

    // ── Review fixes (word-boundary + title normalize) ──────────────────

    @Test
    fun shortMarkersUseWordBoundaries() {
        // “popular” must not count as “pop”; “adjust” must not count as “dj”.
        val popular = musicRelevanceScore(
            title = "Popular culture",
            text = "Popular culture is widely shared…",
            query = "Pop",
        )
        val popBand = musicRelevanceScore(
            title = "Pop (band)",
            text = "Pop is a pop band…",
            query = "Pop",
        )
        assertTrue(popBand > popular, "popBand=$popBand popular=$popular")

        val adjust = musicRelevanceScore(
            title = "Adjust (tool)",
            text = "A tool to adjust screws…",
            query = "DJ",
        )
        val dj = musicRelevanceScore(
            title = "DJ Khaled",
            text = "DJ Khaled is an American disc jockey…",
            query = "DJ",
        )
        assertTrue(dj > adjust, "dj=$dj adjust=$adjust")
    }

    @Test
    fun primaryTitleMatchesFoldDiacriticsAndSeparators() {
        assertTrue(wikiTitleMatchesQueryPrimary("Beyoncé", "Beyonce"))
        assertTrue(wikiTitleMatchesQueryPrimary("Beyoncé (singer)", "Beyonce"))
        assertTrue(wikiTitleMatchesQueryPrimary("AC/DC: The Album", "AC/DC"))
        assertTrue(wikiTitleMatchesQueryPrimary("Prince – The Hits", "Prince"))
        assertFalse(wikiTitleMatchesQueryPrimary("Kate Bush", "Bush"))
    }

    @Test
    fun normalizePhotoFileTitleStripsThumbPrefix() {
        assertEquals(
            "depeche_mode_in_portland_nov_2023.jpg",
            normalizeWikiPhotoFileTitle("330px-Depeche_Mode_in_Portland_Nov_2023.jpg"),
        )
        assertEquals(
            "artist photo.jpg",
            normalizeWikiPhotoFileTitle(java.net.URLEncoder.encode("Artist Photo.jpg", "UTF-8")
                .replace("+", "%20")),
        )
    }

}
