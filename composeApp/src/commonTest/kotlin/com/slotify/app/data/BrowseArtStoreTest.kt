package com.slotify.app.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowseArtStoreTest {

    private class Mem {
        var artists: String? = null
        var albums: String? = null
        var legacy: String? = null
        val store: BrowseArtStore
            get() = BrowseArtStore(
                readArtists = { artists },
                writeArtists = { artists = it },
                readAlbums = { albums },
                writeAlbums = { albums = it },
                readLegacy = { legacy },
                now = { 1L },
            )
    }

    @Test
    fun putAndGetArtistArt() {
        val m = Mem()
        val store = m.store
        assertNull(store.artist("Queen"))
        val saved = store.putArtist(
            "Queen",
            BrowseArtEntry(url = "http://x/queen.jpg", provider = "wikipedia"),
        )
        assertEquals(1L, saved.fetchedAtEpochMs)
        assertEquals("http://x/queen.jpg", store.artist("  QUEEN ")?.url)
        assertEquals("wikipedia", store.artist("queen")?.provider)
        assertTrue(m.artists!!.contains("queen"))
        // Albums file untouched by artist-only writes.
        assertNull(m.albums)
    }

    @Test
    fun negativeCacheRoundTrips() {
        val m = Mem()
        m.store.putArtist("Nobody", BrowseArtEntry(notFound = true))
        assertTrue(m.store.artist("Nobody")!!.notFound)
        val reader = m.store
        assertTrue(reader.artist("nobody")!!.notFound)
    }

    @Test
    fun albumKeyIsolationByArtistAndTitle() {
        val m = Mem()
        val store = m.store
        store.putAlbum("Queen", "Jazz", BrowseArtEntry(url = "http://x/jazz.jpg"))
        store.putAlbum("Night Owl", "Jazz", BrowseArtEntry(url = "http://x/owl.jpg"))
        assertEquals("http://x/jazz.jpg", store.album("Queen", "Jazz")?.url)
        assertEquals("http://x/owl.jpg", store.album("night owl", "jazz")?.url)
        assertNull(store.album("Queen", "Other"))
        assertTrue(m.albums!!.contains("jazz"))
        assertNull(m.artists)
    }

    @Test
    fun roundTripsThroughSplitJson() {
        val m = Mem()
        val w = m.store
        w.putArtist("Abba", BrowseArtEntry(url = "http://x/a.jpg", provider = "wikidata"))
        w.putAlbum("Abba", "Arrival", BrowseArtEntry(url = "http://x/arr.jpg"))
        val r = m.store
        assertEquals("http://x/a.jpg", r.artist("Abba")?.url)
        assertEquals("http://x/arr.jpg", r.album("Abba", "Arrival")?.url)
        // Separate files: artist write never requires albums.json to parse.
        assertTrue(m.artists!!.contains("abba"))
        assertTrue(m.albums!!.contains("arrival"))
    }

    @Test
    fun migratesLegacyCombinedFileOnce() {
        val m = Mem()
        m.legacy = """{"artists":{"queen":{"url":"http://x/q.jpg"}},"albums":{"queen␟jazz":{"url":"http://x/j.jpg"}}}"""
        val store = m.store
        assertEquals("http://x/q.jpg", store.artist("Queen")?.url)
        assertEquals("http://x/j.jpg", store.album("Queen", "Jazz")?.url)
        assertTrue(m.artists!!.contains("queen"))
        assertTrue(m.albums!!.contains("jazz"))
    }

    @Test
    fun trackKeysStoredOnArtistAndAlbum() {
        val m = Mem()
        m.store.putArtist(
            "Muse",
            BrowseArtEntry(url = "http://x/m.jpg"),
            trackKeys = listOf("lib:/a.mp3", "lib:/b.mp3", "lib:/a.mp3"),
        )
        assertEquals(listOf("lib:/a.mp3", "lib:/b.mp3"), m.store.artist("Muse")!!.trackKeys)
        m.store.putAlbum(
            "Muse",
            "Origin",
            BrowseArtEntry(url = "http://x/o.jpg"),
            trackKeys = listOf("lib:/a.mp3"),
        )
        assertEquals(listOf("lib:/a.mp3"), m.store.album("Muse", "Origin")!!.trackKeys)
    }

    @Test
    fun rePutKeepsExistingTrackKeysWhenCallerOmitsThem() {
        val m = Mem()
        m.store.putArtist(
            "Muse",
            BrowseArtEntry(url = "http://x/1.jpg"),
            trackKeys = listOf("lib:/a.mp3"),
        )
        m.store.putArtist("Muse", BrowseArtEntry(url = "http://x/2.jpg"))
        assertEquals("http://x/2.jpg", m.store.artist("Muse")!!.url)
        assertEquals(listOf("lib:/a.mp3"), m.store.artist("Muse")!!.trackKeys)
    }
}
