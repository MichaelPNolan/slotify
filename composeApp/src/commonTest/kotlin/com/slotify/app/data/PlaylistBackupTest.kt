package com.slotify.app.data

import com.slotify.app.loudness.CorrectionMode
import com.slotify.app.loudness.PlaylistLoudnessProfile
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.PlaylistSource
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.TrackMatch
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.slotify.app.metadata.SidecarSong
import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.metadata.putDirectorySidecarSong
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.metadata.readArtworkCache

class PlaylistBackupTest {

    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun playlist(withFingerprint: Boolean): AppPlaylist {
        val remote = RemoteTrack(
            id = "t1",
            name = "Song",
            artists = listOf(com.slotify.app.model.RemoteArtist(name = "Artist")),
        )
        val local = LocalTrack(filePath = "/music/Artist - Song.mp3", title = "Song", artist = "Artist")
        val row = ResolvedPlaylistTrack(
            remote = remote,
            match = TrackMatch(local, confidence = 1.0),
            fingerprint = if (withFingerprint) {
                TrackFingerprint(sizeBytes = 123L, headHash = "aa", tailHash = "bb")
            } else {
                null
            },
        )
        return AppPlaylist(
            remote = RemotePlaylist(id = "p1", name = "My / Playlist", tracks = listOf(remote)),
            resolvedTracks = listOf(row),
            source = PlaylistSource.JSON,
        )
    }

    private fun backup(
        pl: AppPlaylist,
        extras: Map<String, PlaylistTrackExtra> = emptyMap(),
        playlistLoudness: PlaylistLoudnessProfile? = null,
    ) = PlaylistBackup(
        exportedAtEpochMs = 42L,
        playlist = pl,
        trackExtras = extras,
        playlistLoudness = playlistLoudness,
    )

    @Test
    fun zipContainsPlaylistJsonWithFingerprints() {
        val dest = File.createTempFile("backup", ".zip")
        try {
            writePlaylistBackupZip(backup(playlist(withFingerprint = true)), dest, withFiles = false)
            ZipFile(dest).use { zip ->
                val entry = zip.getEntry("playlist.json")
                assertNotNull(entry)
                val parsed = json.decodeFromString(
                    PlaylistBackup.serializer(),
                    zip.getInputStream(entry).readBytes().decodeToString(),
                )
                assertEquals(42L, parsed.exportedAtEpochMs)
                assertEquals("My / Playlist", parsed.playlist.name)
                val fp = parsed.playlist.resolvedTracks.single().fingerprint
                assertNotNull(fp)
                assertEquals(123L, fp!!.sizeBytes)
                assertNull(zip.getEntry("files/001 - Artist - Song.mp3"))
            }
        } finally {
            dest.delete()
        }
    }

    @Test
    fun zipWithFilesIncludesAudio() {
        val audio = File.createTempFile("fp-audio", ".mp3").also { it.writeBytes(ByteArray(2048) { 3 }) }
        val dest = File.createTempFile("backup", ".zip")
        try {
            val pl = playlist(withFingerprint = false).let { p ->
                p.copy(
                    resolvedTracks = p.resolvedTracks.map { row ->
                        row.copy(
                            match = TrackMatch(
                                row.match!!.local.copy(filePath = audio.absolutePath),
                                confidence = 1.0,
                            ),
                        )
                    },
                )
            }
            writePlaylistBackupZip(backup(pl), dest, withFiles = true)
            ZipFile(dest).use { zip ->
                assertNotNull(zip.getEntry("playlist.json"))
                val files = zip.entries().toList().filter { it.name.startsWith("files/") }
                assertEquals(1, files.size)
                assertTrue(files.single().name.endsWith(".mp3"))
                assertEquals(2048L, files.single().size)
            }
        } finally {
            audio.delete()
            dest.delete()
        }
    }

