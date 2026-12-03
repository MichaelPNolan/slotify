package com.slotify.app.data

import kotlin.test.Test
import kotlin.test.assertEquals

class EmptyFieldsFillTest {

    @Test
    fun tagsNeverOverwriteVisibleFields() {
        val stored = TrackMetadata(
            trackKey = "k",
            title = "User Title",
            artist = "User Artist",
            album = "User Album",
        )
        val out = fillBlankIdentity(
            stored,
            fileTitle = "Tag Title",
            fileArtist = "Tag Artist",
            fileAlbum = "Tag Album",
            filenameArtist = "File Artist",
            filenameTitle = "File Title",
        )
        assertEquals("User Title", out.title)
        assertEquals("User Artist", out.artist)
        assertEquals("User Album", out.album)
    }

    @Test
    fun filenameArtistFillsEmptyArtist() {
        val stored = TrackMetadata(trackKey = "k", title = "Song")
        val out = fillBlankIdentity(
            stored,
            fileTitle = null,
            fileArtist = null,
            fileAlbum = null,
            filenameArtist = "Aoi Teshima",
            filenameTitle = null,
        )
        assertEquals("Aoi Teshima", out.artist)
        assertEquals("Song", out.title)
    }

    @Test
    fun lockedAlbumIsNotFilledFromTags() {
        val stored = TrackMetadata(trackKey = "k", album = "Pinned", albumLocked = true)
        val out = fillBlankIdentity(stored, fileAlbum = "Tag Album")
        assertEquals("Pinned", out.album)
    }
}
