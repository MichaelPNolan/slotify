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
 * Wikidata — artist photo via sitelink to Wikipedia + image property.
 * No key. Used for artist browse photo when Last.fm misses.
 */
class WikidataMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(100),
) : MetadataProvider {
    override val id: String = "wikidata"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? = null

    /** Resolve artist name → Commons/Wikimedia image URL (P18) via wbsearchentities + claims. */
    suspend fun fetchArtistPhoto(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return null
        val searchUrl =
            "$BASE/w/api.php?action=wbsearchentities&search=${encodeQueryValue(n)}" +
                "&language=en&uselang=en&limit=5&format=json"
        val body = limiter.execute {
            http.getText(searchUrl, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val search = root.optJSONArray("search") ?: return null
        val hit = (0 until search.length()).mapNotNull { search.optJSONObject(it) }
            .firstOrNull {
                it.optString("label").equals(n, ignoreCase = true) ||
                    it.optString("label").startsWith(n, ignoreCase = true)
            } ?: return null
        val qid = hit.optString("id")
        if (qid.isEmpty()) return null

        val entityUrl = "$BASE/w/api.php?action=wbgetentities&ids=${encodeQueryValue(qid)}" +
            "&props=claims&format=json"
        val ebody = limiter.execute {
            http.getText(entityUrl, mapOf("User-Agent" to USER_AGENT))
        }
        val etext = (ebody as? MetadataHttpResult.Ok)?.body ?: return null
        val entity = runCatching { JSONObject(etext) }
            .getOrNull()?.optJSONObject("entities")?.optJSONObject(qid) ?: return null
        val p18 = entity.optJSONObject("claims")?.optJSONArray("P18")?.optJSONObject(0)
            ?.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")
            ?.optString("text") ?: return null
        if (p18.isBlank()) return null
        val file = p18.replace(' ', '_')
        return "https://commons.wikimedia.org/wiki/Special:FilePath/${encodeQueryValue(file)}?width=800"
    }

    companion object {
        const val BASE = "https://www.wikidata.org"
        const val USER_AGENT = "Slotify/0.4.3 (local music player; metadata)"
    }
}
