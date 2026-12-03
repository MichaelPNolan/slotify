package com.slotify.app.data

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
}
