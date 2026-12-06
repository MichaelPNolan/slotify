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
 * Last.fm — track/album info (album name, tags/genres, artwork) and
 * artist bio/photo for browse. Requires API key (blank → unavailable).
 */
class LastFmMetadataProvider(
    private val apiKey: () -> String,
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(200),
) : MetadataProvider {
    override val id: String = "lastfm"

    override fun isAvailable(): Boolean = apiKey().isNotBlank()

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!isAvailable()) return null
        val key = apiKey().trim()
        val title = query.title.trim()
        val artist = query.artist.trim()

        // Track path: album + tags.
        if (title.isNotEmpty() && artist.isNotEmpty() &&
            (query.wantTrackMetadata || query.wantGenres || query.wantAlbumArt)
        ) {
            val url = "$BASE/?method=track.getInfo&track=${encodeQueryValue(title)}" +
                "&artist=${encodeQueryValue(artist)}&api_key=${encodeQueryValue(key)}&format=json"
            val body = limiter.execute { http.getText(url) }
            val text = (body as? MetadataHttpResult.Ok)?.body
            val track = text?.let {
                runCatching { JSONObject(it) }.getOrNull()?.optJSONObject("track")
            }
            if (track != null) {
                val album = track.optJSONObject("album")
                val albumTitle = album?.optString("name")?.takeIf { it.isNotBlank() }
                val art = largestImage(album)
                val toptags = track.optJSONObject("toptags")?.optJSONArray("tag")
                val genres = (0 until (toptags?.length() ?: 0))
                    .mapNotNull { toptags?.optJSONObject(it)?.optString("name") }
                    .filter { it.isNotBlank() }
                    .take(6)
                if (albumTitle != null || art != null || genres.isNotEmpty()) {
                    return ProviderFetch(
                        sourceId = id,
                        album = albumTitle,
                        artworkUrl = art,
                        genres = genres,
                    )
                }
            }

            // Album method fallback when track.getInfo misses.
            val albumName = query.album?.trim().orEmpty()
            if (albumName.isNotEmpty() && query.wantTrackMetadata) {
                val aurl = "$BASE/?method=album.getinfo&album=${encodeQueryValue(albumName)}" +
                    "&artist=${encodeQueryValue(artist)}&api_key=${encodeQueryValue(key)}&format=json"
                val abody = limiter.execute { http.getText(aurl) }
                val atext = (abody as? MetadataHttpResult.Ok)?.body
                val alb = atext?.let {
                    runCatching { JSONObject(it) }.getOrNull()?.optJSONObject("album")
                }
                if (alb != null) {
                    val tags = alb.optJSONObject("tags")?.optJSONArray("tag")
                    val genres = (0 until (tags?.length() ?: 0))
                        .mapNotNull { tags?.optJSONObject(it)?.optString("name") }
                        .filter { it.isNotBlank() }
                        .take(6)
                    val albumTitle = alb.optString("name").takeIf { it.isNotBlank() }
                    val art = largestImage(alb)
                    if (albumTitle != null || art != null || genres.isNotEmpty()) {
                        return ProviderFetch(
                            sourceId = id,
                            album = albumTitle,
                            artworkUrl = art,
                            genres = genres,
                        )
                    }
                }
            }
        }

        // Artist-only path (browse photo/bio) when no track title.
        if (title.isEmpty() && artist.isNotEmpty() && (query.wantArtistPhoto || query.wantArtistBio)) {
            val url = "$BASE/?method=artist.getInfo&artist=${encodeQueryValue(artist)}" +
                "&api_key=${encodeQueryValue(key)}&format=json"
            val body = limiter.execute { http.getText(url) }
            val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
            val a = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("artist") ?: return null
            // Artist lookup uses dedicated fields via fetchArtist — return art only if requested.
            val art = if (query.wantArtistPhoto) largestImage(a) else null
            val bio = a.optJSONObject("bio")?.optString("summary")?.takeIf { it.isNotBlank() }
            if (art == null && bio == null) return null
            // Encode bio into disambiguation slot? Manager has no bio field — use lyrics? No.
            // Artist browse goes through fetchArtistLookup, not this track fetch.
            if (art != null) return ProviderFetch(sourceId = id, artworkUrl = art)
        }

        return null
    }

    /** Extra entry point for artist browse (photo + bio text). */
    suspend fun fetchArtist(name: String): Pair<String?, String?>? {
        if (!isAvailable()) return null
        val n = name.trim()
        if (n.isEmpty()) return null
        val url = "$BASE/?method=artist.getInfo&artist=${encodeQueryValue(n)}" +
            "&api_key=${encodeQueryValue(apiKey().trim())}&format=json"
        val body = limiter.execute { http.getText(url) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val artist = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("artist") ?: return null
        val photo = largestImage(artist)
        val bio = artist.optJSONObject("bio")?.optString("summary")?.takeIf { it.isNotBlank() }
        if (photo == null && bio == null) return null
        return photo to bio
    }

    private fun largestImage(obj: JSONObject?): String? {
        val arr = obj?.optJSONArray("image") ?: return null
        val rank = mapOf("small" to 1, "medium" to 2, "large" to 3, "extralarge" to 4, "mega" to 5)
        var best: String? = null
        var bestRank = 0
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val url = e.optString("#text").takeIf { it.isNotBlank() } ?: continue
            val path = url.substringAfter("://", "").substringAfter('/').substringBefore('?')
            if (path.isEmpty() || !path.contains('.')) continue // skip default avatars
            val r = rank[e.optString("size")] ?: 0
            if (r >= bestRank) {
                bestRank = r
                best = url
            }
        }
        return best
    }

    companion object {
        const val BASE = "https://ws.audioscrobbler.com/2.0"
    }
}
