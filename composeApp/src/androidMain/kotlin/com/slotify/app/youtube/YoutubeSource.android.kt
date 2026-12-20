package com.slotify.app.youtube

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.slotify.app.data.androidAppContext
import com.slotify.app.library.createCoverArtReader
import com.slotify.app.library.AUDIO_EXTENSIONS
import com.slotify.app.library.buildFlacPictureBlock
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import dev.ffmpegkit_maintained.ytdlp.YtDlp
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Android YouTube source: real yt-dlp inside Chaquopy (`yt-dlp-android`).
 *
 * Desktop keeps the system `yt-dlp` binary — this file is the Android fallback only.
 *
 * WARNING — WORKING CONFIGURATION (verified on device 2026-12-20):
 * Do NOT casually alter the bundled `yt-dlp 2026.12.12` overlay, the
 * `sys.path` / `sys.modules` loading sequence, the cookie-free `client_attempts`
 * order (`[]` first), or `http_headers` User-Agent handling. Reverting to the
 * AAR's frozen `2026.06.09`, injecting a WebView/Pixel User-Agent, or forcing
 * explicit `player_client` overrides causes YouTube searches to fail and
 * downloads to fail with sign-in / `cookies.txt` / `Requested format is not available`
 * errors. Preserve every invariant documented below.
 *
 * Search/download go through a small Python helper (`slotify_ytdlp.py`) because the
 * library's stock runner omits `--dump-json` / `--flat-playlist` / full format control.
 * Audio is downloaded as a stream (251/140/bestaudio), then remuxed with ffmpeg-kit
 * into a whitelist extension — **copy, never re-encode**.
 */

@Volatile
private var youtubeRuntimeReady = false

@Volatile
private var youtubeRuntimeFailed = false

/** Start Chaquopy + bundled yt-dlp. Safe to call more than once; no-op on failure. */
fun initYoutubeRuntime(context: Context?) {
    if (youtubeRuntimeReady || youtubeRuntimeFailed) return
    synchronized(Unit) {
        if (youtubeRuntimeReady || youtubeRuntimeFailed) return
        val ctx = context?.applicationContext ?: return
        try {
            YtDlp.init(ctx)
            youtubeRuntimeReady = true
        } catch (e: Throwable) {
            youtubeRuntimeFailed = true
            android.util.Log.e("SlotifyYtDlp", "YtDlp.init failed", e)
        }
    }
}

actual fun createYoutubeSource(): YoutubeSource = ChaquopyYoutubeSource

object ChaquopyYoutubeSource : YoutubeSource {

    override val isSupported: Boolean
        get() {
            if (youtubeRuntimeReady) return true
            if (youtubeRuntimeFailed) return false
            initYoutubeRuntime(androidAppContext)
            return youtubeRuntimeReady
        }

    override suspend fun search(query: String, max: Int): List<YoutubeSearchResult> =
        withContext(Dispatchers.IO) {
            require(isSupported) { "yt-dlp runtime not available" }
            val q = query.trim()
            if (q.isEmpty()) return@withContext emptyList()
            val mod = loadHelper()
            val cookiePath = com.slotify.app.platform.youtubeCookiesPathOrNull()
            val cookieUa = com.slotify.app.platform.youtubeCookiesUserAgentOrNull()
            // Python returns a JSON *string* — never a list object (Chaquopy
            // cannot convert a raw Python list into a Java List here).
            val raw = runCatching { mod.callAttr("search", q, max, cookiePath, cookieUa) }
                .getOrElse { e -> throw IllegalStateException(searchFailureMessage(q, e), e) }
            // PyObject for a Python str → toString() is the JSON body.
            val json = raw.toString()
            if (json.isBlank()) return@withContext emptyList()
            parseSearchResults(json)
        }

    private fun searchFailureMessage(query: String, e: Throwable): String {
        val cause = generateSequence(e) { it.cause }.joinToString(" → ") {
            it::class.java.simpleName + ": " + (it.message ?: "")
        }
        return "YouTube search failed for “$query”: $cause"
    }

