package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue

/**
 * Thai Music Timeline — Thai track metadata only (title/year/disambiguation URL).
 * Bearer key; blank key → unavailable. Sandbox ≈10 req/min → 6s limiter.
 */
class ThaiMusicTimelineMetadataProvider(
    private val apiKey: () -> String,
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(6_000),
) : MetadataProvider {
    override val id: String = "thaimus"

    override fun isAvailable(): Boolean = apiKey().isNotBlank()

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!isAvailable()) return null
        if (!query.isThai && !looksThai(query.title) && !looksThai(query.artist)) return null
        if (!query.wantTrackMetadata) return null

        val key = apiKey().trim()
        val headers = mapOf("Authorization" to "Bearer $key")
        val q = listOf(query.title.trim(), query.artist.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()
        if (q.isEmpty()) return null

        val searchUrl = "$BASE/search?q=${encodeQueryValue(q)}&limit=8"
        val body = limiter.execute { http.getText(searchUrl, headers) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val hits = ThaiMusicTimelineJson.extractHits(root)
        val songHits = hits.filter { h ->
            val type = h.optString("type")
            type.isBlank() || type.equals("song", true) || type.equals("track", true)
        }
        if (songHits.isEmpty()) return null

        val preferred = songHits.firstOrNull { h ->
            val th = h.optString("title_th")
            th.isNotBlank() && query.title.contains(th)
        } ?: songHits.first()
        val slug = preferred.optString("slug")
        if (slug.isEmpty()) return null

        val detailUrl = "$BASE/songs/${encodeQueryValue(slug)}"
        val detailBody = limiter.execute { http.getText(detailUrl, headers) }
        val detailText = (detailBody as? MetadataHttpResult.Ok)?.body
        val detail = detailText?.let {
            runCatching { org.json.JSONObject(it) }.getOrNull()?.optJSONObject("data")
        }

        val titleTh = detail?.optString("title_th")?.takeIf { it.isNotBlank() }
            ?: preferred.optString("title_th").takeIf { it.isNotBlank() }
        val titleEn = detail?.optString("title_en")?.takeIf { it.isNotBlank() }
            ?: preferred.optString("title_en").takeIf { it.isNotBlank() }
        val artistTh = ThaiMusicTimelineJson.firstArtistTh(detail ?: preferred)
        val year = ThaiMusicTimelineJson.yearCe(detail)
            ?: ThaiMusicTimelineJson.yearCe(preferred)
        val pageUrl = detail?.optString("url")?.takeIf { it.isNotBlank() }
            ?: preferred.optString("url").takeIf { it.isNotBlank() }
            ?: "https://thaimusictimeline.com/song/$slug"

        val base = listOfNotNull(
            titleTh,
            titleEn?.takeIf { it != titleTh },
            artistTh?.let { "[$it]" },
            year?.let { "($it)" },
        ).joinToString(" ").trim()
        val disambiguation = listOfNotNull(base.ifBlank { null }, pageUrl).joinToString(" ")

        return ProviderFetch(
            sourceId = id,
            disambiguation = disambiguation,
            year = year,
            thaiSourceUrl = pageUrl,
        )
    }

    private fun looksThai(s: String): Boolean =
        s.any { it.code in 0x0E00..0x0E7F }

    companion object {
        const val BASE = "https://thaimusictimeline.com/api/v1"
        const val FLAG_IS_THAI = "isThai"
    }
}

/**
 * JSON shape helpers for Thai Music Timeline responses (our own parsers —
 * not the old vendored landofoz client). Exposed for unit tests.
 */
internal object ThaiMusicTimelineJson {
    /** Search/detail `data` as array, object-with-lists, or a single object. */
    fun extractHits(root: org.json.JSONObject): List<org.json.JSONObject> {
        val data = root.opt("data") ?: return emptyList()
        return when (data) {
            is org.json.JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }
            is org.json.JSONObject -> {
                for (key in listOf("songs", "results", "items", "data", "tracks")) {
                    val arr = data.optJSONArray(key) ?: continue
                    return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }
                if (data.has("slug")) listOf(data) else emptyList()
            }
            else -> emptyList()
        }
    }

    fun firstArtistTh(o: org.json.JSONObject): String? {
        val artists = o.optJSONArray("artists")
        if (artists != null) {
            for (i in 0 until artists.length()) {
                val n = artists.optJSONObject(i)?.optString("name_th")?.takeIf { it.isNotBlank() }
                if (n != null) return n
            }
        }
        return o.optString("name_th").takeIf { it.isNotBlank() }
    }

    /** Calendar year from `release.year_ce` or top-level `year_ce`. */
    fun yearCe(detail: org.json.JSONObject?): Int? {
        val fromRelease = detail?.optJSONObject("release")?.optInt("year_ce", -1) ?: -1
        if (fromRelease > 0) return fromRelease
        val top = detail?.optInt("year_ce", -1) ?: -1
        return top.takeIf { it > 0 }
    }

    /** MusicBrainz id from detail `ids.musicbrainz` when present. */
    fun musicbrainzId(detail: org.json.JSONObject?): String? =
        detail?.optJSONObject("ids")?.optString("musicbrainz")
            ?.takeIf { it.isNotBlank() }
}
