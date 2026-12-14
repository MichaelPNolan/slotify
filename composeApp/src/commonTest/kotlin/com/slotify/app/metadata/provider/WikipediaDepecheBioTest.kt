package com.slotify.app.metadata.provider

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Live Wikipedia lead for Depeche Mode (REST summary extract).
 * Regression: bio search used to return nothing for a page that is clearly there.
 */
class WikipediaDepecheBioTest {

    private val depecheExtract =
        "Depeche Mode are an English electronic band formed in Basildon, Essex, in 1980. " +
            "Originally formed with the line-up of Dave Gahan, Martin Gore, Andy Fletcher " +
            "and Vince Clarke, the band has consisted of Gahan and Gore since Fletcher's death in 2022."

    @Test
    fun depecheModeLeadScoresAsMusic() {
        val score = musicRelevanceScore(
            title = "Depeche Mode",
            text = depecheExtract,
            query = "Depeche Mode",
        )
        assertTrue(isMusicPageScoreAcceptable(score), "score=$score")
        assertTrue(wikiTitleMatchesQueryPrimary("Depeche Mode", "Depeche Mode"))
    }

    @Test
    fun englishElectronicBandPhraseIsMusic() {
        val score = musicRelevanceScore(
            title = "Depeche Mode",
            text = "Depeche Mode are an English electronic band formed in Basildon, Essex, in 1980.",
            query = "Depeche Mode",
        )
        assertTrue(score >= 35.0, "lead should hit a music body marker, score=$score")
    }

    @Test
    fun discographyPageMustNotBeatBandBio() {
        val band = musicRelevanceScore("Depeche Mode", depecheExtract, "Depeche Mode")
        val discog = musicRelevanceScore(
            title = "Depeche Mode discography",
            text = "The discography of English electronic music band Depeche Mode…",
            query = "Depeche Mode",
        )
        assertTrue(band >= discog, "band=$band discography=$discog")
        assertTrue(wikiTitleMatchesQueryPrimary("Depeche Mode", "Depeche Mode"))
        assertTrue(!wikiTitleMatchesQueryPrimary("Depeche Mode discography", "Depeche Mode"))
    }
}
