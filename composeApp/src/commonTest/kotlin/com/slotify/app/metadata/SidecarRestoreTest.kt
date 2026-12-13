package com.slotify.app.metadata

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SidecarRestoreTest {

    private fun tempRoot(label: String): File {
        val root = createTempDirectory("sidecar-restore-$label").toFile()
        root.deleteOnExit()
        return root
    }

    private fun writeSidecar(dir: File, fileName: String, song: SidecarSong) {
        dir.mkdirs()
        File(dir, fileName).writeBytes(byteArrayOf(1))
        writeDirectorySidecar(dir, DirectorySidecar(songs = mapOf(fileName to song)))
    }

    @Test
    fun restoreCreatesMissingRowsFromSidecar() {
        val root = tempRoot("create")
        val dir = File(root, "album").apply { mkdirs() }
        writeSidecar(
            dir,
            "t.opus",
            SidecarSong(title = "Heart of Glass", artist = "Blondie", album = "Parallel Lines"),
        )
        val h = testMetadataHandle()

        val report = restoreFromSidecars(h.store, listOf(root.absolutePath))

        assertEquals(1, report.dirsScanned)
        assertEquals(1, report.songsRestored)
        assertEquals(0, report.failed)
        val key = canonicalTrackKey(File(dir, "t.opus").absolutePath)
        val row = h.store.get(key)
        assertNotNull(row)
        assertEquals("Heart of Glass", row.title)
        assertEquals("Blondie", row.artist)
        assertEquals("Parallel Lines", row.album)
    }

    @Test
    fun restoreSidecarWinsOverStoredFields() {
        val root = tempRoot("wins")
        val dir = File(root, "album").apply { mkdirs() }
        writeSidecar(
            dir,
            "t.opus",
            SidecarSong(title = "Sidecar Title", artist = "Sidecar Artist", fetchedAtEpochMs = 10L),
        )
        val h = testMetadataHandle(nowValue = 99L)
        val path = File(dir, "t.opus").absolutePath
        val key = canonicalTrackKey(path)
        h.store.put(
            TrackMetadata(
                trackKey = key,
                title = "Stale Local",
                artist = "Stale Artist",
                fetchedAtEpochMs = 50L,
            ),
        )

        val report = restoreFromSidecars(h.store, listOf(root.absolutePath))

        assertEquals(1, report.songsRestored)
        val row = h.store.get(key)!!
        assertEquals("Sidecar Title", row.title)
        assertEquals("Sidecar Artist", row.artist)
    }

    @Test
    fun restoreKeepsStoredWhenSidecarFieldBlank() {
        val root = tempRoot("blank")
        val dir = File(root, "album").apply { mkdirs() }
        writeSidecar(dir, "t.opus", SidecarSong(title = "", artist = "", year = 1978))
        val h = testMetadataHandle()
        val key = canonicalTrackKey(File(dir, "t.opus").absolutePath)
        h.store.put(TrackMetadata(trackKey = key, title = "Keep Me", artist = "Keep Artist"))

        restoreFromSidecars(h.store, listOf(root.absolutePath))

        val row = h.store.get(key)!!
        assertEquals("Keep Me", row.title)
        assertEquals("Keep Artist", row.artist)
        assertEquals(1978, row.year)
    }

    @Test
    fun restoreCountsInvalidJsonWithoutAborting() {
        val root = tempRoot("invalid")
        val bad = File(root, "bad").apply { mkdirs() }
        File(bad, DIRECTORY_SIDECAR_FILE).writeText("{ not json")
        val good = File(root, "good").apply { mkdirs() }
        writeSidecar(good, "ok.opus", SidecarSong(title = "OK"))

        val h = testMetadataHandle()
        val report = restoreFromSidecars(h.store, listOf(root.absolutePath))

        assertEquals(2, report.dirsScanned)
        assertEquals(1, report.invalidSidecars)
        assertEquals(1, report.songsRestored)
        val row = h.store.get(canonicalTrackKey(File(good, "ok.opus").absolutePath))
        assertNotNull(row)
        assertEquals("OK", row.title)
    }

    @Test
    fun restoreCountsMissingAudioButStillKeysByPath() {
        val root = tempRoot("missing")
        val dir = File(root, "album").apply { mkdirs() }
        // Sidecar entry with no audio file beside it.
        writeDirectorySidecar(
            dir,
            DirectorySidecar(songs = mapOf("ghost.opus" to SidecarSong(title = "Ghost"))),
        )
        val h = testMetadataHandle()

        val report = restoreFromSidecars(h.store, listOf(root.absolutePath))

        assertEquals(1, report.missingAudio)
        assertEquals(1, report.songsRestored)
        val row = h.store.get(canonicalTrackKey(File(dir, "ghost.opus").absolutePath))
        assertNotNull(row)
        assertEquals("Ghost", row.title)
    }

    @Test
    fun restoreIsIdempotentOnSecondPass() {
        val root = tempRoot("idempotent")
        val dir = File(root, "album").apply { mkdirs() }
        writeSidecar(dir, "t.opus", SidecarSong(title = "Once", artist = "A"))
        val h = testMetadataHandle()

        val first = restoreFromSidecars(h.store, listOf(root.absolutePath))
        assertEquals(1, first.songsRestored)

        val second = restoreFromSidecars(h.store, listOf(root.absolutePath))
        assertEquals(0, second.songsRestored)
        assertEquals(1, second.songsUnchanged)
    }

    @Test
    fun restoreOrsUserFlagsAndKeepsStoreLock() {
        val root = tempRoot("flags")
        val dir = File(root, "album").apply { mkdirs() }
        writeSidecar(dir, "t.opus", SidecarSong(title = "T", albumLocked = false))
        val h = testMetadataHandle()
        val key = canonicalTrackKey(File(dir, "t.opus").absolutePath)
        h.store.put(TrackMetadata(trackKey = key, title = "Old", albumLocked = true))

        restoreFromSidecars(h.store, listOf(root.absolutePath))

        val row = h.store.get(key)!!
        assertTrue(row.albumLocked, "store lock survives restore")
        assertEquals("T", row.title, "sidecar title wins")
    }
}
