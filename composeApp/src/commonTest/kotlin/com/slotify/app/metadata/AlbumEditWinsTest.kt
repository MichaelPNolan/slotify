package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

class AlbumEditWinsTest {

    private fun storeWith(meta: TrackMetadata): MetadataStore {
        val store = testMetadataStore(1L)
        store.put(meta)
        return store
    }

    private fun service(store: MetadataStore) = MusicMetaService(store = store)

    @Test
    fun providerAlbumDoesNotClobberManualEdit() {
        val store = storeWith(TrackMetadata(trackKey = "k", album = "My Edit"))
        service(store).putAlbumUnlessEdited("k", "Provider Guess", isThai = false)
        assertEquals("My Edit", store.get("k")?.album)
    }

    @Test
    fun providerAlbumFillsBlankStore() {
        val store = storeWith(TrackMetadata(trackKey = "k", album = ""))
        service(store).putAlbumUnlessEdited("k", "Provider Guess", isThai = false)
        assertEquals("Provider Guess", store.get("k")?.album)
    }

    @Test
    fun providerAlbumSkipsLockedStore() {
        val store = storeWith(TrackMetadata(trackKey = "k", album = "Pinned", albumLocked = true))
        service(store).putAlbumUnlessEdited("k", "Provider Guess", isThai = false)
        assertEquals("Pinned", store.get("k")?.album)
    }

    @Test
    fun providerAlbumFillsBlankAfterPriorReject() {
        // Reject = ban list, not “give up”. Blank album + banned “X” may
        // accept a *different* provider name.
        val store = storeWith(
            TrackMetadata(
                trackKey = "k",
                album = "",
                albumRejected = true,
                albumRejectedName = "X",
                albumRejectedNames = listOf("X"),
            ),
        )
        service(store).putAlbumUnlessEdited("k", "Provider Guess", isThai = false)
        assertEquals("Provider Guess", store.get("k")?.album)
        assertEquals(true, store.get("k")!!.isAlbumBanned("X"))
    }

    @Test
    fun providerAlbumSkipsBannedName() {
        val store = storeWith(
            TrackMetadata(
                trackKey = "k",
                album = "",
                albumRejected = true,
                albumRejectedName = "X",
                albumRejectedNames = listOf("X"),
            ),
        )
        service(store).putAlbumUnlessEdited("k", "X", isThai = false)
        assertEquals("", store.get("k")?.album)
        assertEquals(true, store.get("k")!!.isAlbumBanned("X"))
        assertEquals("X", store.get("k")?.albumRejectedName)
    }

    @Test
    fun rejectedNameStaysBannedAfterFlagClearedByManualSearch() {
        // Search-after-reject: reject flag cleared for a *new* name, but the
        // rejected title remains in albumRejectedName so enrich/backfill still
        // refuse to re-accept it (AppCoordinator.runAlbumSearchOnce keeps the name).
        val store = storeWith(
            TrackMetadata(
                trackKey = "k",
                album = "Good Album",
                albumRejected = false,
                albumRejectedName = "Bad Guess",
            ),
        )
        // Auto-fill still blocked by a stored album; banned name is on the row.
        service(store).putAlbumUnlessEdited("k", "Bad Guess", isThai = false)
        assertEquals("Good Album", store.get("k")?.album)
        assertEquals("Bad Guess", store.get("k")?.albumRejectedName)
    }

    @Test
    fun sidecarRoundTripKeepsRejectFlags() {
        val meta = TrackMetadata(
            trackKey = "lib:/x/a.mp3",
            album = "",
            albumRejected = true,
            albumRejectedName = "Wrong LP",
            albumLocked = false,
        )
        val song = trackMetadataToSidecarSong(meta, previous = null)
        assertEquals(true, song.albumRejected)
        assertEquals("Wrong LP", song.albumRejectedName)
        val back = sidecarSongToTrackMetadata("lib:/x/a.mp3", song)
        assertEquals(true, back.albumRejected)
        assertEquals("Wrong LP", back.albumRejectedName)
        assertEquals("", back.album)
    }
}
