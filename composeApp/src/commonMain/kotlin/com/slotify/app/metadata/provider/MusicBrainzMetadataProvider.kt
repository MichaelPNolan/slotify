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
 * MusicBrainz recording/release search — album title, release date, genres, ISRC.
 * Contact User-Agent required by MB policy (set by [MetadataHttpClient] owner).
 * Sequential S8: one recording search per track query; no full identity graph.
 */
class MusicBrainzMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(1_100),
) : MetadataProvider {
    override val id: String = "musicbrainz"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!query.wantTrackMetadata && !query.wantReleaseDate && !query.wantGenres) return null
        val title = query.title.trim()
        val artist = query.artist.trim()
        if (title.isEmpty()) return null

        // Lucene: recording title + artist; optional ISRC pin.
        val terms = buildString {
            append("""recording:"${title.escapeLucene()}"""")
            if (artist.isNotEmpty()) append(""" AND artist:"${artist.escapeLucene()}"""")
            query.isrc.trim().takeIf { it.isNotBlank() }?.let {
                append(" AND isrc:${it.uppercase()}")
            }
        }
        val url = "$BASE/ws/2/recording?query=${encodeQueryValue(terms)}&fmt=json&limit=5"
        val body = limiter.execute {
            http.getText(url, headers = mapOf("User-Agent" to USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val recordings = root.optJSONObject("recordings")?.optJSONArray("recordings") ?: return null

        val pool = (0 until recordings.length()).mapNotNull { recordings.optJSONObject(it) }
        val hit = pool.firstOrNull { rec ->
            val candTitle = rec.optString("title")
            val candArtist = firstArtistCredit(rec)
            when {
                artist.isEmpty() -> ProviderMatch.titleMatches(title, candTitle)
                else -> ProviderMatch.trackMatches(title, artist, candTitle, candArtist)
            }
        } ?: return null

        val firstRelease = hit.optJSONArray("releases")?.optJSONObject(0)
        val album = firstRelease?.optString("title")?.takeIf { it.isNotBlank() }
        val releaseDate = firstRelease?.optString("date")?.takeIf { it.isNotBlank() }
            ?: hit.optString("first-release-date").takeIf { it.isNotBlank() }
        val isrcList = hit.optJSONArray("isrcs")
        val isrc = (0 until (isrcList?.length() ?: 0))
            .mapNotNull { isrcList?.optString(it) }
            .firstOrNull { it.isNotBlank() }

        // Genres from tags on the recording (MB often empty) — leave null when absent.
        val tags = hit.optJSONArray("tags")
        val genres = (0 until (tags?.length() ?: 0)).mapNotNull { tags?.optJSONObject(it)?.optString("name") }
            .filter { it.isNotBlank() }
            .take(6)

        if (album == null && releaseDate == null && genres.isEmpty() && isrc == null) return null

        return ProviderFetch(
            sourceId = id,
            album = album,
            releaseDate = releaseDate,
            genres = genres,
            isrc = isrc ?: query.isrc,
        )
    }

    private fun firstArtistCredit(rec: JSONObject): String {
        val arr = rec.optJSONArray("artist-credit") ?: return ""
        return (0 until arr.length()).joinToString("; ") {
            arr.optJSONObject(it)?.optString("name").orEmpty()
        }.trim()
    }

    private fun String.escapeLucene(): String =
        replace("""\""", """\\\\""").replace("\"", "\\\"")

    companion object {
        const val BASE = "https://musicbrainz.org"
        const val USER_AGENT =
            "Slotify/0.4.0 (local music player; metadata speed-tuned; contact via app settings)"
    }
}
