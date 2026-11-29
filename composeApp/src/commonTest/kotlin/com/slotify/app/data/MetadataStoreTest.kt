package com.slotify.app.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MetadataStoreTest {

    @Test
    fun putAndGetByTrackKey() {
        var stored: String? = null
        val store = MetadataStore(read = { stored }, write = { stored = it }, now = { 10L })
        assertNull(store.get("k1"))
        val saved = store.put(
            TrackMetadata(trackKey = "k1", title = "Song", artist = "Artist", artworkUrl = "http://x/cover.jpg"),
        )
        assertEquals(10L, saved.fetchedAtEpochMs)
        assertEquals("Song", store.get("k1")?.title)
        assertEquals("http://x/cover.jpg", store.get("k1")?.artworkUrl)
    }

    @Test
    fun roundTripsThroughJson() {
        var stored: String? = null
        val writer = MetadataStore(read = { stored }, write = { stored = it }, now = { 1L })
        writer.put(
            TrackMetadata(trackKey = "k2", title = "T", lyrics = "[00:01.00] hi", genres = listOf("rock")),
        )
        val reader = MetadataStore(read = { stored }, write = { stored = it }, now = { 2L })
        val loaded = reader.get("k2")
        assertEquals("[00:01.00] hi", loaded?.lyrics)
        assertEquals(listOf("rock"), loaded?.genres)
    }

    @Test
    fun rejectFlagRoundTripsAndClearsUrl() {
        var stored: String? = null
        val store = MetadataStore(read = { stored }, write = { stored = it }, now = { 4L })
        store.put(TrackMetadata(trackKey = "k9", artworkUrl = "http://x/a.jpg"))
        val rejected = store.get("k9")!!
            .copy(artworkUrl = null, artworkRejected = true)
        store.put(rejected)
        val loaded = store.get("k9")!!
        assertEquals(true, loaded.artworkRejected)
        assertNull(loaded.artworkUrl)
    }

    @Test
    fun laterPutOverwritesSameKey() {
        var stored: String? = null
        val store = MetadataStore(read = { stored }, write = { stored = it }, now = { 3L })
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "old"))
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "new"))
        assertEquals("new", store.get("k3")?.artworkUrl)
        assertEquals(1, store.load().tracks.size)
    }
}
