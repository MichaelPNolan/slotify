package com.slotify.app.metadata

import com.slotify.app.metadata.provider.isRejectedWikiPhotoTitle
import com.slotify.app.metadata.provider.normalizeWikiPhotoFileTitle
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtistPhotoUsableTest {
    @Test
    fun beckSummaryUrlIsUsable() {
        val url = "https://upload.wikimedia.org/wikipedia/commons/5/56/BeckMSG190718-13_%2847065153261%29_%28cropped%29.jpg"
        assertTrue(isUsableArtistPhotoUrl(url), url)
        val ft = normalizeWikiPhotoFileTitle(
            url.substringBefore('?').substringAfterLast('/').lowercase(),
        )
        assertFalse(isRejectedWikiPhotoTitle(ft), "rejected: $ft")
    }

    @Test
    fun beastieSummaryUrlIsUsable() {
        val url = "https://upload.wikimedia.org/wikipedia/commons/c/c3/Beastie_Boys_2009_%286184423405%29.jpg"
        assertTrue(isUsableArtistPhotoUrl(url), url)
        assertFalse(isRejectedWikiPhotoTitle(normalizeWikiPhotoFileTitle("beastie_boys_2009_(6184423405).jpg")))
    }

    @Test
    fun lastfmPlaceholderWithoutExtensionNotUsable() {
        assertFalse(isUsableArtistPhotoUrl("https://lastfm.freetls.fastly.net/i/u/300x300/2a96cbd8b46e442fc41c2b86b821562f.png"))
        assertFalse(isUsableArtistPhotoUrl("https://lastfm.freetls.fastly.net/i/u/ar/2a96cbd8b46e442fc41c2b86b821562f"))
    }

    @Test
    fun bauhausBuildingNotRejectedAsFileButIsWrongSubject() {
        // Building file is not “junk title” — subject filter is scoring’s job.
        assertFalse(isRejectedWikiPhotoTitle("6265_dessau.jpg"))
    }
}
