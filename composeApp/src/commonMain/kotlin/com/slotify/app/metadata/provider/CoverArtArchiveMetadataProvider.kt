package com.slotify.app.metadata.provider

import com.slotify.app.metadata.MetadataFetchQuery
import com.slotify.app.metadata.MetadataHttpResult
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.metadata.MetadataProvider
import com.slotify.app.metadata.MetadataRateLimiter
import com.slotify.app.metadata.ProviderFetch
import com.slotify.app.metadata.encodeQueryValue

/**
 * Cover Art Archive — front cover via MusicBrainz release / release-group id.
 * No key. Resolves redirect to archive.org URL (does not download the image).
 *
 * Without a pre-resolved MBID in the query, this provider returns null in S8b
 * (identity resolution lands with the MB port). Album art still comes from
 * iTunes / Deezer / Last.fm / MB-linked paths.
 */
class CoverArtArchiveMetadataProvider(
    private val http: MetadataHttpClient,
    private val limiter: MetadataRateLimiter = MetadataRateLimiter(1_000),
    /** Optional: resolve release-group from title+artist when no MBID given. */
    private val releaseGroupLookup: (suspend (title: String, artist: String) -> String?)? = null,
) : MetadataProvider {
    override val id: String = "coverartarchive"

    override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? {
        if (!query.wantAlbumArt) return null
        val title = query.title.trim()
        val artist = query.artist.trim()

        val groupId = releaseGroupLookup?.invoke(title, artist)
        if (groupId.isNullOrBlank()) return null

        val url = "$BASE/release-group/${encodeQueryValue(groupId)}/front-1200"
        val result = limiter.execute { http.getFinalUrl(url) }
        val finalUrl = (result as? MetadataHttpResult.Ok)?.body ?: return null
        // 404 surfaces as ClientError — no art.
        if (finalUrl.isBlank()) return null
        return ProviderFetch(sourceId = id, artworkUrl = finalUrl)
    }

    companion object {
        const val BASE = "https://coverartarchive.org"
    }
}
