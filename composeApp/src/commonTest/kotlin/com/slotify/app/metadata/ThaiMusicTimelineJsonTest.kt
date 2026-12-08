package com.slotify.app.metadata

import com.slotify.app.metadata.provider.ThaiMusicTimelineJson
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Thai Music Timeline JSON shapes — our parsers
 * ([ThaiMusicTimelineJson]), not the old vendored client.
 */
class ThaiMusicTimelineJsonTest {

    @Test
    fun parsesSongDetailDocsSample() {
        val json = JSONObject(
            """
            {
              "data": {
                "slug": "example-song",
                "title_th": "เพลงตัวอย่าง",
                "title_en": "Example Song",
                "release": { "date": "1995-06", "precision": "month",
                             "year_ce": 1995, "year_be": 2538 },
                "artists": [{ "slug": "bird", "name_th": "เบิร์ด", "role": "main",
                              "url": "https://thaimusictimeline.com/artist/bird" }],
                "ids": { "musicbrainz": "mbid-1", "wikidata": "Q1" },
                "url": "https://thaimusictimeline.com/song/example-song"
              },
              "attribution": { "source": "thaimusictimeline.com" }
            }
            """.trimIndent(),
        )
        val detail = json.optJSONObject("data")!!
        assertEquals("เพลงตัวอย่าง", detail.optString("title_th"))
        assertEquals("Example Song", detail.optString("title_en"))
        assertEquals(1995, ThaiMusicTimelineJson.yearCe(detail))
        assertEquals("เบิร์ด", ThaiMusicTimelineJson.firstArtistTh(detail))
        assertEquals("mbid-1", ThaiMusicTimelineJson.musicbrainzId(detail))
        assertTrue(detail.optString("url").contains("thaimusictimeline.com"))
    }

    @Test
    fun parsesSearchAsArrayAndObject() {
        val asArray = JSONObject(
            """{"data":[{"type":"song","slug":"s1","title_th":"เพลงหนึ่ง"},
                {"type":"artist","slug":"a1","name_th":"ศิลปิน"}]}""",
        )
        val hits = ThaiMusicTimelineJson.extractHits(asArray)
        assertEquals(2, hits.size)
        assertEquals("s1", hits[0].optString("slug"))
        assertEquals("เพลงหนึ่ง", hits[0].optString("title_th"))
        assertEquals("ศิลปิน", hits[1].optString("name_th"))

        val asObject = JSONObject(
            """{"data":{"songs":[{"slug":"s2","title_th":"เพลงสอง","type":"song"}]}}""",
        )
        val hits2 = ThaiMusicTimelineJson.extractHits(asObject)
        assertEquals(1, hits2.size)
        assertEquals("s2", hits2[0].optString("slug"))
    }

    @Test
    fun missingDataYieldsEmpty() {
        assertTrue(ThaiMusicTimelineJson.extractHits(JSONObject("{}")).isEmpty())
        assertNull(ThaiMusicTimelineJson.yearCe(null))
        assertNull(ThaiMusicTimelineJson.musicbrainzId(null))
    }
}
