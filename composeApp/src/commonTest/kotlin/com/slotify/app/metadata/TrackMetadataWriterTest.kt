package com.slotify.app.metadata

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TrackMetadataWriterTest {

    private fun storeAndWriter(nowValue: Long = 100L): Pair<MetadataStore, TrackMetadataWriter> {
        val store = testMetadataStore(nowValue)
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

    @Test
    fun putWithSidecarOutboxEnqueuesThenCompletes() {
        val store = testMetadataStore(1L)
        assertEquals(0L, store.pendingSidecarOutboxCount())
        val (_, outboxId) = store.putWithSidecarOutbox(
            TrackMetadata(trackKey = "lib:/m/a.opus", title = "T"),
            SidecarOutboxRequest(
                dirPath = "/music/Album",
                payloadJson = """{"formatVersion":2,"songs":{}}""",
                contentHash = "abc",
            ),
        )
        assertTrue(outboxId > 0, "same-txn enqueue should return outbox id")
        assertEquals(1L, store.pendingSidecarOutboxCount())
        assertTrue(store.completeSidecarOutbox(outboxId))
        assertEquals(0L, store.pendingSidecarOutboxCount())
        assertEquals("T", store.get("lib:/m/a.opus")!!.title)
    }

    @Test
    fun writeWithAudioPathWritesSidecarAndCompletesOutbox() {
        val dir = createTempDirectory("sidecar-outbox").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "song.opus").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val (store, writer) = storeAndWriter(nowValue = 50L)

        writer.write(
            audioPath = audio.absolutePath,
            meta = TrackMetadata(trackKey = "k", title = "Thai Song", artist = "Artist"),
            keys = listOf("lib:${audio.absolutePath}"),
        )

        val sidecar = readDirectorySidecar(dir)
        assertNotNull(sidecar, "sidecar file must be written beside the audio")
        assertEquals("Thai Song", sidecar.songs["song.opus"]?.title)
        assertEquals("Artist", sidecar.songs["song.opus"]?.artist)
        assertEquals(
            0L,
            store.pendingSidecarOutboxCount(),
            "inline drain completes the outbox row after FS write",
        )
        assertEquals("Thai Song", store.get("lib:${audio.absolutePath}")!!.title)
    }

    @Test
    fun writeWithoutAudioPathLeavesOutboxEmpty() {
        val (store, writer) = storeAndWriter(nowValue = 9L)
        writer.write(
            audioPath = null,
            meta = TrackMetadata(trackKey = "remote", title = "R"),
            keys = listOf("remote"),
        )
        assertEquals(0L, store.pendingSidecarOutboxCount())
        assertEquals("R", store.get("remote")!!.title)
    }
}
