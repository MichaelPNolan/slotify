package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataPriority
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.TransientMetadataException
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.WikipediaHostLimiter
import com.slotify.app.metadata.encodeQueryValue
import org.json.JSONObject

/**
 * Wikipedia/Wikimedia artist browse — bio + photo. No key. English only.
 *
 * Structured APIs only:
 * 1. REST **summary** — extract + originalimage/thumbnail (fast path).
 * 2. Action API **list=search** — free-text title when the artist name ≠ article title.
 * 3. REST **page/media-list** — lead image when summary has none (infobox photo).
 * 4. **Wikidata P18** ([fetchWikidataArtistPhoto]) — Commons file via
 *    `wbsearchentities` + claims when the article photo is weak.
 *
 * All instances share [WikipediaHostLimiter] so artist browse and track enrich
 * cannot open independent queues against the same Wikipedia host. Wikidata uses
 * its own 100ms limiter (different host).
 */
class WikipediaMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = WikipediaHostLimiter,
) : MetadataProvider {
    override val id: String = "wikipedia"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (query.wantArtistBio && query.artist.isNotBlank() && query.title.isBlank()) {
            val page = fetchArtistPage(query.artist, query.priority) ?: return null
            return ProviderFetch(
                sourceId = id,
                artist = query.artist,
                artworkUrl = page.photo,
                artistBio = page.bio,
            )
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

        // Suffix hunt: stop only when the page is **musically** confirmed —
        // exact primary name alone scores +63 (40+15+8) which would always
        // pass isMusicPageScoreAcceptable and skip "<name> band"/"singer"
        // even when the exact page is a non-music namesake.
        var haveExactPrimary = best?.title?.let { wikiTitleMatchesQueryPrimary(it, n) } == true
        var suffixSearches = 0
        fun musicConfirmed(): Boolean {
            val page = best ?: return false
            if (!haveExactPrimary || !isMusicPageScoreAcceptable(bestScore)) return false
            return hasMusicContentMarker(page.title ?: n, page.bio)
        }
        if (!musicConfirmed()) {
            for (suffix in MUSIC_SEARCH_SUFFIXES) {
                if (suffixSearches >= MAX_MUSIC_SUFFIX_SEARCHES) break
                if (musicConfirmed()) break
                suffixSearches++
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
                haveExactPrimary = best.title?.let { wikiTitleMatchesQueryPrimary(it, n) } == true
            }
        }

        val summary = best
        val title = summary?.title ?: exact?.title ?: n
        val photo = pickArtistPhoto(
            artistName = n,
            summaryPhoto = summary?.photo,
            articleTitles = listOfNotNull(title, exact?.title, n).distinct(),
            priority = priority,
        )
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
            // Skip titles that cannot beat the **running** best (not the
            // entry parameter) on snippet alone unless we have no page yet.
            if (localBestPage != null && pre + SUMMARY_FETCH_SLACK < localBestScore) continue
            val page = fetchSummary(hit.title, priority) ?: continue
            val score = musicRelevanceScore(page.title ?: hit.title, page.bio, query)
            // Never trade a real bio for a photo-only/empty hit — check
            // localBestPage (updated inside this batch), not the stale param.
            val betterText = !page.bio.isNullOrBlank() &&
                (localBestPage?.bio.isNullOrBlank() || score > localBestScore + 1.0)
            val betterAny = localBestPage?.bio.isNullOrBlank() && score > localBestScore
            if (betterText || betterAny) {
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
        val text = when (body) {
            is MetadataHttpResult.Ok -> body.body
            is MetadataHttpResult.ClientError -> return null // 404 / not found
            else -> throw TransientMetadataException("summary $title: $body")
        }
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        // REST summary `type` is a string ("standard" | "disambiguation").
        if (json.optString("type") == "disambiguation") return null
        val extract = json.optString("extract").takeIf { it.isNotBlank() }
            ?: json.optString("description").takeIf { it.isNotBlank() }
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
        val text = when (body) {
            is MetadataHttpResult.Ok -> body.body
            is MetadataHttpResult.ClientError -> return emptyList()
            else -> throw TransientMetadataException("search $query: $body")
        }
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
     * Best artist photo: summary lead + full media-list walk + Commons
     * `imageinfo` spider on `File:` titles (size/mime) — score, then pick.
     * Never settles for the first hit when a better portrait is one hop away.
     */
    suspend fun pickArtistPhoto(
        artistName: String,
        summaryPhoto: String?,
        articleTitles: List<String>,
        priority: MetadataPriority = MetadataPriority.Background,
    ): String? {
        val candidates = linkedMapOf<String, WikiPhotoCandidate>()
        fun add(c: WikiPhotoCandidate?) {
            val url = c?.url?.takeIf { it.isNotBlank() } ?: return
            if (isRejectedWikiPhotoTitle(c.fileTitle) && c.source != "summary") return
            val prev = candidates[url]
            candidates[url] = if (prev == null) {
                c
            } else {
                prev.copy(
                    lead = prev.lead || c.lead,
                    fileTitle = prev.fileTitle.ifBlank { c.fileTitle },
                    width = maxOf(prev.width ?: 0, c.width ?: 0).takeIf { it > 0 },
                    height = maxOf(prev.height ?: 0, c.height ?: 0).takeIf { it > 0 },
                    source = if (c.source == "commons") "commons" else prev.source,
                )
            }
        }

        // Page media only: summary lead image + this article’s media-list.
        // Do **not** require the filename to contain the artist name — many
        // correct portraits are `IMG_1234.jpg` or a group shot. If we are on
        // the right Wikipedia page, take its media.
        summaryPhoto?.takeIf { it.isNotBlank() }?.let { raw ->
            val url = shippableUrl(raw)
            val fileTitle = normalizeWikiPhotoFileTitle(fileNameFromUrl(url))
            if (!isRejectedWikiPhotoTitle(fileTitle)) {
                add(
                    WikiPhotoCandidate(
                        url = url,
                        fileTitle = fileTitle,
                        lead = true,
                        source = "summary",
                    ),
                )
            }
        }

        val fileTitles = mutableListOf<String>()
        for (article in articleTitles) {
            for (item in mediaListItems(article, priority)) {
                add(item)
                val ft = item.fileTitle
                if (ft.isNotBlank() && ft !in fileTitles) fileTitles += ft
            }
        }
        // Optional Commons size/mime enrichment for File: titles from the page.
        if (fileTitles.isNotEmpty()) {
            for (enriched in commonsImageInfos(fileTitles, priority)) {
                add(enriched)
            }
        }

        if (candidates.isEmpty()) return null
        // Rank by score (lead/portrait/size; name match is only a bonus).
        // Always return the best non-rejected page media — never drop a
        // correct-page photo just because the file name lacks the artist.
        val ranked = candidates.values.sortedByDescending { scoreWikiPhoto(it, artistName) }
        ranked.firstOrNull { !isRejectedWikiPhotoTitle(it.fileTitle) }
            ?.let { return it.url }
        return null
    }

    /**
     * REST `page/media-list` → scored photo candidates (lead first in list
     * order; drops SVG/icon/logo/signature junk and tiny renderings).
     */
    private suspend fun mediaListItems(
        title: String,
        priority: MetadataPriority,
    ): List<WikiPhotoCandidate> {
        val url = "$BASE/api/rest_v1/page/media-list/${encodePath(title)}"
        val body = limiter.execute(priority) {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return emptyList()
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val items = json.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<WikiPhotoCandidate>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("type", "") != "image") continue
            val fileTitle = item.optString("title", "")
            if (isRejectedWikiPhotoTitle(fileTitle)) continue
            val srcset = item.optJSONArray("srcset") ?: continue
            val largest = renderingsLargestFirst(srcset).firstOrNull() ?: continue
            val width = renderedWidthOf(largest)
            if (width != null && width < MIN_IMAGE_WIDTH) continue
            out.add(
                WikiPhotoCandidate(
                    url = largest,
                    fileTitle = fileTitle,
                    lead = item.optBoolean("leadImage", false),
                    width = width,
                    source = "media",
                ),
            )
        }
        return out
    }

    /**
     * Spider Commons `imageinfo` for `File:` titles — real pixel size + mime
     * so logos/sprites can be dropped and portraits scored properly.
     * Host is commons.wikimedia.org (not the en.wikipedia limiter lane).
     */
    private suspend fun commonsImageInfos(
        fileTitles: List<String>,
        priority: MetadataPriority,
        limit: Int = 8,
    ): List<WikiPhotoCandidate> {
        val batch = fileTitles
            .filter { it.startsWith("File:", ignoreCase = true) }
            .filter { !isRejectedWikiPhotoTitle(it) }
            .distinct()
            .take(limit)
        if (batch.isEmpty()) return emptyList()
        // Pipe-join raw File: titles, then encode the whole titles value once.
        val titled = encodeQueryValue(batch.joinToString("|"))
        val url = "$COMMONS_BASE/w/api.php?action=query&format=json&formatversion=2" +
            "&prop=imageinfo&iiprop=url|size|mime&titles=$titled"
        val body = commonsLimiter.execute(priority) {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return emptyList()
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        val out = mutableListOf<WikiPhotoCandidate>()
        for (i in 0 until pages.length()) {
            val page = pages.optJSONObject(i) ?: continue
            if (page.optBoolean("missing", false)) continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            if (mime.isNotBlank() && !mime.startsWith("image/")) continue
            if (mime == "image/svg+xml") continue
            val w = info.optInt("width", 0)
            val h = info.optInt("height", 0)
            if (w in 1 until MIN_IMAGE_WIDTH) continue
            val raw = info.optString("source").takeIf { it.isNotBlank() }
                ?: info.optString("url").takeIf { it.isNotBlank() }
                ?: continue
            val fileTitle = page.optString("title")
            if (isRejectedWikiPhotoTitle(fileTitle)) continue
            out.add(
                WikiPhotoCandidate(
                    url = shippableUrl(raw),
                    fileTitle = fileTitle,
                    width = w.takeIf { it > 0 },
                    height = h.takeIf { it > 0 },
                    source = "commons",
                ),
            )
        }
        return out
    }

    /**
     * Lead photo from REST `page/media-list` (legacy single-shot path).
     * Prefer [pickArtistPhoto] — this remains for callers that only need a
     * quick lead without Commons spider.
     */
    suspend fun fetchLeadPhoto(
        title: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): String? =
        mediaListItems(title, priority)
            .filter { !isRejectedWikiPhotoTitle(it.fileTitle) }
            .maxByOrNull { if (it.lead) 1 else 0 }?.url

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

    /**
     * Artist photo via **Wikidata** property P18 (image) → Commons `Special:FilePath`.
     * Photo-only fallback when Wikipedia media-list/scoring misses. Merged from
     * the former `WikidataMetadataProvider` (same Wikimedia stack, one file).
     */
    suspend fun fetchWikidataArtistPhoto(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return null
        val searchUrl =
            "$WIKIDATA_BASE/w/api.php?action=wbsearchentities&search=${encodeQueryValue(n)}" +
                "&language=en&uselang=en&limit=5&format=json"
        val body = wikidataLimiter.execute {
            http.getText(searchUrl, mapOf("User-Agent" to USER_AGENT))
        }
        val text = when (body) {
            is MetadataHttpResult.Ok -> body.body
            is MetadataHttpResult.ClientError -> return null
            else -> throw TransientMetadataException("wikidata search: $body")
        }
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val search = root.optJSONArray("search") ?: return null
        val hit = (0 until search.length()).mapNotNull { search.optJSONObject(it) }
            .firstOrNull {
                it.optString("label").equals(n, ignoreCase = true) ||
                    it.optString("label").startsWith(n, ignoreCase = true)
            } ?: return null
        val qid = hit.optString("id")
        if (qid.isEmpty()) return null
        // Label-only match is not enough — require a music signal (description
        // or P106 occupation) before trusting P18 (avoid wrong “John Smith”).
        val desc = hit.optString("description", "").lowercase()
        val descIsMusic = WIKIDATA_MUSIC_DESC.any { desc.contains(it) }

        val entityUrl = "$WIKIDATA_BASE/w/api.php?action=wbgetentities&ids=${encodeQueryValue(qid)}" +
            "&props=claims&format=json"
        val ebody = wikidataLimiter.execute {
            http.getText(entityUrl, mapOf("User-Agent" to USER_AGENT))
        }
        val etext = when (ebody) {
            is MetadataHttpResult.Ok -> ebody.body
            is MetadataHttpResult.ClientError -> return null
            else -> throw TransientMetadataException("wikidata entity $qid: $ebody")
        }
        val entity = runCatching { JSONObject(etext) }
            .getOrNull()?.optJSONObject("entities")?.optJSONObject(qid) ?: return null
        val claims = entity.optJSONObject("claims")
        val occMusic = claims?.optJSONArray("P106")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .mapNotNull { c ->
                    c.optJSONObject("mainsnak")?.optJSONObject("datavalue")
                        ?.optJSONObject("value")?.optString("id")
                }
                .any { id -> id in WIKIDATA_MUSIC_OCCUPATION_QIDS }
        } == true
        if (!descIsMusic && !occMusic) return null

        val p18 = claims?.optJSONArray("P18")?.optJSONObject(0)
            ?.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")
            ?.optString("text") ?: return null
        if (p18.isBlank()) return null
        val file = p18.replace(' ', '_')
        return "https://commons.wikimedia.org/wiki/Special:FilePath/${encodeQueryValue(file)}?width=800"
    }

    companion object {
        const val BASE = "https://en.wikipedia.org"
        const val COMMONS_BASE = "https://commons.wikimedia.org"
        const val WIKIDATA_BASE = "https://www.wikidata.org"
        const val USER_AGENT = "Slotify/0.6.4 (local music player; metadata)"
        const val MIN_IMAGE_WIDTH = 100

        /** Wikidata host — separate from [WikipediaHostLimiter]. */
        val wikidataLimiter: MetadataRateLimiter = MetadataRateLimiter(100)

        /** Commons spider lane — separate host from [WikipediaHostLimiter]. */
        val commonsLimiter: MetadataRateLimiter = MetadataRateLimiter(150)

        /** Music-biased search suffixes when the plain query looks non-music. */
        val MUSIC_SEARCH_SUFFIXES = listOf("band", "singer", "musician")

        /** How many search-hit summaries to fetch per query. */
        const val MAX_SEARCH_SUMMARIES_TO_FETCH = 2

        /** Cap music-suffix searches (`band`/`singer`/…) per lookup. */
        const val MAX_MUSIC_SUFFIX_SEARCHES = 2

        /** Wikidata description snippets that count as music. */
        val WIKIDATA_MUSIC_DESC = listOf(
            "singer", "band", "musician", "rapper", "composer", "vocalist",
            "record producer", "disc jockey", "music group", "songwriter",
        )

        /** P106 occupation Q-ids treated as music-related. */
        val WIKIDATA_MUSIC_OCCUPATION_QIDS = setOf(
            "Q177220", // singer
            "Q2156285", // musical group
            "Q639669", // musician
            "Q193495", // record producer
            "Q1771406", // disc jockey
            "Q7366", // songwriter / singer-songwriter class
            "Q483351", // lyricist
            "Q19652", // composer
            "Q105543609", // rapper (approx)
            "Q2002205", // musical artist
            "Q12816180", // multi-instrumentalist (approx)
            "Q974853", // music producer
            "Q283127", // disc jockey already; add band member
            "Q183945", // singer-songwriter
        )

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

/** One image candidate from summary / media-list / Commons imageinfo. */
data class WikiPhotoCandidate(
    val url: String,
    val fileTitle: String = "",
    val lead: Boolean = false,
    val width: Int? = null,
    val height: Int? = null,
    /** `summary` | `media` | `commons`. */
    val source: String = "media",
)

/**
 * Drop non-photos: SVG, icons, logos, signatures, maps, sound placeholders,
 * Commons UI chrome, and other graphic junk that shows up in media-lists.
 */
fun isRejectedWikiPhotoTitle(fileTitle: String): Boolean {
    val t = fileTitle.trim().lowercase()
    if (t.isEmpty()) return false
    if (t.endsWith(".svg")) return true
    val name = t.removePrefix("file:")
    val banned = listOf(
        "icon", "logo", "signature", "wordmark", "banner", "flag",
        "coat of arms", "coat_of_arms", "map", "sound", "audio", "mime",
        "wiki.png", "commons-logo", "edit", "magnify", "folder",
        "question", "symbol", "stamp", "postage", "chart", "graph",
        "diagram", "plot", "relief", "blank", "nuvola", "gnome-",
        "arrow", "padlock", "crystal", "app.", "application",
        "openclipart", "star_of_", "heart.svg", "barnstar",
        "ambox", "question_book", "disambig", "periodic",
    )
    if (banned.any { name.contains(it) }) return true
    // Bare Commons utility files.
    if (name.startsWith("commons-logo") || name.startsWith("symbol")) return true
    return false
}

/** Path basename from a URL (`…/Foo_bar.jpg?x` → `foo_bar.jpg`). */
fun fileNameFromUrl(url: String): String =
    url.substringBefore('?').substringAfterLast('/').lowercase()

/** Strip `330px-` thumbnail prefixes and URL-decode so reject/score see the real file. */
fun normalizeWikiPhotoFileTitle(fileName: String): String {
    val decoded = try {
        java.net.URLDecoder.decode(fileName, "UTF-8")
    } catch (_: Exception) {
        fileName
    }
    return Regex("""^\d+px-""").replace(decoded.lowercase(), "")
}

/**
 * Score one candidate for “artist photo” duty. Higher is better;
 * [Double.NEGATIVE_INFINITY] = reject. Lead + artist-name match + portrait
 * + real pixel size beat an arbitrary first media-list hit.
 */
fun scoreWikiPhoto(candidate: WikiPhotoCandidate, artistName: String): Double {
    if (isRejectedWikiPhotoTitle(candidate.fileTitle)) return Double.NEGATIVE_INFINITY
    var score = 0.0
    if (candidate.lead) score += 40.0
    score += when (candidate.source) {
        "summary" -> 25.0
        "commons" -> 18.0
        else -> 10.0
    }
    val hay = (candidate.fileTitle + " " + candidate.url).lowercase()
    for (token in artistNameTokens(artistName)) {
        if (token.length >= 3 && hay.contains(token)) score += 30.0
    }
    val w = candidate.width
    val h = candidate.height
    if (w != null && h != null && w > 0 && h > 0) {
        score += when {
            h > w -> 22.0 // portrait — typical person shot
            w > h * 1.4 -> 6.0 // landscape stage/group
            else -> 12.0
        }
        score += when {
            w >= 800 -> 15.0
            w >= 400 -> 8.0
            else -> 0.0
        }
        if (w < 200 && h < 200) score -= 40.0
    }
    return score
}

/** Lowercase name tokens (letters/digits), length ≥ 3, ASCII-folded. */
fun artistNameTokens(name: String): List<String> =
    name.lowercase()
        .split(Regex("""[^\p{L}\p{N}]+"""))
        .filter { it.isNotEmpty() }
        .map { foldDiacritics(it) }
        .filter { it.length >= 3 }

internal fun foldDiacritics(value: String): String =
    java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{M}"""), "")
