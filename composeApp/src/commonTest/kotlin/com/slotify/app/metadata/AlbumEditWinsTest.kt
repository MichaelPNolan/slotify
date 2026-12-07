package com.slotify.app.metadata

import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata
import kotlin.test.Test
import kotlin.test.assertEquals

class AlbumEditWinsTest {

    private fun storeWith(meta: TrackMetadata): MetadataStore {
        val store = MetadataStore(
            readShard = { null },
            writeShard = { _, _ -> },
            now = { 1L },
        )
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
    fun providerAlbumSkipsRejectedStore() {
        val store = storeWith(
            TrackMetadata(trackKey = "k", album = "", albumRejected = true, albumRejectedName = "X"),
        )
        service(store).putAlbumUnlessEdited("k", "Provider Guess", isThai = false)
        assertEquals("", store.get("k")?.album)
        assertEquals(true, store.get("k")?.albumRejected)
    }
}
