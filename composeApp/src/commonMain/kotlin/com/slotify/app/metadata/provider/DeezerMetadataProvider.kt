package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue

/**
 * Deezer public search — album art, album title, track metadata. No API key.
 */
class DeezerMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(100),
) : MetadataProvider {
    override val id: String = "deezer"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!query.wantAlbumArt && !query.wantTrackMetadata && !query.wantGenres) return null
        val title = query.title.trim()
        val artist = query.artist.trim()
        if (title.isEmpty()) return null

        val q = if (artist.isNotEmpty()) "$artist $title" else title
        val url = "$BASE/search/track?q=${encodeQueryValue(q)}&limit=10"
        val body = limiter.execute { http.getText(url) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val data = root.optJSONArray("data") ?: return null

        val pool = (0 until data.length()).mapNotNull { data.optJSONObject(it) }
        val hit = pool.firstOrNull { row ->
            val candArtist = row.optJSONObject("artist")?.optString("name").orEmpty()
            if (artist.isNotEmpty()) {
                ProviderMatch.trackMatches(title, artist, row.optString("title"), candArtist)
            } else {
                ProviderMatch.titleMatches(title, row.optString("title"))
            }
        } ?: return null

        val album = hit.optJSONObject("album")
        val albumTitle = album?.optString("title")?.takeIf { it.isNotBlank() }
        val cover = album?.optString("cover_xl")?.takeIf { it.isNotBlank() }
            ?: album?.optString("cover_big")?.takeIf { it.isNotBlank() }
            ?: album?.optString("cover_medium")?.takeIf { it.isNotBlank() }

        return ProviderFetch(
            sourceId = id,
            album = albumTitle,
            artworkUrl = cover,
        )
    }

    /**
     * Artist photo via public search (no key) — alternate when Last.fm /
     * Wikipedia / Wikidata miss. Exact name match first, else first hit.
     */
    suspend fun fetchArtistPhoto(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return null
        val url = "$BASE/search/artist?q=${encodeQueryValue(n)}&limit=5"
        val body = limiter.execute { http.getText(url) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val data = root.optJSONArray("data") ?: return null
        val artists = (0 until data.length()).mapNotNull { data.optJSONObject(it) }
        val hit = artists.firstOrNull { it.optString("name").equals(n, ignoreCase = true) }
            ?: artists.firstOrNull() ?: return null
        return hit.optString("picture_xl").takeIf { it.isNotBlank() }
            ?: hit.optString("picture_big").takeIf { it.isNotBlank() }
            ?: hit.optString("picture_medium").takeIf { it.isNotBlank() }
    }

    companion object {
        const val BASE = "https://api.deezer.com"
    }
}
