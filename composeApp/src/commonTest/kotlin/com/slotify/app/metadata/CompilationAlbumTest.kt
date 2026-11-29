package com.slotify.app.metadata

import com.slotify.app.data.TrackMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CompilationAlbumTest {

    @Test
    fun detectsCompilationTitles() {
        assertTrue(isCompilationAlbumName("Greatest Hits"))
        assertTrue(isCompilationAlbumName("The Best Of Deep Purple"))
        assertTrue(isCompilationAlbumName("Purple Hits"))
        assertTrue(isCompilationAlbumName("Anthology"))
        assertTrue(isCompilationAlbumName("Their Greatest Hits"))
        assertTrue(isCompilationAlbumName("now! hits collection"))
    }

    @Test
    fun acceptsStudioAlbumTitles() {
        assertFalse(isCompilationAlbumName("Deep Purple in Rock"))
        assertFalse(isCompilationAlbumName("Machine Head"))
        assertFalse(isCompilationAlbumName("Rumours"))
        assertFalse(isCompilationAlbumName("A Night at the Opera"))
        assertFalse(isCompilationAlbumName(""))
    }

    @Test
    fun rejectedNameIsKeptOnMetadata() {
        val meta = TrackMetadata(
            trackKey = "k",
            album = "",
            albumRejected = true,
            albumRejectedName = "Greatest Hits",
        )
        assertEquals("Greatest Hits", meta.albumRejectedName)
        assertTrue(meta.albumRejected)
    }
}
