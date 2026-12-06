package com.slotify.app.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataStoreTest {

    private class MemShards {
        val files = mutableMapOf<String, String>()
        var legacy: String? = null
        var legacyCleared = false
        val store: MetadataStore
            get() = MetadataStore(
                readShard = { files[it] },
                writeShard = { n, c -> files[n] = c },
                now = { 1L },
                readLegacy = { legacy },
                clearLegacy = {
                    legacy = null
                    legacyCleared = true
                },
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
    fun migratesLegacyMetadataJsonIntoShards() {
        val m = MemShards()
        m.legacy = """{"tracks":{
            "aaa":{"trackKey":"aaa","title":"One"},
            "bbb":{"trackKey":"bbb","title":"Two"},
            "ccc":{"trackKey":"ccc","title":"Three"}
        }}"""
        val store = m.store
        assertEquals("One", store.get("aaa")?.title)
        assertEquals("Two", store.get("bbb")?.title)
        assertEquals("Three", store.get("ccc")?.title)
        // Shards written; obsolete metadata.json removed after merge.
        assertTrue(m.files.isNotEmpty())
        assertTrue(m.files.keys.all { it.startsWith("$METADATA_DIR/") })
        assertTrue(m.legacyCleared)
        assertNull(m.legacy)
        // Second get does not re-read legacy (already migrated).
        val before = m.files.size
        store.get("aaa")
        assertEquals(before, m.files.size)
    }

    @Test
    fun legacyReimportNeverClobbersCuratedShardEdits() {
        // Simulates restart: new store, same files, stale metadata.json still present.
        val m = MemShards()
        m.legacy = """{"tracks":{
            "Choosin":{"trackKey":"Choosin","title":"Old Legacy Title","artist":"Old Artist"}
        }}"""
        // First session: migrate, then curate.
        m.store.put(
            TrackMetadata(trackKey = "Choosin", title = "Choosin' Texas", artist = "Ella Langley"),
        )
        assertEquals("Choosin' Texas", m.store.get("Choosin")?.title)

        // Second session (fresh instance — migrated flag reset).
        val reopened = m.store
        assertEquals("Choosin' Texas", reopened.get("Choosin")?.title)
        assertEquals("Ella Langley", reopened.get("Choosin")?.artist)
    }

    @Test
    fun legacyFillsOnlyMissingKeysOnRestart() {
        val m = MemShards()
        m.legacy = """{"tracks":{
            "keep":{"trackKey":"keep","title":"Legacy Keep"},
            "fill":{"trackKey":"fill","title":"Legacy Fill"}
        }}"""
        // Shard already has a curated entry for "keep".
        m.store.put(TrackMetadata(trackKey = "keep", title = "Curated Keep"))
        // Fresh instance: merge must fill "fill" but not revert "keep".
        val reopened = m.store
        assertEquals("Curated Keep", reopened.get("keep")?.title)
        assertEquals("Legacy Fill", reopened.get("fill")?.title)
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
