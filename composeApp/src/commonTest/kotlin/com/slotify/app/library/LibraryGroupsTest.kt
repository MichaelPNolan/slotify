package com.slotify.app.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LibraryGroupsTest {

    private fun track(
        path: String,
        title: String,
        artist: String?,
        album: String?,
        trackNumber: Int? = null,
    ) = com.slotify.app.model.LocalTrack(
        filePath = path,
        title = title,
        artist = artist,
        album = album,
        trackNumber = trackNumber,
    )

    @Test
    fun groupsByArtistThenAlbum() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/a/1.mp3", "One", "Queen", "A Night at the Opera", 1),
                track("/a/2.mp3", "Two", "Queen", "A Night at the Opera", 2),
                track("/b/1.mp3", "Bohemian", "Queen", "A Night at the Opera", 1),
                track("/c/1.mp3", "Solo", "Madonna", "True Blue", 1),
            ),
        )
        assertEquals(listOf("Madonna", "Queen"), groups.map { it.name })
        val queen = groups.first { it.name == "Queen" }
        assertEquals(3, queen.trackCount)
        assertEquals(listOf("A Night at the Opera"), queen.albums.map { it.name })
        assertEquals(3, queen.albums.first().trackCount)
        // Track numbers order within the album (1, 1, 2 — path order secondary via title).
        assertEquals(listOf("Bohemian", "One", "Two"), queen.albums.first().tracks.map { it.displayTitle })
    }

    @Test
    fun unknownArtistAndAlbumSortLast() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/x/1.mp3", "Zed", null, null),
                track("/y/1.mp3", "Alpha", "Abba", null),
                track("/z/1.mp3", "Beta", null, "  "),
            ),
        )
        assertEquals(listOf("Abba", "Unknown artist"), groups.map { it.name })
        val unknown = groups.last()
        assertEquals(listOf("Unknown album"), unknown.albums.map { it.name })
        assertEquals(2, unknown.trackCount)
    }

    @Test
    fun blankAlbumFallsIntoUnknownBucket() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/1.mp3", "T", "Artist", "  "),
                track("/2.mp3", "U", "Artist", "Real Album"),
            ),
        )
        val albums = groups.single().albums
        assertEquals(listOf("Real Album", "Unknown album"), albums.map { it.name })
    }

    @Test
    fun duplicateFilePathIgnored() {
        val t = track("/dup.mp3", "Same", "A", "B")
        val groups = groupLibraryByArtist(listOf(t, t.copy()))
        assertEquals(1, groups.single().trackCount)
    }

    @Test
    fun albumCaseVariantsMergeIntoOneGroup() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/1.mp3", "One", "Queen", "A Night at the Opera", 1),
                track("/2.mp3", "Two", "Queen", "a night at the opera", 2),
                track("/3.mp3", "Three", "Queen", "A NIGHT AT THE OPERA", 3),
            ),
        )
        val queen = groups.single()
        assertEquals(1, queen.albums.size, "case variants must be one album: ${queen.albums.map { it.name }}")
        assertEquals(3, queen.albums.single().trackCount)
        // Display prefers title-like casing.
        assertEquals("A Night at the Opera", queen.albums.single().name)
    }

    @Test
    fun multiArtistTrackFansOutUnderEachCredit() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/m/1.mp3", "Duet", "Alice; Bob", "Shared Album", 1),
                track("/s/1.mp3", "Solo", "Carol", "Her Album", 1),
            ),
        )
        assertEquals(listOf("Alice", "Bob", "Carol"), groups.map { it.name })
        assertEquals(1, groups.first { it.name == "Alice" }.trackCount)
        assertEquals(1, groups.first { it.name == "Bob" }.trackCount)
        // Same file under both credits — not a second library row elsewhere.
        assertEquals(
            groups.first { it.name == "Alice" }.tracks.single().filePath,
            groups.first { it.name == "Bob" }.tracks.single().filePath,
        )
    }

    @Test
    fun artistCaseVariantsMergeIntoOneGroup() {
        val groups = groupLibraryByArtist(
            listOf(
                track("/p/1.mp3", "One", "A Perfect Circle", "Amotive", 1),
                track("/p/2.mp3", "Two", "A perfect circle", "Amotive", 2),
                track("/p/3.mp3", "Three", "A PERFECT CIRCLE", "Thirteenth Step", 1),
                track("/q/1.mp3", "Other", "Queen", "Jazz", 1),
            ),
        )
        assertEquals(listOf("A Perfect Circle", "Queen"), groups.map { it.name })
        val apc = groups.first { it.name.equals("a perfect circle", ignoreCase = true) }
        assertEquals(3, apc.trackCount)
        // Display prefers the spelling with more capitals on a frequency tie.
        assertEquals("A Perfect Circle", pickArtistDisplayName(
            listOf("A perfect circle", "A Perfect Circle", "A perfect circle"),
        ))
    }

    @Test
    fun friendsTokenStrippedFromArtistFanOut() {
        val groups = groupLibraryByArtist(
            listOf(track("/f/1.mp3", "Song", "John and Friends", null)),
        )
        assertEquals(listOf("John"), groups.map { it.name })
    }

    @Test
    fun albumTracksInOrderUsesTrackNumberThenTitle() {
        val ordered = albumTracksInOrder(
            listOf(
                track("/b.mp3", "Bee", "A", "X", 2),
                track("/a.mp3", "Aye", "A", "X", 2),
                track("/c.mp3", "Cee", "A", "X", 1),
            ),
        )
        assertEquals(listOf("Cee", "Aye", "Bee"), ordered.map { it.displayTitle })
    }

    @Test
    fun emptyLibraryYieldsEmptyList() {
        assertTrue(groupLibraryByArtist(emptyList()).isEmpty())
    }

    @Test
    fun needsTagWriteWhenArtistOrAlbumMissing() {
        assertTrue(track("/x.mp3", "T", null, null).needsTagWrite())
        assertTrue(track("/x.mp3", "T", "Unknown artist", null).needsTagWrite())
        assertTrue(track("/x.mp3", "T", "Queen", "Unknown album").needsTagWrite())
        assertTrue(!track("/x.mp3", "T", "Queen", "Greatest Hits").needsTagWrite())
    }

    @Test
    fun browseShowsChildFoldersAndFilesHereOnly() {
        val tracks = listOf(
            track("/music/Queen/Album/01.mp3", "One", "Queen", "Album", 1),
            track("/music/Queen/Album/02.mp3", "Two", "Queen", "Album", 2),
            track("/music/Madonna/True Blue/01.mp3", "Papa", "Madonna", "True Blue", 1),
            track("/music/Root Song.mp3", "Root", "X", "Y"),
            track("/music/Queen/Direct.mp3", "Direct", "Queen", null),
        )
        val atMusic = browseDirectory(tracks, "/music")
        assertEquals(listOf("/music/Madonna", "/music/Queen"), atMusic.subdirs.map { it.path })
        assertEquals(mapOf("/music/Madonna" to 1, "/music/Queen" to 3),
            atMusic.subdirs.associate { it.path to it.trackCount })
        assertEquals(listOf("Root"), atMusic.files.map { it.displayTitle })

        val atQueen = browseDirectory(tracks, "/music/Queen")
        assertEquals(listOf("/music/Queen/Album"), atQueen.subdirs.map { it.path })
        assertEquals(listOf("Direct"), atQueen.files.map { it.displayTitle })

        val atAlbum = browseDirectory(tracks, "/music/Queen/Album")
        assertTrue(atAlbum.subdirs.isEmpty())
        assertEquals(listOf("One", "Two"), atAlbum.files.map { it.displayTitle })
    }

    @Test
    fun tracksUnderDirectoryIsRecursive() {
        val tracks = listOf(
            track("/music/Queen/Album/01.mp3", "One", "Queen", "Album", 1),
            track("/music/Madonna/01.mp3", "Papa", "Madonna", "TB", 1),
        )
        val under = tracksUnderDirectory(tracks, "/music/Queen")
        assertEquals(listOf("One"), under.map { it.displayTitle })
        assertEquals(2, tracksUnderDirectory(tracks, "/music").size)
    }

    @Test
    fun defaultBrowseRootPrefersCoveringLibraryRoot() {
        val tracks = listOf(track("/home/u/Music/Queen/01.mp3", "One", "Queen", "A"))
        assertEquals(
            "/home/u/Music",
            defaultBrowseRoot(tracks, listOf("/home/u/Music", "/elsewhere")),
        )
        // No covering root → common ancestor of track dirs.
        assertEquals(
            "/data/band",
            defaultBrowseRoot(
                listOf(
                    track("/data/band/album/01.mp3", "A", "B", "C"),
                    track("/data/band/live/01.mp3", "L", "B", "D"),
                ),
                listOf("/nope"),
            ),
        )
    }

    @Test
    fun pathCrumbsWalkAbsolutePaths() {
        assertEquals(
            listOf("/home", "/home/u", "/home/u/Music"),
            pathCrumbs("/home/u/Music"),
        )
        assertEquals(emptyList(), pathCrumbs(""))
        assertEquals(listOf("a", "a/b"), pathCrumbs("a/b"))
    }

    @Test
    fun parentDirectoryClimbsOneLevel() {
        assertEquals("/music/Queen", parentDirectory("/music/Queen/Album"))
        assertEquals("/music", parentDirectory("/music/Queen"))
        assertEquals(null, parentDirectory("/music"))
        assertEquals(null, parentDirectory(""))
    }
}
