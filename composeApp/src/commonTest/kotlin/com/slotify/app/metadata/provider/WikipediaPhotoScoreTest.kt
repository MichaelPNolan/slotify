package com.slotify.app.metadata.provider

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WikipediaPhotoScoreTest {

    @Test
    fun rejectsGraphicAndUtilityTitles() {
        assertTrue(isRejectedWikiPhotoTitle("File:Alanis_Morissette_signature.svg"))
        assertTrue(isRejectedWikiPhotoTitle("File:Commons-logo.svg"))
        assertTrue(isRejectedWikiPhotoTitle("File:Gnome-mime-sound-openclipart.svg"))
        assertTrue(isRejectedWikiPhotoTitle("File:Question_book.svg"))
        assertTrue(isRejectedWikiPhotoTitle("File:Blank_map_of_World.svg"))
        assertFalse(isRejectedWikiPhotoTitle("File:Glasto_2025_(46)_-_Alanis_Morissette_(cropped).jpg"))
        assertFalse(isRejectedWikiPhotoTitle("File:AlanisMorissette.01.jpg"))
    }

    @Test
    fun artistNameInFilenameBeatsGenericLead() {
        val named = WikiPhotoCandidate(
            url = "https://upload.wikimedia.org/wikipedia/commons/5/50/Glasto_2025_Alanis_Morissette.jpg",
            fileTitle = "File:Glasto_2025_Alanis_Morissette.jpg",
            lead = false,
            width = 1039,
            height = 1380,
            source = "commons",
        )
        val genericLead = WikiPhotoCandidate(
            url = "https://upload.wikimedia.org/wikipedia/commons/a/aa/Stage_banner.jpg",
            fileTitle = "File:Stage_banner.jpg",
            lead = true,
            width = 1200,
            height = 600,
            source = "media",
        )
        val artist = "Alanis Morissette"
        assertTrue(
            scoreWikiPhoto(named, artist) > scoreWikiPhoto(genericLead, artist),
            "named=${scoreWikiPhoto(named, artist)} lead=${scoreWikiPhoto(genericLead, artist)}",
        )
    }

    @Test
    fun portraitOutranksLandscapeWhenEqualOtherwise() {
        val base = WikiPhotoCandidate(
            url = "https://example.org/x.jpg",
            fileTitle = "File:X.jpg",
            source = "media",
        )
        val portrait = base.copy(width = 800, height = 1000)
        val landscape = base.copy(width = 1000, height = 600)
        assertTrue(
            scoreWikiPhoto(portrait, "Nobody") > scoreWikiPhoto(landscape, "Nobody"),
        )
    }

    @Test
    fun rejectedTitleScoresNegativeInfinity() {
        val logo = WikiPhotoCandidate(
            url = "https://example.org/logo.png",
            fileTitle = "File:Band_logo.png",
            lead = true,
            source = "summary",
        )
        assertEquals(Double.NEGATIVE_INFINITY, scoreWikiPhoto(logo, "Band"))
    }

    @Test
    fun summaryLeadWithoutDimsStillScoresPositive() {
        val summary = WikiPhotoCandidate(
            url = "https://upload.wikimedia.org/wikipedia/commons/5/50/Alanis.jpg",
            fileTitle = "alanis.jpg",
            lead = true,
            source = "summary",
        )
        assertTrue(scoreWikiPhoto(summary, "Alanis Morissette") > 0.0)
    }
}
