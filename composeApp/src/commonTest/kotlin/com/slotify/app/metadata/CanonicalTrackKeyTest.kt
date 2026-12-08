package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanonicalTrackKeyTest {

    private fun store(): MetadataStore = MetadataStore(
        readShard = { null },
        writeShard = { _, _ -> },
        now = { 1_000L },
    )

    @Test
    fun durableStorageKeyPrefersLocalPath() {
        val key = durableStorageKey("/music/a.mp3", "videoId123")
        assertTrue(isCanonicalTrackKey(key))
        assertTrue(key.endsWith("/a.mp3"))
    }

    @Test
    fun durableStorageKeyKeepsBootstrapWhenUnmatched() {
        assertEquals("videoId123", durableStorageKey(null, "videoId123"))
        assertEquals("videoId123", durableStorageKey("", "videoId123"))
    }

    @Test
    fun upgradeFoldsRemoteKeyIntoCanonicalAndDeletesOld() {
        val store = store()
        store.put(
            TrackMetadata(
                trackKey = "videoId123",
                album = "Dark Side",
                title = "Song",
                artist = "A",
                fetchedAtEpochMs = 500L,
            ),
        )
        // Blank panel shadow that used to win first-hit reads.
        store.put(
            TrackMetadata(
                trackKey = "Song|A",
                album = "",
                title = "Song",
                artist = "A",
                fetchedAtEpochMs = 900L,
            ),
        )

        val stats = upgradeSupersededMetadataKeys(store) { key ->
            when (key) {
                "videoId123", "Song|A" -> "/music/a.mp3"
                else -> null
            }
        }

        val canon = canonicalTrackKey("/music/a.mp3")
        val row = store.get(canon)
        assertEquals("Dark Side", row?.album)
        assertNull(store.get("videoId123"))
        assertNull(store.get("Song|A"))
        assertTrue(stats.deleted >= 2)
        assertTrue(stats.migrated >= 2)
    }

    @Test
    fun upgradeLeavesUnmatchedRemoteBootstrapKey() {
        val store = store()
        store.put(TrackMetadata(trackKey = "unmatchedRemote", album = "LP"))
        val stats = upgradeSupersededMetadataKeys(store) { null }
        assertEquals(0, stats.deleted)
        assertEquals(1, stats.leftUnmatched)
        assertEquals("LP", store.get("unmatchedRemote")?.album)
        assertFalse(isCanonicalTrackKey("unmatchedRemote"))
    }

    @Test
    fun upgradeIsIdempotent() {
        val store = store()
        store.put(TrackMetadata(trackKey = "remote", album = "LP", fetchedAtEpochMs = 10L))
        val map = mapOf("remote" to "/music/b.mp3")
        upgradeSupersededMetadataKeys(store) { map[it] }
        val second = upgradeSupersededMetadataKeys(store) { map[it] }
        assertEquals(0, second.deleted)
        assertEquals("LP", store.get(canonicalTrackKey("/music/b.mp3"))?.album)
    }
}
