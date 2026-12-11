package com.slotify.app.library

import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import com.slotify.app.model.LocalTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File

actual fun createLibraryScanner(): LibraryScanner = AndroidLibraryScanner()

/**
 * Android scanner: filesystem walk + **MediaStore bulk tags** (system index —
 * no per-file open). Files missing from MediaStore fall back to jaudiotagger
 * (ISRC / formats the index skipped), then MediaMetadataRetriever, then
 * filename parse. Requires READ_MEDIA_AUDIO or All-files access.
 */
class AndroidLibraryScanner(
    private val audioExtensions: Set<String> = AUDIO_EXTENSIONS,
) : LibraryScanner {

    private companion object {
        const val TAG_READ_TIMEOUT_MS = 8_000L
    }

    override suspend fun scan(roots: List<String>, onProgress: (String) -> Unit): List<LocalTrack> =
        withContext(Dispatchers.IO) {
            onProgress("Listing audio files…")
            // No per-file canonicalFile — FUSE/sdcard made large scans crawl.
            val files = collectAudioFiles(
                roots,
                audioExtensions,
                skipHidden = false,
                canonicalize = false,
            )
            onProgress("Reading MediaStore (${files.size} files)…")
            val store = loadMediaStoreByPath(files)

            val out = ArrayList<LocalTrack>(files.size)
            var storeHits = 0
            var tagReads = 0
            files.forEachIndexed { i, file ->
                if (i == 0 || i == files.lastIndex || (i + 1) % 25 == 0) {
                    onProgress(
                        "Indexing ${i + 1}/${files.size}" +
                            " · store $storeHits · tags $tagReads",
                    )
                }
                val pathKey = normalizeAndroidishPath(file.absolutePath)
                val fromStore = store[pathKey]
                val track = if (fromStore != null) {
                    storeHits++
                    fromStore
                } else {
                    tagReads++
                    withTimeoutOrNull(TAG_READ_TIMEOUT_MS) {
                        runCatching { readFileTags(file) }.getOrNull()
                    } ?: runCatching {
                        val parsed = parseFilename(file.name)
                        LocalTrack(
                            filePath = file.absolutePath,
                            title = parsed.title,
                            artist = parsed.artist,
                            fileFormat = file.extension.lowercase(),
                            fileSizeBytes = runCatching { file.length() }.getOrDefault(0L),
                        )
                    }.getOrNull()
                }
                if (track != null) out += track
            }
            onProgress(
                "Indexed ${files.size} file(s) · MediaStore $storeHits · tags $tagReads",
            )
            out
        }

    /**
     * One MediaStore query → path → [LocalTrack] (title/artist/album/duration).
     * Uses the system audio index instead of opening each file.
     */
    private fun loadMediaStoreByPath(files: List<File>): Map<String, LocalTrack> {
        val ctx = com.slotify.app.data.androidAppContext ?: return emptyMap()
        if (files.isEmpty()) return emptyMap()
        // Bound the query to paths we actually walked (avoid full-device scan cost
        // when the user picked one subfolder).
        val wanted = files.mapTo(HashSet()) { normalizeAndroidishPath(it.absolutePath) }
        val out = HashMap<String, LocalTrack>(files.size)
        val projection = arrayOf(
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
        )
        runCatching {
            ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                null,
            )?.use { c ->
                val iData = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                val iTitle = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val iDur = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val iTrack = c.getColumnIndex(MediaStore.Audio.Media.TRACK)
                while (c.moveToNext()) {
                    val raw = if (iData >= 0) c.getString(iData) else null
                    if (raw.isNullOrBlank()) continue
                    val key = normalizeAndroidishPath(raw)
                    if (key !in wanted) continue
                    val file = File(raw)
                    val name = file.name
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in audioExtensions) continue
                    if (isAppleDoubleName(name)) continue
                    val parsed = parseFilename(name)
                    val title = if (iTitle >= 0) c.getString(iTitle)?.ifBlank { null } else null
                    val artist = if (iArtist >= 0) {
                        c.getString(iArtist)?.takeIf {
                            it.isNotBlank() && !it.equals("<unknown>", ignoreCase = true)
                        }
                    } else null
                    val album = if (iAlbum >= 0) {
                        c.getString(iAlbum)?.takeIf {
                            it.isNotBlank() && !it.equals("<unknown>", ignoreCase = true)
                        }
                    } else null
                    val dur = if (iDur >= 0) c.getLong(iDur).takeIf { it > 0 } else null
                    val trackNo = if (iTrack >= 0) {
                        c.getInt(iTrack).takeIf { it > 0 }
                    } else null
                    out[key] = LocalTrack(
                        filePath = file.absolutePath,
                        title = title ?: parsed.title,
                        artist = artist ?: parsed.artist,
                        album = album,
                        durationMs = dur,
                        trackNumber = trackNo,
                        fileFormat = ext,
                        fileSizeBytes = runCatching { file.length() }.getOrDefault(0L),
                    )
                }
            }
        }
        return out
    }

    override suspend fun readTrack(path: String): LocalTrack? = withContext(Dispatchers.IO) {
        if (path.startsWith("content://")) {
            return@withContext readContentUri(path)
        }
        val file = File(path)
        if (!file.isFile || isAppleDoubleName(file.name)) return@withContext null
        if (file.extension.lowercase() !in audioExtensions) return@withContext null
        readFileTags(file)
    }

    /**
     * SAF content URI (Link file when path resolution failed). Uses display
     * name for filename axis + MediaMetadataRetriever for duration/tags.
     */
    private fun readContentUri(uriString: String): LocalTrack? {
        val ctx = com.slotify.app.data.androidAppContext ?: return null
        val uri = android.net.Uri.parse(uriString)
        val name = com.slotify.app.platform.safDisplayName(uriString)
            ?: return null
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in audioExtensions && ext.isNotBlank()) return null
        val parsed = parseFilename(name)
        val base = LocalTrack(
            filePath = uriString,
            displayPath = name,
            fileFormat = ext.ifBlank { null },
            fileSizeBytes = runCatching {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            }.getOrNull(),
        )
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(ctx, uri)
            base.copy(
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.ifBlank { null } ?: parsed.title,
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.ifBlank { null } ?: parsed.artist,
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.ifBlank { null },
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull(),
                trackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.filter { it.isDigit() }?.ifBlank { null }?.toIntOrNull(),
            )
        } catch (_: Exception) {
            base.copy(title = parsed.title, artist = parsed.artist)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Full tag read — only for files MediaStore did not cover (ISRC / odd formats). */
    private fun readFileTags(file: File): LocalTrack {
        val canonical = runCatching { file.canonicalFile }.getOrDefault(file)
        val parsed = parseFilename(canonical.name)
        val base = LocalTrack(
            filePath = canonical.absolutePath,
            fileFormat = canonical.extension.lowercase(),
            fileSizeBytes = canonical.length(),
        )
        try {
            val audio = AudioFileIO.read(canonical)
            val tag = audio.tag
            val header = audio.audioHeader
            val title = tag?.getFirst(FieldKey.TITLE)?.ifBlank { null } ?: parsed.title
            val artist = tag?.getFirst(FieldKey.ARTIST)?.ifBlank { null } ?: parsed.artist
            val album = tag?.getFirst(FieldKey.ALBUM)?.ifBlank { null }
            val duration = header?.trackLength?.let { it * 1000L }
            val trackNumber = tag?.getFirst(FieldKey.TRACK)
                ?.filter { it.isDigit() }?.ifBlank { null }?.toIntOrNull()
            val isrc = runCatching { tag?.getFirst(FieldKey.ISRC)?.ifBlank { null } }.getOrNull()
            if (title != null || artist != null || duration != null || isrc != null) {
                return base.copy(
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = duration,
                    trackNumber = trackNumber,
                    isrc = isrc,
                )
            }
        } catch (_: Exception) {
            // Fall through to MediaMetadataRetriever.
        }
        return readWithRetriever(canonical, base, parsed)
    }

    private fun readWithRetriever(
        file: File,
        base: LocalTrack,
        parsed: FilenameParts,
    ): LocalTrack {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            base.copy(
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.ifBlank { null } ?: parsed.title,
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.ifBlank { null } ?: parsed.artist,
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.ifBlank { null },
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull(),
                trackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.filter { it.isDigit() }?.ifBlank { null }?.toIntOrNull(),
            )
        } catch (_: Exception) {
            base.copy(title = parsed.title, artist = parsed.artist)
        } finally {
            runCatching { retriever.release() }
        }
    }
}
