package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrackMetadataWriterTest {

    private fun storeAndWriter(nowValue: Long = 100L): Pair<MetadataStore, TrackMetadataWriter> {
        val store = MetadataStore(
            readShard = { null },
            writeShard = { _, _ -> },
            now = { nowValue },
        )
        return store to TrackMetadataWriter(store) { nowValue }
    }

    @Test
    fun writeStampsAllKeysWithSameTimestamp() {
        val (store, writer) = storeAndWriter(nowValue = 42L)
        val stored = writer.write(
            audioPath = null,
            meta = TrackMetadata(trackKey = "remote", album = "LP"),
            keys = listOf("remote", "panel", "lib:/x/a.mp3"),
        )
        assertEquals(42L, stored.fetchedAtEpochMs)
        assertEquals(42L, store.get("remote")!!.fetchedAtEpochMs)
        assertEquals(42L, store.get("panel")!!.fetchedAtEpochMs)
        assertEquals(42L, store.get("lib:/x/a.mp3")!!.fetchedAtEpochMs)
        assertEquals("LP", store.get("panel")!!.album)
    }

    @Test
    fun fillBlankDoesNotOverwriteCuratedAlbum() {
        val (store, writer) = storeAndWriter()
        store.put(TrackMetadata(trackKey = "panel", album = "Curated"))
        writer.fillBlankFields(
            audioPath = null,
            source = TrackMetadata(trackKey = "remote", album = "Provider"),
            keys = listOf("remote", "panel"),
        )
        assertEquals("Curated", store.get("panel")!!.album)
    }

    @Test
    fun fillBlankCopiesProviderAlbumWhenStoredBlank() {
        val (store, writer) = storeAndWriter()
        store.put(TrackMetadata(trackKey = "panel", album = ""))
        writer.fillBlankFields(
            audioPath = null,
            source = TrackMetadata(trackKey = "remote", album = "Provider"),
            keys = listOf("remote", "panel"),
        )
        assertEquals("Provider", store.get("panel")!!.album)
    }

    @Test
    fun preserveStampKeepsImportTimestamp() {
        val (store, writer) = storeAndWriter(nowValue = 999L)
        writer.write(
            audioPath = null,
            meta = TrackMetadata(trackKey = "k", title = "T", fetchedAtEpochMs = 10L),
            keys = listOf("k"),
            preserveStamp = true,
        )
        assertEquals(10L, store.get("k")!!.fetchedAtEpochMs)
        assertTrue(store.get("k")!!.fetchedAtEpochMs < 999L)
    }

    @Test
    fun fillBlankCreatesMissingPanelKeyFromRemote() {
        val (store, writer) = storeAndWriter(nowValue = 7L)
        store.put(TrackMetadata(trackKey = "remote", album = "LP", title = "Song"))
        writer.fillBlankFields(
            audioPath = null,
            source = TrackMetadata(trackKey = "remote", album = "LP", title = "Song"),
            keys = listOf("remote", "panel", "lib:/x/a.mp3"),
        )
        assertEquals("LP", store.get("panel")!!.album)
        assertEquals("LP", store.get("lib:/x/a.mp3")!!.album)
    }

    @Test
    fun mergePrefersNonBlankAlbumOverBlankPanelHit() {
        val panel = TrackMetadata(trackKey = "panel", album = "", title = "Song", artist = "A", fetchedAtEpochMs = 200L)
        val remote = TrackMetadata(trackKey = "remote", album = "Dark Side", title = "Song", artist = "A", fetchedAtEpochMs = 100L)
        val merged = mergeTrackMetadataHits(listOf(panel, remote))!!
        assertEquals("Dark Side", merged.album)
        assertEquals(200L, merged.fetchedAtEpochMs)
    }

    @Test
    fun mergeNewestAlbumWinsWhenBothNonBlank() {
        val older = TrackMetadata(trackKey = "remote", album = "Old Guess", fetchedAtEpochMs = 100L)
        val newer = TrackMetadata(trackKey = "panel", album = "Curated", fetchedAtEpochMs = 200L)
        val merged = mergeTrackMetadataHits(listOf(older, newer))!!
        assertEquals("Curated", merged.album)
    }

    @Test
    fun mergeIgnoresUnknownAlbumLabel() {
        val blank = TrackMetadata(trackKey = "panel", album = "Unknown album", fetchedAtEpochMs = 50L)
        val real = TrackMetadata(trackKey = "remote", album = "LP", fetchedAtEpochMs = 10L)
        assertEquals("LP", mergeTrackMetadataHits(listOf(blank, real))!!.album)
    }
}
