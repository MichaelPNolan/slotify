package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue

/**
 * Discogs release search — album-name fallback when token present.
 * Blank token → unavailable (same as landofoz isAvailable=false).
 */
class DiscogsMetadataProvider(
    private val token: () -> String,
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(1_100),
) : MetadataProvider {
    override val id: String = "discogs"

    override fun isAvailable(): Boolean = token().isNotBlank()

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!isAvailable() || !query.wantTrackMetadata) return null
        val title = query.title.trim()
        val artist = query.artist.trim()
        if (title.isEmpty()) return null

        val headers = mapOf("Authorization" to "Discogs token=${token().trim()}")
        val q = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ")
        val url = "$BASE/database/search?type=release&q=${encodeQueryValue(q)}&per_page=10"
        val body = limiter.execute { http.getText(url, headers) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val results = root.optJSONArray("results") ?: return null

        val pool = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
        val hit = pool.firstOrNull { row ->
            val candTitle = row.optString("title")
            // Discogs titles often are "Artist - Album".
            val parts = candTitle.split(" - ", limit = 2)
            val albumPart = if (parts.size == 2) parts[1] else candTitle
            val artistPart = if (parts.size == 2) parts[0] else artist
            ProviderMatch.trackMatches(title, artist, albumPart, artistPart) ||
                ProviderMatch.titleMatches(title, albumPart)
        } ?: return null

        val candTitle = hit.optString("title")
        val parts = candTitle.split(" - ", limit = 2)
        val album = (if (parts.size == 2) parts[1] else candTitle).trim().ifBlank { return null }
        if (isCompilationLike(album)) return null

        val year = hit.optString("year").takeIf { it.length == 4 }?.toIntOrNull()
        return ProviderFetch(
            sourceId = id,
            album = album,
            year = year,
        )
    }

    private fun isCompilationLike(name: String): Boolean =
        Regex("""(?i)\b(best of|greatest|hits|compilation)\b""").containsMatchIn(name)

    companion object {
        const val BASE = "https://api.discogs.com"
    }
}
