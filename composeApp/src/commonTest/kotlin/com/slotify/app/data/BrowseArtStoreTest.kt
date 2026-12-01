package com.slotify.app.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowseArtStoreTest {

    @Test
    fun putAndGetArtistArt() {
        var stored: String? = null
        val store = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 42L })
        assertNull(store.artist("Queen"))
        val saved = store.putArtist(
            "Queen",
            BrowseArtEntry(url = "http://x/queen.jpg", provider = "wikipedia"),
        )
        assertEquals(42L, saved.fetchedAtEpochMs)
        assertEquals("http://x/queen.jpg", store.artist("  QUEEN ")?.url)
        assertEquals("wikipedia", store.artist("queen")?.provider)
    }

    @Test
    fun negativeCacheRoundTrips() {
        var stored: String? = null
        val store = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 1L })
        store.putArtist("Nobody", BrowseArtEntry(notFound = true))
        assertTrue(store.artist("Nobody")!!.notFound)
        val reader = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 2L })
        assertTrue(reader.artist("nobody")!!.notFound)
    }

    @Test
    fun albumKeyIsolationByArtistAndTitle() {
        var stored: String? = null
        val store = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 1L })
        store.putAlbum("Queen", "Jazz", BrowseArtEntry(url = "http://x/jazz.jpg"))
        store.putAlbum("Night Owl", "Jazz", BrowseArtEntry(url = "http://x/owl.jpg"))
        assertEquals("http://x/jazz.jpg", store.album("Queen", "Jazz")?.url)
        assertEquals("http://x/owl.jpg", store.album("night owl", "jazz")?.url)
        assertNull(store.album("Queen", "Other"))
    }

    @Test
    fun roundTripsThroughJson() {
        var stored: String? = null
        val w = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 9L })
        w.putArtist("Abba", BrowseArtEntry(url = "http://x/a.jpg", provider = "wikidata"))
        w.putAlbum("Abba", "Arrival", BrowseArtEntry(url = "http://x/arr.jpg"))
        val r = BrowseArtStore(read = { stored }, write = { stored = it }, now = { 10L })
        assertEquals("http://x/a.jpg", r.artist("Abba")?.url)
        assertEquals("http://x/arr.jpg", r.album("Abba", "Arrival")?.url)
        assertEquals(2, r.load().artists.size + r.load().albums.size)
    }
}
