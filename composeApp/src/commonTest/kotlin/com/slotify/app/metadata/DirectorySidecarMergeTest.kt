package com.slotify.app.metadata

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectorySidecarMergeTest {

    @Test
    fun userFlagsRoundTripThroughSidecar() {
        val song = SidecarSong(
            title = "T",
            artist = "A",
            album = "Lp",
            albumLocked = true,
            albumRejected = true,
            albumRejectedName = "Bad Lp",
            artworkRejected = true,
            year = 2024,
            isThai = true,
        )
        val meta = sidecarSongToTrackMetadata("lib:/x/a.mp3", song)
        assertTrue(meta.albumLocked)
        assertTrue(meta.albumRejected)
        assertEquals("Bad Lp", meta.albumRejectedName)
        assertTrue(meta.artworkRejected)
        assertEquals(2024, meta.year)
        assertTrue(meta.isThai)

        val back = trackMetadataToSidecarSong(meta)
        assertTrue(back.albumLocked)
        assertTrue(back.albumRejected)
        assertTrue(back.artworkRejected)
        assertTrue(back.isThai)
    }

    @Test
    fun mergeOrsUserFlagsSoEitherInstallWins() {
        val stored = TrackMetadata(trackKey = "k", album = "Mine", albumLocked = true)
        val song = SidecarSong(album = "Theirs", albumRejected = true, albumRejectedName = "Theirs")
        val merged = mergeSidecarSongInto(stored, "k", song)
        assertTrue(merged.albumLocked)
        assertTrue(merged.albumRejected)
        assertEquals("Mine", merged.album) // lock wins over sidecar album
        assertEquals("Theirs", merged.albumRejectedName)
    }

    @Test
    fun mergeDoesNotClearStoreRejectFromEmptySidecar() {
        val stored = TrackMetadata(trackKey = "k", albumRejected = true, artworkRejected = true)
        val merged = mergeSidecarSongInto(stored, "k", SidecarSong(title = "New"))
        assertTrue(merged.albumRejected)
        assertTrue(merged.artworkRejected)
        assertNull(merged.artworkUrl)
    }

    @Test
    fun oldSidecarWithoutFlagsStillReads() {
        val dir = File.createTempFile("sidecar-legacy", "").also { it.delete(); it.mkdirs() }
        try {
            File(dir, DIRECTORY_SIDECAR_FILE).writeText(
                """{"formatVersion":1,"songs":{"a.mp3":{"title":"Old","artist":"X"}}}""",
            )
            val loaded = readDirectorySidecar(dir)!!
            assertEquals(1, loaded.formatVersion)
            val song = loaded.songs["a.mp3"]!!
            assertEquals("Old", song.title)
            assertFalse(song.albumLocked)
            assertFalse(song.artworkRejected)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun putBumpsFormatVersionAndKeepsFlags() {
        val dir = File.createTempFile("sidecar-v2", "").also { it.delete(); it.mkdirs() }
        try {
            putDirectorySidecarSong(
                dir,
                "a.mp3",
                SidecarSong(albumLocked = true, artworkRejected = true),
            )
            val loaded = readDirectorySidecar(dir)!!
            assertEquals(DIRECTORY_SIDECAR_FORMAT_USER_FLAGS, loaded.formatVersion)
            assertTrue(loaded.songs["a.mp3"]!!.albumLocked)
            assertTrue(loaded.songs["a.mp3"]!!.artworkRejected)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reconcileNewerSidecarWinsAndEqualizesTimestamp() {
        val stored = TrackMetadata(
            trackKey = "k",
            title = "Old Store",
            artist = "Store Artist",
            fetchedAtEpochMs = 100L,
        )
        val song = SidecarSong(
            title = "New Sidecar",
            artist = "Sidecar Artist",
            fetchedAtEpochMs = 200L,
        )
        val (meta, synced) = reconcileTrackAndSidecar(stored, song)
        assertEquals("New Sidecar", meta.title)
        assertEquals("Sidecar Artist", meta.artist)
        assertEquals(200L, meta.fetchedAtEpochMs)
        assertEquals(200L, synced.fetchedAtEpochMs)
        assertEquals("New Sidecar", synced.title)
    }

    @Test
    fun reconcileNewerStoreWinsAndEqualizesTimestamp() {
        val stored = TrackMetadata(
            trackKey = "k",
            title = "Curated Store",
            artist = "Edited",
            fetchedAtEpochMs = 500L,
            albumLocked = true,
        )
        val song = SidecarSong(
            title = "Stale Sidecar",
            artist = "Old",
            album = "Old Album",
            fetchedAtEpochMs = 100L,
        )
        val (meta, synced) = reconcileTrackAndSidecar(stored, song)
        assertEquals("Curated Store", meta.title)
        assertEquals("Edited", meta.artist)
        assertEquals(500L, meta.fetchedAtEpochMs)
        assertEquals(500L, synced.fetchedAtEpochMs)
        assertTrue(meta.albumLocked)
        // Lock keeps store album over sidecar fill.
        assertEquals("", meta.album)
        assertTrue(synced.albumLocked)
    }

    @Test
    fun reconcileOrsUserFlagsAcrossBothSides() {
        val stored = TrackMetadata(
            trackKey = "k",
            title = "A",
            albumLocked = true,
            fetchedAtEpochMs = 10L,
        )
        val song = SidecarSong(
            title = "B",
            artworkRejected = true,
            fetchedAtEpochMs = 20L,
        )
        val (meta, _) = reconcileTrackAndSidecar(stored, song)
        assertEquals("B", meta.title) // newer sidecar content
        assertTrue(meta.albumLocked) // flag from older store kept
        assertTrue(meta.artworkRejected)
        assertEquals(20L, meta.fetchedAtEpochMs)
    }

    @Test
    fun importSidecarUsesReconcileNotClobber() {
        val store = MetadataStore(
            readShard = { null },
            writeShard = { _, _ -> },
            now = { 1L },
            shardCount = 4,
        )
        store.put(
            TrackMetadata(trackKey = "lib:/x/a.mp3", title = "Curated", fetchedAtEpochMs = 100L),
        )
        val changed = store.importSidecarSong(
            "lib:/x/a.mp3",
            SidecarSong(title = "Portable", fetchedAtEpochMs = 50L),
        )
        // Store is newer — no clobber.
        assertFalse(changed)
        assertEquals("Curated", store.get("lib:/x/a.mp3")?.title)

        val changed2 = store.importSidecarSong(
            "lib:/x/a.mp3",
            SidecarSong(title = "Portable Newer", fetchedAtEpochMs = 200L),
        )
        assertTrue(changed2)
        val after = store.get("lib:/x/a.mp3")!!
        assertEquals("Portable Newer", after.title)
        assertEquals(200L, after.fetchedAtEpochMs)
    }
}