    override suspend fun fetchPlaylist(url: String, max: Int): List<YoutubeSearchResult> =
        withContext(Dispatchers.IO) {
            require(isSupported) { "yt-dlp runtime not available" }
            val mod = loadHelper()
            val cookiePath = com.slotify.app.platform.youtubeCookiesPathOrNull()
            val cookieUa = com.slotify.app.platform.youtubeCookiesUserAgentOrNull()
            val raw = runCatching { mod.callAttr("playlist", url, max, cookiePath, cookieUa) }
                .getOrElse { e ->
                    throw IllegalStateException("YouTube playlist failed: ${e.message}", e)
                }
            val json = raw.toString()
            if (json.isBlank()) return@withContext emptyList()
            if (json.trimStart().startsWith("{") && "\"error\"" in json) {
                throw IllegalStateException(
                    json.substringAfter("\"error\":\"").substringBefore("\"").take(200),
                )
            }
            parseSearchResults(json)
        }

    override suspend fun download(
        result: YoutubeSearchResult,
        targetDir: String,
        onProgress: (String) -> Unit,
        baseName: String?,
    ): String = withContext(Dispatchers.IO) {
        require(isSupported) { "yt-dlp runtime not available" }
        val dir = File(targetDir)
        dir.mkdirs()

        val name = baseName?.takeIf { it.isNotBlank() } ?: preferredBaseNameFromSearch(result)
        // targetDir comes from Settings music root (youtubeDownloadDir) —
        // e.g. /sdcard/Music/downloads — not a hardcoded Slotify path.
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IllegalStateException(
                "Cannot create download directory (settings music folder?): $targetDir",
            )
        }
        val probe = File(dir, ".slotify-write-test")
        val canWrite = runCatching {
            probe.writeText("ok"); probe.delete(); true
        }.getOrDefault(false)
        if (!canWrite) {
            throw IllegalStateException(
                "Download directory not writable: $targetDir — " +
                    "grant Slotify “All files access” (the Settings page should have opened), then retry.",
            )
        }
        val mod = loadHelper()
        // Private cookies.txt (+ matching browser UA when saved from the in-app popup).
        val cookiePath = com.slotify.app.platform.youtubeCookiesPathOrNull()
        val cookieUa = com.slotify.app.platform.youtubeCookiesUserAgentOrNull()

        var startReported = false
        val progress = dev.ffmpegkit_maintained.ytdlp.DownloadProgressCallback { pct, eta, line ->
            // yt-dlp hook may pass the real path (with extension) as `line`.
            if (!startReported && !line.isNullOrBlank()) {
                val looksLikePath = line.contains('/') || line.contains('\\') ||
                    Regex("""\.\w{2,5}$""").containsMatchIn(line)
                if (looksLikePath && !line.startsWith("Downloading")) {
                    startReported = true
                    val base = line.substringAfterLast('/').substringAfterLast('\\')
                    onProgress("Starting download of $base…")
                }
            }
            val rounded = pct.toInt()
            if (rounded >= 0) {
                if (!startReported) {
                    startReported = true
                    onProgress("Starting download of $name…")
                }
                onProgress(
                    if (eta > 0) "Downloading… $rounded% (ETA ${eta}s)"
                    else "Downloading… $rounded%",
                )
            }
        }

        val rawPathObj = runCatching {
            mod.callAttr(
                "download",
                result.url,
                dir.absolutePath,
                name,
                progress,
                cookiePath,
                cookieUa,
            )
        }.getOrElse { e ->
            throw IllegalStateException(downloadFailureMessage(e, cookiePath != null), e)
        }
        // Chaquopy: pass a Python str path (never convert lists on this edge).
        val pyStr = Python.getInstance().getModule("builtins").callAttr("str", rawPathObj)
        val rawPath = pyStr.toString()
        val raw = File(rawPath)
        if (!raw.isFile) {
            throw IllegalStateException("yt-dlp finished but produced no file in $targetDir")
        }

