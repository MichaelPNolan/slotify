package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThaiScriptTest {

    @Test
    fun detectsThaiScriptInTitleAndPath() {
        assertTrue(containsThaiScript("ใจความดี"))
        assertTrue(containsThaiScript("Bird - กราบเท้า"))
        assertTrue(looksThai(title = "Luk Thung", artist = "ยายสาย"))
        assertTrue(looksThai(title = "Song", pathHint = "/music/ไทย/01.mp3"))
        assertFalse(containsThaiScript("Hello World"))
        assertFalse(containsThaiScript(null))
        assertFalse(
            looksThai(
                title = "Official Audio",
                artist = "The Story",
                album = "Greatest Hits",
                pathHint = "/music/Queen/album",
            ),
        )
    }

    @Test
    fun extractHttpUrlFindsTrailingCreditLink() {
        val text = "เพลงเก่า (1995) [Bird] https://thaimusictimeline.com/song/abc"
        assertTrue(extractHttpUrl(text)!!.startsWith("https://thaimusictimeline.com/"))
        assertFalse(extractHttpUrl("no link here") != null && extractHttpUrl("no link here")!!.contains("http"))
    }

    @Test
    fun thaiDisambiguationYearParse() {
        assertEquals(1995, parseThaiDisambiguationYear("เพลงเก่า (1995) [Bird] https://x"))
        assertEquals(2004, parseThaiDisambiguationYear("(2004)"))
        assertNull(parseThaiDisambiguationYear("no year"))
        assertNull(parseThaiDisambiguationYear(null))
    }

    @Test
    fun thaiEnrichmentRoutingSkipsWesternApis() {
        // Keyed Thai → Thai-only engine (no Last.fm/MB/Deezer/…).
        assertTrue(shouldUseThaiOnlyEnrichment(isThai = true, thaimusKey = "tmt_test_x"))
        // Unkeyed Thai → skip network entirely (do not fall back to Western APIs).
        assertTrue(shouldSkipThaiEnrichmentWithoutKey(isThai = true, thaimusKey = ""))
        assertFalse(shouldUseThaiOnlyEnrichment(isThai = true, thaimusKey = ""))
        // Non-Thai always uses the full engine.
        assertFalse(shouldUseThaiOnlyEnrichment(isThai = false, thaimusKey = "tmt_test_x"))
        assertFalse(shouldSkipThaiEnrichmentWithoutKey(isThai = false, thaimusKey = ""))
    }
}
