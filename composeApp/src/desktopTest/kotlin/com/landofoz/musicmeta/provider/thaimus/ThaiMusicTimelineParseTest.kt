package com.landofoz.musicmeta.provider.thaimus

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThaiMusicTimelineParseTest {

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
        val detail = ThaiMusicTimelineApi.parseSongDetail(json)!!
        assertEquals("example-song", detail.slug)
        assertEquals("เพลงตัวอย่าง", detail.titleTh)
        assertEquals("Example Song", detail.titleEn)
        assertEquals(1995, detail.yearCe)
        assertEquals("เบิร์ด", detail.artistTh)
        assertEquals("mbid-1", detail.musicbrainzId)
        assertTrue(detail.url!!.contains("thaimusictimeline.com"))
    }

    @Test
    fun parsesSearchAsArrayAndObject() {
        val asArray = JSONObject(
            """{"data":[{"type":"song","slug":"s1","title_th":"เพลงหนึ่ง"},
                {"type":"artist","slug":"a1","name_th":"ศิลปิน"}]}""",
        )
        val hits = ThaiMusicTimelineApi.parseSearch(asArray)
        assertEquals(2, hits.size)
        assertEquals("s1", hits[0].slug)
        assertEquals("เพลงหนึ่ง", hits[0].titleTh)
        assertEquals("ศิลปิน", hits[1].artistTh)

        val asObject = JSONObject(
            """{"data":{"songs":[{"slug":"s2","title_th":"เพลงสอง","type":"song"}]}}""",
        )
        val hits2 = ThaiMusicTimelineApi.parseSearch(asObject)
        assertEquals(1, hits2.size)
        assertEquals("s2", hits2[0].slug)
    }

    @Test
    fun missingDataYieldsEmpty() {
        assertTrue(ThaiMusicTimelineApi.parseSearch(JSONObject("{}")).isEmpty())
        assertNull(ThaiMusicTimelineApi.parseSongDetail(JSONObject("{}")))
    }
}
