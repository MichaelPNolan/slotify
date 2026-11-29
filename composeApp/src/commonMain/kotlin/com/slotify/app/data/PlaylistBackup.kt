package com.slotify.app.data

import com.slotify.app.model.AppPlaylist
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Single-playlist backup payload — travels inside the export zip as
 * `playlist.json`. Rows carry content fingerprints so import can rebind.
 */
@Serializable
data class PlaylistBackup(
    val formatVersion: Int = 1,
    val exportedAtEpochMs: Long = 0L,
    val playlist: AppPlaylist,
)

private val backupJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Filesystem-safe stem for a playlist backup zip. */
fun sanitizeBackupName(name: String): String =
    name.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifBlank { "playlist" }

/**
 * Write a single-playlist backup zip: `playlist.json` always; matched audio
 * files under `files/` when [withFiles] is true.
 */
fun writePlaylistBackupZip(
    playlist: AppPlaylist,
    destFile: File,
    withFiles: Boolean,
    nowMs: Long = 0L,
): File {
    destFile.parentFile?.mkdirs()
    val backup = PlaylistBackup(exportedAtEpochMs = nowMs, playlist = playlist)
    ZipOutputStream(destFile.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("playlist.json"))
        zip.write(
            backupJson.encodeToString(PlaylistBackup.serializer(), backup).toByteArray(),
        )
        zip.closeEntry()
        if (withFiles) {
            var index = 0
            playlist.resolvedTracks.forEach { row ->
                val path = row.match?.local?.filePath ?: return@forEach
                val src = File(path)
                if (!src.isFile) return@forEach
                index++
                val base = sanitizeBackupName(src.nameWithoutExtension)
                zip.putNextEntry(ZipEntry("files/%03d - %s.%s".format(index, base, src.extension)))
                src.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
    return destFile
}

/** Parse `playlist.json` out of a backup zip (null when unreadable). */
fun readPlaylistBackup(zipPath: String): PlaylistBackup? = runCatching {
    ZipFile(zipPath).use { zip ->
        val entry = zip.getEntry("playlist.json") ?: return null
        backupJson.decodeFromString(
            PlaylistBackup.serializer(),
            zip.getInputStream(entry).readBytes().decodeToString(),
        )
    }
}.getOrNull()

/**
 * Extract the zip's audio entries into [destDir] (copy). Existing files are left
 * alone — the rebind pass matches rows to them by fingerprint. Returns the
 * paths of files that were written.
 */
fun extractBackupFiles(zipPath: String, destDir: File): List<String> {
    val written = mutableListOf<String>()
    destDir.mkdirs()
    ZipFile(zipPath).use { zip ->
        zip.entries().toList()
            .filter { it.name.startsWith("files/") && !it.isDirectory }
            .forEach { entry ->
                val rawName = entry.name.removePrefix("files/")
                val base = rawName.substringAfter(" - ").ifBlank { rawName }
                val safe = sanitizeBackupName(base)
                val dest = File(destDir, safe)
                if (dest.exists()) return@forEach
                zip.getInputStream(entry).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                written += dest.absolutePath
            }
    }
    return written
}
