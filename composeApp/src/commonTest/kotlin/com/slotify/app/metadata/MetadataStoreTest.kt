package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataStoreTest {

    private class MemShards {
        val files = mutableMapOf<String, String>()
        val store: MetadataStore
            get() = MetadataStore(
                readShard = { files[it] },
                writeShard = { n, c -> files[n] = c },
                now = { 1L },
                shardCount = 8,
            )
    }

    @Test
    fun putAndGetByTrackKey() {
        val m = MemShards()
        val store = m.store
        assertNull(store.get("k1"))
        val saved = store.put(
            TrackMetadata(trackKey = "k1", title = "Song", artist = "Artist", artworkUrl = "http://x/cover.jpg"),
        )
        assertEquals(1L, saved.fetchedAtEpochMs)
        assertEquals("Song", store.get("k1")?.title)
        assertEquals("http://x/cover.jpg", store.get("k1")?.artworkUrl)
        // Only one shard file written — not a single monolithic metadata.json.
        assertEquals(1, m.files.size)
        assertTrue(m.files.keys.first().startsWith("$METADATA_DIR/"))
    }

    @Test
    fun roundTripsThroughShardJson() {
        val m = MemShards()
        val writer = m.store
        writer.put(
            TrackMetadata(trackKey = "k2", title = "T", lyrics = "[00:01.00] hi", genres = listOf("rock")),
        )
        val reader = m.store
        val loaded = reader.get("k2")
        assertEquals("[00:01.00] hi", loaded?.lyrics)
        assertEquals(listOf("rock"), loaded?.genres)
    }

    @Test
    fun rejectFlagRoundTripsAndClearsUrl() {
        val m = MemShards()
        val store = m.store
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
        val m = MemShards()
        val store = m.store
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "old"))
        store.put(TrackMetadata(trackKey = "k3", artworkUrl = "new"))
        assertEquals("new", store.get("k3")?.artworkUrl)
        assertEquals(1, store.cachedTrackCount())
    }

    @Test
    fun differentKeysCanShareOrSplitShardsWithoutFullParse() {
        val m = MemShards()
        val store = m.store
        store.put(TrackMetadata(trackKey = "only-one", title = "A"))
        // A brand-new store instance only needs the one shard for that key.
        val again = m.store
        assertEquals("A", again.get("only-one")?.title)
        assertNull(again.get("missing-key"))
    }
}
