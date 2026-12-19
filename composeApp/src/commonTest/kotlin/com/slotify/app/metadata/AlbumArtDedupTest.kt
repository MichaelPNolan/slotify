package com.slotify.app.metadata

import com.slotify.app.library.CoverArtReader
import com.slotify.app.model.LocalTrack
import com.slotify.app.state.BrowseArtCoordinator
import com.slotify.app.state.PendingAlbumArtOverwrite
import com.slotify.app.ui.albumArtFileInDir
import com.slotify.app.ui.pruneAlbumArtDuplicatesInDir
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlbumArtDedupTest {

    // Valid 1x1 RGB PNGs (red and blue) so decodesAsImage/compressBrowseArtImage succeed on Android host tests.
    private val pngRed: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC",
    )
    private val pngBlue: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgYPgPAAEDAQAIicLsAAAAAElFTkSuQmCC",
    )

    private class TestHarness(
        val coordinator: BrowseArtCoordinator,
        val store: BrowseArtStore,
        private val job: Job,
    ) {
        suspend fun awaitIdle() {
            while (true) {
                val kids = job.children.toList()
                if (kids.isEmpty()) break
                kids.joinAll()
            }
        }
    }

    private fun buildCoordinator(
        tmpDir: File,
        library: List<LocalTrack> = emptyList(),
        artReader: CoverArtReader = object : CoverArtReader {
            override suspend fun readArt(path: String): ByteArray? = null
        },
    ): TestHarness {
        var artistsJson: String? = null
        var albumsJson: String? = null
        val store = BrowseArtStore(
            readArtists = { artistsJson },
            writeArtists = { artistsJson = it },
            readAlbums = { albumsJson },
            writeAlbums = { albumsJson = it },
            now = { 1_000L },
        )
        val metaStore = testMetadataStore(0L)
        val musicMeta = MusicMetaService(store = metaStore)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = BrowseArtCoordinator(
            scope = scope,
            store = store,
            musicMeta = musicMeta,
            metadataStore = metaStore,
            coverArtReader = artReader,
            emit = {},
            host = BrowseArtCoordinator.Host(
                showMessage = {},
                libraryTracks = { library },
                effectiveAlbumName = { it.album },
            ),
            browseArtDir = File(tmpDir, "browse_art"),
        )
        return TestHarness(coordinator, store, scope.coroutineContext[Job]!!)
    }

    @Test
    fun pruneRemovesOldAlbumFilesAndTrackSidecarsButPreservesReferencedAndAudio() {
        val tmp = Files.createTempDirectory("slotify-art-prune").toFile()
        try {
            val browseDir = File(tmp, "browse_art").apply { mkdirs() }
            val canonical = albumArtFileInDir(browseDir, "Radiohead", "OK Computer")
            canonical.writeBytes(pngRed)

            val oldUrlFile = File(browseDir, "old-hash.jpg").apply { writeBytes(pngBlue) }
            val namedDup = File(browseDir, "OK_Computer.jpg").apply { writeBytes(pngBlue) }
            val sharedFile = File(browseDir, "shared-artist.jpg").apply { writeBytes(pngRed) }
            val otherAlbumFile = File(browseDir, "album-other.jpg").apply { writeBytes(pngRed) }

            val track1 = File(tmp, "01 - Airbag.opus").apply { writeBytes("audio".toByteArray()) }
            val track1Cover = File(tmp, "01 - Airbag.opus.cover.jpg").apply { writeBytes(pngBlue) }
            val track2 = File(tmp, "02 - Paranoid Android.opus").apply { writeBytes("audio".toByteArray()) }
            val track2Cover = File(tmp, "02 - Paranoid Android.opus.cover.jpg").apply { writeBytes(pngBlue) }

            val removed = pruneAlbumArtDuplicatesInDir(
                browseArtDir = browseDir,
                artist = "Radiohead",
                album = "OK Computer",
                previousUrl = "file://${oldUrlFile.absolutePath}",
                keepUrl = "file://${canonical.absolutePath}",
                referencedUrls = setOf(
                    "file://${canonical.absolutePath}",
                    "file://${sharedFile.absolutePath}",
                    "file://${otherAlbumFile.absolutePath}",
                ),
                trackPaths = listOf(track1.absolutePath, track2.absolutePath),
            )

            assertEquals(4, removed)
            assertTrue(canonical.isFile)
            assertTrue(sharedFile.isFile)
            assertTrue(otherAlbumFile.isFile)
            assertFalse(oldUrlFile.isFile)
            assertFalse(namedDup.isFile)
            assertFalse(track1Cover.isFile)
            assertFalse(track2Cover.isFile)
            assertTrue(track1.isFile)
            assertTrue(track2.isFile)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun overwritePromptProtectsExistingAlbumArtUntilConfirmed() = runBlocking {
        val tmp = Files.createTempDirectory("slotify-art-overwrite").toFile()
        try {
            val trackFile = File(tmp, "01 - Track.opus").apply { writeBytes("audio".toByteArray()) }
            val trackCover = File(tmp, "01 - Track.opus.cover.jpg").apply { writeBytes(pngBlue) }
            val track = LocalTrack(
                filePath = trackFile.absolutePath,
                title = "Track",
                artist = "Massive Attack",
                album = "Mezzanine",
            )
            val imgA = File(tmp, "a.png").apply { writeBytes(pngRed) }
            val imgB = File(tmp, "b.png").apply { writeBytes(pngBlue) }

            val harness = buildCoordinator(tmp, library = listOf(track))
            val coordinator = harness.coordinator
            val store = harness.store

            // First save on empty album: applies immediately, no overwrite prompt.
            coordinator.setAlbumArt("Massive Attack", "Mezzanine", "file://${imgA.absolutePath}", track = track)
            harness.awaitIdle()
            assertNull(coordinator.pendingAlbumArtOverwrite.value)
            val firstUrl = store.album("Massive Attack", "Mezzanine")?.url
            assertNotNull(firstUrl)
            assertTrue(firstUrl.startsWith("file://"))
            assertFalse(trackCover.isFile, "Pruning on album update should drop duplicate track .cover.jpg")

            // Trying to store a different image prompts instead of silently overwriting.
            coordinator.setAlbumArt("Massive Attack", "Mezzanine", "file://${imgB.absolutePath}", track = track)
            harness.awaitIdle()
            val pending: PendingAlbumArtOverwrite? = coordinator.pendingAlbumArtOverwrite.value
            assertNotNull(pending)
            assertEquals(firstUrl, store.album("Massive Attack", "Mezzanine")?.url)

            // Declining keeps the first artwork intact.
            coordinator.resolveAlbumArtOverwrite(overwrite = false)
            harness.awaitIdle()
            assertNull(coordinator.pendingAlbumArtOverwrite.value)
            assertEquals(firstUrl, store.album("Massive Attack", "Mezzanine")?.url)

            // Repeating and confirming overwrites cleanly with one canonical file.
            coordinator.setAlbumArt("Massive Attack", "Mezzanine", "file://${imgB.absolutePath}", track = track)
            harness.awaitIdle()
            assertNotNull(coordinator.pendingAlbumArtOverwrite.value)
            coordinator.resolveAlbumArtOverwrite(overwrite = true)
            harness.awaitIdle()
            assertNull(coordinator.pendingAlbumArtOverwrite.value)
            val updatedUrl = store.album("Massive Attack", "Mezzanine")?.url
            assertNotNull(updatedUrl)
            assertTrue(updatedUrl.startsWith("file://"))
            val browseFiles = File(tmp, "browse_art").listFiles { f -> f.isFile }?.toList().orEmpty()
            assertEquals(1, browseFiles.size, "Exactly one canonical artwork file should exist for the album")
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun storeRemoteAlbumArtIfMissingNeverPromptsOrOverwritesExistingArt() = runBlocking {
        val tmp = Files.createTempDirectory("slotify-art-auto-guard").toFile()
        try {
            val track = LocalTrack(
                filePath = File(tmp, "01 - Track.opus").apply { writeBytes("audio".toByteArray()) }.absolutePath,
                title = "Track",
                artist = "Massive Attack",
                album = "Mezzanine",
            )
            val imgA = File(tmp, "a.png").apply { writeBytes(pngRed) }
            val imgB = File(tmp, "b.png").apply { writeBytes(pngBlue) }

            val harness = buildCoordinator(tmp, library = listOf(track))
            val coordinator = harness.coordinator
            val store = harness.store

            // Populate album art first.
            coordinator.setAlbumArt("Massive Attack", "Mezzanine", "file://${imgA.absolutePath}", track = track)
            harness.awaitIdle()
            val pinnedUrl = store.album("Massive Attack", "Mezzanine")?.url
            assertNotNull(pinnedUrl)

            // Automatic store with a different URL must silently skip — no overwrite prompt, no clobber.
            coordinator.storeRemoteAlbumArtIfMissing(
                artist = "Massive Attack",
                album = "Mezzanine",
                newUrl = "file://${imgB.absolutePath}",
                provider = "lastfm",
                newBytes = pngBlue,
                track = track,
            )
            harness.awaitIdle()

            assertNull(coordinator.pendingAlbumArtOverwrite.value)
            assertEquals(pinnedUrl, store.album("Massive Attack", "Mezzanine")?.url)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun ensureAlbumArtPromotesExistingTrackMetadataArtWithoutProviderSearch() = runBlocking<Unit> {
        val tmp = Files.createTempDirectory("slotify-art-meta-reuse").toFile()
        try {
            val track = LocalTrack(
                filePath = File(tmp, "01 - Track.opus").apply { writeBytes("audio".toByteArray()) }.absolutePath,
                title = "Track",
                artist = "Portishead",
                album = "Dummy",
            )
            val existingCover = File(tmp, "existing.png").apply { writeBytes(pngRed) }

            var artistsJson: String? = null
            var albumsJson: String? = null
            val store = BrowseArtStore(
                readArtists = { artistsJson },
                writeArtists = { artistsJson = it },
                readAlbums = { albumsJson },
                writeAlbums = { albumsJson = it },
                now = { 1_000L },
            )
            val metaStore = testMetadataStore(0L)
            val metaKey = canonicalTrackKey(track.filePath)
            metaStore.put(
                TrackMetadata(
                    trackKey = metaKey,
                    artist = "Portishead",
                    album = "Dummy",
                    artworkUrl = "file://${existingCover.absolutePath}",
                    artworkProvider = "itunes",
                ),
            )
            val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val localJob = localScope.coroutineContext[Job]!!
            val localCoordinator = BrowseArtCoordinator(
                scope = localScope,
                store = store,
                musicMeta = MusicMetaService(store = metaStore),
                metadataStore = metaStore,
                coverArtReader = object : CoverArtReader {
                    override suspend fun readArt(path: String): ByteArray? = null
                },
                emit = {},
                host = BrowseArtCoordinator.Host(
                    showMessage = {},
                    libraryTracks = { listOf(track) },
                    effectiveAlbumName = { it.album },
                ),
                browseArtDir = File(tmp, "browse_art"),
            )

            localCoordinator.ensureAlbumArt("Portishead", "Dummy", listOf(track))
            localJob.children.toList().joinAll()

            val stored = store.album("Portishead", "Dummy")
            assertNotNull(stored)
            val storedUrl = stored.url
            assertNotNull(storedUrl)
            assertTrue(storedUrl.startsWith("file://"))
            assertEquals("itunes", stored.provider)
            assertNull(localCoordinator.pendingAlbumArtOverwrite.value)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