        onProgress("Remuxing…")
        val saved = remuxToWhitelisted(raw)
        if (saved.extension.lowercase() !in AUDIO_EXTENSIONS) {
            throw IllegalStateException(
                "Downloaded audio extension .${saved.extension} is not in the Slotify whitelist",
            )
        }
        // Cover art must be injected AFTER the remux — remuxing drops it (the
        // opus muxer rejects the attached-picture stream; see spec follow-up).
        embedCoverArt(saved, dir, name)
        onProgress("Saved ${saved.name}")
        saved.absolutePath
    }

    private fun downloadFailureMessage(e: Throwable, hasCookies: Boolean): String {
        val chain = generateSequence(e) { it.cause }
            .map { it.message ?: it::class.java.simpleName }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
        // Strip anything that might look like a private path if it ever leaked in.
        val safeChain = chain
            .replace(Regex("""[^\s:]*secrets/[^\s:]*"""), "secrets/…")
            .replace(Regex("""cookiefile[=:]\s*\S+"""), "cookiefile=…")
        if (com.slotify.app.platform.isYoutubeAuthFailure(safeChain)) {
            return com.slotify.app.platform.youtubeAuthFailureMessage(hasCookies)
        }
        if (com.slotify.app.platform.isYoutubePageReloadFailure(safeChain)) {
            return com.slotify.app.platform.youtubePageReloadMessage(hasCookies)
        }
        // Keep HTTP status visible — YouTube 403 is the common Android case.
        val http = Regex("""HTTP Error \d+""").find(safeChain)?.value
        return when {
            http != null -> "yt-dlp $http — ${safeChain.take(300)}"
            else -> "yt-dlp download failed: ${safeChain.take(300)}"
        }
    }

    // ── Python helper (written once into app filesDir) ──

    // WARNING (WORKING — DO NOT REMOVE OR REGRESS):
    // This bundled pure-Python wheel (`yt-dlp 2026.12.12`) is load-bearing.
    // `yt-dlp-android:2.0.2` ships a frozen `2026.06.09` extractor inside
    // `requirements-common.imy` that fails YouTube downloads with sign-in /
    // "cookies.txt" errors. Overlaying `2026.12.12` ahead of `sys.path` fixes
    // both search and cookie-free audio downloads (native `android_vr`/web)
    // on Chaquopy's Python 3.13 without replacing the AAR or `ffmpeg-kit-audio`.
    // Keep the `.whl` in `androidApp/src/main/assets/` (AGP 9 KMP does NOT
    // package `composeApp/src/androidMain/assets/` into the APK).
    private const val YT_DLP_OVERLAY_ASSET = "yt_dlp-2026.12.12-py3-none-any.whl"
    private const val YT_DLP_OVERLAY_DIR = "yt_dlp-2026.12.12"

    @Volatile
    private var helper: PyObject? = null

    @Volatile
    private var ytDlpVersionLogged = false

    /**
     * Unpack the bundled upstream `yt-dlp` wheel ahead of `sys.path` so
     * Chaquopy loads a newer extractor than `yt-dlp-android:2.0.2`'s frozen
     * `2026.06.09` without replacing the AAR or `ffmpeg-kit-audio`.
     *
     * WARNING: Working as-is — do not remove or bypass this unpack step.
     */
    private fun ensureBundledYtDlpOverlay(ctx: Context): File? {
        val root = File(ctx.filesDir, "py_packages").apply { mkdirs() }
        val target = File(root, YT_DLP_OVERLAY_DIR)
        val marker = File(target, ".ready")
        if (marker.isFile && File(target, "yt_dlp/version.py").isFile) {
            return target
        }
        val tmp = File(root, "$YT_DLP_OVERLAY_DIR.tmp")
        return runCatching {
            tmp.deleteRecursively()
            check(tmp.mkdirs()) { "Cannot create overlay temp dir: $tmp" }
            val tmpCanonical = tmp.canonicalPath + File.separator
            ctx.assets.open(YT_DLP_OVERLAY_ASSET).use { raw ->
                ZipInputStream(raw).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val outFile = File(tmp, entry.name)
                        if (!outFile.canonicalPath.startsWith(tmpCanonical)) {
                            throw IllegalStateException("Unsafe zip entry: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { out -> zip.copyTo(out) }
                        }
                        zip.closeEntry()
                    }
                }
            }
            check(File(tmp, "yt_dlp/version.py").isFile) { "Overlay wheel missing yt_dlp/version.py" }
            marker.delete()
            target.deleteRecursively()
            check(tmp.renameTo(target)) { "Cannot finalize overlay dir: $target" }
            File(target, ".ready").writeText("ok")
            root.listFiles()?.forEach { sibling ->
                if (sibling.isDirectory && sibling.name.startsWith("yt_dlp-") && sibling.name != YT_DLP_OVERLAY_DIR) {
                    runCatching { sibling.deleteRecursively() }
                }
            }
            target
        }.onFailure { e ->
            tmp.deleteRecursively()
            Log.w("SlotifyYtDlp", "Failed to unpack $YT_DLP_OVERLAY_ASSET, using AAR yt-dlp", e)
        }.getOrNull()
    }

    private fun loadHelper(): PyObject {
        helper?.let { return it }
        return synchronized(this) {
            helper?.let { return@synchronized it }
            val ctx = androidAppContext
                ?: error("Android context not ready — call initYoutubeRuntime first")
            val py = Python.getInstance()
            val overlayDir = ensureBundledYtDlpOverlay(ctx)
            val dir = File(ctx.filesDir, "py").apply { mkdirs() }
            val file = File(dir, "slotify_ytdlp.py")
            val source = HELPER_PY
            if (!file.exists() || file.readText() != source) {
                file.writeText(source)
                // Drop a stale import so the next getModule sees the new file.
                // Stay on Python dict APIs — Chaquopy toJava(List) on sys.path
                // throws TypeError: Cannot convert list object to java.util.list.
                val modules = py.getModule("sys").get("modules")!!
                if (modules.callAttr("__contains__", "slotify_ytdlp").toBoolean()) {
                    runCatching {
                        py.getModule("importlib").callAttr(
                            "reload",
                            py.getModule("slotify_ytdlp"),
                        )
                    }
                }
            }
            // WARNING (WORKING — DO NOT REPLACE WITH CHAQUOPY LIST CONVERSIONS):
            // Prepend overlay ahead of Chaquopy's requirements-common.imy (sys.path[0])
            // and evict any pre-imported `yt_dlp*` modules so `import yt_dlp` cannot
            // shadow the bundled `2026.12.12` wheel with the AAR's `2026.06.09`.
            // Keep sys.path and sys.modules manipulation inside Python `exec`:
            // Chaquopy's PyObject.asList() calls `__getitem__`, which throws
            // "'dict_keys' object has no attribute '__getitem__'" on sys.modules.keys(),
            // and toJava(List) throws TypeError on sys.path.
            val ns = py.getModule("builtins").callAttr("dict")
            ns.callAttr("__setitem__", "dir_path", dir.absolutePath)
            if (overlayDir != null) {
                ns.callAttr("__setitem__", "overlay_path", overlayDir.absolutePath)
            } else {
                ns.callAttr("__setitem__", "overlay_path", py.getModule("builtins").get("None"))
            }
            py.getModule("builtins").callAttr(
                "exec",
                """
                import sys, importlib
                if overlay_path:
                    if overlay_path in sys.path:
                        sys.path.remove(overlay_path)
                    sys.path.insert(0, overlay_path)
                    for _k in [k for k in list(sys.modules) if k == 'yt_dlp' or k.startswith('yt_dlp.')]:
                        sys.modules.pop(_k, None)
                if dir_path in sys.path:
                    sys.path.remove(dir_path)
                sys.path.insert(0, dir_path)
                importlib.invalidate_caches()
                """.trimIndent(),
                ns,
            )
            val mod = py.getModule("slotify_ytdlp")
            if (!ytDlpVersionLogged) {
                ytDlpVersionLogged = true
                runCatching {
                    val ver = mod.callAttr("ytdlp_version").toString()
                    Log.i("SlotifyYtDlp", "Using yt-dlp $ver")
                }
            }
            helper = mod
            mod
        }
    }

    // ── Remux → whitelist extension (stream copy only) ──

    private fun remuxToWhitelisted(src: File): File {
        val ext = src.extension.lowercase()
        // 0.2.3 kept any whitelisted extension as-is (mp4 included). Forcing
        // `-f ipod` on a video-bearing yt-dlp mp4 failed (code=1) and used to
        // DELETE the download — never do that. Prefer audio-only strip when
        // possible; on any remux failure keep the original if it’s already
        // a library audio extension.
        if (ext == "mp4" || ext == "mov") {
            val dest = File(src.parentFile, src.nameWithoutExtension + ".m4a")
            if (dest.absolutePath != src.absolutePath && dest.extension != src.extension) {
                val remuxed = runCatching {
                    runFfmpegCopy(src, dest, container = null, dropVideo = true)
                }.getOrNull()
                if (remuxed != null) return remuxed
                // Fallback: keep original (whitelisted) rather than fail the download.
                if (ext in AUDIO_EXTENSIONS) return src
            }
        }
        if (ext in AUDIO_EXTENSIONS) return src

        return when (ext) {
            // YouTube audio-only 251 → webm/ogg/mkv → .opus (copy)
            "webm", "ogg", "mkv" -> {
                val dest = File(src.parentFile, src.nameWithoutExtension + ".opus")
                runFfmpegCopy(src, dest, container = "opus")
            }
            "m4a" -> src
            else -> src
        }
    }

    private fun runFfmpegCopy(
        src: File,
        dest: File,
        container: String?,
        dropVideo: Boolean = false,
    ): File {
        if (dest.exists()) dest.delete()
        val args = buildList {
            add("-y")
            add("-i"); add(src.absolutePath)
            if (dropVideo) add("-vn")
            add("-c:a"); add("copy")
            if (container != null) {
                add("-f"); add(container)
            }
            if (container == null && !dropVideo) {
                add("-movflags"); add("+faststart")
            }
            if (container == null && dropVideo) {
                // m4a/audio-only without forcing the ipod muxer (that failed on video mp4).
                add("-movflags"); add("+faststart")
            }
            add(dest.absolutePath)
        }
        // FFmpegKit.execute takes a single command string (not varargs).
        val command = args.joinToString(" ") { a ->
            if (a.isEmpty() || a.any { it.isWhitespace() }) "\"$a\"" else a
        }
        val session = FFmpegKit.execute(command)
        val code = session.returnCode
        if (!ReturnCode.isSuccess(code) || !dest.isFile || dest.length() == 0L) {
            val log = session.allLogsAsString?.takeLast(400).orEmpty()
            // NEVER delete src on failure — that destroyed the user’s download.
            dest.delete()
            throw IllegalStateException(
                "ffmpeg remux failed (code=$code) for ${src.name}:\n$log",
            )
        }
        src.delete()
        return dest
    }

    // ── Cover art (post-remux inject — the remux itself drops covers) ──

    /**
     * Best-effort: inject the yt-dlp thumbnail into [audio] after remuxing.
     * mp4 gets an attached-picture stream; opus gets a METADATA_BLOCK_PICTURE
     * comment via an ffmetadata sidecar (a CLI `-metadata` arg would exceed
     * Android's argument limits for real cover sizes). Failures never fail
     * the download — the file just keeps no art. The thumbnail file is always
     * removed afterwards.
     */
    private fun embedCoverArt(audio: File, dir: File, baseName: String) {
        val thumb = listOf("jpg", "jpeg", "png", "webp")
            .map { File(dir, "$baseName.$it") }
            .firstOrNull { it.isFile } ?: return
        runCatching {
            when (audio.extension.lowercase()) {
                "mp4" -> injectCoverMp4(audio, thumb)
                "opus" -> injectCoverOpus(audio, thumb, dir)
                else -> Unit
            }
        }.onFailure { e ->
            android.util.Log.w("SlotifyYtDlp", "cover embed failed for ${audio.name}: $e")
        }
        thumb.delete()
    }

    /**
     * Embed cover art. Default only when empty (T24); [force] overwrites
     * after an explicit user ask. Never writes through symlinks.
     */
    override suspend fun embedArt(path: String, imageBytes: ByteArray, force: Boolean): Boolean {
        val audio = File(path)
        if (!audio.isFile) return false
        // Staged soft links point at files we do not own — never write through.
        if (runCatching {
                java.nio.file.Files.isSymbolicLink(audio.toPath())
            }.getOrDefault(false)
        ) return false
        if (!force && runCatching { createCoverArtReader().readArt(path) }.getOrNull() != null) return false
        val dir = audio.parentFile ?: return false
        val thumb = File(dir, "${audio.name}.fetch.tmp.jpg")
        val written = runCatching { thumb.writeBytes(imageBytes) }.isSuccess
        if (!written) return false
        return try {
            when (audio.extension.lowercase()) {
                "mp4" -> runCatching { injectCoverMp4(audio, thumb); true }.getOrDefault(false)
                "opus" -> runCatching { injectCoverOpus(audio, thumb, dir); true }.getOrDefault(false)
                else -> false
            }
        } finally {
            thumb.delete()
        }
    }

    /** mp4 cover: audio + JPEG cover as attached_pic (video is never rendered by the app). */
    private fun injectCoverMp4(audio: File, thumb: File) {
        val tmp = File(audio.parentFile, "${audio.name}.cover.tmp.mp4")
        tmp.delete()
        val ok = runFfmpegCommand(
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
        if (!ok || !tmp.isFile || tmp.length() == 0L) {
            tmp.delete()
            error("mp4 cover inject failed")
        }
        replaceFile(tmp, audio)
    }

    /** opus cover: JPEG thumb → FLAC picture block → ffmetadata sidecar → inject. */
    private fun injectCoverOpus(audio: File, thumb: File, dir: File) {
        val jpg = File(dir, "${audio.name}.cover.tmp.jpg")
        val meta = File(dir, "${audio.name}.cover.tmp.meta")
        val tmp = File(audio.parentFile, "${audio.name}.cover.tmp.opus")
        try {
            jpg.delete(); meta.delete(); tmp.delete()
            if (!runFfmpegCommand(listOf("-y", "-i", thumb.path, "-c:v", "mjpeg", jpg.path)) || !jpg.isFile) {
                error("thumbnail conversion failed")
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(jpg.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("thumbnail decode failed")
            val block = buildFlacPictureBlock(jpg.readBytes(), "image/jpeg", bounds.outWidth, bounds.outHeight)
            meta.writeText(
                ";FFMETADATA1\nMETADATA_BLOCK_PICTURE=" +
                    Base64.encodeToString(block, Base64.NO_WRAP) + "\n",
            )
            val ok = runFfmpegCommand(
                listOf(
                    "-y",
                    "-f", "ffmetadata", "-i", meta.path,
                    "-i", audio.path,
                    "-map", "1:a", "-map_metadata", "0",
                    "-c", "copy", "-f", "opus",
                    tmp.path,
                ),
            )
            if (!ok || !tmp.isFile || tmp.length() == 0L) error("opus cover inject failed")
            replaceFile(tmp, audio)
        } finally {
            jpg.delete(); meta.delete(); tmp.delete()
        }
    }

    private fun runFfmpegCommand(args: List<String>): Boolean {
        val command = args.joinToString(" ") { a ->
            if (a.isEmpty() || a.any { it.isWhitespace() }) "\"$a\"" else a
        }
        return ReturnCode.isSuccess(FFmpegKit.execute(command).returnCode)
    }

    private fun replaceFile(tmp: File, dest: File) {
        if (tmp.renameTo(dest)) return
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    // ── Naming / JSON ──



    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    private data class Hit(
        val id: String,
        val title: String? = null,
        val duration: Double? = null,
        val channel: String? = null,
    )

    private fun parseSearchResults(body: String): List<YoutubeSearchResult> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        // Helper may return {"error": "..."} — surface as empty (caller shows note).
        if (trimmed.startsWith("{") && !trimmed.startsWith("[[")) {
            runCatching {
                val obj = json.parseToJsonElement(trimmed)
                if (obj is kotlinx.serialization.json.JsonObject && obj.containsKey("error")) {
                    return emptyList()
                }
            }
        }
        return runCatching {
            json.decodeFromString<List<Hit>>(trimmed)
        }.getOrDefault(emptyList()).mapNotNull { h ->
            if (h.id.isBlank() || h.title.isNullOrBlank()) null
            else YoutubeSearchResult(
                videoId = h.id,
                title = h.title,
                durationSec = h.duration?.toLong(),
                channel = h.channel,
            )
        }
    }
}

/**
 * Loaded into Chaquopy after `YtDlp.init` — full yt_dlp API (stock runner is flag-limited).
 * Download uses stream formats only; remux to whitelist ext happens in Kotlin.
 */
private val HELPER_PY: String = """
import glob
import json
import os


def ytdlp_version():
    import yt_dlp.version
    return getattr(yt_dlp.version, "__version__", "unknown")


def _apply_cookie(opts, cookiefile, user_agent=None):
    # WARNING (WORKING — DO NOT INJECT A DEFAULT USER-AGENT HERE):
    # Setting a custom Android WebView (`; wv`) or hardcoded Pixel Chrome UA
    # without matching browser cookies breaks YouTube search (0 results) and
    # breaks `yt-dlp 2026.12.12`'s native `android_vr` download path. Only set
    # User-Agent when the user explicitly saved one alongside browser cookies.
    # Path only — never log cookiefile or file contents.
    if cookiefile and str(cookiefile).strip():
        p = str(cookiefile)
        if os.path.isfile(p) and os.path.getsize(p) > 0:
            opts["cookiefile"] = p
    if user_agent and str(user_agent).strip():
        headers = opts.setdefault("http_headers", {})
        headers["User-Agent"] = str(user_agent).strip()


def search(query, max_n=8, cookiefile=None, user_agent=None):
    # WARNING (WORKING — KEEP THESE OPTIONS STABLE):
    # Return a JSON *string* (never a Python list across the Chaquopy boundary).
    # `extract_flat: True` + `skip_download: True` + `noplaylist: True` with no
    # forced client overrides and no injected User-Agent works reliably with
    # `yt-dlp 2026.12.12`. Changing these settings can break search completely.
    import yt_dlp
    n = max(1, min(int(max_n), 25))
    opts = {
        "quiet": True,
        "no_warnings": True,
        "extract_flat": True,
        "skip_download": True,
        "noplaylist": True,
        "playlistend": n,
    }
    _apply_cookie(opts, cookiefile, user_agent)
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info("ytsearch%d:%s" % (n, str(query)), download=False)
    except Exception as e:
        # Still a JSON string so Kotlin parse path stays uniform.
        return json.dumps({"error": "%s: %s" % (type(e).__name__, e)})
    entries = (info or {}).get("entries") or []
    out = []
    for e in entries:
        if not e:
            continue
        # flat entries may nest under 'url'/'id' only — keep defensive gets.
        vid = e.get("id") or e.get("url") or ""
        if isinstance(vid, str) and "watch?v=" in vid:
            vid = vid.split("watch?v=")[-1].split("&")[0]
        out.append({
            "id": str(vid or ""),
            "title": e.get("title") or "",
            "duration": e.get("duration"),
            "channel": e.get("channel") or e.get("uploader"),
        })
    return json.dumps(out)


def playlist(url, max_n=100, cookiefile=None, user_agent=None):
    # Flat entries of a playlist URL — JSON string for Chaquopy callAttr.
    import yt_dlp
    n = max(1, min(int(max_n), 500))
    opts = {
        "quiet": True,
        "no_warnings": True,
        "extract_flat": "in_playlist",
        "skip_download": True,
        "playlistend": n,
    }
    _apply_cookie(opts, cookiefile, user_agent)
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(str(url), download=False)
    except Exception as e:
        return json.dumps({"error": "%s: %s" % (type(e).__name__, e)})
    entries = (info or {}).get("entries") or []
    out = []
    for e in entries:
        if not e:
            continue
        vid = e.get("id") or e.get("url") or ""
        if isinstance(vid, str) and "watch?v=" in vid:
            vid = vid.split("watch?v=")[-1].split("&")[0]
        out.append({
            "id": str(vid or ""),
            "title": e.get("title") or "",
            "duration": e.get("duration"),
            "channel": e.get("channel") or e.get("uploader"),
        })
    return json.dumps(out)


def download(url, out_dir, base_name, progress_cb=None, cookiefile=None, user_agent=None):
    # out_dir is an absolute Android path (e.g. /sdcard/Music/Slotify/downloads).
    # yt-dlp only needs normal filesystem write access there — not SAF.
    import yt_dlp
    os.makedirs(out_dir, exist_ok=True)
    if not os.access(out_dir, os.W_OK):
        raise RuntimeError("Not writable: %s (storage permission?)" % out_dir)
    outtmpl = os.path.join(out_dir, base_name + ".%(ext)s")

    # WARNING (WORKING CONFIGURATION — DO NOT REORDER OR FORCE CLIENTS FIRST):
    # With the bundled `yt-dlp 2026.12.12` overlay, cookie-free downloads work
    # immediately on `[]` (yt-dlp's default native clients, e.g. `android_vr`).
    # Forcing explicit clients (`android`, `ios`, `tv`, `web_safari`, `mweb`,
    # `tv_downgraded`) ahead of `[]` fails on `2026.12.12` with "Requested
    # format is not available", DRM errors, or "The page needs to be reloaded"
    # (which triggers false cookies.txt errors). Only the browser-cookie branch
    # puts browser-matching web clients first so cookies match the session UA.
    if user_agent and str(user_agent).strip():
        client_attempts = [
            ["web_safari", "mweb", "web"],
            ["mweb", "web_safari"],
            ["tv_downgraded", "tv"],
            ["ios", "tv"],
            [],  # yt-dlp default
        ]
    else:
        client_attempts = [
            [],  # WORKING: yt-dlp 2026.12.12 default first (native android_vr/web)
            ["android", "web"],
            ["ios", "tv"],
            ["web_safari", "mweb"],
        ]
    # Preferred audio → any audio → any stream (video remuxed away later).
    # A "format not available" error must walk this list, not abort.
    format_attempts = [
        "251/140/bestaudio/best",
        "bestaudio/best",
        "best",
    ]
    last_err = None
    auth_failed = False
    page_reload = False
    for clients in client_attempts:
        for fmt in format_attempts:
            opts = {
                "format": fmt,
                "outtmpl": outtmpl,
                "quiet": True,
                "no_warnings": True,
                "noprogress": True,
                "noplaylist": True,
                # Save the thumbnail beside the audio; Kotlin embeds it AFTER
                # the remux (remuxing strips covers, so embed-here would be lost).
                "writethumbnail": True,
                "retries": 2,
                "fragment_retries": 3,
                # WARNING (WORKING): Do NOT hardcode a User-Agent here.
                # Let yt-dlp 2026.12.12 pick each client's native User-Agent
                # unless a matching browser UA was saved alongside browser cookies.
                "http_headers": {
                    "Referer": "https://www.youtube.com/",
                },
            }
            _apply_cookie(opts, cookiefile, user_agent)
            if clients:
                opts["extractor_args"] = {"youtube": {"player_client": clients}}
            if progress_cb is not None:
                def hook(d, _cb=progress_cb):
                    if d.get("status") != "downloading":
                        return
                    try:
                        pct_s = d.get("_percent_str") or "0%"
                        pct = float(str(pct_s).replace("%", "").strip() or 0)
                        eta = int(d.get("eta") or 0)
                        # Prefer real path (includes extension) so UI can show filename.
                        fn = str(d.get("filename") or "")
                        line = fn if fn else str(d.get("_default_template") or "")
                        _cb.onProgressUpdate(float(pct), int(eta), line)
                    except Exception:
                        pass
                opts["progress_hooks"] = [hook]
            try:
                with yt_dlp.YoutubeDL(opts) as ydl:
                    ydl.download([url])
                last_err = None
                break
            except Exception as e:
                last_err = e
                msg = str(e)
                # Bot-check / sign-in: changing player_client will not help —
                # stop immediately so Settings can guide cookie import/refresh.
                if ("Sign in to confirm" in msg) or ("not a bot" in msg) or ("Use --cookies" in msg):
                    auth_failed = True
                    break
                # Walk remaining format/client combos — never abort on first miss.
                # - format unavailable → next selector
                # - “page needs to be reloaded” → next player_client (incl. default)
                # - HTTP 403/401 → next client set
                low = msg.lower()
                if ("requested format is not available" in low) or \
                   ("requested format not available" in low) or \
                   ("no video formats found" in low):
                    continue
                if "page needs to be reloaded" in low:
                    page_reload = True
                    continue
                if "403" in msg or "401" in msg or "Forbidden" in msg or "HTTP Error" in msg:
                    continue
                # Unexpected bug — do not mask with more retries.
                raise
        if last_err is None or auth_failed:
            break
    if auth_failed:
        # Message text is enough for Kotlin isYoutubeAuthFailure — no cookie path.
        raise RuntimeError("Sign in to confirm you're not a bot. Use --cookies for the authentication.")
    if last_err is not None:
        if page_reload:
            raise RuntimeError(
                "The page needs to be reloaded: Download error — "
                "YouTube rejected every player client. Retry; if it persists, "
                "open Settings → YouTube cookies (in-app browser popup or cookies.txt)."
            )
        raise RuntimeError("yt-dlp download failed: %s" % last_err)

    pattern = os.path.join(out_dir, base_name + ".*")
    matches = [
        p for p in glob.glob(pattern)
        if os.path.isfile(p) and not p.endswith(".part")
        and p.rsplit(".", 1)[-1].lower() not in ("jpg", "jpeg", "png", "webp")
    ]
    if not matches:
        raise RuntimeError("yt-dlp produced no file for %s" % base_name)

    def score(p):
        ext = p.rsplit(".", 1)[-1].lower()
        order = {"opus": 5, "m4a": 4, "mp3": 4, "mp4": 3, "webm": 2, "ogg": 2}
        return order.get(ext, 1)

    matches.sort(key=score, reverse=True)
    return matches[0]
""".trimIndent()
