package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataPriority
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.WikipediaHostLimiter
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
 *
 * All instances share [WikipediaHostLimiter] so artist browse and track enrich
 * cannot open independent queues against the same host.
 */
class WikipediaMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = WikipediaHostLimiter,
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
    suspend fun fetchArtistBio(
        name: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): String? = fetchArtistPage(name, priority)?.bio

    /**
     * Article extract + lead image. Candidate order:
     * 1. Exact title summary (redirects often land on the right person)
     * 2. Free-text search hits scored for music relevance (band/singer vs
     *    dessert/footballer) — only fetch summaries for the best few
     * 3. Music-biased queries (`"Cake" band`, `"Jill Scott" singer`) when
     *    the plain search still looks non-music
     *
     * Photo: summary image, else media-list lead (or first photo).
     * [priority] = User for UI buttons (Find other bio / Find photo).
     */
    suspend fun fetchArtistPage(
        name: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): ArtistWikiPage? {
        val n = name.trim()
        if (n.isEmpty()) return null

        val exact = fetchSummary(n, priority)
        var bestScore = Double.NEGATIVE_INFINITY
        var best: ArtistWikiPage? = null
        exact?.let { page ->
            val s = musicRelevanceScore(page.title ?: n, page.bio, n)
            bestScore = s
            best = page
        }

        // Plain search: rank hits by title+snippet before spending summaries.
        val plainHits = searchHits(n, priority)
        best = pickBetterSummaryCandidate(
            query = n,
            hits = plainHits,
            bestScore = bestScore,
            bestPage = best,
            priority = priority,
        )?.let { (score, page) ->
            bestScore = score
            page
        } ?: best

        // Weak music score **or** no exact primary-name hit yet → keep hunting
        // with music-biased queries (`"<name>" band`, `"<name>" singer"`, …)
        // so a same-name longer title does not block the real article.
        val haveExactPrimary = best?.title?.let { wikiTitleMatchesQueryPrimary(it, n) } == true
        if (!isMusicPageScoreAcceptable(bestScore) || !haveExactPrimary) {
            for (suffix in MUSIC_SEARCH_SUFFIXES) {
                val hits = searchHits("$n $suffix", priority)
                if (hits.isEmpty()) continue
                val picked = pickBetterSummaryCandidate(
                    query = n,
                    hits = hits,
                    bestScore = bestScore,
                    bestPage = best,
                    priority = priority,
                ) ?: continue
                bestScore = picked.first
                best = picked.second
                val exactNow = best.title?.let { wikiTitleMatchesQueryPrimary(it, n) } == true
                if (exactNow && bestScore >= 0) break
                if (isMusicPageScoreAcceptable(bestScore) && exactNow) break
            }
        }

        val summary = best
        var photo = summary?.photo
        val title = summary?.title ?: exact?.title ?: n
        if (photo.isNullOrBlank()) {
            photo = fetchLeadPhoto(title, priority)
                ?: if (title != n) fetchLeadPhoto(n, priority) else null
        }
        val bio = summary?.bio
        if (bio.isNullOrBlank() && photo.isNullOrBlank()) return null
        return ArtistWikiPage(bio = bio?.takeIf { it.isNotBlank() }, photo = photo?.takeIf { it.isNotBlank() }, title = summary?.title ?: title.takeIf { it.isNotBlank() })
    }

    /**
     * Fetch summaries only for the top-scoring search hits and keep the page
     * with the highest music score. Returns null when nothing beats [bestScore].
     */
    private suspend fun pickBetterSummaryCandidate(
        query: String,
        hits: List<WikipediaSearchHit>,
        bestScore: Double,
        bestPage: ArtistWikiPage?,
        priority: MetadataPriority,
    ): Pair<Double, ArtistWikiPage>? {
        val ranked = hits
            .filter { !it.title.contains("(disambiguation)", ignoreCase = true) }
            .map { it to musicRelevanceScore(it.title, it.snippet, query) }
            .sortedByDescending { it.second }
            .take(MAX_SEARCH_SUMMARIES_TO_FETCH)

        var localBestScore = bestScore
        var localBestPage = bestPage
        var improved: Pair<Double, ArtistWikiPage>? = null
        for ((hit, pre) in ranked) {
            // Skip fetching titles that cannot beat current best on snippet alone
            // unless we have no acceptable page yet.
            if (bestPage != null && pre + SUMMARY_FETCH_SLACK < bestScore) continue
            val page = fetchSummary(hit.title, priority) ?: continue
            val score = musicRelevanceScore(page.title ?: hit.title, page.bio, query)
            if (score > localBestScore) {
                localBestScore = score
                localBestPage = page
                improved = score to page
            }
        }
        return improved
    }

    /** REST summary for one exact title (null when missing / no extract+image). */
    private suspend fun fetchSummary(
        title: String,
        priority: MetadataPriority,
    ): ArtistWikiPage? {
        val url = "$BASE/api/rest_v1/page/summary/${encodePath(title)}"
        val body = limiter.execute(priority) {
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
     * Best English article title for free-text when the exact name 404s.
     * Scores music relevance; skips disambiguation pages.
     */
    suspend fun searchPageTitle(
        query: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): String? =
        searchHits(query, priority)
            .filter { !it.title.contains("(disambiguation)", ignoreCase = true) }
            .maxByOrNull { musicRelevanceScore(it.title, it.snippet, query) }
            ?.title

    /** Action API `list=search` rows (title + snippet HTML). */
    private suspend fun searchHits(
        query: String,
        priority: MetadataPriority,
    ): List<WikipediaSearchHit> {
        val url = "$BASE/w/api.php?action=query&format=json&formatversion=2" +
            "&list=search&srnamespace=0&srlimit=5&srsearch=${encodeQueryValue(query)}"
        val body = limiter.execute(priority) {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return emptyList()
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        json.optJSONObject("error")?.let { return emptyList() }
        val hits = json.optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        val out = mutableListOf<WikipediaSearchHit>()
        for (i in 0 until hits.length()) {
            val o = hits.optJSONObject(i) ?: continue
            val title = o.optString("title").takeIf { !it.isNullOrBlank() } ?: continue
            val snippet = o.optString("snippet").orEmpty()
            out.add(WikipediaSearchHit(title, snippet))
        }
        return out
    }

    /**
     * Lead photo from REST `page/media-list` (landofoz `getPageMediaList`):
     * `leadImage` first, else first article-order photo. Drops SVG/icon/logo
     * and anything whose largest rendering is &lt; 100px. No HTML scrape.
     */
    suspend fun fetchLeadPhoto(
        title: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): String? {
        val url = "$BASE/api/rest_v1/page/media-list/${encodePath(title)}"
        val body = limiter.execute(priority) {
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
        const val USER_AGENT = "Slotify/0.6.1 (local music player; metadata)"
        const val MIN_IMAGE_WIDTH = 100

        /** Music-biased search suffixes when the plain query looks non-music. */
        val MUSIC_SEARCH_SUFFIXES = listOf("band", "singer", "musician")

        /** How many search-hit summaries to fetch per query. */
        const val MAX_SEARCH_SUMMARIES_TO_FETCH = 2

        /**
         * Snippet score may trail a full extract by this much and still be
         * worth fetching a summary (lead extract is shorter than search HTML).
         */
        const val SUMMARY_FETCH_SLACK = 20.0
    }
}

/** One Action API search row. */
data class WikipediaSearchHit(
    val title: String,
    val snippet: String,
)

/** Wikipedia summary / media result for artist browse. */
data class ArtistWikiPage(
    val bio: String? = null,
    val photo: String? = null,
    /** Resolved article title when search redirected (else blank). */
    val title: String? = null,
)
