package com.slotify.app.metadata

import com.slotify.app.metadata.provider.CoverArtArchiveMetadataProvider
import com.slotify.app.metadata.provider.DeezerMetadataProvider
import com.slotify.app.metadata.provider.DiscogsMetadataProvider
import com.slotify.app.metadata.provider.ITunesMetadataProvider
import com.slotify.app.metadata.provider.LastFmMetadataProvider
import com.slotify.app.metadata.provider.LrcLibMetadataProvider
import com.slotify.app.metadata.provider.MusicBrainzMetadataProvider
import com.slotify.app.metadata.provider.ThaiMusicTimelineMetadataProvider
import com.slotify.app.metadata.provider.WikidataMetadataProvider
import com.slotify.app.metadata.provider.WikipediaMetadataProvider
import com.slotify.app.metadata.provider.ArtistWikiPage

/**
 * Builds a [MetadataManager] with the S8b provider set (sequential, non-ktor HTTP).
 * Keys are read live from settings via [MetadataManager.SourceKeys].
 */
fun createMetadataManager(
    store: MetadataStore,
    sourceStates: () -> List<MetadataSourceState>,
    keys: () -> MetadataManager.SourceKeys,
): MetadataManager {
    val http = MetadataHttpClient(
        userAgent = "Slotify/0.6.1 (local music player; metadata speed-tuned)",
        timeoutMs = 5_000,
        maxRetries = 1,
    )
    val manager = MetadataManager(
        store = store,
        sourceStates = sourceStates,
        keys = keys,
    )
    manager.register(LrcLibMetadataProvider(http))
    manager.register(ITunesMetadataProvider(http))
    manager.register(DeezerMetadataProvider(http))
    manager.register(MusicBrainzMetadataProvider(http))
    manager.register(
        LastFmMetadataProvider(
            apiKey = { keys().lastfmApiKey },
            http = http,
        ),
    )
    manager.register(
        ThaiMusicTimelineMetadataProvider(
            apiKey = { keys().thaimusApiKey },
            http = http,
        ),
    )
    manager.register(
        DiscogsMetadataProvider(
            token = { keys().discogsToken },
            http = http,
        ),
    )
    manager.register(CoverArtArchiveMetadataProvider(http))
    // Default limiter = WikipediaHostLimiter (shared with ArtistBrowseClients).
    manager.register(WikipediaMetadataProvider(http))
    manager.register(WikidataMetadataProvider(http))
    return manager
}

/** Artist-browse helpers that need key/live HTTP outside the track fetch path. */
class ArtistBrowseClients(
    keys: () -> MetadataManager.SourceKeys,
) {
    private val http = MetadataHttpClient(
        userAgent = "Slotify/0.6.1 (local music player; artist browse)",
        timeoutMs = 5_000,
        maxRetries = 1,
    )
    private val lastFm = LastFmMetadataProvider({ keys().lastfmApiKey }, http)
    // Shared WikipediaHostLimiter — same queue as MetadataManager’s Wikipedia.
    private val wikipedia = WikipediaMetadataProvider(http)
    private val wikidata = WikidataMetadataProvider(http)
    private val deezer = DeezerMetadataProvider(http)

    suspend fun lastFmArtist(name: String): Pair<String?, String?>? = lastFm.fetchArtist(name)
    suspend fun wikipediaPage(
        name: String,
        priority: MetadataPriority = MetadataPriority.Background,
    ): ArtistWikiPage? = wikipedia.fetchArtistPage(name, priority)
    suspend fun wikidataPhoto(name: String): String? = wikidata.fetchArtistPhoto(name)
    suspend fun deezerPhoto(name: String): String? = deezer.fetchArtistPhoto(name)
}
