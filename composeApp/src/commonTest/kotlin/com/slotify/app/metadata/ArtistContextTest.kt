package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

class ArtistContextTest {

    @Test
    fun unknownPlaceholderIsNotAKnownArtist() {
        assertEquals(null, knownArtistName("Unknown artist"))
        assertEquals(null, knownArtistName("  unknown artist  "))
        assertEquals(null, knownArtistName(""))
        assertEquals(null, knownArtistName(null))
        assertEquals("Queen", knownArtistName("Queen"))
    }

    @Test
    fun playlistArtistWinsWhenFileTagsAreUnknown() {
        // File has no artist tag → displayArtist would be "Unknown artist";
        // the playlist row must still drive the metadata query.
        assertEquals(
            "Queen",
            resolveArtistContext(
                storedArtist = null,
                remoteArtistNames = "Queen",
                fileArtist = null,
            ),
        )
        assertEquals(
            "Queen",
            resolveArtistContext(
                storedArtist = "Unknown artist",
                remoteArtistNames = "Queen",
                fileArtist = "Unknown artist",
            ),
        )
    }

    @Test
    fun storedEditBeatsPlaylist() {
        assertEquals(
            "David Bowie",
            resolveArtistContext(
                storedArtist = "David Bowie",
                remoteArtistNames = "Queen; David Bowie",
                fileArtist = "Queen",
            ),
        )
    }

    @Test
    fun fileTagsUsedWhenPlaylistBlank() {
        assertEquals(
            "Muse",
            resolveArtistContext(
                storedArtist = null,
                remoteArtistNames = "",
                fileArtist = "Muse",
            ),
        )
    }

    @Test
    fun emptyWhenNothingKnown() {
        assertEquals(
            "",
            resolveArtistContext(
                storedArtist = "Unknown artist",
                remoteArtistNames = "",
                fileArtist = null,
            ),
        )
    }
}
