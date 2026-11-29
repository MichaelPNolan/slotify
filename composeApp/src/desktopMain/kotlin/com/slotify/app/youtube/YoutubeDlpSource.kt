package com.slotify.app.youtube

import com.slotify.app.library.createCoverArtReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
            ).redirectErrorStream(false).start()

            val lines = process.inputStream.bufferedReader().readLines()
            val err = process.errorStream.bufferedReader().readText()
            val exit = waitOrKill(process, 60_000)
            if (exit != 0 && lines.isEmpty()) {
                throw IllegalStateException("yt-dlp search failed (exit $exit): ${err.take(300)}")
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
            ).redirectErrorStream(false).start()

            val lines = process.inputStream.bufferedReader().readLines()
            val err = process.errorStream.bufferedReader().readText()
            val exit = waitOrKill(process, 120_000)
            if (exit != 0 && lines.isEmpty()) {
                throw IllegalStateException("yt-dlp playlist failed (exit $exit): ${err.take(300)}")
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

        val name = baseName?.takeIf { it.isNotBlank() } ?: preferredBaseName(result)
        // Optional private cookies.txt (same Settings import as Android). Path only.
        val cookieArgs = com.slotify.app.platform.youtubeCookiesPathOrNull()
            ?.let { listOf("--cookies", it) }
            .orEmpty()
        val process = ProcessBuilder(
            binary,
            "-f", "251/140/bestaudio",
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
        val outputLines = mutableListOf<String>()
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

        if (exit != 0 && audioFile == null) {
            val tail = outputLines.takeLast(12).joinToString("\n")
            throw IllegalStateException("yt-dlp failed (exit $exit):\n$tail")
        }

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
        saved.absolutePath
    }

    /**
     * On-disk basename: `Artist - Title` when channel looks like an artist,
     * else sanitized title. No video id in the name (id remains in tags/URL).
     */
    private fun preferredBaseName(result: YoutubeSearchResult): String {
        val title = sanitizeFileComponent(result.title)
        val channel = result.channel?.takeIf { it.isNotBlank() }?.let(::sanitizeFileComponent)
        val artist = channel?.takeIf {
            !it.contains(" - Topic", ignoreCase = true) &&
                !it.contains("Official", ignoreCase = true) &&
                !it.equals(title, ignoreCase = true)
        }
        val base = when {
            artist != null && !title.contains(artist, ignoreCase = true) -> "$artist - $title"
            else -> title
        }
        return base.take(180).trim().ifBlank { result.videoId }
    }

    private fun sanitizeFileComponent(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[/\\?%*:|"<>\x00-\x1f]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('.')
        return cleaned.ifBlank { "unknown" }
    }

    private fun waitOrKill(process: Process, timeoutMs: Long): Int {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            return -1
        }
        return process.exitValue()
    }

    /**
     * Metadata-policy embed: only when the file has no image at all.
     * Existing art is never overwritten (T24). Desktop writes tags with
     * jaudiotagger — downloads already embed via yt-dlp `--embed-thumbnail`.
     */
    override suspend fun embedArtIfEmpty(path: String, imageBytes: ByteArray): Boolean {
        val file = File(path)
        if (!file.isFile) return false
        // Staged soft links point at files we do not own — never write through.
        if (runCatching {
                java.nio.file.Files.isSymbolicLink(file.toPath())
            }.getOrDefault(false)
        ) return false
        if (runCatching { createCoverArtReader().readArt(path) }.getOrNull() != null) return false
        return runCatching {
            val audioFile = org.jaudiotagger.audio.AudioFileIO.read(file)
            val tag = audioFile.getTagOrCreateAndSetDefault()
            val artwork = org.jaudiotagger.tag.images.ArtworkFactory.getNew()
            artwork.binaryData = imageBytes
            artwork.mimeType = "image/jpeg"
            artwork.description = ""
            artwork.pictureType = 3
            tag.setField(artwork)
            audioFile.commit()
            true
        }.getOrDefault(false)
    }

    companion object {
        /** Extensions an extracted download may legitimately land as. */
        private val AUDIO_LIKE = setOf("opus", "m4a", "mp3", "webm", "ogg", "mp4")
    }
}
