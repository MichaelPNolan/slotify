package com.slotify.app.metadata

import com.landofoz.musicmeta.EnrichmentConfig
import com.landofoz.musicmeta.EnrichmentEngine
import com.landofoz.musicmeta.EnrichmentIdentifiers
import com.landofoz.musicmeta.EnrichmentType
import com.landofoz.musicmeta.http.DefaultHttpClient
import com.landofoz.musicmeta.http.RateLimiter
import com.landofoz.musicmeta.provider.coverartarchive.CoverArtArchiveProvider
import com.landofoz.musicmeta.provider.deezer.DeezerProvider
import com.landofoz.musicmeta.provider.itunes.ITunesProvider
import com.landofoz.musicmeta.provider.lrclib.LrcLibProvider
import com.landofoz.musicmeta.provider.musicbrainz.MusicBrainzProvider
import com.landofoz.musicmeta.trackProfile
import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata

/**
 * Remaster/version suffixes that wreck provider search — "Smoke On The
 * Water - 2024 Remaster" must query as "Smoke On The Water". Applied to
 * queries only; stored titles stay verbatim.
 */
private val versionJunk = Regex(
    """\s*[\[(]\s*(?:\d{4}\s*)?remaster(?:ed)?(?:\s*\d{4})?\s*[)\]]""" +
        """|\s*[-–—]\s*(?:\d{4}\s*)?(?:remaster(?:ed)?(?:\s*\d{4})?(?:\s*mix)?|quadrophonic(?:\s*version)?|album version|radio edit|mono mix|stereo mix)\s*$""" +
        """|\s*[-–—]\s*(?:19|20)\d{2}\s*$""",
    RegexOption.IGNORE_CASE,
)

/** [raw] with remaster/version suffixes stripped for querying (stable loop). */
internal fun searchTitle(raw: String): String {
    var t = raw.trim()
    while (true) {
        val next = versionJunk.replace(t, "")
            .trim().trimEnd('-', '–', '(', '[').trim()
        if (next == t) return t.ifBlank { raw }
        t = next
    }
}

/** Which art provider a URL came from (host-based), or null when unknown. */
fun artworkProviderOf(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val host = url.substringAfter("://", "").substringBefore('/').lowercase()
    return when {
        "archive.org" in host || "coverartarchive" in host -> "coverartarchive"
        "mzstatic" in host || "itunes" in host -> "itunes"
        "dzcdn" in host || "deezer" in host -> "deezer"
        else -> null
    }
}

/** Result of an alternate-source artwork fetch. */
data class ArtworkRefetch(
    val artworkUrl: String,
    val provider: String,
    val albumTitle: String?,
)

/**
 * Keyless metadata enrichment through the vendored musicmeta engine —
 * MusicBrainz (identity), Cover Art Archive (artwork), LRCLIB (lyrics),
 * iTunes (artwork fallback). Every failure is silent: callers get null.
 */
class MusicMetaService(private val store: MetadataStore) {

    private fun buildEngine(config: EnrichmentConfig = EnrichmentConfig()): EnrichmentEngine {
        val http = DefaultHttpClient(userAgent = "Slotify/0.2 (local music player)")
        return EnrichmentEngine.Builder()
            .addProvider(MusicBrainzProvider(http, RateLimiter(1_100)))
            .addProvider(CoverArtArchiveProvider(http, RateLimiter(1_000)))
            .addProvider(LrcLibProvider(http, RateLimiter(1_000)))
            .addProvider(ITunesProvider(http, RateLimiter(3_000)))
            // Keyless third art source (album covers; personal-use terms).
            .addProvider(DeezerProvider(http))
            .config(config)
            .build()
    }

    private val engine: EnrichmentEngine by lazy { buildEngine() }

    private val wanted = setOf(
        EnrichmentType.ALBUM_ART,
        EnrichmentType.LYRICS_PLAIN,
        EnrichmentType.LYRICS_SYNCED,
        EnrichmentType.GENRE,
        EnrichmentType.TRACK_METADATA,
    )

