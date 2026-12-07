package com.slotify.app.metadata

import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class MetadataManagerFetchTest {

    private fun emptyStore(): MetadataStore = MetadataStore(
        readShard = { null },
        writeShard = { _, _ -> },
        now = { 0L },
    )

    private class FakeProvider(
        override val id: String,
        private val body: suspend (MetadataFetchQuery) -> ProviderFetch?,
    ) : MetadataProvider {
        override suspend fun fetch(query: MetadataFetchQuery): ProviderFetch? = body(query)
    }

    @Test
    fun fetchRunsEnabledPriorityAndNormalizes() = runBlocking {
        val manager = MetadataManager(
            store = emptyStore(),
            sourceStates = {
                listOf(
                    MetadataSourceState(id = "alpha", enabled = true, priority = 0),
                    MetadataSourceState(id = "beta", enabled = true, priority = 1),
                    MetadataSourceState(id = "off", enabled = false, priority = 2),
                    MetadataSourceState(id = "lastfm", enabled = true, priority = 3),
                )
            },
            keys = { MetadataManager.SourceKeys(lastfmApiKey = "test-key") },
        )
        val calls = mutableListOf<String>()
        manager.register(
            FakeProvider("alpha") {
                calls += "alpha"
                ProviderFetch(
                    sourceId = "alpha",
                    title = "Song (Official)",
                    artists = listOf("A", "B"),
                    genres = listOf("Rock"),
                    releaseDate = "1999",
                )
            },
        )
        manager.register(
            FakeProvider("beta") {
                calls += "beta"
                ProviderFetch(sourceId = "beta", title = "Other", artist = "Zed", album = "Beta Album")
            },
        )
        manager.register(
            FakeProvider("off") {
                calls += "off"
                ProviderFetch(sourceId = "off", title = "Nope")
            },
        )
        manager.register(
            FakeProvider("lastfm") {
                calls += "lastfm"
                null
            },
        )

        val (hits, fields) = manager.fetch(MetadataFetchQuery(title = "Song (Official)", artist = "A"))
        assertEquals(listOf("alpha", "beta", "lastfm"), calls)
        assertEquals(2, hits.size)
        assertEquals("Song", fields.title)
        assertEquals("A; B", fields.artist)
        assertEquals("Beta Album", fields.album)
        assertEquals(listOf("rock"), fields.genres)
        assertEquals(1999, fields.year)
    }

    @Test
    fun fetchSkipsSourcesMissingRequiredKey() = runBlocking {
        val manager = MetadataManager(
            store = emptyStore(),
            sourceStates = {
                listOf(
                    MetadataSourceState(id = "musicbrainz", enabled = true, priority = 0),
                    MetadataSourceState(id = "lastfm", enabled = true, priority = 1),
                )
            },
            keys = { MetadataManager.SourceKeys(lastfmApiKey = "") },
        )
        val calls = mutableListOf<String>()
        manager.register(FakeProvider("musicbrainz") {
            calls += "musicbrainz"
            ProviderFetch(sourceId = "musicbrainz", album = "MB Album")
        })
        manager.register(FakeProvider("lastfm") {
            calls += "lastfm"
            null
        })
        val (_, fields) = manager.fetch(MetadataFetchQuery(title = "T", artist = "A"))
        assertEquals(listOf("musicbrainz"), calls)
        assertEquals("MB Album", fields.album)
    }

    @Test
    fun fetchReportsLiveSourceStartsInPriorityOrder() = runBlocking {
        val manager = MetadataManager(
            store = emptyStore(),
            sourceStates = {
                listOf(
                    MetadataSourceState(id = "musicbrainz", enabled = true, priority = 0),
                    MetadataSourceState(id = "deezer", enabled = true, priority = 1),
                    MetadataSourceState(id = "itunes", enabled = true, priority = 2),
                )
            },
        )
        val seen = mutableListOf<String>()
        manager.register(FakeProvider("musicbrainz") {
            ProviderFetch(sourceId = "musicbrainz", album = "A")
        })
        manager.register(FakeProvider("deezer") { null })
        manager.register(FakeProvider("itunes") { null })
        manager.fetch(
            MetadataFetchQuery(title = "T", artist = "A"),
            onSourceStart = { name -> seen += name },
        )
        // Display names, one per sequential step — not a joined multi-name string.
        assertEquals(listOf("MusicBrainz", "Deezer", "iTunes"), seen)
    }

    @Test
    fun fetchStopsEarlyWhenStopWhenSatisfied() = runBlocking {
        val manager = MetadataManager(
            store = emptyStore(),
            sourceStates = {
                listOf(
                    MetadataSourceState(id = "musicbrainz", enabled = true, priority = 0),
                    MetadataSourceState(id = "deezer", enabled = true, priority = 1),
                    MetadataSourceState(id = "itunes", enabled = true, priority = 2),
                )
            },
        )
        val calls = mutableListOf<String>()
        manager.register(FakeProvider("musicbrainz") {
            calls += "musicbrainz"
            ProviderFetch(sourceId = "musicbrainz", album = "Found Album")
        })
        manager.register(FakeProvider("deezer") {
            calls += "deezer"
            ProviderFetch(sourceId = "deezer", album = "Later Album")
        })
        manager.register(FakeProvider("itunes") {
            calls += "itunes"
            ProviderFetch(sourceId = "itunes", album = "Last Album")
        })
        val (_, fields) = manager.fetch(
            MetadataFetchQuery(title = "T", artist = "A"),
            stopWhen = { f -> f.album.isNotBlank() },
        )
        assertEquals(listOf("musicbrainz"), calls)
        assertEquals("Found Album", fields.album)
    }

    @Test
    fun loadStillWorksAfterFetchSetup() {
        val store = emptyStore()
        store.put(TrackMetadata(trackKey = "x", title = "X"))
        val manager = MetadataManager(store = store)
        assertEquals("X", manager.load("x")?.title)
    }
}
