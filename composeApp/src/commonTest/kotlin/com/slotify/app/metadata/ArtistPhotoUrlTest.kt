package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtistPhotoUrlTest {

    @Test
    fun acceptsRealImageUrls() {
        assertTrue(
            isUsableArtistPhotoUrl(
                "https://lastfm-img.freetls.fastly.net/i/u/34s/abc123def456.jpg",
            ),
        )
        assertTrue(
            isUsableArtistPhotoUrl(
                "https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/Name.jpg/440px-Name.jpg",
            ),
        )
        assertTrue(
            isUsableArtistPhotoUrl(
                "https://e-cdns-images.dzcdn.net/images/artist/abc/large.jpg",
            ),
        )
    }

    @Test
    fun rejectsBlankAndTiny() {
        assertFalse(isUsableArtistPhotoUrl(null))
        assertFalse(isUsableArtistPhotoUrl(""))
        assertFalse(isUsableArtistPhotoUrl("   "))
        assertFalse(isUsableArtistPhotoUrl("https://x.co"))
        assertFalse(isUsableArtistPhotoUrl("not-a-url"))
    }

    @Test
    fun albumArtAcceptsLocalFileUrls() {
        assertTrue(isUsableAlbumArtUrl("file:///home/u/Music/a.opus.cover.jpg"))
        assertTrue(isUsableAlbumArtUrl("file:///tmp/browse_art/x.jpg"))
        assertFalse(isUsableAlbumArtUrl("file://"))
        assertFalse(isUsableAlbumArtUrl(null))
        assertTrue(
            isUsableAlbumArtUrl(
                "https://lastfm-img.freetls.fastly.net/i/u/34s/abc123def456.jpg",
            ),
        )
    }

    @Test
    fun rejectsLastfmDefaultAvatarWithoutImageExtension() {
        assertFalse(
            isUsableArtistPhotoUrl(
                "https://lastfm.freetls.fastly.net/i/u/64s/2a96cbd8b46e442fc41c2b86b821562f",
            ),
        )
        assertFalse(
            isUsableArtistPhotoUrl(
                "https://lastfm.freetls.fastly.net/i/u/174s/somehashwithnoext",
            ),
        )
    }

    @Test
    fun rejectsLastfmPlaceholderHashEvenWithExtension() {
        assertFalse(
            isUsableArtistPhotoUrl(
                "https://lastfm.freetls.fastly.net/i/u/64s/2a96cbd8b46e442fc41c2b86b821562f.png",
            ),
        )
        assertFalse(
            isUsableArtistPhotoUrl(
                "https://lastfm-img2.akamaized.net/i/u/260x260/2a96cbd8b46e442fc41c2b86b821562f.png",
            ),
        )
    }
}
