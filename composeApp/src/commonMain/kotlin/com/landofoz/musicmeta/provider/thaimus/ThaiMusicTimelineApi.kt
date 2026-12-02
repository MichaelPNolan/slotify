package com.landofoz.musicmeta.provider.thaimus

import com.landofoz.musicmeta.http.HttpClient
import com.landofoz.musicmeta.http.RateLimiter
import com.landofoz.musicmeta.http.bodyOrThrowAuthOrTransient
import com.landofoz.musicmeta.provider.encodeQueryValue
import org.json.JSONArray
import org.json.JSONObject

/** One song/artist hit from `GET /api/v1/search`. */
internal data class ThaiSearchHit(
    val slug: String,
    val titleTh: String?,
    val titleEn: String?,
    val artistTh: String?,
    val type: String?,
    val url: String?,
)

/** Song detail from `GET /api/v1/songs/{slug}` (docs sample shape). */
internal data class ThaiSongDetail(
    val slug: String,
    val titleTh: String?,
    val titleEn: String?,
    val yearCe: Int?,
    val artistTh: String?,
    val artistEn: String?,
    val url: String?,
    val musicbrainzId: String?,
    val wikidataId: String?,
)

/**
 * Thai Music Timeline API client (https://thaimusictimeline.com/api/v1).
 * Bearer key only (never query string). Sandbox ≈ 10 req/min — limiter 6s.
 */
internal class ThaiMusicTimelineApi(
    private val apiKeyProvider: () -> String,
    private val httpClient: HttpClient,
    private val rateLimiter: RateLimiter,
) {
    constructor(apiKey: String, httpClient: HttpClient, rateLimiter: RateLimiter) :
        this({ apiKey }, httpClient, rateLimiter)

    private fun authHeaders(): Map<String, String>? {
        val key = apiKeyProvider().trim()
        if (key.isEmpty()) return null
        return mapOf("Authorization" to "Bearer $key")
    }

    suspend fun search(query: String, limit: Int = 10): List<ThaiSearchHit> {
        val headers = authHeaders() ?: return emptyList()
        val q = encodeQueryValue(query)
        val url = "$BASE/search?q=$q&limit=${limit.coerceIn(1, 20)}"
        val json = rateLimiter.execute {
            httpClient.fetchJsonResult(url, headers).bodyOrThrowAuthOrTransient()
        } ?: return emptyList()
        return parseSearch(json)
    }

    suspend fun getSong(slug: String): ThaiSongDetail? {
        val headers = authHeaders() ?: return null
        val safeSlug = encodeQueryValue(slug)
        val url = "$BASE/songs/$safeSlug"
        val json = rateLimiter.execute {
            httpClient.fetchJsonResult(url, headers).bodyOrThrowAuthOrTransient()
        } ?: return null
        return parseSongDetail(json)
    }

    companion object {
        const val BASE = "https://thaimusictimeline.com/api/v1"

        /**
         * Flexible search payload: docs show endpoint + sample *detail* only.
         * Accepts `data` as array, or object with `songs`/`results`/`items`/`data`.
         */
        internal fun parseSearch(root: JSONObject): List<ThaiSearchHit> {
            val data = root.opt("data") ?: return emptyList()
            val items = when (data) {
                is JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                is JSONObject -> extractList(data)
                else -> emptyList()
            }
            return items.mapNotNull { parseHit(it) }
        }

        private fun extractList(data: JSONObject): List<JSONObject> {
            for (key in listOf("songs", "results", "items", "data", "tracks")) {
                val arr = data.optJSONArray(key) ?: continue
                return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            }
            // Single object hit
            if (data.has("slug")) return listOf(data)
            return emptyList()
        }

        private fun parseHit(o: JSONObject): ThaiSearchHit? {
            val slug = o.optString("slug").takeIf { it.isNotBlank() } ?: return null
            val artists = o.optJSONArray("artists")
            val artistTh = artists?.let { firstArtistName(it, "name_th") }
                ?: o.optString("name_th").takeIf { it.isNotBlank() }
            return ThaiSearchHit(
                slug = slug,
                titleTh = o.optString("title_th").takeIf { it.isNotBlank() },
                titleEn = o.optString("title_en").takeIf { it.isNotBlank() },
                artistTh = artistTh,
                type = o.optString("type").takeIf { it.isNotBlank() }
                    ?: o.optString("kind").takeIf { it.isNotBlank() },
                url = o.optString("url").takeIf { it.isNotBlank() },
            )
        }

        private fun firstArtistName(arr: JSONArray, field: String): String? {
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val n = a.optString(field).takeIf { it.isNotBlank() }
                if (n != null) return n
            }
            return null
        }

        internal fun parseSongDetail(root: JSONObject): ThaiSongDetail? {
            val data = root.optJSONObject("data") ?: root
            val slug = data.optString("slug").takeIf { it.isNotBlank() } ?: return null
            val release = data.optJSONObject("release")
            val artists = data.optJSONArray("artists")
            val ids = data.optJSONObject("ids")
            val pageUrl = data.optString("url").takeIf { it.isNotBlank() }
                ?: data.optString("song_url").takeIf { it.isNotBlank() }
            return ThaiSongDetail(
                slug = slug,
                titleTh = data.optString("title_th").takeIf { it.isNotBlank() },
                titleEn = data.optString("title_en").takeIf { it.isNotBlank() },
                yearCe = release?.optInt("year_ce", -1)?.takeIf { it > 0 }
                    ?: data.optInt("year_ce", -1).takeIf { it > 0 },
                artistTh = artists?.let { firstArtistName(it, "name_th") },
                artistEn = artists?.let { firstArtistName(it, "name_en") },
                url = pageUrl,
                musicbrainzId = ids?.optString("musicbrainz")?.takeIf { it.isNotBlank() },
                wikidataId = ids?.optString("wikidata")?.takeIf { it.isNotBlank() },
            )
        }
    }
}
