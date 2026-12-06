package com.slotify.app.state

import com.slotify.app.data.AppSettings
import com.slotify.app.platform.YoutubeCookiesImport
import com.slotify.app.platform.clearYoutubeCookies
import com.slotify.app.platform.hasSharedMusicWriteAccess
import com.slotify.app.platform.importYoutubeCookies
import com.slotify.app.platform.pickYoutubeCookiesFile
import com.slotify.app.platform.requestSharedMusicWriteAccess
import com.slotify.app.platform.youtubeCookiesPathOrNull
import com.slotify.app.platform.youtubeCookiesStatusLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * YouTube fetch slice: cookies.txt auth, download directory resolution, and
 * staging promote/purge. Owns only those concerns — library/playlist/matching
 * mutations stay on [AppState] (injected here as narrow settings/host hooks).
 *
 * S7a: cookies + dirs + staging. Download/batch import lands in later stages.
 */
class YoutubeFetchCoordinator(
    private val scope: CoroutineScope,
    private val settings: () -> AppSettings,
    private val updateSettings: (transform: (AppSettings) -> AppSettings) -> Unit,
    private val emit: (String) -> Unit,
) {

    // ── YouTube cookies.txt (NOT Spotify browser sp_dc) ──────────────

    private val _cookiesStatus = MutableStateFlow(youtubeCookiesStatusLabel())
    /** Settings status line — never cookie contents. */
    val cookiesStatus: StateFlow<String> = _cookiesStatus.asStateFlow()

    private fun refreshCookiesStatus() {
        _cookiesStatus.value = youtubeCookiesStatusLabel()
    }

    /** SAF/desktop pick → private copy. Replaces any previous cookies file. */
    fun importCookiesFromPicker() {
        scope.launch {
            val source = withContext(Dispatchers.IO) {
                runCatching { pickYoutubeCookiesFile() }.getOrNull()
            }
            if (source.isNullOrBlank()) {
                // User cancelled — keep existing status.
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { importYoutubeCookies(source) }
                    .getOrElse { e -> YoutubeCookiesImport.Failed(e.message ?: "import failed") }
            }
            when (result) {
                is YoutubeCookiesImport.Ok -> {
                    refreshCookiesStatus()
                    emit("YouTube cookies imported (${result.byteCount} bytes) — contents hidden")
                }
                is YoutubeCookiesImport.Failed -> {
                    // Do not echo file paths that might include private storage layout beyond reason.
                    emit("YouTube cookies import failed: ${result.reason}")
                }
                YoutubeCookiesImport.Cancelled -> Unit
            }
        }
    }

    /** Delete the private cookies copy (yt-dlp then runs unauthenticated). */
    fun clearCookies() {
        scope.launch {
            withContext(Dispatchers.IO) { clearYoutubeCookies() }
            refreshCookiesStatus()
            emit("YouTube cookies cleared — downloads are unauthenticated again")
        }
    }

    /** Absolute private path for yt-dlp `cookiefile` (null = unauthenticated). */
    fun cookiesPathForYtDlp(): String? = youtubeCookiesPathOrNull()

    // ── Download directories & staging ───────────────────────────────

    /**
     * Music folder from Settings (`libraryRoots` first entry), e.g. `/sdcard/Music`
     * on the phone. Falls back to the platform default root.
     */
    fun musicRootFromSettings(): String {
        val fromSettings = settings().libraryRoots
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .firstOrNull()
        if (fromSettings != null) return fromSettings
        return com.slotify.app.data.defaultLibraryRoots()
            .firstOrNull()?.trim()?.trimEnd('/')
            ?: com.slotify.app.data.defaultSlotifyMusicDir().substringBeforeLast('/')
    }

    /**
     * Where finished Slotify downloads land: Settings → Download folder when
     * set, else the managed Slotify music dir. Blank settings path falls back.
     */
    fun downloadTargetDir(): String {
        val configured = settings().downloadFolder.trim().trimEnd('/')
        if (configured.isNotEmpty()) return configured
        return com.slotify.app.data.defaultSlotifyMusicDir()
    }

    /**
     * Staging dir for raw YouTube downloads.
     *
     * - Custom **Download folder** (Settings): that folder directly (yt-dlp
     *   writes in; promote only renames to the final base name).
     * - Default: `<music root>/downloads` so staging stays temporary until
     *   the file is promoted into the Slotify folder.
     *
     * Creates the folder when missing. Also ensures a library root covers
     * the path so the new file is indexed on the next scan / single-file index.
     */
    fun youtubeDownloadDir(): String {
        fun probe(dir: java.io.File): String? = runCatching {
            if (!dir.isDirectory) dir.mkdirs()
            if (!dir.isDirectory) return null
            val f = java.io.File(dir, ".slotify-write-test")
            f.writeText("ok")
            f.delete()
            dir.absolutePath
        }.getOrNull()

        fun ensureCovered(path: String) {
            val roots = settings().libraryRoots
            val covered = roots.any { root ->
                val r = root.trimEnd('/')
                path == r || path.startsWith("$r/")
            }
            if (!covered) {
                updateSettings { it.copy(libraryRoots = it.libraryRoots + path) }
            }
        }

        val configured = settings().downloadFolder.trim().trimEnd('/')
        if (configured.isNotEmpty()) {
            val hit = probe(java.io.File(configured))
                ?: error(
                    "Download folder not writable: $configured. " +
                        "Fix the path in Settings → Download folder, then retry.",
                )
            ensureCovered(hit)
            return hit
        }

        val musicRoot = musicRootFromSettings()
        ensureCovered(musicRoot)
        val downloads = java.io.File(musicRoot, "downloads")
        listOf(downloads, java.io.File(musicRoot))
            .firstNotNullOfOrNull { probe(it) }
            ?.let { return it }

        // EPERM / scoped storage: READ_MEDIA_AUDIO is not a write grant.
        if (!hasSharedMusicWriteAccess()) {
            requestSharedMusicWriteAccess()
            error(
                "Storage write access needed for $musicRoot — enable “All files access” " +
                    "for Slotify in the Settings page that just opened, then retry the download.",
            )
        }
        error(
            "Music folder not writable: $musicRoot. " +
                "Allow All files access for Slotify (Settings → Apps → Slotify → Permissions), then retry.",
        )
    }

    /**
     * Delete leftover staging temps under `Music/Slotify/downloads` (and the
     * custom download folder) for a finished download: video containers,
     * `.part`/`.ytdl`, cover sidecars — anything that is not the promoted
     * audio file itself. Never touches files outside staging dirs.
     */
    fun purgeStagingLeftovers(finalPath: String, baseName: String) {
        val keep = runCatching {
            java.io.File(finalPath).canonicalPath
        }.getOrDefault(finalPath)
        val musicRoot = musicRootFromSettings()
        val roots = buildList {
            add(java.io.File(musicRoot, "downloads"))
            add(java.io.File(musicRoot, "conversions"))
            val custom = settings().downloadFolder.trim().trimEnd('/')
            if (custom.isNotEmpty()) add(java.io.File(custom))
        }
        val base = baseName.trim()
        val videoish = setOf(
            "mp4", "webm", "mkv", "mov", "part", "ytdl", "temp", "tmp",
            "png", "webp", "jpg", "jpeg",
        )
        for (dir in roots) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val path = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                if (path == keep) return@forEach
                val ext = f.extension.lowercase()
                val sameBase = base.isNotEmpty() && (
                    f.nameWithoutExtension == base ||
                        f.name.startsWith(base)
                    )
                // Only clear temps that clearly belong to this download (or
                // generic staging junk like .part) — never other users’ files.
                if (ext in videoish && (sameBase || ext in setOf("part", "ytdl"))) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    /**
     * Move a finished download into the download target (custom Download
     * folder or the managed Slotify dir) under its final `Artist - Title.ext`
     * name. Already at the target → no-op.
     */
    fun promoteFromStaging(stagedPath: String): String {
        val staged = java.io.File(stagedPath)
        if (!staged.isFile) return stagedPath
        val parent = staged.parentFile?.absolutePath
        val targetRoot = java.io.File(downloadTargetDir())
        val musicRoot = musicRootFromSettings()
        // Staging under the music root, or yt-dlp wrote straight to the music
        // root (scoped-storage fallback) — both mean "just downloaded".
        val downloads = java.io.File(musicRoot, "downloads").absolutePath
        val conversions = java.io.File(musicRoot, "conversions").absolutePath
        val custom = settings().downloadFolder.trim().trimEnd('/')
        val customStaging = custom.isNotEmpty() && parent == java.io.File(custom).absolutePath
        val promotable = parent == downloads ||
            parent == conversions ||
            parent == java.io.File(musicRoot).absolutePath ||
            customStaging
        if (!promotable) return staged.absolutePath
        // Already sitting in the configured target under a final name.
        if (parent == targetRoot.absolutePath) return staged.absolutePath

        val resolvedTarget = runCatching {
            targetRoot.mkdirs()
            val probe = java.io.File(targetRoot, ".slotify-write-test")
            probe.writeText("ok")
            probe.delete()
            if (targetRoot.isDirectory) targetRoot else java.io.File(musicRoot)
        }.getOrElse { java.io.File(musicRoot) }

        val dest = java.io.File(resolvedTarget, staged.name)
        if (dest.absolutePath == staged.absolutePath) return staged.absolutePath
        if (dest.exists()) {
            // Same final name already present — keep staged copy as alternate take.
            return staged.absolutePath
        }
        return runCatching {
            if (staged.renameTo(dest)) {
                dest.absolutePath
            } else {
                staged.copyTo(dest, overwrite = false).absolutePath.also { staged.delete() }
            }
        }.getOrDefault(staged.absolutePath)
    }
}
