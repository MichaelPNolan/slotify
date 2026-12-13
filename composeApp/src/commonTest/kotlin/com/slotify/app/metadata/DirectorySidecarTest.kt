package com.slotify.app.metadata

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectorySidecarTest {

    private fun tempDir(): File =
        File.createTempFile("sidecar", "").also { it.delete(); it.mkdirs() }

    @Test
    fun oversizedEmbeddedArtIsCappedOnWrite() {
        val huge = "A".repeat(MAX_SIDECAR_ART_BASE64_CHARS + 1)
        val song = SidecarSong(title = "T", artworkUrl = "http://x/y.jpg", artworkJpegBase64 = huge)
        val capped = song.cappedArt()
        assertNull(capped.artworkJpegBase64)
        assertEquals("http://x/y.jpg", capped.artworkUrl)

        val doc = DirectorySidecar(songs = mapOf("a.mp3" to song)).cappedArt()
        assertNull(doc.songs["a.mp3"]!!.artworkJpegBase64)

        val small = SidecarSong(artworkJpegBase64 = "AAAA")
        assertEquals("AAAA", small.cappedArt().artworkJpegBase64)
    }

    @Test
    fun absentSidecarReadsNull() {
        val dir = tempDir()
        try {
            assertNull(readDirectorySidecar(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun putSongRoundTripsMetadataAndArtwork() {
        val dir = tempDir()
        try {
            val art = byteArrayOf(1, 2, 3, 4)
            putDirectorySidecarSong(
                dir,
                "Artist - Song.flac",
                SidecarSong(
                    title = "Song",
                    artist = "Artist",
                    genres = listOf("rock"),
                    artworkJpegBase64 = java.util.Base64.getEncoder().encodeToString(art),
                    fetchedAtEpochMs = 42L,
                ),
            )
            val loaded = readDirectorySidecar(dir)!!
            val song = loaded.songs["Artist - Song.flac"]!!
            assertEquals("Song", song.title)
            assertEquals(listOf("rock"), song.genres)
            assertTrue(File(dir, DIRECTORY_SIDECAR_FILE).isFile)
            val decoded = java.util.Base64.getDecoder().decode(song.artworkJpegBase64!!)
            assertTrue(decoded.contentEquals(art))
            assertEquals(42L, loaded.updatedAtEpochMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun putKeepsOtherSongs() {
        val dir = tempDir()
        try {
            putDirectorySidecarSong(dir, "a.mp3", SidecarSong(title = "A"))
            putDirectorySidecarSong(dir, "b.mp3", SidecarSong(title = "B"))
            val loaded = readDirectorySidecar(dir)!!
            assertEquals(2, loaded.songs.size)
            assertEquals("A", loaded.songs["a.mp3"]?.title)
            assertEquals("B", loaded.songs["b.mp3"]?.title)
        } finally {
            dir.deleteRecursively()
        }
    }
}
