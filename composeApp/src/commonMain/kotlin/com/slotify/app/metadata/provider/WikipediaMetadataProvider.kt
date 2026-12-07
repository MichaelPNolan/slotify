package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue
import org.json.JSONObject

/**
 * Wikipedia — artist bio + lead photo for browse. No key. English only.
 *
 * Ported from landofoz `WikipediaApi`/`WikipediaProvider` (before delete):
 * 1. REST **summary** — extract + originalimage/thumbnail (fast path).
 * 2. Action API **list=search** — free-text title when the artist name ≠ article title.
 * 3. REST **page/media-list** — lead image when summary has none (infobox photo).
 * Not an HTML scrape — structured APIs only.
 */
class WikipediaMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(100),
) : MetadataProvider {
    override val id: String = "wikipedia"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (query.wantArtistBio && query.artist.isNotBlank() && query.title.isBlank()) {
            fetchArtistPage(query.artist) ?: return null
            return null
        }
        return null
    }

    /** Bio extract only (legacy callers). */
    suspend fun fetchArtistBio(name: String): String? = fetchArtistPage(name)?.bio

    /**
     * Article extract + lead image. Tries the name as a title, then free-text
     * search. Photo: summary image, else media-list lead (or first photo).
     */
    suspend fun fetchArtistPage(name: String): ArtistWikiPage? {
        val n = name.trim()
        if (n.isEmpty()) return null

        val exact = fetchSummary(n)
        val title = exact?.title ?: searchPageTitle(n) ?: n
        val summary = exact ?: fetchSummary(title)

        var photo = summary?.photo
        if (photo.isNullOrBlank()) {
            photo = fetchLeadPhoto(title) ?: if (title != n) fetchLeadPhoto(n) else null
        }
        val bio = summary?.bio
        if (bio.isNullOrBlank() && photo.isNullOrBlank()) return null
        return ArtistWikiPage(bio = bio?.takeIf { it.isNotBlank() }, photo = photo?.takeIf { it.isNotBlank() })
    }

    /** REST summary for one exact title (null when missing / no extract+image). */
    private suspend fun fetchSummary(title: String): ArtistWikiPage? {
        val url = "$BASE/api/rest_v1/page/summary/${encodePath(title)}"
        val body = limiter.execute {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        // REST summary `type` is a string ("standard" | "disambiguation").
        if (json.optString("type") == "disambiguation") return null
        val extract = json.optString("extract").takeIf { it.isNotBlank() }
        val photo = json.optJSONObject("originalimage")?.optString("source")
            ?.takeIf { it.isNotBlank() }
            ?: json.optJSONObject("thumbnail")?.optString("source")
                ?.takeIf { it.isNotBlank() }
        if (extract == null && photo == null) return null
        return ArtistWikiPage(bio = extract, photo = photo, title = json.optString("title").takeIf { it.isNotBlank() })
    }

    /**
     * Best English article title for free-text when the exact name 404s
     * (landofoz `searchPageTitle`). Skips disambiguation pages.
     */
    suspend fun searchPageTitle(query: String): String? {
        val url = "$BASE/w/api.php?action=query&format=json&formatversion=2" +
            "&list=search&srnamespace=0&srlimit=5&srsearch=${encodeQueryValue(query)}"
        val body = limiter.execute {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        json.optJSONObject("error")?.let { return null }
        val hits = json.optJSONObject("query")?.optJSONArray("search") ?: return null
        for (i in 0 until hits.length()) {
            val title = hits.optJSONObject(i)?.optString("title").takeIf { !it.isNullOrBlank() }
                ?: continue
            if (title.contains("(disambiguation)", ignoreCase = true)) continue
            return title
        }
        return null
    }

    /**
     * Lead photo from REST `page/media-list` (landofoz `getPageMediaList`):
     * `leadImage` first, else first article-order photo. Drops SVG/icon/logo
     * and anything whose largest rendering is &lt; 100px. No HTML scrape.
     */
    suspend fun fetchLeadPhoto(title: String): String? {
        val url = "$BASE/api/rest_v1/page/media-list/${encodePath(title)}"
        val body = limiter.execute {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val items = json.optJSONArray("items") ?: return null
        val candidates = mutableListOf<Pair<Boolean, String>>() // lead → url
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("type", "") != "image") continue
            val fileTitle = item.optString("title", "")
            if (fileTitle.endsWith(".svg", ignoreCase = true)) continue
            if (fileTitle.contains("icon", ignoreCase = true)) continue
            if (fileTitle.contains("logo", ignoreCase = true)) continue
            val srcset = item.optJSONArray("srcset") ?: continue
            val largest = renderingsLargestFirst(srcset).firstOrNull() ?: continue
            val width = renderedWidthOf(largest)
            if (width != null && width < MIN_IMAGE_WIDTH) continue
            val lead = item.optBoolean("leadImage", false)
            candidates.add(lead to largest)
        }
        if (candidates.isEmpty()) return null
        candidates.sortByDescending { it.first }
        return candidates.first().second
    }

    /** srcset entries sorted by scale (`2x` > `1.5x` > `1x`); missing scale last. */
    private fun renderingsLargestFirst(srcset: org.json.JSONArray): List<String> {
        val entries = mutableListOf<Pair<Double, String>>()
        for (i in 0 until srcset.length()) {
            val e = srcset.optJSONObject(i) ?: continue
            val src = e.optString("src").takeIf { it.isNotBlank() } ?: continue
            val scale = e.optString("scale").removeSuffix("x").toDoubleOrNull() ?: 0.0
            entries.add(scale to shippableUrl(src))
        }
        return entries.sortedByDescending { it.first }.map { it.second }
    }

    /** Strip Wikimedia `utm_*` attribution params; absolutize protocol-relative URLs. */
    private fun shippableUrl(src: String): String {
        val absolute = if (src.startsWith("//")) "https:$src" else src
        val query = absolute.substringAfter('?', "")
        if (query.isEmpty()) return absolute
        val kept = query.split('&').filterNot { it.startsWith("utm_") }
        val base = absolute.substringBefore('?')
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    /** Width from `…/500px-Name.jpg`; null for a full-size file. */
    private fun renderedWidthOf(url: String): Int? =
        Regex("""/(\d+)px-""").find(url)?.groupValues?.get(1)?.toIntOrNull()

    /** Path segment for titles (`Daft Punk` → `Daft_Punk`, then percent-encoded). */
    private fun encodePath(title: String): String =
        encodeQueryValue(title.trim().replace(' ', '_'))

    companion object {
        const val BASE = "https://en.wikipedia.org"
        const val USER_AGENT = "Slotify/0.3.9 (local music player; metadata)"
        const val MIN_IMAGE_WIDTH = 100
    }
}

/** Wikipedia summary / media result for artist browse. */
data class ArtistWikiPage(
    val bio: String? = null,
    val photo: String? = null,
    /** Resolved article title when search redirected (else blank). */
    val title: String? = null,
)
