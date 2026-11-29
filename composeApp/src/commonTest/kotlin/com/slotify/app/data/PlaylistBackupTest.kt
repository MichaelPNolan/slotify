package com.slotify.app.data

import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.PlaylistSource
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.TrackMatch
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun zipContainsPlaylistJsonWithFingerprints() {
        val dest = File.createTempFile("backup", ".zip")
        try {
            writePlaylistBackupZip(playlist(withFingerprint = true), dest, withFiles = false, nowMs = 42L)
            ZipFile(dest).use { zip ->
                val entry = zip.getEntry("playlist.json")
                assertNotNull(entry)
                val backup = json.decodeFromString(
                    PlaylistBackup.serializer(),
                    zip.getInputStream(entry).readBytes().decodeToString(),
                )
                assertEquals(42L, backup.exportedAtEpochMs)
                assertEquals("My / Playlist", backup.playlist.name)
                val fp = backup.playlist.resolvedTracks.single().fingerprint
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
            writePlaylistBackupZip(pl, dest, withFiles = true, nowMs = 1L)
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
    fun backupNameIsFilesystemSafe() {
        assertEquals("My _ Playlist", sanitizeBackupName("My / Playlist"))
        assertEquals("playlist", sanitizeBackupName("   "))
    }
}