    /**
     * Fetch metadata for a track and persist it to [store].
     * Returns the stored entry, or null when enrichment fails entirely.
     */
    suspend fun enrichTrack(
        trackKey: String,
        title: String,
        artist: String,
        album: String? = null,
        isrc: String = "",
    ): TrackMetadata? = try {
        val profile = engine.trackProfile(
            title = searchTitle(title),
            artist = artist,
            album = album,
            // ISRC pins MusicBrainz to the exact recording — without it the
            // search lands on various-artists compilations and their covers.
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = wanted,
        )
        val lyrics = profile.lyrics
        // Caller context is the matched file's tags (ground truth when we
        // have them); the provider-confirmed title fills the gaps — Spotify
        // rows often carry no album at all.
        val albumTitle = album?.takeIf { it.isNotBlank() }
            ?: profile.trackMetadata?.albumTitle?.takeIf { it.isNotBlank() }
        store.put(
            TrackMetadata(
                trackKey = trackKey,
                isrc = isrc,
                title = title,
                artist = artist,
                album = albumTitle ?: "",
                artworkUrl = profile.artwork?.url,
                artworkProvider = artworkProviderOf(profile.artwork?.url),
                lyrics = lyrics?.syncedLyrics ?: lyrics?.plainLyrics,
                genres = profile.genres.map { it.name },
            ),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Re-fetch artwork from the provider that did NOT supply the rejected
     * image (priority override + forceRefresh). Also returns a fresh album
     * title when the alternate pass finds one. Null when nothing new.
     */
    suspend fun refetchArtworkDifferentSource(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
        triedProvider: String,
    ): ArtworkRefetch? = try {
        val artProviders = listOf("coverartarchive", "itunes", "deezer")
        val idx = artProviders.indexOf(triedProvider).let { if (it < 0) 0 else it }
        val other = artProviders[(idx + 1) % artProviders.size]
        val alternate = buildEngine(
            EnrichmentConfig(
                minConfidence = 0.35f,
                priorityOverrides = mapOf(
                    other to mapOf(EnrichmentType.ALBUM_ART to 0),
                    triedProvider to mapOf(EnrichmentType.ALBUM_ART to 100),
                ),
            ),
        )
        val profile = alternate.trackProfile(
            title = searchTitle(title),
            artist = artist,
            album = album,
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = setOf(EnrichmentType.ALBUM_ART, EnrichmentType.TRACK_METADATA),
            forceRefresh = true,
        )
        val url = profile.artwork?.url ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: other,
            albumTitle = profile.trackMetadata?.albumTitle,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * forceRefresh pass over every art provider (Cover Art Archive, iTunes,
     * Deezer) for a track that came back with no artwork at all.
     */
    suspend fun searchArtworkAnywhere(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
    ): ArtworkRefetch? = try {
        // Manual exhaustive pass: accept weaker matches (reject button exists).
        val profile = buildEngine(EnrichmentConfig(minConfidence = 0.35f)).trackProfile(
            title = searchTitle(title),
            artist = artist,
            album = album,
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = setOf(EnrichmentType.ALBUM_ART, EnrichmentType.TRACK_METADATA),
            forceRefresh = true,
        )
        val url = profile.artwork?.url ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: "unknown",
            albumTitle = profile.trackMetadata?.albumTitle,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Fetch only the provider-confirmed album name (TRACK_METADATA — no
     * artwork) and merge it into the stored entry. Null when nothing found.
     */
    suspend fun backfillAlbum(
        trackKey: String,
        title: String,
        artist: String,
        isrc: String,
    ): String? = try {
        val profile = engine.trackProfile(
            title = searchTitle(title),
            artist = artist,
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = setOf(EnrichmentType.TRACK_METADATA),
            forceRefresh = true,
        )
        val albumTitle = profile.trackMetadata?.albumTitle?.takeIf { it.isNotBlank() }
            ?: return null
        store.get(trackKey)?.let { store.put(it.copy(album = albumTitle)) }
        albumTitle
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
