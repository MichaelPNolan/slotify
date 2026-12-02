package com.landofoz.musicmeta.provider.thaimus

import com.landofoz.musicmeta.EnrichmentData
import com.landofoz.musicmeta.EnrichmentProvider
import com.landofoz.musicmeta.EnrichmentRequest
import com.landofoz.musicmeta.EnrichmentResult
import com.landofoz.musicmeta.EnrichmentType
import com.landofoz.musicmeta.ProviderCapability
import com.landofoz.musicmeta.engine.ConfidenceCalculator
import com.landofoz.musicmeta.http.HttpClient
import com.landofoz.musicmeta.http.RateLimiter

/**
 * Thai Music Timeline (thaimusictimeline.com) — read-only Thai song catalog.
 *
 * Only answers when the request looks Thai: Thai script in title/artist, or
 * the caller set `identifiers.extra["isThai"]="1"` (manual mark / prior detect).
 * Requires a user-supplied API key (`tmt_…` / `tmt_test_…`); blank key →
 * [isAvailable] false → engine skips to other providers.
 *
 * Terms: credit “ข้อมูลจาก thaimusictimeline.com” with a link back — the page
 * URL is appended to [EnrichmentData.TrackMetadata.disambiguation] so the app
 * can store it. The vendor asks keys not ship in public mobile apps; Slotify
 * keeps the key only in local settings the user enters.
 */
public class ThaiMusicTimelineProvider(
    private val apiKeyProvider: () -> String,
    httpClient: HttpClient,
    rateLimiter: RateLimiter,
) : EnrichmentProvider {

    public constructor(apiKey: String, httpClient: HttpClient, rateLimiter: RateLimiter) :
        this({ apiKey }, httpClient, rateLimiter)

    private val api = ThaiMusicTimelineApi(apiKeyProvider, httpClient, rateLimiter)

    override val id: String = "thaimus"
    override val displayName: String = "Thai Music Timeline"
    override val requiresApiKey: Boolean = true
    override val isAvailable: Boolean get() = apiKeyProvider().isNotBlank()

    override val capabilities: List<ProviderCapability> = listOf(
        // Above Last.fm (120) so a Thai track prefers this catalog when keyed.
        ProviderCapability(EnrichmentType.TRACK_METADATA, priority = 130),
    )

    override suspend fun enrich(
        request: EnrichmentRequest,
        type: EnrichmentType,
    ): EnrichmentResult {
        if (!isAvailable) return EnrichmentResult.NotFound(type, id)
        if (type != EnrichmentType.TRACK_METADATA) return EnrichmentResult.NotFound(type, id)
        val track = request as? EnrichmentRequest.ForTrack
            ?: return EnrichmentResult.NotFound(type, id)
        if (!shouldSearch(track)) return EnrichmentResult.NotFound(type, id)

        return try {
            val query = buildString {
                append(track.title.trim())
                if (track.artist.isNotBlank()) {
                    append(' ')
                    append(track.artist.trim())
                }
            }.trim()
            if (query.isEmpty()) return EnrichmentResult.NotFound(type, id)

            val hits = api.search(query, limit = 8)
                .filter {
                    it.type == null ||
                        it.type.equals("song", true) ||
                        it.type.equals("track", true)
                }
            if (hits.isEmpty()) return EnrichmentResult.NotFound(type, id)

            val preferred = hits.firstOrNull { h ->
                h.titleTh?.let { thai -> query.contains(thai) } == true
            } ?: hits.first()

            val detail = api.getSong(preferred.slug)
            val titleTh = detail?.titleTh ?: preferred.titleTh
            val titleEn = detail?.titleEn ?: preferred.titleEn
            val artistTh = detail?.artistTh ?: preferred.artistTh
            val year = detail?.yearCe
            val pageUrl = detail?.url ?: preferred.url
                ?: "https://thaimusictimeline.com/song/${preferred.slug}"

            val base = listOfNotNull(
                titleTh,
                titleEn?.takeIf { it != titleTh },
                artistTh?.let { "[$it]" },
                year?.let { "($it)" },
            ).joinToString(" ").trim()
            val disambiguation = (listOfNotNull(base.ifBlank { null }, pageUrl)
                .joinToString(" "))

            val meta = EnrichmentData.TrackMetadata(
                albumTitle = null,
                disambiguation = disambiguation,
            )
            EnrichmentResult.Success(
                type = type,
                data = meta,
                provider = id,
                confidence = ConfidenceCalculator.fuzzyMatch(hasArtistMatch = artistTh != null),
            )
        } catch (e: Exception) {
            mapError(type, e)
        }
    }

    private fun shouldSearch(track: EnrichmentRequest.ForTrack): Boolean {
        if (track.identifiers.extra[FLAG_IS_THAI] == "1") return true
        return looksThaiText(track.title) || looksThaiText(track.artist)
    }

    private fun looksThaiText(s: String): Boolean {
        if (s.isEmpty()) return false
        for (ch in s) {
            if (ch.code in 0x0E00..0x0E7F) return true
        }
        return false
    }

    public companion object {
        /** [EnrichmentIdentifiers.extra] key meaning “treat this request as Thai”. */
        public const val FLAG_IS_THAI: String = "isThai"
    }
}
