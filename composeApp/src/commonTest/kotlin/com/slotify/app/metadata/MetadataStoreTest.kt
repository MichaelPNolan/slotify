package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MetadataStoreTest {

    @Test
    fun putAndGetByTrackKey() {
        val store = testMetadataStore(nowValue = 1L)
        assertNull(store.get("k1"))
        val saved = store.put(
            TrackMetadata(trackKey = "k1", title = "Song", artist = "Artist", artworkUrl = "http://x/cover.jpg"),
        )
        assertEquals(1L, saved.fetchedAtEpochMs)
        assertEquals("Song", store.get("k1")?.title)
        assertEquals("http://x/cover.jpg", store.get("k1")?.artworkUrl)
        assertEquals(1, store.cachedTrackCount())
    }

    @Test
    fun roundTripsThroughSql() {
        val store = testMetadataStore(nowValue = 1L)
        store.put(
            TrackMetadata(trackKey = "k2", title = "T", lyrics = "[00:01.00] hi", genres = listOf("rock")),
        )
        val loaded = store.get("k2")
        assertEquals("[00:01.00] hi", loaded?.lyrics)
        assertEquals(listOf("rock"), loaded?.genres)
    }

    @Test
    fun rejectFlagRoundTripsAndClearsUrl() {
        val store = testMetadataStore(nowValue = 1L)
        store.put(TrackMetadata(trackKey = "k9", artworkUrl = "http://x/a.jpg"))
        val rejected = store.get("k9")!!
            .copy(
                artworkUrl = null,
                artworkRejected = true,
                artworkRejectedUrls = listOf("http://x/a.jpg"),
            )
        store.put(rejected)
        val loaded = store.get("k9")!!
        assertEquals(true, loaded.artworkRejected)
        assertEquals(listOf("http://x/a.jpg"), loaded.artworkRejectedUrls)
        assertNull(loaded.artworkUrl)
    }

    @Test
    fun laterPutOverwritesSameKey() {
        val store = testMetadataStore(nowValue = 1L)
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "old"))
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "new"))
        assertEquals("new", store.get("k3")?.artworkUrl)
        assertEquals(1, store.cachedTrackCount())
    }

    @Test
    fun differentKeysIndependentRows() {
        val store = testMetadataStore(nowValue = 1L)
        store.put(TrackMetadata(trackKey = "only-one", title = "A"))
        assertEquals("A", store.get("only-one")?.title)
        assertNull(store.get("missing-key"))
    }

    @Test
    fun searchUsesFts() {
        val store = testMetadataStore(nowValue = 1L)
        store.put(TrackMetadata(trackKey = "lib:/m/q.opus", title = "Bohemian Rhapsody", artist = "Queen"))
        val hits = store.search("bohemian queen")
        assertEquals(listOf("lib:/m/q.opus"), hits)
    }
}
