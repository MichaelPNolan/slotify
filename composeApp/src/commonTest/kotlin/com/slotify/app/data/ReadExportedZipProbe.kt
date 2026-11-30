package com.slotify.app.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReadExportedZipProbe {
    @Test
    fun readDesktopExportZip() {
        val candidates = listOf(
            "/home/owner/Music/playlist-export",
            "/sdcard/Music/playlist-export",
            "/storage/emulated/0/Music/playlist-export",
        )
        val zip = candidates.asSequence()
            .map { File(it) }
            .filter { it.isDirectory }
            .flatMap { d -> d.listFiles()?.asSequence() ?: emptySequence() }
            .firstOrNull { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
        if (zip == null) {
            println("PROBE: no zip found in playlist-export dirs")
            return
        }
        println("PROBE: reading ${zip.absolutePath} (${zip.length()} bytes)")
        val backup = readPlaylistBackup(zip.absolutePath)
        println("PROBE: backup=$backup")
        assertNotNull(backup, "readPlaylistBackup returned null for ${zip.absolutePath}")
        assertTrue(backup.playlist.resolvedTracks.isNotEmpty())
        println("PROBE: OK name=${backup.playlist.name} tracks=${backup.playlist.resolvedTracks.size} extras=${backup.trackExtras.size}")
    }
}
