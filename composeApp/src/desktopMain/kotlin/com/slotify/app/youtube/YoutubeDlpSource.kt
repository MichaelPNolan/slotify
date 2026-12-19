package com.slotify.app.youtube

import com.slotify.app.library.createCoverArtReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

actual fun createYoutubeSource(): YoutubeSource = YoutubeDlpSource()

/**
 * Desktop implementation over the system `yt-dlp` binary + ffmpeg.
 *
 * Quality policy (user requirement): **stream copy, never re-encode.**
 * `-f 251/140/bestaudio -x --audio-format best` keeps YouTube's delivered
 * codec (opus ~160k preferred) untouched; `--embed-metadata/--embed-thumbnail`
 * write title/artwork tags into the container without touching audio
 * (requires the `mutagen` python module — installed user-site).
 */
class YoutubeDlpSource(
    private val binary: String = "yt-dlp",
) : YoutubeSource {

    @Volatile
    private var toolchainChecked = false

    @Volatile
    private var toolchainAvailable = false

    override val isSupported: Boolean
        get() {
            if (!toolchainChecked) {
                toolchainAvailable = runCatching {
                    ProcessBuilder(binary, "--version")
                        .redirectErrorStream(true)
                        .start()
                        .let { p -> p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0 }
                }.getOrDefault(false)
                toolchainChecked = true
            }
            return toolchainAvailable
        }

    override suspend fun search(query: String, max: Int): List<YoutubeSearchResult> =
        withContext(Dispatchers.IO) {
            require(isSupported) { "yt-dlp not found on this machine" }
            val process = ProcessBuilder(
                binary,
                "--skip-download",
                "--dump-json",
                "--flat-playlist",
                "--playlist-end", max.toString(),
                "--no-warnings",
                *com.slotify.app.platform.youtubeCookiesPathOrNull()
                    ?.let { arrayOf("--cookies", it) }.orEmpty(),
                "ytsearch$max:$query",
            ).redirectErrorStream(true).start()

            // Drain merged stdout on a side thread so a full pipe cannot deadlock
            // before waitOrKill runs (network stalls used to pin Find on “Searching…”).
            val lines = drainLinesOrKill(process, SEARCH_TIMEOUT_MS)
            if (lines == null) {
                throw IllegalStateException("yt-dlp search timed out after ${SEARCH_TIMEOUT_MS / 1000}s")
            }
            lines.mapNotNull { YoutubeRanking.parseSearchLine(it) }
        }

    override suspend fun fetchPlaylist(url: String, max: Int): List<YoutubeSearchResult> =
        withContext(Dispatchers.IO) {
            require(isSupported) { "yt-dlp not found on this machine" }
            val process = ProcessBuilder(
                binary,
                "--skip-download",
                "--dump-json",
                "--flat-playlist",
                "--playlist-end", max.toString(),
                "--no-warnings",
                *com.slotify.app.platform.youtubeCookiesPathOrNull()
                    ?.let { arrayOf("--cookies", it) }.orEmpty(),
                url,
            ).redirectErrorStream(true).start()

            val lines = drainLinesOrKill(process, PLAYLIST_TIMEOUT_MS)
            if (lines == null) {
                throw IllegalStateException("yt-dlp playlist timed out after ${PLAYLIST_TIMEOUT_MS / 1000}s")
            }
            lines.mapNotNull { YoutubeRanking.parseSearchLine(it) }
        }

    override suspend fun download(
        result: YoutubeSearchResult,
        targetDir: String,
        onProgress: (String) -> Unit,
        baseName: String?,
    ): String = withContext(Dispatchers.IO) {
        require(isSupported) { "yt-dlp not found on this machine" }
        val dir = File(targetDir)
        dir.mkdirs()

        val name = baseName?.takeIf { it.isNotBlank() } ?: preferredBaseNameFromSearch(result)
        // Optional private cookies.txt (same Settings import as Android). Path only.
        val cookieArgs = com.slotify.app.platform.youtubeCookiesPathOrNull()
            ?.let { listOf("--cookies", it) }
            .orEmpty()

        var lastFailure: String? = null
        var outputLines = mutableListOf<String>()
        for ((fmtIndex, format) in YT_DLP_FORMAT_ATTEMPTS.withIndex()) {
            if (fmtIndex > 0) {
                onProgress("Retrying with format “$format”…")
            }
            outputLines = mutableListOf()
            val process = ProcessBuilder(
                binary,
                "-f", format,
                "-x", "--audio-format", "best", // stream copy — NO re-encode
                "--embed-metadata", "--embed-thumbnail",
                "--newline",
                "--no-warnings",
                "-o", "${dir.absolutePath}/$name.%(ext)s",
                *cookieArgs.toTypedArray(),
                result.url,
            ).redirectErrorStream(true).start()

            var lastPct = -1
            var startReported = false
            process.inputStream.bufferedReader().forEachLine { line ->
                outputLines += line
                if (outputLines.size > 80) outputLines.removeAt(0)
                // First real path from yt-dlp includes the extension (.opus/.m4a/…).
                if (!startReported) {
                    val dest = Regex("""Destination:\s*(.+)$""").find(line)
                        ?.groupValues?.get(1)?.trim()
                    if (dest != null) {
                        startReported = true
                        onProgress("Starting download of ${File(dest).name}…")
                    }
                }
                val pct = Regex("""\[download]\s+(\d+)\.""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                if (pct != null && pct != lastPct && pct % 10 == 0) {
                    lastPct = pct
                    if (!startReported) {
                        startReported = true
                        onProgress("Starting download of $name…")
                    }
                    onProgress("Downloading… $pct%")
                }
            }
            if (!startReported) {
                onProgress("Starting download of $name…")
            }
            val exit = waitOrKill(process, 15 * 60_000)

            // Locate audio even if a postprocessing step (e.g. thumbnail embed) failed.
            val audioFile = dir.listFiles()
                ?.filter { f -> f.isFile && f.extension in AUDIO_LIKE }
                ?.filter { f ->
                    f.name.startsWith(name) || f.name.contains("[${result.videoId}]")
                }
                ?.maxByOrNull { f ->
                    when {
                        f.name.startsWith(name) && f.extension == "opus" -> 4
                        f.name.startsWith(name) -> 3
                        f.extension == "opus" -> 2
                        else -> 1
                    }
                }

            if (exit == 0 || audioFile != null) {
                val saved = audioFile
                    ?: throw IllegalStateException("Download finished but no audio file found in $targetDir")

                // Best-effort cleanup of stray thumbnail intermediates from failed embeds.
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.extension.lowercase() in setOf("png", "webp", "jpg", "jpeg")) {
                        val byBase = f.nameWithoutExtension == name
                        val byId = f.name.contains("[${result.videoId}]")
                        if (byBase || byId) runCatching { f.delete() }
                    }
                }
                onProgress("Saved ${saved.name}")
                return@withContext saved.absolutePath
            }

            val tail = outputLines.takeLast(12).joinToString("\n")
            if (isYtDlpFormatUnavailable(tail)) {
                lastFailure = "Requested format is not available ($format)"
                continue
            }
            val hasCookies = cookieArgs.isNotEmpty()
            if (com.slotify.app.platform.isYoutubeAuthFailure(tail)) {
                throw IllegalStateException(
                    com.slotify.app.platform.youtubeAuthFailureMessage(hasCookies),
                )
            }
            if (com.slotify.app.platform.isYoutubePageReloadFailure(tail)) {
                throw IllegalStateException(
                    com.slotify.app.platform.youtubePageReloadMessage(hasCookies),
                )
            }
            throw IllegalStateException("yt-dlp failed (exit $exit) with format $format:\n$tail")
        }
        throw IllegalStateException(
            lastFailure ?: "yt-dlp download failed — no usable audio format",
        )
    }

    /**
     * On-disk basename: `Artist - Title` when channel looks like an artist,
     * else sanitized title. No video id in the name (id remains in tags/URL).
     */


    private fun waitOrKill(process: Process, timeoutMs: Long): Int {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            return -1
        }
        return process.exitValue()
    }

    /**
     * Read merged process output with a hard kill deadline. Returns null on
     * timeout (process destroyed); otherwise the captured lines.
     */
    private fun drainLinesOrKill(process: Process, timeoutMs: Long): List<String>? {
        val captured = ArrayList<String>()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { captured += it }
            } catch (_: Exception) {
                // Stream closed by destroy — keep what we already have.
            }
        }.apply {
            isDaemon = true
            start()
        }
        val exit = waitOrKill(process, timeoutMs)
        reader.join(2_000)
        if (exit == -1 && captured.isEmpty()) return null
        if (exit != 0 && captured.isEmpty()) {
            throw IllegalStateException("yt-dlp failed (exit $exit)")
        }
        return captured
    }

    /**
     * Embed cover art. Default is metadata-policy (only when empty, T24);
     * [force] overwrites an existing image after an explicit user ask.
     *
     * Opus/mp4 use system ffmpeg (this jaudiotagger build cannot replace
     * METADATA_BLOCK_PICTURE / attached_pic — force would report success
     * while the old art stayed). Other containers use jaudiotagger.
     */
    override suspend fun embedArt(path: String, imageBytes: ByteArray, force: Boolean): Boolean {
        val file = File(path)
        if (!file.isFile) return false
        // Staged soft links point at files we do not own — never write through.
        if (runCatching {
                java.nio.file.Files.isSymbolicLink(file.toPath())
            }.getOrDefault(false)
        ) return false
        if (!force && runCatching { createCoverArtReader().readArt(path) }.getOrNull() != null) return false
        return runCatching {
            when (file.extension.lowercase()) {
                "opus" -> injectCoverOpusFfmpeg(file, imageBytes)
                "mp4", "m4a" -> injectCoverMp4Ffmpeg(file, imageBytes)
                else -> embedArtViaTags(file, imageBytes, force)
            }
        }.getOrDefault(false)
    }

    /** jaudiotagger path — mp3/flac/ogg and similar taggable containers. */
    private fun embedArtViaTags(file: File, imageBytes: ByteArray, force: Boolean): Boolean {
        val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
        val tag = audio.getTagOrCreateAndSetDefault()
        if (force) {
            try {
                tag.deleteArtworkField()
            } catch (_: Exception) {
                // No existing art — continue and write the new one.
            }
        }
        val artwork = org.jaudiotagger.tag.images.ArtworkFactory.getNew()
        artwork.binaryData = imageBytes
        artwork.mimeType = "image/jpeg"
        artwork.description = ""
        artwork.pictureType = 3
        tag.setField(artwork)
        audio.commit()
        return true
    }

    /** Opus cover via ffmpeg — same METADATA_BLOCK_PICTURE inject as Android. */
    private fun injectCoverOpusFfmpeg(audio: File, imageBytes: ByteArray): Boolean {
        val dir = audio.parentFile ?: return false
        val thumb = File(dir, "${audio.name}.force.tmp.bin")
        val jpg = File(dir, "${audio.name}.force.tmp.jpg")
        val meta = File(dir, "${audio.name}.force.tmp.meta")
        val tmp = File(dir, "${audio.name}.force.tmp.opus")
        try {
            listOf(thumb, jpg, meta, tmp).forEach { it.delete() }
            thumb.writeBytes(imageBytes)
            if (!runFfmpeg(listOf("-y", "-i", thumb.path, "-c:v", "mjpeg", jpg.path)) || !jpg.isFile) {
                return false
            }
            val dims = jpegDimensions(jpg.readBytes()) ?: return false
            val block = com.slotify.app.library.buildFlacPictureBlock(
                jpg.readBytes(), "image/jpeg", dims.first, dims.second,
            )
            meta.writeText(
                ";FFMETADATA1\nMETADATA_BLOCK_PICTURE=" +
                    java.util.Base64.getEncoder().encodeToString(block) + "\n",
            )
            val ok = runFfmpeg(
                listOf(
                    "-y",
                    "-f", "ffmetadata", "-i", meta.path,
                    "-i", audio.path,
                    "-map", "1:a", "-map_metadata", "0",
                    "-c", "copy", "-f", "opus",
                    tmp.path,
                ),
            )
            if (!ok || !tmp.isFile || tmp.length() == 0L) return false
            return replaceFile(tmp, audio)
        } finally {
            listOf(thumb, jpg, meta, tmp).forEach { it.delete() }
        }
    }

    /** mp4/m4a cover as attached_pic stream (video never rendered). */
    private fun injectCoverMp4Ffmpeg(audio: File, imageBytes: ByteArray): Boolean {
        val dir = audio.parentFile ?: return false
        val thumb = File(dir, "${audio.name}.force.tmp.bin")
        val tmp = File(dir, "${audio.name}.force.tmp.mp4")
        try {
            listOf(thumb, tmp).forEach { it.delete() }
            thumb.writeBytes(imageBytes)
            val ok = runFfmpeg(
                listOf(
                    "-y",
                    "-i", audio.path,
                    "-i", thumb.path,
                    "-map", "0:a", "-map", "1:v",
                    "-c:a", "copy", "-c:v", "mjpeg",
                    "-disposition:v:0", "attached_pic",
                    tmp.path,
                ),
            )
            if (!ok || !tmp.isFile || tmp.length() == 0L) return false
            return replaceFile(tmp, audio)
        } finally {
            listOf(thumb, tmp).forEach { it.delete() }
        }
    }

    private fun runFfmpeg(args: List<String>): Boolean = runCatching {
        val process = ProcessBuilder("ffmpeg", *args.toTypedArray())
            .redirectErrorStream(true)
            .start()
        process.inputStream.readBytes()
        process.waitFor(60, TimeUnit.SECONDS)
        process.exitValue() == 0
    }.getOrDefault(false)

    private fun replaceFile(tmp: File, dest: File): Boolean {
        if (tmp.renameTo(dest)) return true
        if (dest.exists()) dest.delete()
        if (tmp.renameTo(dest)) return true
        return runCatching {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
            true
        }.getOrDefault(false)
    }

    /** JPEG SOF0/2 dimensions — no AWT/Bitmap dependency. */
    private fun jpegDimensions(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 4 || data[0] != 0xFF.toByte() || data[1] != 0xD8.toByte()) return null
        var i = 2
        while (i + 9 < data.size) {
            if (data[i] != 0xFF.toByte()) { i++; continue }
            val marker = data[i + 1].toInt() and 0xFF
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD9) {
                i += 2
                continue
            }
            val len = ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isSof && i + 9 <= data.size) {
                val h = ((data[i + 5].toInt() and 0xFF) shl 8) or (data[i + 6].toInt() and 0xFF)
                val w = ((data[i + 7].toInt() and 0xFF) shl 8) or (data[i + 8].toInt() and 0xFF)
                if (w > 0 && h > 0) return w to h
            }
            i += 2 + len
        }
        return null
    }

    companion object {
        /** Extensions an extracted download may legitimately land as. */
        private val AUDIO_LIKE = setOf("opus", "m4a", "mp3", "webm", "ogg", "mp4")

        /** Hard cap for one `ytsearch` spawn — Find must never spin forever. */
        private const val SEARCH_TIMEOUT_MS = 45_000L
        private const val PLAYLIST_TIMEOUT_MS = 90_000L
    }
}