    @Test
    fun zipCarriesMetadataSidecarArtFingerprintAndLoudness() {
        val dest = File.createTempFile("backup", ".zip")
        try {
            val artBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            val meta = TrackMetadata(
                trackKey = "t1",
                title = "Song",
                artist = "Artist",
                album = "Album",
                lyrics = "[00:01.00] hi",
                genres = listOf("rock"),
            )
            val extra = PlaylistTrackExtra(
                trackKey = "t1",
                sourcePath = "/music/Artist - Song.mp3",
                metadata = meta,
                fingerprint = TrackFingerprint(sizeBytes = 9L, headHash = "hh", tailHash = "tt"),
                tags = TrackTags(title = "Song", artist = "Artist", album = "Album"),
                loudness = TrackLoudness(
                    integratedLufs = -14.0,
                    loudnessRange = 5.0,
                    truePeakDbtp = -1.0,
                    chip0_99 = 70,
                    correction = CorrectionMode.CUSTOM,
                    customGainDb = 2.5,
                    customLimitThresholdDb = -6.0,
                    analysedAt = 99L,
                ),
                sidecarSong = SidecarSong(
                    title = "Song",
                    artist = "Artist",
                    artworkJpegBase64 = Base64.getEncoder().encodeToString(artBytes),
                ),
                coverJpegBase64 = Base64.getEncoder().encodeToString(artBytes),
            )
            val profile = PlaylistLoudnessProfile(
                meanLufs = -14.5,
                analysedCount = 1,
                totalMembers = 1,
                updatedAt = 7L,
            )
            writePlaylistBackupZip(
                backup(
                    playlist(withFingerprint = true),
                    extras = mapOf("t1" to extra),
                    playlistLoudness = profile,
                ),
                dest,
                withFiles = false,
            )
            ZipFile(dest).use { zip ->
                val entry = zip.getEntry("playlist.json")
                assertNotNull(entry)
                val parsed = json.decodeFromString(
                    PlaylistBackup.serializer(),
                    zip.getInputStream(entry).readBytes().decodeToString(),
                )
                assertEquals(2, parsed.formatVersion)
                val got = parsed.trackExtras["t1"]
                assertNotNull(got)
                assertEquals("Album", got!!.metadata?.album)
                assertEquals("[00:01.00] hi", got.metadata?.lyrics)
                assertEquals(9L, got.fingerprint?.sizeBytes)
                assertEquals(-14.0, got.loudness!!.integratedLufs, 1e-9)
                assertEquals(CorrectionMode.CUSTOM, got.loudness!!.correction)
                assertEquals(2.5, got.loudness!!.customGainDb, 1e-9)
                assertNotNull(got.sidecarSong?.artworkJpegBase64)
                assertEquals(
                    artBytes.toList(),
                    Base64.getDecoder().decode(got.coverJpegBase64!!).toList(),
                )
                assertEquals(-14.5, parsed.playlistLoudness!!.meanLufs, 1e-9)
            }
        } finally {
            dest.delete()
        }
    }

    @Test
    fun applyExtraWritesSidecarArtAndCoverCache() {
        val dir = Files.createTempDirectory("zip-extra-art").toFile()
        val audio = File(dir, "song.mp3").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val art = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
            val extra = PlaylistTrackExtra(
                trackKey = "k",
                sidecarSong = SidecarSong(
                    title = "Song",
                    artworkJpegBase64 = Base64.getEncoder().encodeToString(art),
                ),
                coverJpegBase64 = Base64.getEncoder().encodeToString(art),
            )
            applyPlaylistTrackExtraArtwork(audio.absolutePath, extra)
            val sidecar = readDirectorySidecar(dir)
            assertNotNull(sidecar)
            val song = sidecar!!.songs["song.mp3"]
            assertNotNull(song)
            assertEquals(
                art.toList(),
                Base64.getDecoder().decode(song!!.artworkJpegBase64!!).toList(),
            )
            val cover = readArtworkCache(audio.absolutePath)
            assertNotNull(cover)
            assertEquals(art.toList(), cover!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupNameIsFilesystemSafeWithoutSpaces() {
        assertEquals("My_Playlist", sanitizeBackupName("My / Playlist"))
        assertEquals("Best_of_JJJ_Hottest_100", sanitizeBackupName("Best of JJJ Hottest 100"))
        assertEquals("playlist", sanitizeBackupName("   "))
    }
}
