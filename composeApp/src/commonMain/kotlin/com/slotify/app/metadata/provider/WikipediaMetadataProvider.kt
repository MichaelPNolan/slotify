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
 * Wikipedia — artist bio (and album description when title looks like an album).
 * No key. English API; title = artist name for browse path.
 */
class WikipediaMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(100),
) : MetadataProvider {
    override val id: String = "wikipedia"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        // Track path: not used for album art. Artist bio via fetchArtist.
        if (query.wantArtistBio && query.artist.isNotBlank() && query.title.isBlank()) {
            val bio = fetchArtistBio(query.artist) ?: return null
            // No bio field on ProviderFetch — artist browse uses fetchArtistBio directly.
            return null
        }
        return null
    }

    suspend fun fetchArtistBio(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return null
        // Summary extract by page title = artist name; fallback to search.
        val url = "$BASE/api/rest_v1/page/summary/${encodeQueryValue(n.replace(' ', '_'))}"
        val body = limiter.execute {
            http.getText(url, mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val extract = json.optString("extract").takeIf { it.isNotBlank() } ?: return null
        return extract
    }

    companion object {
        const val BASE = "https://en.wikipedia.org"
        const val USER_AGENT = "Slotify/0.3.8 (local music player; metadata)"
    }
}
