package com.slotify.app.metadata.provider

import kotlin.test.Test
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
}
