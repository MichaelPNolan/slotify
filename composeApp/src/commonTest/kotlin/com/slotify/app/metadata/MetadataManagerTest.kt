package com.slotify.app.metadata

import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MetadataManagerTest {

    private fun emptyStore(): MetadataStore = MetadataStore(
        readShard = { null },
        writeShard = { _, _ -> },
        now = { 0L },
    )

    @Test
    fun loadPrefersShardsThenSidecar() {
        val store = emptyStore()
        store.put(TrackMetadata(trackKey = "k1", title = "Shard Title"))
        val manager = MetadataManager(
            store = store,
            sidecarLookup = { key ->
                if (key == "k2") TrackMetadata(trackKey = "k2", title = "Sidecar Title") else null
            },
        )
        assertEquals("Shard Title", manager.load("k1")?.title)
        assertEquals("Sidecar Title", manager.load("k2")?.title)
        assertNull(manager.load("missing"))
    }

    @Test
    fun mergeAndNormalizePrefersFirstHitPerField() {
        val hits = listOf(
            ProviderFetch(
                sourceId = "alpha",
                title = "Song (Official)",
                artists = listOf("A", "B"),
                genres = listOf("Rock"),
                releaseDate = "1999",
            ),
            ProviderFetch(sourceId = "beta", title = "Other", artist = "Zed", album = "Beta Album"),
        )
        val fields = MetadataManager.mergeAndNormalize(hits)
        assertEquals("Song", fields.title)
        assertEquals("A; B", fields.artist)
        assertEquals("Beta Album", fields.album)
        assertEquals(listOf("rock"), fields.genres)
        assertEquals(1999, fields.year)
    }

    @Test
    fun putNormalizedFillsBlanksOnly() {
        val store = emptyStore()
        store.put(
            TrackMetadata(
                trackKey = "t",
                title = "Curated",
                artist = "Keep Me",
                album = "Locked",
                albumLocked = true,
            ),
        )
        val manager = MetadataManager(store = store)
        manager.putNormalized(
            "t",
            NormalizedFields(title = "Provider", artist = "Other", album = "New", year = 2000),
        )
        val after = store.get("t")!!
        assertEquals("Curated", after.title)
        assertEquals("Keep Me", after.artist)
        assertEquals("Locked", after.album)
        assertEquals(2000, after.year)
    }
}
