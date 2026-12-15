package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataPriority
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end fetchArtistPage with mocked HTTP for artists that failed on-device.
 * Not just scoring helpers — full summary + search + photo selection wiring.
 */
class WikipediaArtistPhotoFetchTest {

    private class FakeHttp(private val routes: (String) -> String?) : MetadataHttpClient(
        userAgent = "test",
    ) {
        override suspend fun getText(
            url: String,
            headers: Map<String, String>,
        ): MetadataHttpResult<String> {
            val body = routes(url) ?: return MetadataHttpResult.ClientError(404)
            return MetadataHttpResult.Ok(body)
        }
    }

    private fun summaryJson(
        title: String,
        extract: String,
        image: String?,
        type: String = "standard",
    ): String = buildString {
        append("{")
        append("\"type\":\"$type\",")
        append("\"title\":\"$title\",")
        append("\"extract\":\"${extract.replace("\"", "'")}\"")
        if (image != null) {
            append(",\"originalimage\":{\"source\":\"$image\"}")
            append(",\"thumbnail\":{\"source\":\"$image\"}")
        }
        append("}")
    }

    private fun searchJson(vararg titles: String): String {
        val items = titles.joinToString(",") { t ->
            "{\"title\":\"$t\",\"snippet\":\"<span>match</span>\"}"
        }
        return "{\"query\":{\"search\":[$items]}}"
    }

    private fun mediaListJson(vararg files: String): String {
        val items = files.joinToString(",") { f ->
            "{\"type\":\"image\",\"title\":\"File:$f\",\"leadImage\":true," +
                "\"srcset\":[{\"src\":\"https://upload.wikimedia.org/w/$f\",\"scale\":\"1x\"}]}"
        }
        return "{\"items\":[$items]}"
    }

    private fun routesBeck(url: String): String? = when {
        url.contains("/summary/Beck") -> summaryJson(
            "Beck",
            "Beck David Hansen, known mononymously as Beck, is an American musician, singer and songwriter.",
            "https://upload.wikimedia.org/wikipedia/commons/5/56/BeckMSG190718-13_%2847065153261%29_%28cropped%29.jpg",
        )
        url.contains("list=search") && url.contains("srsearch=Beck") &&
            !url.contains("band") && !url.contains("singer") ->
            searchJson("Beck")
        url.contains("list=search") -> searchJson("Beck (musician)", "Beck Hansen")
        url.contains("media-list") -> mediaListJson("Beck_2018.jpg")
        else -> null
    }

    private fun routesBauhaus(url: String): String? = when {
        // Exact title is the art school (wrong page) — suffix must find the band.
        url.contains("/summary/Bauhaus") && !url.contains("Bauhaus_") ->
            summaryJson(
                "Bauhaus",
                "The Staatliches Bauhaus was a German art school operational from 1919 to 1933.",
                "https://upload.wikimedia.org/wikipedia/commons/6/67/6265_Dessau.JPG",
            )
        url.contains("/summary/Bauhaus_(band)") || url.contains("/summary/Bauhaus_%28band%29") ->
            summaryJson(
                "Bauhaus (band)",
                "Bauhaus were an English gothic rock band formed in Northampton in 1978.",
                "https://upload.wikimedia.org/wikipedia/commons/a/ab/Bauhaus_live.jpg",
            )
        url.contains("list=search") && url.contains("srsearch=Bauhaus+band") ->
            searchJson("Bauhaus (band)")
        url.contains("list=search") && url.contains("srsearch=Bauhaus") ->
            searchJson("Bauhaus", "Bauhaus (band)")
        url.contains("media-list") -> mediaListJson("Bauhaus_band.jpg")
        else -> null
    }

    private fun routesBeastie(url: String): String? = when {
        url.contains("/summary/Beastie_Boys") || url.contains("/summary/Beastie%20Boys") ->
            summaryJson(
                "Beastie Boys",
                "The Beastie Boys were an American hip-hop group formed in New York City in 1981.",
                "https://upload.wikimedia.org/wikipedia/commons/c/c3/Beastie_Boys_2009_%286184423405%29.jpg",
            )
        url.contains("list=search") && url.contains("srsearch=Beastie") ->
            searchJson("Beastie Boys")
        url.contains("media-list") -> mediaListJson("Beastie_Boys_2009.jpg")
        else -> null
    }

    @Test
    fun beckFindsBioAndPhoto() = runTest {
        val p = WikipediaMetadataProvider(FakeHttp(::routesBeck))
        val page = p.fetchArtistPage("Beck", MetadataPriority.User)
        assertNotNull(page, "Beck page")
        assertNotNull(page.bio, "Beck bio: $page")
        assertNotNull(page.photo, "Beck photo: $page")
        assertTrue(page.photo!!.contains("Beck") || page.photo!!.contains("beck"),
            "photo url=${page.photo}")
    }

    @Test
    fun beastieBoysFindsBioAndPhoto() = runTest {
        val p = WikipediaMetadataProvider(FakeHttp(::routesBeastie))
        val page = p.fetchArtistPage("Beastie Boys", MetadataPriority.User)
        assertNotNull(page, "Beastie page")
        assertNotNull(page.bio, "Beastie bio: $page")
        assertNotNull(page.photo, "Beastie photo: $page")
    }

    @Test
    fun bauhausSuffixFindsBandNotArtSchool() = runTest {
        val p = WikipediaMetadataProvider(FakeHttp(::routesBauhaus))
        val page = p.fetchArtistPage("Bauhaus", MetadataPriority.User)
        assertNotNull(page, "Bauhaus page")
        assertNotNull(page.photo, "Bauhaus photo: $page")
        // Band page preferred over art school
        assertTrue(
            page.title?.contains("band", true) == true ||
                page.bio?.contains("gothic", true) == true ||
                page.photo?.contains("Bauhaus_band", true) == true ||
                page.photo?.contains("Bauhaus_live", true) == true,
            "expected band article, got title=${page.title} bio=${page.bio?.take(80)} photo=${page.photo}",
        )
    }
}

/** Minimal runTest without kotlinx-coroutines-test dependency. */
private fun runTest(block: suspend () -> Unit) {
    kotlinx.coroutines.runBlocking { block() }
}

// appended later if needed
