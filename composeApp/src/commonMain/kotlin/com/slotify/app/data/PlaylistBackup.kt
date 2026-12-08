package com.slotify.app.data

import com.slotify.app.loudness.LoudnessStore
import com.slotify.app.loudness.PlaylistLoudnessProfile
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.metadata.putDirectorySidecarSong
import com.slotify.app.metadata.writeArtworkCache
import com.slotify.app.model.AppPlaylist
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import com.slotify.app.metadata.SidecarSong
import com.slotify.app.metadata.TrackMetadata

/**
 * Per-track extras that travel with a playlist backup so another machine
 * (or a re-import) keeps enrichment, art, identity, and loudness analysis.
 */
@Serializable
data class PlaylistTrackExtra(
    val trackKey: String,
    /** Path on the export machine — reference only; rebind uses [fingerprint]. */
    val sourcePath: String = "",
    val metadata: TrackMetadata? = null,
    val fingerprint: TrackFingerprint? = null,
    val tags: TrackTags? = null,
    val loudness: TrackLoudness? = null,
    /** Directory-sidecar song entry (external collections — includes art bytes). */
    val sidecarSong: SidecarSong? = null,
    /** `<file>.cover.jpg` cache as base64 JPEG. */
    val coverJpegBase64: String? = null,
)

/**
 * Single-playlist backup payload — travels inside the export zip as
 * `playlist.json`. Rows carry content fingerprints so import can rebind;
 * [trackExtras] carries metadata, sidecar art, full fingerprint entries,
 * and dynamic (loudness) analysis keyed by trackKey.
 */
@Serializable
data class PlaylistBackup(
    val formatVersion: Int = 2,
    val exportedAtEpochMs: Long = 0L,
    val playlist: AppPlaylist,
    /** trackKey → per-track enrichment / art / fingerprint / loudness. */
    val trackExtras: Map<String, PlaylistTrackExtra> = emptyMap(),
    val playlistLoudness: PlaylistLoudnessProfile? = null,
)

private val backupJson = AppJson

/**
 * Filesystem-safe stem for a playlist backup zip / extracted audio name.
 * No spaces (shells show them as `\ `) — the real playlist title lives in
 * `playlist.json` and is what import uses for the new playlist.
 */
fun sanitizeBackupName(name: String): String =
    name.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        .trim('_')
        .ifBlank { "playlist" }

/**
 * Write a single-playlist backup zip: `playlist.json` always (playlist +
 * track extras); matched audio under `files/` when [withFiles] is true.
 */
fun writePlaylistBackupZip(
    backup: PlaylistBackup,
    destFile: File,
    withFiles: Boolean,
): File {
    destFile.parentFile?.mkdirs()
    ZipOutputStream(destFile.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("playlist.json"))
        zip.write(
            backupJson.encodeToString(PlaylistBackup.serializer(), backup).toByteArray(),
        )
        zip.closeEntry()
        if (withFiles) {
            var index = 0
            backup.playlist.resolvedTracks.forEach { row ->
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

/**
 * Parse `playlist.json` out of a backup zip (null when unreadable).
 * Accepts a filesystem path or Android SAF `content://` — ZipFile cannot
 * open content URIs, so the stream path is used for those (and works for both).
 */
fun readPlaylistBackup(zipPath: String): PlaylistBackup? = runCatching {
    val input = openExternalInputStream(zipPath) ?: return null
    input.use { stream ->
        java.util.zip.ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name == "playlist.json") {
                    val text = zip.readBytes().decodeToString()
                    return backupJson.decodeFromString(PlaylistBackup.serializer(), text)
                }
                entry = zip.nextEntry
            }
        }
    }
    null
}.getOrNull()

/**
 * Extract the zip's audio entries into [destDir] (copy). Existing files are left
 * alone — the rebind pass matches rows to them by fingerprint. Returns the
 * paths of files that were written. Accepts a path or Android `content://`.
 */
fun extractBackupFiles(zipPath: String, destDir: File): List<String> {
    val written = mutableListOf<String>()
    destDir.mkdirs()
    val input = openExternalInputStream(zipPath) ?: return written
    input.use { stream ->
        java.util.zip.ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.startsWith("files/")) {
                    val rawName = entry.name.removePrefix("files/")
                    val base = rawName.substringAfter(" - ").ifBlank { rawName }
                    val safe = sanitizeBackupName(base)
                    val dest = File(destDir, safe)
                    if (!dest.exists()) {
                        dest.outputStream().use { output -> zip.copyTo(output) }
                        written += dest.absolutePath
                    }
                }
                entry = zip.nextEntry
            }
        }
    }
    return written
}

/**
 * Merge [extra] into the directory sidecar beside [audioPath] and write its
 * cover cache (`<name>.cover.jpg`). No-ops when the file's folder is missing.
 */
fun applyPlaylistTrackExtraArtwork(audioPath: String, extra: PlaylistTrackExtra) {
    val audio = File(audioPath)
    val dir = audio.parentFile ?: return
    if (!dir.isDirectory) return
    extra.sidecarSong?.let { song ->
        runCatching { putDirectorySidecarSong(dir, audio.name, song) }
    }
    extra.coverJpegBase64?.let { b64 ->
        if (b64.isNotBlank()) {
            runCatching {
                val bytes = Base64.getDecoder().decode(b64)
                if (bytes.isNotEmpty()) writeArtworkCache(audioPath, bytes, overwrite = true)
            }
        }
    }
}

/**
 * Apply loudness + fingerprint identity for [audioPath] from [extra].
 * Artwork sidecars are handled by [applyPlaylistTrackExtraArtwork].
 */
fun applyPlaylistTrackExtraIdentity(
    audioPath: String,
    extra: PlaylistTrackExtra,
    fingerprints: FingerprintsStore,
    loudness: LoudnessStore,
) {
    extra.fingerprint?.let { fp ->
        runCatching { fingerprints.put(audioPath, fp, extra.tags ?: TrackTags()) }
    }
    extra.loudness?.let { entry ->
        runCatching { loudness.putStored(audioPath, entry) }
    }
}
