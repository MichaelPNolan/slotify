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
 * LRCLIB — synced/plain lyrics + track album hint. No API key.
 * Sequential S8 port of the reachable landofoz path (search → best hit).
 */
class LrcLibMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(1_000),
) : MetadataProvider {
    override val id: String = "lrclib"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!query.wantLyrics && !query.wantTrackMetadata) return null
        val artist = query.artist.trim()
        val title = query.title.trim()
        if (artist.isEmpty() || title.isEmpty()) return null

        val searchUrl =
            "$BASE/api/search?artist_name=${encodeQueryValue(artist)}&track_name=${encodeQueryValue(title)}"
        val body = limiter.execute { http.getText(searchUrl) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val arr = runCatching { org.json.JSONArray(text) }.getOrNull() ?: return null
        val hits = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i) }
        val best = hits.firstOrNull { hit ->
            ProviderMatch.trackMatches(
                title,
                artist,
                hit.optString("trackName"),
                hit.optString("artistName"),
            )
        } ?: return null

        val lyrics = best.optString("syncedLyrics").takeIf { it.isNotBlank() }
            ?: best.optString("plainLyrics").takeIf { it.isNotBlank() }
        val album = best.optString("albumName").takeIf { it.isNotBlank() }
        if (lyrics == null && album == null && !query.wantLyrics) return null
        if (lyrics == null && album == null) return null

        return ProviderFetch(
            sourceId = id,
            album = album,
            lyrics = lyrics,
        )
    }

    companion object {
        const val BASE = "https://lrclib.net"
    }
}

/** Parse helper shared with tests. */
fun parseLrcLibResult(json: JSONObject): Pair<String?, String?> =
    json.optString("syncedLyrics").takeIf { it.isNotBlank() }?.let { it to null }
        ?: (null to json.optString("plainLyrics").takeIf { it.isNotBlank() })
