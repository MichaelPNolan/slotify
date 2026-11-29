package com.slotify.app.metadata

import com.landofoz.musicmeta.EnrichmentEngine
import com.landofoz.musicmeta.EnrichmentIdentifiers
import com.landofoz.musicmeta.EnrichmentType
import com.landofoz.musicmeta.http.DefaultHttpClient
import com.landofoz.musicmeta.http.RateLimiter
import com.landofoz.musicmeta.provider.coverartarchive.CoverArtArchiveProvider
import com.landofoz.musicmeta.provider.itunes.ITunesProvider
import com.landofoz.musicmeta.provider.lrclib.LrcLibProvider
import com.landofoz.musicmeta.provider.musicbrainz.MusicBrainzProvider
import com.landofoz.musicmeta.trackProfile
import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata

/**
 * Keyless metadata enrichment through the vendored musicmeta engine —
 * MusicBrainz (identity), Cover Art Archive (artwork), LRCLIB (lyrics),
 * iTunes (artwork fallback). Every failure is silent: callers get null.
 */
class MusicMetaService(private val store: MetadataStore) {

    private val engine: EnrichmentEngine by lazy {
        val http = DefaultHttpClient(userAgent = "Slotify/0.2 (local music player)")
        EnrichmentEngine.Builder()
            .addProvider(MusicBrainzProvider(http, RateLimiter(1_100)))
            .addProvider(CoverArtArchiveProvider(http, RateLimiter(1_000)))
            .addProvider(LrcLibProvider(http, RateLimiter(1_000)))
            .addProvider(ITunesProvider(http, RateLimiter(3_000)))
            .build()
    }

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
            title = title,
            artist = artist,
            album = album,
            // ISRC pins MusicBrainz to the exact recording — without it the
            // search lands on various-artists compilations and their covers.
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = wanted,
        )
        val lyrics = profile.lyrics
        // Provider-confirmed album (TRACK_METADATA: LRCLIB/iTunes/MusicBrainz)
        // beats the caller's guess; our Spotify rows often carry none at all.
        val albumTitle = profile.trackMetadata?.albumTitle?.takeIf { it.isNotBlank() }
            ?: album?.takeIf { it.isNotBlank() }
        store.put(
            TrackMetadata(
                trackKey = trackKey,
                isrc = isrc,
                title = title,
                artist = artist,
                album = albumTitle ?: "",
                artworkUrl = profile.artwork?.url,
                lyrics = lyrics?.syncedLyrics ?: lyrics?.plainLyrics,
                genres = profile.genres.map { it.name },
            ),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
