package com.slotify.app.metadata

import com.slotify.app.data.AppJson
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SidecarOutboxDrainTest {

    private fun handle(nowValue: Long = 100L) = testMetadataHandle(nowValue)

    private fun drainFor(h: MetadataTestHandle, nowSec: Long = 1_000L) =
        SidecarOutboxDrain(db = { h.db }, nowSec = { nowSec })

    /** Enqueue metadata + sidecar without writing FS — simulates crash after commit. */
    private fun enqueueWithoutFsWrite(
        h: MetadataTestHandle,
        dir: File,
        fileName: String,
        title: String,
    ): Long {
        val song = SidecarSong(title = title, artist = "A", fetchedAtEpochMs = 50L)
        val next = nextDirectorySidecar(dir, fileName, song)
        val payload = AppJson.encodeToString(DirectorySidecar.serializer(), next)
        val (_, id) = h.store.putWithSidecarOutbox(
            TrackMetadata(trackKey = "lib:${dir.absolutePath}/$fileName", title = title),
            SidecarOutboxRequest(
                dirPath = dir.absolutePath,
                payloadJson = payload,
                contentHash = sidecarContentHash(payload),
            ),
        )
        assertTrue(id > 0)
        return id
    }

    @Test
    fun killBetweenCommitAndDrainTenTimes() {
        repeat(10) { i ->
            val dir = createTempDirectory("kill-drain-$i").toFile()
            dir.deleteOnExit()
            val audio = File(dir, "t$i.opus").also { it.writeBytes(byteArrayOf(1)) }
            val h = handle(nowValue = i.toLong() + 1)

            enqueueWithoutFsWrite(h, dir, audio.name, "Song $i")
            assertEquals(1L, h.store.pendingSidecarOutboxCount(), "pass $i: row pending")
            assertNull(readDirectorySidecar(dir), "pass $i: no FS write yet")

            val stats = drainFor(h).drainOnce()
            assertEquals(1, stats.written, "pass $i: drain writes once")
            assertEquals(0L, stats.remaining, "pass $i: outbox empty")
            assertEquals(0L, h.store.pendingSidecarOutboxCount())

            val sidecar = readDirectorySidecar(dir)
            assertNotNull(sidecar, "pass $i: sidecar on disk")
            assertEquals("Song $i", sidecar.songs[audio.name]?.title)
            assertFalse(
                dir.listFiles()!!.any { it.name.endsWith(".tmp") },
                "pass $i: no leftover tmp",
            )
        }
    }

    @Test
    fun drainSkipsWhenFileAlreadyMatchesContentHash() {
        val dir = createTempDirectory("hash-skip").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "a.opus").also { it.writeBytes(byteArrayOf(1)) }
        val h = handle()
        enqueueWithoutFsWrite(h, dir, audio.name, "T")

        val first = drainFor(h).drainOnce()
        assertEquals(1, first.written)

        // Enqueue the same payload again — FS already matches → skip write.
        val payload = File(dir, DIRECTORY_SIDECAR_FILE).readText()
        val (_, id) = h.store.putWithSidecarOutbox(
            TrackMetadata(trackKey = "lib:${dir.absolutePath}/${audio.name}", title = "T"),
            SidecarOutboxRequest(
                dirPath = dir.absolutePath,
                payloadJson = payload,
                contentHash = sidecarContentHash(payload),
            ),
        )
        assertTrue(id > 0)
        assertEquals(1L, h.store.pendingSidecarOutboxCount())

        val second = drainFor(h).drainOnce()
        assertEquals(0, second.written)
        assertEquals(1, second.skipped)
        assertEquals(0L, h.store.pendingSidecarOutboxCount())
    }

    @Test
    fun drainRetriesFailedWriteWithBackoff() {
        val dir = createTempDirectory("retry").toFile()
        dir.deleteOnExit()
        // Parent path is a *file* → mkdirs/write fails.
        val blocked = File(dir, "blocked").also { it.writeText("not a dir") }
        val h = handle()
        // Rust fail_sidecar_outbox stamps backoff from wall-clock now_secs().
        val wall = System.currentTimeMillis() / 1000

        val song = SidecarSong(title = "X", fetchedAtEpochMs = 1L)
        val badDir = File(blocked, "sub")
        val next = DirectorySidecar(songs = mapOf("x.opus" to song))
        val payload = AppJson.encodeToString(DirectorySidecar.serializer(), next)
        h.store.putWithSidecarOutbox(
            TrackMetadata(trackKey = "lib:/x/x.opus", title = "X"),
            SidecarOutboxRequest(
                dirPath = badDir.absolutePath,
                payloadJson = payload,
                contentHash = sidecarContentHash(payload),
            ),
        )
        assertEquals(1L, h.store.pendingSidecarOutboxCount())

        val stats = drainFor(h, nowSec = wall).drainOnce()
        assertEquals(1, stats.failed)
        assertEquals(1L, h.store.pendingSidecarOutboxCount(), "failed row stays for retry")

        // Backoff: not due until next_retry_at (wall+2s) passes.
        val still = drainFor(h, nowSec = wall).drainOnce()
        assertEquals(0, still.written + still.skipped + still.failed)
        assertEquals(1L, still.remaining)

        // Past the exponential backoff → due again (fail again or rare success).
        val later = drainFor(h, nowSec = wall + 30).drainOnce()
        assertTrue(
            later.failed == 1 || later.written == 1,
            "expected retry after backoff, got $later",
        )
    }

    @Test
    fun fullSidecarBackupRewritesOutdatedFromDb() {
        val dir = createTempDirectory("full-backup").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "song.opus").also { it.writeBytes(byteArrayOf(9)) }
        val h = handle(nowValue = 10L)

        // Stale sidecar (old title) + DB has the latest.
        writeDirectorySidecar(
            dir,
            DirectorySidecar(
                formatVersion = 2,
                updatedAtEpochMs = 1L,
                songs = mapOf(
                    audio.name to SidecarSong(
                        title = "Old Title",
                        artist = "A",
                        artworkJpegBase64 = "AAAA",
                        fetchedAtEpochMs = 1L,
                    ),
                ),
            ),
        )
        h.store.put(
            TrackMetadata(
                trackKey = "lib:${audio.absolutePath}",
                title = "New Title",
                artist = "B",
                fetchedAtEpochMs = 99L,
            ),
        )

        val stats = refreshOutdatedSidecars(h.store)
        assertEquals(1, stats.dirsScanned)
        assertEquals(1, stats.dirsRewritten)
        assertEquals(0, stats.dirsUpToDate)
        assertEquals(1, stats.songsProjected)

        val sidecar = readDirectorySidecar(dir)!!
        assertEquals("New Title", sidecar.songs[audio.name]?.title)
        assertEquals("B", sidecar.songs[audio.name]?.artist)
        assertEquals(
            "AAAA",
            sidecar.songs[audio.name]?.artworkJpegBase64,
            "art bytes preserved across DB rewrite",
        )

        // Idempotent second pass.
        val again = refreshOutdatedSidecars(h.store)
        assertEquals(0, again.dirsRewritten)
        assertEquals(1, again.dirsUpToDate)
    }

    @Test
    fun fullBackupThenDrainLeavesZeroPending() {
        val dir = createTempDirectory("backup-drain").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "b.opus").also { it.writeBytes(byteArrayOf(2)) }
        val h = handle(nowValue = 3L)

        // Pending outbox (crash) + stale/missing sidecar + DB row.
        enqueueWithoutFsWrite(h, dir, audio.name, "Pending")
        h.store.put(
            TrackMetadata(trackKey = "lib:${audio.absolutePath}", title = "Latest", fetchedAtEpochMs = 7L),
        )

        val (refresh, drained) = backupAndDrainSidecars(h.store, drainFor(h))
        assertTrue(refresh.dirsRewritten + refresh.dirsUpToDate >= 1)
        assertEquals(0L, h.store.pendingSidecarOutboxCount())
        assertEquals(0L, drained.remaining)

        val sidecar = readDirectorySidecar(dir)!!
        // Full backup projects DB as source of truth for fields DB owns.
        assertEquals("Latest", sidecar.songs[audio.name]?.title)
    }

    @Test
    fun sidecarBackupInitializesBlankMetadataTitleFromLibrary() {
        val dir = createTempDirectory("sidecar-lib-title").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "Heart of Glass.mp3").also { it.writeBytes(byteArrayOf(3)) }
        val h = handle(nowValue = 11L)

        // Library index has the title; track_metadata was never given one.
        h.db.saveLibrary(
            listOf(
                com.slotify.app.model.LocalTrack(
                    filePath = audio.absolutePath,
                    title = "Heart of Glass",
                    artist = "Blondie",
                    album = "Complete Picture",
                ),
            ),
        )
        val blank = TrackMetadata(
            trackKey = "lib:${audio.absolutePath}",
            title = "",
            artist = "Blondie",
            fetchedAtEpochMs = 5L,
        )
        h.store.put(blank)

        val refresh = refreshOutdatedSidecars(h.store)
        assertEquals(1, refresh.dirsRewritten)

        // Metadata table initialized with the library title.
        val stored = h.store.get(blank.trackKey)!!
        assertEquals("Heart of Glass", stored.title)

        val sidecar = readDirectorySidecar(dir)!!
        val song = sidecar.songs[audio.name]!!
        assertEquals("Heart of Glass", song.title)
        assertEquals("Blondie", song.artist)
    }

    @Test
    fun metadataTitleWinsOverLibraryWhenBothPresent() {
        val dir = createTempDirectory("sidecar-title-precedence").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "x.mp3").also { it.writeBytes(byteArrayOf(4)) }
        val h = handle(nowValue = 12L)

        h.db.saveLibrary(
            listOf(
                com.slotify.app.model.LocalTrack(
                    filePath = audio.absolutePath,
                    title = "Library Title",
                    album = "Library Album",
                ),
            ),
        )
        h.store.put(
            TrackMetadata(
                trackKey = "lib:${audio.absolutePath}",
                title = "Curated Title",
                album = "Curated Album",
                fetchedAtEpochMs = 9L,
            ),
        )

        refreshOutdatedSidecars(h.store)

        val stored = h.store.get("lib:${audio.absolutePath}")!!
        assertEquals("Curated Title", stored.title)
        assertEquals("Curated Album", stored.album)
        val sidecar = readDirectorySidecar(dir)!!
        assertEquals("Curated Title", sidecar.songs[audio.name]?.title)
        assertEquals("Curated Album", sidecar.songs[audio.name]?.album)
    }

    @Test
    fun sidecarBackupInitializesBlankAlbumFromLibrary() {
        val dir = createTempDirectory("sidecar-lib-album").toFile()
        dir.deleteOnExit()
        val audio = File(dir, "Atomic.mp3").also { it.writeBytes(byteArrayOf(5)) }
        val h = handle(nowValue = 13L)

        h.db.saveLibrary(
            listOf(
                com.slotify.app.model.LocalTrack(
                    filePath = audio.absolutePath,
                    title = "Atomic",
                    artist = "Blondie",
                    album = "Complete Picture: The Very Best of Deborah Harry and Blondie",
                ),
            ),
        )
        val blankAlbum = TrackMetadata(
            trackKey = "lib:${audio.absolutePath}",
            title = "Atomic",
            artist = "Blondie",
            album = "",
            fetchedAtEpochMs = 5L,
        )
        h.store.put(blankAlbum)

        refreshOutdatedSidecars(h.store)

        val stored = h.store.get(blankAlbum.trackKey)!!
        assertEquals(
            "Complete Picture: The Very Best of Deborah Harry and Blondie",
            stored.album,
        )
        val sidecar = readDirectorySidecar(dir)!!
        assertEquals(
            "Complete Picture: The Very Best of Deborah Harry and Blondie",
            sidecar.songs[audio.name]?.album,
        )
        // Scan record untouched.
        assertEquals(
            "Complete Picture: The Very Best of Deborah Harry and Blondie",
            h.db.getLocalTrack(audio.absolutePath)!!.album,
        )
    }
}
