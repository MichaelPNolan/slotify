package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue

/**
 * iTunes Search — album art + album title + genre hint. No API key.
 * Artwork URL upgraded 100x100 → 1200x1200 (same trick as vendored client).
 */
class ITunesMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(3_000),
) : MetadataProvider {
    override val id: String = "itunes"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!query.wantAlbumArt && !query.wantTrackMetadata && !query.wantGenres) return null
        val term = listOf(query.title, query.artist, query.album)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .trim()
        if (term.isEmpty()) return null

        val url =
            "$BASE/search?media=music&entity=song&country=us&term=${encodeQueryValue(term)}&limit=12"
        val body = limiter.execute { http.getText(url) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val results = root.optJSONArray("results") ?: return null

        val title = query.title.trim()
        val artist = query.artist.trim()
        val candidates = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
        val song = candidates.firstOrNull { row ->
            row.optString("wrapperType") == "track" &&
                ProviderMatch.trackMatches(
                    title,
                    artist,
                    row.optString("trackName"),
                    row.optString("artistName"),
                )
        } ?: candidates.firstOrNull { row ->
            row.optString("wrapperType") == "track" &&
                ProviderMatch.titleMatches(title, row.optString("trackName"))
        } ?: return null

        val art = song.optString("artworkUrl100").takeIf { it.isNotBlank() }
            ?.replace("100x100bb", "1200x1200bb")
        val album = song.optString("collectionName").takeIf { it.isNotBlank() }
        val genre = song.optString("primaryGenreName").takeIf { it.isNotBlank() }
        if (art == null && album == null && genre == null) return null

        return ProviderFetch(
            sourceId = id,
            album = album,
            artworkUrl = art,
            genres = listOfNotNull(genre),
        )
    }

    companion object {
        const val BASE = "https://itunes.apple.com"
    }
}
