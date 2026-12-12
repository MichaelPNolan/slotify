package com.slotify.app.state

import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.model.RemoteArtist
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AlbumPolicyServiceTest {

    private fun row(album: String, locked: Boolean = false, rejected: Boolean = false) =
        ResolvedPlaylistTrack(
            remote = RemoteTrack(
                id = null,
                uri = null,
                name = "Song",
                artists = listOf(RemoteArtist(name = "Artist")),
                albumName = null,
            ),
        ).let { r ->
            // policy only uses get/put host — row identity unused by service
            r
        }

    private class Fixture {
        var meta: TrackMetadata? = TrackMetadata(
            trackKey = "k",
            album = "Great Album",
            albumLocked = false,
        )
        var cancelled = false
        var status: String? = "stale"
        val messages = mutableListOf<String>()
        val service = AlbumPolicyService(
            emit = { messages += it },
            host = AlbumPolicyService.Host(
                getMeta = { meta },
                putMeta = { _, m -> meta = m; m },
                cancelAlbumSearch = { cancelled = true },
                setSearchStatus = { status = it },
            ),
        )
    }

    @Test
    fun rejectClearsAlbumAndKeepsBannedName() {
        val f = Fixture()
        f.service.rejectAlbumName(row("x"))
        val m = f.meta!!
        assertTrue(m.albumRejected)
        assertEquals("Great Album", m.albumRejectedName)
        assertEquals("", m.album)
        assertFalse(m.albumLocked)
        assertTrue(f.cancelled)
        assertEquals(null, f.status)
        assertTrue(f.messages.first().contains("rejected"))
    }

    @Test
    fun lockRequiresRealAlbumName() {
        val f = Fixture()
        f.meta = f.meta!!.copy(album = "")
        f.service.toggleAlbumLock(row("x"))
        assertEquals(false, f.meta!!.albumLocked)
        assertTrue(f.messages.first().contains("before locking"))
    }

    @Test
    fun lockTogglesOnThenOff() {
        val f = Fixture()
        f.service.toggleAlbumLock(row("x"))
        assertTrue(f.meta!!.albumLocked)
        f.service.toggleAlbumLock(row("x"))
        assertFalse(f.meta!!.albumLocked)
    }
}
